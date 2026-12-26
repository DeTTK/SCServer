package szserver.world;

import com.github.luben.zstd.Zstd;
import szserver.net.Wire;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A base is a separate copy of a building of the open world; its doors lead there. The Map contains no copy of the Village School and of the
 * Digger Hut. Here they are made from the building itself while the Map is read: same blocks and objects, moved by whole chunks to the empty
 * place where the doors point, every object with a number of its own. The base in the Dark Valley has its objects in the Map but not a single
 * block; those are taken from its building in the open world. The Map files stay as they are.
 */
public final class BaseCopies {
    /** Chunks x1..x2, z1..z2 of the open world and the way to the copy, in chunks. */
    private record Copy(int x1,int x2,int z1,int z2,int dx,int dz){boolean holds(int x,int z){return x-dx>=x1&&x-dx<=x2&&z-dz>=z1&&z-dz<=z2;}}
    private static final List<Copy> COPIES=List.of(
        new Copy(-279,-270,192,201,708,-396),   // Village School
        new Copy(-306,-299,160,167,761,-341));  // Digger Hut
    /** Hatch over the cellar of the hut; the Map has no ladder there, so whoever fell in could not get out. Closed with the board beside it. */
    private static final World.Block HATCH=new World.Block(-4821,79,2633),BOARD=new World.Block(-4821,79,2632);
    /** What belongs to the open world and not into a base. */
    private static final Set<String> OUTSIDE=Set.of("lootable","collectible","mineable_object","sickness","contamination");
    /** Chunks of the base in the Dark Valley and the way to it from its building, in blocks (2309 objects of both agree on it). */
    private static final int DARK_X1=416,DARK_X2=447,DARK_Z1=-192,DARK_Z2=-161,DARK_DX=10365,DARK_DY=-8,DARK_DZ=-5462;
    private static final Map<String,Set<UUID>> MEMBERS=new ConcurrentHashMap<>();
    private static final Map<Path,Set<Integer>> LEFT_OUT=new ConcurrentHashMap<>();
    private BaseCopies(){}

    private static Copy at(int x,int z){for(var c:COPIES)if(c.holds(x,z))return c;return null;}
    private static byte[] captured(Path root,int x,int z)throws IOException{
        int rx=Math.floorDiv(x,32),rz=Math.floorDiv(z,32);
        try(FileChannel file=FileChannel.open(root.resolve("r."+rx+"."+rz+".szr"),StandardOpenOption.READ)){RegionTerrain.regionHeader(file,rx,rz);return RegionTerrain.regionRecord(file,Math.floorMod(z,32)*32+Math.floorMod(x,32));}catch(NoSuchFileException absent){return null;}
    }
    /** Does this Map need the copies, and can they be made from it? */
    static boolean needed(Path root){
        try{for(var c:COPIES){int x=(c.x1()+c.x2())/2,z=(c.z1()+c.z2())/2;if(captured(root,x+c.dx(),z+c.dz())!=null||captured(root,x,z)==null)return false;}return true;}catch(IOException unreadable){return false;}
    }
    /** The record of a chunk of a copy, or null. */
    static byte[] record(Path root,int x,int z)throws IOException{
        Copy copy=at(x,z);if(copy==null)return null;byte[] source=captured(root,x-copy.dx(),z-copy.dz());return source==null?null:moved(source,x,z,copy,members(root,copy),leftOut(root));
    }
    /** Chunks of the copies inside one region, as slots of its table. */
    static void slots(Path root,int rx,int rz,BitSet found)throws IOException{
        for(var c:COPIES)for(int x=c.x1();x<=c.x2();x++)for(int z=c.z1();z<=c.z2();z++){
            int tx=x+c.dx(),tz=z+c.dz();if(Math.floorDiv(tx,32)!=rx||Math.floorDiv(tz,32)!=rz)continue;int slot=Math.floorMod(tz,32)*32+Math.floorMod(tx,32);
            if(!found.get(slot)&&captured(root,x,z)!=null)found.set(slot);
        }
    }
    /** A captured record of the Dark Valley base with the blocks it lacks; any other record as it is. */
    static byte[] filled(Path root,byte[] record)throws IOException{
        if(record.length<41)return record;var in=ByteBuffer.wrap(record);int x=in.getInt(),z=in.getInt();
        if(x<DARK_X1||x>DARK_X2||z<DARK_Z1||z>DARK_Z2||in.get()!=1||in.getInt()!=0)return record;in.getInt();UUID revision=identity(new UUID(in.getLong(),in.getLong()));
        int west=x*16-DARK_DX,north=z*16-DARK_DZ;var blocks=new Blocks();var tiles=new ArrayList<TilePayload.Tile>();
        for(int cx=Math.floorDiv(west,16);cx<=Math.floorDiv(west+15,16);cx++)for(int cz=Math.floorDiv(north,16);cz<=Math.floorDiv(north+15,16);cz++){
            byte[] source=captured(root,cx,cz);if(source==null||source[8]!=1)return record;var from=Voxels.of(source);
            for(int sx=Math.max(west,cx*16);sx<=Math.min(west+15,cx*16+15);sx++)for(int sz=Math.max(north,cz*16);sz<=Math.min(north+15,cz*16+15);sz++)blocks.column(from,(sz&15)<<4|sx&15,(sz-north)<<4|sx-west);
            for(var t:from.tiles)if(t.x()>=west&&t.x()<west+16&&t.z()>=north&&t.z()<north+16&&t.y()+DARK_DY>=0)tiles.add(t.at(new World.Block(t.x()+DARK_DX,t.y()+DARK_DY,t.z()+DARK_DZ)));
        }
        byte[] arrays=blocks.arrays(),tail=TilePayload.encode(tiles),body=Arrays.copyOf(arrays,arrays.length+tail.length);System.arraycopy(tail,0,body,arrays.length,tail.length);byte[] small=Zstd.compress(body,3);
        int at=RegionTerrain.capturedSceneLayout(record).terrainEnd();
        return Wire.bytes(out->{out.writeInt(x);out.writeInt(z);out.writeByte(1);out.writeInt(blocks.mask);out.writeInt(blocks.add);out.writeLong(revision.getMostSignificantBits());out.writeLong(revision.getLeastSignificantBits());out.writeInt(arrays.length);out.writeInt(small.length);out.write(small);out.write(record,at,record.length-at);});
    }
    /** The arrays of a chunk: 4096 numbers per section, four sets of half bytes (details, light ...), high bits of the numbers, 256 columns. */
    private record Voxels(byte[] raw,int mask,int add,List<TilePayload.Tile> tiles){
        static Voxels of(byte[] record)throws IOException{
            var in=ByteBuffer.wrap(record);int end=RegionTerrain.capturedSceneLayout(record).terrainEnd(),at=33;while(in.getInt(at+8)!=0x28B52FFD||at+8+in.getInt(at+4)!=end)at++;
            byte[] packed=Arrays.copyOfRange(record,at+8,end),raw=Zstd.decompress(packed,(int)Zstd.decompressedSize(packed));return new Voxels(raw,in.getInt(9),in.getInt(13),TilePayload.decode(raw,in.getInt(at),in.getInt(0),in.getInt(4)));
        }
        int part(int section){return (mask&(1<<section))==0?-1:Integer.bitCount(mask&((1<<section)-1));}
        int count(){return Integer.bitCount(mask);}
    }
    private static final class Blocks{
        private final byte[] ids=new byte[65536],high=new byte[65536],columns=new byte[256];private final byte[][] halves=new byte[4][65536];int mask,add;
        void column(Voxels from,int source,int target){
            int count=from.count();columns[target]=from.raw[count*12288+Integer.bitCount(from.add)*2048+source];
            for(int y=0;y<256;y++){
                int sy=y-DARK_DY,part=sy>255?-1:from.part(sy>>4),to=y<<8|target;if(part<0){halves[2][to]=halves[3][to]=15;continue;}
                int cell=(sy&15)<<8|source;ids[to]=from.raw[part*4096+cell];for(int n=0;n<4;n++)halves[n][to]=(byte)half(from.raw,count*(4096+2048*n)+part*2048,cell);
                if((from.add&(1<<(sy>>4)))!=0)high[to]=(byte)half(from.raw,count*12288+Integer.bitCount(from.add&((1<<(sy>>4))-1))*2048,cell);
                if(ids[to]!=0||high[to]!=0)mask|=1<<(y>>4);if(high[to]!=0)add|=1<<(y>>4);
            }
        }
        byte[] arrays(){
            var out=new java.io.ByteArrayOutputStream();for(int s=0;s<16;s++)if((mask&(1<<s))!=0)out.write(ids,s*4096,4096);
            for(var set:halves)pack(out,set,mask);pack(out,high,add);out.write(columns,0,256);return out.toByteArray();
        }
        private static void pack(java.io.ByteArrayOutputStream out,byte[] values,int sections){for(int s=0;s<16;s++)if((sections&(1<<s))!=0)for(int i=0;i<4096;i+=2)out.write(values[s*4096+i]|values[s*4096+i+1]<<4);}
    }
    private static int half(byte[] raw,int at,int cell){return raw[at+(cell>>1)]>>((cell&1)*4)&15;}
    static UUID identity(UUID original){return UUID.nameUUIDFromBytes(ByteBuffer.allocate(20).putInt(0x42415345).putLong(original.getMostSignificantBits()).putLong(original.getLeastSignificantBits()).array());}
    /** Numbers of all objects of the building: references among them must lead to the moved ones. */
    private static Set<UUID> members(Path root,Copy copy)throws IOException{
        String key=root+"|"+copy;var known=MEMBERS.get(key);if(known!=null)return known;var all=new HashSet<UUID>();
        for(int x=copy.x1();x<=copy.x2();x++)for(int z=copy.z1();z<=copy.z2();z++){
            byte[] record=captured(root,x,z);if(record==null)continue;var scene=RegionTerrain.capturedSceneChannels(record);
            for(var list:List.of(scene.objects(),scene.containerObjects()))for(byte[] frame:list)all.add(SceneObject.prefix(frame).identity());
        }
        known=Set.copyOf(all);MEMBERS.put(key,known);return known;
    }
    private static Set<Integer> leftOut(Path root)throws IOException{
        var known=LEFT_OUT.get(root);if(known!=null)return known;var ids=new HashSet<Integer>();Path registry=root.resolveSibling("registry.json");
        if(Files.isRegularFile(registry))try{for(var e:SceneRegistry.load(registry).ids().entrySet())if(OUTSIDE.contains(e.getValue().behaviour()))ids.add(e.getKey());}catch(IOException error){throw error;}catch(Exception error){throw new IOException("base_copy_registry",error);}
        known=Set.copyOf(ids);LEFT_OUT.put(root,known);return known;
    }
    private static List<byte[]> objects(List<byte[]> frames,Copy copy,Set<UUID> members,Set<Integer> leftOut){return frames.stream().filter(o->!leftOut.contains(ByteBuffer.wrap(o).getShort()&65535)).map(o->object(o,copy,members)).toList();}
    private static byte[] object(byte[] frame,Copy copy,Set<UUID> members){
        var prefix=SceneObject.prefix(frame);byte[] out=new SceneObject("",frame).shifted(identity(prefix.identity()),copy.dx()*16d,0,copy.dz()*16d).record();
        if((prefix.flags()&(4|128))!=0){var view=ByteBuffer.wrap(out);int own=prefix.transformAt()-16;
            for(int at=7;at+16<=out.length;at++){if(at>own-16&&at<own+64)continue;var id=new UUID(view.getLong(at),view.getLong(at+8));if(members.contains(id)){var there=identity(id);view.putLong(at,there.getMostSignificantBits()).putLong(at+8,there.getLeastSignificantBits());at+=15;}}
        }
        return out;
    }
    /** Copies BOARD onto HATCH: number, details and shape of the block. */
    private static void close(byte[] raw,int mask,int add,List<TilePayload.Tile> tiles){
        int section=HATCH.y()>>4,below=(1<<section)-1,count=Integer.bitCount(mask),part=Integer.bitCount(mask&below);if((mask&(1<<section))==0)return;
        int from=cell(BOARD),to=cell(HATCH);raw[part*4096+to]=raw[part*4096+from];nibble(raw,count*4096+part*2048,from,to);
        if((add&(1<<section))!=0)nibble(raw,count*12288+Integer.bitCount(add&below)*2048,from,to);
        var board=tiles.stream().filter(t->t.x()==BOARD.x()&&t.y()==BOARD.y()&&t.z()==BOARD.z()).findFirst();
        tiles.removeIf(t->t.x()==HATCH.x()&&t.y()==HATCH.y()&&t.z()==HATCH.z());board.ifPresent(t->tiles.add(t.at(HATCH)));
    }
    private static int cell(World.Block b){return (b.y()&15)<<8|(b.z()&15)<<4|b.x()&15;}
    private static void nibble(byte[] raw,int at,int from,int to){int value=raw[at+(from>>1)]>>((from&1)*4)&15,shift=(to&1)*4;raw[at+(to>>1)]=(byte)(raw[at+(to>>1)]&~(15<<shift)|value<<shift);}
    private static byte[] moved(byte[] source,int x,int z,Copy copy,Set<UUID> members,Set<Integer> leftOut)throws IOException{
        var layout=RegionTerrain.capturedSceneLayout(source);var scene=layout.channels();var in=ByteBuffer.wrap(source);int sx=in.getInt(),sz=in.getInt();boolean terrain=in.get()==1;
        byte[] mesh=scene.mesh();var points=ByteBuffer.wrap(mesh);if(points.getInt(0)!=0||points.getInt(4)!=0||points.getInt(8)!=0)points.putInt(0,x).putInt(4,z);
        byte[] side=new ScenePayload.Channels(objects(scene.objects(),copy,members,leftOut),scene.raw(),scene.enabled(),objects(scene.containerObjects(),copy,members,leftOut),scene.containerNbt(),mesh).encode();
        if(!terrain)return Wire.bytes(out->{out.writeInt(x);out.writeInt(z);out.writeByte(0);out.write(side);});
        int mask=in.getInt(),add=in.getInt();long high=in.getLong(),low=in.getLong();int at=33;while(in.getInt(at+8)!=0x28B52FFD||at+8+in.getInt(at+4)!=layout.terrainEnd())at++; // up to three bytes of an older header
        int arrays=in.getInt(at);byte[] packed=Arrays.copyOfRange(source,at+8,layout.terrainEnd()),raw=Zstd.decompress(packed,(int)Zstd.decompressedSize(packed));
        var decoded=new ArrayList<>(TilePayload.decode(raw,arrays,sx,sz));if(Math.floorDiv(HATCH.x(),16)==sx&&Math.floorDiv(HATCH.z(),16)==sz)close(raw,mask,add,decoded);
        var tiles=TilePayload.encode(decoded.stream().map(t->t.at(new World.Block(t.x()+copy.dx()*16,t.y(),t.z()+copy.dz()*16))).toList());
        byte[] body=Arrays.copyOf(raw,arrays+tiles.length);System.arraycopy(tiles,0,body,arrays,tiles.length);byte[] small=Zstd.compress(body,3);UUID revision=identity(new UUID(high,low));
        return Wire.bytes(out->{out.writeInt(x);out.writeInt(z);out.writeByte(1);out.writeInt(mask);out.writeInt(add);out.writeLong(revision.getMostSignificantBits());out.writeLong(revision.getLeastSignificantBits());out.writeInt(arrays);out.writeInt(small.length);out.write(small);out.write(side);});
    }
}
