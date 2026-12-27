package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import szserver.world.HazardZone;
import java.nio.file.*;
import java.util.*;

/**
 * Dose from the placed infection volumes and from locations infected as a whole. A protection pocket cancels everything; of
 * each kind the strongest volume counts, and protection must beat the highest level. Doses are per 20 Hz tick.
 */
final class Hazards {
    record Dose(float strength,int level){}
    private record Constant(String kind,float power,int level){}
    private final Path file;private final Map<String,List<Constant>> locations=new HashMap<>();
    private boolean enabled=true;private float factor=1;private String error="";
    long queries,errors,zones;
    Hazards(Path data,Path configs){
        file=data.resolve("hazards.json");
        try{if(Files.isRegularFile(file)){var j=JsonParser.parseString(Files.readString(file)).getAsJsonObject();if(j.has("enabled"))enabled=j.get("enabled").getAsBoolean();if(j.has("factor"))factor=valid(j.get("factor").getAsFloat());}else save();}
        catch(Exception invalid){error="hazards.json: "+invalid.getMessage();}
        try{
            for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/bundle/contaminated_locations.json"))).getAsJsonArray("locations")){
                var o=e.getAsJsonObject();if(!o.has("location"))continue;var list=new ArrayList<Constant>();
                for(var c:o.getAsJsonArray("contamination")){var v=c.getAsJsonObject();list.add(new Constant(v.get("type").getAsString(),v.get("power").getAsFloat(),v.get("level").getAsInt()));}
                locations.put(o.get("location").getAsString(),List.copyOf(list));
            }
        }catch(Exception missing){error+=" contaminated_locations.json: "+missing.getClass().getSimpleName();}
    }
    boolean enabled(){return enabled;}
    float factor(){return factor;}
    void set(boolean on,float value){enabled=on;factor=valid(value);try{save();}catch(java.io.IOException failed){error="hazards.json: "+failed.getMessage();}}
    private static float valid(float v){if(!Float.isFinite(v)||v<0||v>10)throw new IllegalArgumentException("Множитель от 0 до 10.");return v;}
    private void save()throws java.io.IOException{var j=new JsonObject();j.addProperty("enabled",enabled);j.addProperty("factor",factor);Files.writeString(file,j.toString());}
    /** location = WorldLoot prefix ("nbolota", "maze", ...) or null. */
    Map<String,Dose> doses(List<HazardZone> near,String location,double x,double y,double z){
        if(!enabled||factor==0)return Map.of();
        var out=new TreeMap<String,Dose>();
        for(var zone:near){
            var r=zone.reading(x,y,z);if(!(r.strength()>0))continue;
            if(zone.protection())return Map.of();
            add(out,zone.kind(),r.strength(),r.level());
        }
        if(location!=null)for(var e:locations.entrySet())if(e.getKey().equals(location)||e.getKey().startsWith("north_"+location+"_")){for(var c:e.getValue())add(out,c.kind(),c.power(),c.level());break;}
        return out.isEmpty()?Map.of():Collections.unmodifiableMap(out);
    }
    private void add(Map<String,Dose> out,String kind,float strength,int level){
        out.merge(kind,new Dose(strength*factor,Math.max(1,level)),(a,b)->new Dose(Math.max(a.strength(),b.strength()),Math.max(a.level(),b.level())));
    }
    Map<String,Object> status(){return Map.of("enabled",enabled,"factor",factor,"locations",locations.size(),"queries",queries,"errors",errors,"zonesNear",zones,"error",error);}
}
