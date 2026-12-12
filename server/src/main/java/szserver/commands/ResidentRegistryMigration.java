package szserver.commands;

import com.google.gson.JsonObject;
import szserver.client.NativeResidentChunkCodec;
import szserver.persistence.Journal;
import szserver.util.Json;
import szserver.world.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Offline copy-on-write migration. Only the marker publishes the verified replacement. */
final class ResidentRegistryMigration {
    private ResidentRegistryMigration(){}

    static JsonObject stage(Path data,Path original,RegionTerrain terrain,JsonObject receipt,
                            Journal journal,SceneRegistry.Manifest target)throws Exception{
        String old=Json.text(receipt,"registry",64),binding=Json.text(receipt,"binding",4096);
        String world=terrain.identity();
        var next=receipt.deepCopy();
        next.addProperty("store",UUID.randomUUID().toString());
        next.addProperty("registry",target.digest());
        next.addProperty("sourceBinding",Objects.requireNonNull(terrain.checkpointBinding()));
        Path staging=PortableWorld.residentStore(data,next);
        var base=ResidentLegacyMap.originalBase(terrain);
        if(!Files.isRegularFile(original.resolve("head"),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("resident_registry_source_missing");
        try(var source=new RegionSnapshotStore(original,binding,base)){
            source.verifyPublished();
            try(var checked=ResidentMapBootstrap.load(source,data,world,old,journal)){
                if(checked.history().revision()!=source.publishedStateRevision())throw new IOException("resident_registry_revision");
            }
            Files.createDirectory(staging);
            try(var output=new RegionSnapshotStore(staging,binding,base)){
                copyChunks(source,output,terrain,old,target);
                copyState(source,output,old,target);
                output.sealMigration();
            }
            try(var output=new RegionSnapshotStore(staging,binding,base);
                var checked=ResidentMapBootstrap.load(output,data,world,target.digest(),journal)){
                output.verifyPublished();
                if(!output.savedChunks().equals(source.savedChunks()) || !output.stateIndex().equals(source.stateIndex())
                    || checked.history().revision()!=source.publishedStateRevision())throw new IOException("resident_registry_verify");
            }
            Path backup=data.resolve("resident-map-before-"+next.get("store").getAsString()+".json");
            Files.copy(data.resolve("resident-map.json"),backup);
            try(var file=FileChannel.open(backup,StandardOpenOption.WRITE)){file.force(true);}
            PortableWorld.syncDirectory(data);
            System.out.println("Verified scene registry migration "+old+" -> "+target.digest()
                +", saved chunks="+source.savedChunks().size()+", previous marker="+backup.getFileName());
        }
        return next;
    }

    private static void copyChunks(RegionSnapshotStore source,RegionSnapshotStore output,RegionTerrain terrain,
                                   String old,SceneRegistry.Manifest target)throws Exception{
        var batch=new ArrayList<ResidentChunks.Write>();
        long size=0;
        SceneTypeIds.Catalog dictionary=null;
        boolean lookedUp=false;
        for(var key:source.savedChunks()){
            var saved=source.load(key);
            byte[] raw=saved.bytes();
            if(!lookedUp && raw.length>=8 && java.nio.ByteBuffer.wrap(raw).getInt(4)==1){
                dictionary=terrain.previousCatalog(old);
                lookedUp=true;
            }
            byte[] bytes=NativeResidentChunkCodec.migrateRegistry(raw,dictionary,target.persistent());
            batch.add(new ResidentChunks.Write(key,saved.revision(),bytes));
            size+=bytes.length;
            if(size>=16*1024*1024){output.save(batch);batch.clear();size=0;}
        }
        if(!batch.isEmpty())output.save(batch);
    }

    private static void copyState(RegionSnapshotStore source,RegionSnapshotStore output,String old,
                                  SceneRegistry.Manifest target)throws Exception{
        // State pages carry their original revisions, including independently saved characters.
        Map<Long,List<String>> groups=new TreeMap<>();
        source.stateIndex().files().forEach((name,revision)->groups.computeIfAbsent(revision,k->new ArrayList<>()).add(name));
        for(var group:groups.entrySet()){
            var files=new ArrayList<ResidentChunks.StateFile>();
            for(String name:group.getValue()){
                byte[] raw=source.loadState(name).bytes();
                if(name.equals(ResidentOperationLog.WORLD))
                    raw=ResidentWorldMetadata.decode(raw,old,target).encode();
                else if(name.startsWith(ResidentOperationLog.PAGE))
                    raw=ResidentOperationLog.migratePage(raw,old,target);
                else if(name.equals(ResidentCommandCheckpoint.ROOT))
                    raw=ResidentCommandCheckpoint.migrateRegistry(raw,old,target.digest());
                files.add(new ResidentChunks.StateFile(name,raw));
            }
            output.save(List.of(),new ResidentChunks.StateDelta(group.getKey(),files,Set.of()));
        }
    }
}
