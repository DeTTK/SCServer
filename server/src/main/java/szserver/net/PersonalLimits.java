package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** How often a character has made an exchange that is limited per person (barters: personalLimit, limitKey). State: {@code <data>/barter-limits.json}. */
final class PersonalLimits {
    record Limit(String key,int most){}
    private final Path file;private final Map<UUID,Map<String,Integer>> used=new HashMap<>();private String error="";
    PersonalLimits(Path file){
        this.file=file;
        try{if(Files.exists(file))for(var e:JsonParser.parseString(Files.readString(file)).getAsJsonObject().entrySet()){var m=new TreeMap<String,Integer>();for(var v:e.getValue().getAsJsonObject().entrySet())m.put(v.getKey(),v.getValue().getAsInt());used.put(UUID.fromString(e.getKey()),m);}}
        catch(IOException|RuntimeException bad){error="barter-limits.json: "+bad.getMessage();}
    }
    int left(UUID who,Limit limit){return limit==null?Integer.MAX_VALUE:Math.max(0,limit.most()-used.getOrDefault(who,Map.of()).getOrDefault(limit.key(),0));}
    int used(UUID who,Limit limit){return limit==null?0:used.getOrDefault(who,Map.of()).getOrDefault(limit.key(),0);}
    void use(UUID who,Limit limit,int amount){
        if(limit==null)return;used.computeIfAbsent(who,k->new TreeMap<>()).merge(limit.key(),amount,Integer::sum);
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,new Gson().toJson(used));Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);error="";}
        catch(IOException bad){error="barter-limits.json: "+bad.getMessage();}
    }
    String error(){return error;}
}
