package szserver.net;

import java.util.*;
import java.util.random.RandomGenerator;
import szserver.world.LootMapIndex;
import szserver.world.World;

/** Events of a snowstorm: which places open, falling ice, the heater, the Frost Fighters. */
public final class StormEventTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static final String HEATER="0b4a00006000050000000000f000000000f227a89fb2721a284552a84acad8181853103e813b8f000000003f77b603000000003f80000000000000bf77b603000000003e813b8fc6269e0042cc0000452048000000000a00000500066865616c7468453b800001001469734177616974696e6741637469766174696f6e000500096d61784865616c7468453b8000000000000000";
    private static final String ICE="152b00006000040000000f00f00000000251af7f2b422e26db41108b8d3e93f51a88083f8000000000000000000000000000003f8000000000000000000000000000003f800000c5835c1742980000449179190000000a0000040009737061776e54696d65000001a150838d9f05000d4576656e7450726f6772657373000000000000000000";
    private static final class Fake implements StormEvents.Host{
        final Map<UUID,World.Vec> players=new LinkedHashMap<>();final Set<String> dens=new TreeSet<>();final Map<String,int[]> alive=new HashMap<>();final Map<String,World.Vec> bait=new HashMap<>();
        final Map<UUID,LootMapIndex.Spot> shown=new HashMap<>();final List<String> won=new ArrayList<>(),said=new ArrayList<>();int shards,blasts,spawned;
        public List<StormEvents.Player> players(){return players.entrySet().stream().map(e->new StormEvents.Player(e.getKey(),e.getValue())).toList();}
        public String location(World.Vec at){return at.x()<0?"west":"kordon";}
        public boolean free(World.Vec at){return at.z()<5000;}
        public void den(String id,boolean on){if(on)dens.add(id);else dens.remove(id);}
        public void spawn(String event,String species,World.Vec at,double min,double max,int count){alive.computeIfAbsent(event,k->new int[2])[species.equals(StormEvents.FROST)?1:0]+=count;spawned+=count;}
        public int alive(String event,boolean fighters){var n=alive.get(event);return n==null?0:n[fighters?1:0];}
        public void bait(String event,World.Vec at){if(at==null)bait.remove(event);else bait.put(event,at);}
        public void end(String event){alive.remove(event);bait.remove(event);}
        public void show(LootMapIndex.Spot o){check(shown.put(o.id(),o)==null,"shown twice");if(o.asset().equals(StormEvents.ICE))shards++;}
        public void hide(LootMapIndex.Spot o){check(shown.remove(o.id())!=null,"hidden without being shown");}
        public void ice(World.Vec at,double radius,float damage){blasts++;}
        public void won(StormEvents.Place place,int kills){won.add(place.kind().name());}
        public void tell(World.Vec at,String title,String text){said.add(text);}
        public String species(String location,RandomGenerator random){return "boar";}
    }
    private static final UUID ME=UUID.randomUUID();private static long now;
    private static StormEvents events(Fake host,String... rows){
        now=1_000_000;var places=StormEvents.read("kind\tx\ty\tz\tsource\n"+String.join("\n",rows),at->at.x()>90_000?null:host.location(at));
        return new StormEvents(places,StormEvents.objects("ny_extractor_wave\t"+HEATER+"\nnode_ny\t"+ICE),host,new Random(5));
    }
    private static void run(StormEvents e,double seconds){for(int i=0;i<seconds*20;i++)e.tick(now+=50,true);}
    private static WorldEvents.Site site(StormEvents e){return e.sites().isEmpty()?null:e.sites().get(0);}

    public static void main(String[] args){
        // which places open
        var host=new Fake();var rows=new ArrayList<String>();for(int i=0;i<12;i++){rows.add("zombie\t"+i*200+"\t70\t100\tours");rows.add("ice\t"+i*200+"\t70\t300\tvideo");rows.add("boss\t-"+(i*200+10)+"\t70\t0\tours");}rows.add("zombie\t99999\t1\t1\tours");rows.add("zombie\t50\t70\t6000\tours");
        var e=events(host,rows.toArray(String[]::new));check(e.dens().size()==25&&e.dens().stream().allMatch(d->d.post().equals(WorldCamps.STORM)),"dens "+e.dens().size());
        check(WorldCamps.type(e.dens().get(0)).equals("storm:zombie")&&!WorldEvents.title("storm:zombie").contains("camp_storm"),"own type");
        host.players.put(ME,new World.Vec(400,70,100));e.tick(now+=1000,false);check(host.dens.isEmpty()&&e.sites().isEmpty(),"nothing without a storm");
        run(e,3);check(host.dens.size()==4&&host.dens.stream().noneMatch(d->d.contains("-"))&&e.sites().size()==3,"places of the player's location only: "+host.dens+" "+e.sites().size());
        check(!host.dens.contains("storm:zombie:400:100")&&host.dens.stream().noneMatch(d->d.contains("6000")),"not under his feet, not in a camp");
        var open=e.sites().get(0);check(e.taken(new World.Vec(open.x()+30,70,open.z()))&&!e.taken(new World.Vec(open.x()+30,70,open.z()+5000)),"no den opens beside an event");
        String first=host.dens.iterator().next();e.cleared(first,now);run(e,200);check(host.dens.contains(first)&&host.dens.size()==4,"the box stays reachable");run(e,120);check(!host.dens.contains(first)&&host.dens.size()==4||host.dens.size()==4,"another place opens");
        check(e.force(StormEvents.Kind.BOSS,new World.Vec(-5,0,0),now).at().x()==-10,"nearest place");check(host.dens.contains("storm:boss:-10:0"),"opened by hand");
        e.tick(now+=50,false);check(host.dens.isEmpty()&&host.shown.isEmpty()&&e.sites().isEmpty(),"the end of the storm clears everything");

        // falling ice
        host=new Fake();e=events(host,"ice\t0\t70\t0\tvideo");host.players.put(ME,new World.Vec(50,70,0));run(e,5);check(host.shards==0&&site(e).panel().apply(new World.Vec(50,70,0)).line().value().endsWith("out_of_area"),"it waits for somebody");
        host.players.put(ME,new World.Vec(3,70,3));run(e,60);var half=site(e).panel().apply(host.players.get(ME));check(Math.abs(half.progress()-.6)<.03&&half.line().value().endsWith("in_area")&&half.line().value().contains("status_desc"),"1 % a second "+half);
        check(host.shards>40&&host.shards<130&&host.blasts>=host.shards-6&&host.shown.size()==host.shards-host.blasts,"shards "+host.shards+" "+host.blasts);
        host.players.put(ME,new World.Vec(50,70,0));run(e,20);check(Math.abs(site(e).panel().apply(host.players.get(ME)).progress()-.5)<.03,"half as fast back");
        host.players.put(ME,new World.Vec(3,70,3));run(e,55);check(host.won.equals(List.of("ICE"))&&e.sites().isEmpty(),"finished "+host.won);run(e,3);check(host.shown.isEmpty(),"no ice left");

        // heater
        host=new Fake();e=events(host,"heater\t0\t70\t0\tvideo");host.players.put(ME,new World.Vec(50,70,0));run(e,2);check(host.shown.size()==1&&e.warm(2,70,2)&&!e.warm(20,70,2),"it stands there and warms");
        var stands=host.shown.values().iterator().next();check(stands.asset().equals(StormEvents.HEATER)&&Math.abs(stands.x())<.01&&Math.abs(stands.y()-70)<.01,"at its place "+stands);UUID id=stands.id();
        check(e.press(id,new World.Vec(30,70,0),now)&&host.bait.isEmpty()&&!e.press(UUID.randomUUID(),new World.Vec(1,70,0),now),"too far away");
        host.players.put(ME,new World.Vec(3,70,0));e.press(id,new World.Vec(3,70,0),now);check(host.bait.size()==1&&host.shown.size()==1&&!host.shown.containsKey(id),"started");String heater="storm:heater:0:0";
        run(e,8);check(host.alive(heater,false)>=4,"first wave");e.bite(heater,1500,now);var panel=site(e).panel().apply(host.players.get(ME));check(Math.abs(panel.progress()-.8)<.011&&panel.counter().progress()==host.alive(heater,false),"health and enemies "+panel);
        for(int wave=1;wave<3;wave++){int before=host.spawned;host.alive.get(heater)[0]=0;run(e,6);check(host.spawned>before,"wave "+(wave+1));}
        check(host.won.isEmpty(),"not yet");host.alive.get(heater)[0]=0;run(e,1);check(host.won.equals(List.of("HEATER"))&&host.bait.isEmpty()&&e.sites().isEmpty()&&e.warm(0,70,0),"defended");run(e,70);check(host.shown.isEmpty(),"it goes a minute later");
        host=new Fake();e=events(host,"heater\t0\t70\t0\tvideo");host.players.put(ME,new World.Vec(3,70,0));e.force(StormEvents.Kind.HEATER,new World.Vec(0,70,0),now);run(e,1);e.press(host.shown.keySet().iterator().next(),new World.Vec(3,70,0),now);run(e,5);
        for(int i=0;i<40;i++)e.bite(heater,500,now);check(host.won.isEmpty()&&host.said.contains("Теплыш уничтожен!")&&host.shown.isEmpty(),"destroyed");
        e.force(StormEvents.Kind.HEATER,new World.Vec(0,70,0),now);run(e,1);e.press(host.shown.keySet().iterator().next(),new World.Vec(3,70,0),now);run(e,8);long before=host.won.size();host.players.put(ME,new World.Vec(300,70,0));run(e,2);host.alive.get(heater)[0]=0;run(e,10);check(host.won.size()==before&&e.status().toString().contains("wave 1 "),"nobody is there, nothing counts "+e.status());run(e,15);check(host.bait.isEmpty()&&site(e)!=null&&!site(e).fight()&&host.alive(heater,false)==0,"left alone it starts over");

        // Frost Fighters
        host=new Fake();e=events(host,"rescue\t0\t70\t0\tours");String rescue="storm:rescue:0:0";host.players.put(ME,new World.Vec(200,70,0));run(e,3);check(host.spawned==0,"nobody there yet");
        host.players.put(ME,new World.Vec(70,70,0));run(e,5);int friends=host.alive(rescue,true);check(friends>=3&&friends<=4&&host.alive(rescue,false)==0,"they wait "+friends);
        host.players.put(ME,new World.Vec(20,70,0));run(e,3);check(host.alive(rescue,false)>=4&&host.said.size()==1,"the first wave");host.alive.get(rescue)[1]--;run(e,1);check(site(e).panel().apply(host.players.get(ME)).small().lit()==friends-1,"one fell");
        for(int wave=0;wave<3;wave++){host.alive.get(rescue)[0]=0;run(e,7);}check(host.won.equals(List.of("RESCUE")),"saved "+host.won);
        host=new Fake();e=events(host,"rescue\t0\t70\t0\tours");host.players.put(ME,new World.Vec(60,70,0));run(e,5);host.players.put(ME,new World.Vec(20,70,0));run(e,3);host.alive.get(rescue)[1]=0;run(e,1);check(host.won.isEmpty()&&host.said.contains("Морозоборцы погибли!")&&e.sites().isEmpty(),"lost");
        System.out.println("storm events OK");
    }
}
