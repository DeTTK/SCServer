package szserver.world;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Sky light of the captured map: 15 under the open sky, 0 deep inside. Chunks are read on an own thread. */
public final class SkyLight implements AutoCloseable {
    private static final int CHUNKS=256;
    private static final byte[][] ABSENT=new byte[0][];
    private final Path root;
    private final ExecutorService reader=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"sky-light");t.setDaemon(true);return t;});
    private final Map<Long,byte[][]> chunks=new LinkedHashMap<>(64,.75f,true){@Override protected boolean removeEldestEntry(Map.Entry<Long,byte[][]> oldest){return size()>CHUNKS;}};
    private final Set<Long> asked=new HashSet<>();
    private volatile long errors;
    /** regions = folder of the r.x.z.szr files. */
    public SkyLight(Path regions){root=regions;}

    /** 0..15, or -1 while the chunk is being read or when the map has nothing there. */
    public int at(double x,double y,double z){
        int bx=(int)Math.floor(x),by=(int)Math.floor(y),bz=(int)Math.floor(z);
        if(by>255)return 15;if(by<0)return 0;
        byte[][] sky;long key=(long)Math.floorDiv(bx,16)<<32|Math.floorDiv(bz,16)&0xffffffffL;
        synchronized(chunks){
            sky=chunks.get(key);
            if(sky==null){if(asked.size()<16&&asked.add(key))try{reader.execute(()->load(key));}catch(RejectedExecutionException closed){asked.remove(key);}return -1;}
        }
        if(sky==ABSENT)return -1;
        byte[] section=sky[by>>4];if(section==null)return 15;
        int cell=(by&15)<<8|Math.floorMod(bz,16)<<4|Math.floorMod(bx,16);
        return section[cell>>1]>>>(cell&1)*4&15;
    }
    private void load(long key){
        byte[][] found=ABSENT;
        try{found=read((int)(key>>32),(int)key);}catch(Exception unreadable){errors++;}
        synchronized(chunks){asked.remove(key);chunks.put(key,found);}
    }
    byte[][] read(int cx,int cz)throws Exception{
        int rx=Math.floorDiv(cx,32),rz=Math.floorDiv(cz,32);byte[] record;Path file=root.resolve("r."+rx+"."+rz+".szr");int index=Math.floorMod(cz,32)*32+Math.floorMod(cx,32);
        if(!Files.exists(file))return ABSENT;
        try(FileChannel channel=FileChannel.open(file,StandardOpenOption.READ)){RegionTerrain.regionHeader(channel,rx,rz);record=RegionTerrain.recordAt(root,channel,rx,rz,index);}
        if(record==null)return ABSENT;
        int mask=ByteBuffer.wrap(record).getInt(9),count=Integer.bitCount(mask&65535),at=count*8192;byte[] raw=TilePayload.raw(record);var out=new byte[16][];
        for(int section=0;section<16;section++)if((mask>>section&1)!=0){out[section]=Arrays.copyOfRange(raw,at,at+2048);at+=2048;}
        return out;
    }
    public Map<String,Object> status(){synchronized(chunks){return Map.of("chunks",chunks.size(),"errors",errors);}}
    @Override public void close(){reader.shutdownNow();}
}
