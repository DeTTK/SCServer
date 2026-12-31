package szserver.net;

import com.google.gson.*;
import szserver.inventory.ItemStack;
import szserver.util.GameResources;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * Contents of lootable objects. Herbs, barter pickups, safes, dig presets and hidden stashes use the game's tables. Ordinary
 * containers have none, so {@link #DEFAULTS} composes them from bundle/items_origins.json, loot/tainiki_loot.json and
 * bundle/filler_drop_groups.json; the file <data>/loot-containers.json overrides it.
 */
final class LootTables {
    /** whole = this very thing with its own state, for what a player has lost; null = a new one is made. */
    record Drop(int item,int count,int metadata,JsonObject tags,ItemStack whole){
        Drop(int item,int count,int metadata,JsonObject tags){this(item,count,metadata,tags,null);}
        static Drop of(ItemStack thing){return new Drop(thing.id(),thing.count(),thing.metadata(),null,thing);}
        Drop part(int n){return new Drop(item,n,metadata,tags,whole);}
        ItemStack look(){return whole==null?new ItemStack(item,count,metadata,new byte[0]):whole.count(count);}
    }
    /** {times} draws with {chance} each from {from}; {extra} = up to that many more pieces; force = never empty. */
    record Rule(String from,double chance,int times,int extra,boolean force){}
    private record Entry(String id,int size,int variance,int metadata,JsonObject tags,double weight){}
    private record Pool(int[] items,double[] weights){}

    /** Location key (WorldLoot prefix) -> {stash table, sale-item tier}. agroprom, td and nbolota have no table and use another one. */
    private static final Map<String,String[]> PLACES=new HashMap<>();
    static{
        for(String[] p:new String[][]{{"bolota","болота_тайники","npc"},{"kordon","кордон_тайники","npc"},{"svalka","свалка_тайники","npc"},
            {"agroprom","свалка_тайники","npc"},{"td","свалка_тайники","npc"},{"bar","бар_тайники","npc"},{"les","лес_яма_тайники","npc"},{"yama","лес_яма_тайники","npc"},
            {"mg","трясина_мг_тайники","npc"},{"nbolota","трясина_мг_тайники","npc"},{"armsklad","армы_тайники","npc"},{"pd","пд_тайники","npc"},
            {"mines","новый_север_тайники","npc_north"},{"hazard","новый_север_тайники","npc_north"},{"forge","новый_север_тайники","npc_north"},
            {"inflow","новый_север_тайники","npc_north"},{"maze","новый_север_тайники","npc_north"},
            {"zaton","затон_тайники","npc_wild"},{"limansk","лиманск_тайники","npc_limansk"}})PLACES.put(p[0],new String[]{p[1],p[2]});
    }
    /** Northern sub-locations without tables use those of their parent location. */
    private static final Map<String,String> RENAMED=Map.of("barrier","inflow","hrop","inflow","serpentine","mines","institute","mines");
    private static String renamed(String name){if(name==null)return null;int cut=0;while(cut<name.length()&&Character.isLetter(name.charAt(cut)))cut++;String other=RENAMED.get(name.substring(0,cut));return other==null?name:other+name.substring(cut);}
    static final String DEFAULTS="""
    {
      "enabled":true,
      "refillMinutes":[25,40],
      "halfLootedMinutes":25,
      "emptyChance":0.07,
      "herbRespawnMinutes":[20,40],
      "barterPickupRespawnMinutes":[60,90],
      "digRespawnFactor":3,
      "digRestMinutes":15,
      "digNeedsDetector":true,
      "campChestMinutes":10,
      "bodyPartChance":0.2,
      "bodyMinutes":2,
      "families":{
        "house":[{"from":"origin:home_furniture","chance":0.75,"times":2,"extra":1},{"from":"origin:garbage","chance":0.45},{"from":"place:med","chance":0.35},
                 {"from":"filler:@npc","chance":0.10},{"from":"place:brt"},{"from":"origin:vinyl_lootable","chance":0.004}],
        "large_boxes":[{"from":"origin:home_furniture","chance":0.8,"times":3,"extra":1},{"from":"origin:garbage","chance":0.6},{"from":"place:brt"}],
        "technic":[{"from":"origin:technic","chance":0.75,"times":2,"extra":1},{"from":"origin:garbage","chance":0.35},{"from":"place:med","chance":0.15},
                 {"from":"filler:@npc","chance":0.10},{"from":"place:brt"},{"from":"place:upg","times":2}],
        "hospital":[{"from":"place:med","force":true},{"from":"place:med","chance":0.6},{"from":"origin:medicine","chance":0.6},{"from":"items:misc.tourniquet,misc.iodine_solution,misc.ammonia,misc.boric_acid","chance":0.35},
                 {"from":"place:brt"}],
        "military":[{"from":"place:amm","force":true},{"from":"place:amm"},{"from":"place:exp","times":2},{"from":"place:med","chance":0.7},{"from":"origin:technic","chance":0.3},
                 {"from":"origin:military_objects","chance":0.2},{"from":"place:brt","times":2},{"from":"place:upg","times":2}],
        "vault":[{"from":"origin:vault","chance":0.85,"times":2},{"from":"filler:@npc","chance":0.6},{"from":"place:brt","chance":0.3,"force":true},{"from":"place:med","chance":0.4},{"from":"place:upg","times":4}],
        "stash":[{"from":"place:all"},{"from":"origin:stashes","chance":0.7}],
        "fraction_box":[{"from":"filler:@npc","chance":0.8,"times":2},{"from":"place:amm","force":true},{"from":"origin:stashes","chance":0.4},{"from":"place:upg","times":4}],
        "den_mutant":[{"from":"filler:@mob","times":3,"extra":1},{"from":"filler:@npc","times":2,"extra":1}],
        "den_zombie":[{"from":"filler:@npc","times":3,"extra":1},{"from":"origin:zombie_camp","times":2,"extra":1}],
        "den_human":[{"from":"filler:@npc","times":3,"extra":1},{"from":"origin:human_camp","times":2,"extra":1}],
        "north_base":[{"from":"items:lootbox.ffa_sleeves_1_tier","times":2},{"from":"items:brt.ffa_token","extra":1},{"from":"items:lootbox.faction_weapon"},
                 {"from":"items:brt.sever.capture","times":2},{"from":"items:scheme.rpd_dsa,scheme.aek965","chance":0.2}],
        "north_outpost":[{"from":"items:lootbox.ffa_sleeves_3_tier"},{"from":"items:brt.ffa_token","chance":0.5},{"from":"items:lootbox.faction_weapon","chance":0.3},
                 {"from":"items:brt.sever.capture"}]
      }
    }
    """;
    private final Path configs;private final Economy economy;private final Function<String,JsonObject> definitions;private final Function<double[],String> place;
    private final Map<String,List<List<Entry>>> tables=new HashMap<>();private final Map<String,Pool> pools=new HashMap<>();
    private final Map<String,JsonObject> digs=new HashMap<>();private final Map<String,List<Rule>> families=new HashMap<>();
    private JsonObject settings=new JsonObject();private String error="";private long rolls,unknown;
    /** definitions: scene object name -> config entry; place: {x,z} -> location key or null. */
    LootTables(Path configs,Economy economy,Function<String,JsonObject> definitions,Function<double[],String> place,Path file){
        this.configs=configs;this.economy=economy;this.definitions=definitions;this.place=place;loadData();loadSettings(file);
    }
    private void loadData(){
        try{var paths=new ArrayList<Path>();Path base=configs.resolve("assets/customitems/loot.json");if(GameResources.isFile(base))paths.add(base);
            try(var walk=GameResources.walk(configs.resolve("assets/customitems/loot"))){walk.filter(p->p.toString().endsWith(".json")).forEach(paths::add);}
            for(Path p:paths)try{for(var t:json(p).entrySet())if(t.getValue().isJsonArray())tables.putIfAbsent(t.getKey(),table(t.getValue().getAsJsonArray()));}catch(RuntimeException bad){error=p.getFileName()+": "+bad.getClass().getSimpleName();}
            for(var o:json(configs.resolve("assets/bundle/items_origins.json")).entrySet()){String k=o.getKey();if(k.startsWith("item_origins.")&&k.endsWith(".name")&&o.getValue().isJsonArray())pools.put("origin:"+k.substring(13,k.length()-5),pool(o.getValue().getAsJsonArray(),true));}
            for(var o:json(configs.resolve("assets/bundle/filler_drop_groups.json")).entrySet())if(o.getValue().isJsonArray())pools.put("filler:"+o.getKey(),pool(o.getValue().getAsJsonArray(),true));
            for(var o:json(configs.resolve("assets/stalker/mine_presets.json")).entrySet())if(o.getValue().isJsonObject())digs.put(o.getKey(),o.getValue().getAsJsonObject());
        }catch(IOException|RuntimeException failure){error=failure.getClass().getSimpleName()+": "+failure.getMessage();}
    }
    private static JsonObject json(Path p)throws IOException{return Economy.parseJson5(GameResources.readString(p).replaceAll("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f]",""));}
    void loadSettings(Path file){
        JsonObject defaults=JsonParser.parseString(DEFAULTS).getAsJsonObject();settings=defaults;
        if(file!=null)try{if(Files.exists(file))settings=JsonParser.parseString(Files.readString(file)).getAsJsonObject();else Files.writeString(file,DEFAULTS,StandardCharsets.UTF_8);}catch(IOException|RuntimeException bad){error="loot-containers.json: "+bad.getMessage();settings=defaults;}
        for(var e:defaults.entrySet())if(!settings.has(e.getKey()))settings.add(e.getKey(),e.getValue());
        // A stale local setting must not turn a kill into a failed server tick, or change unrelated settings.
        for(String key:List.of("bodyPartChance","bodyMinutes","campChestMinutes")){
            try{
                double value=number(key);
                if(!Double.isFinite(value)||value<0||value>(key.equals("bodyPartChance")?1:Long.MAX_VALUE/60_000_000_000L))
                    throw new IllegalArgumentException(key);
            }catch(RuntimeException invalid){
                error="loot-containers.json: invalid "+key;settings.add(key,defaults.get(key));
            }
        }
        var builtins=defaults.getAsJsonObject("families");
        if(!settings.get("families").isJsonObject()){
            error="loot-containers.json: invalid families";settings.add("families",builtins);
        }
        var configured=settings.getAsJsonObject("families");
        for(var e:builtins.entrySet())if(!configured.has(e.getKey()))configured.add(e.getKey(),e.getValue());
        families.clear();
        for(var f:configured.entrySet()){
            try{families.put(f.getKey(),rules(f.getValue()));}
            catch(RuntimeException invalid){
                error="loot-containers.json: invalid family "+f.getKey();
                if(builtins.has(f.getKey()))families.put(f.getKey(),rules(builtins.get(f.getKey())));
            }
        }
    }
    private static List<Rule> rules(JsonElement data){
        var rules=new ArrayList<Rule>();
        for(var r:data.getAsJsonArray()){
            var o=r.getAsJsonObject();
            double chance=o.has("chance")?o.get("chance").getAsDouble():1;
            int times=o.has("times")?o.get("times").getAsInt():1,extra=o.has("extra")?o.get("extra").getAsInt():0;
            if(!Double.isFinite(chance)||chance<0||chance>1||times<0||times>10000||extra<0||extra>=10000)
                throw new IllegalArgumentException("loot_rule");
            rules.add(new Rule(o.get("from").getAsString(),chance,times,extra,o.has("force")&&o.get("force").getAsBoolean()));
        }
        return List.copyOf(rules);
    }
    double number(String key){return settings.get(key).getAsDouble();}
    boolean flag(String key){return settings.get(key).getAsBoolean();}
    long minutes(String key,RandomGenerator random){var a=settings.getAsJsonArray(key);double lo=a.get(0).getAsDouble(),hi=a.get(1).getAsDouble();return (long)((lo+(hi-lo)*random.nextDouble())*60_000);}

    /** Rows without "stack" mean "nothing"; a group can also be an object {name, entryList, groupDropProbability}. */
    private static List<List<Entry>> table(JsonArray groups){
        var out=new ArrayList<List<Entry>>();
        for(var g:groups){JsonArray rows=g.isJsonArray()?g.getAsJsonArray():g.isJsonObject()&&g.getAsJsonObject().has("entryList")?g.getAsJsonObject().getAsJsonArray("entryList"):null;if(rows==null)continue;var list=new ArrayList<Entry>();
            for(var r:rows){if(!r.isJsonObject())continue;var o=r.getAsJsonObject();JsonObject s=o.has("stack")&&o.get("stack").isJsonObject()?o.getAsJsonObject("stack"):o.has("id")?o:null;double w=o.has("weight")?o.get("weight").getAsDouble():1;
                if(s==null||!s.has("id")){list.add(new Entry(null,0,0,0,null,w));continue;}
                JsonObject tags=s.has("tag")&&s.get("tag").isJsonObject()&&s.getAsJsonObject("tag").size()>0?s.getAsJsonObject("tag"):null;
                list.add(new Entry(s.get("id").getAsString(),integer(s,"stackSize",1),integer(s,"stackSizeVariance",0),integer(s,"itemDamage",0),tags,w));}
            if(!list.isEmpty())out.add(List.copyOf(list));}
        return List.copyOf(out);
    }
    private static int integer(JsonObject o,String key,int otherwise){return o.has(key)&&o.get(key).isJsonPrimitive()?o.get(key).getAsInt():otherwise;}
    /** The lists have no weights: weight = 1 / sqrt(200 + trader price), so cheap items are common. */
    private Pool pool(JsonArray names,boolean priced){
        var items=new ArrayList<Integer>();var weights=new ArrayList<Double>();
        for(var n:names){Integer id=n.isJsonPrimitive()?economy.resolveItem(n.getAsString()):null;if(id==null){unknown++;continue;}if(id==26560)continue; // placeholder row
            Double price=priced?economy.unitSell(id):null;items.add(id);weights.add(1/Math.sqrt(200+(price==null?400:price)));}
        return new Pool(items.stream().mapToInt(Integer::intValue).toArray(),weights.stream().mapToDouble(Double::doubleValue).toArray());
    }
    private void drawPool(Pool pool,int extra,RandomGenerator random,List<Drop> out){
        if(pool==null||pool.items().length==0)return;double total=0;for(double w:pool.weights())total+=w;double pick=random.nextDouble()*total;
        for(int i=0;i<pool.items().length;i++){pick-=pool.weights()[i];if(pick<=0||i==pool.items().length-1){out.add(new Drop(pool.items()[i],1+(extra>0?random.nextInt(extra+1):0),0,null));return;}}
    }
    private void drawGroup(List<Entry> group,boolean force,RandomGenerator random,List<Drop> out){
        double total=0;for(var e:group)if(!force||e.id()!=null)total+=e.weight();if(total<=0)return;double pick=random.nextDouble()*total;
        for(var e:group){if(force&&e.id()==null)continue;pick-=e.weight();if(pick>0)continue;if(e.id()!=null){Integer item=economy.resolveItem(e.id());int count=e.size()+(e.variance()>0?random.nextInt(e.variance()):0);
            if(item==null)unknown++;else if(count>0)out.add(new Drop(item,count,e.metadata(),e.tags()));}return;}
    }
    /** One roll of a table, one result per group. */
    List<Drop> roll(String name,RandomGenerator random){var out=new ArrayList<Drop>();var t=tables.get(name);if(t!=null)for(var g:t)drawGroup(g,false,random,out);return out;}
    boolean hasTable(String name){return name!=null&&tables.containsKey(name);}
    boolean hasPool(String name){var p=pools.get(name);return p!=null&&p.items().length>0;}
    int[] poolItems(String name){var p=pools.get(name);return p==null?new int[0]:p.items().clone();}
    Map<String,List<Rule>> families(){return families;}

    String place(double x,double z){return place.apply(new double[]{x,z});}
    private static String kindOf(String id){for(String[] k:new String[][]{{"amm.","amm"},{"exp.","exp"},{"med.","med"},{"food.","med"},{"plate.","med"},{"brt.","brt"},{"upg.","upg"},{"filler.","filler"}})if(id!=null&&id.startsWith(k[0]))return k[1];return "";}
    private void draw(Rule rule,String location,RandomGenerator random,List<Drop> out){
        String[] where=PLACES.getOrDefault(location==null?"kordon":location,PLACES.get("kordon"));
        for(int i=0;i<rule.times();i++){
            if(rule.chance()<1&&random.nextDouble()>=rule.chance())continue;
            String from=rule.from();
            if(from.equals("place:all"))out.addAll(roll(where[0],random));
            else if(from.startsWith("place:")){for(var g:tables.getOrDefault(where[0],List.of())){String kind="";for(var e:g)if(e.id()!=null){kind=kindOf(e.id());break;}if(kind.equals(from.substring(6)))drawGroup(g,rule.force(),random,out);}}
            else if(from.startsWith("table:"))out.addAll(roll(from.substring(6),random));
            else if(from.startsWith("items:")){String[] ids=from.substring(6).split(",");Integer id=economy.resolveItem(ids[random.nextInt(ids.length)]);if(id!=null)out.add(new Drop(id,1+(rule.extra()>0?random.nextInt(rule.extra()+1):0),0,null));}
            else drawPool(pools.get(from.replace("@npc",where[1]).replace("@mob",where[1].replace("npc","mob"))),rule.extra(),random,out);
        }
    }
    /** Merges equal plain items into one pile. */
    static List<Drop> merge(List<Drop> drops){
        var out=new ArrayList<Drop>();next:for(var d:drops){if(d.tags()==null&&d.whole()==null)for(int i=0;i<out.size();i++){var o=out.get(i);if(o.item()==d.item()&&o.metadata()==d.metadata()&&o.tags()==null&&o.whole()==null){out.set(i,new Drop(o.item(),o.count()+d.count(),o.metadata(),null));continue next;}}out.add(d);}
        return out;
    }
    private static String text(JsonObject o,String key){return o!=null&&o.has(key)&&o.get(key).isJsonPrimitive()?o.get(key).getAsString():null;}
    /** items_category_id of a "lootable" object; null = cannot be opened. */
    String family(String asset){return text(definitions.apply(asset),"items_category_id");}
    String nameKey(String asset){return text(definitions.apply(asset),"name");}
    /** Config faction ids (plural) that may not open this box. */
    Set<String> forbidden(String asset){var o=definitions.apply(asset);var out=new HashSet<String>();if(o!=null&&o.has("forbidden_factions")&&o.get("forbidden_factions").isJsonArray())for(var f:o.getAsJsonArray("forbidden_factions"))out.add(f.getAsString());return out;}
    List<Drop> container(String asset,double x,double z,RandomGenerator random){
        var rules=families.get(String.valueOf(family(asset)));if(rules==null)return List.of();rolls++;
        if(random.nextDouble()<number("emptyChance"))return List.of();
        var out=new ArrayList<Drop>();String location=place(x,z);for(var r:rules)draw(r,location,random,out);return merge(out);
    }
    static final int DEN_ITEMS=4;
    private static final Set<String> SOUTH=Set.of("bolota","kordon","agroprom","svalka","td","bar","les","yama","armsklad","pd","mg","nbolota");
    /** Reward box of a cleared den: at least four kinds of things to sell and the barter resource of the location, one per creature. */
    List<Drop> den(double x,double z,WorldCamps.Den den,int kills,RandomGenerator random){
        boolean mutants=den.kind()==WorldCamps.Kind.MUTANT,people=den.kind()==WorldCamps.Kind.FIGHTER;
        String location=place(x,z);if(location==null)location="kordon";rolls++;var barter=new ArrayList<Drop>();for(int i=0;i<kills;i++)barter.addAll(roll(location+(mutants?"_mob":"_npc"),random));
        String better=people?switch(den.post()){case "base"->"_base_upg";case "outpost"->"_evacuation_upg";default->"_npc_upg";}:"_npc_upg";if(!tables.containsKey(location+better))better="_npc_upg";
        if(!mutants)for(int i=0;i<kills;i++)barter.addAll(roll(location+better,random)); // upgrade tools, in the North also safe keys
        // data fragments; the anomalies that give them in the real game do not exist here
        if(!mutants)for(int i=0;i<kills;i+=2)barter.addAll(roll(location+"_node",random));
        if(people&&(den.post().equals("outpost")||den.post().equals("base")))for(String extra:tables.containsKey(location+"_outposts")?List.of("_outposts"):List.of("_airdrop","_airdrop_default","_boss"))barter.addAll(roll(location+extra,random));
        var rules=families.getOrDefault(mutants?"den_mutant":people&&families.containsKey("den_human")?"den_human":"den_zombie",List.of());List<Drop> goods=List.of();
        for(int i=0;i<12&&goods.size()<DEN_ITEMS;i++){var more=new ArrayList<Drop>(goods);for(var r:rules)draw(r,location,random,more);more.removeIf(d->economy.unitSell(d.item())==null);goods=merge(more);}
        // crimson casings, tokens and gun parts come from the big fights in the North
        if(people&&!SOUTH.contains(location))for(var r:families.getOrDefault("north_"+den.post(),List.of()))draw(r,location,random,barter);
        var out=new ArrayList<Drop>(goods);out.addAll(merge(barter));return out;
    }
    /** What a dead man has in his pockets. */
    List<Drop> pockets(double x,double z,RandomGenerator random){String location=place(x,z);var out=new ArrayList<Drop>();draw(new Rule("filler:@npc",1,1,0,false),location,random,out);return out;}
    /** Drops of a herb, mineral or barter pickup. */
    List<Drop> collectible(String asset,RandomGenerator random){String loot=collectibleTable(asset);rolls++;return loot==null?List.of():roll(loot,random);}
    String collectibleTable(String asset){String loot=text(definitions.apply(asset),"loot");return loot==null||tables.containsKey(loot)?loot:renamed(loot);}
    int cooldownSeconds(String asset){var o=definitions.apply(asset);return o==null||!o.has("cooldown")?0:o.get("cooldown").getAsInt();}
    static boolean barterPickup(String asset){return asset.endsWith("_collectible")&&asset.contains(".mob");}
    record SafeRules(String loot,Integer key,long wipeSeconds){}
    SafeRules safe(String asset,double x,double z){
        var o=definitions.apply(asset);if(o==null)return null;String loot=text(o,"loot_id"),where=place(x,z);
        if(loot!=null&&"zaton".equals(where)&&hasTable(loot+"_wnorth"))loot+="_wnorth"; // Zaton safes use the _wnorth variant
        String wipe=text(o,"time_to_wipe");return new SafeRules(loot,economy.resolveItem(text(o,"required_key_item")),wipe==null?600:java.time.Duration.parse(wipe).toSeconds());
    }
    List<Drop> safeLoot(SafeRules rules,RandomGenerator random){rolls++;return merge(roll(rules.loot(),random));}
    /** Box of a found signal: a table of signal_loot.json and things to sell. */
    List<Drop> signal(String table,String filler,RandomGenerator random){var out=new ArrayList<Drop>(roll(table,random));var goods=pools.get("filler:"+filler);if(goods!=null)drawPool(goods,0,random,out);return merge(out);}
    /** Presets of the open world only; the others belong to quests and daily tasks. */
    private JsonObject digPreset(String preset){var p=digs.get(preset);return p!=null?p:digs.get(renamed(preset));}
    boolean digOpen(String preset){var p=digPreset(preset);return p!=null&&p.has("loot")&&p.get("loot").isJsonObject();}
    boolean digKnown(String preset){return digPreset(preset)!=null;}
    Set<Integer> detectors(String preset){var p=digPreset(preset);var out=new HashSet<Integer>();if(p!=null&&p.has("allowedDetectors"))for(var d:p.getAsJsonArray("allowedDetectors"))out.add(d.getAsInt());return out;}
    /** Search radius per metal detector, stalker/items/mining: passive_scan_radius in the backpack, active_scan_radius in the hands. */
    private static final Map<Integer,double[]> SCAN=Map.of(10050,new double[]{25,10},10051,new double[]{20,8},10052,new double[]{30,30},10053,new double[]{25,25});
    static double scanRadius(int detector,boolean hands){return SCAN.getOrDefault(detector,new double[]{10,10})[hands?1:0];}
    static boolean metalDetector(int item){return SCAN.containsKey(item);}
    static final double WIDEST_SCAN=30;
    /** Seconds until the next hidden stash of this kind appears. */
    double digSeconds(String preset){var p=digPreset(preset);return p==null||!p.has("spawnRateSec")?60:Math.max(1,p.get("spawnRateSec").getAsDouble());}
    List<Drop> dig(String preset,RandomGenerator random){
        var p=digPreset(preset);if(p==null)return List.of();rolls++;var out=new ArrayList<Drop>();
        if(p.has("stashLootId")&&p.get("stashLootId").isJsonPrimitive())out.addAll(roll(p.get("stashLootId").getAsString(),random));
        if(p.has("loot")&&p.get("loot").isJsonObject()){var l=p.getAsJsonObject("loot");
            for(String part:List.of("fairShareDrop","sharedDrop"))if(l.has(part)&&l.get(part).isJsonObject())out.addAll(roll(String.valueOf(text(l.getAsJsonObject(part),"loot")),random));
            if(l.has("bonusDrop"))out.addAll(roll(String.valueOf(text(l,"bonusDrop")),random));
            if(l.has("fillerDrop")&&l.get("fillerDrop").isJsonObject())drawPool(pools.get("filler:"+text(l.getAsJsonObject("fillerDrop"),"itemClass")),0,random,out);}
        return merge(out);
    }
    Map<String,Object> status(){return Map.of("tables",tables.size(),"pools",pools.size(),"digPresets",digs.size(),"rolls",rolls,"unknownItems",unknown,"error",error);}
}
