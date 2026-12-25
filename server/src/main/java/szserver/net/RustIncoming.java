package szserver.net;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client packets: Rust client layout -> kit layout. The same array = unchanged, null = drop the packet.
 * Fields without a kit counterpart are read from the original body by reloadItem, storageRequest, shotTarget and pinnedAchievements.
 */
public final class RustIncoming {
    private RustIncoming(){}
    /** By packet name, details as "name:detail". */
    public static final Map<String,AtomicLong> converted=new ConcurrentHashMap<>(),dropped=new ConcurrentHashMap<>(),details=new ConcurrentHashMap<>();
    private static void count(Map<String,AtomicLong> map,String key){if(map.size()<256||map.containsKey(key))map.computeIfAbsent(key,k->new AtomicLong()).incrementAndGet();}

    private static final class Bad extends RuntimeException{Bad(String why){super(why,null,false,false);}}

    public static byte[] convert(String name,byte[] body){
        if(name==null||body==null)return null;
        byte[] out;
        try{
            out=switch(name){
                case "PacketCFMovementUpdate" -> movement(body);
                case "PacketCFMovementUpdateDebug" -> movementDebug(body);
                case "PacketCFAcceptContract" -> body.length>=22?Arrays.copyOf(body,20):bad("size");                                 // UUID, i32, UTF purchase token
                case "PacketCFReloadRequest" -> body.length==21?Arrays.copyOfRange(body,16,21):bad("size");          // UUID, i32, bool
                case "PacketCFSetActiveQuest" -> activeQuest(body);                                                 // i32, bool
                case "PacketCFDeleteItemRequest" -> deleteItem(body);                                               // 8 bytes, UTF
                case "PacketCFOpenPersonalStorageRequest" -> body.length==8?Arrays.copyOf(body,4):bad("size");      // page, request number
                case "PacketCFMovementSyncAck" -> body.length==8?Arrays.copyOf(body,4):bad("size");                 // tick, f32 distance
                case "PacketCFBackpackAttachRequest" -> backpackAttach(body);
                case "PacketCFUpdateDisplayedProfile" -> pins(body,BAR_STATS);
                case "PacketCFSetOwnAttributeValue" -> attribute(body);
                default -> body;
            };
        }catch(Bad|BufferUnderflowException|IndexOutOfBoundsException|IllegalArgumentException|NegativeArraySizeException error){
            count(details,name+":"+(error instanceof Bad?error.getMessage():"truncated"));out=null;
        }
        if(out==null)count(dropped,name);else if(out!=body)count(converted,name);
        return out;
    }
    private static byte[] bad(String why){throw new Bad(why);}

    // movement

    private static byte[] movement(byte[] body){ByteArrayOutputStream out=new ByteArrayOutputStream(body.length+8);movement(ByteBuffer.wrap(body),body,out);return result(body,out);}
    private static byte[] result(byte[] body,ByteArrayOutputStream out){byte[] made=out.toByteArray();return Arrays.equals(made,body)?body:made;}

    /** {i32 size, state, movement update}. The Rust state has one more bool, 86 bytes after its two counted lists. */
    private static byte[] movementDebug(byte[] body){
        ByteBuffer in=ByteBuffer.wrap(body);int size=in.getInt();if(size<0||size>in.remaining())bad("snapshot_size");
        ByteArrayOutputStream out=new ByteArrayOutputStream(body.length);
        if(size==0)out.write(new byte[4],0,4);
        else{
            int at=4+207;
            for(int width:new int[]{8,4}){int n=in.getInt(at);if(n<0||n>4096)bad("snapshot_list");at+=4+n*width;}
            at+=86;if(at>=4+size)bad("snapshot_short");
            i32(out,size-1);out.write(body,4,at-4);out.write(body,at+1,4+size-at-1);
        }
        in.position(4+size);movement(in,body,out);return result(body,out);
    }

    private static void movement(ByteBuffer in,byte[] raw,ByteArrayOutputStream out){
        int presence=in.get()&255;if((presence&~7)!=0)bad("presence");out.write(presence);
        if((presence&1)!=0){
            copy(in,raw,out,16);                                       // f32 direction, i32 mode, 8 booleans
            int n=in.getInt();if(n<0||n>64)bad("events");
            ByteArrayOutputStream events=new ByteArrayOutputStream();int kept=0;
            for(int i=0;i<n;i++)if(event(in,raw,events))kept++;
            i32(out,kept);out.writeBytes(events.toByteArray());
        }
        if((presence&2)!=0)copy(in,raw,out,24);
        if((presence&4)!=0)copy(in,raw,out,8);
        copy(in,raw,out,16);                                           // tick, acknowledged tick, i32, f32
        int size=varint(in);if(size<0||size!=in.remaining())bad("actions_size");
        byte[] actions=actions(in,raw);varint(out,actions.length);out.writeBytes(actions);
    }
    /** Named movement events. false = left out, because ClientPackets.input would reject the whole packet. */
    private static boolean event(ByteBuffer in,byte[] raw,ByteArrayOutputStream out){
        int start=in.position();String name=utf(in);
        switch(name){
            case "magnet-stop" -> {}
            case "spawn-barrier-stop" -> skip(in,4);
            case "sit_destruct","zipline","zipline_destruct" -> skip(in,16);
            case "magnet-start" -> {                                   // added leading UUID
                out.write(raw,start,in.position()-start);skip(in,16);copy(in,raw,out,40);return true;
            }
            case "sit" -> {skip(in,28);utf(in);skip(in,21);count(details,"PacketCFMovementUpdate:event_sit");return false;}
            case "spawn-barrier-start" -> {
                skip(in,8+13);int points=in.getInt();if(points<0||points>4096)bad("barrier_points");skip(in,points*8+4);
                count(details,"PacketCFMovementUpdate:event_spawn-barrier-start");return false;
            }
            default -> bad("event_name");
        }
        out.write(raw,start,in.position()-start);return true;
    }
    /**
     * Input actions. Differences to the kit: 8 (view settings) has {f32, f32, varint width, varint height} after {f32, u8};
     * 14 (visible entities) is new.
     */
    private static byte[] actions(ByteBuffer in,byte[] raw){
        ByteArrayOutputStream out=new ByteArrayOutputStream(in.remaining());
        while(in.hasRemaining()){
            int start=in.position(),op=in.get()&255;
            try{
                if((op&128)!=0){}
                else if((op&64)!=0)skip(in,1);
                else switch(op){
                    case 0,1,2,3 -> {skip(in,1);varint(in);varint(in);}
                    case 5 -> skip(in,1);
                    case 6 -> {skip(in,1);skip(in,in.getShort()&65535);}
                    case 7,31 -> {}
                    case 8 -> {out.write(raw,start,6);skip(in,13);varint(in);varint(in);count(details,"PacketCFMovementUpdate:action_8_shortened");continue;}
                    case 9,10,12 -> skip(in,8);
                    case 11 -> skip(in,4);
                    case 13 -> {int flags=in.get()&255;varint(in);skip(in,flags>>>4);}
                    case 14 -> {varint(in);skip(in,19);count(details,"PacketCFMovementUpdate:action_14_removed");continue;}
                    default -> bad("opcode");
                }
            }catch(Bad|BufferUnderflowException|IllegalArgumentException error){
                // The rest of the list cannot be split; position, view and earlier actions stay valid.
                count(details,"PacketCFMovementUpdate:action_"+op+"_unreadable");in.position(in.limit());break;
            }
            out.write(raw,start,in.position()-start);
        }
        return out.toByteArray();
    }

    // small packets

    /** {i32 quest, bool tracked} -> {i32 quest or -1}. */
    private static byte[] activeQuest(byte[] b){
        if(b.length!=5)bad("size");
        return b[4]!=0?Arrays.copyOf(b,4):new byte[]{-1,-1,-1,-1};
    }
    private static byte[] deleteItem(byte[] b){
        ByteBuffer in=ByteBuffer.wrap(b);skip(in,8);if(!in.hasRemaining())return b;
        utf(in);if(in.hasRemaining())bad("trailing");return Arrays.copyOf(b,8);
    }
    /** {i16 owner, i16 sequence, nullable address, nullable address, i32 slot}; Rust adds i16 n, n addresses. */
    private static byte[] backpackAttach(byte[] b){
        ByteBuffer in=ByteBuffer.wrap(b);skip(in,4);
        for(int i=0;i<2;i++){int present=in.get();if(present<0||present>1)bad("presence");if(present==1)skip(in,4);}
        skip(in,4);if(!in.hasRemaining())return b;
        int end=in.position(),n=in.getShort()&65535;if(in.remaining()!=n*4)bad("sources");
        if(n>0)count(details,"PacketCFBackpackAttachRequest:extra_sources");
        return Arrays.copyOf(b,end);
    }
    static final int BAR_STATS=0,BAR_ACHIEVEMENTS=1;
    /** {i32 n, n * {i32 type, i32 k, k * UTF, i32 m, m * {i32 size, bytes}}} -> {i32 k, k * UTF} of the first bar of the type. */
    private static byte[] pins(byte[] b,int type){
        ByteBuffer in=ByteBuffer.wrap(b);ByteArrayOutputStream out=new ByteArrayOutputStream();int found=0;
        int bars=in.getInt();if(bars<0||bars>64)bad("bars");
        for(int i=0;i<bars;i++){
            int kind=in.getInt(),names=in.getInt();if(names<0||names>256)bad("names");int from=in.position();
            for(int k=0;k<names;k++)utf(in);
            if(kind==type&&found==0&&names>0){int keep=Math.min(names,4);ByteBuffer again=ByteBuffer.wrap(b);again.position(from);for(int k=0;k<keep;k++)utf(again);found=keep;out.write(b,from,again.position()-from);}
            int stacks=in.getInt();if(stacks<0||stacks>256)bad("stacks");
            for(int k=0;k<stacks;k++){int size=in.getInt();if(size<0)bad("stack_size");skip(in,size);}
        }
        if(in.hasRemaining())bad("trailing");
        ByteArrayOutputStream whole=new ByteArrayOutputStream();i32(whole,found);whole.writeBytes(out.toByteArray());return whole.toByteArray();
    }
    /** {i16 attribute id, i32 size, bytes}. Attributes unknown to the kit are dropped. */
    private static byte[] attribute(byte[] b){
        ByteBuffer in=ByteBuffer.wrap(b);int rust=in.getShort()&65535,size=in.getInt();if(size<0||size!=in.remaining())bad("size");
        int kit=kitAttribute(rust);if(kit<0){count(details,"PacketCFSetOwnAttributeValue:rust_only_"+rust);return null;}
        if(kit==rust)return b;byte[] out=b.clone();out[0]=(byte)(kit>>8);out[1]=(byte)kit;return out;
    }
    /** Rust id ranges {first, last, Rust minus kit}. */
    private static final int[][] ATTRIBUTES={{1,79,0},{81,128,1},{130,157,1},{159,160,2},{161,167,1},{171,209,4},{211,240,5},{242,267,6},{268,280,5},{283,306,7},{309,310,9},{314,317,12},{405,405,18},{490,491,23}};
    /** Kit attribute id, or -1. */
    public static int kitAttribute(int rust){for(int[] r:ATTRIBUTES)if(rust>=r[0]&&rust<=r[1])return rust-r[2];return -1;}

    // fields that only the Rust layout has; pass the original body

    /** PacketCFReloadRequest: weapon UUID, needed in PacketFCReloadStart (1582). null when malformed. */
    public static UUID reloadItem(byte[] rustBody){if(rustBody==null||rustBody.length!=21)return null;ByteBuffer b=ByteBuffer.wrap(rustBody);return new UUID(b.getLong(),b.getLong());}
    /** PacketCFOpenPersonalStorageRequest: request number, returned in the reply. -1 when absent. */
    public static int storageRequest(byte[] rustBody){return rustBody==null||rustBody.length!=8?-1:ByteBuffer.wrap(rustBody).getInt(4);}
    /** PacketCFUpdateDisplayedProfile -> body of kit packet 1676 (pinned achievements). null when malformed. */
    public static byte[] pinnedAchievements(byte[] rustBody){
        try{return rustBody==null?null:pins(rustBody,BAR_ACHIEVEMENTS);}catch(Bad|BufferUnderflowException|IllegalArgumentException error){return null;}
    }
    /** First entity hit by a shot. kind: 0 player, 1 mutant, 2 and 3 no details, 4 game object, 5 NPC. */
    public record ShotTarget(int entity,int kind,String part){}
    /** PacketCFShootRequest: null when no entity was hit. part = body part, mutants only. */
    public static ShotTarget shotTarget(byte[] body){
        try{
            if(body==null||body.length<84)return null;
            ByteBuffer in=ByteBuffer.wrap(body);in.position(63);int hits=in.get()&255,marks=in.getShort()&65535;if(hits==0)return null;
            skip(in,marks*20);int entity=in.getInt(),kind=in.get()&255;if(kind>5)return null;
            String part="";if(kind==1){skip(in,1);part=utf(in);}
            return new ShotTarget(entity,kind,part);
        }catch(Bad|BufferUnderflowException|IllegalArgumentException error){return null;}
    }

    private static void skip(ByteBuffer in,int n){if(n<0||n>in.remaining())bad("truncated");in.position(in.position()+n);}
    private static void copy(ByteBuffer in,byte[] raw,ByteArrayOutputStream out,int n){int from=in.position();skip(in,n);out.write(raw,from,n);}
    private static String utf(ByteBuffer in){int n=in.getShort()&65535;if(n>in.remaining())bad("truncated");byte[] b=new byte[n];in.get(b);return new String(b,StandardCharsets.UTF_8);}
    private static int varint(ByteBuffer in){int value=0;for(int shift=0;shift<35;shift+=7){int b=in.get();value|=(b&127)<<shift;if((b&128)==0)return value;}throw new Bad("varint");}
    private static void varint(ByteArrayOutputStream out,int value){while((value&~127)!=0){out.write(value&127|128);value>>>=7;}out.write(value);}
    private static void i32(ByteArrayOutputStream out,int v){out.write(v>>>24);out.write(v>>>16);out.write(v>>>8);out.write(v);}
}
