package szserver.net;

import com.google.gson.JsonObject;
import java.util.*;
import szserver.client.*;
import szserver.inventory.*;

/** Things found outside carry the tag "dupsa": they fall out on death until their owner has reached a safe zone. */
final class CarriedLoot {
    static final String TAG="dupsa";
    private CarriedLoot(){}
    /** In a safe zone: takes the tag off. */
    static Map<Inventory.Address,ItemStack> secured(Inventory now,GameItems items)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var e:now.items().entrySet()){
            if(e.getKey().aggregate()>1||!marked(e.getValue()))continue;
            var tree=items.configTree(e.getValue());if(!(tree.get("tag") instanceof Map<?,?> tags)||tags.remove(TAG)==null)continue;
            if(tags.isEmpty())tree.remove("tag");out.put(e.getKey(),items.fromConfigTree(tree));
        }
        return out;
    }
    /** On death: empties these places of the backpack and lists what was there. */
    static Map<Inventory.Address,ItemStack> lost(Inventory now,GameItems items,List<LootTables.Drop> drops)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var e:now.items().entrySet()){
            var stack=e.getValue();if(!e.getKey().inBackpack()||!marked(stack))continue;
            var plain=ItemNbt.tagsOf(items.configTree(stack));var tags=plain.containsKey(TAG)?typed(plain):null;if(tags==null)continue;
            drops.add(new LootTables.Drop(stack.id(),stack.count(),stack.metadata(),tags));out.put(e.getKey(),null);
        }
        return out;
    }
    /** Cheap first look: a thing without any such tag has a single empty byte here. */
    private static boolean marked(ItemStack stack){return stack.properties().length>1;}
    /** Tags in the form of the loot tables; null = holds more than simple values, such a thing stays with its owner. */
    static JsonObject typed(Map<String,Object> tags){
        var out=new JsonObject();
        for(var e:tags.entrySet()){
            var o=new JsonObject();Object v=e.getValue();
            String type=v instanceof Byte?"byte":v instanceof Short?"short":v instanceof Integer?"integer":v instanceof Long?"long":v instanceof Float?"float":v instanceof Double?"double":v instanceof String?"string":null;
            if(type==null)return null;
            o.addProperty("type",type);if(v instanceof Number n)o.addProperty("value",n);else o.addProperty("value",(String)v);out.add(e.getKey(),o);
        }
        return out;
    }
}
