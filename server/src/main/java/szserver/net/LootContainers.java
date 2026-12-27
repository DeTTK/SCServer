package szserver.net;

import com.google.gson.*;
import szserver.inventory.*;
import szserver.world.LootMapIndex;
import szserver.world.LootMapIndex.Spot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

/**
 * Containers, stashes, herbs, safes, dig spots and reward chests of the map. Runs on the network owner; the server is
 * reached through {@link Host}. A container is rolled when it is opened for the first time.
 */
final class LootContainers {
    /** viewer = a Session. */
    interface Host {
        void send(Object viewer,byte[] frames);
        /** Sessions that hold this chunk. */
        Collection<?> viewers(long chunk);
        double[] position(Object viewer);
        UUID character(Object viewer);
        /** "stalker", "bandit", "duty", "freedom", "merc", "covenant". */
        String faction(Object viewer);
        boolean carries(Object viewer,int item);
        /** Puts items into the backpack; exactly one callback, on the network owner. */
        void give(Object viewer,LootTables.Drop drop,Runnable done,Consumer<String> failed);
        void take(Object viewer,int item,int count,Runnable done,Consumer<String> failed);
        /** Move inside the backpack while the loot window is open. */
        void move(Object viewer,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,Consumer<String> failed);
        void backpack(Object viewer);
        void found(Object viewer,LootTables.Drop drop);
        /** A searched body has nothing left. */
        void emptied(int body);
        void say(Object viewer,String text);
        /** Network handle of a placed object. */
        int handle(UUID object);
        int tick();int world();
        int width(int item);int height(int item);int limit(int item);
    }
    private static final double REACH=7,WINDOW_REACH=9;private static final int MAX_ROWS=20;
    private static final Map<String,String> PLURAL=Map.of("stalker","stalkers","bandit","bandits");

    /** Cells of an opened container, slot = y * 8 + x. */
    static final class Grid {
        final TreeMap<Integer,LootTables.Drop> cells=new TreeMap<>();int rows=3;
        /** First fit, splits piles over the stack limit. */
        static Grid pack(List<LootTables.Drop> drops,Host host){
            var g=new Grid();var used=new BitSet();
            for(var d:drops){int left=d.count(),limit=Math.max(1,host.limit(d.item())),w=Math.min(LootPackets.COLUMNS,Math.max(1,host.width(d.item()))),h=Math.max(1,host.height(d.item()));
                while(left>0){int n=Math.min(left,limit),slot=place(used,w,h);if(slot<0)break;left-=n;g.cells.put(slot,new LootTables.Drop(d.item(),n,d.metadata(),d.tags()));g.rows=Math.max(g.rows,slot/LootPackets.COLUMNS+h);}}
            return g;
        }
        private static int place(BitSet used,int w,int h){
            for(int y=0;y+h<=MAX_ROWS;y++)next:for(int x=0;x+w<=LootPackets.COLUMNS;x++){for(int dy=0;dy<h;dy++)for(int dx=0;dx<w;dx++)if(used.get((y+dy)*LootPackets.COLUMNS+x+dx))continue next;
                for(int dy=0;dy<h;dy++)used.set((y+dy)*LootPackets.COLUMNS+x,(y+dy)*LootPackets.COLUMNS+x+w);return y*LootPackets.COLUMNS+x;}
            return -1;
        }
        byte[] snapshot(){
            var rows=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();cells.forEach((slot,d)->rows.add(Map.entry(new Inventory.Address(0,0,slot),new ItemStack(d.item(),d.count(),d.metadata(),new byte[0]))));
            return InventoryPackets.snapshot(LootPackets.WINDOW,0,rows);
        }
    }
    private static final class Box {Grid grid;long resetAt;String state="closed";final Set<Object> open=Collections.newSetFromMap(new IdentityHashMap<>());}
    private static final class Safe {Grid grid;long openedAt,wipeSeconds;boolean available;}
    /** done runs once, when the window is closed and nothing is left. */
    private record Window(Spot spot,double[] at,Grid grid,Box box,Safe safe,Runnable done,Deque<LootPackets.Move> queue,boolean[] busy){
        Window(Spot spot,Grid grid,Box box,Safe safe){this(spot,new double[]{spot.x(),spot.y(),spot.z()},grid,box,safe,null,new ArrayDeque<>(),new boolean[1]);}
        Window(double[] at,Grid grid,Runnable done){this(null,at,grid,null,null,done,new ArrayDeque<>(),new boolean[1]);}
    }
    private record Push(Object viewer,long chunk,long at){}
    private static final class Chest {final Grid grid;final long until;Chest(Grid grid,long until){this.grid=grid;this.until=until;}}
    private record Body(UUID owner,double[] at,BarterTreePackets.Text title,Grid grid){}

    private final LootMapIndex index;private final LootTables tables;private final Host host;private final Path file;private final RandomGenerator random;
    private final Map<UUID,Box> boxes=new HashMap<>();private final Map<UUID,Long> gone=new HashMap<>();private final Map<UUID,Long> cooling=new HashMap<>();
    private final Map<UUID,Map<UUID,Safe>> safes=new HashMap<>();private final Map<UUID,Map<UUID,Chest>> chests=new HashMap<>();
    /** Reward boxes the server put where the map has none. */
    private final Map<UUID,Spot> placed=new HashMap<>();private final Map<Integer,Body> bodies=new HashMap<>();
    private final Map<Object,Window> windows=new IdentityHashMap<>();private final Map<Object,Set<UUID>> discovered=new IdentityHashMap<>();
    private final ArrayDeque<Push> pushes=new ArrayDeque<>();
    private int emission;private long secondAt,savedAt;private boolean dirty;private long opened,taken,picked,dug,safesOpened,chestsOpened,bodiesOpened;private String error="";

    LootContainers(LootMapIndex index,LootTables tables,Host host,Path file,RandomGenerator random){this.index=index;this.tables=tables;this.host=host;this.file=file;this.random=random;load();}

    // packets
    /** True when handled. Must run before the portal lookup and the trade and storage handling. */
    boolean packet(Object viewer,int id,byte[] body){
        if(!tables.flag("enabled"))return false;
        try{switch(id){
            case LootPackets.INTERACT->{var id2=LootPackets.uuid(body);var spot=index.get(id2);if(spot==null)spot=placed.get(id2);if(spot==null)return false;interact(viewer,spot);return true;}
            case LootPackets.SEARCH_BODY->{if(body.length==4)openBody(viewer,Wire.input(body).readInt());return true;}
            case LootPackets.SAFE_OPEN->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)openSafe(viewer,spot);return true;}
            case LootPackets.DIG_STATUS->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)host.send(viewer,LootPackets.dig(spot.id(),digStatus(viewer,spot)));return true;}
            case LootPackets.DIG_DONE->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)dig(viewer,spot);return true;}
            case LootPackets.SAFE_SOUND,LootPackets.SAFE_CANCEL,LootPackets.HOLD_END->{return true;} // sounds for other players only
            case LootPackets.SCREEN_CLOSED->{closed(viewer);return false;} // other handlers need it too
            case LootPackets.RUST_CLOSED->{if(body.length==4&&(((body[0]&255)<<8)|(body[1]&255))==LootPackets.WINDOW){closed(viewer);return true;}return false;}
            case VendorCart.MOVE,VendorCart.QUICK,VendorCart.SPLIT,VendorCart.BOLT,VendorCart.SPLIT_BOLT->{Integer owner=VendorCart.owner(id,body);if(owner==null||owner!=LootPackets.WINDOW)return false;move(viewer,id,body);return true;}
            default->{return false;}
        }}catch(IOException|RuntimeException bad){error=id+": "+bad.getMessage();return true;}
    }
    private boolean near(Object viewer,Spot spot,double reach){return near(viewer,new double[]{spot.x(),spot.y(),spot.z()},reach);}
    private boolean near(Object viewer,double[] at,double reach){double[] p=host.position(viewer);return p!=null&&Math.sqrt((p[0]-at[0])*(p[0]-at[0])+(p[1]-at[1])*(p[1]-at[1])+(p[2]-at[2])*(p[2]-at[2]))<=reach;}
    private void interact(Object viewer,Spot spot){
        if(!near(viewer,spot,REACH))return;
        switch(spot.kind()){case "lootable"->openBox(viewer,spot);case "collectible"->pick(viewer,spot);case "personal_drop"->openChest(viewer,spot);default->{}}
    }

    // containers and stashes
    private void openBox(Object viewer,Spot spot){
        if(tables.family(spot.asset())==null)return;long now=System.currentTimeMillis();
        String faction=host.faction(viewer);if(tables.forbidden(spot.asset()).contains(PLURAL.getOrDefault(faction,faction)))return; // the client shows its own hint
        close(viewer);var box=boxes.get(spot.id());if(box!=null&&box.open.isEmpty()&&box.resetAt<=now){boxes.remove(spot.id());box=null;}
        if(box==null){box=new Box();box.grid=Grid.pack(tables.container(spot.asset(),spot.x(),spot.z(),random),host);box.resetAt=now+(long)(tables.number("halfLootedMinutes")*60_000);boxes.put(spot.id(),box);if(box.grid.cells.isEmpty())emptied(box,now);}
        box.open.add(viewer);opened++;dirty=true;show(spot,box);
        broadcast(spot.chunk(),LootPackets.event(host.handle(spot.id()),"chest_open"));
        window(viewer,new Window(spot,box.grid,box,null));
    }
    private void emptied(Box box,long now){box.resetAt=now+tables.minutes("refillMinutes",random);}
    private void window(Object viewer,Window w){String key=tables.nameKey(w.spot().asset());window(viewer,w,key==null?BarterTreePackets.Text.literal("Содержимое"):BarterTreePackets.Text.key(key),0);}
    /** until = the window counts down to the moment its contents disappear, 0 = no limit. */
    private void window(Object viewer,Window w,BarterTreePackets.Text title,long until){
        windows.put(viewer,w);host.send(viewer,Wire.concat(LootPackets.open(title,LootPackets.COLUMNS,w.grid().rows,LootPackets.WINDOW,until),w.grid().snapshot()));
    }
    private void show(Spot spot,Box box){String state=box.grid.cells.isEmpty()?"empty":"not_empty";if(!state.equals(box.state)){box.state=state;broadcast(spot.chunk(),look(spot,state));}}
    /** Object state and the "empty" flag. */
    private byte[] look(Spot spot,String state){int handle=host.handle(spot.id());return Wire.concat(LootPackets.objectStates(host.tick(),List.of(new LootPackets.ObjectState(handle,state,System.currentTimeMillis()))),LootPackets.lootableEmpty(handle,state.equals("empty")));}
    private void broadcast(long chunk,byte[] frames){for(Object v:host.viewers(chunk))host.send(v,frames);}

    /** The player left, died or walked away: what was not taken yet stays. */
    void close(Object viewer){var w=windows.get(viewer);if(w!=null)w.queue().clear();closed(viewer);}
    /** The client closes its window right after "take all": those requests are still carried out. */
    private void closed(Object viewer){
        var w=windows.remove(viewer);if(w==null)return;dirty=true;
        if(w.box()!=null){w.box().open.remove(viewer);if(w.box().open.isEmpty())broadcast(w.spot().chunk(),LootPackets.event(host.handle(w.spot().id()),"chest_close"));}
        else if(!w.busy()[0])finish(viewer,w);
    }
    /** Closed and nothing is being taken any more. */
    private void finish(Object viewer,Window w){
        if(!w.grid().cells.isEmpty())return;
        if(w.safe()!=null){w.safe().available=false;syncSafes(viewer,false);}
        else if(w.done()!=null)w.done().run();
    }
    private void refresh(Object viewer,Window w){host.backpack(viewer);if(windows.get(viewer)==w)host.send(viewer,w.grid().snapshot());}
    private void move(Object viewer,int id,byte[] body)throws IOException{
        var w=windows.get(viewer);int seq=VendorCart.sequence(id,body);
        if(w==null||id!=LootPackets.MOVE&&id!=LootPackets.QUICK&&id!=LootPackets.SPLIT){host.backpack(viewer);host.send(viewer,InventoryPackets.ack(LootPackets.WINDOW,seq));return;}
        if(w.queue().size()>=512){host.send(viewer,InventoryPackets.ack(LootPackets.WINDOW,seq));return;}
        w.queue().add(LootPackets.move(id,body));next(viewer,w);
    }
    /** One request at a time: the inventory refuses a change while the previous one is being saved. */
    private void next(Object viewer,Window w){
        while(!w.busy()[0]){
            var m=w.queue().poll();if(m==null){if(windows.get(viewer)!=w)finish(viewer,w);return;}Runnable ack=()->host.send(viewer,InventoryPackets.ack(LootPackets.WINDOW,m.seq()));
            Consumer<Boolean> answered=again->{w.busy()[0]=false;if(again)refresh(viewer,w);ack.run();next(viewer,w);};
            if(m.from().aggregate()==0&&m.to().aggregate()==1){
                int slot=m.from().slot();var d=w.grid().cells.get(slot);
                if(d==null||!near(viewer,w.at(),WINDOW_REACH)){refresh(viewer,w);ack.run();continue;}
                int n=m.count()<=0?d.count():Math.min(m.count(),d.count());var part=new LootTables.Drop(d.item(),n,d.metadata(),d.tags());
                if(n==d.count())w.grid().cells.remove(slot);else w.grid().cells.put(slot,new LootTables.Drop(d.item(),d.count()-n,d.metadata(),d.tags()));
                w.busy()[0]=true;
                host.give(viewer,part,()->{taken++;dirty=true;changed(w,viewer);answered.accept(true);},why->{
                    var rest=w.grid().cells.get(slot);w.grid().cells.put(slot,rest==null?part:new LootTables.Drop(d.item(),rest.count()+n,d.metadata(),d.tags())); // back into its cell
                    host.say(viewer,"inventory_full".equals(why)?"В рюкзаке нет места.":"Не удалось взять предмет ("+why+").");
                    for(LootPackets.Move q;(q=w.queue().poll())!=null;)host.send(viewer,InventoryPackets.ack(LootPackets.WINDOW,q.seq()));answered.accept(true);}); // answer the rest of a "take all" too
                return;
            }
            if(m.from().aggregate()==1&&m.to().aggregate()==1){w.busy()[0]=true;host.move(viewer,m.from(),m.to(),m.count(),m.split(),()->answered.accept(false),why->answered.accept(true));return;}
            refresh(viewer,w);ack.run(); // containers accept no items
        }
    }
    private void changed(Window w,Object by){
        if(w.box()==null)return;if(w.grid().cells.isEmpty())emptied(w.box(),System.currentTimeMillis());show(w.spot(),w.box());
        for(Object other:w.box().open)if(other!=by)host.send(other,w.grid().snapshot());
    }

    // herbs, minerals, barter pickups
    private void pick(Object viewer,Spot spot){
        long now=System.currentTimeMillis();if(gone.containsKey(spot.id())||cooling.getOrDefault(spot.id(),0L)>now)return;
        int cooldown=tables.cooldownSeconds(spot.asset());
        if(cooldown>0){cooling.put(spot.id(),now+cooldown*1000L);broadcast(spot.chunk(),state(spot,"empty",now));}
        else{gone.put(spot.id(),now+tables.minutes(LootTables.barterPickup(spot.asset())?"barterPickupRespawnMinutes":"herbRespawnMinutes",random));broadcast(spot.chunk(),LootPackets.kill(host.handle(spot.id())));}
        picked++;dirty=true;hand(viewer,tables.collectible(spot.asset(),random));
    }
    private byte[] state(Spot spot,String state,long now){return LootPackets.objectStates(host.tick(),List.of(new LootPackets.ObjectState(host.handle(spot.id()),state,now)));}
    private void hand(Object viewer,List<LootTables.Drop> drops){
        if(drops.isEmpty())return;var d=drops.get(0);var rest=drops.subList(1,drops.size());
        host.give(viewer,d,()->{host.found(viewer,d);hand(viewer,rest);},why->{host.say(viewer,"Не поместилось в рюкзак.");hand(viewer,rest);});
    }

    // dig spots
    private boolean detector(Object viewer,Spot spot){if(!tables.flag("digNeedsDetector"))return true;for(int item:tables.detectors(spot.preset()))if(host.carries(viewer,item))return true;return false;}
    private int digStatus(Object viewer,Spot spot){
        if(!tables.digOpen(spot.preset()))return LootPackets.HIDDEN;if(gone.containsKey(spot.id()))return LootPackets.MINED;
        if(!near(viewer,spot,tables.number("digRange"))||!detector(viewer,spot))return LootPackets.HIDDEN;
        discovered.computeIfAbsent(viewer,k->new HashSet<>()).add(spot.id());return LootPackets.DISCOVERED;
    }
    private void dig(Object viewer,Spot spot){
        if(!spot.kind().equals("mineable_object")||!near(viewer,spot,REACH)||gone.containsKey(spot.id())||!discovered.getOrDefault(viewer,Set.of()).contains(spot.id()))return;
        gone.put(spot.id(),System.currentTimeMillis()+tables.minutes("digRespawnMinutes",random));broadcast(spot.chunk(),LootPackets.dig(spot.id(),LootPackets.MINED));dug++;dirty=true;hand(viewer,tables.dig(spot.preset(),random));
    }

    // safes, per player
    private void openSafe(Object viewer,Spot spot){
        if(!spot.kind().equals("keys/lootable_safe")||!near(viewer,spot,REACH))return;var rules=tables.safe(spot.asset(),spot.x(),spot.z());if(rules==null)return;
        var mine=safes.computeIfAbsent(host.character(viewer),k->new HashMap<>());var known=mine.get(spot.id());long now=System.currentTimeMillis();
        if(known!=null){if(known.available&&now<known.openedAt+known.wipeSeconds*1000){close(viewer);window(viewer,new Window(spot,known.grid,null,known));}return;}
        if(rules.key()==null||!host.carries(viewer,rules.key()))return;
        var safe=new Safe();safe.openedAt=now;safe.wipeSeconds=rules.wipeSeconds();safe.available=true;safe.grid=new Grid();mine.put(spot.id(),safe); // blocks a second request while the key is taken
        host.take(viewer,rules.key(),1,()->{safe.grid=Grid.pack(tables.safeLoot(rules,random),host);safesOpened++;dirty=true;syncSafes(viewer,false);close(viewer);window(viewer,new Window(spot,safe.grid,null,safe));},
            why->{mine.remove(spot.id());host.say(viewer,"Ключ не удалось использовать ("+why+").");});
    }
    /** The client keeps its list of opened safes; clear = replace it. */
    void syncSafes(Object viewer,boolean clear){
        var rows=new ArrayList<LootPackets.Safe>();safes.getOrDefault(host.character(viewer),Map.of()).forEach((id,s)->{var p=index.get(id);if(p!=null)rows.add(new LootPackets.Safe(id,s.available,p.x(),p.y(),p.z(),s.openedAt,emission,s.wipeSeconds));});
        if(clear||!rows.isEmpty())host.send(viewer,LootPackets.safes(rows,clear));
    }
    /** Safes can be opened again after an emission. */
    void emissionEnded(Collection<?> everybody){emission++;safes.clear();dirty=true;for(Object v:everybody){var w=windows.get(v);if(w!=null&&w.safe()!=null)windows.remove(v);syncSafes(v,true);}}

    // reward boxes, per player
    private static final String REWARD_BOX="personal_drop";
    /** A den around (x,y,z) was cleared: its reward waits in the nearest box, or in a new one at floor when the map has none. False without either. */
    boolean campCleared(Object viewer,double x,double y,double z,double radius,double[] floor,boolean mutants,int kills){
        var found=index.near(REWARD_BOX,x,y,z,radius);long now=System.currentTimeMillis(),until=now+(long)(tables.number("campChestMinutes")*60_000);
        var spot=found.isEmpty()?place(floor):found.get(0);if(spot==null)return false;
        chests.computeIfAbsent(host.character(viewer),k->new HashMap<>()).put(spot.id(),new Chest(Grid.pack(tables.den(x,z,mutants,kills,random),host),until));
        if(found.isEmpty())pushes.add(new Push(viewer,spot.chunk(),now+1500));else host.send(viewer,LootPackets.personalDrop(spot.id(),LootPackets.LOOT_AND_WAYPOINT,now,until));return true;
    }
    private Spot place(double[] floor){
        for(var s:placed.values())if(s.distance(floor[0],floor[1],floor[2])<8)return s;
        var pattern=index.upright(REWARD_BOX);if(pattern==null)return null;
        var spot=pattern.moved(UUID.nameUUIDFromBytes((REWARD_BOX+":"+Math.round(floor[0])+":"+Math.round(floor[1])+":"+Math.round(floor[2])).getBytes(StandardCharsets.UTF_8)),floor[0],floor[1],floor[2]);
        placed.put(spot.id(),spot);broadcast(spot.chunk(),LootPackets.add(host.world(),List.of(spot.wire(host.handle(spot.id())))));return spot;
    }
    private void openChest(Object viewer,Spot spot){
        var chest=chests.getOrDefault(host.character(viewer),Map.of()).get(spot.id());if(chest==null||chest.until<System.currentTimeMillis())return;close(viewer);chestsOpened++;
        window(viewer,new Window(new double[]{spot.x(),spot.y(),spot.z()},chest.grid,()->finished(viewer,spot.id())),BarterTreePackets.Text.key("go.personal_drop_case.name"),chest.until);
    }
    private void finished(Object viewer,UUID id){
        var mine=chests.get(host.character(viewer));if(mine==null||mine.remove(id)==null)return;host.send(viewer,LootPackets.personalDrop(id,LootPackets.NO_LOOT,System.currentTimeMillis(),0));unused();
    }
    /** Takes away placed boxes nobody has a reward in. */
    private void unused(){
        placed.values().removeIf(s->{if(chests.values().stream().anyMatch(m->m.containsKey(s.id())))return false;broadcast(s.chunk(),LootPackets.kill(host.handle(s.id())));return true;});
    }

    // bodies, only for the player who made the kill
    void body(Object viewer,int entity,double[] at,BarterTreePackets.Text title,List<LootTables.Drop> drops){bodies.put(entity,new Body(host.character(viewer),at.clone(),title,Grid.pack(drops,host)));}
    void bodyGone(int entity){bodies.remove(entity);}
    private void openBody(Object viewer,int entity){
        var body=bodies.get(entity);if(body==null||!body.owner().equals(host.character(viewer))||!near(viewer,body.at(),REACH))return;close(viewer);bodiesOpened++;
        window(viewer,new Window(body.at(),body.grid(),()->{if(bodies.remove(entity)!=null)host.emptied(entity);}),body.title(),0);
    }

    // object states
    /** The objects exist on the client a moment after the chunk, so states are sent after 1.5 s and 6 s. */
    void chunkShown(Object viewer,long chunk){if(index.chunk(chunk).isEmpty()&&placed.values().stream().noneMatch(s->s.chunk()==chunk))return;long now=System.currentTimeMillis();pushes.add(new Push(viewer,chunk,now+1500));pushes.add(new Push(viewer,chunk,now+6000));}
    private byte[] current(long chunk){
        var frames=new ArrayList<byte[]>();long now=System.currentTimeMillis();
        for(var s:index.chunk(chunk))switch(s.kind()){
            case "lootable"->{if(tables.family(s.asset())==null)continue;var box=boxes.get(s.id());if(box!=null)frames.add(look(s,box.state));else if(s.empty()||!s.captured().equals("closed"))frames.add(look(s,"closed"));}
            case "collectible"->{if(gone.containsKey(s.id()))frames.add(LootPackets.kill(host.handle(s.id())));else if(cooling.getOrDefault(s.id(),0L)>now)frames.add(state(s,"empty",now));else if(s.captured().equals("empty"))frames.add(state(s,"full",now));}
            default->{}
        }
        return frames.isEmpty()?null:Wire.concat(frames.toArray(byte[][]::new));
    }
    /** Placed boxes and the player's rewards of a chunk. */
    private void rewards(Object viewer,long chunk,long now){
        for(var s:placed.values())if(s.chunk()==chunk)host.send(viewer,LootPackets.add(host.world(),List.of(s.wire(host.handle(s.id())))));
        chests.getOrDefault(host.character(viewer),Map.of()).forEach((id,c)->{var s=index.get(id)==null?placed.get(id):index.get(id);if(s!=null&&s.chunk()==chunk&&c.until>now)host.send(viewer,LootPackets.personalDrop(id,LootPackets.LOOT_AND_WAYPOINT,now,c.until));});
    }
    void left(Object viewer){close(viewer);discovered.remove(viewer);pushes.removeIf(p->p.viewer()==viewer);}

    /** Called every server step, works once a second. */
    void tick(Collection<?> everybody){
        long now=System.currentTimeMillis();if(now<secondAt)return;secondAt=now+1000;
        for(var it=pushes.iterator();it.hasNext();){var p=it.next();if(p.at()>now)continue;it.remove();if(!host.viewers(p.chunk()).contains(p.viewer()))continue;byte[] frames=current(p.chunk());if(frames!=null)host.send(p.viewer(),frames);rewards(p.viewer(),p.chunk(),now);}
        for(var it=boxes.entrySet().iterator();it.hasNext();){var e=it.next();var b=e.getValue();if(b.resetAt>now||!b.open.isEmpty())continue;it.remove();dirty=true;var s=index.get(e.getKey());if(s!=null)broadcast(s.chunk(),look(s,"closed"));}
        for(var it=cooling.entrySet().iterator();it.hasNext();){var e=it.next();if(e.getValue()>now)continue;it.remove();var s=index.get(e.getKey());if(s!=null)broadcast(s.chunk(),state(s,"full",now));}
        for(var it=gone.entrySet().iterator();it.hasNext();){var e=it.next();if(e.getValue()>now)continue;it.remove();dirty=true;var s=index.get(e.getKey());if(s==null)continue;
            if(s.kind().equals("collectible"))broadcast(s.chunk(),LootPackets.add(host.world(),List.of(s.wire(host.handle(s.id())))));
            else for(Object v:host.viewers(s.chunk()))host.send(v,LootPackets.dig(s.id(),digStatus(v,s)));}
        for(Object v:everybody){
            var w=windows.get(v);if(w!=null&&!near(v,w.at(),WINDOW_REACH))close(v);
            double[] p=host.position(v);if(p==null)continue;var seen=discovered.computeIfAbsent(v,k->new HashSet<>());double range=tables.number("digRange");
            for(var s:index.near("mineable_object",p[0],p[1],p[2],range))if(!seen.contains(s.id())&&!gone.containsKey(s.id())&&digStatus(v,s)==LootPackets.DISCOVERED)host.send(v,LootPackets.dig(s.id(),LootPackets.DISCOVERED));
            seen.removeIf(id->{var s=index.get(id);if(s==null)return true;if(near(v,s,range*1.5))return false;if(!gone.containsKey(id))host.send(v,LootPackets.dig(id,LootPackets.HIDDEN));return true;});
            for(var it=chests.getOrDefault(host.character(v),new HashMap<>()).entrySet().iterator();it.hasNext();){var e=it.next();if(e.getValue().until>now||w!=null&&w.grid()==e.getValue().grid)continue;it.remove();host.send(v,LootPackets.personalDrop(e.getKey(),LootPackets.NO_LOOT,now,0));}
            safes.getOrDefault(host.character(v),Map.of()).forEach((id,s)->{var open=windows.get(v);if(s.available&&now>s.openedAt+s.wipeSeconds*1000&&(open==null||open.safe()!=s)){s.available=false;dirty=true;syncSafes(v,false);}});
        }
        if(!placed.isEmpty())unused();
        if(dirty&&now>savedAt+10_000)save();
    }

    // persistence
    private static JsonObject json(Grid g){var o=new JsonObject();o.addProperty("rows",g.rows);var a=new JsonArray();g.cells.forEach((slot,d)->{var c=new JsonObject();c.addProperty("slot",slot);c.addProperty("item",d.item());c.addProperty("count",d.count());c.addProperty("meta",d.metadata());if(d.tags()!=null)c.add("tags",d.tags());a.add(c);});o.add("cells",a);return o;}
    private static Grid grid(JsonObject o){var g=new Grid();g.rows=Math.max(1,Math.min(MAX_ROWS,o.get("rows").getAsInt()));for(var e:o.getAsJsonArray("cells")){var c=e.getAsJsonObject();g.cells.put(c.get("slot").getAsInt(),new LootTables.Drop(c.get("item").getAsInt(),c.get("count").getAsInt(),c.get("meta").getAsInt(),c.has("tags")?c.getAsJsonObject("tags"):null));}return g;}
    void save(){
        dirty=false;savedAt=System.currentTimeMillis();if(file==null)return;var root=new JsonObject();root.addProperty("emission",emission);
        var b=new JsonObject();boxes.forEach((id,x)->{var o=json(x.grid);o.addProperty("reset",x.resetAt);b.add(id.toString(),o);});root.add("boxes",b);
        var g=new JsonObject();gone.forEach((id,at)->g.addProperty(id.toString(),at));root.add("gone",g);
        var s=new JsonObject();safes.forEach((who,all)->{var o=new JsonObject();all.forEach((id,x)->{var r=json(x.grid);r.addProperty("opened",x.openedAt);r.addProperty("wipe",x.wipeSeconds);r.addProperty("available",x.available);o.add(id.toString(),r);});s.add(who.toString(),o);});root.add("safes",s);
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,root.toString(),StandardCharsets.UTF_8);Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);}catch(IOException failure){error="save: "+failure.getMessage();}
    }
    private void load(){
        if(file==null||!Files.exists(file))return;
        try{var root=JsonParser.parseString(Files.readString(file)).getAsJsonObject();emission=root.get("emission").getAsInt();
            for(var e:root.getAsJsonObject("boxes").entrySet()){var o=e.getValue().getAsJsonObject();var x=new Box();x.grid=grid(o);x.resetAt=o.get("reset").getAsLong();x.state=x.grid.cells.isEmpty()?"empty":"not_empty";boxes.put(UUID.fromString(e.getKey()),x);}
            for(var e:root.getAsJsonObject("gone").entrySet())gone.put(UUID.fromString(e.getKey()),e.getValue().getAsLong());
            for(var who:root.getAsJsonObject("safes").entrySet()){var all=new HashMap<UUID,Safe>();for(var e:who.getValue().getAsJsonObject().entrySet()){var o=e.getValue().getAsJsonObject();var x=new Safe();x.grid=grid(o);x.openedAt=o.get("opened").getAsLong();x.wipeSeconds=o.get("wipe").getAsLong();x.available=o.get("available").getAsBoolean();all.put(UUID.fromString(e.getKey()),x);}safes.put(UUID.fromString(who.getKey()),all);}
        }catch(IOException|RuntimeException bad){error="load: "+bad.getMessage();boxes.clear();gone.clear();safes.clear();}
    }
    Map<String,Object> status(){var m=new TreeMap<String,Object>();m.put("placed",index.all().size());m.put("openStates",boxes.size());m.put("gone",gone.size());m.put("windows",windows.size());m.put("opened",opened);m.put("taken",taken);m.put("picked",picked);m.put("dug",dug);m.put("safesOpened",safesOpened);m.put("chestsOpened",chestsOpened);m.put("placedBoxes",placed.size());m.put("bodies",bodies.size());m.put("bodiesOpened",bodiesOpened);m.put("tables",tables.status());m.put("error",error);return m;}
}
