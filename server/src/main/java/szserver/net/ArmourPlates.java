package szserver.net;

import com.google.gson.JsonObject;
import java.util.*;
import szserver.client.*;
import szserver.inventory.*;

/**
 * Armour plates. A plate takes a share of a bullet to the body ("damage_absorb_factor", percent) before the bullet resistance of the
 * suit counts, and loses as much durability ("armor") as it took. Rounds and guns change the share ("penetrating",
 * "plate_penetrating") and the loss ("armor_plate_damage"). An installed plate is a saved item inside the saved suit: tag.attach."0".
 */
final class ArmourPlates {
    /** Plate slots a suit can have at most; keys "0" to "15". */
    static final int SLOTS=16;
    private static final String ATTACHED="attach";

    /** armour = full durability in whole points, as the client counts; absorb = share of the shot; left = points that remain. */
    record Plate(double armour,double absorb,double left){
        Plate{left=Math.max(0,Math.min(armour,left));}
        /** Value of the tag "ndmg": 0 = new, 1 = broken. */
        double lost(){return 1-left/armour;}
        boolean broken(){return left<=0;}
    }
    /** item = config of the plate, lost = its tag "ndmg"; null when the item is no plate. */
    static Plate plate(JsonObject item,double lost){
        if(!plate(item))return null;double armour=Math.floor(number(item,"armor",0));if(armour<1)return null;
        return new Plate(armour,number(item,"damage_absorb_factor",20)/100,armour*(1-Math.max(0,Math.min(1,lost))));
    }
    static boolean plate(JsonObject item){return "armor_plate".equals(text(item,"type"));}
    /** A plate protects only after this time in the suit (milliseconds). */
    static long switchTime(JsonObject plate){return (long)Math.max(0,number(plate,"switch_cooldown_ms",2000));}

    /** penetration = part of the absorption that is ignored, negative adds to it; wear = factor of the damage to the plate. */
    record Shot(double penetration,double wear){
        /** Weapon modules and other bonuses, in percent. */
        Shot bonus(double penetrating,double plateDamage){return new Shot(penetration+penetrating/100,wear+plateDamage/100);}
    }
    /** "armor_plate_damage" is a percentage on a round and a plain factor on a gun. */
    static Shot shot(JsonObject round,JsonObject weapon){
        return new Shot((number(round,"penetrating",0)+number(weapon,"plate_penetrating",0))/100,number(round,"armor_plate_damage",0)/100+number(weapon,"armor_plate_damage",1));
    }

    /** damage = what goes on to the suit, broken = this shot used up the plate. */
    record Hit(double damage,double absorbed,Plate plate,boolean broken){
        /** Factor for an amount that already contains the bullet resistance. */
        double through(){return damage+absorbed>0?damage/(damage+absorbed):1;}
    }
    /** One bullet to the body; damage without the protection of the target. */
    static Hit absorb(double damage,Plate plate,JsonObject round,JsonObject weapon){return absorb(damage,plate,shot(round,weapon));}
    static Hit absorb(double damage,Plate plate,Shot shot){
        if(!(damage>0))return new Hit(0,0,plate,false);if(plate==null||plate.broken())return new Hit(damage,0,plate,false);
        double wanted=damage*Math.max(0,Math.min(1,plate.absorb()*(1-shot.penetration())));if(wanted<=0)return new Hit(damage,0,plate,false);
        double taken=Math.min(wanted,plate.left()),left=wanted>=plate.left()?0:plate.left()-wanted*Math.max(0,shot.wear());
        var after=new Plate(plate.armour(),plate.absorb(),left);
        return new Hit(damage-taken,taken,after,after.broken());
    }

    static int slots(JsonObject suit){return "armor".equals(text(suit,"type"))?(int)Math.max(0,Math.min(SLOTS,number(suit,"plate_slots",0))):0;}
    /** No suit has "compatible_plates" today; without it every plate fits. */
    static boolean fits(JsonObject suit,JsonObject plate,int slot){
        if(slot<0||slot>=slots(suit)||!plate(plate))return false;
        var only=suit.get("compatible_plates");if(only==null||!only.isJsonArray())return true;
        for(var id:only.getAsJsonArray())if(id.isJsonPrimitive()&&id.getAsInt()==number(plate,"item_id",-1))return true;
        return false;
    }

    // Suits and plates below are saved items {id, Count, Damage, tag{...}} (GameItems.configTree and fromConfigTree).
    /** Installed plate or null. */
    @SuppressWarnings("unchecked") static Map<String,Object> installed(Map<String,Object> suit,int slot)throws java.io.IOException{
        return ItemNbt.tagsOf(suit).get(ATTACHED) instanceof Map<?,?> all&&all.get(Integer.toString(slot)) instanceof Map<?,?> plate?(Map<String,Object>)plate:null;
    }
    /** Puts one plate in, null takes it out. Returns the plate that was there. */
    @SuppressWarnings("unchecked") static Map<String,Object> put(Map<String,Object> suit,Map<String,Object> plate,int slot)throws java.io.IOException{
        if(slot<0||slot>=SLOTS)throw new IllegalArgumentException("plate_slot");
        var old=installed(suit,slot);if(plate==null&&old==null)return null;
        var tags=(Map<String,Object>)suit.computeIfAbsent("tag",k->new LinkedHashMap<String,Object>());
        var all=(Map<String,Object>)tags.computeIfAbsent(ATTACHED,k->new LinkedHashMap<String,Object>());
        if(plate!=null)all.put(Integer.toString(slot),plate);else{all.remove(Integer.toString(slot));if(all.isEmpty())tags.remove(ATTACHED);}
        return old;
    }
    /** Request 2040: suit, "no plate" flag, plate, slot of the suit, flag, then owner and sequence. */
    record Request(int owner,int sequence,Inventory.Address suit,Inventory.Address plate,int slot){}
    static Request request(byte[] body)throws java.io.IOException{
        var in=Wire.input(body);var suit=address(in);int none=in.readUnsignedByte();if(none>1)throw new java.io.IOException("plate_request_layout");var plate=none==1?null:address(in);
        int slot=in.readInt();in.readBoolean();int owner=in.readShort(),sequence=in.readShort();
        if(in.available()!=0||slot<0||slot>=SLOTS)throw new java.io.IOException("plate_request_layout");
        return new Request(owner,sequence,suit,plate,slot);
    }
    private static Inventory.Address address(java.io.DataInputStream in)throws java.io.IOException{
        if(in.readUnsignedByte()!=1)throw new java.io.IOException("plate_request_layout");return new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());
    }
    /** Puts a plate in, exchanges it or takes it out (plateAt null); the old plate goes to the backpack. Runs on the inventory worker. */
    static Map<Inventory.Address,ItemStack> exchange(Inventory now,GameItems items,ItemCatalog catalog,Inventory.Address suitAt,Inventory.Address plateAt,int slot)throws Exception{
        var suit=now.at(suitAt);var plate=plateAt==null?null:now.at(plateAt);if(suit==null||suit.count()!=1||plateAt!=null&&(plate==null||plateAt.equals(suitAt)))throw new IllegalArgumentException("plate_item_missing");
        var row=catalog.get(suit.id()).properties();if(slots(row)<=slot)throw new IllegalArgumentException("plate_slot");
        if(plate!=null&&!fits(row,catalog.get(plate.id()).properties(),slot))throw new IllegalArgumentException("plate_incompatible");
        var tree=items.configTree(suit);var old=put(tree,plate==null?null:items.configTree(plate.count(1)),slot);if(plate==null&&old==null)throw new IllegalArgumentException("nothing_to_do");
        var changes=new LinkedHashMap<Inventory.Address,ItemStack>();changes.put(suitAt,items.fromConfigTree(tree));if(plateAt!=null)changes.put(plateAt,plate.count(plate.count()-1));
        if(old!=null)changes.putAll(now.replace(changes,0).after().give(items.fromConfigTree(old)).changes());
        return changes;
    }
    /** The plate in a worn suit, null = none. */
    static Plate worn(GameItems items,ItemCatalog catalog,ItemStack suit)throws Exception{
        if(slots(catalog.get(suit.id()).properties())<1)return null;var plate=installed(items.configTree(suit),0);return plate==null?null:plate(catalog.get(id(plate)).properties(),lost(plate));
    }
    static int id(Map<String,Object> item){return ((Number)item.get("id")).intValue()&0xFFFF;}
    static double lost(Map<String,Object> item)throws java.io.IOException{return ItemNbt.number(ItemNbt.tagsOf(item),ServicePackets.LOST,0);}
    @SuppressWarnings("unchecked") static void lost(Map<String,Object> item,double lost){
        ((Map<String,Object>)item.computeIfAbsent("tag",k->new LinkedHashMap<String,Object>())).put(ServicePackets.LOST,Math.max(0,Math.min(1,lost)));
    }

    private static String text(JsonObject p,String name){var v=p==null?null:p.get(name);return v!=null&&v.isJsonPrimitive()?v.getAsString():"";}
    private static double number(JsonObject p,String name,double fallback){
        var v=p==null?null:p.get(name);if(v==null||!v.isJsonPrimitive())return fallback;
        try{double n=v.getAsDouble();return Double.isFinite(n)?n:fallback;}catch(NumberFormatException text){return fallback;}
    }
    private ArmourPlates(){}
}
