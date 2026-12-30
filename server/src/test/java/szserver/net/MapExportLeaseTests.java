package szserver.net;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

public final class MapExportLeaseTests {
    private static long now = 15_000_000L;
    private static int seq;
    private static final MapExportLease lease = new MapExportLease();
    private static long key(int x,int z) { return ((long)x<<32) | (z&0xffff_ffffL); }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("export #"+seq);
    }
    private static DataInputStream body(int version, int x, int z, int r) {
        byte[] bytes=ByteBuffer.allocate(14).put((byte)version).putInt(++seq)
            .putInt(x).putInt(z).put((byte)r).array();
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }

    private static void request(int version,int x,int z,int r,boolean editor,boolean busy,int expected) throws Exception {
        now+=1_000_000_000L;
        byte[] message=lease.request(body(version,x,z,r),editor,busy,10,now);
        if (expected<0) { check(message==null); return; }
        var ack=ByteBuffer.wrap(message);
        check(ack.get()==1 && ack.getInt()==seq && ack.get()==expected && ack.getInt()==10 && !ack.hasRemaining());
        check(lease.active(now)==(expected==0));
    }

    private static Set<Long> demand(ChunkWindow window) {
        Set<Long> keys=new HashSet<>();
        for (int i=0;!window.exhausted();i++) {
            check(i<100);
            for (long key : window.claim(64)) {
                check(window.inside(key) && keys.add(key));
                window.delivered(key);
            }
        }
        check(window.outstanding()==0);
        return keys;
    }

    public static void main(String[] args) throws Exception {
        var window=new ChunkWindow(10,64);
        double[] pos={-12.5,75,31.99};
        request(1,-317,-15,2,false,false,MapExportLease.DENIED);
        request(1,-317,-15,2,true,true,MapExportLease.BUSY);
        request(2,0,0,8,true,false,MapExportLease.INVALID);
        request(1,0,0,9,true,false,MapExportLease.INVALID);
        request(1,Integer.MIN_VALUE,0,1,true,false,MapExportLease.INVALID);
        request(1,1,ChunkWindow.MAX_RADIUS,1,true,false,MapExportLease.INVALID);
        for (int size : new int[]{0,13,15})
            check(lease.request(new DataInputStream(new ByteArrayInputStream(new byte[size])),true,false,10,now)==null);
        request(1,-317,-15,8,true,false,0);
        check(lease.request(body(1,1,1,8),true,false,10,now)==null);
        var focus=lease.focus(window,pos);
        check(focus.x()==-1 && focus.z()==1 && focus.changed());
        check(window.radius()==10 && Arrays.equals(pos,new double[]{-12.5,75,31.99}));
        Set<Long> loaded=demand(window);
        check(loaded.size()==441+289 && loaded.contains(key(-325,-23)) && loaded.contains(key(9,11)));
        request(1,-317,-15,8,true,false,0);
        check(!lease.focus(window,pos).changed() && demand(window).isEmpty());
        request(1,-160,-30,1,true,false,0);
        check(lease.focus(window,pos).changed() && !window.inside(key(-317,-15)));
        check(demand(window).size()==9);
        check(lease.active(now+MapExportLease.LIFETIME-1) && !lease.active(now+MapExportLease.LIFETIME));
        FpvView.update(window,pos,null,false);
        check(!window.inside(key(-160,-30)) && window.inside(key(-1,1)));
        now+=MapExportLease.LIFETIME;
        request(1,-1,1,8,true,false,0);
        lease.focus(window,pos);
        check(demand(window).isEmpty());
        request(1,0,0,0,false,true,-1);
        check(!lease.active(now));
        System.out.println("Map export subscriptions, permissions, view changes and expiry: PASS");
    }
}
