package szserver.net;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.random.RandomGenerator;

/** New Year gifts and storm artefacts: which loot table is rolled where. Data: gift-sources.json and storm-artefacts.json. */
final class NyRewards {
    /** Keys of "gifts" in the file. */
    enum Source{MUTANT,PEOPLE,NODE,DIG,OUTPOST,AIRDROP}
    /** Keys of "storms": the dangerous mutant, a killed zombie or soldier, a finished event. */
    enum Storm{BOSS,PEOPLE,EVENT}
    record Artefact(int item,int quality,JsonObject tags){}
    private record Frost(String table,int amount,int fullAtPlayers,double[] quality){}
    private final LootTables tables;private final JsonObject root;private final Set<String> dropTags=new HashSet<>();private final Map<String,Frost> frost=new HashMap<>();

    NyRewards(LootTables tables)throws java.io.IOException{
        this.tables=tables;root=JsonParser.parseString(resource("gift-sources.json")).getAsJsonObject();
        for(var t:root.getAsJsonArray("dropTags"))dropTags.add(t.getAsString());
        for(var e:JsonParser.parseString(resource("storm-artefacts.json")).getAsJsonObject().getAsJsonObject("locations").entrySet()){
            var o=e.getValue().getAsJsonObject();var q=o.getAsJsonArray("quality");double[] weights=new double[q.size()];for(int i=0;i<weights.length;i++)weights[i]=q.get(i).getAsDouble();
            frost.put(e.getKey(),new Frost(o.get("table").getAsString(),o.get("amount").getAsInt(),o.get("fullAtPlayers").getAsInt(),weights));
        }
    }
    static String resource(String name)throws java.io.IOException{
        try(var in=NyRewards.class.getResourceAsStream("newyear/"+name)){if(in==null)throw new java.io.FileNotFoundException(name);return new String(in.readAllBytes(),StandardCharsets.UTF_8);}
    }
    /** location = WorldLoot.locationKey, area = WorldLoot.locationName (may be null). Null = no such table. */
    String table(String location,String area,Source source){
        if(location==null||!root.getAsJsonObject("locations").has(location))return null;
        var place=area!=null&&root.getAsJsonObject("areas").has(area)?root.getAsJsonObject("areas").getAsJsonObject(area):root.getAsJsonObject("locations").getAsJsonObject(location);
        return text(root.getAsJsonObject("gifts").getAsJsonObject(place.get("gifts").getAsString()),source.name());
    }
    String table(String location,Storm kind){
        if(location==null||!root.getAsJsonObject("locations").has(location))return null;var place=root.getAsJsonObject("locations").getAsJsonObject(location);
        return place.has("storm")?text(root.getAsJsonObject("storms").getAsJsonObject(place.get("storm").getAsString()),kind.name()):null;
    }
    private static String text(JsonObject o,String key){key=key.toLowerCase(Locale.ROOT);return o.has(key)?o.get(key).getAsString():null;}

    List<LootTables.Drop> roll(String table,RandomGenerator random){return table==null?List.of():clean(tables.roll(table,random));}
    /** Gifts for the reward box of a cleared den or camp. */
    List<LootTables.Drop> den(String location,String area,WorldCamps.Den den,int kills,RandomGenerator random){
        boolean mutants=den.kind()==WorldCamps.Kind.MUTANT;var out=new ArrayList<LootTables.Drop>();
        for(int i=0;i<kills;i++)out.addAll(roll(table(location,area,mutants?Source.MUTANT:Source.PEOPLE),random));
        if(!mutants)for(int i=0;i<kills;i+=2)out.addAll(roll(table(location,area,Source.NODE),random));
        if(den.kind()==WorldCamps.Kind.FIGHTER&&Set.of("outpost","base").contains(den.post())){
            String table=table(location,area,Source.OUTPOST);out.addAll(roll(table!=null?table:table(location,area,Source.AIRDROP),random));}
        switch(WorldCamps.type(den)){ // events of a snowstorm
            case "storm:boss"->out.addAll(roll(table(location,Storm.BOSS),random));
            case "storm:zombie"->{for(int i=0;i<kills;i++)out.addAll(roll(table(location,Storm.PEOPLE),random));}
            case "storm:rescue","storm:heater","storm:ice"->out.addAll(roll(table(location,Storm.EVENT),random));
            default->{}
        }
        return out;
    }
    /** Contents of a gift or supply box picked up from the ground. */
    List<LootTables.Drop> pickup(String asset,RandomGenerator random){return clean(tables.collectible(asset,random));}
    /** Without the tags that make an item vanish on a date. */
    private List<LootTables.Drop> clean(List<LootTables.Drop> drops){
        var out=new ArrayList<LootTables.Drop>(drops.size());
        for(var d:drops){
            if(d.tags()==null||dropTags.stream().noneMatch(d.tags()::has)){out.add(d);continue;}
            var tags=d.tags().deepCopy();dropTags.forEach(tags::remove);out.add(new LootTables.Drop(d.item(),d.count(),d.metadata(),tags.isEmpty()?null:tags));
        }
        return out;
    }
    /** Game object of a gift lying on the ground: ny_box0 to ny_box4. */
    String groundGift(String location,RandomGenerator random){
        var place=root.getAsJsonObject("locations").getAsJsonObject(location);var weights=place.getAsJsonArray("groundSizes");double[] w=new double[weights.size()];for(int i=0;i<w.length;i++)w[i]=weights.get(i).getAsDouble();
        return "ny_box"+pick(w,random);
    }
    /** Box with alcohol and burners, only during a storm; null in Limansk. */
    String supplyBox(String location){return text(root.getAsJsonObject("locations").getAsJsonObject(location),"supplies");}

    /** Artefacts of one storm on a full server, 0 = none here. */
    int stormArtefacts(String location){var f=frost.get(location);return f==null?0:f.amount();}
    Artefact stormArtefact(String location,RandomGenerator random){
        var f=frost.get(location);if(f==null)return null;var drops=clean(tables.roll(f.table(),random));if(drops.isEmpty())return null;var d=drops.get(0);
        return new Artefact(d.item(),pick(f.quality(),random),d.tags()==null?new JsonObject():d.tags().deepCopy());
    }
    private static int pick(double[] weights,RandomGenerator random){double sum=0;for(double w:weights)sum+=w;double at=random.nextDouble()*sum;for(int i=0;i<weights.length;i++)if(weights[i]>0&&(at-=weights[i])<0)return i;for(int i=weights.length;i-->0;)if(weights[i]>0)return i;return 0;}
}
