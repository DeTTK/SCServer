package szserver.net;

import com.google.gson.JsonObject;
import java.util.*;
import szserver.client.*;
import szserver.inventory.*;

/** What a dead player loses out of the backpack. Ammunition, medicine and other plain things lie there for everybody, barter
 *  materials go into the "lost backpack", which only its owner can unpack. Artefacts and gifts found outside carry the tag
 *  "dupsa": they fall out too until their owner has reached a base. */
final class CarriedLoot {
    static final String TAG="dupsa";
    /** The lost backpack: an item that holds other items. */
    static final int PACK=18835;
    /** Bytes of contents in one lost backpack; an item may not be bigger than 8192. */
    private static final int ROOM=6000;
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
    /** On death: empties these places of the backpack and lists what lies on the ground now. */
    static Map<Inventory.Address,ItemStack> lost(Inventory now,GameItems items,String owner,List<LootTables.Drop> drops)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();var materials=new ArrayList<ItemStack>();
        for(var e:now.items().entrySet()){
            if(!e.getKey().inBackpack())continue;
            var stack=e.getValue();var fate=items.fate(stack);if(fate==GameItems.Fate.KEPT)continue;
            out.put(e.getKey(),null);
            if(fate==GameItems.Fate.LOOSE)drops.add(LootTables.Drop.of(stack));else if(fate==GameItems.Fate.PACKED)add(materials,stack);
        }
        for(int from=0;from<materials.size();){
            int to=from,bytes=0;while(to<materials.size()){int size=InventoryPackets.stack(materials.get(to)).length;if(to>from&&bytes+size>ROOM)break;bytes+=size;to++;}
            drops.add(LootTables.Drop.of(pack(items,owner,materials.subList(from,to))));from=to;
        }
        return out;
    }
    private static void add(List<ItemStack> list,ItemStack stack){
        for(int i=0;i<list.size();i++)if(list.get(i).mergeable(stack)){list.set(i,list.get(i).count(Math.addExact(list.get(i).count(),stack.count())));return;}
        list.add(stack);
    }
    @SuppressWarnings("unchecked") static ItemStack pack(GameItems items,String owner,List<ItemStack> contents)throws Exception{
        var tree=items.configTree(items.createStack(PACK,1,0,new JsonObject()));var tags=(Map<String,Object>)tree.get("tag");
        var list=new ArrayList<Object>();for(var stack:contents)list.add(items.configTree(stack));
        tags.put("Player",owner);tags.put("Items",list);return items.fromConfigTree(tree);
    }
    static String owner(GameItems items,ItemStack pack)throws Exception{return ItemNbt.tagsOf(items.configTree(pack)).get("Player") instanceof String name?name:"";}
    @SuppressWarnings("unchecked") static List<ItemStack> contents(GameItems items,ItemStack pack)throws Exception{
        var out=new ArrayList<ItemStack>();
        if(ItemNbt.tagsOf(items.configTree(pack)).get("Items") instanceof List<?> list)for(var tree:list)out.add(items.fromConfigTree((Map<String,Object>)tree));
        return out;
    }
    /** Puts the contents back; what finds no room stays inside. */
    static Map<Inventory.Address,ItemStack> unpacked(Inventory now,GameItems items,Inventory.Address at,String player)throws Exception{
        var pack=now.at(at);if(pack==null||pack.id()!=PACK)throw new IllegalArgumentException("item_changed");
        if(!owner(items,pack).equals(player))throw new IllegalArgumentException("not_the_owner");
        var contents=contents(items,pack);var out=new LinkedHashMap<Inventory.Address,ItemStack>();out.put(at,null);
        if(put(now,contents,out).isEmpty())return out;
        out.clear();var rest=put(now,contents,out); // the backpack keeps its own place then
        if(out.isEmpty())throw new IllegalArgumentException("inventory_full");
        out.put(at,rest.isEmpty()?null:pack(items,player,rest));return out;
    }
    /** Adds the new places to "changes" and returns what found no room. */
    private static List<ItemStack> put(Inventory now,List<ItemStack> contents,Map<Inventory.Address,ItemStack> changes){
        var step=changes.isEmpty()?now:now.replace(new LinkedHashMap<>(changes),0).after();var rest=new ArrayList<ItemStack>();
        for(var stack:contents)try{var plan=step.give(stack);changes.putAll(plan.changes());step=plan.after();}catch(IllegalArgumentException full){rest.add(stack);}
        return rest;
    }
    /** A trader pays half of what the contents are worth to him. */
    static long value(GameItems items,ItemStack pack,List<Traders.Offer> bought)throws Exception{
        long all=0;
        for(var stack:contents(items,pack))if(stack.id()!=PACK)for(var o:bought)
            if(o.item()==stack.id()&&o.locks().isEmpty()&&o.count()>0){all=Math.addExact(all,Math.multiplyExact(o.price(),(long)(stack.count()/o.count())));break;}
        return all/2;
    }
    /** Cheap first look: a thing without any such tag has a single empty byte here. */
    private static boolean marked(ItemStack stack){return stack.properties().length>1;}
}
