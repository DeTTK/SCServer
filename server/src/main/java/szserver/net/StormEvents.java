package szserver.net;

import java.util.*;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import szserver.client.SceneNbt;
import szserver.net.CrucialWire.Text;
import szserver.net.WorldEventPackets.*;
import szserver.world.LootMapIndex;
import szserver.world.SceneObject;
import szserver.world.World;

/**
 * Events of a snowstorm: groups of zombies, a dangerous mutant, Frost Fighters who need help, a heater to defend and
 * places with falling ice. The places are fixed (newyear/storm-places.txt), which of them are active changes. Titles, goals
 * and objects are the game's own; numbers without a source in the game files are our choice.
 * The first two are dens of {@link LivingWorld}, the others run here.
 */
final class StormEvents {
    enum Kind{ZOMBIE,BOSS,RESCUE,HEATER,ICE}
    record Place(String id,Kind kind,World.Vec at,String location,boolean seen){}
    record Player(UUID id,World.Vec at){}
    interface Host{
        /** Living players who take part. */
        List<Player> players();
        String location(World.Vec at);
        /** No active den or camp beside it. */
        boolean free(World.Vec at);
        void den(String id,boolean on);
        /** species = a mutant, or FROST for the fighters. */
        void spawn(String event,String species,World.Vec at,double min,double max,int count);
        /** Alive or about to appear. */
        int alive(String event,boolean fighters);
        /** What the mutants of the event attack besides players; null = no longer. */
        void bait(String event,World.Vec at);
        void end(String event);
        void show(LootMapIndex.Spot object);
        void hide(LootMapIndex.Spot object);
        void ice(World.Vec at,double radius,float damage);
        void won(Place place,int kills);
        void tell(World.Vec at,String title,String text);
        String species(String location,RandomGenerator random);
    }
    static final String FROST="frost",HEATER="ny_extractor_wave",ICE="node_ny";
    /** Active at the same time in one location; about ten markers in the videos of December 2026. */
    private static final Map<Kind,Integer> ACTIVE=Map.of(Kind.ZOMBIE,4,Kind.BOSS,2,Kind.RESCUE,1,Kind.HEATER,1,Kind.ICE,3);
    private static final long REOPEN=5*60_000,SLEEP=60_000,ALONE=20_000;
    private static final int WAVES=3;
    /** ny_extractor_wave: max_health. node_ny: chargeTimeSec, explosionRange, directDamage. */
    static final double HEALTH=3000,WARM=8;private static final long CHARGE=2000;private static final double BLAST=3;private static final float HIT=30;
    /** The bar fills in 100 s (seen in a video) and empties half as fast. */
    static final int AREA=10;static final double FILL=.01,DRAIN=.005;
    /** Share of a bite that the heater takes. */
    static final double BITE=.4;

    private enum State{WAITING,RUNNING,WON,LOST}
    private static final class Event{
        final Place place;State state=State.WAITING;boolean called;int wave,killed,fighters,last;double health=HEALTH,progress;long next,until,alone,since;LootMapIndex.Spot object;final Map<LootMapIndex.Spot,Long> shards=new LinkedHashMap<>();
        Event(Place place){this.place=place;}
        boolean over(){return state==State.WON||state==State.LOST;}
    }
    private final List<Place> places;private final Map<String,List<Place>> byLocation=new TreeMap<>();private final Host host;private final RandomGenerator random;private final Map<String,byte[]> objects;
    private final Map<String,Event> events=new LinkedHashMap<>();private final Map<String,Long> seen=new HashMap<>();
    private long last,nextChoice,won,lost,serial;

    StormEvents(List<Place> places,Map<String,byte[]> objects,Host host,RandomGenerator random){
        this.places=List.copyOf(places);this.objects=objects;this.host=host;this.random=random;
        for(var p:places)byLocation.computeIfAbsent(p.location(),k->new ArrayList<>()).add(p);
    }
    /** storm-places.txt: kind, x, y, z, source. Places outside every location are left out. */
    static List<Place> read(String table,Function<World.Vec,String> location){
        var out=new ArrayList<Place>();
        for(String line:table.lines().skip(1).toList()){var p=line.split("\t");if(p.length<5)continue;
            var at=new World.Vec(Double.parseDouble(p[1]),Double.parseDouble(p[2]),Double.parseDouble(p[3]));String where=location.apply(at);
            if(where!=null)out.add(new Place("storm:"+p[0]+":"+p[1]+":"+p[3],Kind.valueOf(p[0].toUpperCase(Locale.ROOT)),at,where,p[4].equals("video")));}
        return out;
    }
    /** storm-objects.txt: name and record of an object of the map that serves as the envelope. */
    static Map<String,byte[]> objects(String text){
        var out=new HashMap<String,byte[]>();for(String line:text.lines().toList()){var p=line.split("\t");if(p.length==2)out.put(p[0],HexFormat.of().parseHex(p[1]));}return out;
    }
    /** Groups of zombies and dangerous mutants for LivingWorld; they stay asleep until den(id, true). */
    List<WorldCamps.Den> dens(){
        var out=new ArrayList<WorldCamps.Den>();
        for(var p:places)if(p.kind()==Kind.ZOMBIE)out.add(new WorldCamps.Den(p.id(),"Группа зомбированных",WorldCamps.Kind.ZOMBIE,"",p.at(),6,7,"",false,"storm"));
            else if(p.kind()==Kind.BOSS)out.add(new WorldCamps.Den(p.id(),"Опасный мутант",WorldCamps.Kind.MUTANT,boss(p),p.at(),1,1,"",false,"storm"));
        return out;
    }
    private static String boss(Place p){
        var all=WorldLoot.step(p.location())>=5?List.of("krovosos","snork","boar"):List.of("boar","snork","flesh");return all.get(Math.floorMod(p.id().hashCode(),all.size()));
    }

    /** Every server step. storming = the storm is in full swing. */
    void tick(long now,boolean storming){
        double dt=last==0?0:Math.min(1,(now-last)/1000.);last=now;
        if(!storming){if(!events.isEmpty())stop();return;}
        var players=host.players();
        if(now>=nextChoice){nextChoice=now+1000;choose(players,now);}
        for(var e:List.copyOf(events.values()))switch(e.place.kind()){
            case ICE->ice(e,players,now,dt);
            case HEATER->heater(e,players,now);
            case RESCUE->rescue(e,players,now);
            default->{}
        }
    }
    void stop(){for(var e:List.copyOf(events.values()))close(e);events.clear();seen.clear();nextChoice=0;}
    private void choose(List<Player> players,long now){
        for(var p:players){String here=host.location(p.at());if(here!=null)seen.put(here,now);}
        for(var it=events.values().iterator();it.hasNext();){var e=it.next();
            if(e.over()?now>=e.until:now-seen.getOrDefault(e.place.location(),0L)>SLEEP){close(e);it.remove();}}
        for(var row:byLocation.entrySet()){
            if(now-seen.getOrDefault(row.getKey(),0L)>SLEEP)continue;boolean waking=events.values().stream().noneMatch(e->e.place.location().equals(row.getKey()));
            for(var kind:Kind.values()){
                var all=row.getValue().stream().filter(p->p.kind()==kind).toList();int want=Math.min(ACTIVE.get(kind),(all.size()+1)/2);
                long have=events.values().stream().filter(e->e.place.kind()==kind&&e.place.location().equals(row.getKey())).count();
                var idle=new ArrayList<>(all.stream().filter(p->!events.containsKey(p.id())&&host.free(p.at())&&players.stream().allMatch(q->flat(q.at(),p.at())>(waking?40:90))).toList());
                for(;have<want&&!idle.isEmpty();have++)open(idle.remove(random.nextInt(idle.size())));
            }
        }
    }
    private Event open(Place p){
        var e=new Event(p);events.put(p.id(),e);
        if(p.kind()==Kind.ZOMBIE||p.kind()==Kind.BOSS)host.den(p.id(),true);
        else if(p.kind()==Kind.HEATER)stand(e,true);
        return e;
    }
    private void close(Event e){
        if(e.place.kind()==Kind.ZOMBIE||e.place.kind()==Kind.BOSS)host.den(e.place.id(),false);else host.end(e.place.id());
        e.shards.keySet().forEach(host::hide);e.shards.clear();if(e.object!=null){host.hide(e.object);e.object=null;}
    }
    /** An event stands here: no den opens beside it. */
    boolean taken(World.Vec at){return events.values().stream().anyMatch(e->!e.over()&&flat(e.place.at(),at)<45);}
    /** A den of the storm is empty. */
    void cleared(String id,long now){var e=events.get(id);if(e!=null&&!e.over()){e.state=State.WON;e.until=now+REOPEN;won++;}}
    /** Admin: the nearest places of this kind, opened now. */
    Place force(Kind kind,World.Vec at,long now){
        var p=places.stream().filter(q->q.kind()==kind).min(Comparator.comparingDouble(q->flat(q.at(),at))).orElse(null);if(p==null)return null;
        var old=events.get(p.id());if(old!=null&&!old.over())return p;if(old!=null)close(old);seen.put(p.location(),now);open(p);return p;
    }

    private void finish(Event e,boolean good,int kills,long now,String text){
        e.state=good?State.WON:State.LOST;e.until=now+REOPEN;if(good){won++;host.won(e.place,Math.max(4,kills));}else lost++;
        if(text!=null)host.tell(e.place.at(),title(e.place.kind()),text);
    }
    /** Mutants of a wave come from all sides. */
    private void wave(Event e,long now){
        e.wave++;e.next=now+45_000;int count=random.nextInt(4,6);e.last+=count;String species=host.species(e.place.location(),random);
        host.spawn(e.place.id(),species,e.place.at(),18,30,count);
    }
    /** True when every wave is beaten. */
    private boolean waves(Event e,long now){
        int alive=host.alive(e.place.id(),false);e.killed=Math.max(0,e.last-alive);
        if(e.wave<WAVES&&(alive<=1&&now>=e.next-40_000||now>=e.next)){wave(e,now);return false;}
        return e.wave>=WAVES&&alive==0;
    }
    /** Everybody left: the event starts over. */
    private boolean abandoned(Event e,List<Player> players,long now){
        if(players.stream().anyMatch(p->flat(p.at(),e.place.at())<=120)){e.alone=0;return false;}
        if(e.alone==0)e.alone=now;return now-e.alone>=ALONE;
    }
    private void restart(Event e){
        host.end(e.place.id());e.state=State.WAITING;e.called=false;e.wave=e.killed=e.last=e.fighters=0;e.health=HEALTH;e.alone=0;if(e.place.kind()==Kind.HEATER)stand(e,true);
    }

    private void rescue(Event e,List<Player> players,long now){
        String id=e.place.id();double nearest=nearest(players,e.place.at());
        switch(e.state){
            case WAITING->{
                if(!e.called){if(nearest<=110){e.called=true;e.fighters=random.nextInt(3,5);e.since=now;host.spawn(id,FROST,e.place.at(),0,6,e.fighters);}return;}
                int alive=host.alive(id,true);if(alive==0&&now-e.since>10_000){restart(e);return;} // no floor, or everybody was too far
                if(nearest>160&&now-e.since>10_000){restart(e);return;}
                if(alive>0&&nearest<=45&&now-e.since>3000){e.state=State.RUNNING;e.fighters=alive;e.next=now+40_000;host.tell(e.place.at(),title(Kind.RESCUE),"Есть кто поблизости? Нужна помощь!");}
            }
            case RUNNING->{
                if(abandoned(e,players,now)){restart(e);return;}if(e.alone!=0)return;
                int alive=host.alive(id,true);if(alive==0){finish(e,false,0,now,"Морозоборцы погибли!");return;}
                e.progress=alive;if(waves(e,now)){finish(e,true,e.last,now,"Морозоборцы выжили и предлагают награду");e.next=now+40_000;}
            }
            default->{if(e.called&&now>=(e.state==State.WON?e.next:e.until-REOPEN+60_000)){e.called=false;host.end(id);}}
        }
    }

    private void heater(Event e,List<Player> players,long now){
        switch(e.state){
            case RUNNING->{
                if(abandoned(e,players,now)){host.bait(e.place.id(),null);restart(e);return;}if(e.alone!=0)return;
                if(waves(e,now)){host.bait(e.place.id(),null);finish(e,true,e.last,now,"Теплыш уцелел, заберите награду!");e.next=now+60_000;}
            }
            case WON,LOST->{if(e.called&&now>=(e.state==State.WON?e.next:e.until-REOPEN+60_000)){e.called=false;host.end(e.place.id());if(e.object!=null){host.hide(e.object);e.object=null;}}}
            default->{}
        }
    }
    private void stand(Event e,boolean waiting){
        if(e.object!=null)host.hide(e.object);
        e.object=object(HEATER,UUID.nameUUIDFromBytes((e.place.id()+":"+waiting).getBytes(java.nio.charset.StandardCharsets.UTF_8)),e.place.at(),
            Map.of("health",SceneNbt.number(5,(float)e.health),"maxHealth",SceneNbt.number(5,(float)HEALTH),"isAwaitingActivation",SceneNbt.number(1,(byte)(waiting?1:0))));
        host.show(e.object);
    }
    /** F on the heater. */
    boolean press(UUID object,World.Vec from,long now){
        for(var e:events.values())if(e.object!=null&&e.object.id().equals(object)){
            if(e.state!=State.WAITING||Math.hypot(flat(from,e.place.at()),from.y()-e.place.at().y())>7)return true;
            e.state=State.RUNNING;e.called=true;e.health=HEALTH;e.next=now+43_000;stand(e,false);host.bait(e.place.id(),e.place.at());return true;
        }
        return false;
    }
    /** A mutant bites the heater. */
    void bite(String event,double damage,long now){
        var e=events.get(event);if(e==null||e.place.kind()!=Kind.HEATER||e.state!=State.RUNNING)return;
        e.health=Math.max(0,e.health-damage*BITE);if(e.health>0)return;
        host.bait(event,null);if(e.object!=null){host.hide(e.object);e.object=null;}finish(e,false,0,now,"Теплыш уничтожен!");
    }
    boolean warm(double x,double y,double z){
        for(var e:events.values())if(e.object!=null&&e.place.kind()==Kind.HEATER&&Math.hypot(Math.hypot(e.place.at().x()-x,e.place.at().z()-z),e.place.at().y()-y)<=WARM)return true;return false;
    }

    private void ice(Event e,List<Player> players,long now,double dt){
        for(var it=e.shards.entrySet().iterator();it.hasNext();){var s=it.next();if(now<s.getValue())continue;it.remove();host.hide(s.getKey());host.ice(new World.Vec(s.getKey().x(),s.getKey().y(),s.getKey().z()),BLAST,HIT);}
        if(e.over())return;var at=e.place.at();var in=players.stream().filter(p->inside(p.at(),at)).toList();
        e.progress=Math.max(0,Math.min(1,e.progress+(in.isEmpty()?-DRAIN:FILL)*dt));
        if(in.isEmpty())return;
        if(e.progress>=1){finish(e,true,4,now,null);return;}
        if(now<e.next)return;e.next=now+random.nextLong(800,1600);double x,y=at.y(),z;
        if(random.nextInt(6)==0){var p=in.get(random.nextInt(in.size())).at();x=p.x()+random.nextDouble(-3,3);y=p.y();z=p.z()+random.nextDouble(-3,3);}
        else{double a=random.nextDouble(Math.PI*2),r=AREA*Math.sqrt(random.nextDouble());x=at.x()+Math.cos(a)*r;z=at.z()+Math.sin(a)*r;double best=4;for(var p:in){double d=Math.hypot(p.at().x()-x,p.at().z()-z);if(d<best){best=d;y=p.at().y();}}}
        var shard=object(ICE,new UUID(0x53544f524d494345L,++serial%512),new World.Vec(x,y,z),Map.of("spawnTime",SceneNbt.number(4,now),"EventProgress",SceneNbt.number(5,(float)e.progress)));
        e.shards.put(shard,now+CHARGE);host.show(shard);
    }
    static boolean inside(World.Vec p,World.Vec at){return flat(p,at)<=AREA&&Math.abs(p.y()-at.y())<=8;}
    private LootMapIndex.Spot object(String asset,UUID id,World.Vec at,Map<String,SceneNbt.Tag> settings){
        byte[] record=objects.get(asset);var o=new SceneObject(asset,record);var root=SceneNbt.read(o.configuration());var values=new LinkedHashMap<>(root.values());values.putAll(settings);
        record=o.configured(SceneNbt.write(new SceneNbt.Root(root.name(),values))).record();var p=SceneObject.prefix(record);var in=java.nio.ByteBuffer.wrap(record);float x=in.getFloat(p.transformAt()+36),y=in.getFloat(p.transformAt()+40),z=in.getFloat(p.transformAt()+44);
        return GroundGifts.object(new LootMapIndex.Spot(id,asset,"storm",x,y,z,0,0,"",false,"",record),id,asset,at.x(),at.y(),at.z(),0);
    }

    // map and panel
    static String title(Kind kind){return switch(kind){case RESCUE->"Помощь морозоборцам";case HEATER->"Защита теплыша";case ICE->"Скопление снежных «Проторазрядов»";case BOSS->"Опасный мутант";case ZOMBIE->"Группа зомбированных";};}
    /** Zombies and mutants are shown by LivingWorld. */
    List<WorldEvents.Site> sites(){
        var out=new ArrayList<WorldEvents.Site>();
        for(var e:events.values())if(!e.over()&&e.place.kind()!=Kind.ZOMBIE&&e.place.kind()!=Kind.BOSS)
            out.add(new WorldEvents.Site(e.place.id(),e.place.at().x(),e.place.at().y(),e.place.at().z(),"storm:"+e.place.kind().name().toLowerCase(Locale.ROOT),true,e.killed,e.last,e.state==State.RUNNING||e.progress>0&&e.place.kind()==Kind.ICE,panel(e)));
        return out;
    }
    private static Function<World.Vec,Panel> panel(Event e){
        return switch(e.place.kind()){
            case RESCUE->{var enemies=e.state==State.RUNNING?new Counter(WorldEventPackets.ENEMY,Math.max(0,e.last-e.killed),0):null;var friends=e.state==State.RUNNING?new Icons(WorldEventPackets.FRIENDLY,(int)e.progress,e.fighters):null;
                yield p->new Panel(null,Text.key("pda.waypoint.we.ny25_rescue.title"),Text.key("we.abstract_rescue_ny25."+(enemies==null?"task_text":"goal")),null,null,null,friends,null,enemies);}
            case HEATER->{if(e.state!=State.RUNNING)yield p->new Panel(null,Text.key("we.ny25_rescue_extractor.status_title"),Text.key("we.ny25_rescue_extractor.awaiting_text"),null,null,null,null,null,null);
                float share=(float)(Math.ceil(e.health/HEALTH*100)/100);int left=Math.max(0,e.last-e.killed);
                yield p->new Panel(0x4CAF50,Text.key("we.ny25_rescue_extractor.status_title"),Text.of("Теплыш "+Math.round(share*100)+"%"),null,share,null,null,null,new Counter(WorldEventPackets.ENEMY,left,0));}
            case ICE->{float share=(float)(Math.floor(e.progress*100)/100);var at=e.place.at();
                yield p->new Panel(null,Text.key("we.flex_node_ny_electra.status_title"),Text.key("we.flex_node.status_desc."+(inside(p,at)?"in_area":"out_of_area")),null,share,null,null,null,null);}
            default->null;
        };
    }
    private static double nearest(List<Player> players,World.Vec at){return players.stream().mapToDouble(p->flat(p.at(),at)).min().orElse(Double.MAX_VALUE);}
    private static double flat(World.Vec a,World.Vec b){return Math.hypot(a.x()-b.x(),a.z()-b.z());}
    /** Objects that a player who comes near has to see. */
    List<LootMapIndex.Spot> standing(){var out=new ArrayList<LootMapIndex.Spot>();for(var e:events.values())if(e.object!=null)out.add(e.object);return out;}
    Place find(String id){for(var p:places)if(p.id().equals(id))return p;return null;}
    Map<String,Object> status(){
        var active=new TreeMap<String,Integer>();var list=new ArrayList<String>();
        for(var e:events.values()){if(!e.over())active.merge(e.place.kind().name().toLowerCase(Locale.ROOT),1,Integer::sum);
            if(e.place.kind()!=Kind.ZOMBIE&&e.place.kind()!=Kind.BOSS)list.add(e.place.id()+" "+e.state+" wave "+e.wave+" killed "+e.killed+"/"+e.last+" health "+Math.round(e.health)+" progress "+Math.round(e.progress*100)/100.);}
        return Map.of("places",places.size(),"fromVideos",places.stream().filter(Place::seen).count(),"active",active,"running",list,"won",won,"lost",lost);
    }
}
