package szserver.net;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import szserver.inventory.Inventory;
import szserver.world.LootMapIndex;

/** Search of dead creatures, their parts, body lifetime, the reputation bar. */
public final class BodyLootTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static byte[] body(byte[] frame)throws Exception{var in=ByteBuffer.wrap(frame);Wire.varint(in);Wire.varint(in);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));data.readUTF();return data.readAllBytes();}
    private static final class Player{final UUID id=UUID.randomUUID();double[] at={0,0,0};final List<LootTables.Drop> got=new ArrayList<>();int frames;}
    private static final class Host implements LootContainers.Host{
        final List<Integer> emptied=new ArrayList<>();boolean slow;final Deque<Runnable> saving=new ArrayDeque<>();
        public void send(Object v,byte[] frames){((Player)v).frames++;}
        public Collection<?> viewers(long chunk){return List.of();}
        public double[] position(Object v){return ((Player)v).at;}
        public UUID character(Object v){return ((Player)v).id;}
        public String faction(Object v){return "stalker";}
        public boolean carries(Object v,int item){return false;}
        public void give(Object v,LootTables.Drop d,Runnable done,Consumer<String> failed){Runnable save=()->{((Player)v).got.add(d);done.run();};if(slow)saving.add(save);else save.run();}
        public void take(Object v,int item,int count,Runnable done,Consumer<String> failed){failed.accept("no");}
        public void move(Object v,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,Consumer<String> failed){done.run();}
        public void backpack(Object v){}
        public void found(Object v,LootTables.Drop d){}
        public void say(Object v,String text){}
        public void emptied(int body){emptied.add(body);}
        public int handle(UUID object){return 1;}
        public int tick(){return 1;}public int world(){return 0;}
        public int width(int item){return 1;}public int height(int item){return 1;}public int limit(int item){return 10;}
    }
    private static byte[] search(int entity){return Wire.bytes(o->o.writeInt(entity));}
    /** Moves the item of a cell of the window into the backpack. */
    private static byte[] take(int seq,int slot){return Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(seq);o.writeByte(0);o.writeByte(0);o.writeShort(slot);o.writeByte(1);o.writeByte(0);o.writeShort(0);});}
    private static final byte[] CLOSED=Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(0);});

    private static double[] unit(double x,double y,double z){double n=Math.sqrt(x*x+y*y+z*z);return new double[]{x/n,y/n,z/n};}
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Path.of(args[0]),"bodies"),map=root.resolve("map");Files.createDirectories(map.resolve("region"));
        Files.writeString(map.resolve("registry.json"),"{\"format\":\"szserver.stalcraft-polymorphic-registry\",\"version\":1,\"build\":\"test\",\"entries\":[{\"network_id\":1,\"stable_name\":\"a\",\"behaviour\":\"static\",\"wire_profile_sha256\":\"\"}]}");
        var economy=new Economy(root);var world=new WorldLoot(root,economy);var tables=new LootTables(root,economy,n->null,p->null,null);var host=new Host();
        check(tables.number("bodyPartChance")==.2&&tables.families().containsKey("den_mutant"),"defaults");
        Files.writeString(root.resolve("loot.json"),"{\"families\":{\"house\":[]}}");var old=new LootTables(root,economy,n->null,p->null,root.resolve("loot.json"));
        check(old.families().get("house").isEmpty()&&old.families().get("den_zombie").size()==2&&old.number("bodyMinutes")==2,"a file from an older version gets the new entries");
        check(WorldLoot.tier("kordon")==1&&WorldLoot.tier("bar")==2&&WorldLoot.tier("zaton")==3&&WorldLoot.tier(null)==2,"strength by location");
        check(world.part(0,0,"unknown",new Random(1))==null,"no part for an unknown creature");

        var loot=new LootContainers(LootMapIndex.load(map,null),tables,host,null,new Random(1));var hunter=new Player();var other=new Player();
        loot.body(hunter,70,new double[]{3,0,0},BarterTreePackets.Text.literal("body"),List.of(new LootTables.Drop(5,1,0,null),new LootTables.Drop(6,1,0,null)));
        check(loot.packet(other,LootPackets.SEARCH_BODY,search(70))&&other.frames==0,"only the hunter can search it");
        hunter.at=new double[]{30,0,0};loot.packet(hunter,LootPackets.SEARCH_BODY,search(70));check(hunter.frames==0,"too far away");
        hunter.at=new double[]{1,0,0};loot.packet(hunter,LootPackets.SEARCH_BODY,search(70));check(hunter.frames==1,"window");
        loot.packet(hunter,LootPackets.MOVE,take(1,0));check(hunter.got.size()==1,"first item "+hunter.got);
        loot.packet(hunter,LootPackets.RUST_CLOSED,CLOSED);check(host.emptied.isEmpty(),"something is left");
        loot.packet(hunter,LootPackets.SEARCH_BODY,search(70));loot.packet(hunter,LootPackets.MOVE,take(2,1));loot.packet(hunter,LootPackets.RUST_CLOSED,CLOSED);
        check(hunter.got.size()==2&&host.emptied.equals(List.of(70)),"empty body goes away once "+host.emptied);
        int before=hunter.frames;loot.packet(hunter,LootPackets.SEARCH_BODY,search(70));check(hunter.frames==before,"nothing to search any more");
        // "Take all" sends every request and closes the window at once; saving an item takes a moment.
        host.slow=true;for(boolean left:new boolean[]{false,true}){
            var drops=new ArrayList<LootTables.Drop>();for(int i=0;i<5;i++)drops.add(new LootTables.Drop(20+i,1,0,null));int entity=left?81:80,had=hunter.got.size();
            loot.body(hunter,entity,new double[]{1,0,0},BarterTreePackets.Text.literal("body"),drops);loot.packet(hunter,LootPackets.SEARCH_BODY,search(entity));
            for(int i=0;i<5;i++)loot.packet(hunter,LootPackets.MOVE,take(10+i,i));if(left)loot.left(hunter);else loot.packet(hunter,LootPackets.RUST_CLOSED,CLOSED);
            while(!host.saving.isEmpty())host.saving.poll().run();
            check(hunter.got.size()-had==(left?1:5)&&host.emptied.contains(entity)==!left,(left?"a player who left takes nothing more ":"everything taken ")+(hunter.got.size()-had));
        }host.slow=false;
        var fists=new MeleeProfile(.05,.25,2,.17,0,0);for(int kind=0;kind<3;kind++){var p=GameInventory.punch(fists,kind);
            check(p.damage()>=5&&p.damage()<=15&&p.reach()==2&&p.cooldown()==.25,"a punch hurts a little "+kind);}
        // An animal 1.3 blocks ahead, aimed at its middle: fists reach it, looking past it does not.
        var animal=List.of(new szserver.world.SceneCollision.Box(.5,0,-.8,2.1,1.2,.8));double[] eye={0,1.62,0},at=unit(1.3,-.9,0);
        check(PlayerPosture.meleePoint(eye,animal,at,fists)!=null,"a punch reaches the animal under the crosshair");
        check(PlayerPosture.meleePoint(eye,animal,unit(-1,0,0),fists)==null&&PlayerPosture.meleePoint(eye,animal,unit(1,.6,0),fists)==null,"nothing behind or above is hit");
        check(!loot.campCleared(hunter,0,0,0,60,new double[]{0,0,0},true,3),"a map without reward boxes");

        var bodies=new CorpseLifecycle<String>();var rich=bodies.create(0,List.of("a"),4*CorpseLifecycle.LIFETIME_NANOS).corpse();var plain=bodies.create(0,List.of("a")).corpse();
        check(bodies.expire(CorpseLifecycle.LIFETIME_NANOS).equals(List.of(plain))&&bodies.expire(4*CorpseLifecycle.LIFETIME_NANOS).equals(List.of(rich)),"a body with loot stays longer");
        double[] zero=new double[3];byte[] full=GamePackets.animalCorpse(9,8,"dog",zero,0,zero,null,zero,true),none=GamePackets.animalCorpse(9,8,"dog",zero,0,zero,null,zero,false);int differ=0;for(int i=0;i<full.length;i++)if(full[i]!=none[i])differ++;
        check(full.length==none.length&&differ==1,"one flag");
        var bar=Wire.input(body(ZoneBannerPackets.progress(CrucialWire.Text.of("base"),10,45,CrucialWire.Text.of("one"),0,CrucialWire.Text.of("two"),50,true,300)));
        bar.readShort();check(bar.readUTF().equals("base")&&bar.readInt()==10&&bar.readInt()==45,"gained, then the points before");
        System.out.println("PASS body search, creature parts, body lifetime, reputation bar");
    }
}
