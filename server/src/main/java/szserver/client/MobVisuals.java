package szserver.client;

import szserver.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Mutants. Models, animations and sounds are in the client (stalkermobs/configs/base_<mob>.smm). The server registers the mob
 * configs once (449019112), spawns the entity (1510484702) and sends behaviour state (1508116573) and sounds (639098155).
 */
public final class MobVisuals {
    /** One animation: index into the _animations map of the .smm file and its length there. */
    public record Animation(int index,int ticks){public long nanos(){return ticks*50_000_000L;}}
    /** idles = what a calm mutant does now and then: looks around, sniffs, eats. */
    public record Species(int index,String key,int type,String config,String name,List<Animation> attacks,List<Animation> idles,String sounds){}
    private static List<Animation> animations(int... indexAndTicks){var out=new ArrayList<Animation>();for(int i=0;i<indexAndTicks.length;i+=2)out.add(new Animation(indexAndTicks[i],indexAndTicks[i+1]));return List.copyOf(out);}
    private static final List<Species> SPECIES=List.of(
        new Species(0,"dog",32,"local_dog","Шавка",animations(1,20,29,36,30,20,31,32),animations(55,50,38,82,37,74),"stalkermobs:dog"),
        new Species(1,"boar",34,"local_boar","Кабан",animations(0,40),animations(38,83,35,208,23,83,15,100),"stalkermobs:boar"),
        new Species(2,"flesh",36,"local_flesh","Хрюша",animations(0,35,2,80),animations(31,124,22,57,12,124,10,124),"stalkermobs:flesh"),
        new Species(3,"snork",44,"local_snork","Шнырь",animations(1,31,2,31),List.of(),"stalkermobs:snork"),
        new Species(4,"krovosos",46,"local_krovosos","Упырь",animations(0,46,1,46),animations(31,165,41,181,39,49),"stalkermobs:krovosos"),
        new Species(5,"tushkan",50,"local_tushkan","Крыса",animations(1,28),List.of(),"stalkermobs:tushkan"));
    /** Id = PREFIX, species in bits 16-23, look in bits 24-31. */
    private static final long PREFIX=0x6d6f622d00004000L,MASK=~(0xffffL<<16);
    /** Material files of the game (stalkermobs/models/<mob>/<look>.mcmtl); "" = the plain one. The farther north, the more mutated (handbook of the game). */
    private static final List<String> LOOKS=List.of("","tier1","tier2","tier3","tier4","limansk","bolotny_snork","bolotny_tushkan","frost");
    public static String look(String species,String place){
        String at=place==null?"":place;
        return switch(species){
            case "snork"->at.equals("bolota")||at.equals("nbolota")?"bolotny_snork":"";
            case "tushkan"->at.equals("bolota")||at.equals("nbolota")?"bolotny_tushkan":at.equals("limansk")?at:"";
            case "dog"->at.equals("limansk")?at:at.equals("zaton")?"tier4":"tier"+szserver.net.WorldLoot.tier(place);
            default->at.equals("limansk")?at:"tier"+szserver.net.WorldLoot.tier(place);
        };
    }
    public static String look(String id){int look=(int)((UUID.fromString(id).getMostSignificantBits()>>>24)&255);return look<LOOKS.size()?LOOKS.get(look):"";}
    /** Body of 449019112: i32 length + zstd(i32 count + configs). */
    private static final byte[] CONFIGS=Base64.getDecoder().decode(
        "AAAA7Si1L/1gJgIdBwDUBgAAAAYACWxvY2FsX2RvZwADZG9nP4AAPwA+mZmaQcA/+ZmaP9ZmyZmaCmJvYXIABKBA4AA/3MzNP9MzC2ZsZXNoAAWQP/zMzdk/0Atzbm9yawAFsP4Oa3Jvdm9zb3MACMANdHVzaGthbgAHgPY1IMCCMRnxBqSSggyJQIQZyM6QM1osuRs7VFgQAMzroIT2EHbvBeDZGXJEixVhP25BTLC1cWCDAUi1e9C2JcIFaGGGxjEcAbiAHoFGup2vl2FLAwrEVQTgi8hYxgBlhmrLW5aPkDU6gWKNk8JOkBmAgRO8CQ==");
    /** Move types and behaviours. */
    public static final int STAND=0,WALK=1,RUN=3,CUSTOM=2,THREATEN=5,MOVE=10,IDLE=11;
    public static final int CORPSE_TYPE=29;

    public static Species find(String key){for(var s:SPECIES)if(s.key().equals(key))return s;return null;}
    public static String keys(){return String.join(", ",SPECIES.stream().map(Species::key).toList());}
    public static UUID identity(String key,String look){Species s=find(key);if(s==null)throw new IllegalArgumentException("mob_species_unknown: "+key);return new UUID(PREFIX|((long)s.index()<<16)|((long)Math.max(0,LOOKS.indexOf(look))<<24),UUID.randomUUID().getLeastSignificantBits());}
    public static Species species(String id){
        try{long msb=UUID.fromString(id).getMostSignificantBits();if((msb&MASK)!=PREFIX)return null;int index=(int)((msb>>>16)&255);return index<SPECIES.size()?SPECIES.get(index):null;}
        catch(IllegalArgumentException e){return null;}
    }
    public static String displayName(String id){Species s=species(id);return s==null?"Мутант":s.name();}

    public static byte[] configs(){return Wire.dynamic("449019112",CONFIGS.clone());}

    /** Same envelope as NpcVisuals; payload = attribute map (empty), skin, config name, NBT compound. */
    public static byte[] spawn(int entity,double[] position,float yaw,float pitch,Species s,String look){
        byte[] data=bytes(out->{out.writeInt(0);out.writeUTF(look);out.writeUTF(s.config());out.write(EMPTY_COMPOUND);});
        return Wire.dynamic("1510484702",bytes(out->{out.writeByte(s.type());out.writeByte(angle(yaw)^26);out.writeInt(coord(position[1])-(int)2315843772L);out.writeInt((coord(position[2])+716018694)^0xc7a787d8);out.writeInt(Integer.rotateRight(coord(position[0]),15)-1385050365);out.writeInt(entity-1630978953);out.writeByte(ror(angle(pitch),3)+211);varint(out,data.length);out.write(data);out.write(new byte[2]);}));
    }
    /** IDLE (STAND) or MOVE (WALK / RUN). */
    public static byte[] locomotion(int entity,int moveType){return behaviour(entity,moveType,moveType==STAND?IDLE:MOVE,EMPTY_COMPOUND);}
    /** Bloodsucker only: 1 = out of sight, 0 = seen. */
    public static byte[] cloak(int tick,int entity,boolean hidden){return szserver.net.GamePackets.attributes(tick,entity,Map.of(19,bytes(out->out.writeDouble(hidden?1:0))));}
    /** One custom animation: "0" = index, "y" = speed. */
    public static byte[] custom(int entity,int animation,int speed){
        return behaviour(entity,STAND,CUSTOM,compound(Map.of("0",(byte)animation,"y",(byte)speed)));
    }
    public static byte[] behaviour(int entity,int moveType,int behaviour,byte[] rawCompound){
        byte[] frame=zstdRaw(rawCompound);
        return Wire.dynamic("1508116573",bytes(out->{out.writeInt(entity);out.writeInt(moveType);out.writeInt(0);out.writeInt(frame.length);out.write(frame);out.writeInt(behaviour);}));
    }
    /** Positional sound, e.g. stalkermobs:dog.attack. */
    public static byte[] sound(int entity,String sound,double[] position,float volume,float pitch){
        return Wire.dynamic("639098155",bytes(out->{out.writeInt(entity);out.writeUTF(sound);out.writeInt((int)Math.round(position[0]*8));out.writeInt((int)Math.round(position[1]*8));out.writeInt((int)Math.round(position[2]*8));out.writeFloat(volume);out.writeFloat(pitch);}));
    }

    // encoding
    private static final byte[] EMPTY_COMPOUND={10,0,0,0};
    /** Root compound of byte tags with an empty name. */
    static byte[] compound(Map<String,Byte> values){
        return bytes(out->{out.writeByte(10);out.writeShort(0);for(var e:new TreeMap<>(values).entrySet()){out.writeByte(1);out.writeUTF(e.getKey());out.writeByte(e.getValue());}out.writeByte(0);});
    }
    /** Single-segment zstd frame with one raw block. */
    static byte[] zstdRaw(byte[] content){
        if(content.length>255)throw new IllegalArgumentException("mob_nbt_too_large");
        int header=(content.length<<3)|1;
        return bytes(out->{out.write(new byte[]{0x28,(byte)0xb5,0x2f,(byte)0xfd,0x20,(byte)content.length,(byte)header,(byte)(header>>>8),(byte)(header>>>16)});out.write(content);});
    }
    interface Writer{void write(DataOutputStream out)throws IOException;}
    static byte[] bytes(Writer writer){try{var buffer=new ByteArrayOutputStream();var out=new DataOutputStream(buffer);writer.write(out);out.flush();return buffer.toByteArray();}catch(IOException e){throw new UncheckedIOException(e);}}
    private static void varint(DataOutput out,int value)throws IOException{Wire.varint(out,value);}
    private static int coord(double v){return (int)Math.ceil(v*32);}
    private static int angle(float v){return (int)(v*256d/360)&255;}
    private static int ror(int v,int bits){return ((v>>>bits)|(v<<(8-bits)))&255;}
    private MobVisuals(){}
}
