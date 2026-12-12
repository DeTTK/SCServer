package szserver.world;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.security.MessageDigest;

/** Synthetic dense chunks and per-map codec identity; no private game assets. */
public final class MergedMapCompatibilityTests {
    private static String digest(Path path)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));}
    private static void registryChange()throws Exception{
        var old=new SceneRegistry.Definition(2,"tree","","",null);
        var moved=new SceneRegistry.Definition(19,"tree","","",null);
        var replacement=new SceneRegistry.Definition(2,"wall","","",null);
        var source=new SceneTypeIds.Catalog(Map.of(2,old));
        var target=new SceneRegistry.Manifest("new",Map.of(2,replacement,19,moved),
            Map.of("wall",replacement,"tree",moved),"b".repeat(64));
        byte[] frame=ByteBuffer.allocate(86).putShort((short)2).position(11).putLong(1).putLong(2).array();
        byte[] channels=new ScenePayload.Channels(List.of(frame),true,true,List.of(frame),new byte[0],new byte[12]).encode();
        byte[] envelope=ByteBuffer.allocate(16+9+channels.length).putInt(0x535a4e43).putInt(1)
            .putInt(9+channels.length).put(new byte[9]).put(channels).putInt(0).array();
        byte[] migrated=szserver.client.NativeResidentChunkCodec.migrateRegistry(envelope,source,target.persistent());
        byte[] record=Arrays.copyOfRange(migrated,12,migrated.length-4);
        var result=ScenePayload.parse(ScenePersistence.decodeRecord(record,target.persistent())).channels();
        for(byte[] value:List.of(result.objects().get(0),result.containerObjects().get(0))){
            if(ByteBuffer.wrap(value).getShort()!=19||!SceneObject.prefix(value).identity().equals(new UUID(1,2)))
                throw new AssertionError("scene remap");
        }
        try{szserver.client.NativeResidentChunkCodec.migrateRegistry(envelope,null,target.persistent());
            throw new AssertionError("unverified old registry");}catch(java.io.IOException expected){}
        try{szserver.client.NativeResidentChunkCodec.migrateRegistry(migrated,null,new SceneTypeIds.Catalog(Map.of(2,replacement)));
            throw new AssertionError("missing asset");}catch(IllegalArgumentException expected){}
        var data=ByteBuffer.allocate(512).putInt(0x535a574d).putInt(2);
        for(String text:List.of("world","a".repeat(64))){data.putInt(text.length());text.chars().forEach(c->data.putChar((char)c));}
        data.putLong(1).putLong(SceneCatalog.MAX_IDENTITIES).putInt(1).putLong(1).putLong(2)
            .putLong(0).put((byte)1).putInt(1).put((byte)0).putInt(4);
        for(char c:"tree".toCharArray())data.putChar(c);
        data.putInt(frame.length);
        int start=data.position();
        data.put(frame).put(new byte[9*4]);
        byte[] metadata=Arrays.copyOf(data.array(),data.position());
        var next=ResidentWorldMetadata.decode(metadata,"a".repeat(64),target);
        next.requireBinding("world",target.digest());
        if(ByteBuffer.wrap(next.encode()).getShort(start)!=19)throw new AssertionError("anchor remap");
    }
    public static void main(String[] args)throws Exception {
        registryChange();
        int count=9000;
        ByteBuffer b=ByteBuffer.allocate(4+20*count).putInt(count);
        for(int i=0;i<count;i++)b.put((byte)0).putInt(i%16).putInt(i/256).putInt(i/16%16).put((byte)0).putShort((short)0).putInt(0);
        if(TilePayload.decode(b.array(),0,0,0).size()!=count)throw new AssertionError("dense chunk");
        if(TilePayload.MAX_TILES!=65536||SceneCatalog.MAX_IDENTITIES!=2_000_000)throw new AssertionError("bounded map limits");
        try{TilePayload.decode(ByteBuffer.allocate(4).putInt(65537).array(),0,0,0);throw new AssertionError("tile limit");}catch(IllegalArgumentException expected){}
        Path tmp=Files.createTempDirectory("merged-map-contract-");
        try {
            Path map=tmp.resolve("map"),old=tmp.resolve("old");Files.createDirectories(map.resolve("region"));Files.createDirectories(old.resolve("region"));
            String registry="{\"format\":\"szserver.stalcraft-polymorphic-registry\",\"version\":1,\"build\":\"test\",\"entries\":[]}";
            Files.writeString(map.resolve("registry.json"),registry);Files.writeString(old.resolve("registry.json"),registry);
            Path global=tmp.resolve("codecs.json"),local=map.resolve("object-codecs.json");
            String codecs="{\"version\":1,\"target_build\":\"test\",\"entries\":[]}";Files.writeString(global,codecs);
            SceneRegistry legacy=new SceneRegistry(old,map.resolve("registry.json"),global);
            if(!legacy.checkpointIdentity().endsWith(digest(global)))throw new AssertionError("legacy fallback");
            Files.writeString(local,codecs+"\n");
            for(Path path:List.of(map,map.resolve("region")))if(!new SceneRegistry(path,map.resolve("registry.json"),global).checkpointIdentity().endsWith(digest(local)))throw new AssertionError("map-local codecs");
            if(!legacy.forMap(map).checkpointIdentity().endsWith(digest(local)))throw new AssertionError("map switch codecs");
            if(!legacy.checkpointIdentity().endsWith(digest(global)))throw new AssertionError("existing map changed");
            Files.writeString(local,codecs.replace("test","wrong"));
            try{new SceneRegistry(map,map.resolve("registry.json"),global);throw new AssertionError("wrong local codec accepted");}catch(java.io.IOException expected){}
            System.out.println("MergedMapCompatibilityTests PASS");
        }finally{try(var files=Files.walk(tmp)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
