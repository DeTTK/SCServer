package szserver.net;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** A single short-lived, read-only view. Only the transport owner accesses this state. */
final class MapExportLease {
    static final String REQUEST = "szmods.bridge.MapExportRequest";
    static final String REPLY = "szmods.bridge.MapExportReply";
    static final int VERSION = 1, MAX_RADIUS = 8;
    static final int OK = 0, DENIED = 1, BUSY = 2, INVALID = 3;
    static final long LIFETIME = 15_000_000_000L;
    private static final long INTERVAL = 200_000_000L;

    private long until, next;
    private int x, z, radius;

    byte[] request(DataInputStream input, boolean editor, boolean busy, int playerRadius, long now) throws IOException {
        if (input.available() != 14) return null;
        int version = input.readUnsignedByte(), id = input.readInt();
        int cx = input.readInt(), cz = input.readInt(), r = input.readUnsignedByte();
        int status = OK;
        if (version != VERSION || r > MAX_RADIUS ||
                Math.abs((long) cx) + r > ChunkWindow.MAX_RADIUS ||
                Math.abs((long) cz) + r > ChunkWindow.MAX_RADIUS) {
            status = INVALID;
        } else if (r == 0) {
            clear();
            return null;
        } else if (next != 0 && now - next < 0) {
            return null;
        } else {
            next = now + INTERVAL;
            if (!editor) status = DENIED;
            else if (busy) status = BUSY;
            else {
                x = cx;
                z = cz;
                radius = r;
                until = now + LIFETIME;
            }
        }
        if (status != OK) clear();
        return ByteBuffer.allocate(10).put((byte) VERSION).putInt(id).put((byte) status).putInt(playerRadius).array();
    }

    void clear() { radius = 0; }

    boolean active(long now) {
        if (radius != 0 && now - until >= 0) clear();
        return radius != 0;
    }

    FpvView.Focus focus(ChunkWindow window, double[] position) {
        int cx = (int) Math.floor(position[0] / 16);
        int cz = (int) Math.floor(position[2] / 16);
        return new FpvView.Focus(cx, cz, window.focus(cx, cz, x, z, radius));
    }
}
