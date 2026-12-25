package szserver.net;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Air chunks for the Rust client. It completes a chunk only when all eight neighbours have arrived, so the outer chunks of the
 * map would stay empty. The record is an air chunk of the map with other coordinates.
 */
final class VoidChunks {
    private VoidChunks(){}
    private static final byte[] AIR=HexFormat.of().parseHex("ffffff96fffffebf010000001f0000000004f36f1935e180ec24a2e115bfbf45b30000f1000000001f28b52ffd6004f0ad000028020200ff0004100000aaf03dfef8fe9ded037b1b00010100000000ffffff96fffffebf00000000");
    static UUID revision(int x,int z){return UUID.nameUUIDFromBytes(("void:"+x+":"+z).getBytes(StandardCharsets.US_ASCII));}
    static byte[] record(int x,int z){
        byte[] out=AIR.clone();UUID id=revision(x,z);
        ByteBuffer.wrap(out).putInt(0,x).putInt(4,z).putLong(17,id.getMostSignificantBits()).putLong(25,id.getLeastSignificantBits()).putInt(out.length-12,x).putInt(out.length-8,z);
        return out;
    }
    static byte[] frame(int x,int z){return GamePackets.terrainChunk(record(x,z));}
}
