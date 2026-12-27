package szserver.net;

import com.github.luben.zstd.Zstd;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;

/** Terrain packets: kit layout -> Rust client layout. */
public final class RustChunks {
    private RustChunks(){}

    /** Objects left out because they could not be translated. */
    public static final LongAdder droppedObjects=new LongAdder();

    /** Current revision of a chunk, or null. */
    @FunctionalInterface public interface Revisions { UUID of(int x,int z); }

    private static final int MAX_RECORDS=4096,MAX_OBJECTS=8192,MAX_BLOB=16*1024*1024;
    /** Scene flag 0x400: in Rust an instance id follows; unused by the kit. */
    private static final int INSTANCE_ID=0x400;
    /** The only registry entry with behaviour modeller_mesh. */
    private static final long SR_MODEL_LIVE=typeHash("sr_model_live");

    // handshake

    /** Kit revision (128 bit) -> Rust pair: high half = blocks, low half = scene objects, neither is 0. */
    public static long revision(UUID revision){
        long mixed=mix(revision.getMostSignificantBits()*0x9E3779B97F4A7C15L^revision.getLeastSignificantBits());
        return (long)nonZero((int)(mixed>>>32))<<32|nonZero((int)mixed)&0xffffffffL;
    }
    private static long mix(long v){v=(v^v>>>30)*0xBF58476D1CE4E5B9L;v=(v^v>>>27)*0x94D049BB133111EBL;return v^v>>>31;}
    private static int nonZero(int v){return v==0?1:v;}

    /** PacketXFCChunksHandshake: nullable UUID -> i64, absent = 0. */
    public static byte[] handshake(byte[] kitBody){
        ByteBuffer in=ByteBuffer.wrap(kitBody);int count=count(in.getInt(),MAX_RECORDS);
        ByteBuffer out=ByteBuffer.allocate(4+count*16).putInt(count);
        for(int n=0;n<count;n++){
            out.putInt(in.getInt()).putInt(in.getInt());
            out.putLong(bool(in)?0:revision(new UUID(in.getLong(),in.getLong())));
        }
        end(in);return out.array();
    }

    /**
     * PacketXCFChunksHandshake: i64 cached revision (0 = none) -> nullable UUID.
     * @param known announced revisions, a cached chunk is accepted when its block half matches; null = answer every chunk in full
     */
    public static byte[] chunkRequest(byte[] rustBody,Revisions known){
        ByteBuffer in=ByteBuffer.wrap(rustBody);int count=count(in.getInt(),MAX_RECORDS);
        if(in.remaining()!=count*16)throw new IllegalArgumentException("rust_chunk_request_size");
        ByteBuffer out=ByteBuffer.allocate(4+count*25).putInt(count);
        for(int n=0;n<count;n++){
            int x=in.getInt(),z=in.getInt();long cached=in.getLong();
            UUID current=cached==0||known==null?null:known.of(x,z);
            if(current!=null&&cached>>>32!=revision(current)>>>32)current=null;
            out.putInt(x).putInt(z).put((byte)(current==null?1:0));
            if(current!=null)out.putLong(current.getMostSignificantBits()).putLong(current.getLeastSignificantBits());
        }
        return Arrays.copyOf(out.array(),out.position());
    }

    // chunks

    public static byte[] mapChunks(byte[] kitBody){return mapChunks(kitBody,hash->null);}

    /** @param behaviours behaviour of a scene type hash, or null when unknown */
    public static byte[] mapChunks(byte[] kitBody,LongFunction<String> behaviours){
        ByteBuffer in=ByteBuffer.wrap(kitBody);int count=count(in.getInt(),MAX_RECORDS);
        Out out=new Out();out.writeInt(count);
        for(int n=0;n<count;n++)record(in,out,behaviours);
        end(in);return out.bytes();
    }

    private static void record(ByteBuffer in,Out out,LongFunction<String> behaviours){
        int x=in.getInt(),z=in.getInt();boolean blocks=bool(in);
        out.writeInt(x);out.writeInt(z);out.writeByte(blocks?1:0);out.writeByte(1);
        long revision=0;
        if(blocks){
            int mask=in.getInt(),add=in.getInt();revision=revision(new UUID(in.getLong(),in.getLong()));
            int arrays=in.getInt();byte[] geometry=take(in,count(in.getInt(),MAX_BLOB));
            out.writeInt(mask);out.writeInt(add);out.writeInt((int)(revision>>>32));out.writeInt(arrays);
            out.writeInt(geometry.length);out.write(geometry);
        }
        byte[] blob=take(in,varint(in));
        List<Integer> ids=new ArrayList<>();List<byte[]> objects=new ArrayList<>();
        if(blob.length!=0){
            long size=Zstd.decompressedSize(blob);if(size<1||size>MAX_BLOB)throw new IllegalArgumentException("scene_expansion_limit");
            ByteBuffer raw=ByteBuffer.wrap(Zstd.decompress(blob,(int)size));
            for(byte[] frame:frames(raw,varint(raw))){
                Frame translated=translate(frame,false,behaviours);
                if(translated!=null){ids.add(translated.id);objects.add(translated.body);}
            }
            end(raw);
        }
        byte[] scene=new byte[0];
        if(!objects.isEmpty()){Out raw=new Out();raw.varint(objects.size());raw.frames(objects);scene=Zstd.compress(raw.bytes(),3);}
        // Without block data there is no revision, so the content identifies the scene half.
        int sceneRevision=nonZero(blocks?(int)revision:(int)mix(Arrays.hashCode(scene)*0x9E3779B97F4A7C15L));
        out.writeInt(sceneRevision);out.varint(scene.length);out.write(scene);
        out.varint(ids.size());
        if(!ids.isEmpty()){
            int base=Collections.min(ids);out.writeInt(base);
            for(int id:ids)out.varlong((long)id-base);
        }
        boolean rawContainer=bool(in),enabled=bool(in);
        if(rawContainer){
            List<byte[]> container=new ArrayList<>();
            for(byte[] frame:frames(in,in.getInt())){Frame translated=translate(frame,true,behaviours);if(translated!=null)container.add(translated.body);}
            out.writeByte(1);out.writeByte(enabled?1:0);out.writeInt(container.size());out.frames(container);
        }else if(in.get(in.position())==0){ // the Rust reader requires a compound root
            in.get();out.writeByte(1);out.writeByte(enabled?1:0);out.writeInt(0);
        }else{
            int begin=in.position();skipRoot(in,null);out.writeByte(0);out.writeByte(enabled?1:0);out.write(in.array(),begin,in.position()-begin);
        }
        int begin=in.position();in.getInt();in.getInt();int points=count(in.getInt(),32768);
        for(int n=0;n<points;n++){skip(in,3);varint(in);}
        out.write(in.array(),begin,in.position()-begin);
    }

    // scene objects

    /** Kit scene object (marker -1 + type hash) -> Rust record with its own instance id; null = not translatable. */
    public static byte[] sceneObject(byte[] kitFrame,LongFunction<String> behaviours){
        Frame frame=translate(kitFrame,true,behaviours);return frame==null?null:frame.body;
    }

    private record Frame(int id,byte[] body){}

    private static Frame translate(byte[] frame,boolean withId,LongFunction<String> behaviours){
        try{return translateChecked(frame,withId,behaviours);}
        catch(BufferUnderflowException|IllegalArgumentException invalid){droppedObjects.increment();return null;}
    }

    private static Frame translateChecked(byte[] frame,boolean withId,LongFunction<String> behaviours){
        ByteBuffer in=ByteBuffer.wrap(frame);Out out=new Out();
        if(in.getShort()!=-1)throw new IllegalArgumentException("scene_type_not_hashed");
        long type=in.getLong();int flags=in.getInt()&~INSTANCE_ID,packed=in.get()&255;
        out.writeLong(type);out.writeInt(withId?flags|INSTANCE_ID:flags);out.writeByte(packed);
        if((flags&0x80)!=0){ // parent; then children, attachment name, two modes and one i32 the kit does not have
            out.write(take(in,16));out.writeInt(0);out.writeShort(0);out.writeByte(255);out.writeByte(255);out.writeInt(0);
        }
        if((flags&0x8000)!=0)out.write(utf(in));
        if((flags&0x4000)!=0)out.writeInt(in.getInt());
        if((flags&0x2000)!=0)out.writeInt(in.getInt());
        int id=sceneId(in.getInt());if(withId)out.writeInt(id);
        out.write(take(in,16+48+1));
        if((flags&0x1000)!=0)out.write(utf(in));
        if((flags&0x800)!=0)out.writeByte(in.get());
        out.write(take(in,2));
        String behaviour=type==SR_MODEL_LIVE?"modeller_mesh":behaviours.apply(type);
        if((flags&0x200)!=0){byte[] name=utf(in);out.write(name);behaviour=new String(name,2,name.length-2,StandardCharsets.UTF_8);}
        boolean located=behaviour(in,out,behaviour,packed);
        if((packed&1)!=0)attributes(in,out);
        int tail=in.position();if(located)tail(in,flags,packed);
        out.write(frame,tail,frame.length-tail);
        return new Frame(id,out.bytes());
    }

    private static final String[] LIGHT={"light_range","light_linear","light_quadratic","light_angle","light_outer_angle",
        "light_color_r","light_color_g","light_color_b","light_ambient_color_r","light_ambient_color_g","light_ambient_color_b"};
    private static final String[] LIGHT_SWITCHES={"light_normals_ambient","light_cast_shadows"};

    /** Converts the behaviour body; true when its end is known, so the rest must parse exactly. */
    private static boolean behaviour(ByteBuffer in,Out out,String behaviour,int packed){
        int begin=in.position(),first=in.get(begin)&255;
        if(first==10){
            Map<String,Number> fields=new HashMap<>();skipRoot(in,fields);
            boolean light="light_source".equals(behaviour)||fields.keySet().containsAll(List.of(LIGHT))&&fields.keySet().containsAll(List.of(LIGHT_SWITCHES));
            if(!light){
                if("prestige/respawn_marker".equals(behaviour)){utf(in);bool(in);}
                out.write(in.array(),begin,in.position()-begin);return (packed&1)!=0;
            }
            for(String name:LIGHT)out.writeFloat(fields.getOrDefault(name,0f).floatValue());
            for(String name:LIGHT_SWITCHES)out.writeByte(fields.getOrDefault(name,0).intValue()!=0?1:0);
            return true;
        }
        if("modeller_mesh".equals(behaviour)){
            int mode=in.get()&255;if(mode>1)throw new IllegalArgumentException("scene_mesh_context");
            int mesh=in.position();boolean empty=mesh(in);int meshEnd=in.position();
            if(mode==0)utf(in); // mesh name, not in the Rust record
            if(mode==0&&empty){out.writeByte(3);return true;} // 3 = no inline mesh
            out.writeByte(1);out.write(in.array(),mesh,meshEnd-mesh);return true;
        }
        if((packed&1)!=0){ // attributes follow, so the end of the body is needed
            if(behaviour!=null&&!behaviour.equals("lootable"))throw new IllegalArgumentException("scene_attribute_body:"+behaviour);
            if(first>3)throw new IllegalArgumentException("scene_lootable_flags");
            in.get();if((first&2)!=0)utf(in);out.write(in.array(),begin,in.position()-begin);
        }
        // The other bodies (cables, curves, ziplines, lootables) are equal and copied with the tail.
        return (packed&1)!=0;
    }

    /** Reads a v0..v5 mesh; true when it is empty. */
    private static boolean mesh(ByteBuffer in){
        int version=in.getShort()&65535;if(version>5)throw new IllegalArgumentException("scene_mesh_version");
        int materials=version<5?in.getShort()&65535:in.get()&255;for(int n=0;n<materials;n++){utf(in);skip(in,version<5?2:1);}
        in.getFloat();int points=in.getShort()&65535;skip(in,12*points);skip(in,8*(in.getShort()&65535));int faces=in.getShort()&65535;
        for(int n=0;n<faces;n++){
            skip(in,6*(in.get()&255)+2);int flags=in.get()&255;
            if(version==5){skip(in,in.get()&255);if((flags&64)!=0)skip(in,3);skip(in,(flags&128)!=0?4:1);}
            else skip(in,(version>2?6:3)+(version>3?1:0)+2);
        }
        if(version<5){int edges=in.getShort()&65535;for(int n=0;n<edges;n++){skip(in,4);int flags=in.get()&255;skip(in,1+2*(flags>>>1));}}
        return points==0&&faces==0;
    }

    /** Generic state at the end, equal in both; read to verify the position. */
    private static void tail(ByteBuffer in,int flags,int packed){
        if((flags&0x100)!=0)skip(in,12);if((flags&0x80)!=0)utf(in);if((flags&0x40)!=0)skip(in,4);skip(in,1);
        if((flags&0x20)!=0)skip(in,12);if((flags&0x10)!=0)skip(in,4);skip(in,1);if((flags&8)!=0)skip(in,12);if((flags&4)!=0)skip(in,16);
        skip(in,1);if((packed&2)!=0)utf(in);skip(in,1);
        if((flags&2)!=0)for(int n=count(in.getInt(),65536);n>0;n--)utf(in);
        if((flags&1)!=0)utf(in);if((flags&0x10000)!=0)skip(in,12);if((flags&0x20000)!=0)skip(in,4);
        end(in);
    }

    // synchronised attributes

    /** Kit id -> Rust id and value layout. */
    private record Attribute(int rustId,boolean timestamp,String layout){}
    private static final Map<Integer,Attribute> ATTRIBUTES=new HashMap<>();
    private static void attribute(int kit,int rust,String layout){
        boolean timestamp=layout.startsWith("@");ATTRIBUTES.put(kit,new Attribute(rust,timestamp,timestamp?layout.substring(1):layout));
    }
    static{
        // Z/B 1 byte, S 2, I/F 4, L/D 8, U string, u/l/q nullable string / 8 bytes / 16 bytes; @ = i64 timestamp first
        String[] low={"I","U","@S","D","@S","I","U","F","@S","Z","UUUqlZZZ","@S","@S","D","IIZL","@S","uIIZ","@F","F","@S","Z"};
        for(int n=0;n<low.length;n++)attribute(33+n,33+n,low[n]);
        String[] outline={"Z","Z","S","Z","Z","Z"};for(int n=0;n<outline.length;n++)attribute(225+n,230+n,outline[n]);
        attribute(238,244,"Z");attribute(239,245,"S");attribute(254,260,"U");attribute(270,275,"I");
        attribute(272,277,"L");attribute(273,278,"L");attribute(274,279,"S");
        String[] tasks={"UUZZ","L","Z","S","U","S","U","U","U","I","I","U","U","I","I","Z","S","U"};
        for(int n=0;n<tasks.length;n++)attribute(280+n,287+n,tasks[n]);
        attribute(300,309,"BUU");attribute(301,310,"L");
        attribute(394,491,"Z");attribute(467,490,"@U");attribute(468,491,"Z");
    }

    /**
     * Placed objects are numbered from 2^30. The Rust client reads some numbers as varints of at most four bytes,
     * so each object gets a short number here. All packets that name an object use it.
     */
    private static final java.util.concurrent.ConcurrentHashMap<Integer,Integer> SCENE_IDS=new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_SCENE_ID=new java.util.concurrent.atomic.AtomicInteger(1<<26);
    static int sceneId(int handle){return handle<szserver.world.SceneHashWire.FIRST_SCENE_HANDLE?handle:SCENE_IDS.computeIfAbsent(handle,h->NEXT_SCENE_ID.getAndIncrement());}
    /** PacketXFCGameObjectsUpdateBehaviour and PacketXFCGameObjectKill: i32 number first, the rest is equal. */
    static byte[] leadingId(byte[] kit){byte[] out=kit.clone();ByteBuffer.wrap(out).putInt(0,sceneId(ByteBuffer.wrap(kit).getInt(0)));return out;}
    /** PacketXFCGameObjectEvent {varint number; UTF event; f32}. */
    static byte[] objectEvent(byte[] kit){ByteBuffer in=ByteBuffer.wrap(kit);var out=new Out();out.varint(sceneId(varint(in)));out.write(kit,in.position(),in.remaining());return out.bytes();}

    /** PacketXGameObjectUpdateAttributes {i32 tick; varint objects; varint bytes; n * (i32 handle; varint length; attributes)}. */
    static byte[] attributeUpdate(byte[] kit){
        ByteBuffer in=ByteBuffer.wrap(kit);var out=new Out();out.writeInt(in.getInt());int count=count(varint(in),MAX_OBJECTS);out.varint(count);var rows=new Out();int bytes=varint(in);if(bytes!=in.remaining())throw new IllegalArgumentException("attribute_update_size");
        for(int n=0;n<count;n++){rows.writeInt(sceneId(in.getInt()));ByteBuffer row=ByteBuffer.wrap(take(in,varint(in)));var one=new Out();attributes(row,one);end(row);byte[] raw=one.bytes();rows.varint(raw.length);rows.write(raw,0,raw.length);}
        end(in);byte[] all=rows.bytes();out.varint(all.length);out.write(all,0,all.length);return out.bytes();
    }
    private static void attributes(ByteBuffer in,Out out){
        int count=count(varint(in),256);out.varint(count);
        for(int n=0;n<count;n++){
            Attribute attribute=ATTRIBUTES.get(in.getShort()&65535);if(attribute==null)throw new IllegalArgumentException("scene_attribute_unknown");
            int begin=in.position();if(attribute.timestamp)in.getLong();
            if(!bool(in))for(char field:attribute.layout.toCharArray())field(in,field);
            out.writeShort(attribute.rustId);out.write(in.array(),begin,in.position()-begin);
        }
    }
    private static void field(ByteBuffer in,char field){
        switch(field){
            case 'Z','B'->skip(in,1);case 'S'->skip(in,2);case 'I','F'->skip(in,4);case 'L','D'->skip(in,8);case 'U'->utf(in);
            case 'u'->{if(!bool(in))utf(in);}case 'l'->{if(!bool(in))skip(in,8);}case 'q'->{if(!bool(in))skip(in,16);}
            default->throw new IllegalArgumentException("attribute_layout");
        }
    }

    /** FNV-1a over UTF-8 with sign-extended bytes, as in the client. */
    public static long typeHash(String name){long h=0xcbf29ce484222325L;for(byte b:name.getBytes(StandardCharsets.UTF_8)){h^=b;h*=0x100000001b3L;}return h;}

    private static List<byte[]> frames(ByteBuffer in,int count){
        count(count,MAX_OBJECTS);List<byte[]> result=new ArrayList<>(count);for(int n=0;n<count;n++)result.add(take(in,varint(in)));return result;
    }
    private static int count(int value,int limit){if(value<0||value>limit)throw new IllegalArgumentException("count_limit:"+value);return value;}
    private static void end(ByteBuffer in){if(in.hasRemaining())throw new IllegalArgumentException("trailing_bytes:"+in.remaining());}
    private static boolean bool(ByteBuffer in){int value=in.get()&255;if(value>1)throw new IllegalArgumentException("boolean:"+value);return value==1;}
    private static void skip(ByteBuffer in,int size){if(size<0||size>in.remaining())throw new BufferUnderflowException();in.position(in.position()+size);}
    private static byte[] take(ByteBuffer in,int size){int begin=in.position();skip(in,size);return Arrays.copyOfRange(in.array(),begin,begin+size);}
    /** Length prefix included. */
    private static byte[] utf(ByteBuffer in){int size=in.getShort(in.position())&65535;return take(in,2+size);}
    private static int varint(ByteBuffer in){
        int value=0;for(int shift=0;shift<35;shift+=7){int b=in.get();value|=(b&127)<<shift;if(b>=0){if(value<0)break;return value;}}
        throw new IllegalArgumentException("varint");
    }
    /** Skips a named compound; collects its direct numeric children when fields is set. */
    private static void skipRoot(ByteBuffer in,Map<String,Number> fields){
        if(in.get()!=10)throw new IllegalArgumentException("nbt_root");utf(in);compound(in,0,fields);
    }
    private static void compound(ByteBuffer in,int depth,Map<String,Number> fields){
        for(int type;(type=in.get())!=0;){
            byte[] name=utf(in);
            if(fields!=null&&(type==1||type==5))fields.put(new String(name,2,name.length-2,StandardCharsets.UTF_8),type==1?in.get(in.position()):(Number)in.getFloat(in.position()));
            tag(in,type,depth+1);
        }
    }
    private static void tag(ByteBuffer in,int type,int depth){
        if(depth>64)throw new IllegalArgumentException("nbt_depth");
        switch(type){
            case 1->skip(in,1);case 2->skip(in,2);case 3,5->skip(in,4);case 4,6->skip(in,8);case 7->skip(in,in.getInt());case 8->utf(in);
            case 11->skip(in,Math.multiplyExact(in.getInt(),4));
            case 9->{int child=in.get(),size=in.getInt();if(size<0||child==0&&size!=0)throw new IllegalArgumentException("nbt_list");for(int n=0;n<size;n++)tag(in,child,depth+1);}
            case 10->compound(in,depth,null);
            default->throw new IllegalArgumentException("nbt_type:"+type);
        }
    }

    private static final class Out {
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream(1024);private final DataOutputStream out=new DataOutputStream(bytes);
        private interface Write{void run()throws IOException;}
        private static void io(Write write){try{write.run();}catch(IOException impossible){throw new UncheckedIOException(impossible);}}
        void writeByte(int v){io(()->out.writeByte(v));}void writeShort(int v){io(()->out.writeShort(v));}void writeInt(int v){io(()->out.writeInt(v));}
        void writeLong(long v){io(()->out.writeLong(v));}void writeFloat(float v){io(()->out.writeFloat(v));}
        void write(byte[] v){io(()->out.write(v));}void write(byte[] v,int at,int size){io(()->out.write(v,at,size));}
        void varint(int v){if(v<0||v>=1<<28)throw new IllegalArgumentException("varint_range");varlong(v);}
        void varlong(long v){while((v&~127L)!=0){writeByte((int)(v&127)|128);v>>>=7;}writeByte((int)v);}
        void frames(List<byte[]> frames){for(byte[] frame:frames){varint(frame.length);write(frame);}}
        byte[] bytes(){return bytes.toByteArray();}
    }
}
