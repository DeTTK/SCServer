package szserver.net;

import szserver.inventory.*;
import java.io.*;
import java.util.*;

/**
 * Sell cart of the trade window ({@link Traders#WINDOW}); also the item slots of a barter ({@link Traders#BARTER_WINDOW}).
 *
 * <p>Window 41: aggregate 0 is the backpack (window (0,c,s) = backpack (1,c,s)), 1 the sell cart (8 x 20, slot = y * 8 + x),
 * 2 the read-only list of what the trader buys. The client predicts moves (C2S 1231 / 2009, owner 41) and waits only for
 * the ack. After C2S 557 (sell all) or when the window closes it clears its cart.
 *
 * <p>The cart only references backpack cells. Items stay in the saved backpack until 557, so nothing is lost on a crash.
 */
final class VendorCart {
    static final int MOVE=1231,QUICK=2009,SPLIT=102,BOLT=1627,SPLIT_BOLT=2040,EMPTIED=1248,SCREEN_CLOSED=1570;
    static final int CART_SLOTS=8*20;

    record Ref(Inventory.Address from,int id,int count,ItemStack original){
        Ref(Inventory.Address from,ItemStack item,int count){this(from,item.id(),count,item);}
        boolean matches(ItemStack item){return item!=null && item==original && count>0 && item.count()>=count;}
    }
    record Move(int id,int seq,Inventory.Address src,int targetAggregate,List<Inventory.Address> dests,int count){}

    final TreeMap<Inventory.Address,Ref> cells=new TreeMap<>(Comparator.comparingInt(Inventory.Address::container).thenComparingInt(Inventory.Address::slot));
    /** The slots of a barter are one container each. */
    private final boolean barter;
    VendorCart(boolean barter){this.barter=barter;}

    boolean isEmpty(){return cells.isEmpty();}
    void clear(){cells.clear();}

    /** Owner of an inventory request, or null for other packets. */
    static Integer owner(int id,byte[] body){
        if(body==null)return null;
        if((id==MOVE||id==QUICK)&&body.length>=2)return (int)(short)(((body[0]&0xFF)<<8)|(body[1]&0xFF));
        if(id==SPLIT&&body.length>=6)return (int)(short)(((body[4]&0xFF)<<8)|(body[5]&0xFF));
        if((id==BOLT||id==SPLIT_BOLT)&&body.length>=4){int at=body.length-4;return (int)(short)(((body[at]&0xFF)<<8)|(body[at+1]&0xFF));}
        return null;
    }
    /** Sequence of an inventory request, -1 when unknown. */
    static int sequence(int id,byte[] body){
        if((id==MOVE||id==QUICK)&&body.length>=4)return (short)(((body[2]&0xFF)<<8)|(body[3]&0xFF));
        if(id==SPLIT&&body.length>=8)return (short)(((body[6]&0xFF)<<8)|(body[7]&0xFF));
        if((id==BOLT||id==SPLIT_BOLT)&&body.length>=4){int at=body.length-2;return (short)(((body[at]&0xFF)<<8)|(body[at+1]&0xFF));}
        return -1;
    }
    /** 1231 {i16 owner; i16 seq; src; dst}, 2009 {i16 owner; i16 seq; src; i8 targetAgg; i16 n; n * addr; i32 count}. */
    static Move parse(int id,byte[] body)throws IOException{
        DataInputStream in=Wire.input(body);in.readShort();int seq=in.readShort();Inventory.Address src=address(in);
        if(id==MOVE){Inventory.Address dst=address(in);if(in.available()!=0)throw new IOException("vendor_move_layout");return new Move(id,seq,src,dst.aggregate(),List.of(dst),0);}
        if(id!=QUICK)throw new IOException("vendor_move_kind");
        int target=in.readUnsignedByte(),n=in.readUnsignedShort();if(n>CART_SLOTS)throw new IOException("vendor_move_dests");
        var dests=new ArrayList<Inventory.Address>();for(int i=0;i<n;i++)dests.add(address(in));int count=in.readInt();
        if(in.available()!=0)throw new IOException("vendor_quick_layout");
        return new Move(id,seq,src,target,dests,count);
    }
    private static Inventory.Address address(DataInputStream in)throws IOException{return new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());}
    static Inventory.Address backpack(Inventory.Address window){return new Inventory.Address(1,window.container(),window.slot());}

    /** Units of a backpack cell already in the cart. */
    int referenced(Inventory.Address from){int n=0;for(Ref r:cells.values())if(r.from().equals(from))n+=r.count();return n;}

    /** Backpack without the units in the cart. */
    List<Map.Entry<Inventory.Address,ItemStack>> backpackView(Inventory inventory){
        var out=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();
        for(var e:inventory.items().entrySet()){
            if(e.getKey().aggregate()!=1)continue;int left=e.getValue().count()-referenced(e.getKey());
            if(left>0)out.add(Map.entry(e.getKey(),left==e.getValue().count()?e.getValue():e.getValue().count(left)));
        }
        return out;
    }
    /** Cart cells as owner 41, aggregate 1. */
    List<Map.Entry<Inventory.Address,ItemStack>> cartView(Inventory inventory){
        var out=new ArrayList<Map.Entry<Inventory.Address,ItemStack>>();
        for(var e:cells.entrySet()){ItemStack stack=inventory.at(e.getValue().from());if(!e.getValue().matches(stack))continue;
            out.add(Map.entry(e.getKey(),stack.count(Math.min(stack.count(),e.getValue().count()))));}
        return out;
    }
    /** Backpack and cart snapshots, sent after a rejected move. */
    byte[] resync(Inventory inventory,int window){
        return Wire.concat(InventoryPackets.snapshot(0,1,backpackView(inventory)),InventoryPackets.snapshot(window,1,cartView(inventory)));
    }
    boolean slot(Inventory.Address a){return a.aggregate()==1&&(barter?a.slot()==0:a.container()==0&&a.slot()<CART_SLOTS);}
}
