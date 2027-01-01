package szserver.client;

import com.google.gson.*;
import java.util.*;

/** How an NPC wears a suit: paint (m90_winter ...), colours of a faction (duty, freedom, mercenary, covenant ...), attached style and motif (item ids). */
public record SuitLook(String paint,String faction,int style,int motif){
    /** The badge that shows the faction colours on a suit. */
    static final int FACTION_BADGE=19594;
    public static SuitLook of(JsonObject json){
        if(json==null)return null;if(!Set.of("paint","faction","style","motif").containsAll(json.keySet()))throw new IllegalArgumentException("look: "+json.keySet());
        String faction=name(json,"faction");return new SuitLook(name(json,"paint"),faction,item(json,"style",0),item(json,"motif",faction.isEmpty()?0:FACTION_BADGE));
    }
    private static String name(JsonObject json,String key){
        if(!json.has(key))return "";String value=json.get(key).getAsString();if(!value.matches("[a-z0-9_]{1,40}"))throw new IllegalArgumentException("look "+key+": "+value);return value;
    }
    private static int item(JsonObject json,String key,int none){
        int value=json.has(key)?json.get(key).getAsInt():none;if(value<0||value>32767)throw new IllegalArgumentException("look "+key+": "+value);return value;
    }
    public JsonObject json(){var out=new JsonObject();if(!paint.isEmpty())out.addProperty("paint",paint);if(!faction.isEmpty())out.addProperty("faction",faction);if(style>0)out.addProperty("style",style);if(motif>0)out.addProperty("motif",motif);return out;}
    /** The same item tags the game's own barters write. */
    JsonObject tags(){
        var tags=new JsonObject();if(!paint.isEmpty())put(tags,"material","string",new JsonPrimitive(paint));if(!faction.isEmpty())put(tags,"alliance_mtl","string",new JsonPrimitive(faction));
        var attach=new JsonObject();if(style>0)put(attach,"style","compound",attached(style));if(motif>0)put(attach,"motif","compound",attached(motif));
        if(attach.size()>0)put(tags,"attach","compound",attach);
        if(style>0)put(tags,"currentVisualDefault","byte",new JsonPrimitive(1));if(motif>0)put(tags,"currentMotifDefault","byte",new JsonPrimitive(1));return tags;
    }
    private static JsonObject attached(int id){var out=new JsonObject();put(out,"id","short",new JsonPrimitive(id));put(out,"Count_i","integer",new JsonPrimitive(1));return out;}
    private static void put(JsonObject into,String key,String type,JsonElement value){var typed=new JsonObject();typed.addProperty("type",type);typed.add("value",value);into.add(key,typed);}
}
