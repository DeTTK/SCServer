package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Schedule of automatic emissions. {@code <data>/events.json}: {"emission":{"enabled":true,"gapMinMinutes":0,"gapMaxMinutes":0,
 * "firstDelayMinutes":20,"alerts":true,"weather":true,"nextStart":epochMillis}}. A gap of 0 uses time_gap of ejection.json.
 */
final class EmissionSchedule {
    private final Path file;
    boolean enabled=true,alerts=true,weather=true;
    private boolean once;
    int gapMinMinutes,gapMaxMinutes,firstDelayMinutes=20;
    long nextStart,lastEnd;
    String error="";

    EmissionSchedule(Path file){this.file=file;}

    void load(EjectionCycle cycle,long now,boolean newWorld){
        // Do not turn a manual-only existing save into a scheduled hazard on update.
        try {
            JsonObject root=Files.exists(file)?JsonParser.parseString(Files.readString(file)).getAsJsonObject():new JsonObject();
            var e=root.has("emission")?root.getAsJsonObject("emission"):new JsonObject();
            enabled=bool(e,"enabled",newWorld);
            alerts=bool(e,"alerts",true);weather=bool(e,"weather",true);
            gapMinMinutes=clamp(integer(e,"gapMinMinutes",0),0,24*60);
            gapMaxMinutes=clamp(integer(e,"gapMaxMinutes",0),0,24*60);
            firstDelayMinutes=clamp(integer(e,"firstDelayMinutes",20),1,24*60);
            long stored=e.has("nextStart")?e.get("nextStart").getAsLong():0;
            once=!enabled && stored>0 && bool(e,"once",false);
            nextStart=once||stored>now?stored:now+firstDelayMinutes*60_000L;
            lastEnd=e.has("lastEnd")?e.get("lastEnd").getAsLong():0;
            if(lastEnd<=0||lastEnd>now)lastEnd=Math.min(now,nextStart-gap(cycle));
        } catch (RuntimeException | IOException bad) {
            enabled=false;
            once=false;
            nextStart=now+firstDelayMinutes*60_000L;
            error="events.json: "+bad.getMessage();
            System.err.println("[Events] "+error);
            return;
        }
        save();
    }

    long gap(EjectionCycle cycle){
        long min=gapMinMinutes>0?gapMinMinutes*60_000L:cycle.gapMinMillis,max=gapMaxMinutes>0?Math.max(gapMinMinutes,gapMaxMinutes)*60_000L:cycle.gapMaxMillis;
        if(gapMinMinutes>0&&gapMaxMinutes==0)max=min;
        return max<=min?min:ThreadLocalRandom.current().nextLong(min,max+1);
    }

    /** The gap counts from the start of one emission to the start of the next. */
    void scheduleAfter(EjectionCycle cycle,long end){
        long from=cycle.start>0&&cycle.start<=end?cycle.start:end;
        lastEnd=end;nextStart=Math.max(end+60_000L,from+gap(cycle));save();
    }
    boolean scheduled(){return enabled || once;}
    boolean due(long now){return scheduled() && now>=nextStart;}
    void setNext(long at){nextStart=at;once=!enabled;save();}
    void started(){if(once){once=false;save();}}
    void automatic(boolean on,long now){
        if(on && !enabled && nextStart<=now)nextStart=now+firstDelayMinutes*60_000L;
        enabled=on;
        once=false;
        save();
    }

    void save(){
        error=put(file,root->{
            JsonObject e=new JsonObject();
            e.addProperty("once",once);
            e.addProperty("enabled",enabled);e.addProperty("gapMinMinutes",gapMinMinutes);e.addProperty("gapMaxMinutes",gapMaxMinutes);
            e.addProperty("firstDelayMinutes",firstDelayMinutes);e.addProperty("alerts",alerts);e.addProperty("weather",weather);
            e.addProperty("nextStart",nextStart);e.addProperty("lastEnd",lastEnd);
            e.addProperty("_help","gap 0 = game default 150-240 min; nextStart = epoch millis of the next automatic emission");
            root.add("emission",e);
        });
    }
    /** Changes a part of the file and keeps the rest. Returns the error, "" = saved. */
    /** New Year event: on, off or auto = December and January. Read at the next start. */
    String newYear(String choice){return put(file,root->root.addProperty("newYear",choice));}
    static String put(Path file,java.util.function.Consumer<JsonObject> change){
        try{
            JsonObject root=Files.exists(file)?JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject():new JsonObject();
            change.accept(root);
            Files.createDirectories(file.getParent());
            Path temp=file.resolveSibling(file.getFileName()+".tmp");
            Files.writeString(temp,new GsonBuilder().setPrettyPrinting().create().toJson(root),StandardCharsets.UTF_8);
            Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            return "";
        }catch(IOException | RuntimeException e){return "events.json save: "+e.getMessage();}
    }

    Map<String,Object> status(EjectionCycle cycle,long now){
        var m=new LinkedHashMap<String,Object>();
        m.put("enabled",enabled);m.put("active",cycle.active());m.put("phase",cycle.active()?cycle.phase().name():"");
        m.put("once",once);m.put("nextInMinutes",cycle.active()||!scheduled()?0:Math.max(0,(nextStart-now)/60_000.0));m.put("alerts",alerts);m.put("weather",weather);
        m.put("gapMinutes",(gapMinMinutes>0?gapMinMinutes:cycle.gapMinMillis/60_000)+".."+(gapMaxMinutes>0?gapMaxMinutes:cycle.gapMaxMillis/60_000));
        m.put("error",error);
        return m;
    }

    private static boolean bool(JsonObject o,String k,boolean d){try{return o.has(k)?o.get(k).getAsBoolean():d;}catch(RuntimeException e){return d;}}
    private static int integer(JsonObject o,String k,int d){try{return o.has(k)?o.get(k).getAsInt():d;}catch(RuntimeException e){return d;}}
    private static int clamp(int v,int lo,int hi){return Math.max(lo,Math.min(hi,v));}
}
