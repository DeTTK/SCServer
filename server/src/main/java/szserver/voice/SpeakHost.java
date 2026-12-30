package szserver.voice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Voice chat of the Rust client. Passes the packets on between the players of a room and never decodes them.
 * Shares the UDP port of the world: its session numbers start with MAGIC, see owns().
 */
public final class SpeakHost implements AutoCloseable {
    private static final int HELLO=1,WELCOME=2,AUDIO=3,REPORT=4,CONTROL=5,REJECT=6;
    private static final int JOINED=1,LEFT=2,KICKED=4,MUTED=5,BYE=6;
    private static final int UNKNOWN_SESSION=1,WRONG_TICKET=4,POSITION=4;
    private static final int MAGIC=0x53504B31,MAX_QUEUE=4096,MAX_PACKET=1500;
    private static final long RESEND=200,SILENT=10_000,UNUSED=60_000;

    public interface Wire{void send(byte[] data,InetSocketAddress to)throws IOException;}
    /** What the player gets in the answer to his join request. */
    public record Seat(long session,byte[] key,byte[] ticket){}
    private record Item(int id,byte[] body){}

    private static final class Session {
        final long id;final SecretKeySpec key;final byte[] ticket;final String room,name;final UUID player;final float range;final boolean echo;final long made=System.currentTimeMillis();
        int stream;InetSocketAddress address;byte[] clientSalt,serverSalt;
        int sent,nextItem,expectedItem;long highest,window;
        final ArrayDeque<Item> pending=new ArrayDeque<>();
        boolean acknowledge;long heard,controlled;Set<Integer> silenced=Set.of();
        Session(Seat seat,String room,String name,UUID player,float range,boolean echo){id=seat.session();key=new SecretKeySpec(seat.key(),"AES");ticket=seat.ticket();this.room=room;this.name=name;this.player=player;this.range=range;this.echo=echo;}
        boolean live(){return address!=null;}
        boolean fresh(long number){if(number>highest)return true;long back=highest-number;return back<64&&(window>>>back&1)==0;}
        void seen(long number){if(number>highest){long step=number-highest;window=step>=64?1:window<<step|1;highest=number;}else window|=1L<<highest-number;}
    }

    private final Wire wire;private final Thread worker;private volatile boolean closed;
    private final BlockingQueue<Runnable> jobs=new LinkedBlockingQueue<>(MAX_QUEUE);
    private final Map<Long,Session> sessions=new LinkedHashMap<>();
    private final Map<UUID,float[]> places=new ConcurrentHashMap<>();
    private final Set<UUID> muted=ConcurrentHashMap.newKeySet();
    private final SecureRandom random=new SecureRandom();private final Cipher cipher;
    private final AtomicLong joins=new AtomicLong(),spoken=new AtomicLong(),passed=new AtomicLong(),held=new AtomicLong(),dropped=new AtomicLong(),refused=new AtomicLong();
    private volatile Map<String,Integer> rooms=Map.of();

    public SpeakHost(Wire wire){
        this.wire=Objects.requireNonNull(wire);
        try{cipher=Cipher.getInstance("AES/GCM/NoPadding");}catch(GeneralSecurityException missing){throw new IllegalStateException(missing);}
        worker=new Thread(this::run,"voice-host");worker.setDaemon(true);worker.start();
    }

    /** True for datagrams of the voice library. */
    public static boolean owns(byte[] raw){return raw.length>=10&&raw[0]>=HELLO&&raw[0]<=REJECT&&ByteBuffer.wrap(raw).getInt(1)==MAGIC;}
    public void receive(InetSocketAddress from,byte[] raw){if(raw.length>MAX_PACKET||!jobs.offer(()->packet(from,raw)))dropped.incrementAndGet();}

    /** A seat in a room; an older one of the same player there ends. range 0 = everybody in the room hears him. */
    public Seat join(UUID player,String name,String room,float range,boolean echo){
        byte[] key=new byte[16],ticket=new byte[16];random.nextBytes(key);random.nextBytes(ticket);
        var seat=new Seat((long)MAGIC<<32|random.nextInt()&0xFFFFFFFFL,key,ticket);
        seat(seat,player,name,room,range,echo);return seat;
    }
    void seat(Seat seat,UUID player,String name,String room,float range,boolean echo){
        job(()->{end(s->s.player.equals(player)&&s.room.equals(room),false);sessions.put(seat.session(),new Session(seat,room,name,player,range,echo));joins.incrementAndGet();});
    }
    /** room null = all rooms. */
    public void leave(UUID player,String room){if(room==null)places.remove(player);job(()->end(s->s.player.equals(player)&&(room==null||s.room.equals(room)),true));}
    /** Where the server knows him; null = nobody near hears him. */
    public void place(UUID player,double x,double y,double z){places.put(player,new float[]{(float)x,(float)y,(float)z});}
    public void hide(UUID player){places.remove(player);}
    public void mute(UUID player,boolean on){if(on?muted.add(player):muted.remove(player))job(()->{for(var s:sessions.values())if(s.player.equals(player))queue(s,new byte[]{MUTED,(byte)(on?1:0)});});}

    public Map<String,Object> status(){
        return Map.of("rooms",rooms,"joins",joins.get(),"spoken",spoken.get(),"passed",passed.get(),"held",held.get(),"dropped",dropped.get(),"refused",refused.get());
    }
    @Override public void close(){closed=true;worker.interrupt();}

    private void job(Runnable job){if(!jobs.offer(job))dropped.incrementAndGet();}
    private void run(){
        long next=0;
        while(!closed){
            try{var job=jobs.poll(20,TimeUnit.MILLISECONDS);if(job!=null)job.run();}
            catch(InterruptedException stop){if(closed)return;}
            catch(RuntimeException broken){refused.incrementAndGet();} // malformed packet
            long now=System.currentTimeMillis();if(now>=next){next=now+20;tick(now);}
        }
    }
    private void tick(long now){
        var count=new TreeMap<String,Integer>();
        for(var it=sessions.values().iterator();it.hasNext();){
            var s=it.next();
            if(!s.live()){if(now-Math.max(s.made,s.heard)>UNUSED)it.remove();continue;}
            if(now-s.heard>SILENT){gone(s);continue;}
            count.merge(s.room,1,Integer::sum);
            if(s.acknowledge||!s.pending.isEmpty()&&now-s.controlled>=RESEND)control(s,now);
        }
        if(!count.equals(rooms))rooms=Map.copyOf(count);
    }
    private void end(java.util.function.Predicate<Session> which,boolean tell){
        for(var s:sessions.values().stream().filter(which).toList()){if(tell)queue(s,new byte[]{KICKED,0});else s.pending.clear();gone(s);sessions.remove(s.id);}
    }

    private void packet(InetSocketAddress from,byte[] raw){
        if(raw.length<13+16)return;
        var in=ByteBuffer.wrap(raw);int type=in.get();long id=in.getLong();int number=in.getInt();var s=sessions.get(id);
        if(s==null){if(type==HELLO)reject(id,UNKNOWN_SESSION,from);return;}
        byte[] salt=s.clientSalt,ticket=null;
        if(type==HELLO){salt=new byte[8];in.get(salt);ticket=new byte[varint(in)];in.get(ticket);}
        if(salt==null)return;
        int header=in.position();byte[] body=crypt(Cipher.DECRYPT_MODE,s.key,salt,number,raw,header,raw.length-header);
        if(body==null){refused.incrementAndGet();return;}
        long count=number&0xFFFFFFFFL,now=System.currentTimeMillis();boolean restart=type==HELLO&&!Arrays.equals(salt,s.clientSalt);
        if(!restart&&!s.fresh(count))return;
        if(type==HELLO){
            if(!Arrays.equals(ticket,s.ticket)){reject(id,WRONG_TICKET,from);return;}
            if(restart)enter(s,salt,from);
            s.seen(count);s.address=from;s.heard=now;
            send(s,WELCOME,ByteBuffer.allocate(8).putShort((short)1).putShort((short)s.stream).putInt(0).array());return;
        }
        if(!s.live())return;
        s.seen(count);s.address=from;s.heard=now;var b=ByteBuffer.wrap(body);
        switch(type){case AUDIO->audio(s,b);case REPORT->report(s,b);case CONTROL->confirm(s,b);default->{}}
    }
    /** A hello with a new salt starts the session from zero. */
    private void enter(Session s,byte[] salt,InetSocketAddress from){
        if(s.live())gone(s);
        s.clientSalt=salt;s.serverSalt=new byte[8];random.nextBytes(s.serverSalt);s.serverSalt[0]|=(byte)0x80; // the client insists on this bit
        s.sent=0;s.highest=-1;s.window=0;s.nextItem=0;s.expectedItem=0;s.pending.clear();s.acknowledge=false;s.silenced=Set.of();
        var used=new HashSet<Integer>();for(var o:others(s))used.add(o.stream);s.stream=1;while(used.contains(s.stream))s.stream++;
        s.address=from;if(s.echo)queue(s,joined(s));
        for(var o:others(s)){queue(s,joined(o));queue(o,joined(s));}
        if(muted.contains(s.player))queue(s,new byte[]{MUTED,1});
    }
    private void gone(Session s){
        if(!s.live())return;if(!s.pending.isEmpty())control(s,System.currentTimeMillis());
        var others=others(s);s.address=null;s.clientSalt=null;
        for(var o:others)queue(o,new byte[]{LEFT,(byte)(s.stream>>8),(byte)s.stream});
    }
    private List<Session> others(Session s){return sessions.values().stream().filter(o->o!=s&&o.live()&&o.room.equals(s.room)).toList();}

    private void audio(Session s,ByteBuffer in){
        if(in.remaining()<5||muted.contains(s.player))return;
        spoken.incrementAndGet();float[] at=places.get(s.player);short number=in.getShort();byte level=in.get();int flags=in.get()&~POSITION;if(at!=null&&s.range>0)flags|=POSITION;
        var out=ByteBuffer.allocate(6+12+in.remaining()).putShort((short)s.stream).putShort(number).put(level).put((byte)flags);
        if((flags&POSITION)!=0)for(float v:at)out.putFloat(v);
        out.put(in);byte[] body=Arrays.copyOf(out.array(),out.position());
        if(s.echo)send(s,AUDIO,body);
        for(var o:others(s)){if(o.silenced.contains(s.stream)||!near(s,o)){held.incrementAndGet();continue;}send(o,AUDIO,body);passed.incrementAndGet();}
    }
    private boolean near(Session a,Session b){
        if(a.range<=0)return true;float[] p=places.get(a.player),q=places.get(b.player);if(p==null||q==null)return false;
        double x=p[0]-q[0],y=p[1]-q[1],z=p[2]-q[2];return x*x+y*y+z*z<=(double)a.range*a.range;
    }
    /** His own position in here is ignored: the game server knows it. */
    private void report(Session s,ByteBuffer in){
        int time=in.getInt();if(in.get()!=0)in.position(in.position()+12);in.position(in.position()+8);
        var silenced=new HashSet<Integer>();for(int n=varint(in);n>0;n--)silenced.add(in.getShort()&0xFFFF);s.silenced=silenced;
        send(s,REPORT,ByteBuffer.allocate(6).putInt(time).putShort((short)0).array());
    }
    private void confirm(Session s,ByteBuffer in){
        int next=in.getInt();while(!s.pending.isEmpty()&&s.pending.peek().id()-next<0)s.pending.poll();
        int id=in.getInt();boolean bye=false;
        for(int n=varint(in);n>0;n--,id++){
            int type=in.get();switch(type){case JOINED->{in.getShort();int length=varint(in);in.position(in.position()+length);}case LEFT->in.getShort();case KICKED,MUTED->in.get();default->{}}
            if(id==s.expectedItem){s.expectedItem++;bye|=type==BYE;}s.acknowledge=true;
        }
        if(bye){gone(s);sessions.remove(s.id);}
    }
    private static byte[] joined(Session s){
        byte[] name=s.name.getBytes(StandardCharsets.UTF_8);var out=new ByteArrayOutputStream();out.write(JOINED);out.write(s.stream>>8);out.write(s.stream);varint(out,name.length);out.writeBytes(name);return out.toByteArray();
    }
    private void queue(Session s,byte[] item){if(!s.live())return;s.pending.add(new Item(s.nextItem++,item));s.controlled=0;}
    private void control(Session s,long now){
        var out=new ByteArrayOutputStream();int first=s.pending.isEmpty()?s.nextItem:s.pending.peek().id();out.writeBytes(ByteBuffer.allocate(8).putInt(s.expectedItem).putInt(first).array());
        var batch=new ArrayList<Item>();int size=0;for(var item:s.pending){if(size+item.body().length>1000)break;size+=item.body().length;batch.add(item);}
        varint(out,batch.size());for(var item:batch)out.writeBytes(item.body());
        send(s,CONTROL,out.toByteArray());s.acknowledge=false;s.controlled=now;
    }

    private void send(Session s,int type,byte[] body){
        var out=ByteBuffer.allocate(21+body.length+16);int number=s.sent++;out.put((byte)type).putLong(s.id).putInt(number);if(type==WELCOME)out.put(s.serverSalt);
        int header=out.position();byte[] all=Arrays.copyOf(out.array(),header+body.length);System.arraycopy(body,0,all,header,body.length);
        out.put(crypt(Cipher.ENCRYPT_MODE,s.key,s.serverSalt,number,all,header,body.length));transmit(Arrays.copyOf(out.array(),out.position()),s.address);
    }
    private void reject(long id,int code,InetSocketAddress to){refused.incrementAndGet();transmit(ByteBuffer.allocate(10).put((byte)REJECT).putLong(id).put((byte)code).array(),to);}
    private void transmit(byte[] data,InetSocketAddress to){try{wire.send(data,to);}catch(IOException lost){dropped.incrementAndGet();}}
    /** AES-128-GCM: nonce = salt of the sender + packet number, everything before the body is authenticated. Null = forged. */
    private byte[] crypt(int mode,SecretKeySpec key,byte[] salt,int number,byte[] data,int header,int length){
        try{cipher.init(mode,key,new GCMParameterSpec(128,ByteBuffer.allocate(12).put(salt).putInt(number).array()));cipher.updateAAD(data,0,header);return cipher.doFinal(data,header,length);}
        catch(GeneralSecurityException wrong){return null;}
    }
    private static int varint(ByteBuffer in){int value=0;for(int shift=0;shift<28;shift+=7){int b=in.get();value|=(b&0x7F)<<shift;if(b>=0)return value;}throw new IllegalArgumentException("voice_number");}
    private static void varint(ByteArrayOutputStream out,int value){while(value>0x7F){out.write(value&0x7F|0x80);value>>>=7;}out.write(value);}
}
