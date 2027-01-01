package szserver.net;

import szserver.inventory.*;
import java.util.*;

/**
 * An open mechanic (45), researcher (44), letter (46), auction lot (47) or generator (48) window. As in {@link VendorCart} the cells reference
 * stacks that stay in the backpack. Aggregate 0 is the backpack: window (0,c,s) = backpack (1,c,s). The mechanic also shows what is worn:
 * window (2,c,s) = equipment (0,c,s).
 */
final class ServiceWindow {
    /** null = generator. */ final Services kind;final int id,entity;final String npc;/** Place of the generator. */ final szserver.world.World.Vec at;boolean busy;String limit;
    final TreeMap<Inventory.Address,VendorCart.Ref> cells=new TreeMap<>();
    ServiceWindow(Services kind,int entity,String npc){this.kind=kind;this.entity=entity;this.npc=npc;at=null;id=window(kind);}
    ServiceWindow(szserver.world.World.Vec generator){kind=null;entity=0;npc="";at=generator;id=ServicePackets.CHARGER_WINDOW;}
    boolean generator(){return at!=null;}
    static final int MAIL_WINDOW=46,LOT_WINDOW=47;
    static int window(Services kind){return switch(kind){case REPAIR->ServicePackets.REPAIR_WINDOW;case RESEARCH->ServicePackets.RESEARCH_WINDOW;case MAIL->MAIL_WINDOW;case AUCTION->LOT_WINDOW;case CONTRACTS,QUEST,PERSON,DELIVERY,RECEIVER->-1;};}
    /** Letter and lot: any item in the 8 x 5 grid; a lot is one stack. */
    boolean parcel(){return kind==Services.MAIL||kind==Services.AUCTION;}

    /** Cells of the window that can be filled. */
    boolean slot(Inventory.Address a){
        if(parcel())return a.aggregate()==1&&a.container()==0&&a.slot()<MailPackets.GRID_SLOTS&&(kind==Services.MAIL||cells.isEmpty()||cells.size()==1&&cells.containsKey(a));
        if(generator())return grid(a); // 8 x 4 like the researcher
        if(kind==Services.REPAIR)return a.aggregate()==ServicePackets.REPAIR_SLOT&&a.container()==0&&a.slot()==0;
        return grid(a)||input(a)||modifier(a)||charge(a);
    }
    static boolean grid(Inventory.Address a){return a.aggregate()==ServicePackets.RESEARCH_IN&&a.container()==0&&a.slot()<ServicePackets.RESEARCH_GRID;}
    /** Conversion: the artefact and the serum or essence; the result lies in a cell of its own. */
    static final Inventory.Address INPUT=new Inventory.Address(ServicePackets.RESEARCH_IN,1,0),MODIFIER=new Inventory.Address(ServicePackets.RESEARCH_IN,2,0),OUTPUT=new Inventory.Address(ServicePackets.RESEARCH_OUT,0,0);
    static boolean input(Inventory.Address a){return a.equals(INPUT);}
    static boolean modifier(Inventory.Address a){return a.equals(MODIFIER);}
    /** Splitting into energy: these items really leave the backpack, see {@link EnergyStores}. */
    static boolean split(Inventory.Address a){return a.aggregate()==ServicePackets.DISINTEGRATION&&a.container()<EnergyStores.CELLS&&a.slot()==0;}
    EnergyStores.Store store;
    static boolean charge(Inventory.Address a){return a.aggregate()==ServicePackets.CHARGE_SLOT&&a.container()==0&&a.slot()==0;}
    boolean referenced(Inventory.Address from){for(var r:cells.values())if(r.from().equals(from))return true;return false;}
    /** Drops cells whose item was moved, used or replaced. */
    void prune(Inventory inventory){cells.values().removeIf(r->!r.matches(inventory.at(r.from())));}
    /** Keeps an item in its cell when the service itself changed it. */
    void follow(Map<Inventory.Address,ItemStack> changes){cells.replaceAll((cell,r)->{var now=changes.get(r.from());return now!=null&&now.id()==r.id()&&now.count()==r.count()?new VendorCart.Ref(r.from(),now,r.count()):r;});}
    List<Inventory.Address> sources(java.util.function.Predicate<Inventory.Address> cell){var out=new ArrayList<Inventory.Address>();cells.forEach((a,r)->{if(cell.test(a))out.add(r.from());});return out;}

    /** Worn gear in the mechanic's window, null = another cell. */
    Inventory.Address worn(Inventory.Address window){return kind==Services.REPAIR&&window.aggregate()==ServicePackets.REPAIR_WORN?new Inventory.Address(0,window.container(),window.slot()):null;}
    /** Equipment without the items in the window. */
    byte[] equipment(Inventory inventory){
        var list=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();for(var e:inventory.items().entrySet())if(e.getKey().aggregate()==0&&!referenced(e.getKey()))list.add(Map.entry(e.getKey(),e.getValue()));
        return InventoryPackets.snapshot(0,0,list);
    }
    /** Backpack without the items in the window, then the window cells. */
    byte[] resync(Inventory inventory){
        prune(inventory);var bag=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();
        for(var e:inventory.items().entrySet())if(e.getKey().aggregate()==1&&!referenced(e.getKey()))bag.add(Map.entry(e.getKey(),e.getValue()));
        byte[] out=InventoryPackets.snapshot(0,1,bag);if(kind==Services.REPAIR)out=Wire.concat(out,equipment(inventory));
        for(int aggregate:kind!=Services.RESEARCH?new int[]{1}:new int[]{ServicePackets.RESEARCH_IN,ServicePackets.RESEARCH_OUT,ServicePackets.CHARGE_SLOT}){
            var list=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();cells.forEach((a,r)->{if(a.aggregate()==aggregate)list.add(Map.entry(a,inventory.at(r.from())));});
            out=Wire.concat(out,InventoryPackets.snapshot(id,aggregate,list));
        }
        return store==null?out:Wire.concat(out,split());
    }
    /** The cells that are being split. */
    byte[] split(){
        var list=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();for(int i=0;i<EnergyStores.CELLS;i++)if(store.cells[i]!=null)list.add(Map.entry(new Inventory.Address(ServicePackets.DISINTEGRATION,i,0),store.cells[i].left()));
        return InventoryPackets.snapshot(id,ServicePackets.DISINTEGRATION,list);
    }
}
