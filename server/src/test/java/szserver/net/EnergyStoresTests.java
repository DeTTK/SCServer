package szserver.net;

import com.google.gson.JsonObject;
import java.util.*;
import szserver.inventory.ItemStack;

/** Splitting items into energy: time, full store, taking back, saving. */
public final class EnergyStoresTests {
    private static int checks;
    private static void check(String name,Object got,Object wanted){checks++;if(!Objects.equals(got,wanted))throw new AssertionError(name+": "+got+" instead of "+wanted);}
    public static void main(String[] args){
        var me=UUID.fromString("00000000-0000-0000-0000-000000000001");var all=new EnergyStores();all.perSecond=100;all.capacity=5000;
        var s=all.at(me,"csky",0);check("south",all.capacity("csky"),5000L);check("north",all.capacity("sever"),10_000L);
        all.put(s,0,new ItemStack(16719,4,0,new byte[0]),500);check("nothing yet",all.advance(s,0),false);
        check("two seconds",all.advance(s,2000),false);check("not credited",s.energy,0L);check("percent",s.progress(5000).get(0).percent(),40);
        for(int ms=2050;ms<=5000;ms+=50)all.advance(s,ms);check("one piece",s.energy,500L);check("three left",s.cells[0].count,3);
        // two cells work at the same time, also while the window is closed
        all.put(s,3,new ItemStack(16348,1,0,new byte[0]),1250);all.advance(s,5000+20_000);check("all done",s.energy,500L+1500+1250);check("cells empty",s.working(),false);
        // a full store stops the work and keeps the rest
        all.put(s,1,new ItemStack(16719,10,0,new byte[0]),500);all.advance(s,25_000+600_000);check("full",s.energy,5000L);check("rest",s.cells[1].count,6);check("stopped",s.progress(5000).get(1).active(),false);
        check("spend",all.spend(s,1200),true);check("too much",all.spend(s,3801),false);check("left",s.energy,3800L);
        // written with the inventories and read again
        var patch=new JsonObject();all.drainChanges(patch);var rows=new HashMap<String,JsonObject>();for(var e:patch.entrySet())rows.put(e.getKey(),e.getValue().getAsJsonObject());
        var again=new EnergyStores();again.perSecond=100;again.capacity=5000;again.restore(rows);var t=again.at(me,"csky",0);check("energy",t.energy,3800L);check("items",t.cells[1].left().count(),6);check("id",t.cells[1].left().id(),16719);
        var none=new JsonObject();all.drainChanges(none);check("only changes",none.size(),0);again.clear(t,1);check("taken out",t.working(),false);
        check("bases are separate",again.at(me,"sever",0).energy,0L);
        System.out.println("energy stores: "+checks+" checks");
    }
}
