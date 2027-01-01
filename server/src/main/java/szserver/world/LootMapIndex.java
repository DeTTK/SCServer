package szserver.world;

import szserver.client.SceneAttributes;
import szserver.client.SceneNbt;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * All lootable objects placed in the map: scan of region/*.szr (about 8 s), then a cache file.
 * In this package because the region readers of RegionTerrain are package-private.
 */
public final class LootMapIndex {
    private static final int VERSION=5;
    /** Generator of a base where detectors and scanners are charged. */
    public static final String CHARGER="charger";
    private static final Set<String> KINDS=Set.of("lootable","collectible","keys/lootable_safe","mineable_object","personal_drop",CHARGER);
    /** Anomalies for Artefacts: captured = behaviour, preset = config id, empty = artefacts disabled. */
    public static final String ANOMALY="anomaly";
    /** Burning campfires, warm in a snowstorm. */
    public static final String FIRE="fire";
    /** captured = object state in the map ("" = none); empty = lootable flag bit 0; preset = dig preset; record = collectibles and reward boxes. */
    public record Spot(UUID id,String asset,String kind,float x,float y,float z,int chunkX,int chunkZ,String captured,boolean empty,String preset,byte[] record){
        public long chunk(){return ((long)chunkX<<32)|(chunkZ&0xffffffffL);}
        public double distance(double px,double py,double pz){double dx=x-px,dy=y-py,dz=z-pz;return Math.sqrt(dx*dx+dy*dy+dz*dz);}
        /** The same object at another place. */
        public Spot moved(UUID other,double nx,double ny,double nz){
            byte[] copy=new SceneObject(asset,record).shifted(other,nx-x,ny-y,nz-z).record();
            return new Spot(other,asset,kind,(float)nx,(float)ny,(float)nz,(int)Math.floor(nx/16),(int)Math.floor(nz/16),captured,empty,preset,copy);
        }
        /** The iron box somebody dug out here: the client lets only its owner open it. Null when this object cannot serve as a pattern. */
        public Spot dugBox(UUID other,double nx,double ny,double nz,String owner,long until){
            var object=new SceneObject("mining_box",moved(other,nx,ny,nz).record());if((SceneObject.prefix(record).flags()&0x200)!=0)return null;
            var settings=new LinkedHashMap<String,SceneNbt.Tag>();settings.put("Owner",SceneNbt.string(owner));settings.put("ExpiredAt",SceneNbt.number(4,until));
            byte[] own=object.configured(SceneNbt.write(new SceneNbt.Root("",settings))).record();
            return new Spot(other,"mining_box","mine_loot",(float)nx,(float)ny,(float)nz,(int)Math.floor(nx/16),(int)Math.floor(nz/16),"",false,"",own);
        }
        /** Text key of the waypoint on this reward box, "" = none. */
        public String title(){
            if(record.length==0)return "";
            try{var tag=SceneNbt.read(new SceneObject(asset,record).configuration()).values().get("WaypointTitle");if(tag==null||!(tag.value() instanceof Map<?,?> text)||!(text.get("key") instanceof SceneNbt.Tag key))return "";return String.valueOf(key.value());}
            catch(RuntimeException plain){return "";}
        }
        /** The same box with another waypoint text; unchanged if it has none. */
        public Spot titled(String key){
            if(title().isEmpty())return this;
            var object=new SceneObject(asset,record);var root=SceneNbt.read(object.configuration());var values=new LinkedHashMap<>(root.values());
            var text=new LinkedHashMap<String,SceneNbt.Tag>();for(var e:((Map<?,?>)root.values().get("WaypointTitle").value()).entrySet())text.put((String)e.getKey(),e.getKey().equals("key")?SceneNbt.string(key):(SceneNbt.Tag)e.getValue());
            values.put("WaypointTitle",new SceneNbt.Tag(10,text));
            return new Spot(id,asset,kind,x,y,z,chunkX,chunkZ,captured,empty,preset,object.configured(SceneNbt.write(new SceneNbt.Root(root.name(),values))).record());
        }
        /** Placed object with its network handle, for S2C 1860. */
        public byte[] wire(int handle){byte[] copy=record.clone();ByteBuffer.wrap(copy).putInt(SceneObject.prefix(copy).transformAt()-20,handle);return SceneHashWire.frame(asset,copy);}
    }
    private final Map<UUID,Spot> spots;private final Map<Long,List<Spot>> chunks=new HashMap<>();
    private final Map<String,Spot> templates=new HashMap<>();
    LootMapIndex(List<Spot> all){
        var byId=new HashMap<UUID,Spot>(all.size()*2);for(var s:all)if(byId.putIfAbsent(s.id(),s)==null)chunks.computeIfAbsent(s.chunk(),k->new ArrayList<>(4)).add(s);spots=Map.copyOf(byId);
        // Select a deterministic template during indexing, never scan the map on a kill.
        for(var s:spots.values())if(s.kind().equals("personal_drop")&&s.record().length>0){
            var object=new SceneObject(s.asset(),s.record());var m=object.affine();
            if(object.hasCullingReference()||!object.activation().condition().isEmpty()||!object.feedbackActive())continue;
            if(Math.abs(m[1])+Math.abs(m[3])+Math.abs(m[5])+Math.abs(m[7])<.01&&m[4]>.9&&m[4]<1.1)
                templates.merge(s.asset(),s,(a,b)->a.id().compareTo(b.id())<0?a:b);
        }
    }
    public Spot get(UUID id){return spots.get(id);}
    public List<Spot> chunk(long key){return chunks.getOrDefault(key,List.of());}
    public Collection<Spot> all(){return spots.values();}
    /** Names are game object assets; signal caches also use personal_drop and must never become den rewards. */
    public Spot template(String asset){return templates.get(asset);}
    /** Spots of one kind in a radius, nearest first. */
    public List<Spot> near(String kind,double x,double y,double z,double radius){
        var out=new ArrayList<Spot>();int r=(int)Math.ceil(radius/16),cx=(int)Math.floor(x/16),cz=(int)Math.floor(z/16);
        for(int dx=-r;dx<=r;dx++)for(int dz=-r;dz<=r;dz++)for(var s:chunk(((long)(cx+dx)<<32)|((cz+dz)&0xffffffffL)))if(s.kind().equals(kind)&&s.distance(x,y,z)<=radius)out.add(s);
        out.sort(Comparator.comparingDouble(s->s.distance(x,y,z)));return out;
    }

    /** map = folder with region/ and registry.json; cache may be null. Call on a background thread. */
    public static LootMapIndex load(Path map,Path cache)throws Exception{
        String key=fingerprint(map);
        if(cache!=null&&Files.isRegularFile(cache))try{var stored=read(cache,key);if(stored!=null)return new LootMapIndex(stored);}catch(IOException|RuntimeException damaged){/* rebuilt below */}
        var found=scan(map);if(cache!=null)write(cache,key,found);return new LootMapIndex(found);
    }
    private static String fingerprint(Path map)throws IOException{
        long bytes=0,newest=0;int files=0;try(var list=Files.newDirectoryStream(map.resolve("region"),"r.*.szr")){for(Path f:list){files++;bytes+=Files.size(f);newest=Math.max(newest,Files.getLastModifiedTime(f).toMillis());}}
        return VERSION+":"+files+":"+bytes+":"+newest+":"+Files.size(map.resolve("registry.json"));
    }
    private static List<Spot> scan(Path map)throws Exception{
        var names=SceneRegistry.load(map.resolve("registry.json")).ids();var out=new ArrayList<Spot>(26000);
        try(var files=Files.newDirectoryStream(map.resolve("region"),"r.*.szr")){for(Path file:files){
            String[] p=file.getFileName().toString().split("\\.");if(p.length!=4)continue;int rx=Integer.parseInt(p[1]),rz=Integer.parseInt(p[2]);
            try(FileChannel channel=FileChannel.open(file,StandardOpenOption.READ)){RegionTerrain.regionHeader(channel,rx,rz);
                for(int index=0;index<1024;index++){byte[] record=RegionTerrain.regionRecord(channel,index);if(record==null)continue;
                    var channels=RegionTerrain.capturedSceneChannels(record);int cx=rx*32+index%32,cz=rz*32+index/32;
                    for(byte[] frame:channels.objects())add(out,names,frame,cx,cz);for(byte[] frame:channels.containerObjects())add(out,names,frame,cx,cz);}
            }
        }}
        return out;
    }
    private static void add(List<Spot> out,Map<Integer,SceneRegistry.Definition> names,byte[] frame,int cx,int cz){
        var definition=names.get(ByteBuffer.wrap(frame).getShort()&65535);if(definition==null)return;var prefix=SceneObject.prefix(frame);
        String kind=SceneObject.behaviour(prefix,definition.behaviour());boolean anomaly=szserver.client.AnomalySettings.supported(kind);if(!KINDS.contains(kind)&&!anomaly&&!(kind.equals(FIRE)&&definition.name().startsWith("campfire")))return;
        var object=new SceneObject(definition.name(),frame);String state="",preset="";boolean empty=false;
        if(anomaly){
            try{var values=SceneNbt.read(object.configuration()).values();var drop=values.get("isArtefactDropDisabled");empty=drop!=null&&drop.value() instanceof Number n&&n.intValue()!=0;var id=values.get("overriddenPresetId");if(id!=null)preset=String.valueOf(id.value());}catch(RuntimeException plain){/* no settings */}
            out.add(new Spot(prefix.identity(),definition.name(),ANOMALY,object.x(),object.y(),object.z(),cx,cz,kind,empty,preset,new byte[0]));return;
        }
        try{state=SceneAttributes.objectState(object,kind,"");}catch(RuntimeException none){/* no attribute block */}
        if(kind.equals("lootable"))empty=(frame[prefix.behaviourAt()]&1)!=0;
        if(kind.equals("mineable_object")){var tag=SceneNbt.read(object.configuration()).values().get("PresetID");if(tag!=null)preset=String.valueOf(tag.value());}
        out.add(new Spot(prefix.identity(),definition.name(),kind,object.x(),object.y(),object.z(),cx,cz,state,empty,preset,kind.equals("collectible")||kind.equals("personal_drop")?frame.clone():new byte[0]));
    }
    private static void write(Path cache,String key,List<Spot> spots)throws IOException{
        Path next=cache.resolveSibling(cache.getFileName()+".tmp");
        try(var o=new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(next))))){o.writeUTF(key);o.writeInt(spots.size());
            for(var s:spots){o.writeLong(s.id().getMostSignificantBits());o.writeLong(s.id().getLeastSignificantBits());o.writeUTF(s.asset());o.writeUTF(s.kind());o.writeFloat(s.x());o.writeFloat(s.y());o.writeFloat(s.z());
                o.writeInt(s.chunkX());o.writeInt(s.chunkZ());o.writeUTF(s.captured());o.writeBoolean(s.empty());o.writeUTF(s.preset());o.writeInt(s.record().length);o.write(s.record());}}
        Files.move(next,cache,StandardCopyOption.REPLACE_EXISTING);
    }
    private static List<Spot> read(Path cache,String key)throws IOException{
        try(var in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(cache))))){if(!in.readUTF().equals(key))return null;int n=in.readInt();if(n<0||n>200_000)return null;var out=new ArrayList<Spot>(n);
            for(int i=0;i<n;i++){var id=new UUID(in.readLong(),in.readLong());String asset=in.readUTF(),kind=in.readUTF();float x=in.readFloat(),y=in.readFloat(),z=in.readFloat();int cx=in.readInt(),cz=in.readInt();String state=in.readUTF();boolean empty=in.readBoolean();String preset=in.readUTF();
                int size=in.readInt();if(size<0||size>65536)return null;byte[] record=new byte[size];in.readFully(record);out.add(new Spot(id,asset,kind,x,y,z,cx,cz,state,empty,preset,record));}
            return out;}
    }
}
