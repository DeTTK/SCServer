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
        default boolean visible(Object viewer,long chunk){return viewers(chunk).contains(viewer);}
        double[] position(Object viewer);
        UUID character(Object viewer);
        default String name(Object viewer){return "";}
        /** "stalker", "bandit", "duty", "freedom", "merc", "covenant". */
        String faction(Object viewer);
        boolean carries(Object viewer,int item);
        /** Metal detector with some battery left: 0 = none, 1 = in the backpack, 2 = in the hands. */
        default int detecting(Object viewer,int item){return carries(viewer,item)?1:0;}
        /** Puts items into the backpack; exactly one callback, on the network owner. */
        void give(Object viewer,List<LootTables.Drop> drops,Runnable done,Consumer<String> failed);
        void take(Object viewer,int item,int count,Runnable done,Consumer<String> failed);
        /** Move inside the backpack while the loot window is open. */
        void move(Object viewer,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,Consumer<String> failed);
        void backpack(Object viewer);
        /** The client has the ground at this place, so an entity can stand there. */
        default boolean grounded(Object viewer,double[] at){return visible(viewer,((long)(int)Math.floor(at[0]/16)<<32)|((int)Math.floor(at[2]/16)&0xffffffffL));}
        /** Number for the backpack of a dead player. */
        int entity();
        void release(int entity);
        /** A searched body has nothing left. */
        void emptied(int body);
        void say(Object viewer,String text);
        /** Buried stash the player's metal detector answers to, null = none. */
        default void detector(Object viewer,double[] target){}
        /** Network handle of a placed object. */
        int handle(UUID object);
        int tick();int world();
        int width(int item);int height(int item);int limit(int item);
    }
    /** FOUND is ours: a buried stash shows itself only when the detector has led the player to it. */
    private static final double REACH=7,WINDOW_REACH=9,FOUND=4;private static final int MAX_ROWS=20;
    private static final Map<String,String> PLURAL=Map.of("stalker","stalkers","bandit","bandits");

    /** Cells of an opened container, slot = y * 8 + x. */
    static final class Grid {
        final TreeMap<Integer,LootTables.Drop> cells=new TreeMap<>();final Set<Integer> reserved=new HashSet<>();int rows=3;boolean overflow;
        /** First fit, splits piles over the stack limit. */
        static Grid pack(List<LootTables.Drop> drops,Host host){
            var g=new Grid();var used=new BitSet();
            for(var d:drops){int left=d.count(),limit=d.whole()==null?Math.max(1,host.limit(d.item())):left,w=Math.min(LootPackets.COLUMNS,Math.max(1,d.whole()==null||d.whole().gridWidth()==0?host.width(d.item()):d.whole().gridWidth())),h=Math.max(1,d.whole()==null||d.whole().gridHeight()==0?host.height(d.item()):d.whole().gridHeight());
                while(left>0){int n=Math.min(left,limit),slot=place(used,w,h);if(slot<0){g.overflow=true;return g;}left-=n;g.cells.put(slot,d.part(n));g.rows=Math.max(g.rows,slot/LootPackets.COLUMNS+h);}}
            return g;
        }
        private static int place(BitSet used,int w,int h){
            for(int y=0;y+h<=MAX_ROWS;y++)next:for(int x=0;x+w<=LootPackets.COLUMNS;x++){for(int dy=0;dy<h;dy++)for(int dx=0;dx<w;dx++)if(used.get((y+dy)*LootPackets.COLUMNS+x+dx))continue next;
                for(int dy=0;dy<h;dy++)used.set((y+dy)*LootPackets.COLUMNS+x,(y+dy)*LootPackets.COLUMNS+x+w);return y*LootPackets.COLUMNS+x;}
            return -1;
        }
        byte[] snapshot(){
            var rows=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();cells.forEach((slot,d)->rows.add(Map.entry(new Inventory.Address(0,0,slot),d.look())));
            return InventoryPackets.snapshot(LootPackets.WINDOW,0,rows);
        }
    }
    private static final class Box {Grid grid;long resetAt;String state="closed";final Set<Object> open=Collections.newSetFromMap(new IdentityHashMap<>());}
    private static final class Safe {Grid grid;long openedAt,wipeSeconds;boolean available;}
    /** done runs once, when the window is closed and nothing is left. */
    private static final class Window {
        final Spot spot;final double[] at;final Grid grid;final Box box;final Safe safe;final Runnable done;
        final Deque<LootPackets.Move> queue=new ArrayDeque<>();boolean closed,busy,pumping;
        Window(Spot spot,Grid grid,Box box,Safe safe){this.spot=spot;at=new double[]{spot.x(),spot.y(),spot.z()};this.grid=grid;this.box=box;this.safe=safe;done=null;}
        Window(double[] at,Grid grid,Runnable done){spot=null;this.at=at;this.grid=grid;box=null;safe=null;this.done=done;}
    }
    private record Push(Object viewer,long chunk,long at){}
    private final Map<Object,Set<UUID>> visibleBoxes=new IdentityHashMap<>();
    /** Chunks around each player whose box states were repeated on the way there. */
    private final Map<Object,Set<Long>> approached=new IdentityHashMap<>();
    /** opened: runs once, when the owner opens the box, whatever is taken out. */
    private static final class Chest{final Grid grid;final long until;final String title;private Consumer<Object> opened;Chest(Grid grid,long until,String title,Consumer<Object> opened){this.grid=grid;this.until=until;this.title=title;this.opened=opened;}
        void open(Object viewer){var once=opened;opened=null;if(once!=null)once.accept(viewer);}}
    private record Body(UUID owner,double[] at,BarterTreePackets.Text title,Grid grid){}

    private final LootMapIndex index;private final LootTables tables;private final Host host;private final Path file;private final RandomGenerator random;
    private final Map<UUID,Box> boxes=new HashMap<>();private final Map<UUID,Long> gone=new HashMap<>();private final Map<UUID,Long> cooling=new HashMap<>();
    private final Map<UUID,Map<UUID,Safe>> safes=new HashMap<>();private final Map<UUID,Map<UUID,Chest>> chests=new HashMap<>();
    /** Reward boxes the server put where the map has none. */
    private final Map<UUID,Spot> placed=new HashMap<>();private final Map<Integer,Body> bodies=new HashMap<>();
    private final Map<Object,Window> windows=new IdentityHashMap<>();private final Map<Object,Set<UUID>> discovered=new IdentityHashMap<>();
    private final ArrayDeque<Push> pushes=new ArrayDeque<>();
    private int emission;private long secondAt,savedAt;private boolean dirty;private long opened,taken,picked,dug,safesOpened,chestsOpened,bodiesOpened,rewards,mailed;private String error="";

    LootContainers(LootMapIndex index,LootTables tables,Host host,Path file,RandomGenerator random){this.index=index;this.tables=tables;this.host=host;this.file=file;this.random=random;load();}

    // packets
    /** True when handled. Must run before the portal lookup and the trade and storage handling. */
    boolean packet(Object viewer,int id,byte[] body){
        if(!tables.flag("enabled"))return false;
        try{switch(id){
            case LootPackets.INTERACT->{var id2=LootPackets.uuid(body);var gift=newYear==null?null:newYear.get(id2);if(gift!=null){pickGift(viewer,gift);return true;}var sack=sacks.get(id2);if(sack!=null){openSack(viewer,sack);return true;}if(press.test(viewer,id2))return true;var spot=index.get(id2);if(spot==null)spot=placed.get(id2);if(spot==null||spot.kind().equals(LootMapIndex.CHARGER))return false;interact(viewer,spot);return true;}
            case LootPackets.SEARCH_BODY->{if(body.length==4)openBody(viewer,Wire.input(body).readInt());return true;}
            case LootPackets.SAFE_OPEN->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)openSafe(viewer,spot);return true;}
            case LootPackets.DIG_STATUS->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)host.send(viewer,LootPackets.dig(spot.id(),digStatus(viewer,spot)));return true;}
            case LootPackets.DIG_DONE->{var spot=index.get(LootPackets.uuid(body));if(spot!=null)dig(viewer,spot);return true;}
            case LootPackets.SAFE_SOUND,LootPackets.SAFE_CANCEL,LootPackets.HOLD_END->{return true;} // sounds for other players only
            case LootPackets.SCREEN_CLOSED->{closed(viewer);return false;} // other handlers need it too
            case LootPackets.RUST_CLOSED->{if(body.length==4&&(((body[0]&255)<<8)|(body[1]&255))==LootPackets.WINDOW){closed(viewer);return true;}return false;}
            case VendorCart.MOVE,VendorCart.QUICK,VendorCart.SPLIT,VendorCart.BOLT,VendorCart.PLATE->{Integer owner=VendorCart.owner(id,body);if(owner==null||owner!=LootPackets.WINDOW)return false;move(viewer,id,body);return true;}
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
        close(viewer);var box=boxes.get(spot.id());if(box!=null&&box.open.isEmpty()&&box.grid.reserved.isEmpty()&&box.resetAt<=now){boxes.remove(spot.id());box=null;}
        if(box==null){box=new Box();box.grid=Grid.pack(tables.container(spot.asset(),spot.x(),spot.z(),random),host);box.resetAt=now+(long)(tables.number("halfLootedMinutes")*60_000);boxes.put(spot.id(),box);if(box.grid.cells.isEmpty())emptied(box,now);}
        box.open.add(viewer);opened++;dirty=true;show(spot,box);
        broadcast(spot.chunk(),LootPackets.event(host.handle(spot.id()),"chest_open"));
        window(viewer,new Window(spot,box.grid,box,null));
    }
    private void emptied(Box box,long now){box.resetAt=now+tables.minutes("refillMinutes",random);}
    private void window(Object viewer,Window w){String key=tables.nameKey(w.spot.asset());window(viewer,w,key==null?BarterTreePackets.Text.literal("Содержимое"):BarterTreePackets.Text.key(key),0);}
    /** until = the window counts down to the moment its contents disappear, 0 = no limit. */
    private void window(Object viewer,Window w,BarterTreePackets.Text title,long until){
        windows.put(viewer,w);host.send(viewer,Wire.concat(LootPackets.open(title,LootPackets.COLUMNS,w.grid.rows,LootPackets.WINDOW,until),w.grid.snapshot()));
    }
    private void show(Spot spot,Box box){String state=box.grid.cells.isEmpty()?"empty":"not_empty";if(!state.equals(box.state)){box.state=state;broadcast(spot.chunk(),look(spot,state));}}
    /** Object state and the "empty" flag. */
    private byte[] look(Spot spot,String state){int handle=host.handle(spot.id());return Wire.concat(LootPackets.objectStates(host.tick(),List.of(new LootPackets.ObjectState(handle,state,System.currentTimeMillis()))),LootPackets.lootableEmpty(handle,state.equals("empty")));}
    private void broadcast(long chunk,byte[] frames){for(Object v:host.viewers(chunk))host.send(v,frames);}

    /** Abort queued requests even if the UI has already closed. An in-flight operation still owns its reserved cell. */
    void close(Object viewer){
        var w=windows.get(viewer);if(w==null)return;w.queue.clear();closed(viewer);windows.remove(viewer,w);
    }
    /** The UI sends this immediately after "take all". Keep the window reachable until the last reply. */
    private void closed(Object viewer){
        var w=windows.get(viewer);if(w==null)return;
        if(!w.closed){
            w.closed=true;
            if(w.box!=null){w.box.open.remove(viewer);if(w.box.open.isEmpty())broadcast(w.spot.chunk(),LootPackets.event(host.handle(w.spot.id()),"chest_close"));}
        }
        if(!w.busy&&w.queue.isEmpty()&&windows.remove(viewer,w))finish(viewer,w);
    }
    private void invalidate(Grid grid){
        for(Object v:List.copyOf(windows.keySet())){var w=windows.get(v);if(w!=null&&w.grid==grid)close(v);}
    }
    private void finish(Object viewer,Window w){
        if(!w.grid.cells.isEmpty())return;
        if(w.safe!=null){w.safe.available=false;dirty=true;if(host.position(viewer)!=null)syncSafes(viewer,false);}
        else if(w.done!=null)w.done.run();
    }
    private void refresh(Object viewer,Window w){
        if(windows.get(viewer)!=w)return;
        if(w.queue.isEmpty())host.backpack(viewer);
        if(!w.closed&&windows.get(viewer)==w)host.send(viewer,w.grid.snapshot());
    }
    private void ack(Object viewer,int seq){host.send(viewer,InventoryPackets.ack(LootPackets.WINDOW,seq));}
    private void move(Object viewer,int id,byte[] body)throws IOException{
        var w=windows.get(viewer);int seq=VendorCart.sequence(id,body);
        if(w==null||w.closed||id!=LootPackets.MOVE&&id!=LootPackets.QUICK&&id!=LootPackets.SPLIT){ack(viewer,seq);return;}
        if(w.queue.size()>=512){ack(viewer,seq);return;}
        w.queue.add(LootPackets.move(id,body));next(viewer,w);
    }
    /** Callbacks can be synchronous. Never recurse through a queue or send a late reply to a replacement window. */
    private void answered(Object viewer,Window w,LootPackets.Move m,boolean again){
        w.busy=false;
        if(windows.get(viewer)!=w){
            if(w.grid.cells.isEmpty()&&windows.values().stream().noneMatch(open->open.grid==w.grid))finish(viewer,w);
            return;
        }
        if(again)refresh(viewer,w);
        if(windows.get(viewer)==w)ack(viewer,m.seq());
        next(viewer,w);
    }
    private void next(Object viewer,Window w){
        if(w.pumping)return;w.pumping=true;
        try{while(!w.busy&&windows.get(viewer)==w){
            if(!near(viewer,w.at,WINDOW_REACH)){close(viewer);return;}
            var m=w.queue.poll();if(m==null){if(w.closed)closed(viewer);return;}
            if(m.from().aggregate()==0&&m.to().aggregate()==1){
                int slot=m.from().slot();var d=w.grid.cells.get(slot);
                // Keep the committed contents intact until inventory storage accepts the change.
                if(d==null||!w.grid.reserved.add(slot)){answered(viewer,w,m,true);continue;}
                int n=m.count()<=0?d.count():Math.min(m.count(),d.count());var part=d.part(n);
                w.busy=true;
                try{host.give(viewer,List.of(part),()->{
                    w.grid.reserved.remove(slot);
                    if(n==d.count())w.grid.cells.remove(slot);else w.grid.cells.put(slot,d.part(d.count()-n));
                    taken++;dirty=true;changed(w,viewer);answered(viewer,w,m,true);
                },why->{
                    w.grid.reserved.remove(slot);
                    if(windows.get(viewer)==w){
                        host.say(viewer,"inventory_full".equals(why)?"В рюкзаке нет места.":"Не удалось взять предмет ("+why+").");
                        for(LootPackets.Move q;(q=w.queue.poll())!=null;)ack(viewer,q.seq());
                    }
                    answered(viewer,w,m,true);
                });}catch(RuntimeException failure){w.grid.reserved.remove(slot);w.busy=false;throw failure;}
            }else if(m.from().aggregate()==1&&m.to().aggregate()==1){
                w.busy=true;try{host.move(viewer,m.from(),m.to(),m.count(),m.split(),()->answered(viewer,w,m,false),why->answered(viewer,w,m,true));}
                catch(RuntimeException failure){w.busy=false;throw failure;}
            }else answered(viewer,w,m,true); // containers accept no items
        }}finally{w.pumping=false;}
    }
    private void changed(Window w,Object by){
        if(w.box==null){for(var e:List.copyOf(windows.entrySet()))if(e.getKey()!=by&&e.getValue().grid==w.grid)host.send(e.getKey(),w.grid.snapshot());return;}if(w.grid.cells.isEmpty())emptied(w.box,System.currentTimeMillis());show(w.spot,w.box);
        for(Object other:List.copyOf(w.box.open))if(other!=by)host.send(other,w.grid.snapshot());
    }

    // herbs, minerals, barter pickups
    private final Set<UUID> gathering=new HashSet<>();
    private void pick(Object viewer,Spot spot){
        long now=System.currentTimeMillis();
        if(gone.containsKey(spot.id())||cooling.getOrDefault(spot.id(),0L)>now||gathering.contains(spot.id()))return;
        int cooldown=tables.cooldownSeconds(spot.asset());
        gather(viewer,spot.id(),tables.collectible(spot.asset(),random),()->{
            long collected=System.currentTimeMillis();
            if(cooldown>0){
                cooling.put(spot.id(),collected+cooldown*1000L);broadcast(spot.chunk(),state(spot,"empty",collected));
            }else{
                gone.put(spot.id(),collected+tables.minutes(LootTables.barterPickup(spot.asset())?"barterPickupRespawnMinutes":"herbRespawnMinutes",random));
                broadcast(spot.chunk(),LootPackets.kill(host.handle(spot.id())));
            }
            picked++;dirty=true;
        });
    }
    // New Year gifts and storm supplies on the ground
    private NewYear newYear;
    void newYear(NewYear event,Collection<?> everybody){
        newYear=event;for(var s:event.all())for(Object v:host.viewers(s.chunk()))if(everybody.contains(v))showBox(v,s);
    }
    private void pickGift(Object viewer,Spot spot){
        if(!near(viewer,spot,REACH)||gathering.contains(spot.id()))return;
        gather(viewer,spot.id(),newYear.open(spot,random),()->{newYear.taken(spot.id(),System.currentTimeMillis(),random);hide(spot);picked++;});
    }
    private void hide(Spot spot){for(var seen:visibleBoxes.values())seen.remove(spot.id());broadcast(spot.chunk(),LootPackets.kill(host.handle(spot.id())));}
    void giftsChanged(NewYear.Change change){
        change.removed().forEach(this::hide);for(var s:change.added())for(Object v:host.viewers(s.chunk()))showBox(v,s);
    }
    /** Objects of the storm events; press = F on one of them. */
    private final Map<UUID,Spot> props=new LinkedHashMap<>();java.util.function.BiPredicate<Object,UUID> press=(viewer,id)->false;
    void showProp(Spot spot){props.put(spot.id(),spot);for(Object v:host.viewers(spot.chunk()))showBox(v,spot);}
    void hideProp(Spot spot){if(props.remove(spot.id())!=null)hide(spot);}
    private byte[] state(Spot spot,String state,long now){return LootPackets.objectStates(host.tick(),List.of(new LootPackets.ObjectState(host.handle(spot.id()),state,now)));}
    /** Reserve across players, but only remove the source after the complete grant succeeds. */
    void gather(Object viewer,UUID id,List<LootTables.Drop> drops,Runnable collected){
        if(!gathering.add(id))return;
        if(drops.isEmpty()){gathering.remove(id);collected.run();return;}
        try{host.give(viewer,drops,()->{
            gathering.remove(id);collected.run();
        },why->{
            gathering.remove(id);
            if(host.position(viewer)!=null)host.say(viewer,"inventory_full".equals(why)||"creative_inventory_full".equals(why)?"В рюкзаке нет места.":"Не удалось собрать предмет. Попробуйте ещё раз.");
        });}catch(RuntimeException failure){gathering.remove(id);throw failure;}
    }

    // dig spots
    /** Radius of the detector in the hands, else of the best one in the backpack, 0 = none for this spot. The client beeps by the same rule. */
    private double scan(Object viewer,Spot spot){
        if(!tables.flag("digNeedsDetector"))return LootTables.scanRadius(0,true);
        double best=0;int hands=0;for(int item:tables.detectors(spot.preset())){int how=host.detecting(viewer,item);if(how==0||how<hands)continue;if(how>hands){hands=how;best=0;}best=Math.max(best,LootTables.scanRadius(item,how==2));}return best;
    }
    private int digStatus(Object viewer,Spot spot){
        if(signalDig(viewer,spot)!=null){if(!near(viewer,spot,FOUND))return LootPackets.HIDDEN;discover(viewer,spot.id());return LootPackets.DISCOVERED;}
        if(!tables.digOpen(spot.preset()))return LootPackets.HIDDEN;if(gone.containsKey(spot.id()))return LootPackets.MINED;
        if(scan(viewer,spot)<=0||!near(viewer,spot,FOUND))return LootPackets.HIDDEN;
        discover(viewer,spot.id());
        return LootPackets.DISCOVERED;
    }
    private void discover(Object viewer,UUID spot){if(discovered.computeIfAbsent(viewer,k->new HashSet<>()).add(spot))for(long wait:new long[]{2000,6000})reminders.add(new Reminder(viewer,spot,System.currentTimeMillis()+wait));}
    /** A client that is still loading the place drops the first message, so it is told again. */
    private record Reminder(Object viewer,UUID spot,long at){}
    private final List<Reminder> reminders=new ArrayList<>();
    private void remind(long now){
        reminders.removeIf(r->{
            if(r.at()>now)return false;
            if(discovered.getOrDefault(r.viewer(),Set.of()).contains(r.spot())&&(!gone.containsKey(r.spot())||signalDigs.getOrDefault(host.character(r.viewer()),Map.of()).containsKey(r.spot())))host.send(r.viewer(),LootPackets.dig(r.spot(),LootPackets.DISCOVERED));
            return true;
        });
    }
    private final Map<Object,Spot> targets=new IdentityHashMap<>();
    /** The detector's beeps and arrow follow the nearest stash; a new one takes over only when it is clearly nearer. */
    private void detect(Object viewer,double[] at){
        Spot old=targets.get(viewer),best=null;double least=Double.MAX_VALUE;
        for(var s:index.near("mineable_object",at[0],at[1],at[2],LootTables.WIDEST_SCAN)){
            double reach=scan(viewer,s);if(reach<=0||gone.containsKey(s.id())||!tables.digOpen(s.preset())||!near(viewer,s,reach))continue;
            double d=Math.sqrt((s.x()-at[0])*(s.x()-at[0])+(s.y()-at[1])*(s.y()-at[1])+(s.z()-at[2])*(s.z()-at[2]))-(old!=null&&old.id().equals(s.id())?2:0);
            if(d<least){least=d;best=s;}
        }
        if(old==null?best==null:best!=null&&best.id().equals(old.id()))return;
        if(best==null)targets.remove(viewer);else targets.put(viewer,best);
        host.detector(viewer,best==null?null:new double[]{best.x(),best.y(),best.z()});
    }
    /** One stash per spawnRateSec comes back in the whole area of a kind, so a spot waits longer the more of them are dug out. The game picks new places, ours are fixed, so one hole rests at least digRestMinutes. */
    private long digWait(Spot spot){
        long empty=1;for(UUID id:gone.keySet()){var s=index.get(id);if(s!=null&&spot.preset().equals(s.preset()))empty++;}
        return Math.round(Math.max(tables.number("digRestMinutes")*60_000,tables.digSeconds(spot.preset())*1000*tables.number("digRespawnFactor")*empty)*random.nextDouble(.8,1.2));
    }
    /** Life of a dug out box in the game itself. */
    private static final long DUG_TIME=600_000;
    private void dig(Object viewer,Spot spot){
        if(!spot.kind().equals("mineable_object")||!near(viewer,spot,REACH)||gone.containsKey(spot.id())&&signalDig(viewer,spot)==null||!discovered.getOrDefault(viewer,Set.of()).contains(spot.id()))return;
        long now=System.currentTimeMillis();var pattern=pattern();if(pattern==null)return;var signal=signalDig(viewer,spot);
        var box=pattern.dugBox(UUID.randomUUID(),spot.x(),spot.y(),spot.z(),host.name(viewer),now+DUG_TIME);if(box==null)return;
        var found=new ArrayList<>(signal!=null?signal.drops():tables.dig(spot.preset(),random));if(newYear!=null)found.addAll(newYear.roll(spot.x(),spot.z(),NyRewards.Source.DIG,random));
        if(signal!=null)signalDigs.get(host.character(viewer)).remove(spot.id());
        gone.put(spot.id(),now+digWait(spot));dug++;dirty=true;
        for(Object v:host.viewers(spot.chunk()))host.send(v,LootPackets.dig(spot.id(),digStatus(v,spot))); // a friend with the same signal still digs his own
        if(found.isEmpty())return;
        var sack=new Sack(box,host.character(viewer),Grid.pack(found,host),now+DUG_TIME,null,new java.util.concurrent.atomic.AtomicReference<>(signal==null?null:signal.opened()));sacks.put(box.id(),sack);
        for(Object v:host.viewers(box.chunk()))showBox(v,box);
    }

    // found signals, per player
    private record SignalDig(List<LootTables.Drop> drops,long until,Consumer<Object> opened){}
    private final Map<UUID,Map<UUID,SignalDig>> signalDigs=new HashMap<>();
    private SignalDig signalDig(Object viewer,Spot spot){var d=signalDigs.getOrDefault(host.character(viewer),Map.of()).get(spot.id());return d==null||d.until()<=System.currentTimeMillis()?null:d;}
    /** The box of the map gets loot for this player, or the dig spot shows up for this player. */
    boolean signal(Object viewer,UUID place,String title,List<LootTables.Drop> drops,long now,long until,Consumer<Object> opened){
        var spot=index.get(place);if(spot==null||drops.isEmpty()||!tables.flag("enabled"))return false;UUID owner=host.character(viewer);
        if(spot.kind().equals("mineable_object")){
            signalDigs.computeIfAbsent(owner,k->new HashMap<>()).put(place,new SignalDig(drops,until,opened));
            discover(viewer,place);host.send(viewer,LootPackets.dig(place,LootPackets.DISCOVERED));return true;
        }
        if(!spot.kind().equals(REWARD_BOX)||chests.getOrDefault(owner,Map.of()).containsKey(place))return false;
        var grid=Grid.pack(drops,host);if(grid.overflow)return false;
        chests.computeIfAbsent(owner,k->new HashMap<>()).put(place,new Chest(grid,until,title,opened));
        host.send(viewer,LootPackets.personalDrop(place,LootPackets.LOOT_AND_WAYPOINT,now,until));return true;
    }

    // safes, per player
    private record Unlock(UUID player,UUID spot){}
    private final Set<Unlock> unlocking=new HashSet<>();
    private void openSafe(Object viewer,Spot spot){
        if(!spot.kind().equals("keys/lootable_safe")||!near(viewer,spot,REACH))return;
        var rules=tables.safe(spot.asset(),spot.x(),spot.z());if(rules==null)return;
        UUID owner=host.character(viewer);var known=safes.getOrDefault(owner,Map.of()).get(spot.id());
        if(known!=null){
            if(known.available&&System.currentTimeMillis()<known.openedAt+known.wipeSeconds*1000){
                close(viewer);if(known.available)window(viewer,new Window(spot,known.grid,null,known));
            }
            return;
        }
        if(rules.key()==null||!host.carries(viewer,rules.key()))return;
        var unlock=new Unlock(owner,spot.id());if(!unlocking.add(unlock))return;
        // Pending debits must never be shown or saved as an opened, empty safe.
        var previous=windows.get(viewer);
        try{
            var safe=new Safe();safe.wipeSeconds=rules.wipeSeconds();safe.grid=Grid.pack(tables.safeLoot(rules,random),host);
            host.take(viewer,rules.key(),1,()->{
                unlocking.remove(unlock);safe.openedAt=System.currentTimeMillis();safe.available=true;
                safes.computeIfAbsent(owner,k->new HashMap<>()).put(spot.id(),safe);safesOpened++;dirty=true;
                if(host.position(viewer)==null||!owner.equals(host.character(viewer)))return;
                syncSafes(viewer,false);
                if(previous==windows.get(viewer)&&near(viewer,spot,REACH)){
                    close(viewer);window(viewer,new Window(spot,safe.grid,null,safe));
                }
            },why->{
                unlocking.remove(unlock);
                if(host.position(viewer)!=null)host.say(viewer,"Ключ не удалось использовать ("+why+").");
            });
        }catch(RuntimeException failure){unlocking.remove(unlock);throw failure;}
    }
    /** The client keeps its list of opened safes; clear = replace it. */
    void syncSafes(Object viewer,boolean clear){
        var rows=new ArrayList<LootPackets.Safe>();safes.getOrDefault(host.character(viewer),Map.of()).forEach((id,s)->{var p=index.get(id);if(p!=null)rows.add(new LootPackets.Safe(id,s.available,p.x(),p.y(),p.z(),s.openedAt,emission,s.wipeSeconds));});
        if(clear||!rows.isEmpty())host.send(viewer,LootPackets.safes(rows,clear));
    }
    /** Safes can be opened again after an emission. */
    void emissionEnded(Collection<?> everybody){emission++;safes.clear();dirty=true;for(Object v:everybody){var w=windows.get(v);if(w!=null&&w.safe!=null)close(v);syncSafes(v,true);}}

    // reward boxes, per player
    private static final String REWARD_BOX="personal_drop";
    /** Prefer a matching native lair. Never replace a player's unclaimed loot with a second clear. */
    boolean campCleared(Object viewer,LivingWorld.Cleared clear,List<LootTables.Drop> drops,long now,Consumer<Object> opened){
        if(!tables.flag("enabled")||drops.isEmpty())return false;
        var grid=Grid.pack(drops,host);if(grid.overflow)return false;
        var den=clear.den();var at=den.at();UUID owner=host.character(viewer);var mine=chests.getOrDefault(owner,Map.of());
        var nearby=index.near(REWARD_BOX,at.x(),at.y(),at.z(),60);
        var assets=den.id().matches("storm:(rescue|heater|ice):.*")?List.of("personal_drop_case","common_lair_loot"):List.of(den.kind()==WorldCamps.Kind.ZOMBIE||den.kind()==WorldCamps.Kind.FIGHTER?"mob_lair_loot":den.species()+"_lair_loot",den.kind()==WorldCamps.Kind.FIGHTER?"wnorth_loot":"common_lair_loot","common_lair_loot","personal_drop_case");
        Spot spot=null;
        for(String asset:assets){
            for(var s:nearby)if(s.asset().equals(asset)&&!mine.containsKey(s.id())&&WorldEvents.named(s.title(),den)){spot=s;break;}
            if(spot!=null)break;
        }
        if(spot==null)spot=place(clear,assets,mine);
        if(spot==null)return false;
        long until=now+(long)(tables.number("campChestMinutes")*60_000);
        chests.computeIfAbsent(owner,k->new HashMap<>()).put(spot.id(),new Chest(grid,until,den.name(),opened));rewards++;
        host.send(viewer,LootPackets.personalDrop(spot.id(),LootPackets.LOOT_AND_WAYPOINT,now,until));
        return true;
    }
    void mailed(){mailed++;}
    private Spot place(LivingWorld.Cleared clear,List<String> assets,Map<UUID,Chest> mine){
        UUID id=UUID.nameUUIDFromBytes((REWARD_BOX+":"+clear.den().id()).getBytes(StandardCharsets.UTF_8));
        if(mine.containsKey(id)||index.get(id)!=null)return null;
        var existing=placed.get(id);if(existing!=null)return existing;
        var floor=clear.floor();Spot pattern=null;
        for(String asset:assets){pattern=index.template(asset);if(pattern!=null)break;}
        if(pattern==null)return null;
        var spot=pattern.moved(id,floor.x(),floor.y(),floor.z()).titled(WorldEvents.title(WorldCamps.type(clear.den())));
        placed.put(id,spot);
        for(Object v:host.viewers(spot.chunk()))showBox(v,spot);
        return spot;
    }
    private void showBox(Object viewer,Spot spot){
        if(visibleBoxes.computeIfAbsent(viewer,k->new HashSet<>()).add(spot.id()))
            host.send(viewer,LootPackets.add(host.world(),List.of(spot.wire(host.handle(spot.id())))));
    }
    private void openChest(Object viewer,Spot spot){
        UUID owner=host.character(viewer);var chest=chests.getOrDefault(owner,Map.of()).get(spot.id());if(chest==null||chest.until<=System.currentTimeMillis())return;
        close(viewer);if(chests.getOrDefault(owner,Map.of()).get(spot.id())!=chest)return;chestsOpened++;
        window(viewer,new Window(new double[]{spot.x(),spot.y(),spot.z()},chest.grid,()->finished(viewer,owner,spot.id(),chest)),BarterTreePackets.Text.literal(chest.title),chest.until);
        chest.open(viewer);
    }
    private void finished(Object viewer,UUID owner,UUID id,Chest chest){
        var mine=chests.get(owner);if(mine==null||!mine.remove(id,chest))return;if(mine.isEmpty())chests.remove(owner);
        host.send(viewer,LootPackets.personalDrop(id,LootPackets.NO_LOOT,System.currentTimeMillis(),0));unused();
    }
    private void expireChests(Collection<?> everybody,long now){
        if(chests.isEmpty())return;
        for(var owners=chests.entrySet().iterator();owners.hasNext();){
            var owner=owners.next();
            for(var it=owner.getValue().entrySet().iterator();it.hasNext();){
                var e=it.next();var chest=e.getValue();if(chest.until>now)continue;
                UUID id=e.getKey();it.remove();invalidate(chest.grid);
                for(Object v:everybody)if(owner.getKey().equals(host.character(v)))host.send(v,LootPackets.personalDrop(id,LootPackets.NO_LOOT,now,0));
            }
            if(owner.getValue().isEmpty())owners.remove();
        }
    }
    /** Takes away placed boxes nobody has a reward in, including offline owners. */
    private void unused(){
        for(var it=placed.values().iterator();it.hasNext();){
            var s=it.next();if(chests.values().stream().anyMatch(m->m.containsKey(s.id())))continue;
            it.remove();hide(s);
        }
    }

    // bodies, only for the player who made the kill
    void body(Object viewer,int entity,double[] at,BarterTreePackets.Text title,List<LootTables.Drop> drops){bodyGone(entity);bodies.put(entity,new Body(host.character(viewer),at.clone(),title,Grid.pack(drops,host)));}
    void bodyGone(int entity){var old=bodies.remove(entity);if(old!=null)invalidate(old.grid());}
    private void openBody(Object viewer,int entity){
        for(var bag:bags.entrySet())if(bag.getValue()==entity){openSack(viewer,sacks.get(bag.getKey()));return;}
        var body=bodies.get(entity);if(body==null||!body.owner().equals(host.character(viewer))||!near(viewer,body.at(),REACH))return;close(viewer);bodiesOpened++;
        window(viewer,new Window(body.at(),body.grid(),()->{if(bodies.remove(entity,body))host.emptied(entity);}),body.title(),0);
    }

    // backpacks of dead players, open to everybody, and boxes from the ground, open to the player who dug
    /** The game keeps a lost backpack on the ground for an hour. */
    static final long SACK_TIME=60*60_000L;
    /** name = the dead player, null = a box from the ground. opened: runs once, when the owner opens the box. */
    private record Sack(Spot spot,UUID owner,Grid grid,long until,String name,java.util.concurrent.atomic.AtomicReference<Consumer<Object>> opened){
        boolean dug(){return name==null;}
        double[] at(){return new double[]{spot.x(),spot.y(),spot.z()};}
    }
    /** Backpack -> number of its entity, and what every player has been shown. */
    private final Map<UUID,Integer> bags=new HashMap<>();private final Map<Object,Set<UUID>> visibleBags=new IdentityHashMap<>();
    private final Map<UUID,Sack> sacks=new HashMap<>();private long sacksLeft;
    boolean sackPossible(){return tables.flag("enabled");}
    private Spot pattern(){for(String asset:List.of("npc_backpack_loot","personal_drop_case","mob_lair_loot","common_lair_loot")){var p=index.template(asset);if(p!=null)return p;}return null;}
    void sack(UUID owner,String name,double[] at,List<LootTables.Drop> drops,long now){
        int n=0;for(int from=0;from<drops.size();){
            int to=drops.size();var grid=Grid.pack(drops.subList(from,to),host);
            while(grid.overflow&&to-from>1){to=from+(to-from)/2;grid=Grid.pack(drops.subList(from,to),host);}
            var spot=sackSpot(UUID.randomUUID(),at[0]+.5*n++,at[1],at[2]);
            var sack=new Sack(spot,owner,grid,now+SACK_TIME,name,new java.util.concurrent.atomic.AtomicReference<>());sacks.put(spot.id(),sack);sacksLeft++;from=to;dirty=true;savedAt=0;
        }
    }
    private Spot sackSpot(UUID id,double x,double y,double z){
        return new Spot(id,"lost_backpack","bag",(float)x,(float)y,(float)z,(int)Math.floor(x/16),(int)Math.floor(z/16),"",false,"",new byte[0]);
    }
    private void showBags(Object viewer){
        var seen=visibleBags.computeIfAbsent(viewer,k->new HashSet<>());
        for(var s:List.copyOf(sacks.values())){ // sending can end the session of this player
            UUID id=s.spot().id();if(s.dug())continue;boolean here=host.grounded(viewer,s.at());if(here==seen.contains(id))continue;
            int entity=bags.computeIfAbsent(id,k->host.entity());
            if(here){seen.add(id);host.send(viewer,GamePackets.corpseBag(entity,s.name(),id.hashCode(),s.at(),id.hashCode()%360));}
            else{seen.remove(id);host.send(viewer,GamePackets.entityGone(entity));}
        }
    }
    /** The client starts with an empty world again after a jump or a new life. */
    void forgetBags(Object viewer){visibleBags.remove(viewer);}
    private void removed(Sack sack){
        dirty=true;invalidate(sack.grid());if(sack.dug()){hide(sack.spot());return;}
        UUID id=sack.spot().id();Integer entity=bags.remove(id);if(entity==null)return;
        for(Object viewer:new ArrayList<>(visibleBags.keySet())){var seen=visibleBags.get(viewer);if(seen!=null&&seen.remove(id))host.send(viewer,GamePackets.entityGone(entity));}host.release(entity);
    }
    private void openSack(Object viewer,Sack sack){
        if(!near(viewer,sack.spot(),REACH)||sack.dug()&&!sack.owner().equals(host.character(viewer)))return;close(viewer);if(sacks.get(sack.spot().id())!=sack)return;
        var once=sack.opened().getAndSet(null);if(once!=null)once.accept(viewer);
        var w=new Window(sack.at(),sack.grid(),()->{if(sacks.remove(sack.spot().id(),sack))removed(sack);});
        if(sack.dug()){window(viewer,w,BarterTreePackets.Text.key("go.mining_box.name"),sack.until());return;}
        windows.put(viewer,w);
        host.send(viewer,Wire.concat(LootPackets.openDeath(sack.name(),BarterTreePackets.Text.literal(("Останки "+sack.name()).strip()),LootPackets.COLUMNS,w.grid.rows,LootPackets.WINDOW,sack.until()),w.grid.snapshot()));
    }
    private void expireSacks(long now){for(var it=sacks.values().iterator();it.hasNext();){var s=it.next();if(s.until()>now)continue;it.remove();removed(s);}}

    // object states
    /** The objects exist on the client a moment after the chunk, so states are sent after 1.5 s and 6 s. */
    void chunkShown(Object viewer,long chunk){
        boolean any=!index.chunk(chunk).isEmpty();var seen=visibleBoxes.get(viewer);
        for(var s:placed.values())if(s.chunk()==chunk){any=true;if(seen!=null)seen.remove(s.id());}
        var shownBags=visibleBags.get(viewer);
        for(var s:sacks.values())if(s.spot().chunk()==chunk){if(!s.dug()){if(shownBags!=null)shownBags.remove(s.spot().id());continue;}any=true;if(seen!=null)seen.remove(s.spot().id());}
        for(var s:props.values())if(s.chunk()==chunk){any=true;if(seen!=null)seen.remove(s.id());}
        if(newYear!=null)for(var s:newYear.chunk(chunk)){any=true;if(seen!=null)seen.remove(s.id());}
        var close=approached.get(viewer);if(close!=null)close.remove(chunk);
        // A box captured as looted stays shut until its new state arrives, and a client that is still loading drops it.
        if(!any)return;long now=System.currentTimeMillis();for(long wait:new long[]{1500,6000,20_000,60_000})pushes.add(new Push(viewer,chunk,now+wait));}
    /** The states once more when a player comes near: that chunk is certainly loaded by then. */
    private void approach(Object viewer,double[] at,long now){
        var done=approached.computeIfAbsent(viewer,k->new HashSet<>());int cx=(int)Math.floor(at[0]/16),cz=(int)Math.floor(at[2]/16);
        done.removeIf(key->Math.abs((int)(key>>32)-cx)>3||Math.abs(key.intValue()-cz)>3);
        for(int dx=-2;dx<=2;dx++)for(int dz=-2;dz<=2;dz++){long key=((long)(cx+dx)<<32)|((cz+dz)&0xffffffffL);
            if(!done.contains(key)&&host.visible(viewer,key)){done.add(key);repeat(viewer,key,now);}}
    }
    private void repeat(Object viewer,long chunk,long now){byte[] frames=current(chunk);if(frames!=null)host.send(viewer,frames);rewards(viewer,chunk,now);}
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
        for(var s:placed.values())if(s.chunk()==chunk)showBox(viewer,s);
        for(var s:props.values())if(s.chunk()==chunk)showBox(viewer,s);
        if(newYear!=null)for(var s:newYear.chunk(chunk))showBox(viewer,s);
        for(var s:sacks.values())if(s.dug()&&s.spot().chunk()==chunk)showBox(viewer,s.spot());
        chests.getOrDefault(host.character(viewer),Map.of()).forEach((id,c)->{var s=index.get(id)==null?placed.get(id):index.get(id);if(s!=null&&s.chunk()==chunk&&c.until>now)host.send(viewer,LootPackets.personalDrop(id,LootPackets.LOOT_AND_WAYPOINT,now,c.until));});
    }
    void left(Object viewer){close(viewer);visibleBoxes.remove(viewer);visibleBags.remove(viewer);approached.remove(viewer);discovered.remove(viewer);targets.remove(viewer);pushes.removeIf(p->p.viewer()==viewer);reminders.removeIf(r->r.viewer()==viewer);}

    /** Called every server step, works once a second. */
    void tick(Collection<?> everybody,long now){
        if(now<secondAt)return;secondAt=now+1000;
        expireChests(everybody,now);expireSacks(now);for(Object v:everybody)showBags(v);
        var due=new ArrayList<Push>();
        for(var it=pushes.iterator();it.hasNext();){var p=it.next();if(p.at()<=now){it.remove();due.add(p);}}
        for(var p:due)if(host.visible(p.viewer(),p.chunk()))repeat(p.viewer(),p.chunk(),now);
        for(var it=boxes.entrySet().iterator();it.hasNext();){var e=it.next();var b=e.getValue();if(b.resetAt>now||!b.open.isEmpty()||!b.grid.reserved.isEmpty())continue;it.remove();dirty=true;var s=index.get(e.getKey());if(s!=null)broadcast(s.chunk(),look(s,"closed"));}
        for(var it=cooling.entrySet().iterator();it.hasNext();){var e=it.next();if(e.getValue()>now)continue;it.remove();var s=index.get(e.getKey());if(s!=null)broadcast(s.chunk(),state(s,"full",now));}
        for(var it=gone.entrySet().iterator();it.hasNext();){var e=it.next();if(e.getValue()>now)continue;it.remove();dirty=true;var s=index.get(e.getKey());if(s==null)continue;
            if(s.kind().equals("collectible"))broadcast(s.chunk(),LootPackets.add(host.world(),List.of(s.wire(host.handle(s.id())))));
            else for(Object v:host.viewers(s.chunk()))host.send(v,LootPackets.dig(s.id(),digStatus(v,s)));}
        for(Object v:everybody){
            var w=windows.get(v);if(w!=null&&!near(v,w.at,WINDOW_REACH))close(v);
            double[] p=host.position(v);if(p==null)continue;approach(v,p,now);var seen=discovered.computeIfAbsent(v,k->new HashSet<>());double range=FOUND;detect(v,p);
            for(var s:index.near("mineable_object",p[0],p[1],p[2],range))if(!seen.contains(s.id())&&!gone.containsKey(s.id())&&digStatus(v,s)==LootPackets.DISCOVERED)host.send(v,LootPackets.dig(s.id(),LootPackets.DISCOVERED));
            seen.removeIf(id->{var s=index.get(id);if(s==null)return true;if(near(v,s,range*2))return false;if(!gone.containsKey(id))host.send(v,LootPackets.dig(id,LootPackets.HIDDEN));return true;});
            safes.getOrDefault(host.character(v),Map.of()).forEach((id,s)->{var open=windows.get(v);if(s.available&&now>s.openedAt+s.wipeSeconds*1000&&(open==null||open.safe!=s)){s.available=false;dirty=true;syncSafes(v,false);}});
        }
        remind(now);
        if(!placed.isEmpty())unused();
        if(dirty&&now>savedAt+10_000)save();
    }

    // persistence
    private static JsonObject json(Grid g){var o=new JsonObject();o.addProperty("rows",g.rows);var a=new JsonArray();g.cells.forEach((slot,d)->{var c=new JsonObject();c.addProperty("slot",slot);c.addProperty("item",d.item());c.addProperty("count",d.count());c.addProperty("meta",d.metadata());if(d.tags()!=null)c.add("tags",d.tags());if(d.whole()!=null)c.add("whole",d.whole().json());a.add(c);});o.add("cells",a);return o;}
    private static Grid grid(JsonObject o){var g=new Grid();g.rows=Math.max(1,Math.min(MAX_ROWS,o.get("rows").getAsInt()));for(var e:o.getAsJsonArray("cells")){var c=e.getAsJsonObject();g.cells.put(c.get("slot").getAsInt(),new LootTables.Drop(c.get("item").getAsInt(),c.get("count").getAsInt(),c.get("meta").getAsInt(),c.has("tags")?c.getAsJsonObject("tags"):null,c.has("whole")?ItemStack.read(c.getAsJsonObject("whole")):null));}return g;}
    void save(){
        dirty=false;savedAt=System.currentTimeMillis();if(file==null)return;var root=new JsonObject();root.addProperty("emission",emission);
        var b=new JsonObject();boxes.forEach((id,x)->{var o=json(x.grid);o.addProperty("reset",x.resetAt);b.add(id.toString(),o);});root.add("boxes",b);
        var g=new JsonObject();gone.forEach((id,at)->g.addProperty(id.toString(),at));root.add("gone",g);
        var s=new JsonObject();safes.forEach((who,all)->{var o=new JsonObject();all.forEach((id,x)->{var r=json(x.grid);r.addProperty("opened",x.openedAt);r.addProperty("wipe",x.wipeSeconds);r.addProperty("available",x.available);o.add(id.toString(),r);});s.add(who.toString(),o);});root.add("safes",s);
        var lost=new JsonObject();sacks.forEach((id,x)->{if(x.dug())return;var o=json(x.grid());o.addProperty("owner",x.owner().toString());o.addProperty("name",x.name());o.addProperty("until",x.until());o.addProperty("x",x.spot().x());o.addProperty("y",x.spot().y());o.addProperty("z",x.spot().z());lost.add(id.toString(),o);});root.add("sacks",lost);
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,root.toString(),StandardCharsets.UTF_8);Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);}catch(IOException failure){error="save: "+failure.getMessage();}
    }
    private void load(){
        if(file==null||!Files.exists(file))return;
        try{var root=JsonParser.parseString(Files.readString(file)).getAsJsonObject();emission=root.get("emission").getAsInt();
            for(var e:root.getAsJsonObject("boxes").entrySet()){var o=e.getValue().getAsJsonObject();var x=new Box();x.grid=grid(o);x.resetAt=o.get("reset").getAsLong();x.state=x.grid.cells.isEmpty()?"empty":"not_empty";boxes.put(UUID.fromString(e.getKey()),x);}
            for(var e:root.getAsJsonObject("gone").entrySet())gone.put(UUID.fromString(e.getKey()),e.getValue().getAsLong());
            for(var who:root.getAsJsonObject("safes").entrySet()){var all=new HashMap<UUID,Safe>();for(var e:who.getValue().getAsJsonObject().entrySet()){var o=e.getValue().getAsJsonObject();var x=new Safe();x.grid=grid(o);x.openedAt=o.get("opened").getAsLong();x.wipeSeconds=o.get("wipe").getAsLong();x.available=o.get("available").getAsBoolean();all.put(UUID.fromString(e.getKey()),x);}safes.put(UUID.fromString(who.getKey()),all);}
            if(root.has("sacks"))for(var e:root.getAsJsonObject("sacks").entrySet()){
                var o=e.getValue().getAsJsonObject();var id=UUID.fromString(e.getKey());
                sacks.put(id,new Sack(sackSpot(id,o.get("x").getAsDouble(),o.get("y").getAsDouble(),o.get("z").getAsDouble()),UUID.fromString(o.get("owner").getAsString()),grid(o),o.get("until").getAsLong(),o.has("name")?o.get("name").getAsString():"",new java.util.concurrent.atomic.AtomicReference<>()));
            }
        }catch(IOException|RuntimeException bad){error="load: "+bad.getMessage();boxes.clear();gone.clear();safes.clear();sacks.clear();}
    }
    Map<String,Object> status(){var m=new TreeMap<String,Object>();m.put("placed",index.all().size());m.put("openStates",boxes.size());m.put("gone",gone.size());m.put("windows",windows.size());m.put("opened",opened);m.put("taken",taken);m.put("picked",picked);m.put("dug",dug);m.put("safesOpened",safesOpened);m.put("chestsOpened",chestsOpened);m.put("placedBoxes",placed.size());m.put("sacks",sacks.size());m.put("sacksLeft",sacksLeft);m.put("rewards",rewards);m.put("mailed",mailed);m.put("unclaimed",chests.values().stream().mapToInt(Map::size).sum());m.put("bodies",bodies.size());m.put("bodiesOpened",bodiesOpened);m.put("tables",tables.status());m.put("error",error);return m;}
}
