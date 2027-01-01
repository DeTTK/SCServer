package szserver.net;

import szserver.inventory.*;
import java.io.*;
import java.util.*;

/**
 * Packets of the lootable world objects, in kit layout. The Rust layouts are equal except for the attribute id
 * in {@link #objectStates} (kit 467, Rust 490).
 */
final class LootPackets {
    private LootPackets(){}
    /** 41 = trade, 42 = barter. */
    static final int WINDOW=43;
    /** Same width as the backpack grid, so slot = y * 8 + x holds for both. */
    static final int COLUMNS=8;
    // client -> server
    static final int INTERACT=1632,HOLD_END=100,SAFE_OPEN=1925,SAFE_SOUND=1517,SAFE_CANCEL=1591,DIG_STATUS=1425,DIG_DONE=1286,SEARCH_BODY=552;
    static final int MOVE=1231,QUICK=2009,SPLIT=102,SCREEN_CLOSED=1570,RUST_CLOSED=1857;
    // server -> client, kit class names
    static final String OPEN_LOOT="1488667802",OPEN_DEATH_LOOT="1112120730",OBJECT_ATTRIBUTES="16101276",OBJECT_BEHAVIOUR="450609877",OBJECT_EVENT="1649164517",
        OBJECT_KILL="303048901",OBJECT_ADD="1080895182",SAFES="378187292",DIG="73596547",PERSONAL_DROP="485737780";
    static final int STATE_ATTRIBUTE=467;
    static final int HIDDEN=0,DISCOVERED=1,MINED=2;
    static final int NO_LOOT=0,LOOT_AND_WAYPOINT=1;

    static UUID uuid(byte[] body)throws IOException{if(body==null||body.length!=16)throw new IOException("loot_uuid_body");var in=Wire.input(body);return new UUID(in.readLong(),in.readLong());}
    static void uuid(DataOutput out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static void instant(DataOutput out,long millis)throws IOException{out.writeLong(Math.floorDiv(millis,1000L));out.writeInt((int)Math.floorMod(millis,1000L)*1_000_000);}

    /** S2C 519 {bool unlocked; ?instant unlockTime; bool allowAfterUnlock; ?instant rewardExpiry;
     * i32 columns; i32 rows; text title; ?tabs; i32 window}. */
    static byte[] open(BarterTreePackets.Text title,int columns,int rows,int window){return open(title,columns,rows,window,0);}
    /** until = moment the contents disappear, 0 = never. */
    static byte[] open(BarterTreePackets.Text title,int columns,int rows,int window,long until){return Wire.dynamic(OPEN_LOOT,openBody(title,columns,rows,window,until));}
    /** The same window for the backpack of a dead player: with its owner's name the client knows which death marker belongs to it. */
    static byte[] openDeath(String owner,BarterTreePackets.Text title,int columns,int rows,int window,long until){
        return Wire.dynamic(OPEN_DEATH_LOOT,Wire.bytes(out->{BarterTreePackets.text(out,BarterTreePackets.Text.literal(owner));out.write(openBody(title,columns,rows,window,until));}));
    }
    static byte[] openBody(BarterTreePackets.Text title,int columns,int rows,int window,long until){
        return Wire.bytes(out->{out.writeBoolean(true);out.writeBoolean(true);out.writeBoolean(true);out.writeBoolean(until<=0);if(until>0)instant(out,until);
            out.writeInt(columns);out.writeInt(rows);BarterTreePackets.text(out,title);
            // The wire field is nullable, but the native inventory UI immediately dereferences its tab descriptor.
            out.writeBoolean(false);
            // The second label is also the visible heading of the loot panel.
            var blank=BarterTreePackets.Text.literal("");
            BarterTreePackets.text(out,blank);BarterTreePackets.text(out,title);BarterTreePackets.text(out,blank);
            out.writeBoolean(true); // no custom icon
            out.writeInt(window);});
    }
    record ObjectState(int handle,String state,long since){}
    /** S2C 1546: timestamped attribute "GOInstance_currentState". */
    static byte[] objectStates(int tick,List<ObjectState> states){return Wire.dynamic(OBJECT_ATTRIBUTES,objectStatesBody(tick,states));}
    static byte[] objectStatesBody(int tick,List<ObjectState> states){
        byte[] rows=Wire.bytes(out->{for(var s:states){
            byte[] one=Wire.bytes(o->{Wire.varint(o,1);o.writeShort(STATE_ATTRIBUTE);o.writeLong(s.since());o.writeBoolean(false);o.writeUTF(s.state());});
            out.writeInt(s.handle());Wire.varint(out,one.length);out.write(one);}});
        return Wire.bytes(out->{out.writeInt(tick);Wire.varint(out,states.size());Wire.varint(out,rows.length);out.write(rows);});
    }
    /** S2C 1843, behaviour "lootable": flag bit 0 = empty. */
    static byte[] lootableEmpty(int handle,boolean empty){return Wire.dynamic(OBJECT_BEHAVIOUR,lootableEmptyBody(handle,empty));}
    static byte[] lootableEmptyBody(int handle,boolean empty){return Wire.bytes(out->{out.writeInt(handle);Wire.varint(out,1);out.writeByte(empty?1:0);});}
    /** S2C 1438: object event ("chest_open", "chest_close"). */
    static byte[] event(int handle,String event){return Wire.dynamic(OBJECT_EVENT,eventBody(handle,event));}
    static byte[] eventBody(int handle,String event){return Wire.bytes(out->{Wire.varint(out,handle);out.writeUTF(event);out.writeFloat(1);});}
    /** S2C 1904: removes an object. Needed for herbs: PacketXFCGameObjectSetActive throws for ALWAYS_ACTIVE objects. */
    static byte[] kill(int handle){return Wire.dynamic(OBJECT_KILL,Wire.bytes(out->out.writeInt(handle)));}
    /** S2C 1860: puts an object back. The record must carry the network handle (LootMapIndex.wire). */
    static byte[] add(int world,List<byte[]> frames){return Wire.dynamic(OBJECT_ADD,addBody(world,frames));}
    static byte[] addBody(int world,List<byte[]> frames){
        return Wire.bytes(out->{out.writeInt(world);out.writeBoolean(false);out.writeInt(frames.size());for(byte[] b:frames){Wire.varint(out,b.length);out.write(b);}});
    }
    /** One row of the client's safe list. */
    record Safe(UUID id,boolean available,float x,float y,float z,long openedAt,int emission,long wipeSeconds){}
    /** S2C 670 {i32 n; n * {UUID; i32 state; 3 f32 position; instant opened; i32 emission; duration wipe}; bool clearFirst}. */
    static byte[] safes(List<Safe> rows,boolean clear){return Wire.dynamic(SAFES,safesBody(rows,clear));}
    static byte[] safesBody(List<Safe> rows,boolean clear){
        return Wire.bytes(out->{out.writeInt(rows.size());for(var r:rows){uuid(out,r.id());out.writeInt(r.available()?1:0);out.writeFloat(r.x());out.writeFloat(r.y());out.writeFloat(r.z());
            instant(out,r.openedAt());out.writeInt(r.emission());out.writeLong(r.wipeSeconds());out.writeInt(0);}out.writeBoolean(clear);});
    }
    /** S2C 1929: dig spot state. */
    static byte[] dig(UUID id,int status){return Wire.dynamic(DIG,digBody(id,status));}
    static byte[] digBody(UUID id,int status){return Wire.bytes(out->{uuid(out,id);out.writeInt(status);});}
    /** S2C 1366: reward chest; the waypoint counts down to {@code until}. */
    static byte[] personalDrop(UUID id,int status,long from,long until){return Wire.dynamic(PERSONAL_DROP,personalDropBody(id,status,from,until));}
    static byte[] personalDropBody(UUID id,int status,long from,long until){
        return Wire.bytes(out->{uuid(out,id);out.writeInt(status);instant(out,from);out.writeBoolean(until<=0);if(until>0)instant(out,until);});
    }

    /** count 0 = everything. */
    record Move(int seq,Inventory.Address from,Inventory.Address to,int count,boolean split){}
    /** 1231 {i16 owner; i16 seq; src; dst}, 2009 {owner; seq; src; i8 target; i16 n; n * dst; i32 count}, 102 {i32 count; owner; seq; src; dst}. */
    static Move move(int id,byte[] body)throws IOException{
        if(id==SPLIT){var in=Wire.input(body);int count=in.readInt();in.readShort();int seq=in.readShort();var from=address(in);var to=address(in);
            if(in.available()!=0||count<=0)throw new IOException("loot_split_layout");return new Move(seq,from,to,count,true);}
        var m=VendorCart.parse(id,body);
        return new Move(m.seq(),m.src(),m.dests().isEmpty()?new Inventory.Address(m.targetAggregate(),0,0):m.dests().get(0),Math.max(0,m.count()),false);
    }
    private static Inventory.Address address(DataInputStream in)throws IOException{return new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());}
}
