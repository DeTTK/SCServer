package szserver.net;

import com.google.gson.JsonParser;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** Scan, search, reward. The places are an optional part of the source. */
public final class SignalTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}

    /** A kit frame: class name and body. */
    record Frame(String name,byte[] body){}
    static List<Frame> frames(byte[] stream)throws Exception{
        var out=new ArrayList<Frame>();var b=ByteBuffer.wrap(stream);
        while(b.hasRemaining()){int size=Wire.varint(b)>>>1;byte[] m=new byte[size];b.get(m);var in=ByteBuffer.wrap(m);check(Wire.varint(in)==5,"by name");byte[] name=new byte[in.getShort()];in.get(name);byte[] body=new byte[in.remaining()];in.get(body);out.add(new Frame(new String(name,StandardCharsets.UTF_8),body));}
        return out;
    }
    record Seen(int state,List<UUID> ids,List<Integer> strength,List<Boolean> sure,int range,double seconds,float level,int item){}
    static Seen seen(byte[] body)throws Exception{
        var in=new DataInputStream(new java.io.ByteArrayInputStream(body));int state=in.readInt(),n=in.readInt();var ids=new ArrayList<UUID>();var strength=new ArrayList<Integer>();var sure=new ArrayList<Boolean>();
        for(int i=0;i<n;i++){ids.add(new UUID(in.readLong(),in.readLong()));for(int k=in.readInt();k>0;k--){check(in.readByte()==0,"plain text");in.readByte();check(!in.readUTF().isEmpty(),"words");}strength.add(in.readInt());sure.add(in.readByte()==1);in.readUTF();}
        var s=new Seen(state,ids,strength,sure,in.readInt(),in.readDouble(),in.readFloat(),in.readInt());check(in.available()==0,"state: bytes left");return s;
    }
    static final String STATE="1043653692",ENTRY="448040550",SCAN="681086131",TARGET="1856955257",TASK="272757592",NO_TASK="1767382488",SOUND="91356435";

    static final class World implements Signals.Host {
        final Map<Object,double[]> at=new HashMap<>();final Map<Object,Signals.Scanner> scanner=new HashMap<>();final Map<Object,Signals.Detector> detector=new HashMap<>();
        final Map<Object,List<Frame>> sent=new HashMap<>();final List<String> said=new ArrayList<>();final List<Integer> answers=new ArrayList<>();
        final List<Signals.Place> revealed=new ArrayList<>(),rewarded=new ArrayList<>();Consumer<Object> box;boolean refuse,broken,empty;double worn;long now=1_000_000;
        public void send(Object v,byte[] f){try{sent.computeIfAbsent(v,k->new ArrayList<>()).addAll(frames(f));}catch(Exception e){throw new RuntimeException(e);}}
        public double[] position(Object v){return at.get(v);}
        public UUID character(Object v){return UUID.nameUUIDFromBytes(v.toString().getBytes());}
        public Signals.Scanner scanner(Object v){return scanner.get(v);}
        public Signals.Detector detector(Object v){return detector.get(v);}
        public void spend(Object v,Signals.Scanner s,double e,Runnable done,Consumer<String> failed){if(broken){failed.accept("no");return;}scanner.put(v,new Signals.Scanner(s.item(),s.id(),s.used()+e));done.run();}
        public void wear(Object v,Signals.Detector d){worn+=d.wear();}
        public boolean reveal(Object v,Signals.Place p,long until,Consumer<Object> taken){if(refuse)return false;revealed.add(p);box=taken;return true;}
        public void say(Object v,String t){said.add(t);}
        public boolean usable(Signals.Place p){return !empty;}
        public void answer(Object v,UUID s,int r){answers.add(r);}
        public void taken(Object v,Signals.Place p){rewarded.add(p);}
        List<Frame> take(Object v){var l=sent.remove(v);return l==null?List.of():l;}
        Frame last(List<Frame> l,String name){Frame f=null;for(var x:l)if(x.name.equals(name))f=x;return f;}
    }
    static byte[] uuid(UUID id){return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();}
    static byte[] number(int n){return ByteBuffer.allocate(4).putInt(n).array();}
    static Signals.Place place(int n,double x,double z,String kind,int group){return new Signals.Place(new UUID(1,n),x,70,z,kind,"map: bar_signal_loot","Лес","les","bar_signal_loot","signal",3,group);}

    static final String CONFIG="[{'type':'scanner','item_id':10500,'level':'low','max_energy':1000,'scan_energy':100,'scan_range':250,'scan_time_sec':20},{'type':'scanner','item_id':10501,'level':'middle','max_energy':1200,'scan_energy':[100,200],'scan_range':[150,250],'scan_time_sec':20},"
        +"{'type':'signal_detector','item_id':10001,'range':80,'signal_energy':3},{'type':'signal_detector','item_id':9998,'durability':50},{'type':'game_object'}]";
    static final UUID SAK=new UUID(7,7);
    static Signals.Rules all(){return Signals.Rules.parse(JsonParser.parseString("{'share':1,'nearest':0}").getAsJsonObject());}

    public static void main(String[] args)throws Exception{
        Path file=Path.of("server/src/main/resources/szserver/net/signal-places.txt");if(Files.isRegularFile(file))args=new String[]{file.toString()};
        packets();data(args.length>0?Path.of(args[0]):null);wholeWay();refusals();ends();again();spawning();if(args.length>0)realPlaces(Path.of(args[0]));
        System.out.println("SignalTests: "+checks+" checks passed");
    }

    private static void packets()throws Exception{
        UUID a=new UUID(1,2),b=new UUID(3,4);
        check(a.equals(SignalPackets.chosen(uuid(a),List.of(a))),"one id");check(a.equals(SignalPackets.chosen(Wire.concat(uuid(SAK),uuid(a)),List.of(a,b))),"scanner first");
        check(a.equals(SignalPackets.chosen(Wire.concat(uuid(a),uuid(SAK)),List.of(a,b))),"signal first");check(SignalPackets.chosen(uuid(b),List.of(a))==null,"unknown id");check(SignalPackets.chosen(new byte[7],List.of(a))==null,"wrong size");
        check(SignalPackets.rangeIndex(number(1))==1&&SignalPackets.rangeIndex(Wire.concat(uuid(SAK),number(2)))==2&&SignalPackets.rangeIndex(new byte[3])==-1,"range index");
        byte[] fresh={0,0,0,0,1,9,8,7},used=SignalPackets.withUsed(fresh,250,SAK),again=SignalPackets.withUsed(used,300,SAK);
        check(SignalPackets.used(fresh)==0&&SignalPackets.used(used)==250&&SignalPackets.used(again)==300,"used energy");check(used.length==fresh.length+16&&again.length==used.length&&again[again.length-1]==7,"rest of the state kept");
        check(Arrays.equals(SignalPackets.withUsed(again,0,null),fresh),"state back");
        var none=frames(SignalPackets.tracked(null,List.of())).get(0);check(none.name.equals(TARGET)&&none.body.length==5&&none.body[0]==0,"no target");
        check(frames(SignalPackets.tracked(new double[]{1,2,3},List.of(new SignalPackets.Mark(4,5)))).get(0).body.length==1+12+4+8,"target");
    }
    private static void data(Path tsv)throws Exception{
        var items=JsonParser.parseString(CONFIG).getAsJsonArray();var devices=Signals.devices(items);var detectors=Signals.detectors(items);
        check(devices.size()==2&&devices.get(10501).level()==1&&devices.get(10501).cost()[1]==200&&devices.get(10500).range()[0]==250,"scanners");check(devices.get(10501).clamp(9)==1&&devices.get(10500).clamp(1)==0&&devices.get(10500).clamp(-1)==0,"clamped range");
        check(detectors.size()==1&&detectors.get(10001).wear()==3,"detectors");
        if(tsv==null)return;var places=Signals.places(Files.readString(tsv));var kinds=new TreeMap<String,Integer>();for(var p:places)kinds.merge(p.kind(),1,Integer::sum);
        check(kinds.get("box")==141&&kinds.get("dig")>150&&kinds.get("stash")>50,"kinds "+kinds);check(places.stream().map(Signals.Place::id).distinct().count()==places.size(),"ids once");
        for(var p:places)check(Signals.morse(p).matches("[а-я ]+"),"morse "+p);
        System.out.println("places "+kinds);
    }
    /** From the wheel to the box with the middle scanner. */
    private static void wholeWay()throws Exception{
        var w=new World();var places=new ArrayList<Signals.Place>();for(int i=1;i<=6;i++)places.add(place(i,i*35,0,"box",i));places.add(place(9,1000,0,"box",9));
        var s=new Signals(w,places,Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),all(),()->w.now,new Random(5));String me="a";
        w.at.put(me,new double[]{0,70,0});
        check(s.packet(me,SignalPackets.OPEN,number(10501))&&w.take(me).isEmpty(),"asked before the device is chosen");
        w.scanner.put(me,new Signals.Scanner(10501,SAK,0));s.selected(me,false);var first=seen(w.last(w.take(me),STATE).body);
        check(first.state==0&&first.ids.isEmpty()&&first.item==10501&&first.seconds==-1&&first.level==1,"window: "+first);
        s.selected(me,false);check(w.take(me).isEmpty(),"opened once");
        s.packet(me,SignalPackets.START,number(1));var sent=w.take(me);var scan=seen(w.last(sent,STATE).body);
        check(scan.state==1&&scan.range==1&&scan.seconds==20&&w.last(sent,SCAN).body[0]==1&&w.scanner.get(me).used()==200&&w.answers.equals(List.of(SignalPackets.SUCCESS)),"scan running "+scan);
        s.packet(me,SignalPackets.START,Wire.concat(uuid(SAK),number(0)));check(w.answers.get(1)==SignalPackets.ALREADY_ACTIVE&&w.scanner.get(me).used()==200,"one scan at a time");
        int entries=0;for(int i=0;i<19;i++){w.now+=1000;s.tick(List.of(me));for(var f:w.take(me)){check(f.name.equals(ENTRY),"only entries while scanning");entries++;}}
        check(entries==4,"listed one by one: "+entries);w.now+=1000;s.tick(List.of(me));sent=w.take(me);var done=seen(w.last(sent,STATE).body);
        check(done.state==2&&done.ids.size()==4&&done.sure.stream().allMatch(x->x)&&w.last(sent,SCAN).body[0]==0,"scan finished "+done);
        s.packet(me,SignalPackets.OPEN,number(10501));check(seen(w.last(w.take(me),STATE).body).ids.equals(done.ids),"the list is kept");
        s.packet(me,SignalPackets.SEARCH,Wire.concat(uuid(SAK),uuid(done.ids.get(2))));sent=w.take(me);var target=ByteBuffer.wrap(w.last(sent,TARGET).body);
        check(target.get()==1,"target present");float x=target.getFloat();check(x>=35&&x<=210&&w.last(sent,TASK)!=null,"target "+x);
        w.scanner.remove(me);w.at.put(me,new double[]{x-3,71,1});w.now+=1000;s.tick(List.of(me));var lines=w.last(w.take(me),TASK);
        check(lines!=null&&new String(lines.body,StandardCharsets.UTF_8).contains(Signals.HINT)&&w.revealed.isEmpty(),"needs the detector");
        w.detector.put(me,new Signals.Detector(10001,80,3));w.now+=1000;s.tick(List.of(me));sent=w.take(me);
        check(w.revealed.size()==1&&w.revealed.get(0).x()==x&&w.worn==3&&w.last(sent,TARGET).body[0]==0&&w.last(sent,SOUND)!=null&&w.last(sent,TASK)!=null,"arrived");
        w.box.accept(me);check(w.rewarded.size()==1&&w.last(w.take(me),NO_TASK)!=null,"reward");
        // The used place is not offered again.
        w.scanner.put(me,new Signals.Scanner(10501,SAK,0));for(int round=0;round<5;round++){w.scanner.put(me,new Signals.Scanner(10501,SAK,0));s.packet(me,SignalPackets.START,number(1));w.now+=21_000;s.tick(List.of(me));
            for(UUID id:seen(w.last(w.take(me),STATE).body).ids){s.packet(me,SignalPackets.SEARCH,uuid(id));check(ByteBuffer.wrap(w.last(w.take(me),TARGET).body).getFloat(1)!=x,"used place offered again");}}
    }
    private static void refusals()throws Exception{
        var w=new World();var s=new Signals(w,List.of(place(1,100,0,"dig",1)),Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),all(),()->w.now,new Random(1));String me="a";w.at.put(me,new double[]{0,70,0});
        s.packet(me,SignalPackets.START,number(0));check(w.answers.equals(List.of(SignalPackets.UNKNOWN_ERROR))&&w.take(me).isEmpty(),"no scanner");
        w.scanner.put(me,new Signals.Scanner(10500,SAK,950));s.packet(me,SignalPackets.START,number(0));check(w.answers.get(1)==SignalPackets.LOW_BATTERY&&w.said.contains(Signals.EMPTY)&&seen(w.last(w.take(me),STATE).body).state==0,"battery");
        w.scanner.put(me,new Signals.Scanner(10500,SAK,0));w.broken=true;s.packet(me,SignalPackets.START,number(0));check(w.answers.get(2)==SignalPackets.UNKNOWN_ERROR&&w.take(me).isEmpty(),"item not changed");w.broken=false;
        s.packet(me,SignalPackets.START,number(1));var scan=seen(w.last(w.take(me),STATE).body);check(scan.range==0&&scan.state==1,"second radius of a scanner with one radius");
        w.now+=5000;s.tick(List.of(me));check(w.take(me).isEmpty(),"the simple scanner lists nothing while scanning");
        s.packet(me,SignalPackets.STOP,new byte[0]);var sent=w.take(me);check(w.last(sent,SCAN).body[0]==0&&seen(w.last(sent,STATE).body).state==0,"stopped");
        s.packet(me,SignalPackets.SEARCH,uuid(new UUID(5,5)));check(w.said.contains(Signals.GONE)&&w.take(me).isEmpty(),"unknown signal");
        s.packet(me,SignalPackets.START,number(0));w.take(me);w.scanner.put(me,new Signals.Scanner(10500,new UUID(8,8),0));w.now+=1000;s.tick(List.of(me));check(w.last(w.take(me),SCAN).body[0]==0,"other scanner ends the scan");
        w.at.put(me,new double[]{5000,70,0});s.packet(me,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(me));var none=seen(w.last(w.take(me),STATE).body);
        check(none.state==2&&none.ids.isEmpty()&&none.level==0&&w.said.contains(Signals.NONE),"nothing found");
        w.at.put(me,new double[]{0,70,0});w.empty=true;s.packet(me,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(me));check(seen(w.last(w.take(me),STATE).body).ids.isEmpty(),"places dug out");
        check(!s.packet(me,1,new byte[0]),"other packets");
    }
    private static void ends()throws Exception{
        var w=new World();var s=new Signals(w,List.of(place(1,100,0,"dig",1),place(2,180,0,"box",2)),Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),all(),()->w.now,new Random(1));String me="a",friend="b";
        for(String v:List.of(me,friend)){w.at.put(v,new double[]{0,70,0});w.scanner.put(v,new Signals.Scanner(10500,SAK,0));w.detector.put(v,new Signals.Detector(10001,80,3));}
        for(int round=0;round<3;round++){
            s.packet(me,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(me));var list=seen(w.last(w.take(me),STATE).body);check(list.ids.size()==2,"two signals, round "+round);s.packet(me,SignalPackets.SEARCH,uuid(list.ids.get(0)));w.take(me);
            if(round==0){w.now+=31*60_000;s.tick(List.of(me));var sent=w.take(me);check(w.last(sent,TARGET).body[0]==0&&w.last(sent,NO_TASK)!=null&&w.said.contains(Signals.LOST),"time over");}
            if(round==1){s.left(me);s.joined(me);check(w.last(w.take(me),TARGET).body[0]==1,"target after joining again");s.packet(me,SignalPackets.RESET,uuid(SAK));var sent=w.take(me);check(w.last(sent,TARGET).body[0]==0&&seen(w.last(sent,STATE).body).state==0,"reset");}
            if(round==2){s.packet(me,SignalPackets.STOP,uuid(SAK));check(w.last(w.take(me),TARGET).body[0]==0,"stop gives up the tracked signal");}
        }
        // Both players can take the same signal, each with an own reward.
        for(String v:List.of(me,friend)){s.packet(v,SignalPackets.START,number(0));}w.now+=20_000;s.tick(List.of(me,friend));
        for(String v:List.of(me,friend)){var list=seen(w.last(w.take(v),STATE).body);for(UUID id:list.ids){s.packet(v,SignalPackets.SEARCH,uuid(id));if(ByteBuffer.wrap(w.last(w.take(v),TARGET).body).getFloat(1)==100)break;}w.at.put(v,new double[]{100,70,1});}
        w.now+=1000;s.tick(List.of(me));var mine=w.box;w.now+=1000;s.tick(List.of(friend));var theirs=w.box;check(w.revealed.size()==2,"both arrived");mine.accept(me);theirs.accept(friend);check(w.rewarded.size()==2,"both rewarded");
        // Not possible to show the place, and nobody takes the reward.
        w.refuse=true;w.at.put(me,new double[]{0,70,0});w.said.clear();s.packet(me,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(me));var list=seen(w.last(w.take(me),STATE).body);check(list.ids.size()==1,"one left for this player");
        s.packet(me,SignalPackets.SEARCH,uuid(list.ids.get(0)));w.at.put(me,new double[]{180,70,1});w.now+=1000;s.tick(List.of(me));check(w.said.contains(Signals.LOST)&&w.last(w.take(me),NO_TASK)!=null,"place refused");
    }
    /** The place comes back after its rest, but for the player who took it only after the longer cooldown. */
    private static void again()throws Exception{
        var w=new World();var s=new Signals(w,List.of(place(1,100,0,"box",1)),Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),all(),()->w.now,new Random(1));
        for(String v:List.of("a","b")){w.at.put(v,new double[]{0,70,0});w.scanner.put(v,new Signals.Scanner(10500,SAK,0));w.detector.put(v,new Signals.Detector(10001,80,3));}
        var list=scan(w,s,"a");s.packet("a",SignalPackets.SEARCH,uuid(list.get(0)));w.at.put("a",new double[]{100,70,0});w.now+=1000;s.tick(List.of("a"));w.box.accept("a");w.at.put("a",new double[]{0,70,0});
        check(scan(w,s,"b").isEmpty(),"the place rests for everybody");w.now+=20*60_000;check(scan(w,s,"b").size()==1&&scan(w,s,"a").isEmpty(),"cooldown of the player");w.now+=75*60_000;
        boolean back=false;for(int i=0;i<5&&!back;i++){w.scanner.put("a",new Signals.Scanner(10500,SAK,0));back=scan(w,s,"a").size()==1;w.now+=5*60_000;}check(back,"offered again after the cooldown");
    }
    private static List<UUID> scan(World w,Signals s,String v)throws Exception{s.packet(v,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(v));return seen(w.last(w.take(v),STATE).body).ids;}
    private static void spawning()throws Exception{
        var w=new World();var places=new ArrayList<Signals.Place>();for(int i=1;i<=20;i++){places.add(place(i,i*100,0,"box",i));places.add(place(100+i,i*100+5,0,"box",i));}places.add(place(900,0,500,"stash",50));
        var s=new Signals(w,places,Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),Signals.Rules.DEFAULT,()->w.now,new Random(3));
        var first=s.around(0,0);check(first.size()==7,"a third of the groups: "+first.size());check(first.stream().map(Signals.Place::group).distinct().count()==7&&first.stream().noneMatch(p->p.kind().equals("stash")),"one per group, no stash bags");
        for(int i=1;i<first.size();i++)check(first.get(i-1).x()<=first.get(i).x(),"nearest first");
        w.now+=100*60_000;var later=s.around(0,0);check(later.size()==7&&!new HashSet<>(first).equals(new HashSet<>(later)),"moved after their time");
        s.rules(Signals.Rules.parse(JsonParser.parseString("{'share':0,'stashes':true}").getAsJsonObject()));check((int)s.status().get("groups")==21,"stashes switched on");
    }
    /** Scans at every real place: each location with places must give signals. */
    private static void realPlaces(Path tsv)throws Exception{
        var w=new World();var places=Signals.places(Files.readString(tsv));var s=new Signals(w,places,Signals.devices(JsonParser.parseString(CONFIG).getAsJsonArray()),Signals.Rules.DEFAULT,()->w.now,new Random(11));
        var hits=new TreeMap<String,int[]>();int n=0;
        for(var p:places){if(p.kind().equals("stash"))continue;String me="p"+n++;w.at.put(me,new double[]{p.x()+30,p.y(),p.z()});w.scanner.put(me,new Signals.Scanner(10500,SAK,0));s.packet(me,SignalPackets.START,number(0));w.now+=20_000;s.tick(List.of(me));
            int found=seen(w.last(w.take(me),STATE).body).ids.size();var h=hits.computeIfAbsent(p.location(),k->new int[3]);h[0]++;h[1]+=found;if(found>0)h[2]++;}
        hits.forEach((k,h)->{System.out.println(String.format(Locale.ROOT,"%-9s %3d scans, %3d%% with a signal, %.1f per scan",k,h[0],100*h[2]/h[0],(double)h[1]/h[0]));check(h[2]>0,"no signal ever in "+k);});
        System.out.println(s.status());
    }
}
