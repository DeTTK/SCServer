package szserver.world;

import java.util.*;
import java.util.concurrent.TimeUnit;

/** Players keep their terrain when distant places fill the memory. */
public final class ResidentChunkSubscriptionsTests {
    private static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);}
    private static final class Disk implements ResidentChunks.Storage {
        @Override public ResidentChunks.Saved load(ResidentChunks.Key key){return new ResidentChunks.Saved(0,new byte[1]);}
        @Override public void save(List<ResidentChunks.Write> chunks){}
        @Override public void close(){}
    }
    private static final class Plain implements ResidentChunks.Codec<byte[],byte[]> {
        @Override public byte[] decode(byte[] bytes){return bytes;}
        @Override public long residentBytes(byte[] chunk){return 1;}
        @Override public byte[] freeze(byte[] chunk){return chunk;}
        @Override public byte[] encode(byte[] snapshot){return snapshot;}
        @Override public void release(byte[] chunk){}
    }
    public static void main(String[] args)throws Exception{
        exercise(1000,60);exercise(60,1000);
        long mb=1L<<20;
        check(ResidentMapRuntime.Settings.mapBytes(512*mb,2048*mb)==512*mb&&ResidentMapRuntime.Settings.mapBytes(512*mb,1024*mb)==256*mb
            &&ResidentMapRuntime.Settings.mapBytes(512*mb,256*mb)==64*mb&&ResidentMapRuntime.Settings.mapBytes(512*mb,512*mb)==128*mb
            &&ResidentMapRuntime.Settings.mapBytes(200*mb,4096*mb)==200*mb,"map memory follows the server's memory");
        System.out.println("PASS resident chunk subscriptions");
    }
    private static void exercise(int entries,int bytes)throws Exception{
        long[] clock={0};int limit=Math.min(entries,bytes);
        var chunks=new ResidentChunks<>(new Disk(),new Plain(),entries,bytes,TimeUnit.SECONDS.toNanos(300),TimeUnit.SECONDS.toNanos(60),()->clock[0]);
        var wanted=new ResidentChunkSubscriptions<>(chunks,3,1000,8,8,TimeUnit.SECONDS.toNanos(1));
        UUID player=UUID.randomUUID(),near=ResidentChunkSubscriptions.distant("near"),far=ResidentChunkSubscriptions.distant("far");
        var places=new HashMap<UUID,World.Vec>(Map.of(near,new World.Vec(1000,60,0),far,new World.Vec(2000,60,0)));
        run(chunks,wanted,places,clock);
        check(wanted.ready(near)&&wanted.ready(far),"distant places are loaded while there is room");
        check((int)wanted.metrics().get("held")==50,"a distant place holds 5 x 5 chunks");
        places.put(player,new World.Vec(0,60,0));run(chunks,wanted,places,clock);
        check(wanted.ready(player),"the player gets all 49 chunks although 50 of 60 were taken");
        check((long)wanted.metrics().get("yielded")>=39,"the distant places made room");
        for(int i=0;i<3;i++)run(chunks,wanted,places,clock);
        check(wanted.ready(player),"and the player keeps them");
        // The existing player must yield distant terrain if two player windows no longer fit.
        UUID arriving=UUID.randomUUID();
        places.clear();places.put(player,new World.Vec(-.25,60,-.25));run(chunks,wanted,places,clock);
        places.put(arriving,new World.Vec(8192,60,8192));run(chunks,wanted,places,clock);
        for(int x=-2;x<=2;x++)for(int z=-2;z<=2;z++){
            check(wanted.held(new ResidentChunks.Key(-1+x,-1+z)),"lost ground under the first player");
            check(wanted.held(new ResidentChunks.Key(512+x,512+z)),"missing ground under a joining player");
        }
        check((int)wanted.metrics().get("held")<=limit,"resident cap");
        places.remove(player);run(chunks,wanted,places,clock);check(wanted.ready(arriving),"recovery after a player leaves");
        // A teleport while reads are pending must not retain stale pins or leave admission blocked.
        for(int i=1;i<=8;i++){
            places.put(arriving,new World.Vec(-512*i,60,512*i));wanted.players(places);wanted.tick(clock[0]);
        }
        run(chunks,wanted,places,clock);
        check(wanted.ready(arriving)&&!wanted.held(new ResidentChunks.Key(512,512)),"unblock after teleport");
        check((int)wanted.metrics().get("held")==49,"old loads released");
        wanted.stop();
        var stopped=chunks.shutdown();long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!stopped.isDone()&&System.nanoTime()<until){chunks.tick();Thread.sleep(1);}
        stopped.get(1,TimeUnit.SECONDS);
    }
    private static void run(ResidentChunks<byte[],byte[]> chunks,ResidentChunkSubscriptions<byte[],byte[]> wanted,Map<UUID,World.Vec> places,long[] clock)throws Exception{
        wanted.players(places);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        for(int i=0;i<300;i++){
            clock[0]+=TimeUnit.MILLISECONDS.toNanos(50);chunks.tick();wanted.tick(clock[0]);
            while((int)wanted.metrics().get("loading")>0){
                check(System.nanoTime()<until,"load timed out");Thread.sleep(1);chunks.tick();
            }
        }
    }
}
