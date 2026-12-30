package szserver.net;

import com.google.gson.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;
import szserver.net.CrucialWire.Text;

/**
 * Signals: scan with a wide range scanner, choose one of the found signals, follow the short range detector to the place, open the
 * box there or dig it out. Runs on the network owner. Places come from signal-places.tsv; device numbers from the item configs.
 * Everything in Rules is ours: the live numbers are not known.
 */
final class Signals {
    /** Wide range scanner. level: 0 simple, 1 middle, 2 high; cost and range by the chosen radius. */
    record Device(int item,int level,double capacity,double[] cost,double[] range,double seconds){
        int clamp(int index){return Math.max(0,Math.min(Math.min(cost.length,range.length)-1,index));}
        double widest(){double most=0;for(double r:range)most=Math.max(most,r);return most;}
    }
    /** Short range detector. wear: durability for one found signal. */
    record Detector(int item,double range,double wear){}
    /** The scanner a player has chosen as device; id = UUID in its item state. */
    record Scanner(int item,UUID id,double used){}
    /** kind: box, dig, stash. group: places close together, they never hold two signals at once. */
    record Place(UUID id,double x,double y,double z,String kind,String source,String name,String location,String loot,String filler,int step,int group){}
    /**
     * share: part of the groups of a location that hold a signal; life: minutes until it moves; rest: minutes a used group stays empty;
     * cooldown: the same for the player who took it; list: minutes a scan result stays valid; track: minutes to reach the place;
     * reward: minutes the box stays; found: entries per scan by device level.
     */
    record Rules(double share,double life,double rest,double cooldown,double list,double track,double reward,int[] found,double nearest,double boxReach,double digReach,boolean detector,boolean stashes){
        static final Rules DEFAULT=new Rules(.35,60,15,90,10,30,10,new int[]{3,4,6},25,6,4,true,false);
        static Rules parse(JsonObject o){
            var d=DEFAULT;int[] found=d.found.clone();if(o.has("found"))for(int i=0;i<3;i++)found[i]=Math.max(1,Math.min(12,o.getAsJsonArray("found").get(i).getAsInt()));
            return new Rules(number(o,"share",d.share,0,1),number(o,"lifeMinutes",d.life,1,1440),number(o,"restMinutes",d.rest,0,1440),number(o,"cooldownMinutes",d.cooldown,0,1440),
                number(o,"listMinutes",d.list,1,240),number(o,"trackMinutes",d.track,1,240),number(o,"rewardMinutes",d.reward,1,60),found,number(o,"nearest",d.nearest,0,200),
                number(o,"boxReach",d.boxReach,2,20),number(o,"digReach",d.digReach,2,20),flag(o,"needDetector",d.detector),flag(o,"stashes",d.stashes));
        }
        private static double number(JsonObject o,String key,double own,double min,double max){return o.has(key)?Math.max(min,Math.min(max,o.get(key).getAsDouble())):own;}
        private static boolean flag(JsonObject o,String key,boolean own){return o.has(key)?o.get(key).getAsBoolean():own;}
    }
    interface Host {
        void send(Object viewer,byte[] frames);
        /** Feet x, y, z; null while the player is not in the world. */
        double[] position(Object viewer);
        UUID character(Object viewer);
        /** null = no scanner chosen as device. */
        Scanner scanner(Object viewer);
        /** null = no detector in the hands or it is discharged. */
        Detector detector(Object viewer);
        /** Adds this much used energy to the scanner item; exactly one callback, on the network owner. */
        void spend(Object viewer,Scanner scanner,double energy,Runnable done,Consumer<String> failed);
        void wear(Object viewer,Detector detector);
        /** Makes the box lootable or the dig spot visible for this player until then; false = not possible. taken is called once. */
        boolean reveal(Object viewer,Place place,long until,Consumer<Object> taken);
        void say(Object viewer,String text);
        /** false = this place cannot give anything now, for example a dig spot that is dug out. */
        default boolean usable(Place place){return true;}
        /** Answer to the Rust start request, see SignalPackets.SUCCESS. */
        default void answer(Object viewer,UUID scanner,int result){}
        /** Reward taken: base reputation, statistics. */
        default void taken(Object viewer,Place place){}
    }
    private record Entry(SignalPackets.Signal signal,Place place,double distance){}
    private record Live(Place place,long until){}
    private static final class Player {
        int state=SignalPackets.INITIAL,range,sent;boolean starting;Device device;UUID scanner;long started,ends,listUntil,asked;
        List<Entry> coming=List.of();final List<Entry> found=new ArrayList<>();
        Entry tracked;long trackUntil;Place open;long openUntil;String shown="";long nextTask;
        final Map<Integer,Long> used=new HashMap<>();
    }
    private static final Text TITLE=Text.key("anomaly.signal.task.title"),FOUND=Text.key("anomaly.signal.task.status.found");
    static final String GONE="Такой точки сигнала больше не существует.",LOST="Сигнал пропал.",NONE="Сигналы не обнаружены.",EMPTY="Недостаточно заряда.",HINT="Достаньте детектор сигналов.";

    private final Host host;private final Map<Integer,Device> devices;private final LongSupplier clock;private final RandomGenerator random;private Rules rules;
    private final Map<Integer,List<Place>> groups=new TreeMap<>();private final Map<String,List<Integer>> locations=new TreeMap<>();private final List<Place> all;
    private final Map<Integer,Live> live=new HashMap<>();private final Map<Integer,Long> resting=new HashMap<>();private final Map<UUID,Player> players=new HashMap<>();
    private long nextSpawn,scans,emptyScans,searches,arrivals,rewards,lost;

    Signals(Host host,List<Place> places,Map<Integer,Device> devices,Rules rules,LongSupplier clock,RandomGenerator random){
        this.host=host;this.all=List.copyOf(places);this.devices=Map.copyOf(devices);this.clock=clock;this.random=random;rules(rules);
    }
    /** New settings, also for a reload while players are in the world. */
    void rules(Rules rules){
        this.rules=rules;groups.clear();locations.clear();
        for(var p:all)if(rules.stashes||!p.kind.equals("stash"))groups.computeIfAbsent(p.group,k->new ArrayList<>()).add(p);
        groups.forEach((g,list)->locations.computeIfAbsent(list.get(0).location,k->new ArrayList<>()).add(g));
        live.keySet().retainAll(groups.keySet());nextSpawn=0;
    }

    // data files

    static List<Place> places(String tsv){
        var out=new ArrayList<Place>();var column=new HashMap<String,Integer>();
        for(String line:tsv.split("\r?\n")){
            if(line.isBlank()||line.startsWith("#"))continue;String[] f=line.split("\t",-1);
            if(column.isEmpty()){for(int i=0;i<f.length;i++)column.put(f[i],i);continue;}
            out.add(new Place(UUID.fromString(f[column.get("uuid")]),Double.parseDouble(f[column.get("x")]),Double.parseDouble(f[column.get("y")]),Double.parseDouble(f[column.get("z")]),f[column.get("kind")],
                f[column.get("source")],f[column.get("name")],f[column.get("location")],f[column.get("loot")],f[column.get("filler")],Integer.parseInt(f[column.get("step")]),Integer.parseInt(f[column.get("group")])));
        }
        return out;
    }
    /** Scanners of assets/anomalies/items/scanners.json. */
    static Map<Integer,Device> devices(JsonArray items){
        var out=new TreeMap<Integer,Device>();
        for(var e:items){var o=e.getAsJsonObject();if(!o.has("type")||!o.get("type").getAsString().equals("scanner"))continue;
            int item=o.get("item_id").getAsInt(),level=List.of("low","middle","high").indexOf(o.get("level").getAsString());
            out.put(item,new Device(item,Math.max(0,level),o.get("max_energy").getAsDouble(),numbers(o.get("scan_energy")),numbers(o.get("scan_range")),o.get("scan_time_sec").getAsDouble()));}
        return out;
    }
    /** Detectors of the same file; the broken one has no range and is left out. */
    static Map<Integer,Detector> detectors(JsonArray items){
        var out=new TreeMap<Integer,Detector>();
        for(var e:items){var o=e.getAsJsonObject();if(!o.has("type")||!o.get("type").getAsString().equals("signal_detector")||!o.has("range"))continue;
            int item=o.get("item_id").getAsInt();out.put(item,new Detector(item,o.get("range").getAsDouble(),o.has("signal_energy")?o.get("signal_energy").getAsDouble():0));}
        return out;
    }
    private static double[] numbers(JsonElement e){
        if(!e.isJsonArray())return new double[]{e.getAsDouble()};var a=e.getAsJsonArray();var out=new double[a.size()];for(int i=0;i<out.length;i++)out[i]=a.get(i).getAsDouble();return out;
    }

    // packets

    /** Kit numbers; true = the packet belongs to the signals. */
    boolean packet(Object viewer,int id,byte[] body){
        switch(id){
            case SignalPackets.OPEN->open(viewer);
            case SignalPackets.START->start(viewer,SignalPackets.rangeIndex(body));
            case SignalPackets.STOP->stop(viewer);
            case SignalPackets.SEARCH->search(viewer,body);
            case SignalPackets.EXAMINE->{} // the client plays the Morse code itself
            case SignalPackets.RESET->reset(viewer);
            default->{return false;}
        }
        return true;
    }
    /** Window of the chosen scanner. The kit asks for it with 286, which can arrive before the choice of the device is done. */
    void open(Object viewer){
        var device=device(viewer);var me=me(viewer);if(device==null){me.asked=clock.getAsLong()+3000;return;}me.asked=0;
        if(me.state!=SignalPackets.SCANNING)me.device=device;show(viewer,me);
    }
    /** The scanner became the device of this player. always = open the window without having been asked. */
    void selected(Object viewer,boolean always){if(always||me(viewer).asked>clock.getAsLong())open(viewer);}
    private Device device(Object viewer){var s=host.scanner(viewer);return s==null||host.position(viewer)==null?null:devices.get(s.item);}
    private Player me(Object viewer){return players.computeIfAbsent(host.character(viewer),k->new Player());}

    private void start(Object viewer,int index){
        var device=device(viewer);var scanner=host.scanner(viewer);if(device==null){host.answer(viewer,null,SignalPackets.UNKNOWN_ERROR);return;}
        var me=me(viewer);if(me.starting||me.state==SignalPackets.SCANNING){host.answer(viewer,scanner.id,SignalPackets.ALREADY_ACTIVE);return;}
        int range=device.clamp(index);double cost=device.cost[range];
        if(device.capacity-scanner.used<cost){me.device=device;host.answer(viewer,scanner.id,SignalPackets.LOW_BATTERY);host.say(viewer,EMPTY);show(viewer,me);return;}
        me.starting=true;
        host.spend(viewer,scanner,cost,()->{me.starting=false;begin(viewer,me,device,scanner.id,range);},why->{me.starting=false;host.answer(viewer,scanner.id,SignalPackets.UNKNOWN_ERROR);});
    }
    private void begin(Object viewer,Player me,Device device,UUID scanner,int range){
        long now=clock.getAsLong();scans++;
        me.device=device;me.scanner=scanner;me.range=range;me.started=now;me.ends=now+Math.round(device.seconds*1000);me.state=SignalPackets.SCANNING;me.sent=0;me.found.clear();me.coming=choose(viewer,me,device,range,now);
        host.answer(viewer,scanner,SignalPackets.SUCCESS);show(viewer,me);host.send(viewer,SignalPackets.scanning(true));
    }
    /** Ends a running scan; without one it gives up the tracked signal. */
    private void stop(Object viewer){
        var me=me(viewer);if(me.state==SignalPackets.SCANNING){cancel(viewer,me);show(viewer,me);}else if(me.tracked!=null)untrack(viewer,me);
    }
    private void cancel(Object viewer,Player me){me.state=SignalPackets.INITIAL;me.found.clear();me.coming=List.of();host.send(viewer,SignalPackets.scanning(false));}
    private void reset(Object viewer){
        var me=me(viewer);if(me.state==SignalPackets.SCANNING)cancel(viewer,me);me.state=SignalPackets.INITIAL;me.found.clear();untrack(viewer,me);show(viewer,me);
    }
    private void search(Object viewer,byte[] body){
        var me=me(viewer);var ids=new HashSet<UUID>();for(var e:me.found)ids.add(e.signal.id());UUID id=SignalPackets.chosen(body,ids);
        if(id==null||me.state!=SignalPackets.FINISHED){host.answer(viewer,null,SignalPackets.NOT_FOUND);host.say(viewer,GONE);return;}
        host.answer(viewer,null,SignalPackets.SUCCESS);
        for(var e:me.found)if(e.signal.id().equals(id)){me.tracked=e;break;}
        searches++;me.open=null;me.trackUntil=clock.getAsLong()+minutes(rules.track);me.shown="";me.nextTask=0;
        target(viewer,me);follow(viewer,me,clock.getAsLong());
    }

    // sending

    private void show(Object viewer,Player me){
        double left=me.state==SignalPackets.SCANNING?Math.max(0,(me.ends-clock.getAsLong())/1000.0):-1;
        var list=new ArrayList<SignalPackets.Signal>();for(var e:me.found)list.add(e.signal);
        host.send(viewer,SignalPackets.state(me.state,list,me.device.clamp(me.range),left,level(viewer,me,me.device),me.device.item));
    }
    private void target(Object viewer,Player me){
        var p=me.tracked==null?null:me.tracked.place;host.send(viewer,SignalPackets.tracked(p==null?null:new double[]{p.x,p.y,p.z},List.of()));
    }
    private void untrack(Object viewer,Player me){
        if(me.tracked==null&&me.open==null)return;me.tracked=null;me.open=null;me.shown="";target(viewer,me);host.send(viewer,SignalPackets.clearTask());
    }
    /** Identifier lamp: off without a signal in the widest radius, brighter with more of them. */
    private double level(Object viewer,Player me,Device device){
        double[] at=host.position(viewer);if(at==null)return 0;int n=0;long now=clock.getAsLong();spawn(now);
        for(var l:live.values())if(free(me,l.place,now)&&flat(at,l.place)<=device.widest())n++;
        return n==0?0:Math.min(1,.4+.15*(n-1));
    }

    // places

    /** Keeps a share of the groups of every location filled; a signal that ran out or was used comes back somewhere else there. */
    private void spawn(long now){
        if(now<nextSpawn)return;nextSpawn=now+5_000;
        live.entrySet().removeIf(e->{if(e.getValue().until>now)return false;resting.put(e.getKey(),now+minutes(rules.rest));return true;});
        resting.values().removeIf(t->t<=now);
        locations.forEach((name,list)->{
            var empty=new ArrayList<Integer>();int have=0;for(int g:list)if(live.containsKey(g))have++;else if(!resting.containsKey(g))empty.add(g);
            for(int want=rules.share<=0?0:Math.max(1,(int)Math.round(list.size()*rules.share));have<want&&!empty.isEmpty();have++){
                int g=empty.remove(random.nextInt(empty.size()));var places=groups.get(g);
                live.put(g,new Live(places.get(random.nextInt(places.size())),now+Math.round(minutes(rules.life)*random.nextDouble(.5,1.5))));
            }
        });
    }
    private static boolean free(Player me,Place p,long now){return me.used.getOrDefault(p.group,0L)<=now&&(me.tracked==null||me.tracked.place.group!=p.group);}
    private List<Entry> choose(Object viewer,Player me,Device device,int range,long now){
        double[] at=host.position(viewer);if(at==null)return List.of();spawn(now);var near=new ArrayList<Entry>();
        for(var l:live.values()){double d=flat(at,l.place);if(!free(me,l.place,now)||d>device.range[range]||d<rules.nearest||!host.usable(l.place))continue;
            int strength=d<=device.range[range]/3?SignalPackets.STRONG:d<=device.range[range]*2/3?SignalPackets.MEDIUM:SignalPackets.WEAK;
            near.add(new Entry(new SignalPackets.Signal(UUID.randomUUID(),List.of(Text.of(morse(l.place))),strength,true,l.place.loot.replace("_loot","")),l.place,d));}
        near.sort(Comparator.comparing(e->e.place.id));for(int i=near.size();i>1;i--)Collections.swap(near,i-1,random.nextInt(i));
        return List.copyOf(near.subList(0,Math.min(near.size(),rules.found[device.level])));
    }
    /** Word played as Morse code; the alphabet of the game has Russian letters. */
    static String morse(Place p){
        if(!p.kind.equals("box"))return "схрон";
        String grade=p.source.contains("_cheap_")?"дешевый ":p.source.contains("_advanced_")?"хороший ":p.source.contains("_expensive_")?"дорогой ":"";
        return grade+(p.source.contains("_scientist_")?"ученые":p.source.contains("_hunter_")?"охотник":p.source.contains("_faction_")?"люди":"тайник");
    }

    // time

    void tick(Collection<?> viewers){
        long now=clock.getAsLong();spawn(now);
        for(Object viewer:viewers){
            var me=players.get(host.character(viewer));if(me==null||host.position(viewer)==null)continue;
            if(me.state==SignalPackets.SCANNING)scan(viewer,me,now);
            else if(me.state==SignalPackets.FINISHED&&now>=me.listUntil){me.state=SignalPackets.INITIAL;me.found.clear();}
            if(me.tracked!=null)follow(viewer,me,now);
            else if(me.open!=null&&now>=me.openUntil){me.open=null;host.send(viewer,SignalPackets.clearTask());host.say(viewer,LOST);lost++;}
            me.used.values().removeIf(t->t<=now);
        }
    }
    private void scan(Object viewer,Player me,long now){
        var scanner=host.scanner(viewer);
        if(scanner==null||!scanner.id.equals(me.scanner)){cancel(viewer,me);return;} // put away or dropped
        if(now<me.ends){
            // The better scanners list the signals one by one, the simple one only at the end.
            if(me.device.level>0)while(me.sent<me.coming.size()&&now>=me.started+(me.ends-me.started)*(me.sent+1)/(me.coming.size()+1)){var e=me.coming.get(me.sent++);me.found.add(e);host.send(viewer,SignalPackets.discovered(e.signal));}
            return;
        }
        me.found.clear();me.found.addAll(me.coming);me.coming=List.of();me.state=SignalPackets.FINISHED;me.listUntil=now+minutes(rules.list);
        host.send(viewer,SignalPackets.scanning(false));show(viewer,me);
        if(me.found.isEmpty()){emptyScans++;host.say(viewer,NONE);}
    }
    private void follow(Object viewer,Player me,long now){
        var e=me.tracked;var p=e.place;double[] at=host.position(viewer);if(at==null)return;
        if(now>=me.trackUntil){me.found.remove(e);untrack(viewer,me);host.say(viewer,LOST);lost++;return;}
        double d=flat(at,p);var detector=host.detector(viewer);boolean ready=detector!=null||!rules.detector;
        if(d<=(p.kind.equals("dig")?rules.digReach:rules.boxReach)&&Math.abs(at[1]-p.y)<=5&&ready){arrive(viewer,me,detector,now);return;}
        if(now<me.nextTask)return;me.nextTask=now+1000;
        // The share of the way that is done; 100 only at the place.
        int percent=(int)Math.max(0,Math.min(99,Math.round(100*(1-d/Math.max(1,Math.max(e.distance,me.device==null?0:me.device.widest()))))));
        var lines=new ArrayList<Text>();lines.add(Text.of("Прогресс обнаружения: "+percent+"%"));if(!ready)lines.add(Text.of(HINT));
        String shown=percent+"/"+ready;if(!shown.equals(me.shown)){me.shown=shown;host.send(viewer,SignalPackets.task(TITLE,lines));}
    }
    private void arrive(Object viewer,Player me,Detector detector,long now){
        var e=me.tracked;var p=e.place;long until=now+minutes(rules.reward);me.tracked=null;me.shown="";me.found.remove(e);target(viewer,me);
        me.open=p;me.openUntil=until;
        if(!host.reveal(viewer,p,until,who->taken(who,me,p))){me.open=null;host.send(viewer,SignalPackets.clearTask());host.say(viewer,LOST);lost++;return;}
        arrivals++;if(detector!=null)host.wear(viewer,detector);
        host.send(viewer,SignalPackets.sound("anomalies:scanner.signal_activated"));host.send(viewer,SignalPackets.task(TITLE,List.of(FOUND)));
    }
    private void taken(Object viewer,Player me,Place p){
        long now=clock.getAsLong();rewards++;me.used.put(p.group,now+minutes(rules.cooldown));
        if(live.remove(p.group)!=null)resting.put(p.group,now+minutes(rules.rest));nextSpawn=0;
        if(p.equals(me.open)){me.open=null;host.send(viewer,SignalPackets.clearTask());}
        host.taken(viewer,p);
    }
    /** After entering the world again: the detector target and the task block. */
    void joined(Object viewer){
        var me=players.get(host.character(viewer));if(me==null)return;me.shown="";me.nextTask=0;
        if(me.tracked!=null)target(viewer,me);else if(me.open!=null)host.send(viewer,SignalPackets.task(TITLE,List.of(FOUND)));
    }
    /** Leaving the world ends a scan, the tracked signal stays until its time is up. */
    void left(Object viewer){
        var me=players.get(host.character(viewer));if(me==null)return;me.starting=false;if(me.state==SignalPackets.SCANNING){me.state=SignalPackets.INITIAL;me.found.clear();me.coming=List.of();}
    }

    /** Signals in the world, nearest first, for an admin command. */
    List<Place> around(double x,double z){spawn(clock.getAsLong());var out=new ArrayList<Place>();for(var l:live.values())out.add(l.place);double[] at={x,0,z};out.sort(Comparator.comparingDouble(p->flat(at,p)));return out;}
    Map<String,Object> status(){
        var m=new TreeMap<String,Object>();m.put("places",all.size());m.put("groups",groups.size());m.put("live",live.size());m.put("scanners",devices.size());m.put("scans",scans);m.put("emptyScans",emptyScans);
        m.put("searches",searches);m.put("arrivals",arrivals);m.put("rewards",rewards);m.put("lost",lost);return m;
    }
    private static long minutes(double m){return Math.round(m*60_000);}
    private static double flat(double[] at,Place p){return Math.hypot(at[0]-p.x,at[2]-p.z);}
}
