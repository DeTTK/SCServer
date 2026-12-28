package szserver.net;

import java.nio.file.Path;
import java.util.*;
import szserver.util.GameResources;
import szserver.world.World;

/** Respawn places of the bases (bundle/savepoints.json): a player comes back at the last base visited that takes the faction in. */
final class SavePoints {
    private record Point(World.Vec at,List<String[]> rules){}
    private static final Map<String,String> IDS=Map.of("csky","fallback_stalkers","lodochnaya","fallback_bandits","agro","savepoint_agroprom");
    private final Map<String,Point> points=new HashMap<>();private String error="";

    SavePoints(Path configs){
        try{
            for(var e:Economy.parseJson5("{\"rows\":"+GameResources.readString(configs.resolve("assets/bundle/savepoints.json"))+"}").getAsJsonArray("rows")){
                var o=e.getAsJsonObject();if(!o.has("area_region")||o.get("area_region").isJsonNull()||!o.has("respawn_position"))continue;
                var p=o.getAsJsonObject("respawn_position").getAsJsonArray("pos");var rules=new ArrayList<String[]>();
                if(o.has("rules"))for(var r:o.getAsJsonArray("rules")){var rule=r.getAsJsonObject();if(rule.has("alliance_id"))
                    rules.add(new String[]{rule.get("alliance_id").getAsString(),rule.has("relation")?rule.get("relation").getAsString():""});}
                points.put(o.get("id").getAsString(),new Point(new World.Vec(p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble()),List.copyOf(rules)));
            }
        }catch(Exception unreadable){error=unreadable.getClass().getSimpleName()+": "+unreadable.getMessage();}
    }
    /** Place to come back to after a visit to this base, or null. */
    World.Vec of(String base,String faction){
        var point=points.get(IDS.getOrDefault(base,"savepoint_"+base));
        return point!=null&&Traders.admits(point.rules(),faction)?point.at():null;
    }
    int size(){return points.size();}
    String error(){return error;}
}
