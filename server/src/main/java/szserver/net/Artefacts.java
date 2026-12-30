package szserver.net;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import szserver.util.GameResources;
import szserver.world.LootMapIndex;

/**
 * Artefacts after an emission. They appear in anomalies, most in the first 30 minutes, none after 90. Items per location and
 * anomaly come from customitems/loot/anomaly_*_loot.json, quality weights from stalker/artefacts.json, amounts and
 * shares per location from ZONE, scaled by "amountFactor" in <data>/artefacts.json.
 *
 * The plan follows from the time the emission ended, so only the anomalies already served are stored.
 * The items exist before their place comes into sight and lie there; who is present sees them fall out of the anomaly.
 */
final class Artefacts {
    interface Host {
        /** done gets the spots whose artefact was made. When failed is called, nothing may have been spawned. */
        void spawn(Object viewer,List<Drop> drops,Consumer<Set<UUID>> done,Consumer<String> failed);
        double[] position(Object viewer);
        /** How far players see, in blocks. */
        int view();
        boolean room(int items);
    }
    /** Speed in blocks per second. */
    record Drop(UUID spot,int item,JsonObject tags,double x,double y,double z,double vx,double vy,double vz,long lifetime){}
    private static final int BATCH=48;
    record Find(LootMapIndex.Spot spot,long at,int item,JsonObject tags,int quality){}
    private static final long MINUTE=60_000L;
    /** Index = item tag "qlt". */
    static final List<String> QUALITIES=List.of("common","uncommon","special","rare","exclusive","legendary","unique");
    /** Anomaly behaviour -> name in the loot tables. "zerkalo" and "tesla" have no table. */
    private static final Map<String,String> KINDS=Map.ofEntries(Map.entry("electra","electra"),Map.entry("carousel","karousel"),Map.entry("circus","circus"),
        Map.entry("funnel","blackhole"),Map.entry("tramp","trampoline"),Map.entry("puh","puh"),Map.entry("lighter","lighter"),Map.entry("steam","steam"),Map.entry("stasis","stasis"),Map.entry("simple_anomaly","kissel"));
    /** Location -> prefix of its artefact tables; locations without tables use a neighbour's. */
    private static final Map<String,String> TABLES=Map.ofEntries(Map.entry("bolota","bolota"),Map.entry("kordon","bolota"),Map.entry("agroprom","agrotd"),Map.entry("td","agrotd"),Map.entry("svalka","svalka"),
        Map.entry("bar","bar"),Map.entry("les","bar"),Map.entry("yama","bar"),Map.entry("mg","mg"),Map.entry("nbolota","mogilnik"),Map.entry("armsklad","armsklad"),Map.entry("pd","pd"),
        Map.entry("mines","sever"),Map.entry("forge","sever"),Map.entry("hazard","sever"),Map.entry("inflow","sever"),Map.entry("maze","maze"),Map.entry("limansk","maze"),Map.entry("zaton","wild"));
    /** Per location: artefacts after an emission, then its share in percent of all common, uncommon, special, rare, exclusive and legendary ones.
        Shares of the official note "Amount and quality of artefacts"; the whole amount is ours. "hazard" is Black Detour and Reflection together. */
    static final Map<String,int[]> ZONE=Map.ofEntries(
        Map.entry("bolota",new int[]{106, 2,1,0,0,0,0}),Map.entry("kordon",new int[]{118, 2,2,0,0,0,0}),Map.entry("agroprom",new int[]{118, 2,2,0,0,0,0}),
        Map.entry("td",new int[]{118, 2,2,0,0,0,0}),Map.entry("svalka",new int[]{168, 3,2,1,0,0,0}),Map.entry("bar",new int[]{59, 1,1,0,0,0,0}),
        Map.entry("les",new int[]{180, 3,3,1,0,0,0}),Map.entry("yama",new int[]{180, 3,3,1,0,0,0}),Map.entry("mg",new int[]{172, 3,2,2,1,0,0}),
        Map.entry("nbolota",new int[]{172, 3,2,2,1,0,0}),Map.entry("armsklad",new int[]{290, 5,4,2,1,0,0}),Map.entry("pd",new int[]{290, 5,4,2,1,0,0}),
        Map.entry("limansk",new int[]{251, 4,4,4,3,3,0}),Map.entry("mines",new int[]{465, 7,8,10,12,6,6}),Map.entry("inflow",new int[]{465, 7,8,10,12,6,6}),
        Map.entry("hazard",new int[]{710, 10,14,18,22,12,10}),Map.entry("forge",new int[]{528, 8,9,10,13,18,17}),Map.entry("maze",new int[]{337, 5,6,7,8,12,11}),
        Map.entry("zaton",new int[]{644, 10,9,14,18,44,50}));
    private static final Map<String,Integer> AMOUNTS=new TreeMap<>();static{ZONE.forEach((k,v)->AMOUNTS.put(k,v[0]));}
    /** Defaults of older settings files. */
    private static final Map<String,Integer> OLD_AMOUNTS=Map.ofEntries(Map.entry("bolota",83),Map.entry("kordon",83),Map.entry("agroprom",104),Map.entry("td",104),Map.entry("svalka",163),Map.entry("bar",75),
        Map.entry("les",220),Map.entry("yama",113),Map.entry("armsklad",250),Map.entry("pd",167),Map.entry("mg",125),Map.entry("nbolota",83),Map.entry("mines",578),Map.entry("forge",283),Map.entry("hazard",177),
        Map.entry("inflow",578),Map.entry("maze",421),Map.entry("limansk",421),Map.entry("zaton",1300));

    private final LootTables tables;private final Host host;private final Path config,state;
    private final Map<String,List<LootMapIndex.Spot>> places=new TreeMap<>();private final Map<UUID,String> where=new HashMap<>();private final LootMapIndex index;
    private final double[] weights=new double[QUALITIES.size()];
    private boolean enabled=true;private int minutes=90,activeMinutes=30,lifetimeMinutes=240;private double activeShare=.7,amountFactor=1;private String maxQuality="legendary";private final Map<String,Integer> amounts=new TreeMap<>(AMOUNTS);
    private long cycle;private Map<UUID,Find> plan=Map.of();private final Set<UUID> served=new HashSet<>(),pending=new HashSet<>();private final Map<UUID,Long> retry=new HashMap<>();
    private long nextTick,spawned,failures;private boolean dirty;private long savedAt;private String error="";

    /** Reads files and sorts about 28,000 anomalies: call on a background thread. */
    Artefacts(LootMapIndex index,LootTables tables,Path configs,Function<double[],String> location,Host host,Path config,Path state){
        this.index=index;this.tables=tables;this.host=host;this.config=config;this.state=state;settings();
        try{var root=Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/artefacts.json"))).getAsJsonObject("qualities");
            for(int i=0;i<weights.length;i++)weights[i]=root.getAsJsonObject(QUALITIES.get(i)).get("weight").getAsDouble();}
        catch(Exception missing){double w=4096;for(int i=0;i<weights.length;i++,w/=4)weights[i]=w;error="artefacts.json: "+missing.getClass().getSimpleName();}
        for(var s:index.all()){
            if(!s.kind().equals(LootMapIndex.ANOMALY)||s.empty())continue; // artefacts are disabled for these in the map
            String at=location.apply(new double[]{s.x(),s.z()});if(at==null||!TABLES.containsKey(at)||table(at,s.captured())==null)continue;
            places.computeIfAbsent(at,k->new ArrayList<>()).add(s);where.put(s.id(),at);
        }
        for(var list:places.values())list.sort(Comparator.comparing(LootMapIndex.Spot::id));
        try{if(Files.exists(state)){var o=JsonParser.parseString(Files.readString(state,StandardCharsets.UTF_8)).getAsJsonObject();cycle=o.get("cycle").getAsLong();for(var id:o.getAsJsonArray("served"))served.add(UUID.fromString(id.getAsString()));plan=plan(cycle);}}
        catch(Exception damaged){cycle=0;served.clear();plan=Map.of();error="artefacts-state.json: "+damaged.getClass().getSimpleName();}
    }
    private String table(String location,String behaviour){
        String kind=KINDS.get(behaviour);if(kind==null)return null;String own=TABLES.get(location)+"_"+kind;
        return tables.hasTable(own)?own:tables.hasTable(kind)?kind:null;
    }
    private void settings(){
        try{
            var o=Files.exists(config)?JsonParser.parseString(Files.readString(config,StandardCharsets.UTF_8)).getAsJsonObject():new JsonObject();
            enabled=!o.has("enabled")||o.get("enabled").getAsBoolean();minutes=number(o,"minutes",90,1,1440).intValue();activeMinutes=Math.min(minutes,number(o,"activeMinutes",30,1,1440).intValue());
            activeShare=number(o,"activeShare",.7,0,1);amountFactor=number(o,"amountFactor",1,0,20);lifetimeMinutes=number(o,"lifetimeMinutes",240,5,1440).intValue();
            if(o.has("maxQuality")&&QUALITIES.contains(o.get("maxQuality").getAsString()))maxQuality=o.get("maxQuality").getAsString();
            if(o.has("amounts"))for(var e:o.getAsJsonObject("amounts").entrySet())if(AMOUNTS.containsKey(e.getKey())&&!OLD_AMOUNTS.get(e.getKey()).equals(e.getValue().getAsInt()))amounts.put(e.getKey(),Math.max(0,Math.min(20000,e.getValue().getAsInt())));
            if(!Files.exists(config)){
                o.addProperty("enabled",enabled);o.addProperty("minutes",minutes);o.addProperty("activeMinutes",activeMinutes);o.addProperty("activeShare",activeShare);o.addProperty("amountFactor",amountFactor);
                o.addProperty("lifetimeMinutes",lifetimeMinutes);o.addProperty("maxQuality",maxQuality);var a=new JsonObject();amounts.forEach(a::addProperty);o.add("amounts",a);
                o.addProperty("_help","Artefacts appear for 'minutes' after an emission, 'activeShare' of them in the first 'activeMinutes'. amounts = per location and emission.");
                Files.createDirectories(config.getParent());Files.writeString(config,new GsonBuilder().setPrettyPrinting().create().toJson(o),StandardCharsets.UTF_8);
            }
        }catch(Exception bad){error="artefacts.json: "+bad.getMessage();}
    }
    private static Double number(JsonObject o,String key,double fallback,double min,double max){return o.has(key)?Math.max(min,Math.min(max,o.get(key).getAsDouble())):fallback;}

    /** The same emission always gives the same plan. */
    Map<UUID,Find> plan(long end){
        var out=new HashMap<UUID,Find>();if(end<=0)return out;
        for(var e:places.entrySet()){
            var random=new Random(end*31+e.getKey().hashCode());var spots=new ArrayList<>(e.getValue());Collections.shuffle(spots,random);
            int wanted=Math.min(spots.size(),(int)Math.round(amounts.getOrDefault(e.getKey(),0)*amountFactor));
            for(int i=0;i<wanted;i++){
                var s=spots.get(i);var drops=tables.roll(table(e.getKey(),s.captured()),random);
                double when=random.nextDouble()<activeShare?random.nextDouble()*activeMinutes:activeMinutes+random.nextDouble()*(minutes-activeMinutes);int quality=quality(e.getKey(),random);
                random.nextGaussian();int seed=random.nextInt(); // "stats_random" is added by the researcher (ItemCare)
                if(drops.isEmpty())continue;
                long at=end+Math.round(when*MINUTE);var drop=drops.get(0);var tags=drop.tags()==null?new JsonObject():drop.tags().deepCopy();
                out.put(s.id(),new Find(s,at,drop.item(),formed(tags,quality,seed,at),quality));
            }
        }
        return out;
    }
    private static void tag(JsonObject tags,String name,String type,Number value){var o=new JsonObject();o.addProperty("type",type);o.addProperty("value",value);tags.add(name,o);}
    /** The weights of the game's quality list times the share of the location: exclusive and legendary ones form in the north only. */
    private int quality(String location,Random random){return quality(weights,ZONE.get(location),QUALITIES.indexOf(maxQuality),random);}
    static int quality(double[] weights,int[] share,int last,Random random){
        double[] w=new double[last+1];double sum=0;
        for(int i=0;i<=last;i++)sum+=w[i]=weights[i]*(share==null?1:share[i+1]);
        double at=random.nextDouble()*sum;for(int i=0;i<last;i++)if((at-=w[i])<0)return i;for(int i=last;i>0;i--)if(w[i]>0)return i;return 0;
    }

    // Frost artefacts: they form only while a snowstorm runs. Not kept after a restart, a storm is not either.
    private long stormStart;private Map<UUID,Find> stormPlan=Map.of();private final Set<UUID> stormServed=new HashSet<>();
    /** start 0 = no storm. */
    void storm(NyRewards rewards,long start,long end){
        if(start==stormStart)return;stormStart=start;if(start==0){stormPlan=new HashMap<>(stormPlan);stormPlan.keySet().retainAll(pending);return;}
        stormServed.clear();stormPlan=stormPlan(rewards,start,end);
    }
    Map<UUID,Find> stormPlan(NyRewards rewards,long start,long end){
        var out=new HashMap<UUID,Find>();if(!enabled)return out;
        for(var e:places.entrySet()){
            var random=new Random(start*31+e.getKey().hashCode());var spots=new ArrayList<>(e.getValue());Collections.shuffle(spots,random);
            int wanted=Math.min(spots.size(),(int)Math.round(rewards.stormArtefacts(e.getKey())*amountFactor));
            for(var s:spots.subList(0,wanted)){
                var found=rewards.stormArtefact(e.getKey(),random);long at=start+(long)(random.nextDouble()*(end-start));if(found==null)continue;
                int quality=Math.min(found.quality(),QUALITIES.indexOf(maxQuality));out.put(s.id(),new Find(s,at,found.item(),formed(found.tags(),quality,random.nextInt(),at),quality));
            }
        }
        return out;
    }
    private static JsonObject formed(JsonObject tags,int quality,int seed,long at){
        tag(tags,"qlt","byte",quality);tag(tags,"stats_seed","integer",seed);tag(tags,"spawn_time","long",at);tag(tags,"anomaly_drop","byte",1);return tags;
    }
    private Find ready(UUID id,long now){
        var f=stormPlan.get(id);if(f!=null&&f.at()<=now&&!stormServed.contains(id))return f;
        f=plan.get(id);return f!=null&&f.at()<=now&&!served.contains(id)&&f.at()+lifetimeMinutes*MINUTE-now>=MINUTE?f:null;
    }
    /** lastEnd = end of the last emission; players = everybody in the world. */
    void tick(Collection<?> players,long lastEnd,long now){
        if(!enabled||now<nextTick)return;nextTick=now+1000;
        if(lastEnd>0&&lastEnd!=cycle){cycle=lastEnd;served.clear();retry.clear();plan=plan(cycle);dirty=true;}
        if(dirty&&now-savedAt>10_000)save();
        if(stormPlan.isEmpty()&&(plan.isEmpty()||now>cycle+minutes*MINUTE+lifetimeMinutes*MINUTE))return;
        for(Object viewer:players){
            double[] p=host.position(viewer);if(p==null)continue;var drops=new ArrayList<Drop>();var frost=new HashSet<UUID>();
            // Outside of what a player sees: nobody can notice when the item is created.
            for(var s:index.near(LootMapIndex.ANOMALY,p[0],p[1],p[2],host.view()+32)){
                var find=ready(s.id(),now);if(find==null||pending.contains(s.id())||retry.getOrDefault(s.id(),0L)>now)continue;
                if(find==stormPlan.get(s.id()))frost.add(s.id());drops.add(drop(find,now));if(drops.size()==BATCH)break;
            }
            if(drops.isEmpty())continue;
            var ids=drops.stream().map(Drop::spot).toList();if(!host.room(drops.size())){error="no room for more items on the ground";return;}
            pending.addAll(ids);long planned=cycle,storm=stormStart;
            host.spawn(viewer,drops,made->{
                for(UUID id:ids){
                    pending.remove(id);if(!made.contains(id)){failures++;retry.put(id,now+300_000);continue;}
                    spawned++;if(frost.contains(id)){if(storm==stormStart||stormStart==0)stormServed.add(id);}else if(planned==cycle){served.add(id);dirty=true;}
                }
            },why->{pending.removeAll(ids);for(UUID id:ids)retry.put(id,now+("inventory_busy".equals(why)?900:5000));if(!"inventory_busy".equals(why)){failures++;error=why;}});
        }
    }
    /** The anomaly throws it out, it falls down beside it; one that formed some time ago does so out of sight. */
    private Drop drop(Find find,long now){
        var s=find.spot();var random=new Random(s.id().getLeastSignificantBits()^find.at());double angle=random.nextDouble()*Math.PI*2,x=Math.cos(angle),z=Math.sin(angle);
        long left=Math.min(find.at()+lifetimeMinutes*MINUTE-now,86_000_000L);boolean born=now-find.at()<5000;double push=1.5+random.nextDouble()*1.5;
        return new Drop(s.id(),find.item(),find.tags(),s.x()+x*.2,s.y()+.5,s.z()+z*.2,x*push,born?5:2,z*push,left);
    }
    /** Admin: the next artefacts that will form around a point, soonest first. */
    List<Find> coming(double x,double y,double z,double range,long now){
        return index.near(LootMapIndex.ANOMALY,x,y,z,range).stream().flatMap(s->java.util.stream.Stream.of(plan,stormPlan).map(m->m.get(s.id()))).filter(f->f!=null&&f.at()>now).sorted(Comparator.comparingLong(Find::at)).toList();
    }
    void save(){
        savedAt=System.currentTimeMillis();dirty=false;
        try{var o=new JsonObject();o.addProperty("cycle",cycle);var a=new JsonArray();served.forEach(id->a.add(id.toString()));o.add("served",a);
            Files.createDirectories(state.getParent());Path next=state.resolveSibling(state.getFileName()+".tmp");Files.writeString(next,o.toString(),StandardCharsets.UTF_8);Files.move(next,state,StandardCopyOption.REPLACE_EXISTING);}
        catch(Exception failed){error="artefacts-state.json: "+failed.getMessage();dirty=true;}
    }
    void close(){if(dirty)save();}
    Map<String,Object> status(){
        long now=System.currentTimeMillis();var m=new LinkedHashMap<String,Object>();m.put("enabled",enabled);m.put("anomalies",where.size());m.put("locations",places.size());m.put("emissionEnd",cycle);m.put("planned",plan.size());
        m.put("appeared",plan.values().stream().filter(f->f.at()<=now).count());m.put("onGround",served.size());m.put("stormPlanned",stormPlan.size());m.put("spawned",spawned);m.put("failures",failures);m.put("error",error);return m;
    }
}
