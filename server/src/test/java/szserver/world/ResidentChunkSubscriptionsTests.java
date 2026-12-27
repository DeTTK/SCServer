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
        long[] clock={0};int limit=60;
        var chunks=new ResidentChunks<>(new Disk(),new Plain(),1000,limit,TimeUnit.SECONDS.toNanos(300),TimeUnit.SECONDS.toNanos(60),()->clock[0]);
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
        long mb=1L<<20;check(ResidentMapRuntime.Settings.mapBytes(512*mb,2048*mb)==512*mb&&ResidentMapRuntime.Settings.mapBytes(512*mb,1024*mb)==256*mb
            &&ResidentMapRuntime.Settings.mapBytes(512*mb,512*mb)==128*mb&&ResidentMapRuntime.Settings.mapBytes(200*mb,4096*mb)==200*mb,"map memory follows the server's memory");
        wanted.stop();System.out.println("PASS resident chunk subscriptions");
    }
    private static void run(ResidentChunks<byte[],byte[]> chunks,ResidentChunkSubscriptions<byte[],byte[]> wanted,Map<UUID,World.Vec> places,long[] clock)throws Exception{
        for(int i=0;i<400;i++){clock[0]+=TimeUnit.MILLISECONDS.toNanos(50);chunks.tick();wanted.players(places);wanted.tick(clock[0]);Thread.sleep(1);}
    }
}
