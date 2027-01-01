package szserver.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import szserver.voice.SpeakHost;

/** Voice rooms of the Rust client: join packets of both builds and the way of the sound between players. */
public final class VoiceRoomTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}

    /** The other end: what the voice library of the game sends and understands. */
    static final class Voice {
        final SpeakHost host;final SpeakHost.Seat seat;final InetSocketAddress address;final byte[] salt={1,2,3,4,5,6,7,8};
        int sent,nextItem;byte[] serverSalt;int stream,rejected=-1;final Map<Integer,String> heardOf=new TreeMap<>();final List<byte[]> audio=new ArrayList<>();boolean kicked,muted;
        Voice(SpeakHost host,SpeakHost.Seat seat,int port){this.host=host;this.seat=seat;address=new InetSocketAddress("127.0.0.1",port);WIRES.put(address,this);}
        byte[] seal(int type,byte[] head,byte[] body,byte[] key){
            try{byte[] aad=ByteBuffer.allocate(13+head.length).put((byte)type).putLong(seat.session()).putInt(sent).put(head).array();
                var c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,ByteBuffer.allocate(12).put(salt).putInt(sent++).array()));c.updateAAD(aad);
                return Wire.concat(aad,c.doFinal(body));
            }catch(java.security.GeneralSecurityException e){throw new AssertionError(e);}
        }
        void hello(byte[] ticket){byte[] raw=seal(1,ByteBuffer.allocate(9+ticket.length).put(salt).put((byte)ticket.length).put(ticket).array(),new byte[]{0,1,0,0,0,0},seat.key());check(SpeakHost.owns(raw),"hello belongs to the voice");host.receive(address,raw);}
        void speak(int number){host.receive(address,seal(3,new byte[0],new byte[]{0,(byte)number,90,1,(byte)number,42},seat.key()));}
        synchronized void take(byte[] raw)throws Exception{
            var in=ByteBuffer.wrap(raw);int type=in.get();check(in.getLong()==seat.session(),"session");if(type==6){rejected=in.get();return;}
            int number=in.getInt();if(type==2){byte[] own=new byte[8];in.get(own);check(own[0]<0,"server salt");serverSalt=own;}
            int header=in.position();var c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,new SecretKeySpec(seat.key(),"AES"),new GCMParameterSpec(128,ByteBuffer.allocate(12).put(serverSalt).putInt(number).array()));
            c.updateAAD(raw,0,header);var b=ByteBuffer.wrap(c.doFinal(raw,header,raw.length-header));
            if(type==2){b.getShort();stream=b.getShort();}
            if(type==3){byte[] sound=new byte[b.remaining()];b.get(sound);audio.add(sound);}
            if(type==5){b.getInt();int id=b.getInt();for(int n=b.get();n>0;n--,id++){int item=b.get(),who=item<3?b.getShort():0;String name=null;if(item==1){byte[] text=new byte[b.get()];b.get(text);name=new String(text,StandardCharsets.UTF_8);}int value=item==4||item==5?b.get():0;
                if(id<nextItem)continue;check(id==nextItem++,"items in order");if(item==1)heardOf.put(who,name);if(item==2)heardOf.remove(who);if(item==4)kicked=true;if(item==5)muted=value!=0;}
                host.receive(address,seal(5,new byte[0],ByteBuffer.allocate(9).putInt(nextItem).putInt(0).array(),seat.key()));}
        }
        synchronized int sounds(){return audio.size();}
        synchronized Collection<String> names(){return List.copyOf(heardOf.values());}
    }
    private static final Map<InetSocketAddress,Voice> WIRES=new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Throwable broken;
    private static void until(java.util.function.BooleanSupplier done,String what)throws Exception{long end=System.nanoTime()+3_000_000_000L;while(!done.getAsBoolean()&&broken==null&&System.nanoTime()<end)Thread.sleep(5);if(broken!=null)throw new AssertionError(what,broken);check(done.getAsBoolean(),what);}

    private static void rooms()throws Exception{
        try(var host=new SpeakHost((data,to)->{var v=WIRES.get(to);try{if(v!=null)v.take(data);}catch(Exception|AssertionError e){broken=e;}})){
            UUID a=new UUID(1,1),b=new UUID(1,2),c=new UUID(1,3);host.place(a,0,70,0);host.place(b,30,70,0);host.place(c,200,70,0);
            var near=new Voice[]{new Voice(host,host.join(a,"Аня",  "near",50,false),1),new Voice(host,host.join(b,"Борис","near",50,false),2),new Voice(host,host.join(c,"Вова","near",50,false),3)};
            for(var v:near)v.hello(v.seat.ticket());
            until(()->near[0].names().equals(List.of("Борис","Вова"))&&near[1].names().size()==2&&near[2].names().size()==2,"everybody in the room has a name");
            check(new HashSet<>(List.of(near[0].stream,near[1].stream,near[2].stream)).size()==3,"own number for everyone");
            near[0].speak(1);until(()->near[1].sounds()==1,"heard at 30 blocks");
            var sound=ByteBuffer.wrap(near[1].audio.get(0));check(sound.getShort()==near[0].stream&&sound.getShort()==1&&sound.get()==90&&(sound.get()&4)!=0&&sound.getFloat()==0&&sound.getFloat()==70&&sound.getFloat()==0&&sound.get()==1&&sound.get()==42,"place and sound arrive");
            check(near[2].sounds()==0&&near[0].sounds()==0,"not at 200 blocks and not his own voice");
            host.place(c,10,70,0);near[0].speak(2);until(()->near[2].sounds()==1&&near[1].sounds()==2,"he came closer");
            host.mute(a,true);until(()->near[0].muted,"told that he is muted");near[0].speak(3);near[1].speak(1);until(()->near[2].sounds()==2,"the others go on");check(near[1].sounds()==2,"muted");host.mute(a,false);

            var party=new Voice[]{new Voice(host,host.join(a,"Аня","party-1",0,false),4),new Voice(host,host.join(b,"Борис","party-1",0,false),5),new Voice(host,host.join(c,"Вова","party-2",0,false),6)};
            for(var v:party)v.hello(v.seat.ticket());host.place(b,9000,70,0);
            until(()->party[0].names().equals(List.of("Борис"))&&party[1].names().equals(List.of("Аня")),"a party of two");
            party[0].speak(1);until(()->party[1].sounds()==1,"a party hears at any distance");check(party[2].sounds()==0&&(party[1].audio.get(0)[5]&4)==0,"only the own party, no place");
            host.leave(a,"party-1");until(()->party[0].kicked&&party[1].names().isEmpty(),"left the party");
            near[0].speak(4);until(()->near[2].sounds()==3,"but not the people nearby");

            var echo=new Voice(host,host.join(a,"Аня","echo",0,true),7);echo.hello(echo.seat.ticket());until(()->echo.names().equals(List.of("Аня")),"echo names himself");echo.speak(1);until(()->echo.sounds()==1,"echo");
            var thief=new Voice(host,host.join(c,"Вова","near2",0,false),8);thief.hello(new byte[16]);until(()->thief.rejected==4,"wrong ticket");
            var stranger=new Voice(host,new SpeakHost.Seat(echo.seat.session()^1,echo.seat.key(),echo.seat.ticket()),9);stranger.hello(stranger.seat.ticket());until(()->stranger.rejected==1,"unknown session");
            host.leave(a,null);until(()->near[0].kicked&&near[2].names().equals(List.of("Борис")),"left the world");
            check(((Map<?,?>)host.status().get("rooms")).containsKey("near"),"status");
        }
        check(!SpeakHost.owns(new byte[]{1,0,0,0,1,0,0,0,0,0,0})&&!SpeakHost.owns(new byte[]{1,0x53}),"packets of the world stay with the world");
    }

    private static byte[] hex(String s){return HexFormat.of().parseHex(s.replace(" ",""));}
    private static void packets()throws Exception{
        var all=RustDialect.loadAll();String[] asked={"E80B 00000005 003D 00000001 01 00 00","9207 00000005 000A 00000001 01 00 00"};int[] wrapper={1129,718},answer={123,267},type={127,123};
        for(int i=0;i<2;i++){
            var in=all.get(i).incoming(wrapper[i],hex(asked[i]),new RustDialect.Peer());check(in.id()==RustVoice.JOIN_REQUEST&&in.reply()==null,"join request "+i);
            var join=RustVoice.join(in.body());check(join.number()==5&&join.channel()==RustVoice.PARTY,"party asked");
            var seat=new SpeakHost.Seat(77,new byte[16],new byte[]{9});
            var b=ByteBuffer.wrap(Wire.readFrame(Wire.input(all.get(i).voiceReply(RustVoice.reply(new RustVoice.Join(5,RustVoice.NEAR),"near","10.0.0.5:29547",seat)))));
            check(Wire.varint(b)==answer[i]&&b.getInt()==5&&b.getShort()==type[i]&&b.get()==1&&b.get()==0,"answer "+i);
            for(String text:List.of("near","local")){byte[] t=new byte[b.getShort()];b.get(t);check(new String(t).equals(text),text);}
            check(b.get()==0,"address present");byte[] t=new byte[b.getShort()];b.get(t);check(new String(t).equals("10.0.0.5:29547"),"address");
            check(b.get()==1&&b.get()==1&&b.getLong()==77&&b.getInt()==16,"no detour, session, key");b.position(b.position()+16);
            check(b.getInt()==1&&b.get()==9&&b.getInt()==1&&b.getFloat()==RustVoice.RANGE&&b.getFloat()==RustVoice.FULL&&b.getInt()==1&&!b.hasRemaining(),"kind and distances");
            check(RustVoice.current(join,"party-7",7L)&&!RustVoice.current(join,"party-7",8L)&&!RustVoice.current(join,"party-7",null),"DNS completion after party change");
            var none=ByteBuffer.wrap(RustVoice.reply(join,null,null,null));check(none.getInt()==5&&none.getShort()==127&&none.get()==1&&none.get()==1&&!none.hasRemaining(),"no room now");
        }
    }
    public static void main(String[] args)throws Exception{packets();rooms();System.out.println("Voice rooms: "+checks+" checks");System.exit(0);}
}
