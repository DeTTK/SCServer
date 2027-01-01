package szserver.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Idle animations of the base people. Several clips, separated by '|', are played one after the other; every clip runs to its end. */
final class IdleClips {
    static final String STANDING="npc_sanitar_base_anim:idle_unarmed|npc_sanitar_base_anim:idle_talking",ARMED="npc_sanitar_base_anim:idle_armed";
    /** Length of a clip in seconds, from the game's animation files. */
    private static final Map<String,Float> SECONDS=load();
    record Playing(int index,long until){}
    private static Map<String,Float> load(){
        var out=new HashMap<String,Float>();
        try(var in=IdleClips.class.getResourceAsStream("npc-clips.txt")){
            if(in==null)throw new IOException("npc-clips.txt");
            for(String line:new String(in.readAllBytes(),StandardCharsets.UTF_8).split("\n")){int space=line.lastIndexOf(' ');if(space>0)out.put(line.substring(0,space),Float.parseFloat(line.substring(space+1)));}
        }catch(IOException error){throw new java.io.UncheckedIOException(error);}
        return Map.copyOf(out);
    }
    static List<String> list(String clips){return clips==null||clips.isEmpty()?List.of():List.of(clips.split("\\|"));}
    static String checked(String clips){
        if(clips.isEmpty())return clips;var list=list(clips);if(list.isEmpty()||list.size()>12)throw new IllegalArgumentException("1..12 animations");
        for(String clip:list)if(!SECONDS.containsKey(clip))throw new IllegalArgumentException("нет такой анимации: "+clip);
        return clips;
    }
    static float seconds(String clip){return SECONDS.get(clip);}
    /** What follows, or null while the present clip still runs. Not everybody starts with the same clip. */
    static Playing next(List<String> clips,Playing now,int person,long time){
        if(now!=null&&time<now.until())return null;
        int index=Math.floorMod(now==null?person:now.index()+1,clips.size());
        return new Playing(index,clips.size()==1?Long.MAX_VALUE:time+(long)(seconds(clips.get(index))*1e9));
    }
}
