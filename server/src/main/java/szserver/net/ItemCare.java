package szserver.net;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import szserver.client.*;
import szserver.inventory.*;

/**
 * Item condition: wear, repair, artefact research and charging as edits of the item tags. Prices and armour wear follow the game
 * files; weapon wear per shot is "weaponPointsPerShot" in <data>/services.json. Methods with GameItems run on the inventory worker.
 */
final class ItemCare {
    static final Inventory.Address ARMOUR=new Inventory.Address(0,1,0),PRIMARY=new Inventory.Address(0,6,0),SECONDARY=new Inventory.Address(0,7,0),CONTAINER=new Inventory.Address(0,3,0);
    boolean wear=true;double weaponPoints=1,armourFactor=1,repairFactor=1,researchFactor=1,chargeFactor=1;String error="";
    /** Energy a researcher makes from split items per second, and the most a store keeps in the south (twice as much elsewhere). */ double energyPerSecond=100;long energyCapacity=50_000;
    /** Hours of wearing that use up a full artefact, 0 = never. The game's files have no number for it, this one is ours. */ double artefactHours=30;
    private final ItemCatalog catalog;
    long repaired,researched,charged,recharged,roubles,wearWrites;

    ItemCare(ItemCatalog catalog,Path config){
        this.catalog=catalog;
        try{
            var o=Files.exists(config)?JsonParser.parseString(Files.readString(config,StandardCharsets.UTF_8)).getAsJsonObject():new JsonObject();
            wear=!o.has("wear")||o.get("wear").getAsBoolean();weaponPoints=number(o,"weaponPointsPerShot",1);armourFactor=number(o,"armourWearFactor",1);repairFactor=number(o,"repairPriceFactor",1);researchFactor=number(o,"researchPriceFactor",1);chargeFactor=number(o,"chargePriceFactor",1);
            energyPerSecond=o.has("energyPerSecond")?Math.max(1,Math.min(100_000,o.get("energyPerSecond").getAsDouble())):100;energyCapacity=o.has("energyCapacity")?Math.max(1000,Math.min(10_000_000,o.get("energyCapacity").getAsLong())):50_000;artefactHours=number(o,"artefactHours",30);
            if(!Files.exists(config)){
                o.addProperty("wear",wear);o.addProperty("weaponPointsPerShot",weaponPoints);o.addProperty("armourWearFactor",armourFactor);o.addProperty("repairPriceFactor",repairFactor);o.addProperty("researchPriceFactor",researchFactor);o.addProperty("chargePriceFactor",chargeFactor);o.addProperty("energyPerSecond",energyPerSecond);o.addProperty("energyCapacity",energyCapacity);o.addProperty("artefactHours",artefactHours);
                o.addProperty("_help","wear=false: gear never wears out. weaponPointsPerShot is our own number (not in the game's files): durability of weapons is 1000-13000 points. energyPerSecond and energyCapacity (researchers, twice as much in the north) are our own numbers too. artefactHours: hours of wearing outside the bases until a full artefact is empty (0 = never), also ours.");
                Files.createDirectories(config.toAbsolutePath().getParent());Files.writeString(config,new GsonBuilder().setPrettyPrinting().create().toJson(o),StandardCharsets.UTF_8);
            }
        }catch(Exception bad){error="services.json: "+bad.getMessage();}
    }
    private static double number(JsonObject o,String key,double fallback){return o.has(key)?Math.max(0,Math.min(1000,o.get(key).getAsDouble())):fallback;}

    private JsonObject row(int id){try{return catalog.get(id).properties();}catch(IllegalArgumentException unknown){return new JsonObject();}}
    private double field(int id,String key){var v=row(id).get(key);return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber()?v.getAsDouble():0;}
    private String type(int id){try{return catalog.get(id).type();}catch(IllegalArgumentException unknown){return "";}}
    int durability(int id){return (int)field(id,"durability");}
    boolean repairable(int id){return durability(id)>0&&field(id,"repair_cost")>0;}
    boolean artefact(int id){return Set.of("artefakt","ravent/multiset_artefact").contains(type(id));}
    boolean artefactHolder(int id){return Set.of("backpack","container").contains(type(id));}

    /** Same steps as the price in the client's trade window (artefacts.json "..._price_bonus_factor", "max_price_cap_factor"). */
    static long artefactPrice(long base,Map<String,Object> tags,long now){
        if(ItemNbt.number(tags,"art_type",0)==1)return Math.min(base,1);
        long age=now-(long)ItemNbt.number(tags,"spawn_time",0);float price=base;
        if(age<2*3_600_000L)price*=1.3f;else if(age<12*3_600_000L)price*=1.1f;
        price*=1+(float)ItemNbt.number(tags,ServicePackets.POTENTIAL,0)*.1f;
        price*=1-(float)Math.max(0,Math.min(1,ItemNbt.number(tags,ServicePackets.MAX_LOST,0)));
        price=(float)(price*Math.pow(1.5,Math.max(0,Math.min(6,(int)ItemNbt.number(tags,ServicePackets.QUALITY,0)))));
        price*=1+(float)Math.max(-2,Math.min(2,ItemNbt.number(tags,ServicePackets.RESEARCHED,0)))*.25f;
        return Math.min((long)price,base*20);
    }
    /** What a buyer pays for one piece. */
    long buyerPrice(GameItems items,ItemStack stack,long base)throws Exception{return artefact(stack.id())?artefactPrice(base,items.tags(stack),System.currentTimeMillis()):base;}

    private static final List<String> RANKS=List.of("picklock","newbie","stalker","veteran","master","legend");
    /** Highest rank the mechanic of a base works on, null = every rank. Handbook "Механик": Swamps and Roadside bases have a limit. */
    static String mechanicRank(String base){return base==null?null:switch(base){case "csky","lodochnaya"->"STALKER";case "garage","foton2"->"VETERAN";default->null;};}
    /** Mechanics refuse gear with less than 15 % of its maximum durability left. */
    static final double MIN_MAXIMUM=.15;
    boolean accepts(String limit,int id,Map<String,Object> tags){
        if(1-condition(tags).lostMaximum()<MIN_MAXIMUM-1e-6)return false;if(limit==null)return true;
        var rank=row(id).get("rank");return rank==null||!rank.isJsonPrimitive()||RANKS.indexOf(rank.getAsString().toLowerCase(Locale.ROOT))<=RANKS.indexOf(limit.toLowerCase(Locale.ROOT));
    }

    record Condition(double lost,float lostMaximum){}
    static Condition condition(Map<String,Object> tags){float max=(float)ItemNbt.number(tags,ServicePackets.MAX_LOST,0);return new Condition(Math.max(max,ItemNbt.number(tags,ServicePackets.LOST,0)),max);}
    static JsonObject tag(JsonObject to,String name,String type,Number value){var o=new JsonObject();o.addProperty("type",type);o.addProperty("value",value);to.add(name,o);return to;}

    /** Roubles for one item, 0 = nothing to repair. */
    long repairPrice(int id,Map<String,Object> tags){
        if(!repairable(id))return 0;var c=condition(tags);
        return Math.round(ServicePackets.repairPrice(durability(id),c.lost(),c.lostMaximum(),(float)field(id,"repair_cost"),Upgrades.level(tags),1,1)*repairFactor);
    }
    /** Price of a change; throws "price" when the player cannot pay. */
    static final class Bill{long price;int items;double discount;final long money;/** Paid with energy of the researcher. */final boolean energy;Bill(long money){this(money,false);}Bill(long money,boolean energy){this.money=money;this.energy=energy;}
        void check(){if(items==0)throw new IllegalArgumentException("nothing_to_do");if(price>money)throw new IllegalArgumentException("not_enough_money:"+price);}}

    /** limit = highest rank this mechanic works on, null = every rank. */
    Map<Inventory.Address,ItemStack> repair(Inventory now,GameItems items,List<Inventory.Address> at,Bill bill,String limit)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();int refused=0;
        for(var a:at){var stack=now.at(a);if(stack==null||!repairable(stack.id()))continue;var tags=items.tags(stack);long price=repairPrice(stack.id(),tags);var c=condition(tags);if(c.lost()<=c.lostMaximum())continue;
            if(!accepts(limit,stack.id(),tags)){refused++;continue;}
            bill.price+=Math.round(price*(1-bill.discount));bill.items++;out.put(a,items.tagged(stack,tag(new JsonObject(),ServicePackets.LOST,"double",ServicePackets.restored(c.lostMaximum()))));}
        if(refused>0&&bill.items==0)throw new IllegalArgumentException("mechanic_limit");
        bill.check();return out;
    }
    Map<Inventory.Address,ItemStack> research(Inventory now,GameItems items,List<Inventory.Address> at,Bill bill,Random random)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var a:at){var stack=now.at(a);if(stack==null||!artefact(stack.id()))continue;var tags=items.tags(stack);if(tags.containsKey(ServicePackets.RESEARCHED))continue;
            bill.price+=Math.round(ServicePackets.researchPrice((int)field(stack.id(),"research_cost"),(int)ItemNbt.number(tags,ServicePackets.QUALITY,0),1,1)*researchFactor*(1-bill.discount));bill.items++;
            var add=tag(new JsonObject(),ServicePackets.RESEARCHED,"float",(float)Math.max(-2,Math.min(2,random.nextGaussian())));
            if(!tags.containsKey("stats_seed"))tag(add,"stats_seed","integer",random.nextInt());if(!tags.containsKey(ServicePackets.QUALITY))tag(add,ServicePackets.QUALITY,"byte",0);
            out.put(a,items.artefactBonuses(items.tagged(stack,add)));}
        bill.check();return out;
    }
    private long chargePrice(int id,Map<String,Object> tags,boolean energy){
        var c=condition(tags);if(!tags.containsKey(ServicePackets.RESEARCHED)||c.lost()<=c.lostMaximum())return 0;
        if(energy)return ServicePackets.chargeEnergy((int)field(id,"charge_energy"),c.lost(),c.lostMaximum(),(int)ItemNbt.number(tags,ServicePackets.QUALITY,0),(int)ItemNbt.number(tags,ServicePackets.POTENTIAL,0));
        return Math.round(ServicePackets.chargePrice((int)field(id,"charge_money"),c.lost(),c.lostMaximum(),(int)ItemNbt.number(tags,ServicePackets.QUALITY,0),(int)ItemNbt.number(tags,ServicePackets.POTENTIAL,0),1)*chargeFactor);
    }
    /** One artefact, or all artefacts in a container. */
    Map<Inventory.Address,ItemStack> charge(Inventory now,GameItems items,Inventory.Address at,Bill bill)throws Exception{
        var stack=now.at(at);if(stack==null)throw new IllegalArgumentException("nothing_to_do");
        if(artefact(stack.id())){
            var tags=items.tags(stack);var c=condition(tags);long price=chargePrice(stack.id(),tags,bill.energy);if(c.lost()>c.lostMaximum()&&tags.containsKey(ServicePackets.RESEARCHED)){bill.price=price;bill.items=1;}
            bill.check();return Map.of(at,items.tagged(stack,tag(new JsonObject(),ServicePackets.LOST,"double",ServicePackets.restored(c.lostMaximum()))));
        }
        var tree=items.configTree(stack);for(var value:tree.values())nested(value,bill);bill.check();
        return Map.of(at,items.fromConfigTree(tree));
    }
    /** Artefacts are compounds {id, tag{...}} somewhere inside the container's tag. */
    @SuppressWarnings("unchecked") private void nested(Object value,Bill bill){
        if(value instanceof List<?> list){for(var v:list)nested(v,bill);return;}
        if(!(value instanceof Map<?,?> raw))return;var map=(Map<String,Object>)raw;
        if(map.get("id") instanceof Number id&&map.get("tag") instanceof Map<?,?> inner&&artefact(id.intValue()&0xFFFF)){
            var tags=(Map<String,Object>)inner;var c=condition(tags);if(c.lost()>c.lostMaximum()&&tags.containsKey(ServicePackets.RESEARCHED)){bill.price+=chargePrice(id.intValue()&0xFFFF,tags,bill.energy);bill.items++;tags.put(ServicePackets.LOST,ServicePackets.restored(c.lostMaximum()));}
            return;
        }
        for(var v:map.values())nested(v,bill);
    }
    /** Detectors and scanners of the generator: every item with a "recharge_cost". */
    boolean rechargeable(int id){return row(id).has("recharge_cost");}
    /** Same sums as the charging window. Scanner: roubles per used unit, five steps; detector: share of the full price. */
    static long scannerCharge(int used,double[] steps){return (long)(int)(used*(float)steps[used>2000?4:used>1000?3:used>500?2:used>100?1:0]);}
    static long detectorCharge(int durability,double lost,double full){return durability<=0?0:(long)(int)((float)(int)(durability*lost)/(float)durability*(float)full);}
    Map<Inventory.Address,ItemStack> recharge(Inventory now,GameItems items,List<Inventory.Address> at,Bill bill)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var a:at){
            var stack=now.at(a);if(stack==null||!stack.stateful()||!rechargeable(stack.id()))continue;var cost=row(stack.id()).get("recharge_cost");long price;ItemStack full;
            if(cost.isJsonArray()){
                var steps=new double[5];for(int i=0;i<5;i++)steps[i]=cost.getAsJsonArray().get(i).getAsDouble();
                price=scannerCharge((int)SignalPackets.used(stack.state()),steps);full=stack.state(SignalPackets.full(stack.state()));
            }else{price=detectorCharge(durability(stack.id()),condition(items.tags(stack)).lost(),cost.getAsDouble());full=items.tagged(stack,tag(new JsonObject(),ServicePackets.LOST,"double",0d));}
            if(price<=0)continue;bill.price+=Math.round(price*(1-bill.discount));bill.items++;out.put(a,full);
        }
        bill.check();return out;
    }
    /** Tags that describe an item without an owner; the client removes the same ones when an item becomes personal. */
    static final List<String> UNBOUND=List.of("non_personal","no_drop","personal_on_use","personal_on_get","personal_drop_on_get","dupsa");
    /** Makes a saved item {id, tag{...}} the property of a player. false = it already has an owner. */
    @SuppressWarnings("unchecked") static boolean own(Map<String,Object> tree,String owner)throws java.io.IOException{
        if(ItemNbt.tagsOf(tree).get("owner") instanceof String s&&!s.isEmpty())return false;
        var tags=(Map<String,Object>)tree.computeIfAbsent("tag",k->new LinkedHashMap<String,Object>());
        if(tags.remove("personal_drop_on_get")!=null)tags.put("personal_drop",(byte)1);
        tags.keySet().removeAll(UNBOUND);tags.put("owner",owner);return true;
    }
    record Target(Inventory.Address at,ItemStack stack){}
    private static final UUID NONE=new UUID(0,0);
    @FunctionalInterface interface NumberOf{UUID of(ItemStack stack)throws Exception;}
    static boolean same(UUID number,UUID other,ItemStack wanted,ItemStack stack){
        return wanted.id()==stack.id()&&(NONE.equals(number)?wanted.mergeable(stack):number.equals(other));
    }
    /** Prefer the actual instance. If it moved or was edited, follow its native UUID.
     * With unnumbered twins the original slot or a unique match is required. */
    static Inventory.Address locate(Map<Inventory.Address,ItemStack> all,Target target,NumberOf numberOf)throws Exception{
        ItemStack wanted=target.stack();
        if(all.get(target.at())==wanted)return target.at();
        for(var e:all.entrySet())if(e.getValue()==wanted)return e.getKey();
        UUID number=numberOf.of(wanted);
        var original=all.get(target.at());
        if(original!=null&&original.id()==wanted.id()&&same(number,numberOf.of(original),wanted,original))return target.at();
        Inventory.Address match=null;
        for(var e:all.entrySet()){
            var stack=e.getValue();
            if(stack.id()!=wanted.id()||!same(number,numberOf.of(stack),wanted,stack))continue;
            if(match!=null)return null;
            match=e.getKey();
        }
        return match;
    }
    /** Only the selected copy and items actually equipped under the native on-use rule may bind. */
    Map<Inventory.Address,ItemStack> bind(Inventory now,GameItems items,Target wanted,String owner)throws Exception{
        var all=now.items();var selected=wanted==null?null:locate(all,wanted,items::identity);
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var e:all.entrySet()){
            var stack=e.getValue();if(!stack.stateful())continue;
            if(!e.getKey().equals(selected)&&!(e.getKey().aggregate()==0&&items.bindsOnUse(stack)))continue;
            var tree=items.configTree(stack);if(own(tree,owner))out.put(e.getKey(),items.fromConfigTree(tree));
        }
        return out;
    }
    /** plate = share of the full durability the plate in a suit has lost; charge = the same for all artefacts in a container. */
    record Wear(Target target,double points,double plate,double charge){
        Wear(Target target,double points){this(target,points,0,0);}
        Wear combine(Wear newer){return new Wear(newer.target,points+newer.points,plate+newer.plate,charge+newer.charge);}
    }
    /** Artefacts in a container lose charge; empty ones stay empty. false = nothing changed. */
    @SuppressWarnings("unchecked") private boolean discharge(Object value,double share){
        boolean changed=false;
        if(value instanceof List<?> list){for(var v:list)changed|=discharge(v,share);return changed;}
        if(!(value instanceof Map<?,?> raw))return false;var map=(Map<String,Object>)raw;
        if(map.get("id") instanceof Number id&&map.get("tag") instanceof Map<?,?> inner&&artefact(id.intValue()&0xFFFF)){
            var tags=(Map<String,Object>)inner;double lost=condition(tags).lost();if(lost>=1||!tags.containsKey(ServicePackets.RESEARCHED))return false;
            tags.put(ServicePackets.LOST,Math.min(1,lost+share));return true;
        }
        for(var v:map.values())changed|=discharge(v,share);return changed;
    }
    /** Wear may be flushed after a move or a swap to a different copy of the same model. */
    Map<Inventory.Address,ItemStack> wear(Inventory now,GameItems items,Collection<Wear> pending)throws Exception{
        var totals=new LinkedHashMap<Inventory.Address,Double>();var plates=new LinkedHashMap<Inventory.Address,Double>();var charges=new LinkedHashMap<Inventory.Address,Double>();
        for(var change:pending){
            var at=locate(now.items(),change.target(),items::identity);
            if(at!=null){totals.merge(at,change.points(),Double::sum);if(change.plate()>0)plates.merge(at,change.plate(),Double::sum);if(change.charge()>0)charges.merge(at,change.charge(),Double::sum);}
        }
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var e:totals.entrySet()){
            var stack=now.at(e.getKey());int max=durability(stack.id());if(max<=0)continue;
            var c=condition(items.tags(stack));double lost=ServicePackets.wear(max,c.lost(),c.lostMaximum(),e.getValue());
            if(lost>c.lost())out.put(e.getKey(),items.tagged(stack,tag(new JsonObject(),ServicePackets.LOST,"double",lost)));
        }
        for(var e:plates.entrySet()){
            var tree=items.configTree(out.getOrDefault(e.getKey(),now.at(e.getKey())));var plate=ArmourPlates.installed(tree,0);
            if(plate!=null){ArmourPlates.lost(plate,ArmourPlates.lost(plate)+e.getValue());out.put(e.getKey(),items.fromConfigTree(tree));}
        }
        for(var e:charges.entrySet()){var tree=items.configTree(now.at(e.getKey()));if(discharge(tree,e.getValue()))out.put(e.getKey(),items.fromConfigTree(tree));}
        return out;
    }
    /** Admin: percent = remaining condition. */
    Map<Inventory.Address,ItemStack> set(Inventory now,GameItems items,double percent)throws Exception{
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var a:List.of(ARMOUR,PRIMARY,SECONDARY)){var stack=now.at(a);if(stack==null||durability(stack.id())<=0)continue;var c=condition(items.tags(stack));out.put(a,items.tagged(stack,tag(new JsonObject(),ServicePackets.LOST,"double",Math.max(c.lostMaximum(),1-percent/100))));}
        return out;
    }
    /** Points an armour loses by a hit of this kind, 0 = not affected. */
    double armourPoints(String cause,float damage){
        double factor=switch(cause){
            case "bullet","melee","mob","player","trampoline","blackhole","carousel","circus"->1;case "explosion"->1.25;
            case "burn","lighter","steam","puh"->.25;case "electra","tesla"->.1;default->0;};
        return Float.isFinite(damage)&&damage>0?Math.min(damage,100)/5*factor*armourFactor:0;
    }
    Map<String,Object> status(){var m=new LinkedHashMap<String,Object>();m.put("wear",wear);m.put("weaponPointsPerShot",weaponPoints);m.put("artefactHours",artefactHours);m.put("repaired",repaired);m.put("researched",researched);m.put("charged",charged);m.put("recharged",recharged);m.put("roubles",roubles);m.put("wearWrites",wearWrites);m.put("error",error);return m;}
}
