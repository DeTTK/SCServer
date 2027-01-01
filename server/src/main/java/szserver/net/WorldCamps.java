package szserver.net;

import com.google.gson.*;
import szserver.client.MobVisuals;
import szserver.world.World;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Dens, camps and patrols from {@code <world data>/camps.json}, otherwise the dens of the game map (resource dens.json).
 * Data only, the actors belong to {@link LivingWorld}.
 */
final class WorldCamps {
    enum Kind{MUTANT,ZOMBIE,STALKER,FIGHTER}
    /** area = PDA map. always = never rotated out. FIGHTER: species = faction, post = kind of camp. */
    record Den(String id,String name,Kind kind,String species,World.Vec at,int min,int max,String area,boolean always,String post){
        Den(String id,String name,Kind kind,String species,World.Vec at,int min,int max,String area,boolean always){this(id,name,kind,species,at,min,max,area,always,"");}
    }
    static final Set<String> FACTIONS=Set.of("stalkers","bandits","duty","freedom","merc","covenant","military","zivcas","monolith","scientists","typhoon");
    record Road(List<World.Vec> nodes,int[][] next){}
    /**
     * afterEmission: only during the ten minutes after an emission. FIGHTER: faction, and one of the posts for each man ("" = rifleman).
     * perPlayer, perParty: patrols on their way to the same player or party. walk: blocks they go on after passing him.
     */
    record Patrol(String id,String name,Kind kind,String faction,List<String> posts,List<String> roads,int min,int max,double[] interval,int perPlayer,int perParty,double[] walk,int[] armor,int[] weapons,boolean afterEmission){
        Patrol(String id,String name,Kind kind,List<String> roads,int min,int max,double intervalSeconds,int[] armor,int[] weapons,boolean afterEmission){
            this(id,name,kind,"",List.of(""),roads,min,max,new double[]{intervalSeconds*.8,intervalSeconds*1.2},1,1,new double[]{150,300},armor,weapons,afterEmission);}
    }
    final boolean densEnabled,patrolsEnabled,friendlyPatrols;final double activate,respawnMinutes;final int maxActors,maxPatrolActors,activePerArea,fightersPerArea;final double rotateMinutes;
    /** post of the dens that exist only during a snowstorm, see StormEvents. */
    static final String STORM="storm";
    List<Den> dens;final List<Patrol> patrols;final Map<String,Road> roads;

    static WorldCamps none(){return new WorldCamps(JsonParser.parseString("{\"dens\":[],\"patrols\":[],\"roads\":{}}").getAsJsonObject());}
    static WorldCamps load(Path file)throws java.io.IOException{
        if(Files.isRegularFile(file))return new WorldCamps(JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject());
        try(var in=WorldCamps.class.getResourceAsStream("dens.json")){
            if(in==null)throw new java.io.IOException("dens.json missing");
            return new WorldCamps(JsonParser.parseString(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject());
        }
    }
    WorldCamps(JsonObject root){
        densEnabled=flag(root,"densEnabled",true);patrolsEnabled=flag(root,"patrolsEnabled",true);friendlyPatrols=flag(root,"friendlyPatrols",false);
        activate=number(root,"activateRadius",300);respawnMinutes=number(root,"respawnMinutes",12);
        maxActors=(int)number(root,"maxActors",64);maxPatrolActors=(int)number(root,"maxPatrolActors",24);
        check(activate>=20&&activate<=400,"activateRadius 20..400");check(respawnMinutes>=0,"respawnMinutes >= 0");
        check(maxActors>=0&&maxActors<=96,"maxActors 0..96");check(maxPatrolActors>=0&&maxPatrolActors<=48,"maxPatrolActors 0..48");
        // Active dens per location, replaced over time; 0 = all. Locations without players sleep.
        activePerArea=(int)number(root,"activePerMap",12);rotateMinutes=number(root,"rotateMinutes",30);
        fightersPerArea=(int)number(root,"fighterCampsPerMap",4);check(fightersPerArea>=0,"fighterCampsPerMap >= 0");
        check(activePerArea>=0,"activePerMap >= 0");check(rotateMinutes>=1,"rotateMinutes >= 1");
        var d=new ArrayList<Den>();var ids=new HashSet<String>();
        for(var e:root.getAsJsonArray("dens")){
            var o=e.getAsJsonObject();String id=o.get("id").getAsString();check(ids.add(id),"duplicate den "+id);
            Kind kind=kind(o);String species=kind==Kind.FIGHTER?o.get("faction").getAsString():o.has("species")?o.get("species").getAsString():"";
            check(kind!=Kind.FIGHTER||FACTIONS.contains(species),"camp "+id+": unknown faction "+species);if(kind==Kind.FIGHTER&&fightersPerArea==0)continue;
            check(kind!=Kind.MUTANT||MobVisuals.find(species)!=null,"den "+id+": unknown species "+species);
            int[] count=count(o,id);if(kind==Kind.STALKER&&!friendlyPatrols)continue; // friendly camps depend on the same switch
            d.add(new Den(id,o.get("name").getAsString(),kind,species,vec(o.getAsJsonArray("at")),count[0],count[1],o.has("map")?o.get("map").getAsString():"",flag(o,"always",false),kind==Kind.FIGHTER&&o.has("type")?o.get("type").getAsString():""));
        }
        var r=new LinkedHashMap<String,Road>();
        for(var e:root.getAsJsonObject("roads").entrySet()){
            var o=e.getValue().getAsJsonObject();var nodes=new ArrayList<World.Vec>();for(var n:o.getAsJsonArray("nodes"))nodes.add(vec(n.getAsJsonArray()));
            var next=new ArrayList<List<Integer>>();for(var n:nodes)next.add(new ArrayList<>());
            for(var x:o.getAsJsonArray("edges")){int a=x.getAsJsonArray().get(0).getAsInt(),b=x.getAsJsonArray().get(1).getAsInt();next.get(a).add(b);next.get(b).add(a);}
            r.put(e.getKey(),new Road(List.copyOf(nodes),next.stream().map(l->l.stream().mapToInt(Integer::intValue).toArray()).toArray(int[][]::new)));
        }
        var p=new ArrayList<Patrol>();
        for(var e:root.getAsJsonArray("patrols")){
            var o=e.getAsJsonObject();String id=o.get("id").getAsString();var names=new ArrayList<String>();
            for(var n:o.getAsJsonArray("roads")){check(r.containsKey(n.getAsString()),"patrol "+id+": unknown road "+n.getAsString());names.add(n.getAsString());}
            Kind kind=kind(o);check(kind!=Kind.MUTANT,"patrol "+id+": people only");int[] count=count(o,id);String faction=kind==Kind.FIGHTER?o.get("faction").getAsString():"";check(kind!=Kind.FIGHTER||FACTIONS.contains(faction),"patrol "+id+": unknown faction "+faction);
            var posts=new ArrayList<String>();if(o.has("posts"))for(var x:o.getAsJsonArray("posts"))posts.add(x.getAsString());if(posts.isEmpty())posts.add("");
            double every=number(o,"intervalSeconds",60);double[] interval=range(o,"interval",every*.8,every*1.2),walk=range(o,"walk",150,300);int perPlayer=(int)number(o,"perPlayer",1),perParty=(int)number(o,"perParty",perPlayer);check(perPlayer>=1&&perParty>=perPlayer,"patrol "+id+": perPlayer, perParty");
            p.add(new Patrol(id,o.get("name").getAsString(),kind,faction,List.copyOf(posts),List.copyOf(names),count[0],count[1],interval,perPlayer,perParty,walk,ints(o,"armor"),ints(o,"weapons"),flag(o,"afterEmission",false)));
        }
        dens=List.copyOf(d);patrols=List.copyOf(p);roads=Collections.unmodifiableMap(r);
    }
    void add(List<Den> more){var all=new ArrayList<>(dens);all.addAll(more);dens=List.copyOf(all);}
    /** Next den to activate: a type its location lacks, otherwise any idle one. -1 = none. */
    static int pick(List<Den> dens,List<Integer> area,java.util.function.IntPredicate active,java.util.function.IntPredicate eligible,Random random){
        var present=new HashSet<String>();var missing=new ArrayList<Integer>();var idle=new ArrayList<Integer>();
        for(int i:area)if(active.test(i))present.add(type(dens.get(i)));
        for(int i:area)if(!active.test(i)&&eligible.test(i)){idle.add(i);if(!present.contains(type(dens.get(i))))missing.add(i);}
        if(missing.isEmpty())return idle.isEmpty()?-1:idle.get(random.nextInt(idle.size()));
        var types=missing.stream().map(i->type(dens.get(i))).distinct().toList();String wanted=types.get(random.nextInt(types.size()));
        var pool=missing.stream().filter(i->type(dens.get(i)).equals(wanted)).toList();return pool.get(random.nextInt(pool.size()));
    }
    static String type(Den d){return d.post().equals(STORM)?String.join(":",Arrays.copyOf(d.id().split(":"),2)):d.kind()==Kind.MUTANT?d.species():d.kind()==Kind.FIGHTER?"fighter:"+d.species()+":"+d.post():d.kind().name();}
    /** At most half of the dens of a small location. */
    int quota(int areaSize){return activePerArea==0?areaSize:Math.min(activePerArea,(areaSize+1)/2);}
    int quota(int areaSize,boolean fighters){return fighters?Math.min(fightersPerArea,(areaSize+1)/2):quota(areaSize);}
    /** Road node nearest to a place, -1 = the road is farther away than this. */
    static int nearest(Road road,World.Vec at,double within){
        int best=-1;for(int i=0;i<road.nodes().size();i++){var n=road.nodes().get(i);double d=Math.hypot(n.x()-at.x(),n.z()-at.z());if(d<=within&&road.next()[i].length>0){within=d;best=i;}}
        return best;
    }
    /** For every node the next one on the shortest way to a node, -1 = no way. The node itself points to itself. */
    static int[] towards(Road road,int goal){
        int[] step=new int[road.nodes().size()];Arrays.fill(step,-1);step[goal]=goal;var queue=new ArrayDeque<Integer>(List.of(goal));
        while(!queue.isEmpty()){int n=queue.poll();for(int m:road.next()[n])if(step[m]<0){step[m]=n;queue.add(m);}}
        return step;
    }
    /** The way from a node to where all arrows point, without the start. */
    static List<Integer> way(int[] towards,int from){var out=new ArrayList<Integer>();for(int n=from;towards[n]!=n;n=towards[n])out.add(towards[n]);return out;}
    /** Next road node: any neighbour except the previous one; a dead end turns around. -1 = isolated node. */
    static int advance(Road road,int previous,int node,Random random){
        int[] all=road.next()[node];if(all.length==0)return -1;
        int[] forward=Arrays.stream(all).filter(n->n!=previous).toArray();
        return forward.length==0?previous:forward[random.nextInt(forward.length)];
    }
    private static Kind kind(JsonObject o){return Kind.valueOf(o.get("kind").getAsString().toUpperCase(Locale.ROOT));}
    private static int[] count(JsonObject o,String id){var a=o.getAsJsonArray("count");int lo=a.get(0).getAsInt(),hi=a.get(1).getAsInt();check(lo>=1&&hi>=lo&&hi<=8,id+": count 1..8");return new int[]{lo,hi};}
    private static World.Vec vec(JsonArray a){return new World.Vec(a.get(0).getAsDouble(),a.get(1).getAsDouble(),a.get(2).getAsDouble());}
    private static int[] ints(JsonObject o,String key){if(!o.has(key))return new int[0];var a=o.getAsJsonArray(key);int[] r=new int[a.size()];for(int i=0;i<r.length;i++){r[i]=a.get(i).getAsInt();check(r[i]>=0&&r[i]<=65535,"item id 0..65535");}return r;}
    private static double number(JsonObject o,String key,double fallback){return o.has(key)?o.get(key).getAsDouble():fallback;}
    private static double[] range(JsonObject o,String key,double lo,double hi){if(!o.has(key))return new double[]{lo,hi};var a=o.getAsJsonArray(key);double[] r={a.get(0).getAsDouble(),a.get(1).getAsDouble()};check(r[0]>=0&&r[1]>=r[0],key+": from, to");return r;}
    private static boolean flag(JsonObject o,String key,boolean fallback){return o.has(key)?o.get(key).getAsBoolean():fallback;}
    private static void check(boolean ok,String message){if(!ok)throw new IllegalArgumentException("camps.json: "+message);}
}
