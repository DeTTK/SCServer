package szserver.net;

import com.google.gson.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import szserver.inventory.Inventory;
import szserver.world.LootMapIndex;
import szserver.world.RewardMapFixture;

/** Search of dead creatures, their parts, body lifetime, the reputation bar. */
public final class BodyLootTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static byte[] body(byte[] frame)throws Exception{var in=ByteBuffer.wrap(frame);Wire.varint(in);Wire.varint(in);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));data.readUTF();return data.readAllBytes();}
    private static final class Player{final UUID id=UUID.randomUUID();double[] at={0,0,0};final List<LootTables.Drop> got=new ArrayList<>();int frames;}
    private static final class Host implements LootContainers.Host{
        final List<Integer> emptied=new ArrayList<>();boolean slow,full;final Deque<Runnable> saving=new ArrayDeque<>();
        int additions;List<Player> viewers=List.of();
        public void send(Object v,byte[] frames){
            ((Player)v).frames++;var buf=ByteBuffer.wrap(frames);
            try{Wire.varint(buf);if(Wire.varint(buf)==5&&Wire.input(Arrays.copyOfRange(frames,buf.position(),frames.length)).readUTF().equals(LootPackets.OBJECT_ADD))additions++;}
            catch(Exception e){throw new AssertionError(e);}
        }
        public Collection<?> viewers(long chunk){return viewers;}
        public double[] position(Object v){return ((Player)v).at;}
        public UUID character(Object v){return ((Player)v).id;}
        public String faction(Object v){return "stalker";}
        public boolean carries(Object v,int item){return item==99;}
        public void give(Object v,List<LootTables.Drop> d,Runnable done,Consumer<String> failed){Runnable save=()->{if(full){failed.accept("inventory_full");return;}((Player)v).got.addAll(d);done.run();};if(slow)saving.add(save);else save.run();}
        public void take(Object v,int item,int count,Runnable done,Consumer<String> failed){
            check(item==99&&count==1,"one key per unlock");
            saving.add(()->{if(full)failed.accept("no");else done.run();});
        }
        public void move(Object v,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,Consumer<String> failed){done.run();}
        public void backpack(Object v){}
        public void say(Object v,String text){}
        int bags=70;final List<Integer> released=new ArrayList<>();
        public int entity(){return ++bags;}
        public void release(int entity){released.add(entity);}
        public void emptied(int body){emptied.add(body);}
        public int handle(UUID object){return 1;}
        public int tick(){return 1;}public int world(){return 0;}
        public int width(int item){return 1;}public int height(int item){return 1;}public int limit(int item){return 10;}
    }
    private static byte[] interact(UUID id){return Wire.bytes(o->LootPackets.uuid(o,id));}
    private static LivingWorld.Cleared clear(String id){
        var at=new szserver.world.World.Vec(0,0,0);
        return new LivingWorld.Cleared(new WorldCamps.Den(id,"Dogs",WorldCamps.Kind.MUTANT,"dog",at,2,6,"bar",false),at,3);
    }
    private static byte[] search(int entity){return Wire.bytes(o->o.writeInt(entity));}
    /** Moves the item of a cell of the window into the backpack. */
    private static byte[] take(int seq,int slot){return Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(seq);o.writeByte(0);o.writeByte(0);o.writeShort(slot);o.writeByte(1);o.writeByte(0);o.writeShort(0);});}
    private static final byte[] CLOSED=Wire.bytes(o->{o.writeShort(LootPackets.WINDOW);o.writeShort(0);});

    private static double[] unit(double x,double y,double z){double n=Math.sqrt(x*x+y*y+z*z);return new double[]{x/n,y/n,z/n};}
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Path.of(args[0]),"bodies"),map=root.resolve("map");Files.createDirectories(map.resolve("region"));
        Files.writeString(map.resolve("registry.json"),"{\"format\":\"szserver.stalcraft-polymorphic-registry\",\"version\":1,\"build\":\"test\",\"entries\":[{\"network_id\":1,\"stable_name\":\"a\",\"behaviour\":\"static\",\"wire_profile_sha256\":\"\"}]}");
        for(long until:new long[]{0,1_800_000_000_000L}){
            var in=Wire.input(body(LootPackets.open(BarterTreePackets.Text.literal("test"),8,3,43,until)));
            check(in.readBoolean()&&in.readBoolean()&&in.readBoolean()&&in.readBoolean()==(until==0),"loot flags");
            if(until>0)check(in.readLong()*1000+in.readInt()/1_000_000==until,"expiry");
            check(in.readInt()==8&&in.readInt()==3&&in.readByte()==0&&in.readByte()==-1&&in.readUTF().equals("test"),"loot title");
            check(!in.readBoolean(),"native tab descriptor must not be null");
            for(int i=0;i<3;i++)check(in.readByte()==0&&in.readByte()==-1&&in.readUTF().equals(i==1?"test":""),"native loot heading");
            check(in.readBoolean()&&in.readInt()==43&&in.available()==0,"no icon, correct window id");
        }
        var economy=new Economy(root);var world=new WorldLoot(root,economy);var tables=new LootTables(root,economy,n->null,p->null,null);var host=new Host();
        check(tables.number("bodyPartChance")==.2&&tables.families().containsKey("den_mutant"),"defaults");
        Files.writeString(root.resolve("loot.json"),"{\"families\":{\"house\":[]}}");var old=new LootTables(root,economy,n->null,p->null,root.resolve("loot.json"));
        check(old.families().get("house").isEmpty()&&old.families().get("den_zombie").size()==2&&old.number("bodyMinutes")==2,"a file from an older version gets the new entries");
        Files.writeString(root.resolve("loot.json"),"""
            {"enabled":false,"bodyMinutes":null,"bodyPartChance":-0.1,"campChestMinutes":"oops",
             "families":{"house":[],"den_zombie":null,"den_mutant":[{"from":"filler:@mob","times":2147483647}]}}
            """);
        old.loadSettings(root.resolve("loot.json"));
        check(!old.flag("enabled")&&old.number("bodyPartChance")==.2&&old.number("bodyMinutes")==2
            &&old.number("campChestMinutes")==10,"invalid loot settings cannot break kills or override the enabled flag");
        check(old.families().get("house").isEmpty()&&old.families().get("den_mutant").size()==2&&old.families().get("den_zombie").size()==2,"only malformed rules reset");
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
        // "Take all" closes the UI before the asynchronous give callback. Despawn, quit or death may follow.
        host.slow=true;
        for(int mode=0;mode<5;mode++){
            int entity=90+mode,had=hunter.got.size();
            hunter.at=new double[]{1,0,0};
            loot.body(hunter,entity,hunter.at,BarterTreePackets.Text.literal("body"),List.of(new LootTables.Drop(25,1,0,null),new LootTables.Drop(26,1,0,null)));
            loot.packet(hunter,LootPackets.SEARCH_BODY,search(entity));
            for(int i=0;i<2;i++)loot.packet(hunter,LootPackets.MOVE,take(20+i,i));
            if(mode!=1)loot.packet(hunter,LootPackets.SCREEN_CLOSED,new byte[0]);
            int sent=hunter.frames;
            switch(mode){
                case 0->loot.left(hunter);
                case 1->loot.bodyGone(entity);
                case 2->loot.close(hunter);
                case 3->hunter.at=new double[]{40,0,0};
                case 4->host.full=true;
            }
            while(!host.saving.isEmpty())host.saving.poll().run();
            check(hunter.got.size()-had==(mode==4?0:1)&&!host.emptied.contains(entity),"queued takes survived invalidation "+mode);
            if(mode==0)check(hunter.frames==sent,"no packets sent to a retired session");
            if(mode==1){loot.packet(hunter,LootPackets.MOVE,take(22,1));check(host.saving.isEmpty(),"expired corpse window");}
            if(mode==4){
                host.full=false;loot.packet(hunter,LootPackets.SEARCH_BODY,search(entity));
                for(int i=0;i<2;i++)loot.packet(hunter,LootPackets.MOVE,take(30+i,i));
                loot.packet(hunter,LootPackets.SCREEN_CLOSED,new byte[0]);
                while(!host.saving.isEmpty())host.saving.poll().run();
                check(hunter.got.size()==had+2&&host.emptied.contains(entity),"failed give preserved both items");
            }
        }
        host.slow=false;
        // The plant remains collectable if the inventory transaction fails. Only one player can collect it.
        var gatherer=new Player();UUID plant=UUID.randomUUID();int[] removed={0};
        var plantLoot=List.of(new LootTables.Drop(1,1,0,null),new LootTables.Drop(2,1,0,null));
        host.slow=host.full=true;
        loot.gather(gatherer,plant,plantLoot,()->removed[0]++);
        loot.gather(other,plant,plantLoot,()->removed[0]++);
        check(host.saving.size()==1&&removed[0]==0,"one pending gather per object");
        host.saving.remove().run();check(gatherer.got.isEmpty()&&removed[0]==0,"failed gather keeps the object");
        host.slow=host.full=false;
        loot.gather(gatherer,plant,plantLoot,()->removed[0]++);
        check(gatherer.got.equals(plantLoot)&&removed[0]==1,"retry gives the complete roll");
        var safeDef=new com.google.gson.JsonObject();safeDef.addProperty("required_key_item","99");safeDef.addProperty("loot_id","test");
        var safeTables=new LootTables(root,economy,n->safeDef,p->null,null);
        var safes=new LootContainers(RewardMapFixture.index(),safeTables,host,null,new Random(1));var opener=new Player();
        var unlock=interact(RewardMapFixture.SAFE);
        host.full=true;safes.packet(opener,LootPackets.SAFE_OPEN,unlock);safes.packet(opener,LootPackets.SAFE_OPEN,unlock);
        check(host.saving.size()==1&&opener.frames==0,"pending key cannot open an empty safe");
        host.saving.remove().run();host.full=false;
        safes.packet(opener,LootPackets.SAFE_OPEN,unlock);opener.at=null;host.saving.remove().run();
        check(opener.frames==0,"no stale window after leaving");
        opener.at=new double[3];safes.packet(opener,LootPackets.SAFE_OPEN,unlock);
        check(opener.frames==1&&host.saving.isEmpty(),"reopen paid safe without a second debit");
        var fists=new MeleeProfile(.05,.25,2,.17,0,0);for(int kind=0;kind<3;kind++){var p=GameInventory.punch(fists,kind);
            check(p.damage()>=5&&p.damage()<=15&&p.reach()==2&&p.cooldown()==.25,"a punch hurts a little "+kind);}
        // An animal 1.3 blocks ahead, aimed at its middle: fists reach it, looking past it does not.
        var animal=List.of(new szserver.world.SceneCollision.Box(.5,0,-.8,2.1,1.2,.8));double[] eye={0,1.62,0},at=unit(1.3,-.9,0);
        check(PlayerPosture.meleePoint(eye,animal,at,fists)!=null,"a punch reaches the animal under the crosshair");
        check(PlayerPosture.meleePoint(eye,animal,unit(-1,0,0),fists)==null&&PlayerPosture.meleePoint(eye,animal,unit(1,.6,0),fists)==null,"nothing behind or above is hit");
        long now=System.currentTimeMillis();var first=List.of(new LootTables.Drop(31,1,0,null));var second=List.of(new LootTables.Drop(32,1,0,null));
        check(!loot.campCleared(hunter,clear("a"),first,now,v->{}),"a map without reward boxes needs mail");
        loot=new LootContainers(RewardMapFixture.index(),tables,host,null,new Random(2));
        hunter.at=other.at=new double[3];host.viewers=List.of(hunter,other);
        var praised=new ArrayList<Object>();
        check(loot.campCleared(hunter,clear("a"),first,now,praised::add)&&loot.campCleared(other,clear("a"),second,now,praised::add),"per-player loot");
        int seen=hunter.frames;loot.packet(hunter,LootPackets.INTERACT,interact(RewardMapFixture.SIGNAL));
        check(hunter.frames==seen,"a signal is not a den chest");
        loot.packet(hunter,LootPackets.INTERACT,interact(RewardMapFixture.BOX));
        check(praised.equals(List.of(hunter)),"reputation when the box is opened, before anything is taken");
        host.slow=true;loot.packet(hunter,LootPackets.MOVE,take(40,0));loot.packet(hunter,LootPackets.SCREEN_CLOSED,new byte[0]);
        check(loot.campCleared(hunter,clear("b"),second,now,praised::add),"adjacent den");
        check(host.additions==2&&loot.status().get("unclaimed").equals(3),"one box added per viewer");
        host.saving.remove().run();host.slow=false;
        check(hunter.got.get(hunter.got.size()-1).item()==31&&loot.status().get("unclaimed").equals(2),"a late reply cannot erase a second reward");
        check(praised.equals(List.of(hunter)),"reputation once per box");
        loot.packet(other,LootPackets.INTERACT,interact(RewardMapFixture.BOX));loot.packet(other,LootPackets.MOVE,take(41,0));
        loot.packet(other,LootPackets.SCREEN_CLOSED,new byte[0]);check(other.got.equals(second),"independent co-op search");
        loot.chunkShown(other,0);loot.tick(host.viewers,now+3000);loot.tick(host.viewers,now+8000);
        check(host.additions==3,"chunk resubscription adds the box once");
        loot.left(hunter);host.viewers=List.of(other);loot.tick(host.viewers,now+700000);
        check(loot.status().get("unclaimed").equals(0)&&loot.status().get("placedBoxes").equals(0),"offline rewards expire");

        // A box captured as looted: its new state comes again on the way there, also for a client that loads slowly.
        var stash=new Gson().fromJson("{\"items_category_id\":\"stash\"}",JsonObject.class);var walker=new Player();walker.at=new double[]{400,0,400};host.viewers=List.of(walker);
        loot=new LootContainers(RewardMapFixture.looted(),new LootTables(root,economy,n->stash,p->null,null),host,null,new Random(3));
        loot.chunkShown(walker,0);now=System.currentTimeMillis();for(int s=2;s<=100;s++)loot.tick(host.viewers,now+s*1000L);
        check(walker.frames==4,"early, twice later, once a minute after: "+walker.frames);walker.at=new double[]{20,0,20};
        for(int s=101;s<=110;s++)loot.tick(host.viewers,now+s*1000L);check(walker.frames==5,"once more when the player comes near: "+walker.frames);
        walker.at=new double[]{400,0,400};loot.tick(host.viewers,now+111_000);walker.at=new double[]{20,0,20};loot.tick(host.viewers,now+112_000);check(walker.frames==6,"and at the next visit");

        // The backpack of a dead player: open to everybody, keeps the very same things, also over a restart.
        Path kept=root.resolve("lost.json");var ground=RewardMapFixture.buried("field",400);var dead=new Player();var finder=new Player();finder.at=new double[]{0,60,0};host.viewers=List.of(finder);
        loot=new LootContainers(ground,tables,host,kept,new Random(4));var gun=new szserver.inventory.ItemStack(5,1,0,new byte[]{1,2,3},new byte[]{0});
        loot.sack(dead.id,"Sidor",new double[]{0,60,0},List.of(LootTables.Drop.of(gun),new LootTables.Drop(6,25,0,null)),System.currentTimeMillis());loot.save();
        loot=new LootContainers(ground,tables,host,kept,new Random(4));check(loot.status().get("sacks").equals(1),"the backpack is there after a restart: "+loot.status());
        var later=System.currentTimeMillis();loot.tick(host.viewers,later);check(finder.frames==1,"shown once");loot.tick(host.viewers,later+1100);check(finder.frames==1,"not again");
        loot.forgetBags(finder);loot.tick(host.viewers,later+2200);check(finder.frames==2&&host.bags==71,"again after a jump, the same entity");
        loot.packet(finder,LootPackets.SEARCH_BODY,search(70));check(finder.frames==2,"somebody else's number");loot.packet(finder,LootPackets.SEARCH_BODY,search(71));check(finder.frames==3,"opened");
        loot.packet(finder,LootPackets.MOVE,take(50,0));loot.packet(finder,LootPackets.MOVE,take(51,1));
        check(finder.got.size()==2&&finder.got.get(0).whole().mergeable(gun)&&finder.got.get(1).count()==10,"the gun is the same one, plain things lie in piles");
        for(int seq=52,slot=0;slot<24;slot++)loot.packet(finder,LootPackets.MOVE,take(seq++,slot));loot.packet(finder,LootPackets.SCREEN_CLOSED,CLOSED);check(loot.status().get("sacks").equals(0)&&host.released.equals(List.of(71)),"gone when it is empty: "+finder.got.size());

        var bag=Wire.input(body(GamePackets.corpseBag(71,"Sidor",-1,new double[]{1,2,3},0)));check(bag.readUnsignedByte()==27,"type of the backpack");bag.skipBytes(18);check(bag.readUnsignedByte()==18&&bag.readInt()==-1&&bag.readByte()==0&&bag.readByte()==-1&&bag.readUTF().equals("Sidor")&&bag.readBoolean()&&bag.readInt()==8&&bag.available()==2,"name and look of the backpack");
        var mark=Wire.input(body(GamePackets.deathWaypoint(true,new double[]{1,2,3})));check(mark.readBoolean()&&mark.readFloat()==1&&mark.readFloat()==2&&mark.readFloat()==3&&mark.available()==0,"own death marker");
        var search=Wire.input(body(LootPackets.openDeath("Sidor",BarterTreePackets.Text.literal("Останки Sidor"),8,3,43,0)));search.skipBytes(2);check(search.readUTF().equals("Sidor")&&search.readBoolean(),"owner before the window");
        var bodies=new CorpseLifecycle<String>();var rich=bodies.create(0,List.of("a"),4*CorpseLifecycle.LIFETIME_NANOS).corpse();var plain=bodies.create(0,List.of("a")).corpse();
        check(bodies.expire(CorpseLifecycle.LIFETIME_NANOS).equals(List.of(plain))&&bodies.expire(4*CorpseLifecycle.LIFETIME_NANOS).equals(List.of(rich)),"a body with loot stays longer");
        double[] zero=new double[3];byte[] full=GamePackets.animalCorpse(9,8,"dog","tier1",zero,0,zero,null,zero,true),none=GamePackets.animalCorpse(9,8,"dog","tier1",zero,0,zero,null,zero,false);int differ=0;for(int i=0;i<full.length;i++)if(full[i]!=none[i])differ++;
        check(full.length==none.length&&differ==1,"one flag");
        var bar=Wire.input(body(ZoneBannerPackets.progress(CrucialWire.Text.of("base"),10,45,CrucialWire.Text.of("one"),0,CrucialWire.Text.of("two"),50,true,300)));
        bar.readShort();check(bar.readUTF().equals("base")&&bar.readInt()==10&&bar.readInt()==45,"gained, then the points before");
        System.out.println("PASS body search, creature parts, body lifetime, reputation bar");
    }
}
