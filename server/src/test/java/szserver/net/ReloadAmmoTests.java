package szserver.net;

import java.util.List;
import java.util.Map;
import szserver.inventory.Inventory;
import szserver.inventory.ItemStack;

public final class ReloadAmmoTests {
    public static void main(String[] args) {
        var backpack=Map.of(
            new Inventory.Address(1,0,0),new ItemStack(12,120,0,new byte[0]),
            new Inventory.Address(1,0,1),new ItemStack(13,10,0,new byte[0]),
            new Inventory.Address(2,0,0),new ItemStack(11,40,0,new byte[0]));
        var compatible=List.of(11,12);
        check(GameServer.carriedAmmo(backpack,compatible::contains)==120);
        check(GameServer.selectReloadAmmo(backpack,compatible,11,0,0,false)==12);
        check(GameServer.selectReloadAmmo(backpack,compatible,11,30,12,false)==12);
        check(GameServer.selectReloadAmmo(backpack,compatible,11,10,0,false)==0);
        check(GameServer.selectReloadAmmo(backpack,compatible,11,0,13,false)==0);
        check(GameServer.selectReloadAmmo(backpack,compatible,11,0,11,false)==0);
        System.out.println("PASS compatible backpack reserve and reload selection");
    }

    private static void check(boolean valid) {
        if(!valid)throw new AssertionError();
    }
}
