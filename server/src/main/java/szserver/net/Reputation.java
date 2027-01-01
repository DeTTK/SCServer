package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.ToIntFunction;
import szserver.util.GameResources;

/**
 * Reputation of a character at each base. Bases, level names, perks, required levels and discounts come from the game's configs
 * (stalker/settlements.json, customnpcs/trader). Points per level and per action are not in them: {@code <data>/reputation-rules.json}.
 * Points: {@code <data>/reputation.json}.
 */
final class Reputation implements AutoCloseable {
    /** One base. levels = points needed for level 1, 2, ... */
    record Base(String id,String faction,String alliance,String titleKey,int[] levels){
        int max(){return levels.length;}
    }
    /** Condition of a config entry; level gives the 1-based level for a faction id such as settlement_rostok. */
    interface Access{
        /** Text keys of the conditions the player does not meet; empty = open. */
        List<String> missing(ToIntFunction<String> level,String faction);
        default boolean allows(ToIntFunction<String> level,String faction){return missing(level,faction).isEmpty();}
    }
    record Discount(Access access,double amount){}
    record Gain(Base base,int points,int total,int before,int after){boolean levelUp(){return after>before;}}

    private static final Gson GSON=new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    /** Real: level 2 of csky at 50, and the caps 1600 / 1800 of the reputation items for csky / lodochnaya. The rest is ours. */
    private static final Map<String,int[]> LEVELS=new LinkedHashMap<>();
    static{
        LEVELS.put("csky",new int[]{0,50,250,700,1600});LEVELS.put("lodochnaya",new int[]{0,50,300,800,1800});
        for(String id:List.of("garage","foton2"))LEVELS.put(id,new int[]{0,100,500,1300,2800});
        for(String id:List.of("rostok","merc","duty","freedom","covenant"))LEVELS.put(id,new int[]{0,100,400,1000,2000,3500,5500});
        LEVELS.put("bar_sever",new int[]{0,150,500,1100,2000,3200,4700,6500,8600,11000});
    }
    /** Points for a cleared den by loot location: farther ones give more. */
    private static final Map<String,Integer> DENS=new LinkedHashMap<>();
    static{
        Object[] d={"bolota",10,"kordon",10,"agroprom",12,"svalka",14,"td",14,"bar",12,"les",16,"yama",18,"armsklad",20,"pd",20,"mg",20,"nbolota",22,"mines",24,"inflow",24,"forge",28,"hazard",32,"maze",36,"limansk",36,"zaton",40};
        for(int i=0;i<d.length;i+=2)DENS.put((String)d[i],(Integer)d[i+1]);
    }
    private static final Map<String,Integer> TASKS=new LinkedHashMap<>();
    static{
        for(String id:List.of("csky","lodochnaya"))TASKS.put(id,6);for(String id:List.of("garage","foton2"))TASKS.put(id,8);TASKS.put("rostok",12);
        for(String id:List.of("merc","duty","freedom","covenant"))TASKS.put(id,20);TASKS.put("bar_sever",30);
    }

    private final Map<String,Base> bases=new LinkedHashMap<>();private final Map<String,String> byFaction=new HashMap<>();
    private final Map<UUID,Map<String,Integer>> points=new HashMap<>();
    private final Path rulesFile,stateFile;private Map<String,Integer> dens=DENS,tasks=TASKS;private int quest=20,weeklyFactor=5;private double factor=1;
    private boolean dirty;private long lastSave,gained;private String error="";

    Reputation(Path configs,Path rulesFile,Path stateFile){
        this.rulesFile=rulesFile;this.stateFile=stateFile;
        try{rules(configs);}catch(IOException|RuntimeException broken){error="rules: "+broken;}
        try{if(Files.exists(stateFile))for(var e:JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject().entrySet()){
            var own=new TreeMap<String,Integer>();for(var p:e.getValue().getAsJsonObject().entrySet())own.put(p.getKey(),Math.max(0,p.getValue().getAsInt()));points.put(UUID.fromString(e.getKey()),own);}
        }catch(IOException|RuntimeException broken){
            error="state: "+broken;try{Files.copy(stateFile,stateFile.resolveSibling(stateFile.getFileName()+".broken"),StandardCopyOption.REPLACE_EXISTING);}catch(IOException ignored){}}
    }
    private void rules(Path configs)throws IOException{
        JsonObject root;
        if(Files.exists(rulesFile))root=Economy.parseJson5(Files.readString(rulesFile));
        else{
            root=new JsonObject();root.addProperty("factor",factor);root.addProperty("quest",quest);root.addProperty("weeklyFactor",weeklyFactor);
            root.add("dens",GSON.toJsonTree(DENS));root.add("tasks",GSON.toJsonTree(TASKS));root.add("levels",GSON.toJsonTree(LEVELS));
            Files.createDirectories(rulesFile.toAbsolutePath().getParent());Files.writeString(rulesFile,GSON.toJson(root));
        }
        if(root.has("factor"))factor=Math.max(0,Math.min(1000,root.get("factor").getAsDouble()));if(root.has("quest"))quest=root.get("quest").getAsInt();if(root.has("weeklyFactor"))weeklyFactor=root.get("weeklyFactor").getAsInt();
        if(root.has("dens"))dens=numbers(root.getAsJsonObject("dens"));if(root.has("tasks"))tasks=numbers(root.getAsJsonObject("tasks"));
        var levels=new HashMap<>(LEVELS);if(root.has("levels"))for(var e:root.getAsJsonObject("levels").entrySet()){
            int[] row=GSON.fromJson(e.getValue(),int[].class);boolean rising=row.length>0&&row[0]==0;for(int i=1;i<row.length;i++)rising&=row[i]>row[i-1];
            if(rising)levels.put(e.getKey(),row);else error="levels of "+e.getKey()+" must start at 0 and rise";}
        for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/settlements.json"))).getAsJsonObject("settlements").entrySet()){
            var o=e.getValue().getAsJsonObject();if(!o.has("levels")||!o.get("levels").isJsonObject()||o.getAsJsonObject("levels").size()==0)continue;
            int max=0;for(String n:o.getAsJsonObject("levels").keySet())max=Math.max(max,Integer.parseInt(n));
            int[] row=levels.get(e.getKey());if(row==null){row=new int[max];for(int i=1;i<max;i++)row[i]=50*i*(i+3);}
            if(row.length!=max){int[] fit=Arrays.copyOf(row,max);for(int i=row.length;i<max;i++)fit[i]=fit[i-1]+Math.max(100,fit[i-1]-(i>1?fit[i-2]:0));row=fit;}
            String faction=o.get("faction").getAsString(),alliance=o.has("allianceId")&&!o.get("allianceId").isJsonNull()?o.get("allianceId").getAsString():null;
            bases.put(e.getKey(),new Base(e.getKey(),faction,alliance,o.get("unlocalizedTitle").getAsString(),row));byFaction.putIfAbsent(faction,e.getKey());
            perks.put(e.getKey(),perkDiscounts(o.getAsJsonObject("levels")));
        }
    }
    private static Map<String,Integer> numbers(JsonObject o){var out=new HashMap<String,Integer>();for(var e:o.entrySet())out.put(e.getKey(),Math.max(0,e.getValue().getAsInt()));return out;}
    /** Perk texts end with the number: ...perk.repair_cost_10, ...perk.research_cost_30. */
    private final Map<String,TreeMap<Integer,double[]>> perks=new HashMap<>();
    private static TreeMap<Integer,double[]> perkDiscounts(JsonObject levels){
        var out=new TreeMap<Integer,double[]>();
        for(var e:levels.entrySet()){double[] d=new double[2];if(e.getValue().getAsJsonObject().has("perks"))for(var p:e.getValue().getAsJsonObject().getAsJsonArray("perks")){
            String key=p.getAsJsonArray().get(1).getAsString(),n=key.substring(key.lastIndexOf('_')+1);if(!n.matches("\\d{1,2}"))continue;
            if(key.contains(".repair_cost_"))d[0]=Integer.parseInt(n)/100d;else if(key.contains(".research_cost_"))d[1]=Integer.parseInt(n)/100d;}
            out.put(Integer.parseInt(e.getKey()),d);}
        return out;
    }

    Base base(String id){return id==null?null:bases.get(id);}
    Collection<Base> bases(){return bases.values();}
    synchronized int points(UUID ch,String base){return points.getOrDefault(ch,Map.of()).getOrDefault(base,0);}
    /** 1-based level; a base without levels has everything open. */
    int level(UUID ch,String base){
        var b=base(base);if(b==null){
            if("north_factions_block".equals(base)){int best=1;for(String id:List.of("duty","freedom","merc","covenant"))best=Math.max(best,level(ch,id));return best;}
            return 1000;}
        return levelAt(b,points(ch,base));
    }
    static int levelAt(Base b,int points){int level=1;while(level<b.max()&&points>=b.levels()[level])level++;return level;}
    int factionLevel(UUID ch,String faction){return level(ch,byFaction.get(faction));}
    ToIntFunction<String> levels(UUID ch){return faction->factionLevel(ch,faction);}
    /** Text key of a level name. The table of settlement_wnorth starts at 0 with an unused row. */
    static String levelKey(Base b,int level){return "cnps.faction."+b.faction()+".relation."+(b.faction().equals("settlement_wnorth")?level:level-1);}

    synchronized Gain add(UUID ch,String base,int amount){
        var b=base(base);if(b==null||amount<=0)return null;var own=points.computeIfAbsent(ch,k->new TreeMap<>());int old=own.getOrDefault(base,0),now=Math.min(b.levels()[b.max()-1],old+amount);
        if(now==old)return null;own.put(base,now);dirty=true;gained+=now-old;return new Gain(b,now-old,now,levelAt(b,old),levelAt(b,now));
    }
    synchronized void set(UUID ch,String base,int value){var b=base(base);if(b==null)return;points.computeIfAbsent(ch,k->new TreeMap<>()).put(base,Math.max(0,Math.min(b.levels()[b.max()-1],value)));dirty=true;}

    private static boolean stalkers(String faction){return faction==null||switch(faction){case "bandit","merc","covenant"->false;default->true;};}
    /** Base that profits from work done in a loot location. The north belongs to the player's own northern faction. */
    static String baseFor(String location,String faction){
        if(location==null)return null;
        return switch(location){
            case "bolota"->stalkers(faction)?"csky":"lodochnaya";
            case "kordon","agroprom","svalka","td"->stalkers(faction)?"garage":"foton2";
            case "bar","les","yama","armsklad","pd","mg","nbolota"->"rostok";
            case "zaton"->"bar_sever";
            default->faction!=null&&LEVELS.containsKey(faction)?faction:"rostok";};
    }
    /** "signal_activation": 5 in the game's own table. */
    Gain signal(UUID ch,String faction,String location){String base=baseFor(location,faction);return base==null?null:add(ch,base,5);}
    Gain den(UUID ch,String faction,String location){String base=baseFor(location,faction);return base==null?null:add(ch,base,scaled(dens.getOrDefault(location,10)));}
    int taskPoints(String base,boolean weekly){return base(base)==null?0:scaled(tasks.getOrDefault(base,8)*(weekly?weeklyFactor:1));}
    /** The northern side quests pay 22 (bloodsuckers) and 18 in the game's reward tables. */
    int questPoints(String id){return scaled(id.contains("_krovosos_")?22:id.startsWith("mission_")?18:quest);}
    /** Base an NPC quest counts for, by the place its giver lives in. */
    static String questBase(String place,String faction){
        return switch(place){case "Лодочная станция"->"lodochnaya";case "Ставка Атамана"->"csky";case "Кордон"->baseFor("kordon",faction);case "Лес","Бар"->"rostok";
            case "Наёмники"->"merc";case "Рубеж"->"duty";case "Заря"->"freedom";case "Завет"->"covenant";default->null;};
    }
    static String name(String base){return switch(base){case "csky"->"Ставка Атамана";case "lodochnaya"->"Лодочная станция";case "garage"->"Пожарная часть";case "foton2"->"Сельская школа";case "rostok"->"Бар";
        case "bar_sever"->"Бар «Пьяный Гейгер»";case "merc"->"Лагерь Наемников";case "duty"->"База «Рубежа»";case "freedom"->"База «Зари»";case "covenant"->"Обитель «Завета»";default->base;};}
    /** Text of /rep: one line per base. */
    String report(UUID ch){
        var out=new StringBuilder("Репутация на базах:");
        for(var b:bases.values()){int p=points(ch,b.id()),l=levelAt(b,p);out.append("\n").append(name(b.id())).append(" — уровень ").append(l).append(" из ").append(b.max()).append(l==b.max()?" (высший)":", очков "+p+" из "+b.levels()[l]);}
        return out.append("\nСкидка на ремонт ").append(Math.round(repairDiscount(ch)*100)).append(" %, на исследование ").append(Math.round(researchDiscount(ch)*100)).append(" %.").toString();
    }
    private int scaled(int points){return (int)Math.round(points*factor);}

    double repairDiscount(UUID ch){return best(ch,0);}
    double researchDiscount(UUID ch){return best(ch,1);}
    /** The best bonus of all bases counts everywhere, bonuses are not added up. */
    private double best(UUID ch,int kind){double best=0;for(var b:bases.values())for(var d:perks.get(b.id()).headMap(level(ch,b.id()),true).values())best=Math.max(best,d[kind]);return best;}

    /** accessRules of a trader, a group or a discount: a list (all must hold) or {rules, operator any|all|expression, expression "A|B&C"}. Unknown rules hold. */
    static Access access(JsonElement e){
        if(e==null||e.isJsonNull())return null;
        if(e.isJsonArray()){var all=new ArrayList<Access>();for(var r:e.getAsJsonArray()){var one=rule(r);if(one!=null)all.add(one);}return all.isEmpty()?null:(l,f)->all.stream().flatMap(a->a.missing(l,f).stream()).toList();}
        if(!e.isJsonObject())return null;var o=e.getAsJsonObject();if(!o.has("rules"))return rule(o);
        var named=new HashMap<String,Access>();var list=new ArrayList<Access>();
        for(var r:o.getAsJsonArray("rules")){var one=rule(r);if(one==null)one=(l,f)->List.of();list.add(one);if(r.getAsJsonObject().has("index"))named.put(r.getAsJsonObject().get("index").getAsString(),one);}
        if(list.isEmpty())return null;String operator=o.has("operator")?o.get("operator").getAsString():"all";
        if(operator.equals("any"))return (l,f)->list.stream().anyMatch(a->a.allows(l,f))?List.of():list.get(0).missing(l,f);
        if(operator.equals("expression")&&o.has("expression")){String text=o.get("expression").getAsString();
            return (l,f)->{for(String any:text.split("\\|")){boolean all=true;for(String name:any.split("&")){var a=named.get(name.replaceAll("[()\\s]",""));all&=a!=null&&a.allows(l,f);}if(all)return List.of();}var open=list.stream().flatMap(a->a.missing(l,f).stream()).limit(1).toList();return open.isEmpty()?List.of(LOW):open;};}
        return (l,f)->list.stream().flatMap(a->a.missing(l,f).stream()).toList();
    }
    static final String LOW="cnps.availability.desc.reputation";
    private static Access rule(JsonElement e){
        if(!e.isJsonObject())return null;var o=e.getAsJsonObject();String type=o.has("type")?o.get("type").getAsString():"";
        if(!type.equalsIgnoreCase("requiredFactionLevel")&&!type.equalsIgnoreCase("required_faction_level"))return null;
        String faction=o.get("faction").getAsString(),text=o.has("description")&&o.get("description").isJsonPrimitive()?o.get("description").getAsString():LOW;int level=o.get("level").getAsInt();
        return (l,f)->l.applyAsInt(faction)>=level?List.of():List.of(text);
    }
    static List<Discount> discounts(JsonElement e){
        var out=new ArrayList<Discount>();if(e!=null&&e.isJsonArray())for(var d:e.getAsJsonArray()){var o=d.getAsJsonObject();var access=access(o.get("accessRules"));if(o.has("amount"))out.add(new Discount(access,o.get("amount").getAsDouble()));}
        return List.copyOf(out);
    }
    static double best(List<Discount> all,ToIntFunction<String> level,String faction){double best=0;for(var d:all)if(d.amount()>best&&(d.access()==null||d.access().allows(level,faction)))best=d.amount();return best;}

    synchronized void tick(long now){if(dirty&&now-lastSave>3000)save(now);}
    private void save(long now){
        lastSave=now;var root=new JsonObject();points.forEach((id,own)->root.add(id.toString(),GSON.toJsonTree(own)));
        try{Path next=stateFile.resolveSibling(stateFile.getFileName()+".tmp");Files.write(next,GSON.toJson(root).getBytes(StandardCharsets.UTF_8));Files.move(next,stateFile,StandardCopyOption.REPLACE_EXISTING);dirty=false;}
        catch(IOException failed){error="save: "+failed;}
    }
    @Override public synchronized void close(){if(dirty)save(System.currentTimeMillis());}
    synchronized Map<String,Object> status(){return Map.of("bases",bases.size(),"characters",points.size(),"gained",gained,"error",error);}
}
