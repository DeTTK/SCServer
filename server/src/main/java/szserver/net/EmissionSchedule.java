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
    int gapMinMinutes,gapMaxMinutes,firstDelayMinutes=20;
    long nextStart,lastEnd;
    String error="";

    EmissionSchedule(Path file){this.file=file;}

    void load(EjectionCycle cycle,long now){
        JsonObject root=new JsonObject();
        try{if(Files.exists(file))root=JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject();}
        catch(Exception e){error="events.json: "+e.getMessage();root=new JsonObject();}
        JsonObject e=root.has("emission")&&root.get("emission").isJsonObject()?root.getAsJsonObject("emission"):new JsonObject();
        enabled=bool(e,"enabled",true);alerts=bool(e,"alerts",true);weather=bool(e,"weather",true);
        gapMinMinutes=clamp(integer(e,"gapMinMinutes",0),0,24*60);gapMaxMinutes=clamp(integer(e,"gapMaxMinutes",0),0,24*60);
        firstDelayMinutes=clamp(integer(e,"firstDelayMinutes",20),1,24*60);
        long stored=e.has("nextStart")?e.get("nextStart").getAsLong():0;
        nextStart=stored>now?stored:now+firstDelayMinutes*60_000L;
        lastEnd=e.has("lastEnd")?e.get("lastEnd").getAsLong():0;if(lastEnd<=0||lastEnd>now)lastEnd=Math.min(now,nextStart-gap(cycle)); // none yet: a plausible time
        save();
    }

    long gap(EjectionCycle cycle){
        long min=gapMinMinutes>0?gapMinMinutes*60_000L:cycle.gapMinMillis,max=gapMaxMinutes>0?Math.max(gapMinMinutes,gapMaxMinutes)*60_000L:cycle.gapMaxMillis;
        if(gapMinMinutes>0&&gapMaxMinutes==0)max=min;
        return max<=min?min:ThreadLocalRandom.current().nextLong(min,max+1);
    }

    void scheduleAfter(EjectionCycle cycle,long end){lastEnd=end;nextStart=end+gap(cycle);save();}
    void setNext(long at){nextStart=at;save();}

    void save(){
        try{
            JsonObject e=new JsonObject();
            e.addProperty("enabled",enabled);e.addProperty("gapMinMinutes",gapMinMinutes);e.addProperty("gapMaxMinutes",gapMaxMinutes);
            e.addProperty("firstDelayMinutes",firstDelayMinutes);e.addProperty("alerts",alerts);e.addProperty("weather",weather);
            e.addProperty("nextStart",nextStart);e.addProperty("lastEnd",lastEnd);
            e.addProperty("_help","gap 0 = game default 150-240 min; nextStart = epoch millis of the next automatic emission");
            JsonObject root=new JsonObject();
            try{if(Files.exists(file)){var old=JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8));if(old.isJsonObject())root=old.getAsJsonObject();}}catch(Exception ignored){}
            root.add("emission",e);
            Files.createDirectories(file.getParent());
            Path temp=file.resolveSibling(file.getFileName()+".tmp");
            Files.writeString(temp,new GsonBuilder().setPrettyPrinting().create().toJson(root),StandardCharsets.UTF_8);
            Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }catch(IOException e){error="events.json save: "+e.getMessage();}
    }

    Map<String,Object> status(EjectionCycle cycle,long now){
        var m=new LinkedHashMap<String,Object>();
        m.put("enabled",enabled);m.put("active",cycle.active());m.put("phase",cycle.active()?cycle.phase().name():"");
        m.put("nextInMinutes",cycle.active()?0:Math.max(0,(nextStart-now)/60_000.0));m.put("alerts",alerts);m.put("weather",weather);
        m.put("gapMinutes",(gapMinMinutes>0?gapMinMinutes:cycle.gapMinMillis/60_000)+".."+(gapMaxMinutes>0?gapMaxMinutes:cycle.gapMaxMillis/60_000));
        m.put("error",error);
        return m;
    }

    private static boolean bool(JsonObject o,String k,boolean d){try{return o.has(k)?o.get(k).getAsBoolean():d;}catch(RuntimeException e){return d;}}
    private static int integer(JsonObject o,String k,int d){try{return o.has(k)?o.get(k).getAsInt():d;}catch(RuntimeException e){return d;}}
    private static int clamp(int v,int lo,int hi){return Math.max(lo,Math.min(hi,v));}
}
