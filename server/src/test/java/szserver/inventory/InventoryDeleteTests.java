package szserver.inventory;

import szserver.net.InventoryPackets;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Native context-menu delete (packet 523) removes an exact inventory root. */
public final class InventoryDeleteTests {
    private static int checks;
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);checks++;}
    private static void rejected(Runnable operation){try{operation.run();throw new AssertionError("invalid delete request accepted");}catch(IllegalArgumentException expected){checks++;}}
    private static Inventory.Address address(int aggregate,int container,int slot){return new Inventory.Address(aggregate,container,slot);}
    private static byte[] body(int owner,int sequence,int aggregate,int container,int slot)throws IOException{
        var out=new ByteArrayOutputStream();try(var data=new DataOutputStream(out)){data.writeShort(owner);data.writeShort(sequence);data.writeByte(aggregate);data.writeByte(container);data.writeShort(slot);}return out.toByteArray();
    }
    /** Deleted items wait a week in their own container and come back unchanged. */
    private static void trash(ItemCatalog catalog,Inventory inventory,Path root)throws Exception{
        long now=1_700_000_000_000L,gone=now+Inventory.TRASH_TIME;Inventory.Address first=address(2,StorageLayout.TRASH,0),ammo=address(1,0,10);
        Inventory deleted=inventory.delete(ammo,now).after();ItemStack original=inventory.at(ammo),kept=deleted.at(first);
        check(deleted.at(ammo)==null&&kept.count()==40&&kept.deleteTime()==gone,"a deleted stack waits for a week");
        Inventory two=deleted.delete(address(2,0,5),now+1).after();
        check(two.at(address(2,StorageLayout.TRASH,1)).count()==25&&two.at(address(2,0,5))==null,"each deletion keeps its own time");
        rejected(()->two.delete(first,now));
        rejected(()->two.move(address(1,0,0),address(2,StorageLayout.TRASH,8),0,false));
        rejected(()->two.quick(address(1,0,0),List.of(address(2,StorageLayout.TRASH,8)),0));
        rejected(()->two.move(first,address(1,0,0),0,false));
        rejected(()->two.sort(first));

        Inventory back=two.move(first,ammo,0,false).after();
        check(back.at(first)==null&&Arrays.equals(back.at(ammo).properties(),original.properties())&&back.at(ammo).count()==40,"taken back as it was");
        check(back.move(address(2,StorageLayout.TRASH,1),ammo,0,false).after().at(ammo).count()==65,"joins an equal stack");
        Inventory part=two.move(first,ammo,15,true).after();
        check(part.at(ammo).count()==15&&part.at(ammo).deleteTime()==0&&part.at(first).count()==25&&part.at(first).deleteTime()==gone,"the rest stays deleted");
        check(two.quick(first,List.of(ammo),0).after().at(ammo).deleteTime()==0,"quick move takes back too");

        check(two.expired(gone-1).isEmpty()&&two.expired(gone).keySet().equals(Set.of(first)),"gone after a week");
        check(two.delete(address(1,0,0),gone+1).after().items().keySet().stream().filter(StorageLayout::trash).count()==1,"expired items make room");
        check(two.store(new ItemStack(2,30,0,new byte[0])).after().at(address(2,0,0)).count()==30&&two.at(address(2,0,0))==null,"mail to the storage ignores deleted items");

        Map<Inventory.Address,ItemStack> all=new LinkedHashMap<>();for(int slot=0;slot<StorageLayout.capacity(StorageLayout.TRASH);slot++)all.put(address(2,StorageLayout.TRASH,slot),new ItemStack(2,1,0,new byte[0]).deleteTime(gone));
        Inventory full=inventory.replace(all,0).after();rejected(()->full.delete(ammo,now));
        check(full.delete(ammo,gone).after().at(ammo)==null,"an expired bin is not full");

        UUID player=UUID.randomUUID();Path file=root.resolve("deleted.sjournal");
        try(var journal=new InventoryJournal(file,catalog)){journal.commit(player,new Inventory(catalog).replace(two.items(),0)).get();journal.compact().get();}
        try(var journal=new InventoryJournal(file,catalog)){check(journal.load(player).at(first).deleteTime()==gone&&journal.load(player).items().size()==two.items().size(),"deleted items are saved with the world");}

        byte[] blocked={2,(byte)43,0,0,0,0,0,0,0,9,(byte)StackProperties.NO_DELETE,1};
        Inventory quest=inventory.replace(Map.of(address(1,0,20),new ItemStack(2,1,0,new byte[0],blocked)),0).after();rejected(()->quest.delete(address(1,0,20),now));
        byte[] texts={3,3,0,0,0,2,0,1,65,0,0,4,0,2,66,67,(byte)58,0,0,0,1};
        check(Arrays.equals(StackProperties.time(StackProperties.time(texts,44,gone),44,0),texts)&&StackProperties.time(StackProperties.time(texts,44,gone),44)==gone,"other properties survive");
        rejected(()->StackProperties.time(new byte[]{1,44,0},44,0));
        byte[] sort=body(-1,0,0,0,0);check(StorageLayout.trash(InventoryPackets.sort(sort,StorageLayout.TRASH,true)),"sorting the bin is refused later, not an error of the client");
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("inventory-delete-");Path definitions=root.resolve("test-items.json");
        Files.writeString(definitions,"{\"1\":{\"type\":\"weapon\",\"slot_size\":\"2x1\"},\"2\":{\"type\":\"bullet\",\"stack_size\":100}}");
        ItemCatalog catalog=szserver.inventory.TestCatalog.current(definitions);
        Map<Inventory.Address,ItemStack> items=new LinkedHashMap<>();
        items.put(address(1,0,0),new ItemStack(1,1,0,new byte[0]));
        items.put(address(1,0,10),new ItemStack(2,40,0,new byte[0]));
        items.put(address(0,3,0),new ItemStack(1,1,0,new byte[0]));
        items.put(address(2,0,5),new ItemStack(2,25,0,new byte[0]));
        Inventory inventory=new Inventory(catalog).replace(items,0).after();

        Inventory.Plan full=inventory.remove(address(1,0,0),null);
        check(full.moved()==1&&full.after().at(address(1,0,0))==null,"full delete removes the bag root");
        check(full.changes().containsKey(address(1,0,0))&&full.changes().get(address(1,0,0))==null,"full delete publishes a null cell");
        check(full.after().at(address(1,0,10)).count()==40,"neighbouring stack is untouched");

        Inventory.Plan partial=inventory.remove(address(1,0,10),15);
        check(partial.moved()==15&&partial.after().at(address(1,0,10)).count()==25,"partial delete keeps the remaining count");
        check(inventory.at(address(1,0,10)).count()==40,"source revision is not mutated");

        check(inventory.remove(address(0,3,0),null).after().at(address(0,3,0))==null,"equipment root can be deleted");
        check(inventory.remove(address(2,0,5),null).after().at(address(2,0,5))==null,"storage root can be deleted");
        check(inventory.remove(10,40).after().at(address(1,0,10))==null,"legacy slot delete drops the emptied root too");

        rejected(()->inventory.remove(address(1,0,99),null));
        rejected(()->inventory.remove(address(1,0,10),0));
        rejected(()->inventory.remove(address(1,0,10),41));
        rejected(()->inventory.remove(address(1,7,10),null));

        trash(catalog,inventory,root);

        InventoryPackets.DeleteRequest request=InventoryPackets.delete(body(0,17,1,0,10));
        check(InventoryPackets.DELETE_ID==523&&InventoryPackets.DELETE_REQUEST.equals("749436561"),"native delete contract ids");
        check(request.owner()==0&&request.sequence()==17&&request.address().equals(address(1,0,10)),"delete packet decodes owner, sequence and address");
        try{InventoryPackets.delete(Arrays.copyOf(body(0,17,1,0,10),9));throw new AssertionError("trailing delete bytes accepted");}catch(IOException expected){checks++;}
        try{InventoryPackets.delete(Arrays.copyOf(body(0,17,1,0,10),7));throw new AssertionError("truncated delete packet accepted");}catch(IOException expected){checks++;}

        System.out.println("InventoryDeleteTests: "+checks+" checks");
    }
}
