package szserver.net;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import szserver.inventory.Inventory;
import szserver.world.*;

/** Metal detector and buried stashes. */
public final class DigTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static final class Host implements LootContainers.Host{
        double[] at={0,0,0};boolean detector=true;final List<Double> beeps=new ArrayList<>();final List<String> states=new ArrayList<>();int given,windows,gone,boxes;UUID box;
        public void send(Object v,byte[] frames){
            var all=ByteBuffer.wrap(frames);
            while(all.hasRemaining())try{
                int length=Wire.varint(all)>>>1,end=all.position()+length;if(Wire.varint(all)!=5){all.position(end);continue;}
                byte[] body=Arrays.copyOfRange(frames,all.position(),end);all.position(end);var in=Wire.input(body);
                switch(in.readUTF()){
                    case LootPackets.DIG->{in.readLong();states.add(in.readLong()+":"+in.readInt());}
                    case LootPackets.OBJECT_ADD->added(body);
                    case LootPackets.OBJECT_KILL->gone++;
                    case LootPackets.OPEN_LOOT->windows++;
                    default->{}
                }
            }catch(IOException e){throw new AssertionError(e);}
        }
        private void added(byte[] frame){
            boxes++;String text=new String(frame,java.nio.charset.StandardCharsets.ISO_8859_1);int at=text.indexOf("Owner");check(at>0&&text.startsWith("Digger",at+7),"name of the owner");
            var id=new szserver.world.SceneObject("mining_box",record(frame));box=id.identity();check(id.x()==0,"where the stash was");
            int life=text.indexOf("ExpiredAt");long left=ByteBuffer.wrap(frame).getLong(life+9)-System.currentTimeMillis();check(left>590_000&&left<=600_000,"ten minutes "+left);
        }
        public String name(Object v){return "Digger";}
        public void detector(Object v,double[] target){beeps.add(target==null?null:target[0]);}
        public Collection<?> viewers(long chunk){return List.of("p");}
        public double[] position(Object v){return at;}
        public UUID character(Object v){return v.equals("p")?new UUID(1,1):new UUID(2,2);}
        public String faction(Object v){return "stalker";}
        int hands=2;public boolean carries(Object v,int item){return detector&&item==10050;}public int detecting(Object v,int item){return carries(v,item)?hands:0;}
        public void give(Object v,List<LootTables.Drop> d,Runnable done,Consumer<String> failed){given++;done.run();}
        public void take(Object v,int item,int count,Runnable done,Consumer<String> failed){}
        public void move(Object v,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,Consumer<String> failed){}
        public void backpack(Object v){}
        public void say(Object v,String text){}
        public int entity(){return 1;}
        public void release(int entity){}
        public void emptied(int body){}
        public int handle(UUID object){return 1;}
        public int tick(){return 1;}public int world(){return 0;}
        public int width(int item){return 1;}public int height(int item){return 1;}public int limit(int item){return 10;}
    }
    private static byte[] id(int n){return Wire.bytes(o->LootPackets.uuid(o,new UUID(0,n)));}
    private static byte[] take(int seq,int slot){return Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(seq);o.writeByte(0);o.writeByte(0);o.writeShort(slot);o.writeByte(1);o.writeByte(0);o.writeShort(0);});}
    /** The object inside S2C 1860: the last bytes from its registry marker on. */
    private static byte[] record(byte[] frame){int at=14;while(true){try{var o=ByteBuffer.wrap(frame,at,frame.length-at).slice();byte[] rest=new byte[o.remaining()-8];o.getShort();o.getLong();ByteBuffer.wrap(rest).putShort((short)1);o.get(rest,2,rest.length-2);
        if(szserver.world.SceneObject.prefix(rest).identity().version()==4)return rest;}catch(RuntimeException no){/* next */}at++;}}
    private static List<String> drain(List<String> l){var c=List.copyOf(l);l.clear();return c;}

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("dig");
        for(var f:Map.of("assets/bundle/items_origins.json","{}","assets/bundle/filler_drop_groups.json","{}","assets/customitems/loot/none.json","{\"stash\":[[{\"stack\":{\"id\":\"5\"}}],[{\"stack\":{\"id\":\"6\"}}]]}",
            "assets/stalker/mine_presets.json","{\"field\":{\"allowedDetectors\":[10050,10052],\"spawnRateSec\":60,\"stashLootId\":\"stash\",\"loot\":{}},\"quest\":{\"allowedDetectors\":[10050]}}").entrySet()){
            Path p=root.resolve(f.getKey());Files.createDirectories(p.getParent());Files.writeString(p,f.getValue());}
        var tables=new LootTables(root,new Economy(root),n->null,p->null,null);check(tables.digOpen("field")&&!tables.digOpen("quest"),"quest stashes stay closed");
        var host=new Host();var loot=new LootContainers(RewardMapFixture.buried("field",0,13),tables,host,null,new Random(1));long now=System.currentTimeMillis()-4400;
        host.at=new double[]{40,0,0};loot.tick(List.of("p"),now);check(host.beeps.isEmpty(),"nothing in reach");
        host.at=new double[]{7,0,0};loot.tick(List.of("p"),now+=1100);check(host.beeps.equals(List.of(13d)),"nearest stash "+host.beeps);
        host.at=new double[]{6,0,0};loot.tick(List.of("p"),now+=1100);check(host.beeps.size()==1,"half a block nearer does not turn the arrow around");
        check(host.states.isEmpty(),"still buried "+host.states);
        host.at=new double[]{3,0,0};loot.tick(List.of("p"),now+=1100);check(host.beeps.equals(List.of(13d,0d)),"the other one is clearly nearer "+host.beeps);
        check(drain(host.states).equals(List.of("10:"+LootPackets.DISCOVERED)),"shows itself");
        loot.tick(List.of("p"),now+=3500);check(drain(host.states).equals(List.of("10:"+LootPackets.DISCOVERED)),"told again for a client that was loading");
        host.at=new double[]{20,0,0};loot.tick(List.of("p"),now+=2000);check(drain(host.states).equals(List.of("10:"+LootPackets.HIDDEN)),"buried again, no late reminder");
        loot.packet("p",LootPackets.DIG_DONE,id(10));check(host.given==0,"too far away");
        host.at=new double[]{1,0,0};loot.tick(List.of("p"),now+=1100);host.states.clear();host.beeps.clear();
        loot.packet("p",LootPackets.DIG_DONE,id(10));check(drain(host.states).equals(List.of("10:"+LootPackets.MINED))&&host.boxes==1&&host.given==0,"a box instead of the heap, nothing in the backpack yet");
        loot.packet("p",LootPackets.DIG_DONE,id(10));check(host.states.isEmpty()&&host.boxes==1,"only once");
        byte[] box=Wire.bytes(o->LootPackets.uuid(o,host.box));loot.packet("other",LootPackets.INTERACT,box);check(host.windows==0,"only for the digger");
        loot.packet("p",LootPackets.INTERACT,box);check(host.windows==1,"opens");
        loot.packet("p",LootPackets.MOVE,take(1,0));loot.packet("p",LootPackets.MOVE,take(2,1));loot.packet("p",LootPackets.RUST_CLOSED,Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(0);}));check(host.given==2&&host.gone==1,"empty box goes away "+host.given+" "+host.gone);
        loot.packet("p",LootPackets.DIG_STATUS,id(10));check(drain(host.states).equals(List.of("10:"+LootPackets.MINED)),"a client that asks gets the state");
        int[] signals={0};check(loot.signal("p",new UUID(0,10),"signal",List.of(new LootTables.Drop(7,1,0,null)),0,System.currentTimeMillis()+60_000,v->signals[0]++),"signal at a stash somebody dug out");
        check(drain(host.states).equals(List.of("10:"+LootPackets.DISCOVERED)),"shown to its finder");loot.packet("other",LootPackets.DIG_DONE,id(10));check(host.boxes==1,"nobody else digs it");
        loot.packet("p",LootPackets.DIG_DONE,id(10));check(host.boxes==2&&signals[0]==0&&drain(host.states).equals(List.of("10:"+LootPackets.MINED)),"box of the signal");
        loot.packet("p",LootPackets.INTERACT,Wire.bytes(o->LootPackets.uuid(o,host.box)));loot.packet("p",LootPackets.INTERACT,Wire.bytes(o->LootPackets.uuid(o,host.box)));check(signals[0]==1,"counts once, when it is opened");
        loot.tick(List.of("p"),now+=1100);check(host.beeps.size()==1&&host.beeps.get(0)==null,"silent, the other one is 12 blocks away "+host.beeps);
        host.detector=false;host.at=new double[]{13,0,0};loot.tick(List.of("p"),now+=1100);check(host.beeps.size()==1&&host.states.isEmpty(),"no detector, no stash "+host.beeps+host.states);
        host.detector=true;host.beeps.clear();host.at=new double[]{33,0,0};loot.tick(List.of("p"),now+=1100);check(host.beeps.isEmpty(),"in the hands it reaches 10 blocks");
        host.hands=1;loot.tick(List.of("p"),now+=1100);check(host.beeps.equals(List.of(13d)),"in the backpack 25 "+host.beeps);host.hands=0;loot.tick(List.of("p"),now+=1100);check(host.beeps.size()==2&&host.beeps.get(1)==null,"empty battery");

        // The Rust client gets the target of the detector.
        var target=Map.<Integer,byte[]>of(GameServer.DETECTOR_TARGET,Wire.bytes(o->{o.writeFloat(1);o.writeFloat(2);o.writeFloat(3);}));
        var absent=new HashMap<Integer,byte[]>();absent.put(GameServer.DETECTOR_TARGET,null);
        for(var build:RustDialect.loadAll()){
            var in=ByteBuffer.wrap(build.outgoing(GamePackets.attributes(5,0,target),new RustDialect.Peer()));in.position(in.limit()-12);
            check(in.getFloat()==1&&in.getFloat()==2&&in.getFloat()==3,"three floats arrive");
            var none=build.outgoing(GamePackets.attributes(5,0,absent),new RustDialect.Peer());check(none[none.length-1]==1,"no target");
        }
        System.out.println("DigTests OK");
    }
}
