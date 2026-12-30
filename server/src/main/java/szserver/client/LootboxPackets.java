package szserver.client;
import java.io.*;
import java.util.*;
import szserver.inventory.ItemStack;
import szserver.net.*;

/** Native inventory-case menu and RPC3/response44; all item selection remains server-owned. */
public final class LootboxPackets {
    public record Open(int sequence,int item,boolean tradeable,int count){}
    public static Open request(byte[] body)throws IOException {
        if(body.length<6)throw new IOException("lootbox_rpc_size");var in=Wire.input(body);int sequence=in.readInt(),type=in.readUnsignedShort();if(type!=3)return null;
        if(body.length!=15)throw new IOException("lootbox_rpc_size");int item=in.readInt(),kind=in.readUnsignedByte(),count=in.readInt();if(sequence<1||item<1||item>65535||kind>1||count<1||count>500)throw new IOException("lootbox_rpc_arguments");return new Open(sequence,item,kind==1,count);
    }
    public static byte[] preview(int item,int personal,int tradeable,boolean selectedTradeable){return Wire.dynamic("860869075",Wire.bytes(out->{out.writeInt(item);out.writeBoolean(false);out.writeInt(personal);out.writeInt(tradeable);out.writeBoolean(selectedTradeable);}));}
    /** boxes = prizes of each opened box; rerolls = how often prizes can still be replaced. */
    public static byte[] result(int sequence,UUID receipt,List<List<ItemStack>> boxes,int rerolls){
        return Wire.dynamic("977073877",Wire.bytes(out->{
            out.writeInt(sequence);out.writeShort(44);out.writeBoolean(true);out.writeBoolean(false);out.writeLong(receipt.getMostSignificantBits());out.writeLong(receipt.getLeastSignificantBits());
            out.writeBoolean(false);out.writeInt(boxes.size());for(var box:boxes){out.writeInt(box.size());for(var reward:box)out.write(InventoryPackets.stack(reward));}
            out.writeInt(rerolls);
        }));
    }
    /** Replace the prizes of these boxes (positions in the answer to the opening). */
    public record Reroll(int sequence,UUID receipt,SortedSet<Integer> boxes){}
    public static Reroll reroll(byte[] body)throws IOException {
        if(body.length<6)return null;var in=Wire.input(body);int sequence=in.readInt(),type=in.readUnsignedShort();if(type!=85)return null;
        if(body.length<26)throw new IOException("lootbox_reroll_size");UUID receipt=new UUID(in.readLong(),in.readLong());int count=in.readInt();if(sequence<1||count<1||count>500||body.length!=26+4*count)throw new IOException("lootbox_reroll_size");
        var boxes=new TreeSet<Integer>();while(count-->0){int box=in.readInt();if(box<0||box>=500)throw new IOException("lootbox_reroll_box");boxes.add(box);}return new Reroll(sequence,receipt,boxes);
    }
    /** A new prize at the place of the old one. */
    public record Replaced(int box,int place,ItemStack item){}
    public static byte[] rerolled(int sequence,boolean done,List<Replaced> rows){
        return Wire.dynamic("977073877",Wire.bytes(out->{out.writeInt(sequence);out.writeShort(71);out.writeBoolean(done);out.writeInt(rows.size());for(var row:rows){out.writeInt(row.box());out.writeInt(row.place());out.write(InventoryPackets.stack(row.item()));}}));
    }
    public static byte[] denied(int sequence){return Wire.dynamic("977073877",Wire.bytes(out->{out.writeInt(sequence);out.writeShort(44);out.writeBoolean(false);out.writeBoolean(true);out.writeBoolean(true);out.writeInt(0);}));}
    private LootboxPackets(){}
}
