package szserver.net;

import com.google.gson.*;
import java.util.*;
import szserver.inventory.ItemStack;

/**
 * Energy a player keeps at a researcher, and the items being split there. Every base has its own store; the work goes on while the window
 * is closed. The game's files have no size or speed, both come from services.json. Used by the network owner, saved with the inventories.
 */
final class EnergyStores {
    static final int CELLS=6;
    /** item is one stack; each = energy of one piece; done = energy already taken from the current piece. */
    static final class Cell{final ItemStack item;final int each;int count,done;Cell(ItemStack item,int each,int count,int done){this.item=item;this.each=each;this.count=count;this.done=done;}
        /** What is left of the stack; a piece that is not finished comes back whole. */
        ItemStack left(){return item.count(count);}}
    static final class Store{final UUID owner;final String base;long energy,at;final Cell[] cells=new Cell[CELLS];Store(UUID owner,String base){this.owner=owner;this.base=base;}
        boolean working(){for(var c:cells)if(c!=null)return true;return false;}
        List<ServicePackets.Cell> progress(long capacity){var out=new ArrayList<ServicePackets.Cell>();for(var c:cells)out.add(new ServicePackets.Cell(c==null?0:(int)(100L*c.done/c.each),c!=null&&energy<capacity));return out;}}
    private final Map<String,Store> stores=new HashMap<>();
    private final Set<Store> changed=new LinkedHashSet<>();
    double perSecond=100;long capacity=50_000;long split;

    private static String key(UUID owner,String base){return owner+":"+base;}
    Store at(UUID owner,String base,long now){return stores.computeIfAbsent(key(owner,base),k->{var s=new Store(owner,base);s.at=now;return s;});}
    /** The researchers of the first four bases keep less. */
    long capacity(String base){return ItemCare.mechanicRank(base)==null?capacity*2:capacity;}

    /** Energy made since the last call. true = a cell changed its number of pieces. */
    boolean advance(Store s,long now){
        long passed=Math.max(0,now-s.at);if(!s.working()){s.at=now;return false;}
        double exact=passed*perSecond/1000;long power=(long)exact;if(power<=0)return false;
        s.at=now-(long)((exact-power)*1000/perSecond);long room=capacity(s.base)-s.energy;boolean pieces=false;
        for(int i=0;i<CELLS&&room>0;i++){
            var c=s.cells[i];if(c==null)continue;
            long all=c.done+power;long whole=Math.min(c.count,all/c.each);
            whole=Math.min(whole,(room+c.each-1)/c.each); // the last piece may overflow, the store takes what fits
            if(whole>0){s.energy=Math.min(capacity(s.base),s.energy+whole*c.each);split+=whole;c.count-=(int)whole;pieces=true;room=capacity(s.base)-s.energy;}
            c.done=c.count==0||room<=0?0:(int)Math.min(c.each-1,all-whole*c.each);if(c.count==0)s.cells[i]=null;
        }
        changed.add(s);return pieces;
    }
    void put(Store s,int cell,ItemStack item,int each){if(s.cells[cell]!=null||each<=0)throw new IllegalStateException("energy_cell");s.cells[cell]=new Cell(item,each,item.count(),0);changed.add(s);}
    void clear(Store s,int cell){s.cells[cell]=null;changed.add(s);}
    boolean spend(Store s,long amount){if(amount<0||s.energy<amount)return false;s.energy-=amount;changed.add(s);return true;}
    void add(Store s,long amount){s.energy=Math.max(0,Math.min(capacity(s.base),s.energy+amount));changed.add(s);}

    void drainChanges(JsonObject patch){
        for(var s:changed){
            var o=new JsonObject();o.addProperty("energy",s.energy);o.addProperty("at",s.at);var cells=new JsonArray();
            for(int i=0;i<CELLS;i++){var c=s.cells[i];if(c==null)continue;var j=new JsonObject();j.addProperty("cell",i);j.addProperty("each",c.each);j.addProperty("done",c.done);j.add("item",c.left().json());cells.add(j);}
            o.add("cells",cells);patch.add("energy:"+key(s.owner,s.base),o);
        }
        changed.clear();
    }
    void restore(Map<String,JsonObject> rows){
        rows.forEach((key,o)->{
            if(!key.startsWith("energy:")||!o.has("energy"))return;var parts=key.split(":",3);var s=new Store(UUID.fromString(parts[1]),parts[2]);
            s.energy=o.get("energy").getAsLong();s.at=o.get("at").getAsLong();if(s.energy<0)throw new IllegalStateException("negative_energy");
            for(var e:o.getAsJsonArray("cells")){var j=e.getAsJsonObject();var item=ItemStack.read(j.getAsJsonObject("item"));s.cells[j.get("cell").getAsInt()]=new Cell(item,j.get("each").getAsInt(),item.count(),j.get("done").getAsInt());}
            stores.put(key(s.owner,s.base),s);
        });
    }
    Map<String,Object> status(){return Map.of("stores",stores.size(),"split",split,"perSecond",perSecond,"capacity",capacity);}
}
