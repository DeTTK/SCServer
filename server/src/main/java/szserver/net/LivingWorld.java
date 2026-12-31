package szserver.net;

import com.google.gson.*;
import szserver.client.NpcVisuals;
import szserver.commands.CommandService;
import szserver.world.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Spawns the NPCs and mutants of the world: traders, friendly stalkers in bases, zombies and mutants around players, dens
 * and patrols (camps.json). Actors are transient, nothing is saved. Runs on the network owner.
 * Settings: {@code <world data>/living-world.json}, re-read by /life reload.
 */
public final class LivingWorld {
    private static final long MARK=0x4c495645L; // "LIVE" in the high half of the UUID low word
    private static final long SECOND=1_000_000_000L;
    enum Role{STALKER,ZOMBIE,MUTANT,TRADER,FIGHTER}
    /** A trader NPC: name, trader config id (customnpcs/trader/traders/<id>.json), position; pose = animations at exactly this height ("" = only the height) or null; yaw = direction or null; idle = animations of a person who stands on the floor, or null; look = paint and faction colours of the suit, or null. */
    record TraderSpot(String name,String trader,World.Vec at,String preset,int armor,int weapon,String pose,Float yaw,String face,String idle,szserver.client.SuitLook look){
        TraderSpot(String name,String trader,World.Vec at,String preset,int armor,int weapon,String pose,Float yaw,String face){this(name,trader,at,preset,armor,weapon,pose,yaw,face,null,null);}
        TraderSpot(String name,String trader,World.Vec at,String preset,int armor,int weapon,String pose,Float yaw){this(name,trader,at,preset,armor,weapon,pose,yaw,null);}
        List<String> clips(){return IdleClips.list(pose!=null&&!pose.isEmpty()?pose:idle!=null?idle:weapon>0?IdleClips.ARMED:IdleClips.STANDING);}
        /** Nobody turns to a player. Without a direction in the settings everybody looks somewhere else. */
        float direction(){return yaw!=null?yaw:Math.floorMod((int)Math.round(at.x()*7+at.z()*13),360)-180;}
    }
    record Base(String name,World.Vec center,int count,double radius,double activate,int[] armor,int[] weapons){}
    record Settings(boolean enabled,List<Base> bases,List<String> stalkerPresets,int[] armor,int[] weapons,long baseRespawn,
                    boolean wild,int perPlayer,int globalMax,double safeRadius,double aggro,double lose,double despawn,
                    double spawnMin,double spawnMax,long spawnInterval,long killCooldown,List<String> zombiePresets,
                    boolean mutants,double mutantShare,int packMax,List<String> species,List<TraderSpot> traders){}
    private static final class Actor{
        final String id;final Role role;final int base;final World.Vec home;long nextWander,equipAfter;UUID target;boolean equipped,calm;String species="",title="";int trader=-1,den=-1;boolean shot;Squad squad;Prowl prowl;String post="";int group=-1,place,weapon,step=3;String arms="";World.Vec centre,stood=new World.Vec(0,-99,0);long stoodSince;World.Vec anchor;String event;boolean boss,called;
        Actor(String id,Role role,int base,World.Vec home,long nextWander){this.id=id;this.role=role;this.base=base;this.home=home;this.nextWander=nextWander;}
    }
    private static final class BaseState{List<World.Vec> points=List.of();CompletableFuture<MapObstructionAccess.HordeSpawns> query;long lastSeen=Long.MIN_VALUE,nextQuery,respawnAt;}
    private static final class TraderState{CompletableFuture<MapObstructionAccess.HordeSpawns> query;List<World.Vec> floors=List.of();int choice;long lastSeen=Long.MIN_VALUE,respawnAt,nextQuery;boolean spawned;}
    private final List<TraderState> traderStates=new ArrayList<>();
    private long traderDeaths;
    private static final class PlayerState{long nextSpawn;CompletableFuture<MapObstructionAccess.HordeSpawns> query;String pack;}
    private final java.util.function.Function<World.Vec,String> place;
    private record AdminSpawn(String species,boolean calm,String look,CompletableFuture<MapObstructionAccess.HordeSpawns> query){}
    private final List<AdminSpawn> adminSpawns=new ArrayList<>();
    // dens and patrols (camps.json)
    private static final class DenState{boolean active;long since,fightUntil,heldSince,lastKill;int left,total;long clearedUntil,nextQuery,lastSeen=Long.MIN_VALUE;CompletableFuture<MapObstructionAccess.HordeSpawns> query;}
    private static final double PATROL_RADIUS=250;
    private static final class Squad {
        final WorldCamps.Patrol patrol;final WorldCamps.Road road;UUID observer;
        /** The player they are sent to, his party (or himself), the way to him, and the blocks they still walk afterwards. */
        final UUID target;final Object party;final ArrayDeque<Integer> way;double left;final int number;
        int previous=-1,node;long deadline,moved,gathering;String where="";final Set<String> late=new HashSet<>();
        Squad(WorldCamps.Patrol patrol,WorldCamps.Road road,int node,List<Integer> way,UUID target,Object party,double left,int number){
            this.patrol=patrol;this.road=road;this.node=node;this.way=new ArrayDeque<>(way);this.target=target;this.party=party;this.left=left;this.number=number;
        }
        UUID observer(){
            if(observer==null)observer=szserver.world.ResidentChunkSubscriptions.distant("patrol:"+patrol.id()+":"+number);
            return observer;
        }
    }
    private static final class SquadSpawn{
        final Squad squad;final int requested;final long since;CompletableFuture<MapObstructionAccess.HordeSpawns> query;
        SquadSpawn(Squad squad,int requested,long since){this.squad=squad;this.requested=requested;this.since=since;}
        Squad squad(){return squad;}
        int requested(){return requested;}
    }
    /** Distance from the players where a patrol appears (minDistanceFromPatrolSpawnToPlayer in road_patrols.json). */
    static double patrolDistance(boolean afterEmission){return afterEmission?125:100;}
    /** Longest walk to the player, and how far from a road he may be (maxDistanceFromRoadToPointOfInterest). */
    private static final double PATROL_BAND=60,ROAD_REACH=50,TOGETHER=12;
    private int squadNumbers;
    /** Party of a player, himself when he has none. */
    java.util.function.Function<UUID,Object> party=id->id;
    static final class PatrolWindow {
        private boolean emission;
        private long until=Long.MIN_VALUE;
        void update(boolean active,long now){
            if(active)until=Long.MIN_VALUE;
            else if(emission)until=now+600*SECOND;
            emission=active;
        }
        boolean allows(WorldCamps.Patrol patrol,long now){return !patrol.afterEmission()||(!emission&&now<until);}
    }
    private final PatrolWindow patrolWindow=new PatrolWindow();
    private record Observer(UUID id,World.Vec at,long until){}
    private final Map<String,List<Integer>> denAreas=new LinkedHashMap<>();private long nextRotation,densRotated;
    /** Location name at x, z, or null. Dens of locations without players sleep. */
    private java.util.function.BiFunction<Double,Double,String> locations=(x,z)->null;private final List<String> denZones=new ArrayList<>();private final Set<String> awake=new TreeSet<>();
    /** Dens with inhabitants outside the chunks that players keep loaded; they hold their own chunks. */
    private final Map<UUID,World.Vec> holders=new HashMap<>();private int heldPatrols;private static final double PLAYER_CHUNKS=64;
    private WorldCamps camps=WorldCamps.none();private final List<DenState> denStates=new ArrayList<>();private final List<Squad> squads=new ArrayList<>();private final List<SquadSpawn> squadSpawns=new ArrayList<>();
    private final Map<String,Long> patrolNext=new HashMap<>();private final List<Observer> observers=new ArrayList<>();
    private volatile Map<String,Object> traderCheck;
    private volatile Map<String,Object> denCheck=Map.of();private long densActivated,densCleared,densNoFloor,patrolsSpawned,patrolLegs,patrolLegTimeouts;private String campsError="";

    private final WorldLoop world;private final CommandService commands;private final MapObstructionAccess maps;private final Path file;
    private Settings settings;private boolean runtimeEnabled=true;
    private final Map<String,Actor> actors=new LinkedHashMap<>();
    private final Map<String,CompletableFuture<Void>> spawning=new LinkedHashMap<>();
    private final Map<String,CompletableFuture<Boolean>> removing=new LinkedHashMap<>();
    private final Map<String,CompletableFuture<Map<String,Object>>> equipping=new LinkedHashMap<>();
    private final List<BaseState> baseStates=new ArrayList<>();
    private final Map<UUID,PlayerState> playerStates=new HashMap<>();
    private final AtomicLong failures=new AtomicLong();private volatile String lastError="";
    private long spawnedTraders;private long calls,spawnedStalkers,spawnedZombies,spawnedMutants,zombieDeaths,mutantDeaths,stalkerDeaths;private boolean initialized,validated;

    public LivingWorld(WorldLoop world,CommandService commands,MapObstructionAccess maps,java.util.function.Function<World.Vec,String> place,Path file){this.place=place;
        this.world=world;this.commands=commands;this.maps=maps;this.file=file;reload();
    }

    // identity
    public static boolean owns(String id){
        try{return (UUID.fromString(id).getLeastSignificantBits()>>>32)==MARK&&(NpcVisuals.managed(id)||szserver.client.MobVisuals.species(id)!=null);}catch(IllegalArgumentException e){return false;}
    }
    public boolean hostile(String id){var a=actors.get(id);return a!=null&&!a.calm&&!gunman(a)&&(a.role==Role.ZOMBIE||a.role==Role.MUTANT);}
    /** Shoots instead of biting: people and the armed zombies. */
    private static boolean gunman(Actor a){return a.role==Role.FIGHTER||a.role==Role.ZOMBIE&&!a.arms.isEmpty();}
    private boolean engaged(Actor a){var crew=crew(a);return a.target!=null||gunman(a)&&crew!=null&&crew.fighting(a.id);}
    private static boolean ally(Actor a){return a.event!=null&&a.role==Role.FIGHTER;}
    private Fighters crew(Actor a){return ally(a)?allies:fighters;}
    /** Overhead name, null when the actor is not ours. */
    public String name(String id){var a=actors.get(id);if(a!=null&&a.role==Role.TRADER&&a.trader>=0&&a.trader<people.size())return people.get(a.trader).name();if(a!=null&&!a.title.isEmpty())return a.title;if(a!=null)return a.role==Role.ZOMBIE?"Зомбированный":a.role==Role.MUTANT?szserver.client.MobVisuals.displayName(a.id):"Сталкер";return owns(id)?"Сталкер":null;}
    /** Reward category: mutant, zombie, stalker, or null when not ours. */
    public boolean hunting(String id){var a=actors.get(id);return a!=null&&a.target!=null;}
    public String kind(String id){var a=actors.get(id);if(a==null)return null;return switch(a.role){case ZOMBIE->"zombie";case MUTANT->"mutant";case STALKER->"stalker";case TRADER->"trader";case FIGHTER->"fighter";};}
    /** The configured place of a trader or service NPC, else null. */
    TraderSpot spotOf(String id){var a=actors.get(id);return a==null||a.role!=Role.TRADER||a.trader<0||a.trader>=people.size()?null:people.get(a.trader);}
    public String traderOf(String id){var a=actors.get(id);if(a==null||a.role!=Role.TRADER||a.trader<0||a.trader>=people.size())return null;return people.get(a.trader).trader();}
    /** The people of living-world.json. */
    public List<TraderSpot> traders(){return settings.traders();}
    /** The configured people, then the ones who come for an event. */
    private volatile List<TraderSpot> people=List.of(),visitors=List.of();private volatile java.util.function.IntPredicate visiting=i->false;
    /** visiting: is the visitor with this number around now? */
    synchronized void visitors(List<TraderSpot> list,java.util.function.IntPredicate visiting){visitors=List.copyOf(list);this.visiting=visiting;everybody();}
    private void everybody(){
        var all=new ArrayList<>(settings.traders());all.addAll(visitors);people=List.copyOf(all);
        traderStates.clear();for(int i=0;i<all.size();i++)traderStates.add(new TraderState());
        for(var a:new ArrayList<>(actors.values()))if(a.role==Role.TRADER)remove(a.id);
    }
    List<Base> bases(){return settings.bases();}
    /** Base an NPC speaks for, "" for a friendly NPC without a base, null when it does not speak. */
    String speaker(String id){
        var a=actors.get(id);if(a!=null&&a.role==Role.FIGHTER)return fighters==null||fighters.gear(a.species)==null||crew(a).fighting(id)?null:"voice:"+fighters.gear(a.species).voice();if(a==null||a.role!=Role.STALKER&&a.role!=Role.TRADER)return null;if(a.base>=0&&a.base<settings.bases().size()&&a.role==Role.STALKER)return settings.bases().get(a.base).name();
        String out="";double best=110;for(var b:settings.bases()){double d=Math.hypot(b.center().x()-a.home.x(),b.center().z()-a.home.z());if(d<best){best=d;out=b.name();}}return out;
    }
    private static String face(JsonObject t){
        if(!t.has("face"))return null;String face=t.get("face").getAsString();if(!szserver.client.NpcFaces.valid(face))throw new IllegalArgumentException("face: "+face);return face;
    }
    private static final class Own{static final JsonArray PEOPLE=JsonParser.parseString(DEFAULTS).getAsJsonObject().getAsJsonArray("traders");}
    private static String clips(JsonObject t,String key){return t.has(key)?IdleClips.checked(t.get(key).getAsString()):null;}
    /** Rows of older lists whose people stood on tables, floated or wore something else: name, place, suit, pose. An unchanged row becomes the present one. */
    private static final Set<String> OLD_ROWS=Set.of(
        "Монгол -1347.0 64.1 -5282.1 25578",
        "Аспид 4700.5 76.0 -4471.5 25978",
        "Заглоба 4693.5 76.0 -4464.5 25377",
        "Фриман -1357.5 65.0 -5261.5 25467",
        "Скупщик (лагерь) 4696.5 61.0 -4314.5 25589",
        "Снабженец Зари -10060.5 95.0 2632.5 25436",
        "Снабженец наёмников -10033.5 131.0 1889.5 25438",
        "Снабженец Рубежа -7623.5 76.0 1802.5 25437",
        "Снабженец Завета -7538.5 82.0 2661.5 25435",
        "Снабженец (Кордон) -3822.5 75.0 3386.5 25585",
        "Дробыш 5176.5 72.0 -4832.5 25587",
        "Горемыка -1591.3 66.08 -5048.9 25587",
        "Гностик -3831.5 75.0 3390.5 25580",
        "Ян -2969.5 70.0 1462.5 25587",
        "Дед -2963.5 70.0 1461.5 25588",
        "Толстяк -1597.5 65.0 -5033.5 25589",
        "Душнила -1333.2 63.51 -5288.5 25588",
        "Базар -1341.9 64.03 -5282.7 25587",
        "Таран -1340.6 64.03 -5292.6 25591",
        "Проводник -1625.18 65.49 -5026.339 25055 npc_sanitar_base_anim:chair_sit_0",
        "Газ -1633.356 65.61 -5034.316 25075 npc_bar_anim:chair_idle_0",
        "Хмурый -1631.9 65.61 -5033.212 25075 npc_bar_anim:chair_idle_2",
        "Ассистент -1642.7 65.07 -5027.5 25050",
        "Татарин -1649.1 65.14 -5041.0 25077",
        "Сталкер -1579.371 65.65 -4995.589 25037 npc_bar_anim:chair_idle_1",
        "Сталкер -1578.212 65.65 -4994.346 25001 npc_bar_anim:chair_idle_0",
        "Сталкер -1577.53 65.41 -4992.05 25012 npc_bar_anim:chair_idle_2",
        "Сталкер -1582.471 65.67 -4990.155 25004 npc_bar_anim:chair_idle_1",
        "Сталкер -1609.74 64.98 -5019.54 25001 npc_sanitar_base_anim:sit_wall_lean_0",
        "Капитан -1606.75 74.49 -5068.33 25056 npc_sanitar_base_anim:chair_sit_1",
        "Лёд -1610.534 74.48 -5065.367 25351 npc_sanitar_base_anim:chair_sit_0",
        "Пьяный Бандит -1610.787 74.48 -5067.636 25032 npc_anim:npc_idle_sit_die_1",
        "Дикобраз -1587.272 74.59 -5059.22 25070 npc_bar_anim:chair_idle_2",
        "Сталкер -1590.697 74.59 -5060.197 25044 npc_bar_anim:chair_idle_1",
        "Постоялец -1588.012 65.87 -5032.745 25031 npc_sanitar_base_anim:eating_sit",
        "Завал -1327.7 63.6 -5284.38 25058 npc_bar_anim:chair_idle_0",
        "Посетитель 1 -1353.85 63.59 -5287.7 25010 npc_sanitar_base_anim:chair_sit_1",
        "Посетитель 2 -1355.55 63.53 -5291.9 25012 npc_bar_anim:cards_game_idle",
        "Партнёр -1345.02 63.48 -5287.06 25008 npc_generic:pda_sit_idle",
        "Посетитель 3 -1354.8 63.53 -5293.6 25010 npc_bar_anim:chair_0",
        "Ромео 4774.7 73.08 -4820.9 25981",
        "Буба 4769.58 72.69 -4812.54 25070 npc_sanitar_base_anim:chair_sit_0");
    /** Two traders stood at the technical spawn point in the forest; settings files of older versions still list them. */
    static boolean gone(JsonObject t){
        String trader=t.get("trader").getAsString();double x=t.get("x").getAsDouble(),z=t.get("z").getAsDouble();
        return trader.equals("trader_perekupshik")&&x==4693.5&&z==-4309.5||trader.equals("buyer_yasli")&&x==4696.5&&z==-4314.5;
    }
    /** Settings files of older versions know neither directions nor animations: the same person of the present list lends them, with the present clothes. Quest givers also get their present place. */
    static void refresh(JsonObject t){
        if(t.has("name")&&OLD_ROWS.contains((t.get("name").getAsString()+" "+t.get("x").getAsDouble()+" "+t.get("y").getAsDouble()+" "+t.get("z").getAsDouble()+" "+(t.has("armor")?t.get("armor").getAsInt():0)+" "+(t.has("pose")?t.get("pose").getAsString():"")).strip()))for(var e:Own.PEOPLE){var p=e.getAsJsonObject();
            if(!p.get("trader").equals(t.get("trader"))||!p.get("name").equals(t.get("name")))continue;
            for(String key:List.of("x","y","z","yaw","idle","pose","armor","face","look"))if(p.has(key))t.add(key,p.get(key));else t.remove(key);if(!t.has("weapon")&&p.has("weapon"))t.add("weapon",p.get("weapon"));return;}
        if(t.has("yaw")||t.has("pose")||t.has("idle"))return;
        for(var e:Own.PEOPLE){var p=e.getAsJsonObject();
            if(!p.get("trader").equals(t.get("trader")))continue;boolean giver="service_quest".equals(t.get("trader").getAsString())&&p.get("name").equals(t.get("name"));
            if(!giver&&(Math.hypot(p.get("x").getAsDouble()-t.get("x").getAsDouble(),p.get("z").getAsDouble()-t.get("z").getAsDouble())>.6||Math.abs(p.get("y").getAsDouble()-t.get("y").getAsDouble())>1.5))continue;
            for(String key:giver?List.of("yaw","idle","pose","armor","face","look","x","y","z"):List.of("yaw","idle","armor","face","look"))if(p.has(key))t.add(key,p.get(key));if(!t.has("weapon")&&p.has("weapon"))t.add("weapon",p.get("weapon"));return;}
    }
    /** Edits the "traders" array of living-world.json, keeps the previous file as .bak and reloads. */
    public synchronized String editTraders(java.util.function.Consumer<JsonArray> edit){
        try{
            JsonObject root=JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray list=root.has("traders")&&root.get("traders").isJsonArray()?root.getAsJsonArray("traders"):new JsonArray();root.add("traders",list);
            edit.accept(list);parse(root); // throws on invalid settings, the file stays untouched
            Files.copy(file,file.resolveSibling(file.getFileName()+".bak"),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path tmp=file.resolveSibling(file.getFileName()+".tmp");
            Files.writeString(tmp,new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root),StandardCharsets.UTF_8);
            Files.move(tmp,file,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return reload();
        }catch(java.io.IOException error){throw new IllegalStateException("living-world.json: "+error.getMessage(),error);}
    }

    // configuration
    Runnable reloaded=()->{};
    /** An event of the storm stands here. */
    java.util.function.Predicate<World.Vec> taken=at->false;
    public synchronized String reload(){
        try{
            reloaded.run();
            String text;
            if(Files.isRegularFile(file))text=Files.readString(file,StandardCharsets.UTF_8);
            else{text=DEFAULTS;try{Files.createDirectories(file.getParent());Files.writeString(file,DEFAULTS,StandardCharsets.UTF_8);}catch(Exception ignored){}}
            settings=parse(JsonParser.parseString(text).getAsJsonObject());validated=false;baseStates.clear();
            for(int i=0;i<settings.bases().size();i++)baseStates.add(new BaseState());
            everybody();
            for(var a:new ArrayList<>(actors.values()))if(a.role==Role.STALKER||a.role==Role.TRADER||a.den>=0||a.squad!=null)remove(a.id);
            loadCamps();
            return "Живой мир: настройки загружены ("+settings.bases().size()+" баз, "+settings.traders().size()+" торговцев, "+camps.dens.size()+" логов и стоянок, "+camps.patrols.size()+" патрулей)."+(campsError.isEmpty()?"":" Ошибка: "+campsError);
        }catch(Exception error){
            if(settings==null){settings=parse(JsonParser.parseString(DEFAULTS).getAsJsonObject());everybody();}
            fail(error);return "Живой мир: ошибка в "+file.getFileName()+": "+lastError;
        }
    }
    /** A broken camps.json does not disable the rest. */
    private void loadCamps(){
        try{camps=WorldCamps.load(file.resolveSibling("camps.json"));campsError="";}
        catch(Exception error){camps=WorldCamps.none();campsError=Objects.toString(error.getMessage(),error.getClass().getSimpleName());}
        camps.add(storms);
        denStates.clear();pinned.clear();holders.clear();heldPatrols=0;for(int i=0;i<camps.dens.size();i++)denStates.add(new DenState());groupDens();squads.clear();squadSpawns.clear();patrolNext.clear();
    }
    // events of a snowstorm, see StormEvents
    private List<WorldCamps.Den> storms=List.of();private final Map<String,World.Vec> bait=new LinkedHashMap<>();
    synchronized void storms(List<WorldCamps.Den> dens){storms=List.copyOf(dens);reload();}
    boolean baited(){return !bait.isEmpty()||actors.values().stream().anyMatch(LivingWorld::ally);}
    /** A den of the storm appears or disappears with its creatures. */
    void stormDen(String id,boolean on){
        for(int i=0;i<camps.dens.size();i++){if(!camps.dens.get(i).id().equals(id))continue;var st=denStates.get(i);
            st.active=on;st.left=st.total=0;st.clearedUntil=0;st.lastKill=0;st.nextQuery=0;st.since=System.nanoTime();if(on)return;
            for(var a:new ArrayList<>(actors.values()))if(a.den==i)remove(a.id);eventEnd(id);return;}
    }
    private static final class EventSpawn{final String event,species;final World.Vec at;final double min,max;int left,tries;CompletableFuture<MapObstructionAccess.HordeSpawns> query;long next;
        EventSpawn(String event,String species,World.Vec at,double min,double max,int count){this.event=event;this.species=species;this.at=at;this.min=min;this.max=max;left=count;}}
    private final List<EventSpawn> eventSpawns=new ArrayList<>();
    void eventSpawn(String event,String species,World.Vec at,double min,double max,int count){eventSpawns.add(new EventSpawn(event,species,at,min,max,Math.min(8,count)));}
    int eventAlive(String event,boolean people){
        int n=0;for(var a:actors.values())if(event.equals(a.event)&&ally(a)==people&&!removing.containsKey(a.id))n++;
        for(var s:eventSpawns)if(s.event.equals(event)&&s.species.equals(StormEvents.FROST)==people)n+=s.left;return n;
    }
    private record Finish(WorldCamps.Den den,int kills,CompletableFuture<MapObstructionAccess.HordeSpawns> floor){}
    private final List<Finish> finishes=new ArrayList<>();
    /** An event without a den is won: the reward box stands a few steps beside its place. */
    void finished(WorldCamps.Den den,int kills){finishes.add(new Finish(den,kills,maps.ambientSpawns(den.at(),1.6,2.5,6,0,ThreadLocalRandom.current().nextLong(),1)));}
    /** No camp or den of the usual world close by. */
    boolean free(World.Vec at){
        for(int i=0;i<camps.dens.size();i++)if(denStates.get(i).active&&!camps.dens.get(i).post().equals(WorldCamps.STORM)&&flat(camps.dens.get(i).at(),at)<45)return false;return !nearBase(at);
    }
    void eventEnd(String event){eventSpawns.removeIf(s->s.event.equals(event));bait.remove(event);for(var a:new ArrayList<>(actors.values()))if(event.equals(a.event))remove(a.id);}
    static UUID baitId(String event){return UUID.nameUUIDFromBytes(("bait:"+event).getBytes(StandardCharsets.UTF_8));}
    void bait(String event,World.Vec at){if(at==null)bait.remove(event);else bait.put(event,at);}
    /** For the health page: what the creatures of the events are doing. */
    List<String> eventCreatures(){
        var out=new ArrayList<String>();
        for(var v:world.snapshot().entities()){var a=actors.get(v.id());if(a==null||a.event==null&&!a.boss)continue;if(out.size()==24)break;
            String at=a.target==null?"-":bait.keySet().stream().anyMatch(b->baitId(b).equals(a.target))?"heater":actors.containsKey(a.target.toString())?"ally":"player";
            out.add(a.species+" "+Math.round(v.x())+" "+Math.round(v.y())+" "+Math.round(v.z())+" hp "+Math.round(v.health())+" -> "+at+" "+v.navigation()+(a.weapon!=0?" gun "+a.weapon:""));}
        return out;
    }
    String eventOf(String id){var a=actors.get(id);return a==null?null:a.event;}
    /** Everything besides players that the creatures of the storm attack: id -> place. */
    Map<UUID,World.Vec> prey(Collection<World.View> views){
        var out=new HashMap<UUID,World.Vec>();for(var b:bait.entrySet())out.put(baitId(b.getKey()),b.getValue());
        for(var v:views){var a=actors.get(v.id());if(a!=null&&ally(a)&&v.health()>0&&!removing.containsKey(a.id))out.put(UUID.fromString(v.id()),new World.Vec(v.x(),v.y(),v.z()));}
        return out;
    }
    String baited(UUID id){for(String event:bait.keySet())if(baitId(event).equals(id))return event;return null;}
    /** Creatures the Frost Fighters may shoot at. */
    boolean stormMob(String id){var a=actors.get(id);return a!=null&&a.role==Role.MUTANT&&(a.event!=null||a.boss)&&!removing.containsKey(id);}
    private void eventSpawns(long now){
        for(var it=finishes.iterator();it.hasNext();){var f=it.next();if(!f.floor().isDone())continue;it.remove();World.Vec at=f.den().at();
            try{var found=f.floor().join().positions();if(!found.isEmpty())at=found.get(0);}catch(RuntimeException error){fail(error);}cleared.add(new Cleared(f.den(),at,f.kills()));}
        for(var it=eventSpawns.iterator();it.hasNext();){var s=it.next();
            if(s.query==null){if(now>=s.next&&maps.ready()&&eventSpawns.stream().noneMatch(o->o.query!=null)){double near=Math.max(0,s.min-6*s.tries);s.query=maps.ambientSpawns(s.at,1.6,near,Math.max(near+4,s.max-3*s.tries),0,ThreadLocalRandom.current().nextLong(),s.left);}continue;}
            if(!s.query.isDone())continue;
            try{var found=s.query.join();var authorization=found.authorization();int group=fighterGroups++,place=0;
                for(var at:found.positions()){if(nearBase(at)||s.tries<3&&Math.abs(at.y()-s.at.y())>5)continue;var a=s.species.equals(StormEvents.FROST)?spawnFighter(StormEvents.FROST,at,w->authorization.checkCurrent(),now):spawn(Role.MUTANT,-1,at,s.species,w->authorization.checkCurrent(),now);a.event=s.event;a.nextWander=now+jitter(.8,1.8);a.centre=s.at;a.stoodSince=now;a.group=group;a.place=place++;s.left--;}
                if(s.left<=0||++s.tries>=4)it.remove();
            }catch(RuntimeException error){fail(error);if(++s.tries>=8){it.remove();continue;}}finally{s.query=null;s.next=now+SECOND;}
        }
    }
    /** Animals of an event run at whoever is nearest: a player, a Frost Fighter, the heater. */
    private void eventMob(Actor a,World.View v,List<ZombieHorde.Target> players,double distance,Map<UUID,World.Vec> prey,long now){
        if(distance>160&&a.event.startsWith("storm:boss")){remove(a.id);return;} // the other events send theirs away themselves
        if(now<a.nextWander)return;a.nextWander=now+jitter(1.5,2.5);
        UUID best=null;double nearest=Double.MAX_VALUE,current=Double.MAX_VALUE;
        for(var p:players)if(!downed.test(p.character())&&!nearBase(p.position())){double d=dist(p.position(),v);if(p.character().equals(a.target))current=d;if(d<=60&&d<nearest){nearest=d;best=p.character();}}
        for(var p:prey.entrySet()){double d=dist(p.getValue(),v)*.9;if(p.getKey().equals(a.target))current=d;if(d<=60&&d<nearest){nearest=d;best=p.getKey();}}
        if(best==null){if(a.target!=null){a.target=null;var home=a.home;command(a.id,w->w.goal(a.id,home));}return;}
        if(dist(a.stood,v)>1.5||nearest<5){a.stood=new World.Vec(v.x(),v.y(),v.z());a.stoodSince=now;}
        else if(now-a.stoodSince>10*SECOND&&a.centre!=null){remove(a.id);eventSpawns.add(new EventSpawn(a.event,a.species,a.centre,8,16,1));return;} // no way from there: another one from elsewhere
        if(best.equals(a.target)||current<nearest*1.4)return;a.target=best;chase(a,best);
    }
    /** Location lookup; without it the maps of camps.json count as locations. */
    public synchronized void locations(java.util.function.BiFunction<Double,Double,String> lookup){locations=lookup;groupDens();}
    private void groupDens(){
        denAreas.clear();denZones.clear();awake.clear();nextRotation=0;
        for(int i=0;i<camps.dens.size();i++){var d=camps.dens.get(i);String zone=locations.apply(d.at().x(),d.at().z());if(zone==null)zone="map:"+d.area();denZones.add(zone);if(!d.post().equals(WorldCamps.STORM))denAreas.computeIfAbsent(d.kind()==WorldCamps.Kind.FIGHTER?zone+PEOPLE:zone,k->new ArrayList<>()).add(i);}
    }
    private static Settings parse(JsonObject root){
        var stalkers=root.getAsJsonObject("stalkers");var wild=root.getAsJsonObject("wild");var mutants=root.has("mutants")?root.getAsJsonObject("mutants"):null;
        if(mutants!=null){double share=mutants.get("share").getAsDouble();int pack=mutants.get("packMax").getAsInt();if(share<0||share>1||pack<1||pack>3)throw new IllegalArgumentException("mutants share 0..1, packMax 1..3");
            for(var s:mutants.getAsJsonArray("species"))if(szserver.client.MobVisuals.find(s.getAsString())==null)throw new IllegalArgumentException("unknown mutant species "+s.getAsString()+" (known: "+szserver.client.MobVisuals.keys()+")");}
        int[] armor=ints(stalkers.getAsJsonArray("armor")),weapons=ints(stalkers.getAsJsonArray("weapons"));
        boolean friendly=stalkers.has("enabled")&&stalkers.get("enabled").getAsBoolean(); // filler NPCs around a base, off by default
        var bases=new ArrayList<Base>();
        for(var e:root.getAsJsonArray("bases")){
            var b=e.getAsJsonObject();
            int count=b.has("count")?b.get("count").getAsInt():6;double radius=b.has("radius")?b.get("radius").getAsDouble():10;
            if(count<0||count>8)throw new IllegalArgumentException("base count 0..8: "+b.get("name"));
            if(radius<3||radius>40)throw new IllegalArgumentException("base radius 3..40: "+b.get("name"));
            bases.add(new Base(b.get("name").getAsString(),new World.Vec(b.get("x").getAsDouble(),b.get("y").getAsDouble(),b.get("z").getAsDouble()),friendly?count:0,radius,
                b.has("activateRadius")?b.get("activateRadius").getAsDouble():120,b.has("armor")?ints(b.getAsJsonArray("armor")):armor,b.has("weapons")?ints(b.getAsJsonArray("weapons")):weapons));
        }
        var traders=new ArrayList<TraderSpot>();
        if(root.has("traders"))for(var e:root.getAsJsonArray("traders")){
            var t=e.getAsJsonObject().deepCopy();if(gone(t))continue;refresh(t);String trader=t.get("trader").getAsString();if(!trader.matches("[a-z0-9_]{1,64}"))throw new IllegalArgumentException("trader id: "+trader);
            traders.add(new TraderSpot(t.has("name")?t.get("name").getAsString():"Торговец",trader,new World.Vec(t.get("x").getAsDouble(),t.get("y").getAsDouble(),t.get("z").getAsDouble()),
                t.has("preset")?t.get("preset").getAsString():"relaxed",t.has("armor")?t.get("armor").getAsInt():0,t.has("weapon")?t.get("weapon").getAsInt():0,clips(t,"pose"),t.has("yaw")?t.get("yaw").getAsFloat():null,face(t),clips(t,"idle"),t.has("look")?szserver.client.SuitLook.of(t.getAsJsonObject("look")):null));
        }
        if(traders.size()>256)throw new IllegalArgumentException("at most 256 traders");
        double spawnMin=wild.get("spawnMinDistance").getAsDouble(),spawnMax=wild.get("spawnMaxDistance").getAsDouble();
        if(!(spawnMin>=8&&spawnMax>spawnMin&&spawnMax<=48))throw new IllegalArgumentException("wild spawn distance: 8 <= min < max <= 48");
        int perPlayer=wild.get("perPlayer").getAsInt(),globalMax=wild.get("globalMax").getAsInt();
        if(perPlayer<0||perPlayer>12||globalMax<0||globalMax>96)throw new IllegalArgumentException("wild perPlayer 0..12, globalMax 0..96");
        return new Settings(root.get("enabled").getAsBoolean(),List.copyOf(bases),strings(stalkers.getAsJsonArray("presets")),armor,weapons,
            Math.round(stalkers.get("respawnSeconds").getAsDouble()*SECOND),wild.get("enabled").getAsBoolean(),perPlayer,globalMax,
            wild.get("safeRadius").getAsDouble(),wild.get("aggroRadius").getAsDouble(),wild.get("loseRadius").getAsDouble(),wild.get("despawnRadius").getAsDouble(),
            spawnMin,spawnMax,Math.round(wild.get("spawnIntervalSeconds").getAsDouble()*SECOND),Math.round(wild.get("killCooldownSeconds").getAsDouble()*SECOND),
            strings(wild.getAsJsonArray("presets")),
            mutants!=null&&mutants.get("enabled").getAsBoolean(),mutants==null?0:mutants.get("share").getAsDouble(),mutants==null?1:mutants.get("packMax").getAsInt(),
            mutants==null?List.of("dog"):strings(mutants.getAsJsonArray("species")),List.copyOf(traders));
    }
    private static int[] ints(JsonArray a){int[] r=new int[a.size()];for(int i=0;i<r.length;i++){r[i]=a.get(i).getAsInt();if(r[i]<0||r[i]>65535)throw new IllegalArgumentException("item id 0..65535");}return r;}
    private static List<String> strings(JsonArray a){var r=new ArrayList<String>();for(var e:a)r.add(e.getAsString());if(r.isEmpty())throw new IllegalArgumentException("preset list empty");return List.copyOf(r);}
    public String enable(boolean on){runtimeEnabled=on;return on?"Живой мир включён.":"Живой мир выключен (NPC уберутся).";}

    // tick
    public void tick(List<ZombieHorde.Target> present,long now){
        calls++;drain(now);observers.removeIf(o->now>=o.until());var players=present;
        if(!observers.isEmpty()){players=new ArrayList<>(present);for(var o:observers)players.add(new ZombieHorde.Target(o.id(),o.at(),1.6,true));}
        if(calls%10!=0)return;
        var snapshot=world.snapshot();
        if(!initialized){initialized=true;for(var v:snapshot.entities())if(owns(v.id())&&!actors.containsKey(v.id()))remove(v.id());}
        if(!validated){validated=true;try{var keys=new HashSet<String>();for(var p:NpcVisuals.profiles())keys.add(p.key());
            for(var k:settings.stalkerPresets())if(!keys.contains(k))throw new IllegalArgumentException("unknown stalker preset "+k);
            for(var k:settings.zombiePresets())if(!keys.contains(k))throw new IllegalArgumentException("unknown zombie preset "+k);
            for(var t:settings.traders())if(!keys.contains(t.preset()))throw new IllegalArgumentException("unknown trader preset "+t.preset());}
            catch(RuntimeException error){fail(error);runtimeEnabled=false;}}
        Map<String,World.View> views=new HashMap<>();for(var v:snapshot.entities())if(actors.containsKey(v.id()))views.put(v.id(),v);
        for(var a:new ArrayList<>(actors.values()))if(!views.containsKey(a.id)&&!spawning.containsKey(a.id)&&!removing.containsKey(a.id))actors.remove(a.id);
        boolean on=runtimeEnabled&&settings.enabled();
        holders.clear();heldPatrols=0;
        if(!on){for(var a:new ArrayList<>(actors.values()))remove(a.id);for(var st:baseStates)st.lastSeen=Long.MIN_VALUE;squads.clear();squadSpawns.clear();return;}
        var alive=players.stream().filter(ZombieHorde.Target::alive).toList();
        adminSpawns(now);eventSpawns(now);
        bases(players,views,now);
        traders(players,views,now);
        var targets=alive.stream().filter(ZombieHorde.Target::targetable).toList();
        dens(targets,views,now);
        patrols(targets,alive,views,now);
        fighters(alive,views,now);
        wild(targets,alive,views,now);
        playerStates.keySet().retainAll(players.stream().map(ZombieHorde.Target::character).collect(java.util.stream.Collectors.toSet()));
    }

    private void bases(List<ZombieHorde.Target> players,Map<String,World.View> views,long now){
        var list=settings.bases();
        for(int i=0;i<list.size();i++){
            Base b=list.get(i);BaseState st=baseStates.get(i);final int index=i;
            if(st.query!=null&&st.query.isDone()){
                try{var found=st.query.join();if(found.positions().isEmpty()){st.nextQuery=now+30*SECOND;lastError="no floor around base "+b.name();}else st.points=found.positions();}
                catch(RuntimeException error){fail(error);st.nextQuery=now+30*SECOND;}finally{st.query=null;}
            }
            boolean near=players.stream().anyMatch(p->flat(p.position(),b.center())<=b.activate());
            if(near)st.lastSeen=now;
            boolean keep=near||(st.lastSeen!=Long.MIN_VALUE&&now-st.lastSeen<60*SECOND);
            var mine=actors.values().stream().filter(a->a.role==Role.STALKER&&a.base==index).toList();
            if(!keep){for(var a:mine)remove(a.id);continue;}
            for(var a:mine){
                if(removing.containsKey(a.id)||spawning.containsKey(a.id))continue;var v=views.get(a.id);if(v==null)continue;
                if(v.health()<=0){stalkerDeaths++;st.respawnAt=now+settings.baseRespawn();bury(a.id);continue;}
                if(!a.equipped&&!equipping.containsKey(a.id))equip(a,b);
                if(now>=a.nextWander&&st.points.size()>1){
                    a.nextWander=now+jitter(20,60);
                    if(ThreadLocalRandom.current().nextDouble()<.45){var goal=st.points.get(ThreadLocalRandom.current().nextInt(st.points.size()));command(a.id,w->w.goal(a.id,goal));}
                }
            }
            if(st.points.isEmpty()){
                if(st.query==null&&now>=st.nextQuery&&maps.ready()){st.nextQuery=now+5*SECOND;st.query=maps.ambientSpawns(b.center(),1.6,1.5,b.radius(),1,ThreadLocalRandom.current().nextLong(),8);}
                continue;
            }
            long living=mine.stream().filter(a->!removing.containsKey(a.id)).count();
            if(living<Math.min(b.count(),st.points.size())&&now>=st.respawnAt&&spawning.size()<6){
                Set<String> used=new HashSet<>();for(var a:mine)used.add(key(a.home));
                World.Vec at=st.points.stream().filter(p->!used.contains(key(p))).findFirst().orElse(null);
                if(at!=null){String preset=pick(settings.stalkerPresets());spawn(Role.STALKER,index,at,preset,w->{},now);}
            }
        }
    }

    /** Traders stand at their spot while a player is within 100 m; killed ones return after 20 s. */
    private void traders(List<ZombieHorde.Target> players,Map<String,World.View> views,long now){
        var list=people;int own=list.size()-visitors.size();
        for(int i=0;i<list.size()&&i<traderStates.size();i++){
            TraderSpot t=list.get(i);TraderState st=traderStates.get(i);final int index=i;
            if(st.query!=null&&st.query.isDone()){
                try{var found=st.query.join().positions();st.floors=found.isEmpty()?List.of(t.at()):found;st.choice=0;}
                catch(RuntimeException error){fail(error);}finally{st.query=null;} // map still loading, asked again in 10 s
            }
            boolean here=i<own||visiting.test(i-own),near=here&&players.stream().anyMatch(p->flat(p.position(),t.at())<=100);if(near)st.lastSeen=now;
            boolean keep=near||(here&&st.lastSeen!=Long.MIN_VALUE&&now-st.lastSeen<60*SECOND);if(!keep&&!st.spawned)continue;
            var mine=actors.values().stream().filter(a->a.role==Role.TRADER&&a.trader==index).toList();
            if(!keep){for(var a:mine)remove(a.id);st.spawned=!mine.isEmpty();continue;}
            boolean present=false;
            for(var a:mine){
                if(removing.containsKey(a.id))continue;present=true;if(spawning.containsKey(a.id))continue;var v=views.get(a.id);if(v==null)continue;
                if(v.health()<=0){traderDeaths++;st.respawnAt=now+20*SECOND;bury(a.id);continue;}
                if(!a.equipped&&!equipping.containsKey(a.id))equipTrader(a,t);
                if(Math.hypot(v.x()-a.home.x(),v.z()-a.home.z())>1.5&&now>=a.nextWander){a.nextWander=now+5*SECOND;var home=a.home;command(a.id,w->w.goal(a.id,home));}
            }
            if(present||now<st.respawnAt||spawning.size()>=6)continue;
            if(t.pose()!=null&&st.floors.isEmpty()){if(!maps.ready())continue;st.floors=List.of(t.at());st.choice=0;} // seated: exactly the configured place
            if(st.choice>=st.floors.size()){if(st.query==null&&now>=st.nextQuery&&maps.ready()){st.nextQuery=now+10*SECOND;st.query=maps.standing(t.at());}continue;}
            var actor=spawn(Role.TRADER,-1,st.floors.get(st.choice),t.preset(),w->{},now,t.pose()!=null);actor.trader=index;actor.calm=true;st.spawned=true;
        }
    }
    private void equipTrader(Actor a,TraderSpot t){
        if(t.armor()<=0&&t.weapon()<=0){a.equipped=true;return;}if(System.nanoTime()<a.equipAfter)return;
        var request=new JsonObject();request.addProperty("entityId",a.id);
        var worn=new JsonArray();if(t.armor()>0)worn.add(t.armor());request.add("wornItemIds",worn);request.addProperty("heldItemId",Math.max(0,t.weapon()));if(t.look()!=null)request.add("look",t.look().json());
        equipping.put(a.id,commands.actorEquipment(request));
    }

    private void wild(List<ZombieHorde.Target> players,List<ZombieHorde.Target> nearby,Map<String,World.View> views,long now){
        for(var entry:playerStates.entrySet()){
            PlayerState ps=entry.getValue();if(ps.query==null||!ps.query.isDone())continue;
            try{
                var batch=ps.query.join();
                var player=players.stream().filter(p->p.character().equals(entry.getKey())).findFirst().orElse(null);
                if(player!=null&&flat(player.position(),batch.player())<6&&!safe(player.position()))for(var at:batch.positions()){
                    if(safe(at)||zombies()>=settings.globalMax())continue;
                    var authorization=batch.authorization();
                    if(ps.pack!=null)spawn(Role.MUTANT,-1,at,ps.pack,w->authorization.checkCurrent(),now);
                    else spawnZombie(at,w->authorization.checkCurrent(),now);
                }
            }catch(RuntimeException error){fail(error);}finally{ps.query=null;}
        }
        var others=prey(views.values());
        for(var a:new ArrayList<>(actors.values())){
            if((a.role!=Role.ZOMBIE&&a.role!=Role.MUTANT)||gunman(a)||removing.containsKey(a.id)||spawning.containsKey(a.id))continue;
            var v=views.get(a.id);if(v==null)continue;
            if(a.role==Role.ZOMBIE&&v.health()>0&&!a.equipped&&!equipping.containsKey(a.id))armZombie(a);
            if(v.health()<=0){if(a.role==Role.MUTANT)mutantDeaths++;else zombieDeaths++;denKill(a,now);var killer=closest(players,v);if(killer!=null)state(killer.character()).nextSpawn=Math.max(state(killer.character()).nextSpawn,now+settings.killCooldown());bury(a.id);continue;}
            var nearest=closest(players,v);double distance=nearest==null?Double.MAX_VALUE:dist(nearest.position(),v);
            if(a.event!=null){eventMob(a,v,players,distance,others,now);continue;}
            if(a.boss&&!a.called&&!a.species.equals("krovosos")&&v.health()<v.maximumHealth()*.5){a.called=true;eventSpawn(camps.dens.get(a.den).id(),a.species,new World.Vec(v.x(),v.y(),v.z()),6,14,3);}
            // Patrols leave together. Applying the wild spawn radius here prunes the outer
            // ranks one by one while the leader still has a valid route.
            if(a.squad==null){
                double limit=a.den>=0?Math.max(settings.despawn(),camps.activate+45):settings.despawn();
                if(distance>limit&&nearby.stream().noneMatch(p->p.teleporting()&&dist(p.position(),v)<=limit)){
                    remove(a.id);continue;
                }
            }
            if(a.target!=null){
                var target=players.stream().filter(p->p.character().equals(a.target)).findFirst().orElse(null);
                if(target==null||dist(target.position(),v)>(downed.test(a.target)?downedRange:a.shot?ANGRY_RADIUS:settings.lose())||safe(a,target.position())){a.target=null;a.shot=false;a.nextWander=now+jitter(4,10);var here=new World.Vec(v.x(),v.y(),v.z());command(a.id,w->w.goal(a.id,here));a.prowl=null;}
                else if(a.species.equals("krovosos"))prowl(a,v,target,now);
                continue;
            }
            if(nearest==null)continue;
            if(downed.test(nearest.character())){var prey=closest(players.stream().filter(p->!downed.test(p.character())||dist(p.position(),v)<=downedRange).toList(),v);if(prey!=null){nearest=prey;distance=dist(prey.position(),v);}else distance=Double.MAX_VALUE;}
            boolean provoked=a.shot&&distance<=ANGRY_RADIUS;
            if(!a.calm&&(distance<=settings.aggro()||provoked)&&!safe(a,nearest.position())){UUID target=nearest.character();a.target=target;chase(a,target);for(var other:mates(a))if(other.target==null){other.target=target;other.shot|=a.shot;chase(other,target);}continue;}
            if(!a.calm&&a.role==Role.ZOMBIE){ // the ones with guns have seen somebody
                UUID called=calledTo(a);var prey=called==null?null:players.stream().filter(p->p.character().equals(called)&&dist(p.position(),v)<=ANGRY_RADIUS&&!safe(a,p.position())).findFirst().orElse(null);
                if(prey!=null){a.target=called;a.shot=true;chase(a,called);continue;}
            }
            if(a.squad==null&&now>=a.nextWander){
                a.nextWander=now+(distance>120?jitter(20,60):jitter(8,20)); // less movement far from players
                var r=ThreadLocalRandom.current();
                var goal=new World.Vec(a.home.x()+r.nextDouble(-7,7),v.y(),a.home.z()+r.nextDouble(-7,7));command(a.id,w->w.stroll(a.id,goal));
            }
        }
        if(!maps.ready()||!settings.wild())return;
        for(var p:players){
            if(safe(p.position())||observing(p.character()))continue;
            PlayerState ps=state(p.character());if(ps.query!=null||now<ps.nextSpawn)continue;
            long near=actors.values().stream().filter(a->(a.role==Role.ZOMBIE||a.role==Role.MUTANT)&&!a.calm&&!removing.containsKey(a.id)).filter(a->{var v=views.get(a.id);return v==null||dist(p.position(),v)<=settings.despawn();}).count();
            int missing=(int)Math.min(settings.perPlayer()-near,settings.globalMax()-zombies());
            if(missing<=0)continue;
            ps.nextSpawn=now+Math.round(settings.spawnInterval()*ThreadLocalRandom.current().nextDouble(.6,1.4));
            ps.pack=settings.mutants()&&ThreadLocalRandom.current().nextDouble()<settings.mutantShare()?pick(settings.species()):null;
            int batch=ps.pack==null?Math.min(2,missing):Math.min(1+ThreadLocalRandom.current().nextInt(settings.packMax()),missing);
            ps.query=maps.ambientSpawns(p.position(),p.eyeHeight(),settings.spawnMin(),settings.spawnMax(),-1,ThreadLocalRandom.current().nextLong(),batch);
        }
    }

    /** A bloodsucker does not stay in front of the gun: after two bites, or when it is hurt, it runs off unseen and comes back from another side. */
    private static final class Prowl{int bites;double health;long hidden,next;World.Vec from;boolean open;java.util.concurrent.CompletableFuture<MapObstructionAccess.HordeSpawns> places;}
    private void prowl(Actor a,World.View v,ZombieHorde.Target target,long now){
        var p=a.prowl;if(p==null){p=a.prowl=new Prowl();p.health=v.health();}
        if(p.hidden!=0){
            boolean stuck=now-p.hidden>1_500_000_000L&&Math.hypot(v.x()-p.from.x(),v.z()-p.from.z())<1.5,arrived=v.goal()!=null&&Math.hypot(v.x()-v.goal().x(),v.z()-v.goal().z())<1.5;
            if(now-p.hidden<3500_000_000L&&!stuck&&!arrived)return;
            p.hidden=0;p.bites=0;p.health=v.health();p.next=now+(stuck?6:3)*SECOND;var prey=a.target;command(a.id,w->w.pursue(a.id,new World.Follow(prey,1.6)));return;
        }
        boolean hurt=p.health-v.health()>=v.maximumHealth()*.3;
        if(now<p.next||p.bites==0&&!hurt||!maps.ready())return;
        if(p.places==null){p.places=maps.ambientSpawns(target.position(),target.eyeHeight(),8,16,p.open?0:-1,ThreadLocalRandom.current().nextLong(),4);return;}
        if(p.bites<2&&!hurt||!p.places.isDone()||dist(target.position(),v)>7)return;
        List<World.Vec> found;try{found=p.places.join().positions();}catch(RuntimeException moved){found=List.of();}
        p.places=null;if(found.isEmpty()){p.open=!p.open;if(!p.open)p.next=now+3*SECOND;return;} // nothing to hide behind: any place
        p.open=false;var goal=found.stream().min(Comparator.comparingDouble(at->dist(at,v))).orElseThrow();
        p.from=new World.Vec(v.x(),v.y(),v.z());p.hidden=now;hides++;command(a.id,w->w.goal(a.id,goal));
    }
    private long hides;
    /** Metres they go after somebody who shot one of them. */
    private static final double ANGRY_RADIUS=100;
    /** Zombies sprint at their prey. */
    private void chase(Actor a,UUID target){var gait=a.role==Role.ZOMBIE?ActorLocomotion.Gait.SPRINT:null;command(a.id,w->w.pursue(a.id,new World.Follow(target,1.6),gait));}
    /** Enemy of the armed zombies in the same group. */
    private UUID calledTo(Actor a){
        if(a.group<0||fighters==null)return null;
        for(var o:actors.values())if(o.group==a.group&&o.role==Role.ZOMBIE&&gunman(o)){UUID t=fighters.target(o.id);if(t!=null)return t;}return null;
    }
    /** Groups in which a zombie without a gun runs after a player: the armed ones join in. */
    Map<Integer,UUID> calls(){
        var out=new HashMap<Integer,UUID>();for(var a:actors.values())if(a.role==Role.ZOMBIE&&a.group>=0&&a.target!=null&&!gunman(a))out.put(a.group,a.target);return out;
    }
    /** Mix of the patrols after an emission in the game's road_patrols.json: two without a gun, one machine gun, one assault rifle. */
    private Actor spawnZombie(World.Vec at,Consumer<World> authorization,long now){
        var a=spawn(Role.ZOMBIE,-1,at,pick(settings.zombiePresets()),authorization,now);
        if(fighters!=null&&fighters.gear(ZOMBIES)!=null)a.arms=switch(ThreadLocalRandom.current().nextInt(4)){case 0->Fighters.MACHINE_GUN;case 1->"rifle";default->"";};
        return a;
    }
    static final String ZOMBIES="zombies";
    private void armZombie(Actor a){
        var gear=fighters==null?null:fighters.gear(ZOMBIES);if(gear==null){a.equipped=true;return;}
        equip(a,fighters.suits(gear,a.arms,0,a.step),a.arms.isEmpty()?new int[0]:fighters.guns(gear,a.arms,0,a.step));
    }
    /** The others of the same den or patrol: one notices a player or is shot, all attack. */
    private List<Actor> mates(Actor a){
        if(a.role!=Role.ZOMBIE&&a.role!=Role.MUTANT||a.den<0&&a.squad==null)return List.of();
        return actors.values().stream().filter(o->o!=a&&o.den==a.den&&o.squad==a.squad&&!o.calm&&!gunman(o)&&!removing.containsKey(o.id)&&!spawning.containsKey(o.id)).toList();
    }
    private static final long LAST_AFTER=20*SECOND;
    /** The last one of a den, some time after the others fell: players lose sight of it. */
    List<String> lastOnes(){
        long now=System.nanoTime();var out=new ArrayList<String>();
        for(int i=0;i<denStates.size();i++){var st=denStates.get(i);if(!st.active||st.left!=1||st.total<2||st.lastKill==0||now-st.lastKill<LAST_AFTER)continue;
            int den=i;var alive=actors.values().stream().filter(a->a.den==den&&!removing.containsKey(a.id)&&!spawning.containsKey(a.id)).toList();if(alive.size()==1)out.add(alive.get(0).id);}
        return out;
    }
    /** Hit by a player. The map marker shows the fight: hits only, not animals that notice somebody. */
    void shot(String id){var a=actors.get(id);if(a==null)return;a.shot=true;
        for(var other:mates(a))other.shot=true;
        if(a.den>=0&&a.den<denStates.size())denStates.get(a.den).fightUntil=System.nanoTime()+15*SECOND;}
    void bit(String id){var a=actors.get(id);if(a!=null&&a.prowl!=null)a.prowl.bites++;}
    boolean hiding(String id){var a=actors.get(id);return a!=null&&a.prowl!=null&&a.prowl.hidden!=0;}
    /**
     * Health of a creature, 1 = 100 points: a boar has 120 in the swamps, 510 in the north and 680 in the Wild North. Seen in the live game (2026): a northern boar 425 to 570.
     * The other species are ours, in the order of mobScoreFactors of the game.
     */
    static double toughness(String species,int step){
        double kind=switch(species){case "tushkan"->.35;case "dog"->.7;case "flesh"->1.1;case "boar"->1.7;case "krovosos"->2;default->1;};
        return kind*STRONGER[step-1];
    }
    private static final double[] STRONGER={.7,1,1.5,2.1,3,3.5,4},HARDER={.75,.85,1,1.2,1.5,1.6,1.7};
    /** People have 100 points of health in the whole north (seen in the live game), their suits do the rest. Beginners' ground: less, the Wild North: more, its people have no better suits. */
    private static final double[] BODY={.6,.8,1,1,1,1.1,1.25};
    static double force(int step){return HARDER[step-1];}
    /** The dangerous mutant of a storm has the same health whatever it is. Our choice. */
    private static final double BOSS=8,BOSS_FORCE=1.5;
    double toughness(String id){var a=actors.get(id);return a==null?1:a.boss?BOSS*STRONGER[a.step-1]:a.role==Role.FIGHTER||a.role==Role.ZOMBIE?BODY[a.step-1]:a.role!=Role.MUTANT?1:toughness(a.species,a.step);}
    /** How hard it bites, 1 = the middle of the Zone. */
    double force(String id){var a=actors.get(id);return a==null?1:force(a.step)*(a.boss?BOSS_FORCE:1);}
    /** Mutants live among anomalies: how much of the damage they take. Our choice. */
    double anomalyDamage(String id){var a=actors.get(id);return a==null?1:a.role==Role.FIGHTER?.1:a.role!=Role.MUTANT&&a.role!=Role.ZOMBIE?1:a.species.equals("krovosos")?.03:a.role==Role.MUTANT?.08:.2;}

    // dens and patrols
    private void dens(List<ZombieHorde.Target> players,Map<String,World.View> views,long now){
        if(!camps.densEnabled)return;
        rotate(players,now);var inhabited=new HashSet<Integer>();for(var a:actors.values())if(a.den>=0)inhabited.add(a.den);
        for(int i=0;i<camps.dens.size();i++){
            var den=camps.dens.get(i);var st=denStates.get(i);final int index=i;
            if(!st.active&&st.query==null&&st.lastSeen==Long.MIN_VALUE)continue;
            if(!awake.contains(denZones.get(i))&&st.query==null&&!inhabited.contains(i)){st.lastSeen=Long.MIN_VALUE;st.heldSince=0;continue;}
            double closest=players.stream().filter(p->Math.abs(p.position().y()-den.at().y())<=Math.max(40,flat(p.position(),den.at())*.4)).mapToDouble(p->flat(p.position(),den.at())).min().orElse(1e9);boolean near=closest<=camps.activate;
            boolean held=closest>PLAYER_CHUNKS&&(inhabited.contains(i)||st.query!=null||near&&st.active&&now>=st.clearedUntil);
            if(held){holders.put(szserver.world.ResidentChunkSubscriptions.distant("den:"+den.id()),den.at());if(st.heldSince==0)st.heldSince=now;}else st.heldSince=0;
            if(near)st.lastSeen=now;else if(st.lastSeen==Long.MIN_VALUE)continue;
            var mine=actors.values().stream().filter(a->a.den==index&&!removing.containsKey(a.id)).toList();
            if(den.kind()==WorldCamps.Kind.STALKER){
                boolean leave=!near&&now-st.lastSeen>=60*SECOND;
                for(var a:mine){if(spawning.containsKey(a.id))continue;var v=views.get(a.id);if(v==null)continue;if(v.health()<=0){bury(a.id);continue;}if(leave){remove(a.id);continue;}
                    if(!a.equipped&&!equipping.containsKey(a.id))equip(a,settings.armor(),settings.weapons());
                    if(now>=a.nextWander){a.nextWander=now+jitter(20,60);var r=ThreadLocalRandom.current();var goal=new World.Vec(a.home.x()+r.nextDouble(-4,4),a.home.y(),a.home.z()+r.nextDouble(-4,4));command(a.id,w->w.stroll(a.id,goal));}}
                if(leave&&st.query==null){st.lastSeen=Long.MIN_VALUE;continue;}
            }else if(!near&&mine.isEmpty()&&st.query==null){st.lastSeen=Long.MIN_VALUE;continue;}
            if(st.query!=null){
                if(!st.query.isDone())continue;
                try{var found=st.query.join();
                    if(found.positions().isEmpty()){densNoFloor++;st.nextQuery=now+300*SECOND;}
                    else if(near){densActivated++;int killed=st.total-st.left;st.left=Math.min(st.left,found.positions().size());st.total=st.left+Math.max(0,killed);var authorization=found.authorization();
                        int place=0;for(var at:found.positions()){var a=spawnKind(den.kind(),den.species(),at,w->authorization.checkCurrent(),now);a.den=index;a.group=index;a.place=place++;if(den.post().equals(WorldCamps.STORM))a.boss=a.role==Role.MUTANT;else a.post=den.post();}}
                }catch(RuntimeException error){fail(error);st.nextQuery=now+15*SECOND;}finally{st.query=null;}
                continue;
            }
            if(!st.active||!near||!mine.isEmpty()||now<st.clearedUntil||now<st.nextQuery||!maps.ready()||nearBase(den.at()))continue;
            if(held&&now-st.heldSince<4*SECOND)continue; // wait for the ground around a far den to load
            if(st.left<=0)st.left=ThreadLocalRandom.current().nextInt(den.min(),den.max()+1);
            if(denStates.stream().anyMatch(other->other.query!=null)||denActors()+st.left>camps.maxActors+(den.post().equals(WorldCamps.STORM)?24:0)||spawning.size()>=8)continue; // one at a time: a pending query is not in the actor count yet
            st.nextQuery=now+15*SECOND;st.query=maps.ambientSpawns(den.at(),1.6,0,9,0,ThreadLocalRandom.current().nextLong(),st.left);
        }
    }
    /** Keeps each location with players at its quota: cleared dens are replaced after the respawn delay, others after rotateMinutes. */
    private void rotate(List<ZombieHorde.Target> players,long now){
        if(now<nextRotation)return;nextRotation=now+5*SECOND;var random=ThreadLocalRandom.current();pin(players,now);
        awake.clear();for(var p:players){String here=locations.apply(p.position().x(),p.position().z());if(here!=null)awake.add(here);}
        for(int i=0;i<camps.dens.size();i++){var at=camps.dens.get(i).at();if(!awake.contains(denZones.get(i))&&players.stream().anyMatch(p->flat(p.position(),at)<=camps.activate))awake.add(denZones.get(i));} // neighbouring location in sight
        for(var zone:denAreas.entrySet()){
            boolean people=zone.getKey().endsWith(PEOPLE);if(!awake.contains(people?zone.getKey().substring(0,zone.getKey().length()-PEOPLE.length()):zone.getKey()))continue;var area=zone.getValue();
            int quota=camps.quota(area.size(),people);boolean waking=area.stream().noneMatch(i->denStates.get(i).active); // location just woke up: dens may start close to players
            for(int i:area){var st=denStates.get(i);
                if(camps.dens.get(i).always()||quota==area.size()&&!people){st.active=true;continue;}
                if(!st.active||inUse(i,players)||st.clearedUntil==0&&pinned.containsValue(i))continue;
                if(st.clearedUntil!=0?now>=st.clearedUntil:now-st.since>=camps.rotateMinutes*60*SECOND){st.active=false;st.left=0;st.total=0;st.clearedUntil=0;densRotated++;}
            }
            for(long active=area.stream().filter(i->denStates.get(i).active).count();active<quota;active++){
                int next=WorldCamps.pick(camps.dens,area,i->denStates.get(i).active,i->!nearBase(camps.dens.get(i).at())&&!taken.test(camps.dens.get(i).at())&&(people?wantedCamp(i,players):!besideCamp(i))&&(waking?players.stream().noneMatch(p->flat(p.position(),camps.dens.get(i).at())<=60):!inUse(i,players)),random);if(next<0)break;
                var st=denStates.get(next);st.active=true;st.clearedUntil=0;st.left=0;st.since=now-Math.round(random.nextDouble(.5)*camps.rotateMinutes*60*SECOND);
            }
        }
    }
    /** A camp of people needs an enemy among the players nearby and a free place. */
    private boolean wantedCamp(int den,List<ZombieHorde.Target> players){
        var d=camps.dens.get(den);if(players.stream().noneMatch(p->enemy.test(d.species(),p.character())))return false;
        for(int i=0;i<camps.dens.size();i++)if(i!=den&&denStates.get(i).active&&flat(camps.dens.get(i).at(),d.at())<45)return false;return true;
    }
    private boolean besideCamp(int den){
        var at=camps.dens.get(den).at();for(int i=0;i<camps.dens.size();i++)if(denStates.get(i).active&&camps.dens.get(i).kind()==WorldCamps.Kind.FIGHTER&&flat(camps.dens.get(i).at(),at)<45)return true;return false;
    }
    /** (faction, player) */
    java.util.function.BiPredicate<String,UUID> enemy=(faction,player)->true;Fighters fighters,allies;private static final String PEOPLE="|people";
    /** A den in use is not swapped. */
    private boolean inUse(int den,List<ZombieHorde.Target> players){return denStates.get(den).query!=null||actors.values().stream().anyMatch(a->a.den==den)||players.stream().anyMatch(p->flat(p.position(),camps.dens.get(den).at())<=(denStates.get(den).clearedUntil!=0?Math.min(100,camps.activate+25):camps.activate+25));}
    /** Radius in which the event panel counts for a player, in blocks. */
    double denRadius(){return Math.min(75,camps.activate);}
    /** Active dens for the map and the event panel. */
    List<WorldEvents.Site> sites(){
        var out=new ArrayList<WorldEvents.Site>();if(!camps.densEnabled)return out;
        for(int i=0;i<camps.dens.size();i++){var st=denStates.get(i);if(!st.active||st.clearedUntil!=0||!awake.contains(denZones.get(i))&&!pinned.containsValue(i))continue;var d=camps.dens.get(i);
            out.add(new WorldEvents.Site(d.id(),d.at().x(),d.at().y(),d.at().z(),WorldCamps.type(d),d.kind()!=WorldCamps.Kind.STALKER,Math.max(0,st.total-st.left),st.total,st.fightUntil!=0&&System.nanoTime()-st.fightUntil<0));}
        return out;
    }
    /** Dens whose last inhabitant just died, for the reward chest. */
    /** floor = where the last creature of the den had appeared. */
    record Cleared(WorldCamps.Den den,World.Vec floor,int kills){}
    final ArrayDeque<Cleared> cleared=new ArrayDeque<>();
    /** Contract key -> dens that satisfy it; one of them stays active until cleared. */
    private Map<String,java.util.function.Predicate<WorldCamps.Den>> wanted=Map.of();private final Map<String,Integer> pinned=new HashMap<>();
    void wanted(Map<String,java.util.function.Predicate<WorldCamps.Den>> contracts){wanted=Map.copyOf(contracts);pinned.keySet().retainAll(wanted.keySet());}
    World.Vec wantedAt(String key){Integer den=pinned.get(key);return den==null||den>=camps.dens.size()?null:camps.dens.get(den).at();}
    private void pin(List<ZombieHorde.Target> players,long now){
        for(var need:wanted.entrySet()){
            Integer held=pinned.get(need.getKey());if(held!=null&&denStates.get(held).active&&denStates.get(held).clearedUntil==0)continue;
            pinned.remove(need.getKey());var running=new ArrayList<Integer>();var idle=new ArrayList<Integer>();
            for(int i=0;i<camps.dens.size();i++){var den=camps.dens.get(i);if(!need.getValue().test(den)||nearBase(den.at())||taken.test(den.at())||den.post().equals(WorldCamps.STORM))continue;var st=denStates.get(i);if(st.active&&st.clearedUntil==0)running.add(i);else if(!st.active&&!inUse(i,players))idle.add(i);}
            var pool=running.isEmpty()?idle:running;if(pool.isEmpty())continue;if(!players.isEmpty())pool.sort(Comparator.comparingDouble(i->players.stream().mapToDouble(p->Math.hypot(p.position().x()-camps.dens.get(i).at().x(),p.position().z()-camps.dens.get(i).at().z())).min().orElse(0)));
            int den=pool.get(ThreadLocalRandom.current().nextInt(Math.min(4,pool.size())));var st=denStates.get(den); // one of the nearest
            if(!st.active){st.active=true;st.clearedUntil=0;st.left=0;st.since=now;}pinned.put(need.getKey(),den);
        }
    }
    private void denKill(Actor a,long now){
        if(a.den<0||a.den>=denStates.size())return;var st=denStates.get(a.den);st.lastKill=now;
        if(st.left>0&&--st.left==0){densCleared++;if(cleared.size()<camps.maxActors)cleared.add(new Cleared(camps.dens.get(a.den),a.home,st.total));st.total=0;st.clearedUntil=now+Math.round(camps.respawnMinutes*60*ThreadLocalRandom.current().nextDouble(.8,1.2)*SECOND);}
    }
    private void patrols(List<ZombieHorde.Target> players,List<ZombieHorde.Target> nearby,Map<String,World.View> views,long now){
        for(var it=squads.iterator();it.hasNext();){
            var squad=it.next();var mine=actors.values().stream().filter(a->a.squad==squad&&!removing.containsKey(a.id)).toList();
            if(mine.isEmpty()){it.remove();continue;}
            if(nearby.isEmpty()||!patrolWindow.allows(squad.patrol,now)){
                for(var a:mine)remove(a.id);
                it.remove();continue;
            }
            World.View leader=null;boolean waiting=false,fighting=false;var goal=squad.road.nodes().get(squad.node);var alive=new ArrayList<World.View>();
            for(var a:mine){if(spawning.containsKey(a.id)){waiting=true;continue;}var v=views.get(a.id);if(v==null){waiting=true;continue;}
                if(a.role==Role.STALKER){if(v.health()<=0){bury(a.id);continue;}if(!a.equipped&&!equipping.containsKey(a.id))equip(a,squad.patrol.armor(),squad.patrol.weapons());}
                if(v.health()<=0)continue;if(engaged(a)||gunman(a)&&fighters!=null&&fighters.busy(a.id))fighting=true;alive.add(v);if(leader==null||away(v,goal)<away(leader,goal))leader=v;}
            if(leader==null||waiting)continue;
            final var head=leader;
            squad.where=squad.patrol.id()+" #"+squad.node+(fighting?" fight":"")+alive.stream().map(v->" "+Math.round(v.x())+"/"+Math.round(v.y())+"/"+Math.round(v.z())).collect(java.util.stream.Collectors.joining());
            double distance=nearby.stream().mapToDouble(p->dist(p.position(),head)).min().orElse(Double.MAX_VALUE);
            if(distance>PATROL_RADIUS){for(var a:mine)remove(a.id);it.remove();continue;}
            if(distance>PLAYER_CHUNKS){holders.put(squad.observer(),new World.Vec(head.x(),head.y(),head.z()));heldPatrols++;}
            if(fighting){squad.moved=now;squad.deadline=now+3*SECOND;continue;} // the others wait too
            boolean arrived=away(head,goal)<=3.5;
            if(!arrived&&now<squad.deadline)continue;
            // The first ones wait once for a man who falls behind; who got lost out of everybody's sight is dropped.
            var front=new World.Vec(head.x(),head.y(),head.z());var behind=alive.stream().filter(v->away(v,front)>TOGETHER).toList();
            squad.late.removeIf(id->behind.stream().noneMatch(v->v.id().equals(id)));
            if(behind.stream().anyMatch(v->!squad.late.contains(v.id()))){if(squad.gathering==0)squad.gathering=now;if(now-squad.gathering<10*SECOND)continue;}
            for(var v:behind){squad.late.add(v.id());if(away(v,front)>35&&players.stream().allMatch(q->dist(q.position(),v)>60))remove(v.id());}
            squad.gathering=0;
            if(squad.deadline!=0){if(arrived){patrolLegs++;squad.moved=now;}else patrolLegTimeouts++;}
            if(squad.moved!=0&&now-squad.moved>90*SECOND){for(var a:mine)remove(a.id);it.remove();continue;} // stuck: let another squad start elsewhere
            if(squad.moved==0)squad.moved=now;
            if(squad.way.isEmpty()&&squad.left<=0&&distance>ROAD_REACH){for(var a:mine)remove(a.id);it.remove();continue;} // passed him, end of the patrol
            int next=!squad.way.isEmpty()?squad.way.poll():WorldCamps.advance(squad.road,squad.previous,squad.node,ThreadLocalRandom.current());if(next<0)continue;
            if(squad.way.isEmpty())squad.left-=flat(squad.road.nodes().get(squad.node),squad.road.nodes().get(next));
            squad.previous=squad.node;squad.node=next;squad.deadline=now+20*SECOND;var to=squad.road.nodes().get(next);int slot=0;
            for(var a:mine){double side=((slot+1)/2)*1.3*(slot%2==0?1:-1);slot++;
                double dx=to.x()-goal.x(),dz=to.z()-goal.z(),length=Math.max(.01,Math.hypot(dx,dz));var at=new World.Vec(to.x()-dz/length*side,to.y(),to.z()+dx/length*side);command(a.id,w->w.approach(a.id,at,a.role==Role.FIGHTER?ActorLocomotion.Gait.WALK:null));}
        }
        for(var it=squadSpawns.iterator();it.hasNext();){
            var request=it.next();var squad=request.squad();var origin=squad.road.nodes().get(squad.node);
            if(!patrolWindow.allows(squad.patrol,now)||players.stream().noneMatch(p->flat(p.position(),origin)<=PATROL_RADIUS)){
                it.remove();continue;
            }
            holders.put(squad.observer(),origin);heldPatrols++;
            if(request.query==null){if(now-request.since>=4*SECOND&&maps.ready())request.query=maps.standing(origin,3.6,1.2);continue;}
            if(!request.query.isDone())continue;
            it.remove();
            try{var found=request.query.join();var places=together(found.positions(),origin,request.requested);if(places.size()<Math.min(2,request.requested)||squadActors()+places.size()>camps.maxPatrolActors)continue;
                var authorization=found.authorization();
                int group=fighterGroups++,place=0;for(var at:places){var a=spawnKind(squad.patrol.kind(),squad.patrol.faction(),at,w->authorization.checkCurrent(),now);a.squad=squad;a.group=group;a.place=place++;if(a.role==Role.FIGHTER)a.post=squad.patrol.posts().get(ThreadLocalRandom.current().nextInt(squad.patrol.posts().size()));else a.title=squad.patrol.name();}
                squads.add(squad);patrolsSpawned++;
            }catch(RuntimeException error){fail(error);}}
        if(!camps.patrolsEnabled||!maps.ready()||players.isEmpty())return;
        for(var patrol:camps.patrols){
            if(!patrolWindow.allows(patrol,now))continue;
            if(!camps.friendlyPatrols&&patrol.kind()==WorldCamps.Kind.STALKER)continue;
            for(var p:players){
                String key=patrol.id()+":"+p.character();if(now<patrolNext.getOrDefault(key,0L)||patrol.kind()==WorldCamps.Kind.FIGHTER&&!enemy.test(patrol.faction(),p.character()))continue;
                Object party=this.party.apply(p.character());int his=0,theirs=0;
                for(var q:java.util.stream.Stream.concat(squads.stream(),squadSpawns.stream().map(SquadSpawn::squad)).filter(q->q.patrol==patrol).toList()){if(q.target.equals(p.character()))his++;if(q.party.equals(party))theirs++;}
                if(his>=patrol.perPlayer()||theirs>=patrol.perParty())continue;
                var squad=squad(patrol,p,players,party);if(squad==null)continue;
                int size=ThreadLocalRandom.current().nextInt(patrol.min(),patrol.max()+1);if(squadActors()+squadSpawns.stream().mapToInt(SquadSpawn::requested).sum()+size>camps.maxPatrolActors)continue;
                patrolNext.put(key,now+jitter(patrol.interval()[0],patrol.interval()[1]+.1));squadSpawns.add(new SquadSpawn(squad,size,now));
            }
        }
    }
    /** A patrol starts out of sight on a road that passes this player, and comes along it. */
    private Squad squad(WorldCamps.Patrol patrol,ZombieHorde.Target player,List<ZombieHorde.Target> players,Object party){
        double from=patrolDistance(patrol.afterEmission());var spots=new ArrayList<Squad>();var random=ThreadLocalRandom.current();
        for(String name:patrol.roads()){
            var road=camps.roads.get(name);int passes=WorldCamps.nearest(road,player.position(),ROAD_REACH);if(passes<0)continue;int[] towards=WorldCamps.towards(road,passes);
            for(int i=0;i<towards.length;i++){var node=road.nodes().get(i);double closest=Double.MAX_VALUE;if(towards[i]<0||flat(player.position(),node)>from+PATROL_BAND||nearBase(node))continue;
                for(var p:players)closest=Math.min(closest,flat(p.position(),node));if(closest<from)continue;
                var way=WorldCamps.way(towards,i);if(way.size()<=45)spots.add(new Squad(patrol,road,i,way,player.character(),party,random.nextDouble(patrol.walk()[0],patrol.walk()[1]+.1),0));}
        }
        if(spots.isEmpty())return null;var s=spots.get(random.nextInt(spots.size()));return new Squad(patrol,s.road,s.node,List.copyOf(s.way),s.target,party,s.left,++squadNumbers);
    }
    /** The nearest places on the level of the road. */
    static List<World.Vec> together(List<World.Vec> floor,World.Vec origin,int count){
        return floor.stream().filter(at->Math.abs(at.y()-origin.y())<=2).limit(count).toList();
    }
    private static double away(World.View from,World.Vec to){return Math.hypot(from.x()-to.x(),from.z()-to.z());}
    /** Zombie patrols walk for ten minutes after an emission. */
    public void emission(boolean active,long now){patrolWindow.update(active,now);}
    private Actor spawnKind(WorldCamps.Kind kind,String species,World.Vec at,Consumer<World> authorization,long now){
        return switch(kind){case MUTANT->spawn(Role.MUTANT,-1,at,species,authorization,now);case ZOMBIE->spawnZombie(at,authorization,now);case STALKER->spawn(Role.STALKER,-1,at,pick(settings.stalkerPresets()),authorization,now);case FIGHTER->spawnFighter(species,at,authorization,now);};
    }
    private long denActors(){return actors.values().stream().filter(a->a.den>=0&&!removing.containsKey(a.id)).count();}
    private long squadActors(){return actors.values().stream().filter(a->a.squad!=null&&!removing.containsKey(a.id)).count();}
    boolean nearBase(World.Vec p){for(var b:settings.bases())if(flat(p,b.center())<=60)return true;return false;}
    /** Observers keep chunks loaded like players; actors cannot plan a path without chunks. */
    public void observers(Map<UUID,World.Vec> targets){for(var o:observers)targets.put(o.id(),o.at());for(var h:holders.entrySet())if(targets.size()<120)targets.put(h.getKey(),h.getValue());}
    private boolean observing(UUID id){return observers.stream().anyMatch(o->o.id().equals(id));}
    /** Admin: a virtual observer activates dens and patrols around a point for a while. */
    public void observe(World.Vec at,int seconds,long now){if(observers.size()>=8)throw new IllegalArgumentException("observer_limit");observers.add(new Observer(UUID.randomUUID(),at,now+Math.min(300,Math.max(1,seconds))*SECOND));}
    /** Admin: counts dens with a standable floor, using the spawn query. */
    public CompletableFuture<Map<String,Object>> checkDens(){
        var list=List.copyOf(camps.dens);var bad=Collections.synchronizedList(new ArrayList<String>());var ok=new AtomicLong();var lanes=new ArrayList<CompletableFuture<Void>>();
        java.util.function.Function<String,Map<String,Object>> view=state->Map.of("state",state,"dens",list.size(),"ok",ok.get(),"bad",List.copyOf(bad));denCheck=view.apply("running");
        for(int lane=0;lane<4;lane++){
            CompletableFuture<Void> chain=CompletableFuture.completedFuture(null);
            for(int i=lane;i<list.size();i+=4){var den=list.get(i);chain=chain.thenCompose(x->maps.ambientSpawns(den.at(),1.6,0,9,0,1,den.min())).handle((found,error)->{
                if(error==null&&!found.positions().isEmpty())ok.incrementAndGet();else bad.add(den.id()+(error==null?"":" "+error));denCheck=view.apply("running");return null;});}
            lanes.add(chain);
        }
        return CompletableFuture.allOf(lanes.toArray(CompletableFuture[]::new)).thenApply(x->denCheck=view.apply("done"));
    }
    /** Checks the floor under every trader, service NPC and event visitor (admin POST /camps/check). */
    public CompletableFuture<Map<String,Object>> checkTraders(){
        var list=people;var rows=new Object[list.size()];var done=new AtomicLong();var lanes=new ArrayList<CompletableFuture<Void>>();
        var present=new HashMap<Integer,World.Vec>();for(var a:actors.values())if(a.role==Role.TRADER)present.put(a.trader,a.home);
        traderCheck=Map.of("state","running","traders",list.size());
        for(int lane=0;lane<4;lane++){
            CompletableFuture<Void> chain=CompletableFuture.completedFuture(null);
            for(int i=lane;i<list.size();i+=4){int index=i;var t=list.get(i);chain=chain.thenCompose(x->maps.standing(t.at())).handle((found,error)->{
                var row=new LinkedHashMap<String,Object>();row.put("name",t.name());row.put("trader",t.trader());row.put("at",t.at());
                if(error!=null)row.put("error",String.valueOf(error));else{row.put("places",found.positions().size());if(!found.positions().isEmpty())row.put("floor",found.positions().get(0));}
                if(present.containsKey(index))row.put("stands",present.get(index));rows[index]=row;done.incrementAndGet();return null;});}
            lanes.add(chain);
        }
        return CompletableFuture.allOf(lanes.toArray(CompletableFuture[]::new)).thenApply(x->traderCheck=Map.of("state","done","traders",Arrays.asList(rows)));
    }
    List<Map<String,Object>> activeDens(){
        var out=new ArrayList<Map<String,Object>>();for(int i=0;i<camps.dens.size();i++)if(denStates.get(i).active){var d=camps.dens.get(i);out.add(Map.of("name",d.name(),"kind",d.kind(),"x",d.at().x(),"y",d.at().y(),"z",d.at().z(),"left",denStates.get(i).left,"cleared",denStates.get(i).clearedUntil==0?0L:Math.max(0,(denStates.get(i).clearedUntil-System.nanoTime())/SECOND)));}
        return out;
    }
    List<Map<String,Object>> activePatrols(){
        var out=new ArrayList<Map<String,Object>>();int number=0;
        for(var q:squads){var at=q.road.nodes().get(q.node);out.add(Map.of("id",++number,"name",q.patrol.name(),"roads",String.join(", ",q.patrol.roads()),"x",at.x(),"y",at.y(),"z",at.z(),"alive",actors.values().stream().filter(a->a.squad==q&&!removing.containsKey(a.id)).count(),"route",q.road.nodes().stream().map(n->List.of(n.x(),n.z())).toList()));}
        return out;
    }
    /** Lines of /camps: nearest dens with state, then patrols. */
    public List<String> nearestCamps(double x,double z,long now){
        var order=new ArrayList<Integer>();for(int i=0;i<camps.dens.size();i++)if(denStates.get(i).active)order.add(i);order.sort(Comparator.comparingDouble(i->Math.hypot(camps.dens.get(i).at().x()-x,camps.dens.get(i).at().z()-z)));
        var out=new ArrayList<String>();
        for(int i:order.subList(0,Math.min(6,order.size()))){var d=camps.dens.get(i);var st=denStates.get(i);
            out.add(d.name()+" — "+Math.round(Math.hypot(d.at().x()-x,d.at().z()-z))+" м"+(now<st.clearedUntil?", зачищено ещё "+(st.clearedUntil-now)/SECOND/60+" мин":"")+"   /tp "+Math.round(d.at().x())+" "+Math.round(d.at().y()+1)+" "+Math.round(d.at().z()));}
        for(var q:squads){var at=q.road.nodes().get(q.node);out.add(q.patrol.name()+" (патруль) — "+Math.round(Math.hypot(at.x()-x,at.z()-z))+" м");}
        return out;
    }

    // actions
    /** Locations where a snowstorm covers the mutants with ice. */
    volatile java.util.function.Predicate<String> frost=location->false;
    private Actor spawn(Role role,int base,World.Vec at,String preset,Consumer<World> authorization,long now){return spawn(role,base,at,preset,authorization,now,false);}
    private Actor spawn(Role role,int base,World.Vec at,String preset,Consumer<World> authorization,long now,boolean placed){return spawn(role,base,at,preset,null,authorization,now,placed);}
    private Actor spawn(Role role,int base,World.Vec at,String preset,String look,Consumer<World> authorization,long now,boolean placed){
        UUID raw=role==Role.MUTANT?szserver.client.MobVisuals.identity(preset,look!=null?look:frost.test(place.apply(at))?"frost":szserver.client.MobVisuals.look(preset,place.apply(at))):NpcVisuals.identity(preset);
        String id=new UUID(raw.getMostSignificantBits(),(MARK<<32)|(ThreadLocalRandom.current().nextLong()&0xffffffffL)).toString();
        var actor=new Actor(id,role,base,at,now+jitter(5,25));if(role==Role.MUTANT)actor.species=preset;actor.step=WorldLoot.step(place.apply(at));actors.put(id,actor);
        spawning.put(id,placed?commands.spawnPlacedActor(id,at):commands.spawnTransientActor(id,at,authorization,w->{}));return actor;
    }
    /** Admin test spawn (/mob). calm = never attacks. */
    public String spawnMob(String species,ZombieHorde.Target player,boolean calm,String look){
        if(szserver.client.MobVisuals.find(species)==null)throw new IllegalArgumentException("Неизвестный мутант. Доступны: "+szserver.client.MobVisuals.keys());
        if(!maps.ready())throw new IllegalArgumentException("Карта ещё не готова, повторите.");
        if(adminSpawns.size()>=4)throw new IllegalArgumentException("Подождите, предыдущие мутанты ещё появляются.");
        adminSpawns.add(new AdminSpawn(species,calm,look,maps.ambientSpawns(player.position(),player.eyeHeight(),3,7,1,ThreadLocalRandom.current().nextLong(),1)));
        return "Мутант «"+species+"» появится рядом"+(calm?" (мирный).":".");
    }
    private void adminSpawns(long now){
        for(var it=adminSpawns.iterator();it.hasNext();){var request=it.next();if(!request.query().isDone())continue;it.remove();
            try{var found=request.query().join();if(found.positions().isEmpty()){lastError="no floor for /mob near player";continue;}
                var authorization=found.authorization();var actor=spawn(Role.MUTANT,-1,found.positions().get(0),request.species(),request.look(),w->authorization.checkCurrent(),now,false);actor.calm=request.calm();}
            catch(RuntimeException error){fail(error);}}
    }
    // hostile people
    private Actor spawnFighter(String faction,World.Vec at,Consumer<World> authorization,long now){
        if(faction.equals(ZOMBIES))return spawnZombie(at,authorization,now);
        var a=spawn(Role.FIGHTER,-1,at,"human",authorization,now);a.species=faction;var gear=fighters==null?null:fighters.gear(faction);a.title=gear==null?"Стрелок":gear.title();return a;
    }
    private record FighterSpawn(String faction,boolean calm,CompletableFuture<MapObstructionAccess.HordeSpawns> query){}
    private final List<FighterSpawn> fighterSpawns=new ArrayList<>();private int fighterGroups=1_000_000;
    /** Admin test spawn (/fighter). */
    String spawnFighters(String faction,ZombieHorde.Target player,int count,double distance,boolean calm){
        if(fighters==null||fighters.gear(faction)==null)throw new IllegalArgumentException("Фракции: "+(fighters==null?"-":String.join(", ",fighters.factions())));
        if(!maps.ready())throw new IllegalArgumentException("Карта ещё не готова, повторите.");if(fighterSpawns.size()>=4)throw new IllegalArgumentException("Подождите, предыдущие ещё появляются.");
        fighterSpawns.add(new FighterSpawn(faction,calm,maps.ambientSpawns(player.position(),player.eyeHeight(),Math.max(2,distance-5),distance+5,1,ThreadLocalRandom.current().nextLong(),count)));
        return "Стрелки ("+fighters.gear(faction).title()+") появятся рядом"+(calm?" (мирные).":".");
    }
    private void fighters(List<ZombieHorde.Target> players,Map<String,World.View> views,long now){
        for(var it=fighterSpawns.iterator();it.hasNext();){var request=it.next();if(!request.query().isDone())continue;it.remove();
            try{var found=request.query().join();if(found.positions().isEmpty()){lastError="no floor for /fighter near player";continue;}
                int group=fighterGroups++,place=0;var authorization=found.authorization();
                for(var at:found.positions()){var a=spawnFighter(request.faction(),at,w->authorization.checkCurrent(),now);a.calm=request.calm();a.group=group;a.place=place++;}}
            catch(RuntimeException error){fail(error);}}
        for(var a:new ArrayList<>(actors.values())){
            if(!gunman(a)||removing.containsKey(a.id)||spawning.containsKey(a.id))continue;var v=views.get(a.id);if(v==null)continue;boolean zombie=a.role==Role.ZOMBIE;
            if(v.health()<=0){if(zombie)zombieDeaths++;else fighterDeaths++;denKill(a,now);bury(a.id);continue;}
            double nearest=players.stream().mapToDouble(p->dist(p.position(),v)).min().orElse(Double.MAX_VALUE);
            if(a.squad==null&&nearest>Math.max(settings.despawn(),camps.activate+45)){remove(a.id);continue;}
            if(zombie){if(!a.equipped&&!equipping.containsKey(a.id))armZombie(a);}
            else if(!a.equipped&&!equipping.containsKey(a.id)&&fighters!=null&&fighters.gear(a.species)!=null){var gear=fighters.gear(a.species);equip(a,fighters.suits(gear,a.post,a.place,a.step),fighters.guns(gear,a.post,a.place,a.step));}
            if(a.squad!=null){if(a.anchor==null||fighters==null||!fighters.busy(a.id))a.anchor=new World.Vec(v.x(),v.y(),v.z());continue;} // walks with its patrol
            if(crew(a)!=null&&crew(a).busy(a.id)||now<a.nextWander)continue;
            a.nextWander=now+jitter(6,16);var r=ThreadLocalRandom.current();double turn=r.nextDouble(Math.PI*2);var at=new World.Vec(v.x()+Math.cos(turn)*10,v.y(),v.z()+Math.sin(turn)*10);command(a.id,w->w.look(a.id,at));
            if(r.nextInt(3)==0){var goal=new World.Vec(a.home.x()+r.nextDouble(-4,4),a.home.y(),a.home.z()+r.nextDouble(-4,4));command(a.id,w->w.stroll(a.id,goal));}
        }
    }
    private long fighterDeaths;
    /** The living, armed ones. */
    List<Fighters.Man> men(Collection<World.View> views,java.util.function.IntFunction<Fighters.Gun> guns){return men(views,guns,false);}
    /** friends = the Frost Fighters, else everybody hostile. */
    List<Fighters.Man> men(Collection<World.View> views,java.util.function.IntFunction<Fighters.Gun> guns,boolean friends){
        var out=new ArrayList<Fighters.Man>();
        for(var v:views){var a=actors.get(v.id());if(a==null||!gunman(a)||ally(a)!=friends||!a.equipped||a.weapon==0||v.health()<=0||removing.containsKey(a.id))continue;
            var gun=guns.apply(a.weapon);if(gun!=null)out.add(new Fighters.Man(v,a.anchor!=null?a.anchor:a.home,a.group,side(a),gun,a.calm,Fighters.skill(a.step)*(a.role==Role.ZOMBIE?ZOMBIE_AIM:1)));}
        return out;
    }
    /** Faction of a hostile person, null for everybody else. */
    String fighterFaction(String id){var a=actors.get(id);return a==null||!gunman(a)?null:side(a);}
    private static String side(Actor a){return a.role==Role.ZOMBIE?ZOMBIES:a.species;}
    /** Zombies hold a gun worse than people. Our choice. */
    private static final double ZOMBIE_AIM=.7;
    int groupOf(String id){var a=actors.get(id);return a==null?-1:a.group;}
    void run(String id,World.Vec to){command(id,w->w.approach(id,to,null));}
    void walk(String id,World.Vec to){command(id,w->w.approach(id,to,ActorLocomotion.Gait.WALK));}
    void look(String id,World.Vec at){command(id,w->w.look(id,at));}
    void aim(String id,boolean on){command(id,w->w.aiming(id,on));}
    private void equip(Actor a,Base b){equip(a,b.armor(),b.weapons());}
    private void equip(Actor a,int[] armor,int[] weapons){
        if(armor.length==0&&weapons.length==0){a.equipped=true;return;}if(System.nanoTime()<a.equipAfter)return;
        var request=new JsonObject();request.addProperty("entityId",a.id);
        var worn=new JsonArray();if(armor.length>0)worn.add(armor[ThreadLocalRandom.current().nextInt(armor.length)]);request.add("wornItemIds",worn);
        a.weapon=weapons.length>0?weapons[ThreadLocalRandom.current().nextInt(weapons.length)]:0;request.addProperty("heldItemId",a.weapon);
        equipping.put(a.id,commands.actorEquipment(request));
    }
    private void remove(String id){
        if(removing.containsKey(id))return;
        removing.put(id,world.submit(w->{if(w.contains(id))w.remove(id);return true;}));
    }
    /** The dead stay for a few ticks: the kill may be reported after the tick that sees it, and the body needs them. */
    private void bury(String id){
        if(removing.containsKey(id))return;
        removing.put(id,CompletableFuture.supplyAsync(()->true,CompletableFuture.delayedExecutor(200,TimeUnit.MILLISECONDS)).thenCompose(x->world.submit(w->{if(w.contains(id))w.remove(id);return true;})));
    }
    private void command(String id,Consumer<World> action){
        world.submit(w->{if(w.contains(id))action.accept(w);return true;}).whenComplete((v,error)->{if(error!=null)fail(error);});
    }
    private void drain(long now){
        for(var it=spawning.entrySet().iterator();it.hasNext();){var e=it.next();if(!e.getValue().isDone())continue;it.remove();
            try{e.getValue().join();var a=actors.get(e.getKey());if(a!=null){if(a.role==Role.ZOMBIE)spawnedZombies++;else if(a.role==Role.MUTANT)spawnedMutants++;else if(a.role==Role.TRADER)spawnedTraders++;else spawnedStalkers++;}}
            catch(RuntimeException error){
                var a=actors.remove(e.getKey());fail(error);
                // The body check at spawn is stricter than the floor search: try the next nearest place, then search again later.
                if(a!=null&&a.role==Role.TRADER&&a.trader>=0&&a.trader<traderStates.size()&&String.valueOf(cause(error).getMessage()).startsWith("spawn_inside")){var st=traderStates.get(a.trader);if(++st.choice>=st.floors.size())st.nextQuery=now+60*SECOND;}
            }}
        for(var it=removing.entrySet().iterator();it.hasNext();){var e=it.next();if(!e.getValue().isDone())continue;it.remove();
            try{e.getValue().join();}catch(RuntimeException error){fail(error);}actors.remove(e.getKey());}
        for(var it=equipping.entrySet().iterator();it.hasNext();){var e=it.next();if(!e.getValue().isDone())continue;it.remove();var a=actors.get(e.getKey());
            try{e.getValue().join();if(a!=null)a.equipped=true;}
            catch(RuntimeException error){fail(error);if(a!=null){if(cause(error) instanceof RejectedExecutionException)a.equipAfter=System.nanoTime()+2*SECOND;else a.equipped=true;}}}
    }

    private boolean safe(World.Vec p){for(var b:settings.bases())if(flat(p,b.center())<=settings.safeRadius())return true;return false;}
    /** Dens and patrols are only kept out of the base itself, not out of the wider safe radius. */
    private boolean safe(Actor a,World.Vec p){return a.den>=0||a.squad!=null?nearBase(p):safe(p);}
    private long zombies(){return actors.values().stream().filter(a->a.den<0&&a.squad==null&&(a.role==Role.ZOMBIE||a.role==Role.MUTANT)&&!a.calm&&!removing.containsKey(a.id)).count();}
    private PlayerState state(UUID character){return playerStates.computeIfAbsent(character,k->new PlayerState());}
    /** Severely injured players are only attacked from close by. */
    java.util.function.Predicate<UUID> downed=id->false;double downedRange=10;
    private static ZombieHorde.Target closest(List<ZombieHorde.Target> players,World.View v){ZombieHorde.Target best=null;double d=Double.MAX_VALUE;for(var p:players){double x=dist(p.position(),v);if(x<d){d=x;best=p;}}return best;}
    private static double dist(World.Vec p,World.View v){return Math.hypot(Math.hypot(p.x()-v.x(),p.z()-v.z()),p.y()-v.y());}
    private static double flat(World.Vec a,World.Vec b){return Math.hypot(a.x()-b.x(),a.z()-b.z());}
    private static String key(World.Vec p){return Math.round(p.x()*2)+":"+Math.round(p.y()*2)+":"+Math.round(p.z()*2);}
    private static long jitter(double min,double max){return Math.round(ThreadLocalRandom.current().nextDouble(min,max)*SECOND);}
    private static <T> T pick(List<T> list){return list.get(ThreadLocalRandom.current().nextInt(list.size()));}
    private static Throwable cause(Throwable error){while(error.getCause()!=null)error=error.getCause();return error;}
    private void fail(Throwable error){failures.incrementAndGet();Throwable cause=cause(error);lastError=Objects.toString(cause.getMessage(),cause.getClass().getSimpleName());}

    public Map<String,Object> status(){
        var m=new LinkedHashMap<String,Object>();
        m.put("enabled",runtimeEnabled&&settings.enabled());m.put("config",file.toString());
        m.put("stalkers",actors.values().stream().filter(a->a.role==Role.STALKER).count());m.put("zombies",actors.values().stream().filter(a->a.role==Role.ZOMBIE).count());m.put("mutants",actors.values().stream().filter(a->a.role==Role.MUTANT).count());
        m.put("traders",actors.values().stream().filter(a->a.role==Role.TRADER).count());m.put("traderSpots",settings.traders().size());m.put("spawnedTraders",spawnedTraders);m.put("traderDeaths",traderDeaths);
        m.put("activeBases",baseStates.stream().filter(s->s.lastSeen!=Long.MIN_VALUE&&!s.points.isEmpty()).count());
        m.put("spawning",spawning.size());m.put("removing",removing.size());m.put("spawnedStalkers",spawnedStalkers);m.put("spawnedZombies",spawnedZombies);
        m.put("spawnedMutants",spawnedMutants);m.put("mutantDeaths",mutantDeaths);m.put("hides",hides);m.put("zombieDeaths",zombieDeaths);m.put("fighters",actors.values().stream().filter(a->a.role==Role.FIGHTER).count());m.put("fighterDeaths",fighterDeaths);m.put("stalkerDeaths",stalkerDeaths);m.put("failures",failures.get());m.put("lastError",lastError);
        var c=new LinkedHashMap<String,Object>();c.put("dens",camps.dens.size());c.put("patrols",camps.patrols.size());c.put("roads",camps.roads.size());c.put("error",campsError);
        c.put("locations",denAreas.size());c.put("awake",List.copyOf(awake));c.put("farDens",holders.size()-heldPatrols);c.put("farPatrols",heldPatrols);c.put("densActive",denStates.stream().filter(s->s.active).count());c.put("densRotated",densRotated);c.put("denActors",denActors());c.put("densActivated",densActivated);c.put("densCleared",densCleared);c.put("densNoFloor",densNoFloor);
        c.put("squads",squads.size());c.put("squadActors",squadActors());c.put("patrolsSpawned",patrolsSpawned);c.put("patrolLegs",patrolLegs);c.put("patrolLegTimeouts",patrolLegTimeouts);c.put("squadsAt",squads.stream().map(q->q.where).toList());c.put("check",denCheck);if(traderCheck!=null)c.put("traderCheck",traderCheck);m.put("camps",c);m.put("events",Map.of("actors",actors.values().stream().filter(a->a.event!=null).count(),"spawning",eventSpawns.size(),"bait",bait.size(),"places",storms.size()));
        return Collections.unmodifiableMap(m);
    }

    /** Base centres are the settlement savepoints. */
    static final String DEFAULTS="""
        {
          "enabled": true,
          "stalkers": {
            "enabled": false,
            "presets": ["relaxed", "relaxed_heavy", "human"],
            "armor": [25022, 25023, 25024, 25058, 25044, 25041, 25048, 25056, 25026],
            "weapons": [20042, 20004, 20305, 20328, 20350, 20526, 20039],
            "respawnSeconds": 120
          },
          "bases": [
            {"name": "Bar", "x": -1599.5, "y": 65, "z": -5038.5, "count": 8, "radius": 12},
            {"name": "Drunken Geiger Bar", "x": -1354.5, "y": 65, "z": -5263.5, "count": 6, "radius": 10},
            {"name": "Ataman's HQ", "x": 7334.5, "y": 67, "z": -2486.5, "count": 6, "radius": 10},
            {"name": "Boathouse", "x": 6937.5, "y": 65, "z": -2491.5, "count": 5, "radius": 10},
            {"name": "Fire Station", "x": 7318.5, "y": 65, "z": -3146.5, "count": 5, "radius": 10},
            {"name": "Village School", "x": 6941.5, "y": 77, "z": -3181.5, "count": 5, "radius": 10},
            {"name": "Digger Hut", "x": 7355.5, "y": 80, "z": -2832.5, "count": 4, "radius": 8},
            {"name": "Mercenary Base", "x": 4789.5, "y": 70, "z": -4819.5, "count": 6, "radius": 12},
            {"name": "Frontier Base", "x": 5169.5, "y": 72, "z": -4825.5, "count": 6, "radius": 12},
            {"name": "Rise Base", "x": 4697.5, "y": 76, "z": -4471.5, "count": 6, "radius": 12},
            {"name": "Covenant Base", "x": 5081.5, "y": 70, "z": -4441.5, "count": 6, "radius": 12},
            {"name": "Spawn Camp", "x": 4696.5, "y": 61, "z": -4311.5, "count": 5, "radius": 10},
            {"name": "Dawn Outpost", "x": -10063.5, "y": 95, "z": 2632.5, "count": 5, "radius": 10},
            {"name": "Mercenary Outpost", "x": -10036.5, "y": 131, "z": 1889.5, "count": 5, "radius": 10},
            {"name": "Frontier Outpost", "x": -7626.5, "y": 76, "z": 1802.5, "count": 5, "radius": 10},
            {"name": "Covenant Outpost", "x": -7541.5, "y": 82, "z": 2661.5, "count": 5, "radius": 10},
            {"name": "Kordon Stalkers", "x": -3825.5, "y": 75, "z": 3386.5, "count": 6, "radius": 12},
            {"name": "Kordon Bandits", "x": -4346.5, "y": 76, "z": 3091.5, "count": 6, "radius": 12},
            {"name": "Dark Valley", "x": -3422.5, "y": 67, "z": 2624.5, "count": 0, "radius": 10}
          ],
          "traders": [
            {"name": "Громозека", "trader": "supplier_rostok", "x": -1592.1, "y": 65.25, "z": -5026.1, "preset": "relaxed", "armor": 25578, "yaw": 180, "weapon": 9500, "idle": "npc_sanitar_base_anim:drinking"},
            {"name": "Бульбаш", "trader": "buyer_rostok", "x": -1587.5, "y": 65.25, "z": -5026.0, "preset": "relaxed", "armor": 25590, "yaw": 180, "idle": "npc_bar_anim:trader_stand_idle_no_item"},
            {"name": "Монгол", "trader": "supplier_sever", "x": -1346.2, "y": 63.0, "z": -5282.2, "preset": "relaxed", "armor": 25032, "yaw": 90, "idle": "npc_bar_anim:trader_stand_idle_no_item"},
            {"name": "Поп", "trader": "supplier_csky", "x": 7318.3, "y": 67, "z": -2482.5, "preset": "relaxed", "armor": 25465, "yaw": -90},
            {"name": "Кочка", "trader": "buyer_csky", "x": 7318.3, "y": 67, "z": -2480.5, "preset": "relaxed", "armor": 25090, "yaw": -90},
            {"name": "Таможенник", "trader": "supplier_lodochnaya", "x": 6932.4, "y": 65.25, "z": -2494.2, "preset": "relaxed", "armor": 25032, "yaw": -90, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Зоб", "trader": "buyer_lodochnaya", "x": 6932.4, "y": 65.25, "z": -2491.7, "preset": "relaxed", "armor": 25003, "yaw": -90, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Кефир", "trader": "supplier_garage", "x": 7303.4, "y": 65, "z": -3140.0, "preset": "relaxed", "armor": 25578, "yaw": 180, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Конь", "trader": "buyer_garage", "x": 7307.6, "y": 65, "z": -3139.6, "preset": "relaxed", "armor": 25469, "yaw": 180, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Бургер", "trader": "supplier_foton2", "x": 6973.2, "y": 76, "z": -3172.0, "preset": "relaxed", "armor": 25038, "yaw": 180},
            {"name": "Белый", "trader": "buyer_foton2", "x": 6965.8, "y": 76, "z": -3170.6, "preset": "relaxed", "armor": 25002, "yaw": 180, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Старьёвщик", "trader": "trader_starievshik", "x": 7357.5, "y": 80, "z": -2830.5, "preset": "human", "armor": 25468, "yaw": 90},
            {"name": "Шурпа", "trader": "trader_shurpa", "x": 7353.5, "y": 80, "z": -2834.5, "preset": "relaxed", "armor": 25466, "yaw": 0},
            {"name": "Шнайдер", "trader": "supplier_merc", "x": 4805.2, "y": 69.0, "z": -4817.4, "preset": "relaxed", "armor": 25077, "yaw": 110, "look": {"faction": "mercenary"}},
            {"name": "Кушак", "trader": "buyer_merc", "x": 4806.9, "y": 69.0, "z": -4819.0, "preset": "relaxed", "armor": 25065, "yaw": 90, "look": {"faction": "mercenary"}},
            {"name": "Буков", "trader": "supplier_duty", "x": 5159.5, "y": 71, "z": -4836.5, "preset": "relaxed_heavy", "armor": 25077, "yaw": 0, "look": {"faction": "duty"}},
            {"name": "Комельков", "trader": "buyer_duty", "x": 5165.5, "y": 71, "z": -4822.5, "preset": "relaxed_heavy", "armor": 25065, "yaw": -90, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "duty"}},
            {"name": "Аспид", "trader": "supplier_freedom", "x": 4700.5, "y": 75.0, "z": -4471.5, "preset": "relaxed_heavy", "armor": 25077, "yaw": 0, "idle": "npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "freedom"}},
            {"name": "Заглоба", "trader": "buyer_freedom", "x": 4693.5, "y": 75.25, "z": -4464.3, "preset": "relaxed_heavy", "armor": 25065, "yaw": 180, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "freedom"}},
            {"name": "Лазарь", "trader": "supplier_covenant", "x": 5072.2, "y": 69, "z": -4455.7, "preset": "relaxed_heavy", "armor": 25077, "yaw": 45, "idle": "npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "covenant"}},
            {"name": "Отец Симон", "trader": "buyer_covenant", "x": 5068.2, "y": 69, "z": -4452.5, "preset": "relaxed_heavy", "armor": 25065, "yaw": -90, "idle": "npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "covenant"}},
            {"name": "Фриман", "trader": "trader_freeman", "x": -1350.2, "y": 65.05, "z": -5262.8, "preset": "relaxed", "armor": 25467, "yaw": -90},
            {"name": "Снабженец Зари", "trader": "supplier_freedom", "x": -10060.5, "y": 94.0, "z": 2632.5, "preset": "relaxed_heavy", "armor": 25436, "weapon": 20567, "yaw": 0, "look": {"faction": "freedom"}},
            {"name": "Снабженец наёмников", "trader": "supplier_merc", "x": -10033.5, "y": 130.0, "z": 1889.5, "preset": "relaxed_heavy", "armor": 25438, "weapon": 20553, "yaw": 45, "look": {"faction": "mercenary"}},
            {"name": "Снабженец Рубежа", "trader": "supplier_duty", "x": -7623.5, "y": 75.0, "z": 1802.5, "preset": "relaxed_heavy", "armor": 25437, "weapon": 20574, "yaw": 0, "look": {"faction": "duty"}},
            {"name": "Снабженец Завета", "trader": "supplier_covenant", "x": -7538.5, "y": 81.0, "z": 2661.5, "preset": "relaxed_heavy", "armor": 25435, "weapon": 20076, "yaw": 90, "look": {"faction": "covenant"}},
            {"name": "Снабженец (Кордон)", "trader": "supplier_bg", "x": -3824.9, "y": 75, "z": 3386.5, "preset": "relaxed", "armor": 25585, "yaw": -90},
            {"name": "Скупщик (Кордон)", "trader": "buyer_sever", "x": -3828.5, "y": 75, "z": 3386.5, "preset": "relaxed", "armor": 25590, "yaw": -90},
            {"name": "Вирус", "trader": "trader_virus", "x": -4343.5, "y": 76, "z": 3091.5, "preset": "relaxed_heavy", "armor": 25076, "weapon": 20305, "yaw": 90},
            {"name": "Скупщик (Кордон)", "trader": "buyer_ffa_north", "x": -4349.5, "y": 76, "z": 3091.5, "preset": "relaxed", "armor": 25037, "weapon": 20376, "yaw": -90},
            {"name": "Торговец", "trader": "trader_sever_stalker", "x": 5091.7, "y": 70.0, "z": -4447.9, "preset": "relaxed", "armor": 25469, "yaw": 45},
            {"name": "Бармен-Бартер", "trader": "trader_rostok_stalker", "x": 5092.1, "y": 70.0, "z": -4446.0, "preset": "relaxed", "armor": 25467, "yaw": 90},
            {"name": "Кучер", "trader": "trader_garage", "x": 7333.5, "y": 66, "z": -3138.5, "preset": "relaxed", "armor": 25587, "yaw": -60},
            {"name": "Петька", "trader": "trader_csky", "x": 7345.5, "y": 67, "z": -2487.5, "preset": "relaxed", "armor": 25041, "yaw": 90, "look": {"paint": "csky"}},
            {"name": "Варвара", "trader": "trader_lodochnaya", "x": 6940.5, "y": 65, "z": -2467.5, "preset": "relaxed", "armor": 25587, "yaw": 180},
            {"name": "Дробыш", "trader": "trader_duty", "x": 5176.5, "y": 71.25, "z": -4832.5, "preset": "relaxed", "armor": 25070, "yaw": 90, "idle": "npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "duty"}},
            {"name": "Трёхпалый", "trader": "trader_freedom", "x": 4704.5, "y": 75, "z": -4479.5, "preset": "relaxed", "armor": 25070, "yaw": 0, "look": {"faction": "freedom"}},
            {"name": "Феодор Штык", "trader": "trader_covenant", "x": 5088.5, "y": 69, "z": -4457.6, "preset": "relaxed", "armor": 25070, "yaw": 90, "look": {"faction": "covenant"}},
            {"name": "Дзен", "trader": "trader_seasonal", "x": -1605.1, "y": 65.25, "z": -5026.3, "preset": "relaxed", "armor": 25354, "yaw": 180, "weapon": 20070, "idle": "npc_sanitar_base_anim:idle_armed", "look": {"style": 17171}},
            {"name": "Горемыка", "trader": "trader_rostok_stalker", "x": -1591.2, "y": 65.0, "z": -5049.3, "preset": "relaxed", "armor": 25587, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item"},
            {"name": "Спартак", "trader": "trader_battlefields", "x": -1576.2, "y": 65.52, "z": -5045.0, "preset": "relaxed", "armor": 25354, "yaw": 45, "weapon": 20576, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Перекупщик", "trader": "trader_perekupshik", "x": -1585.0, "y": 65.92, "z": -5045.1, "preset": "relaxed", "armor": 25586, "yaw": 30},
            {"name": "Спот", "trader": "signal_trader", "x": -1559.7, "y": 65.25, "z": -5027.7, "preset": "relaxed", "armor": 25583, "yaw": 180, "idle": "npc_sanitar_base_anim:guard_leader", "face": "universal_12"},
            {"name": "Марк", "trader": "service_repairman", "x": -1554.5, "y": 65.47, "z": -5031.8, "preset": "relaxed", "armor": 25584, "yaw": 90, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean", "face": "universal_15"},
            {"name": "Вовчик", "trader": "service_researcher", "x": -1647.6, "y": 65.0, "z": -5031.0, "preset": "relaxed", "armor": 25581, "yaw": -90, "weapon": 9501, "idle": "npc_sanitar_base_anim:lab_table"},
            {"name": "Лётчик", "trader": "service_auctioneer", "x": -1612.5, "y": 65.0, "z": -5051.8, "preset": "relaxed", "armor": 25579, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Шило", "trader": "service_postman", "x": -1620.5, "y": 65.89, "z": -5043.6, "preset": "relaxed", "armor": 25591, "yaw": -135},
            {"name": "Бумер", "trader": "service_contracts", "x": -1602.8, "y": 65.25, "z": -5005.8, "preset": "relaxed", "armor": 25585, "yaw": -90, "idle": "npc_bar_anim:trader_stand_idle_no_item"},
            {"name": "Шуруп", "trader": "service_repairman", "x": 7322.5, "y": 65, "z": -3138.5, "preset": "relaxed", "armor": 25584, "yaw": 180, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed"},
            {"name": "Корневик", "trader": "service_researcher", "x": 7294.5, "y": 66, "z": -3139.0, "preset": "relaxed", "armor": 25582, "yaw": 180, "weapon": 9501, "idle": "npc_sanitar_base_anim:lab_table|npc_sanitar_base_anim:lab_table|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Дятел", "trader": "service_auctioneer", "x": 7295.6, "y": 66, "z": -3153.3, "preset": "relaxed", "armor": 25579, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Лось", "trader": "service_postman", "x": 7292.3, "y": 66, "z": -3153.4, "preset": "relaxed", "armor": 25591, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Куркума", "trader": "service_contracts", "x": 7338.2, "y": 66, "z": -3137.2, "preset": "relaxed", "armor": 25585, "yaw": 180},
            {"name": "Кремень", "trader": "service_repairman", "x": 7338.8, "y": 67.25, "z": -2481.0, "preset": "relaxed", "armor": 25584, "yaw": 180, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed"},
            {"name": "Шарашкин", "trader": "service_researcher", "x": 7307.4, "y": 67, "z": -2490.5, "preset": "relaxed", "armor": 25580, "yaw": -90},
            {"name": "Беляш", "trader": "service_repairman", "x": 6934.7, "y": 65, "z": -2472.6, "preset": "relaxed", "armor": 25584, "yaw": -90, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed"},
            {"name": "Каторжник", "trader": "service_researcher", "x": 6934.5, "y": 65, "z": -2508.5, "preset": "relaxed", "armor": 25581, "yaw": -90, "weapon": 9501, "idle": "npc_sanitar_base_anim:lab_table|npc_sanitar_base_anim:lab_table|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Механик Завета", "trader": "service_repairman", "x": 5087.4, "y": 69, "z": -4425.6, "preset": "relaxed", "armor": 25078, "yaw": 90, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed", "look": {"faction": "covenant"}},
            {"name": "Отец Тихомир", "trader": "service_researcher", "x": 5073.3, "y": 69, "z": -4424.9, "preset": "relaxed", "armor": 25050, "yaw": -90, "look": {"faction": "covenant"}},
            {"name": "Звонарь", "trader": "service_auctioneer", "x": 5066.4, "y": 69, "z": -4430.5, "preset": "relaxed", "armor": 25420, "yaw": 180, "look": {"faction": "covenant"}},
            {"name": "Служка", "trader": "service_postman", "x": 5071.5, "y": 69, "z": -4430.5, "preset": "relaxed", "armor": 25077, "yaw": 180, "look": {"faction": "covenant"}},
            {"name": "Сахалин", "trader": "service_repairman", "x": 5161.3, "y": 71, "z": -4823.0, "preset": "relaxed", "armor": 25078, "yaw": 90, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed", "look": {"faction": "duty"}},
            {"name": "Аспирант Панкратов", "trader": "service_researcher", "x": 5153.1, "y": 71, "z": -4821.2, "preset": "relaxed", "armor": 25050, "yaw": -90, "look": {"faction": "duty"}},
            {"name": "Гладков", "trader": "service_auctioneer", "x": 5156.0, "y": 72, "z": -4811.9, "preset": "relaxed", "armor": 25420, "yaw": 180, "look": {"faction": "duty"}},
            {"name": "Скворец", "trader": "service_postman", "x": 5158.6, "y": 72, "z": -4811.5, "preset": "relaxed", "armor": 25077, "yaw": 180, "look": {"faction": "duty"}},
            {"name": "Стиглиц", "trader": "service_repairman", "x": 4782.5, "y": 69.0, "z": -4832.9, "preset": "relaxed", "armor": 25078, "yaw": 0, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed", "look": {"faction": "mercenary"}},
            {"name": "Шифр", "trader": "service_researcher", "x": 4799.9, "y": 69.0, "z": -4833.7, "preset": "relaxed", "armor": 25050, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item", "look": {"faction": "mercenary"}},
            {"name": "Шиллинг", "trader": "service_auctioneer", "x": 4792.5, "y": 70.0, "z": -4833.5, "preset": "relaxed", "armor": 25420, "yaw": 0, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "mercenary"}},
            {"name": "Хаски", "trader": "service_postman", "x": 4789.5, "y": 70.0, "z": -4832.9, "preset": "relaxed", "armor": 25077, "yaw": 0, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "mercenary"}},
            {"name": "Азор", "trader": "service_repairman", "x": 4711.4, "y": 75, "z": -4469.1, "preset": "relaxed", "armor": 25078, "yaw": 90, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed", "look": {"faction": "freedom"}},
            {"name": "Чудила", "trader": "service_researcher", "x": 4696.3, "y": 75, "z": -4453.3, "preset": "relaxed", "armor": 25050, "yaw": 0, "look": {"faction": "freedom"}},
            {"name": "Бриз", "trader": "service_postman", "x": 4705.5, "y": 75, "z": -4451.1, "preset": "relaxed", "armor": 25077, "yaw": 90, "look": {"faction": "freedom"}},
            {"name": "Гэндальф", "trader": "service_auctioneer", "x": 6918.6, "y": 77, "z": -3184.7, "preset": "relaxed", "armor": 25579, "yaw": -90},
            {"name": "Хоббит", "trader": "service_postman", "x": 6918.6, "y": 77, "z": -3182.7, "preset": "relaxed", "armor": 25591, "yaw": -90},
            {"name": "Ганс", "trader": "service_researcher", "x": 6922.5, "y": 77, "z": -3195.6, "preset": "relaxed", "armor": 25580, "yaw": 45},
            {"name": "Скупщик (Тёмная долина)", "trader": "buyer_yasli", "x": 6949.4, "y": 60, "z": -2818.5, "preset": "relaxed", "armor": 25589, "yaw": 90, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Рубака", "trader": "service_quest", "x": -3825.5, "y": 75, "z": 3390.5, "preset": "relaxed", "armor": 25590, "yaw": 150},
            {"name": "Гностик", "trader": "service_quest", "x": -3831.5, "y": 74.0, "z": 3390.5, "preset": "relaxed", "armor": 25580, "yaw": 90},
            {"name": "Клифа", "trader": "service_quest", "x": 6947.5, "y": 66, "z": -2504.5, "preset": "relaxed", "armor": 25585, "yaw": -90},
            {"name": "Ян", "trader": "service_quest", "x": -2969.5, "y": 69.0, "z": 1462.5, "preset": "relaxed", "armor": 25013, "yaw": -135},
            {"name": "Дед", "trader": "service_quest", "x": -2963.5, "y": 69.0, "z": 1461.5, "preset": "relaxed", "armor": 25588, "yaw": 115},
            {"name": "Толстяк", "trader": "service_quest", "x": -1593.42, "y": 65.67, "z": -5045.04, "preset": "relaxed", "armor": 25022, "yaw": -34.8, "pose": "npc_sanitar_base_anim:chair_sit_0"},
            {"name": "Зубастый", "trader": "trader_foton2", "x": 6963.2, "y": 76, "z": -3175.5, "preset": "relaxed", "armor": 25037, "yaw": -90},
            {"name": "Пёс", "trader": "service_repairman", "x": 6963.5, "y": 76, "z": -3171.8, "preset": "relaxed", "armor": 25584, "yaw": 180, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed"},
            {"name": "Шрапнель", "trader": "trader_merc", "x": 4806.6, "y": 69.0, "z": -4832.6, "preset": "relaxed", "armor": 25070, "yaw": 0, "weapon": 20553, "idle": "npc_sanitar_base_anim:idle_armed", "look": {"faction": "mercenary"}},
            {"name": "Дзен", "trader": "trader_seasonal", "x": 4806.5, "y": 69.25, "z": -4826.5, "preset": "relaxed", "armor": 25354, "yaw": 90, "weapon": 20070, "idle": "npc_sanitar_base_anim:idle_armed", "look": {"style": 17171}},
            {"name": "Перекупщик", "trader": "trader_perekupshik", "x": 4805.2, "y": 69.0, "z": -4819.0, "preset": "relaxed", "armor": 25586, "yaw": 90, "idle": "npc_bar_anim:trader_stand_idle_no_item|npc_sanitar_base_anim:idle_unarmed"},
            {"name": "Гувер", "trader": "signal_trader_merc", "x": 4779.4, "y": 69.3, "z": -4830.5, "preset": "relaxed", "armor": 25068, "yaw": -45, "idle": "npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:guard_leader|npc_sanitar_base_anim:idle_unarmed", "look": {"faction": "mercenary"}},
            {"name": "Браун", "trader": "service_contracts", "x": 4776.3, "y": 69.25, "z": -4821.1, "preset": "relaxed", "armor": 25079, "yaw": -90, "look": {"faction": "mercenary"}},
            {"name": "Спартак", "trader": "trader_battlefields", "x": 4782.5, "y": 69.0, "z": -4817.2, "preset": "relaxed", "armor": 25354, "yaw": 180, "weapon": 20576, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Душнила", "trader": "buyer_sever", "x": -1333.184, "y": 63.51, "z": -5288.439, "preset": "relaxed", "armor": 25589, "yaw": 168, "pose": "npc_sanitar_base_anim:crate_sit_0"},
            {"name": "Сева", "trader": "service_repairman", "x": -1341.2, "y": 63.0, "z": -5285.5, "preset": "relaxed", "armor": 25584, "yaw": 180, "weapon": 20028, "idle": "npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:weapon_clean|npc_sanitar_base_anim:idle_armed"},
            {"name": "Базар", "trader": "trader_sever_stalker", "x": -1341.655, "y": 63.68, "z": -5282.636, "preset": "relaxed", "armor": 25145, "yaw": -46, "pose": "npc_bar_anim:chair_idle_0"},
            {"name": "Пуэр", "trader": "service_researcher", "x": -1332.9, "y": 63.0, "z": -5283.2, "preset": "relaxed", "armor": 25180, "yaw": 90, "face": "universal_10"},
            {"name": "Таран", "trader": "service_contracts", "x": -1340.6, "y": 63.0, "z": -5291.6, "preset": "relaxed", "armor": 25426, "yaw": 0},
            {"name": "Перст", "trader": "service_person", "x": -1631.16, "y": 65.0, "z": -5004.76, "preset": "relaxed", "armor": 25454, "yaw": -90, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "covenant"}},
            {"name": "Проводник", "trader": "service_person", "x": -1625.18, "y": 65.49, "z": -5026.339, "preset": "relaxed", "armor": 25055, "yaw": -170, "weapon": 9500, "pose": "npc_sanitar_base_anim:drinking_sit"},
            {"name": "Бегемот", "trader": "service_person", "x": -1629.9, "y": 65.0, "z": -5027.1, "preset": "relaxed", "armor": 25062, "yaw": 180},
            {"name": "Газ", "trader": "service_person", "x": -1633.356, "y": 65.61, "z": -5034.316, "preset": "relaxed", "armor": 25075, "yaw": -57, "weapon": 9512, "pose": "npc_bar_anim:cards_game_idle|npc_bar_anim:cards_game_0|npc_bar_anim:cards_game_idle|npc_bar_anim:cards_game_1|npc_bar_anim:cards_game_2"},
            {"name": "Хмурый", "trader": "service_person", "x": -1631.9, "y": 65.61, "z": -5033.212, "preset": "relaxed", "armor": 25075, "yaw": 131, "weapon": 9512, "pose": "npc_bar_anim:cards_game_idle|npc_bar_anim:cards_game_0|npc_bar_anim:cards_game_idle|npc_bar_anim:cards_game_1|npc_bar_anim:cards_game_2"},
            {"name": "Ассистент", "trader": "service_person", "x": -1642.7, "y": 65.0, "z": -5027.5, "preset": "relaxed", "armor": 25050, "yaw": 180},
            {"name": "Татарин", "trader": "service_person", "x": -1649.1, "y": 65.0, "z": -5041.0, "preset": "relaxed", "armor": 25071, "yaw": -45, "weapon": 20042, "idle": "npc_sanitar_base_anim:idle_unarmed|npc_sanitar_base_anim:idle_talking"},
            {"name": "Профессор Бондаренко", "trader": "service_person", "x": -1656.7, "y": 65.01, "z": -5028.5, "preset": "relaxed", "armor": 25180, "yaw": -135, "face": "universal_08"},
            {"name": "Созонка", "trader": "service_person", "x": -1643.7, "y": 65.0, "z": -5048.6, "preset": "relaxed", "armor": 25436, "yaw": 0, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "freedom"}},
            {"name": "Сталкер", "trader": "service_person", "x": -1579.371, "y": 65.65, "z": -4995.589, "preset": "relaxed", "armor": 25003, "yaw": 46, "pose": "npc_sanitar_base_anim:crate_sit_0", "face": "universal_13"},
            {"name": "Сталкер", "trader": "service_person", "x": -1578.212, "y": 65.65, "z": -4994.346, "preset": "relaxed", "armor": 25014, "yaw": 46, "pose": "npc_sanitar_base_anim:chair_sit_0", "face": "universal_14"},
            {"name": "Сталкер", "trader": "service_person", "x": -1577.53, "y": 65.41, "z": -4992.05, "preset": "relaxed", "armor": 25004, "yaw": 97, "pose": "npc_bar_anim:chair_idle_0|npc_bar_anim:chair_idle_1|npc_bar_anim:chair_idle_2"},
            {"name": "Сталкер", "trader": "service_person", "x": -1582.471, "y": 65.67, "z": -4990.155, "preset": "relaxed", "armor": 25033, "yaw": -150.6, "pose": "npc_bar_anim:chair_idle_0|npc_bar_anim:chair_idle_1|npc_bar_anim:chair_idle_2"},
            {"name": "Доктор Ковровский", "trader": "kovrovskiy", "x": -1588.6, "y": 67.0, "z": -4981.6, "preset": "relaxed", "armor": 25359, "yaw": 0, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"style": 17136, "paint": "spring25_skin_15"}},
            {"name": "Боец", "trader": "service_person", "x": -1605.44, "y": 64.98, "z": -5020.76, "preset": "relaxed", "armor": 25200, "yaw": 0, "weapon": 20551, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Сталкер", "trader": "service_person", "x": -1609.74, "y": 64.98, "z": -5019.54, "preset": "relaxed", "armor": 25001, "yaw": -78, "pose": "npc_sanitar_base_anim:sit_wall_lean_0", "face": "universal_12"},
            {"name": "Капитан", "trader": "service_person", "x": -1606.75, "y": 74.49, "z": -5068.33, "preset": "relaxed", "armor": 25056, "yaw": 77, "pose": "npc_sanitar_base_anim:chair_sit_1", "look": {"style": 19528}},
            {"name": "Лёд", "trader": "service_person", "x": -1610.534, "y": 74.48, "z": -5065.367, "preset": "relaxed", "armor": 25077, "yaw": -132.6, "pose": "npc_sanitar_base_anim:chair_sit_0", "look": {"paint": "m90_winter"}},
            {"name": "Пьяный Бандит", "trader": "service_person", "x": -1610.787, "y": 74.48, "z": -5067.636, "preset": "relaxed", "armor": 25001, "yaw": -60, "pose": "npc_anim:npc_idle_sit_die_1"},
            {"name": "Фил", "trader": "service_person", "x": -1622.0, "y": 74.09, "z": -5050.8, "preset": "relaxed", "armor": 25380, "yaw": -60},
            {"name": "Охранник в баре", "trader": "service_person", "x": -1601.6, "y": 74.0, "z": -5069.0, "preset": "relaxed", "armor": 25352, "yaw": 0, "weapon": 20042, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Охранник в баре", "trader": "service_person", "x": -1597.6, "y": 74.0, "z": -5069.1, "preset": "relaxed", "armor": 25079, "yaw": 0, "weapon": 20042, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Арканов", "trader": "service_person", "x": -1594.7, "y": 74.0, "z": -5060.7, "preset": "relaxed", "armor": 25306, "yaw": 90, "weapon": 20042, "idle": "npc_sanitar_base_anim:guard_wall_lean_0", "look": {"paint": "flecktarn"}},
            {"name": "Дикобраз", "trader": "service_person", "x": -1587.272, "y": 74.59, "z": -5059.22, "preset": "relaxed", "armor": 25301, "yaw": 105, "pose": "npc_bar_anim:chair_idle_0|npc_bar_anim:chair_idle_1|npc_bar_anim:chair_idle_2"},
            {"name": "Сталкер", "trader": "service_person", "x": -1590.697, "y": 74.59, "z": -5060.197, "preset": "relaxed", "armor": 25252, "yaw": -90, "pose": "npc_bar_anim:chair_idle_0|npc_bar_anim:chair_idle_1|npc_bar_anim:chair_idle_2"},
            {"name": "Ракита", "trader": "service_person", "x": -1563.3, "y": 65.33, "z": -5038.2, "preset": "relaxed", "armor": 25449, "yaw": -135, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "duty"}},
            {"name": "Постоялец", "trader": "service_person", "x": -1588.012, "y": 65.87, "z": -5032.745, "preset": "relaxed", "armor": 25147, "yaw": -93.4, "weapon": 9506, "pose": "npc_sanitar_base_anim:eating_sit"},
            {"name": "Гость", "trader": "service_person", "x": -1320.6, "y": 63.01, "z": -5289.6, "preset": "relaxed", "armor": 25253, "yaw": 90, "weapon": 9500, "idle": "npc_sanitar_base_anim:drinking|npc_sanitar_base_anim:idle_unarmed", "face": "universal_13"},
            {"name": "Охранник", "trader": "service_person", "x": -1320.0, "y": 63.0, "z": -5293.7, "preset": "relaxed", "armor": 25076, "yaw": 90, "weapon": 20042, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Завал", "trader": "service_person", "x": -1327.7, "y": 63.6, "z": -5284.38, "preset": "relaxed", "armor": 25350, "yaw": -169, "pose": "npc_bar_anim:chair_idle_0|npc_bar_anim:chair_idle_1|npc_bar_anim:chair_idle_2"},
            {"name": "Кюри", "trader": "service_person", "x": -1346.6, "y": 63.0, "z": -5284.5, "preset": "relaxed", "armor": 25586, "yaw": 90, "idle": "npc_sanitar_base_anim:guard_leader"},
            {"name": "Посетитель 1", "trader": "service_person", "x": -1353.85, "y": 63.59, "z": -5287.7, "preset": "relaxed", "armor": 25047, "yaw": -177, "weapon": 9507, "pose": "npc_sanitar_base_anim:eating_sit"},
            {"name": "Посетитель 2", "trader": "service_person", "x": -1355.55, "y": 63.53, "z": -5291.9, "preset": "relaxed", "armor": 25042, "yaw": -90, "weapon": 9507, "pose": "npc_sanitar_base_anim:eating_sit"},
            {"name": "Партнёр", "trader": "service_person", "x": -1345.02, "y": 63.48, "z": -5287.06, "preset": "relaxed", "armor": 25201, "yaw": 180, "weapon": 9513, "pose": "npc_generic:pda_sit_idle"},
            {"name": "Охранник", "trader": "service_person", "x": -1348.0, "y": 63.0, "z": -5273.2, "preset": "relaxed", "armor": 25071, "yaw": 180, "weapon": 20042, "idle": "npc_sanitar_base_anim:idle_armed"},
            {"name": "Посетитель 3", "trader": "service_person", "x": -1354.8, "y": 63.53, "z": -5293.6, "preset": "relaxed", "armor": 25156, "yaw": 0, "pose": "npc_bar_anim:chair_0", "face": "universal_14"},
            {"name": "Шахматист", "trader": "service_person", "x": 4794.6, "y": 70.0, "z": -4825.0, "preset": "relaxed", "armor": 25066, "yaw": 180, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "mercenary"}},
            {"name": "Швейцарец", "trader": "service_person", "x": 4771.6, "y": 69.25, "z": -4827.2, "preset": "relaxed", "armor": 25066, "yaw": -70, "idle": "npc_sanitar_base_anim:guard_leader", "look": {"faction": "mercenary"}},
            {"name": "Павел Интел", "trader": "service_person", "x": 4769.6, "y": 72.25, "z": -4830.4, "preset": "relaxed", "armor": 25078, "yaw": -45},
            {"name": "Ромео", "trader": "service_person", "x": 4774.7, "y": 72.25, "z": -4821.45, "preset": "relaxed", "armor": 25981, "yaw": -90, "weapon": 20551, "idle": "npc_sanitar_base_anim:idle_unarmed|npc_sanitar_base_anim:idle_talking"},
            {"name": "Буба", "trader": "service_person", "x": 4769.58, "y": 72.69, "z": -4812.54, "preset": "relaxed", "armor": 25070, "yaw": -90, "pose": "npc_sanitar_base_anim:chair_sit_0", "look": {"faction": "mercenary"}}
          ],
          "wild": {
            "enabled": false,
            "presets": ["zombie_01", "zombie_02", "zombie_03", "zombie_04", "zombie_05", "zombie_06"],
            "perPlayer": 4,
            "globalMax": 32,
            "safeRadius": 220,
            "aggroRadius": 22,
            "loseRadius": 60,
            "despawnRadius": 110,
            "spawnMinDistance": 26,
            "spawnMaxDistance": 44,
            "spawnIntervalSeconds": 25,
            "killCooldownSeconds": 45
          },
          "mutants": {
            "enabled": true,
            "share": 0.5,
            "packMax": 3,
            "species": ["dog", "boar", "flesh"]
          }
        }
        """;
}
