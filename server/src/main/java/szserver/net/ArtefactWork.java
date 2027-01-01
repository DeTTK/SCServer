package szserver.net;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.random.RandomGenerator;
import szserver.client.*;
import szserver.inventory.*;

/**
 * Work of a researcher on one artefact: raising the potential, restoring the maximum charge, conversion and the energy of split items.
 * Numbers: stalker/artefacts.json and the item rows, formulas as in the client's window. Runs on the inventory worker.
 */
final class ArtefactWork {
    static final int CATALYST=16700,MAX_POTENTIAL=15;static final String BONUS="upgrade_bonus",BONUS_PROPERTIES="bonus_properties",SEED="stats_seed";
    /** Below this maximum charge an artefact cannot be overcharged. */
    static final double MIN_CHARGE=.2;
    record Result(Map<Inventory.Address,ItemStack> changes,boolean success,int potential,long energy){}
    private final ItemCatalog catalog;private final ItemCare care;
    long tried,raised,restored,converted;
    ArtefactWork(ItemCatalog catalog,ItemCare care){this.catalog=catalog;this.care=care;}

    private JsonObject row(int id){try{return catalog.get(id).properties();}catch(IllegalArgumentException unknown){return new JsonObject();}}
    private static double number(JsonObject o,String key){var v=o.get(key);return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber()?v.getAsDouble():0;}
    private static boolean flag(JsonObject o,String key){var v=o.get(key);return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isBoolean()&&v.getAsBoolean();}
    private String type(int id){try{return catalog.get(id).type();}catch(IllegalArgumentException unknown){return "";}}
    boolean modifier(int id){return type(id).equals("art_modifier");}
    boolean restorer(int id){return type(id).equals("recharge_component");}
    private static int quality(Map<String,Object> tags){return Math.max(0,Math.min(6,(int)ItemNbt.number(tags,ServicePackets.QUALITY,0)));}
    static int potential(Map<String,Object> tags){return (int)ItemNbt.number(tags,ServicePackets.POTENTIAL,0);}
    @SuppressWarnings("unchecked") private static Map<String,Object> editable(Map<String,Object> tree){return (Map<String,Object>)tree.computeIfAbsent("tag",k->new LinkedHashMap<String,Object>());}
    private ItemStack artefact(Inventory now,Inventory.Address at){var s=now.at(at);if(s==null||!care.artefact(s.id()))throw new IllegalArgumentException("nothing_to_do");return s;}

    /** One attempt; the energy is taken in any case. owner = the artefact becomes the player's own. */
    Result overcharge(Inventory now,GameItems items,Inventory.Address at,int catalyst,String owner,RandomGenerator random)throws Exception{
        var stack=artefact(now,at);var tree=items.configTree(stack);var tags=editable(tree);var condition=ItemCare.condition(tags);int potential=potential(tags);boolean help=catalyst>0;
        if(!tags.containsKey(ServicePackets.RESEARCHED)||ItemNbt.number(tags,"art_type",0)==1)throw new IllegalArgumentException("not_researched");
        if(potential>=MAX_POTENTIAL)throw new IllegalArgumentException("potential_maximum");
        if(1-condition.lostMaximum()<MIN_CHARGE-1e-6)throw new IllegalArgumentException("low_charge");
        if(help&&catalyst!=CATALYST)throw new IllegalArgumentException("wrong_catalyst");
        if(!help&&condition.lost()>condition.lostMaximum()+1e-6)throw new IllegalArgumentException("not_charged");
        float saved=(float)ItemNbt.number(tags,BONUS,0);boolean success=random.nextDouble()<ServicePackets.overloadChance(potential,saved,condition.lostMaximum(),help);
        long energy=ServicePackets.overloadEnergy((int)number(row(stack.id()),"charge_energy"),condition.lostMaximum(),quality(tags),potential,help);
        if(success){tags.put(ServicePackets.POTENTIAL,(byte)(potential+1));tags.put(BONUS,0f);}
        else{
            float lost=(float)Math.min(1,condition.lostMaximum()+(help?.05:.02));
            tags.put(BONUS,(float)(saved+ServicePackets.overloadBonus(potential)));tags.put(ServicePackets.MAX_LOST,lost);tags.put(ServicePackets.LOST,Math.max(condition.lost(),ServicePackets.restored(lost)));
        }
        ItemCare.own(tree,owner);
        var changes=help?new LinkedHashMap<>(TradePlans.remove(now,Map.of(catalyst,1),item->true).changes()):new LinkedHashMap<Inventory.Address,ItemStack>();
        changes.put(at,items.artefactBonuses(items.fromConfigTree(tree)));
        return new Result(changes,success,success?potential+1:potential,energy);
    }
    /** Share of the maximum charge one component gives back, 0 = does not fit. Each quality step doubles or halves it. */
    double restores(int component,int componentQuality,int artefact,int quality){
        var c=row(component);var fits=c.get("applicable_items");if(!restorer(component)||fits==null||!fits.isJsonArray())return 0;
        for(var one:fits.getAsJsonArray())if(one.getAsString().equals(""+artefact))return Math.min(1,number(c,"recharge_amount")*Math.pow(2,componentQuality-quality));
        return 0;
    }
    /** Cell of the proto-artefact the client chose. The request names the item, its cell and the share it gives back, but no container: the cell counts
     *  when the item lies there, otherwise the piece whose share comes closest (pieces of one kind differ in quality). null = none left. */
    Inventory.Address component(Inventory now,GameItems items,Inventory.Address at,int id,int slot,float amount)throws Exception{
        var stack=artefact(now,at);int quality=quality(items.tags(stack));double lost=ItemCare.condition(items.tags(stack)).lostMaximum();
        var shares=new LinkedHashMap<Inventory.Address,Double>();
        for(var e:now.items().entrySet())if(e.getKey().aggregate()==1&&e.getValue().id()==id&&!e.getKey().equals(at))
            shares.put(e.getKey(),Math.min(lost,restores(id,quality(items.tags(e.getValue())),stack.id(),quality)));
        return nearest(shares,slot,amount);
    }
    static Inventory.Address nearest(Map<Inventory.Address,Double> shares,int slot,float amount){
        Inventory.Address best=null;double miss=Double.MAX_VALUE;
        for(var e:shares.entrySet()){double off=Math.abs(e.getValue()-amount)-(e.getKey().slot()==slot?1e-3:0);if(off<miss){miss=off;best=e.getKey();}}
        return best;
    }
    /** from = cell of the component. */
    Map<Inventory.Address,ItemStack> restoreCharge(Inventory now,GameItems items,Inventory.Address at,Inventory.Address from)throws Exception{
        var stack=artefact(now,at);var component=from==null?null:now.at(from);if(component==null)throw new IllegalArgumentException("economy_insufficient_items");
        var tags=items.tags(stack);float lost=ItemCare.condition(tags).lostMaximum();double share=restores(component.id(),quality(items.tags(component)),stack.id(),quality(tags));
        if(!(share>0))throw new IllegalArgumentException("wrong_component");if(!(lost>0))throw new IllegalArgumentException("nothing_to_do");
        var changes=new LinkedHashMap<Inventory.Address,ItemStack>();changes.put(from,component.count(component.count()-1));
        changes.put(at,items.tagged(stack,ItemCare.tag(new JsonObject(),ServicePackets.MAX_LOST,"float",(float)Math.max(0,lost-share))));return changes;
    }
    /** Serum and essence: new numbers and extra properties; afterwards the artefact has to be researched again. */
    Map<Inventory.Address,ItemStack> convert(Inventory now,GameItems items,Inventory.Address at,Inventory.Address from,RandomGenerator random)throws Exception{
        var stack=artefact(now,at);var used=now.at(from);if(used==null)throw new IllegalArgumentException("economy_insufficient_items");
        var rule=row(used.id());boolean stats=flag(rule,"stats_reroll"),bonus=flag(rule,"bonus_properties_reroll"),free=flag(rule,"owner_removal");
        if(!modifier(used.id())||!stats&&!bonus&&!free)throw new IllegalArgumentException("wrong_component");
        var name=row(stack.id()).get("unlocalized_name");if(free&&name!=null&&name.getAsString().equals("art.inside_rubik"))throw new IllegalArgumentException("wrong_component");
        var tree=items.configTree(stack);var tags=editable(tree);if(!tags.containsKey(ServicePackets.RESEARCHED))throw new IllegalArgumentException("not_researched");
        if(stats){tags.remove(ServicePackets.RESEARCHED);tags.put(SEED,random.nextInt());}
        if(bonus)tags.remove(BONUS_PROPERTIES);
        if(free){tags.remove("owner");tags.remove("personal_drop");tags.put("no_drop",(byte)1);}
        var done=items.fromConfigTree(tree);var changes=new LinkedHashMap<Inventory.Address,ItemStack>();changes.put(from,used.count(used.count()-1));
        changes.put(at,stats?done:items.artefactBonuses(done));return changes;
    }
    /** Energy of one piece, 0 = cannot be split. */
    int energy(int id,Map<String,Object> tags,long now){
        double base=number(row(id),"energy");if(!(base>0)||ItemNbt.number(tags,"art_type",0)==1)return 0;float f=(float)base;
        if(care.artefact(id)){
            long age=now-(long)ItemNbt.number(tags,"spawn_time",0);if(age>=12*3_600_000L)f*=.2f;else if(age>=2*3_600_000L)f*=.6f;
            return Math.round(f*ServicePackets.qualityCost(quality(tags))*ServicePackets.potentialCost(potential(tags)));
        }
        return Math.round(restorer(id)?f*ServicePackets.qualityCost(quality(tags)):f);
    }
    Map<String,Object> status(){var m=new LinkedHashMap<String,Object>();m.put("overcharges",tried);m.put("raised",raised);m.put("restored",restored);m.put("converted",converted);return m;}
}
