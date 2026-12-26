package szserver.world;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/**
 * Sound points of the map: last list of every chunk record, layout of PacketFCSoundGroupPlayersSync
 * {i32 chunk x; i32 chunk z; i32 n; n * {u8 x*16, u8 y, u8 z*16, varint group}}. The client gets them with the chunk, a later
 * sync replaces them, so added points must be sent together with these.
 */
public final class MapSounds {
    public record Point(int group,double x,double y,double z){}
    /** Radio prop of the map; its station comes from the server (PacketFCSoundData). */
    public record Radio(String asset,double x,double y,double z){
        /** Wall loudspeaker, plays only in bases without a radio. */
        public boolean speaker(){return asset.startsWith("Megafon");}
    }
    private static final Set<String> RADIOS=Set.of("Radio_5861","safezone_radio","Megafon_nastennyi_5901");
    private final Map<Long,byte[]> chunks;private final List<Radio> radios;
    private MapSounds(Map<Long,byte[]> chunks,List<Radio> radios){this.chunks=chunks;this.radios=radios;}
    public static MapSounds of(Map<Long,byte[]> chunks){return of(chunks,List.of());}
    public static MapSounds of(Map<Long,byte[]> chunks,List<Radio> radios){return new MapSounds(Map.copyOf(chunks),List.copyOf(radios));}
    public List<Radio> radios(){return radios;}
    public static long key(int cx,int cz){return (long)cx<<32|cz&0xffffffffL;}
    public int size(){return chunks.size();}

    /** Reads every region file (a few seconds): call on a background thread. */
    public static MapSounds load(Path map)throws Exception {
        var out=new HashMap<Long,byte[]>(160_000);var radios=new ArrayList<Radio>();var wanted=new HashMap<Integer,String>();
        for(var e:SceneRegistry.load(map.resolve("registry.json")).ids().entrySet())if(RADIOS.contains(e.getValue().name()))wanted.put(e.getKey(),e.getValue().name());
        try(var files=Files.newDirectoryStream(map.resolve("region"),"r.*.szr")){for(Path file:files){
            String[] p=file.getFileName().toString().split("\\.");if(p.length!=4)continue;int rx=Integer.parseInt(p[1]),rz=Integer.parseInt(p[2]);
            try(FileChannel channel=FileChannel.open(file,StandardOpenOption.READ)){RegionTerrain.regionHeader(channel,rx,rz);
                for(int index=0;index<1024;index++){byte[] record=RegionTerrain.recordAt(file.getParent(),channel,rx,rz,index);if(record==null)continue;var scene=RegionTerrain.capturedSceneChannels(record);byte[] list=scene.mesh();
                    for(var objects:List.of(scene.objects(),scene.containerObjects()))for(byte[] frame:objects){String asset=wanted.get(ByteBuffer.wrap(frame).getShort()&65535);if(asset!=null){var o=new SceneObject(asset,frame);radios.add(new Radio(asset,o.x(),o.y(),o.z()));}}
                    if(ByteBuffer.wrap(list).getInt(8)>0)out.put(key(rx*32+index%32,rz*32+index/32),Arrays.copyOfRange(list,8,list.length));}
            }
        }}
        return new MapSounds(out,List.copyOf(radios));
    }
    /** i32 n and the points, as on the wire. */
    public byte[] raw(long chunk){byte[] found=chunks.get(chunk);return found==null?new byte[4]:found.clone();}
    public List<Point> points(long chunk){
        byte[] found=chunks.get(chunk);if(found==null)return List.of();var in=ByteBuffer.wrap(found);int n=in.getInt(),cx=(int)(chunk>>32),cz=(int)chunk;var out=new ArrayList<Point>(Math.min(n,4096));
        for(int i=0;i<n;i++){int x=in.get()&255,y=in.get()&255,z=in.get()&255,group=0,shift=0,b;do{b=in.get();group|=(b&127)<<shift;shift+=7;}while((b&128)!=0);out.add(new Point(group,cx*16+x/16.0,y,cz*16+z/16.0));}
        return out;
    }
    /** Is one of these groups within this horizontal distance? */
    public boolean near(Set<Integer> groups,double x,double z,double radius){
        int x0=(int)Math.floor((x-radius)/16),x1=(int)Math.floor((x+radius)/16),z0=(int)Math.floor((z-radius)/16),z1=(int)Math.floor((z+radius)/16);
        for(int cx=x0;cx<=x1;cx++)for(int cz=z0;cz<=z1;cz++)for(var p:points(key(cx,cz)))if(groups.contains(p.group())&&Math.hypot(p.x()-x,p.z()-z)<=radius)return true;
        return false;
    }
}
