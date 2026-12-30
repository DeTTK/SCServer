package szserver.net;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import java.util.random.RandomGenerator;
import szserver.client.*;
import szserver.inventory.*;

/**
 * Upgrade levels of weapons and armour, and repair of their maximum durability (mechanic window). Chances, parts per attempt and the
 * guaranteed attempt come from stalker/upgrade.json, the rest from the tool items. Levels are 1..15 here; the item tag counts from 0.
 */
final class Upgrades {
    record Step(double chance,int parts,int guarantee){}
    record Result(Map<Inventory.Address,ItemStack> changes,boolean success,int level,int failed){}
    static final String FAILED="failed_upgrades";
    final List<Step> steps;final double minimum;String error="";
    long tried,raised,restored;
    private final ItemCatalog catalog;

    Upgrades(ItemCatalog catalog,Path configs){
        this.catalog=catalog;var list=new ArrayList<Step>();double least=.2;
        try{
            var o=Economy.parseJson5(szserver.util.GameResources.readString(configs.resolve("assets/stalker/upgrade.json"))).getAsJsonObject();
            for(int n=1;o.getAsJsonObject("levels").has(""+n);n++)
                list.add(new Step(o.getAsJsonObject("levels").get(""+n).getAsDouble(),o.getAsJsonObject("support_items_required").get(""+n).getAsInt(),o.getAsJsonObject("max_upgrade_attempts").get(""+n).getAsInt()));
            least=o.get("min_max_durability_to_upgrade").getAsDouble();
        }catch(Exception missing){error="upgrade.json: "+missing;}
        steps=List.copyOf(list);minimum=least;
    }
    Upgrades(ItemCatalog catalog,List<Step> steps,double minimum){this.catalog=catalog;this.steps=List.copyOf(steps);this.minimum=minimum;}

    private JsonObject row(int id){try{return catalog.get(id).properties();}catch(IllegalArgumentException unknown){return new JsonObject();}}
    private static double number(JsonObject o,String key){var v=o.get(key);return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber()?v.getAsDouble():0;}
    private static String type(JsonObject o){return o.has("type")?o.get("type").getAsString():"";}
    /** 0 = not upgraded. */
    static int level(Map<String,Object> tags){return tags.containsKey(ServicePackets.UPGRADE_LEVEL)?(int)ItemNbt.number(tags,ServicePackets.UPGRADE_LEVEL,-1)+1:0;}
    /** The game has upgrade values for this item. */
    boolean upgradable(int id){for(String key:row(id).keySet())if(key.startsWith("upgraded_"))return true;return false;}
    boolean tool(int id){return Set.of("upgrade_tool","upgrade_level_setter").contains(type(row(id)));}
    boolean part(int id){return type(row(id)).equals("upgrade_protector");}
    /** Parts for one attempt; the client counts by the level the item has now. */
    int parts(int level){return level<1||level>steps.size()?1:steps.get(level-1).parts();}
    boolean guaranteed(int target,int failed){return failed+1>=steps.get(target-1).guarantee();}
    double chance(int target,JsonObject tool){String own="upgrade_chance_"+target;return tool.has(own)?number(tool,own):steps.get(target-1).chance();}

    /** One attempt. The tool and the parts are used up in any case; throws a reason when nothing may happen. */
    Result attempt(Inventory now,GameItems items,Inventory.Address at,int toolId,int partId,RandomGenerator random)throws Exception{
        var gear=now.at(at);if(gear==null||!upgradable(gear.id())||steps.isEmpty())throw new IllegalArgumentException("not_upgradable");
        var tool=row(toolId);var part=row(partId);if(!tool(toolId)||!part(partId))throw new IllegalArgumentException("upgrade_tool");
        var tags=items.tags(gear);int level=level(tags),failed=(int)ItemNbt.number(tags,FAILED,0);var condition=ItemCare.condition(tags);
        if(level>=steps.size())throw new IllegalArgumentException("upgrade_maximum");
        if(1-condition.lostMaximum()<=minimum+1e-6)throw new IllegalArgumentException("low_maximum");
        boolean setter=type(tool).equals("upgrade_level_setter");int target=level+1;
        if(setter){target=toolLevel(now,items,toolId);if(target<=level||target>steps.size())throw new IllegalArgumentException("upgrade_tool");}
        else if(target<number(tool,"min_level")||target>number(tool,"max_level"))throw new IllegalArgumentException("upgrade_tool");
        if(target<=number(part,"min_level")||target>number(part,"max_level"))throw new IllegalArgumentException("upgrade_part");
        var changes=new LinkedHashMap<>(TradePlans.remove(now,Map.of(toolId,1,partId,parts(level)),item->true).changes());
        boolean success=setter||guaranteed(target,failed)||random.nextDouble()<chance(target,tool);var add=new JsonObject();
        if(success){ItemCare.tag(add,ServicePackets.UPGRADE_LEVEL,"integer",target-1);ItemCare.tag(add,FAILED,"integer",0);}
        else{
            float lost=(float)Math.min(.99,condition.lostMaximum()+number(tool,"max_durability_decrease_on_fail"));
            ItemCare.tag(add,FAILED,"integer",failed+1);ItemCare.tag(add,ServicePackets.MAX_LOST,"float",lost);
            ItemCare.tag(add,ServicePackets.LOST,"double",Math.max(condition.lost(),ServicePackets.restored(lost)));
        }
        changes.put(at,items.tagged(gear,add));
        return new Result(changes,success,success?target:level,success?0:failed+1);
    }
    private int toolLevel(Inventory now,GameItems items,int id)throws Exception{
        for(var e:now.items().entrySet())if(e.getKey().aggregate()==1&&e.getValue().id()==id)return level(items.tags(e.getValue()));return 0;
    }

    /** Share of the maximum one component gives back to this item, 0 = does not fit. */
    double restores(int component,int gear){
        var c=row(component);var g=row(gear);if(!type(c).equals("restore_component"))return 0;
        return has(c,"applicable_item_types",type(g))&&has(c,"applicable_items",g.has("rank")?g.get("rank").getAsString():"PICKLOCK")?number(c,"restore_amount")/100:0;
    }
    private static boolean has(JsonObject o,String key,String value){
        var v=o.get(key);if(v==null)return false;if(v.isJsonPrimitive())return v.getAsString().equalsIgnoreCase(value);
        for(var one:v.getAsJsonArray())if(one.getAsString().equalsIgnoreCase(value))return true;return false;
    }
    Map<Inventory.Address,ItemStack> restore(Inventory now,GameItems items,Inventory.Address at,int component,int count)throws Exception{
        var gear=now.at(at);if(gear==null)throw new IllegalArgumentException("nothing_to_do");
        double amount=restores(component,gear.id());if(!(amount>0))throw new IllegalArgumentException("upgrade_part");
        float lost=ItemCare.condition(items.tags(gear)).lostMaximum();int needed=(int)Math.ceil((lost-.01)/amount-1e-6),used=Math.min(count,needed);
        if(used<=0)throw new IllegalArgumentException("nothing_to_do");
        var changes=new LinkedHashMap<>(TradePlans.remove(now,Map.of(component,used),item->true).changes());
        changes.put(at,items.tagged(gear,ItemCare.tag(new JsonObject(),ServicePackets.MAX_LOST,"float",(float)Math.max(0,lost-amount*used))));
        return changes;
    }
    Map<String,Object> status(){var m=new LinkedHashMap<String,Object>();m.put("levels",steps.size());m.put("tried",tried);m.put("raised",raised);m.put("restored",restored);m.put("error",error);return m;}
}
