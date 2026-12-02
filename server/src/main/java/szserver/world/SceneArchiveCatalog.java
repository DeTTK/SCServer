package szserver.world;

import com.google.gson.*;
import szserver.util.GameResources;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.util.*;

/** Active scene descriptors. Saved maps keep their own ordinal-to-name dictionary. */
public final class SceneArchiveCatalog {
    private final Map<String,JsonObject> declarations=new TreeMap<>();
    private final Map<Integer,JsonObject> items=new HashMap<>();
    private final Map<String,JsonObject> resolved=new HashMap<>();

    private SceneArchiveCatalog(Path configs)throws IOException {
        try(var files=GameResources.walk(configs.resolve("assets"))){
            for(Path path:files.filter(p->p.toString().endsWith(".json"))
                    .filter(p->configs.relativize(p).toString().replace((char)92,'/').contains("/items/"))
                    .sorted(Comparator.comparing(p->configs.relativize(p).toString().replace((char)92,'/'))).toList()){
                String text=GameResources.readString(path);
                if(!text.contains("\"game_object\""))continue;
                JsonElement document=JsonParser.parseString(text);
                Iterable<JsonElement> rows=document.isJsonArray()?document.getAsJsonArray():List.of(document);
                for(var value:rows){
                    if(!value.isJsonObject())continue;
                    var row=value.getAsJsonObject();
                    if(!"game_object".equals(string(row,"type"))||!row.has("object_id"))continue;
                    declarations.put(string(row,"object_id"),row);
                    if(row.has("item_id"))items.put(row.get("item_id").getAsInt(),row);
                }
            }
        }
        var mines=JsonParser.parseString(GameResources.readString(configs.resolve("assets/stalker/mine_presets.json"))).getAsJsonObject();
        for(String preset:mines.keySet()){
            String name="mine_"+preset;
            var row=new JsonObject();row.addProperty("object_id",name);row.addProperty("type","game_object");
            declarations.putIfAbsent(name,row);
        }
        if(declarations.isEmpty()||declarations.size()>32768)throw new IOException("scene_archive_entry_count:"+declarations.size());
    }

    private static String string(JsonObject row,String field){
        var value=row.get(field);return value==null||value.isJsonNull()?"":value.getAsString();
    }

    private JsonObject resolve(String name,Set<String> ancestors)throws IOException{
        JsonObject existing=resolved.get(name);
        if(existing!=null)return existing;
        if(!ancestors.add(name)||ancestors.size()>128)throw new IOException("scene_resource_inheritance_cycle:"+name);
        JsonObject row=declarations.get(name);
        String parent=string(row,"extends_gameobject");
        if(!declarations.containsKey(parent)&&row.has("extends_item")&&!row.get("extends_item").isJsonNull()){
            var item=items.get(row.get("extends_item").getAsInt());
            if(item!=null)parent=string(item,"object_id");
        }
        var result=declarations.containsKey(parent)?resolve(parent,ancestors).deepCopy():new JsonObject();
        for(var entry:row.entrySet()){
            var v=entry.getValue();
            if(v.isJsonPrimitive()&&v.getAsJsonPrimitive().isString()&&v.getAsString().equalsIgnoreCase("<default>"))
                result.remove(entry.getKey());
            else result.add(entry.getKey(),v);
        }
        ancestors.remove(name);
        resolved.put(name,result);
        return result;
    }

    static byte[] encode(Path configs,String build)throws Exception{
        var catalog=new SceneArchiveCatalog(configs);
        var entries=new JsonArray();
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        for(String name:catalog.declarations.keySet()){
            var definition=catalog.resolve(name,new HashSet<>());
            var profile=new TreeMap<String,JsonElement>();
            for(var e:definition.entrySet()){
                String k=e.getKey();
                if(k.equals("behaviour")||k.startsWith("state.")||k.startsWith("property.")||k.startsWith("attribute."))profile.put(k,e.getValue());
            }
            JsonObject fields=new JsonObject();profile.forEach(fields::add);
            var row=new JsonObject();row.addProperty("network_id",entries.size());row.addProperty("stable_name",name);
            row.addProperty("behaviour",string(definition,"behaviour"));
            row.addProperty("wire_profile_sha256",HexFormat.of().formatHex(sha.digest(fields.toString().getBytes(StandardCharsets.UTF_8))));
            row.add("definition",definition);entries.add(row);
        }
        JsonObject document=new JsonObject();document.addProperty("format","szserver.stalcraft-polymorphic-registry");
        document.addProperty("version",1);document.addProperty("build",build);document.add("entries",entries);
        return document.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static SceneRegistry.Manifest active(Path configs)throws Exception{
        return SceneRegistry.parse(encode(configs,"installed"));
    }
}
