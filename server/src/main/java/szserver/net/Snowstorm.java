package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Winter and its snowstorms. Rules from assets/bundle/snowstorm/snowstorm.json; settings and times in {@code <data>/events.json}:
 * {"winter":"auto|on|off","snowstorm":{"enabled":true,"nextStart":epochMillis,"lastEnd":epochMillis}}. "auto" = December to February.
 */
final class Snowstorm {
    enum Phase{PREPARATION,ACTIVE,ENDING}
    /** Cold of a location: points per second up to the limit, only where the sky light is at least this bright. */
    record Cold(String sickness,float perSecond,float limit,int light){}
    private record Range(long min,long max){long pick(){return max<=min?min:ThreadLocalRandom.current().nextLong(min,max+1);}}
    private static final String ALL="<ALL>";
    private final Path file;
    private final long[] phases=new long[3];
    private final long notice;
    private final Range afterEmission,beforeEmission,between;
    private final Set<String> places=new HashSet<>();
    private final Map<String,Cold> cold=new HashMap<>();
    final int startAlerts,endAlerts;
    boolean enabled=true;String winter="auto";private boolean once,noticed;
    /** 0 = none planned before the next emission. */
    long nextStart,lastEnd;
    UUID id;long start,phaseStart;private int index=-1;
    String error="";

    Snowstorm(Path file,Path configs)throws Exception{
        this.file=file;
        var j=Economy.parseJson5(GameResources.readString(configs.resolve("assets/bundle/snowstorm/snowstorm.json")));
        afterEmission=range(j,"delay_after_ejection");beforeEmission=range(j,"delay_before_ejection");between=range(j,"delay_between_snowstorm");
        phases[0]=millis(j.get("preparation_phase_duration"));phases[1]=millis(j.get("active_phase_duration"));phases[2]=millis(j.get("ending_phase_duration"));
        for(long phase:phases)if(phase<=0)throw new IllegalArgumentException("snowstorm_phase");
        notice=millis(j.get("notification_start_time_offset"));
        startAlerts=j.getAsJsonArray("start_alerts").size();endAlerts=j.getAsJsonArray("end_alerts").size();
        for(var place:j.getAsJsonArray("active_locations"))places.add(place.getAsString());
        var rows=j.getAsJsonObject("locations");for(String place:rows.keySet())cold.put(place,cold(rows,place,0));
    }
    private static long millis(JsonElement duration){return Duration.parse(duration.getAsString()).toMillis();}
    private static Range range(JsonObject j,String key){var a=j.getAsJsonArray(key);return new Range(millis(a.get(0)),millis(a.get(1)));}
    private static Cold cold(JsonObject rows,String place,int depth){
        var own=rows.getAsJsonObject(place);
        Cold base=own.has("extends")&&depth<8?cold(rows,own.get("extends").getAsString(),depth+1):new Cold("frs",0,0,15);
        return new Cold(own.has("applied_sickness")?own.get("applied_sickness").getAsString():base.sickness(),
            own.has("applied_sickness_per_second")?own.get("applied_sickness_per_second").getAsFloat():base.perSecond(),
            own.has("applied_sickness_limit")?own.get("applied_sickness_limit").getAsFloat():base.limit(),
            own.has("light_threshold_for_sickness")?own.get("light_threshold_for_sickness").getAsInt():base.light());
    }

    /** nextEmission 0 = no emission planned. */
    void load(long now,long nextEmission){
        try{
            var root=Files.exists(file)?JsonParser.parseString(Files.readString(file)).getAsJsonObject():new JsonObject();
            var e=root.has("snowstorm")?root.getAsJsonObject("snowstorm"):new JsonObject();
            if(root.has("winter")&&Set.of("auto","on","off").contains(root.get("winter").getAsString()))winter=root.get("winter").getAsString();
            enabled=!e.has("enabled")||e.get("enabled").getAsBoolean();
            lastEnd=e.has("lastEnd")?e.get("lastEnd").getAsLong():0;if(lastEnd<=0||lastEnd>now)lastEnd=now-between.pick();
            long stored=e.has("nextStart")?e.get("nextStart").getAsLong():0;
            if(stored>now&&fits(stored,nextEmission))nextStart=stored;else plan(now+afterEmission.pick(),nextEmission);
        }catch(Exception bad){enabled=false;error="events.json: "+bad.getMessage();return;}
        save();
    }
    void save(){error=EmissionSchedule.put(file,root->{
        var e=new JsonObject();e.addProperty("enabled",enabled);e.addProperty("nextStart",nextStart);e.addProperty("lastEnd",lastEnd);root.add("snowstorm",e);root.addProperty("winter",winter);});}

    boolean winterNow(long now){
        if(!winter.equals("auto"))return winter.equals("on");
        var month=Instant.ofEpochMilli(now).atZone(ZoneId.of("Europe/Moscow")).getMonth();
        return month==Month.DECEMBER||month==Month.JANUARY||month==Month.FEBRUARY;
    }
    long length(){return phases[0]+phases[1]+phases[2];}
    /** Is there time for a whole storm before the next emission? */
    private boolean fits(long at,long nextEmission){return nextEmission<=0||at+length()+beforeEmission.min()<=nextEmission;}
    private void plan(long at,long nextEmission){
        nextStart=nextEmission<=0||at+length()+beforeEmission.pick()<=nextEmission?at:0;noticed=false;once=false;
    }
    void emissionEnded(long now,long nextEmission){plan(now+afterEmission.pick(),nextEmission);save();}
    void setNext(long at){nextStart=at;once=true;noticed=false;}
    void automatic(boolean on,long now,long nextEmission){enabled=on;once=false;if(on&&!active()&&nextStart<=now)plan(now+afterEmission.pick(),nextEmission);save();}

    boolean scheduled(long now){return nextStart>0&&(once||enabled&&winterNow(now));}
    /** True once, two minutes before the planned start. */
    boolean notice(long now){if(active()||noticed||!scheduled(now)||now<nextStart-notice)return false;return noticed=true;}
    /** A storm that came due while nobody played is announced again and starts two minutes later. */
    boolean due(long now,long nextEmission){
        if(active()||!scheduled(now)||now<nextStart)return false;
        if(!once&&!fits(now,nextEmission)){nextStart=0;return false;}
        if(!noticed){nextStart=now+notice;return false;}
        return true;
    }

    void begin(long now){if(active())throw new IllegalArgumentException("Буря уже идёт");id=UUID.randomUUID();start=phaseStart=now;index=0;nextStart=0;once=false;}
    boolean active(){return index>=0;}
    /** When the running storm is over. */
    long end(){long at=start;for(long phase:phases)at+=phase;return at;}
    Phase phase(){return active()?Phase.values()[index]:null;}
    /** Did the phase change? */
    boolean advance(long now,long nextEmission){
        if(!active())return false;int before=index;
        while(active()&&now-phaseStart>=phases[index]){phaseStart+=phases[index];if(++index==phases.length){end(now,nextEmission);break;}}
        return before!=index;
    }
    void end(long now,long nextEmission){index=-1;lastEnd=now;plan(now+between.pick(),nextEmission);save();}

    /** Cold at a place while the storm is at its height, null = none. location = WorldLoot key ("bar", "mines", "maze"). */
    Cold coldAt(String location){
        if(index!=Phase.ACTIVE.ordinal()||location==null)return null;
        if(location.equals("yama"))location="yantar"; // the storm rules use the old name of the place
        String name=places.contains(location)?location:null;
        if(name==null)for(String place:places)if(place.equals("north_"+location)||place.startsWith("north_"+location+"_")){name=place;break;}
        return name==null?null:cold.getOrDefault(name,cold.get(ALL));
    }
    /** Points for one tick of 1/20 s; at the limit only enough to keep the cold from fading. */
    static float dose(Cold cold,float power){return power>cold.limit()+1?0:Math.min(cold.perSecond()/20,Math.max(1e-5f,cold.limit()-power));}

    Map<String,Object> status(long now){
        var m=new LinkedHashMap<String,Object>();m.put("winter",winter+(winterNow(now)?" (зима)":" (нет зимы)"));m.put("enabled",enabled);m.put("active",active());m.put("phase",active()?phase().name():"");
        m.put("nextInMinutes",scheduled(now)?Math.max(0,(nextStart-now)/60_000.0):-1);m.put("lastEnd",lastEnd);m.put("error",error);return m;
    }
}
