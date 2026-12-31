package szserver.client;

import com.google.gson.*;
import szserver.net.*;
import szserver.world.World;
import java.io.*;import java.nio.*;import java.nio.file.*;import java.security.*;import java.util.*;

/** Original HumanMale profiles, exported off-line. No native loading or disk work on a gameplay tick. */
public final class NpcVisuals {
    public record Profile(int index,String key,String skin,String animations,int type,int uuidOffset,byte[] data) {
        public Profile {data=data.clone();if(index<0||index>255||type!=24||uuidOffset<4||uuidOffset>data.length-16||data.length>8192)throw new IllegalArgumentException("npc_profile_bounds");}
        @Override public byte[] data(){return data.clone();}
        public byte[] forIdentity(UUID id){byte[] bytes=data();ByteBuffer.wrap(bytes).putLong(uuidOffset,id.getMostSignificantBits()).putLong(uuidOffset+8,id.getLeastSignificantBits());return bytes;}
    }
    private static final long PREFIX=0x6e70632d00004000L,MASK=~(255L<<16);
    private static volatile List<Profile> profiles;
    private static byte[] fists;
    public static synchronized void prepare(Path runtime)throws Exception {
        if(profiles!=null)return;
        JsonObject json;try(var in=NpcVisuals.class.getResourceAsStream("npc-visual-profiles.json")){if(in==null)throw new IOException("npc_profiles_missing");byte[] raw=in.readNBytes(65537);if(raw.length>65536)throw new IOException("npc_profiles_limit");json=JsonParser.parseString(new String(raw,java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();}
        if(json.get("version").getAsInt()!=1||!json.get("nativeProfileClass").getAsString().equals("936207013"))throw new IOException("npc_profiles_version");
        String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(RuntimeFiles.read(runtime.resolve("classes/936207013.class"))));if(!sha.equals(json.get("nativeProfileSha256").getAsString()))throw new IOException("npc_profiles_runtime_changed");
        var result=new ArrayList<Profile>();for(var value:json.getAsJsonArray("profiles")){var r=value.getAsJsonObject();var p=new Profile(r.get("index").getAsInt(),r.get("key").getAsString(),r.get("skin").getAsString(),r.get("animations").getAsString(),r.get("type").getAsInt(),r.get("uuidOffset").getAsInt(),Base64.getDecoder().decode(r.get("data").getAsString()));if(p.index()!=result.size())throw new IOException("npc_profile_order");result.add(p);}
        if(result.size()!=10)throw new IOException("npc_profile_count");fists=Base64.getDecoder().decode(json.get("nativeFists").getAsString());if(fists.length<8||fists.length>64||ByteBuffer.wrap(fists).getInt()!=21059)throw new IOException("npc_fists_appearance");profiles=List.copyOf(result);
    }
    public static List<Profile> profiles(){var value=profiles;if(value==null)throw new IllegalStateException("npc_profiles_not_prepared");return value;}
    /** Publish a worker-prepared profile; no native decoding on a gameplay owner. */
    public static synchronized void install(Profile profile){var next=new ArrayList<>(profiles());next.removeIf(p->p.index()==profile.index());if(next.stream().anyMatch(p->p.key().equals(profile.key())))throw new IllegalArgumentException("npc_profile_duplicate_key");next.add(profile);next.sort(Comparator.comparingInt(Profile::index));profiles=List.copyOf(next);}
    public static UUID identity(String key){Profile p=profiles().stream().filter(v->v.key().equals(key)).findFirst().orElseThrow(()->new IllegalArgumentException("npc_preset_unknown: "+key));UUID random=UUID.randomUUID();return new UUID(PREFIX|((long)p.index()<<16),random.getLeastSignificantBits());}
    public static boolean managed(String id){try{return (UUID.fromString(id).getMostSignificantBits()&MASK)==PREFIX;}catch(IllegalArgumentException e){return false;}}
    public static Profile profile(String id){
        UUID uuid=UUID.fromString(id);if(ZombieHorde.owns(id))return profiles().get(1+Math.floorMod(uuid.hashCode(),6));
        if(!managed(id))return null;int index=(int)((uuid.getMostSignificantBits()>>>16)&255);return profiles().stream().filter(p->p.index()==index).findFirst().orElseThrow(()->new IllegalArgumentException("npc_identity_profile"));
    }
    public static byte[] spawn(int entity,String name,double[] position,float yaw,float pitch,World.View actor){
        return spawn(entity,name,position,yaw,pitch,actor,0);
    }
    public static byte[] spawn(int entity,String name,double[] position,float yaw,float pitch,World.View actor,int tick){return spawn(entity,name,position,yaw,pitch,actor,tick,null,null);}
    /** role = role name (none, trader, ...), alliance = alliance id. Null keeps the values of the template. */
    public static byte[] spawn(int entity,String name,double[] position,float yaw,float pitch,World.View actor,int tick,String role,String alliance){return spawn(entity,name,position,yaw,pitch,actor,tick,role,alliance,alliance);}
    /** faction: the dialog shows the text cnps.faction.<faction>.name. */
    public static byte[] spawn(int entity,String name,double[] position,float yaw,float pitch,World.View actor,int tick,String role,String alliance,String faction){return spawn(entity,name,position,yaw,pitch,actor,tick,role,alliance,faction,null);}
    /** face = head from NpcFaces, null = the one of the template. */
    public static byte[] spawn(int entity,String name,double[] position,float yaw,float pitch,World.View actor,int tick,String role,String alliance,String faction,String face){
        Profile p=profile(actor.id());if(p==null)return GamePackets.spawn(entity,name,position,yaw,pitch);
        byte[] spawn=Wire.dynamic("1510484702",Wire.bytes(out->{byte[] named=withName(withFace(p.forIdentity(UUID.fromString(actor.id())),p.uuidOffset(),p.skin(),face),name);byte[] data=withRole(named,p.uuidOffset()+named.length-p.data().length,role,alliance,faction);out.writeByte(p.type());out.writeByte(angle(yaw)^26);out.writeInt(coord(position[1])-(int)2315843772L);out.writeInt((coord(position[2])+716018694)^0xc7a787d8);out.writeInt(Integer.rotateRight(coord(position[0]),15)-1385050365);out.writeInt(entity-1630978953);out.writeByte(ror(angle(pitch),3)+211);Wire.varint(out,data.length);out.write(data);out.write(new byte[2]);}));
        // The zombie graph has a separate Fists branch. An empty hand selects NONE and cannot punch.
        // 21059 uses the native melee appearance codec (names + attachments), even for empty/default state.
        // Attribute 25 "characterPreset": the Java client takes the head from here, the Rust client from the profile.
        Map<Integer,byte[]> look=new LinkedHashMap<>();look.put(25,Wire.bytes(out->out.writeUTF(head(p,face))));if(p.animations().equals("npcZombie"))look.put(27,fists.clone());
        return Wire.concat(spawn,GamePackets.attributes(tick,entity,look));
    }
    /** The hunched figure keeps its own head. */
    static String head(Profile p,String face){return NpcFaces.valid(face)&&!p.skin().equals("shnir")?face:p.skin();}
    /** Profile after the UUID: i32, i32, UTF role, bool, bool, UTF alliance, ... */
    /** Start of the trailing faction record: after the alliance come 3 UTF, nullable UTF (true = absent), i32 n + n UTF. */
    static int factionStart(ByteBuffer b,int at){
        for(int i=0;i<3;i++)at+=2+Short.toUnsignedInt(b.getShort(at));
        boolean absent=b.get(at++)!=0;if(!absent)at+=2+Short.toUnsignedInt(b.getShort(at));
        int n=b.getInt(at);at+=4;if(n<0||n>64)throw new IndexOutOfBoundsException("npc_profile_tags");
        for(int i=0;i<n;i++)at+=2+Short.toUnsignedInt(b.getShort(at));
        if(at>b.limit())throw new IndexOutOfBoundsException("npc_profile_faction");
        return at;
    }
    /** Faction record that the client resolves to FRIENDLY (green crosshair): one reputation level from Integer.MIN_VALUE.
     * {UTF name; i32 id != -1; nullable text shown in the dialog; i32 0 relations; i32 1 level {i32 threshold, i32 attitude}; bool false} */
    /** Attitude ordinals: DEFAULT 0, FRIENDLY 1, NEUTRAL 2, AGGRESSIVE 3. */
    static final int FRIENDLY=1;
    static void friendlyFaction(java.io.DataOutputStream d,String name)throws java.io.IOException{
        d.writeUTF(name);d.writeInt(0);szserver.net.BarterTreePackets.text(d,szserver.net.BarterTreePackets.Text.key("cnps.faction."+name+".name"));d.writeInt(0);
        d.writeInt(1);d.writeInt(Integer.MIN_VALUE);d.writeInt(FRIENDLY);
        d.writeBoolean(false);
    }
    /** Overhead name: first UTF of the profile after a 4-byte prefix. */
    static byte[] withName(byte[] data,String name){
        if(name==null||name.isBlank()||data.length<6)return data;
        int old=Short.toUnsignedInt(ByteBuffer.wrap(data).getShort(4));if(6+old>data.length)return data;
        String shown=name.length()>64?name.substring(0,64):name;
        return Wire.bytes(out->{out.write(data,0,4);out.writeUTF(shown);out.write(data,6+old,data.length-6-old);});
    }
    /** Another head: the text "old" in front of the identity. The hunched figure keeps its own. */
    static byte[] withFace(byte[] data,int uuidOffset,String old,String face){
        if(!NpcFaces.valid(face)||old.equals("shnir"))return data;byte[] from=Wire.bytes(out->out.writeUTF(old));
        for(int i=4;i+from.length<=uuidOffset;i++){int at=i;if(Arrays.equals(data,at,at+from.length,from,0,from.length))return Wire.bytes(out->{out.write(data,0,at);out.writeUTF(face);out.write(data,at+from.length,data.length-at-from.length);});}
        return data;
    }
    static byte[] withRole(byte[] data,int uuidOffset,String role,String alliance){return withRole(data,uuidOffset,role,alliance,alliance);}
    static byte[] withRole(byte[] data,int uuidOffset,String role,String alliance,String factionName){
        if(role==null&&alliance==null)return data;
        try{
            int at=uuidOffset+16+8;var buffer=ByteBuffer.wrap(data);
            int roleLength=Short.toUnsignedInt(buffer.getShort(at));int afterRole=at+2+roleLength;int allianceAt=afterRole+2;
            int allianceLength=Short.toUnsignedInt(buffer.getShort(allianceAt));int tail=allianceAt+2+allianceLength;
            if(tail>data.length)return data;
            var out=new java.io.ByteArrayOutputStream();var d=new java.io.DataOutputStream(out);
            d.write(data,0,at);
            if(role!=null)d.writeUTF(role);else d.write(data,at,2+roleLength);
            d.write(data,afterRole,2);
            if(alliance!=null)d.writeUTF(alliance);else d.write(data,allianceAt,2+allianceLength);
            if(alliance==null){d.write(data,tail,data.length-tail);return out.toByteArray();}
            int faction=factionStart(buffer,tail);
            d.write(data,tail,faction-tail);
            friendlyFaction(d,factionName);
            return out.toByteArray();
        }catch(java.io.IOException|IndexOutOfBoundsException malformed){return data;}
    }
    /** Attribute 14 "CurrentAnimation": start, library, name. The client loops it and fits the hit box to the pose. */
    public static byte[] pose(int tick,int entity,String pose){
        int colon=pose.indexOf(':');return GamePackets.attributes(tick,entity,Map.of(14,Wire.bytes(out->{out.writeFloat(0);out.writeUTF(pose.substring(0,colon));out.writeUTF(pose.substring(colon+1));})));
    }
    /** Attribute 201 belongs to player aiming and is not declared by the native NPC entity. */
    public static byte[] vitals(int tick,int entity,float hp,float maximum,boolean aiming,World.View actor){
        // Mobs do not declare attribute 201; an unknown id throws on the client.
        if(MobVisuals.species(actor.id())!=null)return GamePackets.vitals(tick,entity,hp,maximum);
        return profile(actor.id())==null?GamePackets.vitals(tick,entity,hp,maximum,aiming):GamePackets.vitals(tick,entity,hp,maximum);}
    /** Player slots and native NPC equipment have different attribute IDs, but share the original stack codec. */
    public static Map<Integer,byte[]> npcEquipment(Map<Integer,byte[]> appearance){
        Map<Integer,byte[]> result=new LinkedHashMap<>();
        for(var mapping:Map.of(56,26,61,27,58,28).entrySet())if(appearance.containsKey(mapping.getKey()))result.put(mapping.getValue(),appearance.get(mapping.getKey()));
        return Collections.unmodifiableMap(result);
    }
    public static byte[] attributes(int tick,int entity,Map<Integer,byte[]> values,World.View actor){
        var p=profile(actor.id());if(p==null)return GamePackets.attributes(tick,entity,values);var gear=npcEquipment(values);
        byte[] armed=values.get(127);if(p.animations().equals("npcZombie")&&gear.containsKey(27)&&(armed==null||armed[armed.length-1]==0)){gear=new LinkedHashMap<>(gear);gear.put(27,fists.clone());} // no gun: still the fists
        return GamePackets.attributes(tick,entity,gear);
    }
    private static int coord(double v){return (int)Math.ceil(v*32);}
    private static int angle(float v){return (int)(v*256d/360)&255;}
    private static int ror(int v,int bits){return ((v>>>bits)|(v<<(8-bits)))&255;}
    private NpcVisuals(){}
}
