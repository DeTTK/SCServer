package szserver.net;

import com.github.luben.zstd.Zstd;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** The native card editor loads its item collection together with the local storefront. */
final class ProfileCatalog {
    private static final byte[] STORE = """
        {"offers":{},"externalOfferElements":{},"campaigns":[],"displayedCurrencies":[],
         "tabs":[{"id":"local","type":"content","title":"Предложения","contentPages":[],"categories":[]}],"sequences":[],"previewAttentionRows":[],"personalOfferRuns":{}}
        """.getBytes(StandardCharsets.UTF_8);
    private static final byte[] COMPRESSED_STORE=Zstd.compress(STORE);
    private static final UUID REVISION=UUID.nameUUIDFromBytes(STORE);

    static byte[] reply(byte[] body,byte[] designs)throws IOException{
        if(body.length!=6)return null;
        var in=Wire.input(body);int sequence=in.readInt();
        int response=switch(in.readUnsignedShort()){
            case 43 -> 20; // unlocked card items
            case 82 -> 21; // earned achievement tags
            case 81 -> 50; // storefront definition
            case 99 -> 66; // purchase limits
            case 0 -> 72;  // currency inventory
            default -> -1;
        };
        if(response<0)return null;
        return Wire.dynamic("977073877",Wire.bytes(out->{
            out.writeInt(sequence);out.writeShort(response);
            switch(response){
                case 20 -> {out.writeInt(designs.length);out.write(designs);}
                case 50 -> {out.writeLong(REVISION.getMostSignificantBits());out.writeLong(REVISION.getLeastSignificantBits());
                    out.writeInt(COMPRESSED_STORE.length);out.write(COMPRESSED_STORE);}
                case 66 -> {out.writeBoolean(false);out.writeInt(0);}
                default -> out.writeInt(0);
            }
        }));
    }
    static byte[] subscription(int sequence){
        return Wire.dynamic("947953798",Wire.bytes(out->{
            out.writeInt(sequence);out.writeInt(0);out.writeInt(0);out.writeInt(0);out.writeBoolean(false);
        }));
    }
}
