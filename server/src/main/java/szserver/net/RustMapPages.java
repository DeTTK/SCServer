package szserver.net;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * PacketFCLocationsMapPagesInfo (kit 1790, Rust 580), same layout in both clients. The client uses a page only when its id
 * equals the location variant id of PacketFCLocationInfo.
 */
public final class RustMapPages {
    /** folder: texture folder in assets/pda with a trailing slash ("map-nbolota/"); null = "map/". */
    public record Page(String id,float minX,float minZ,float maxX,float maxZ,String folder){
        public Page{
            if(id==null||id.isEmpty())throw new IllegalArgumentException("map_page_id");
            if(!(Float.isFinite(minX)&&Float.isFinite(minZ)&&Float.isFinite(maxX)&&Float.isFinite(maxZ)&&minX<maxX&&minZ<maxZ))
                throw new IllegalArgumentException("map_page_bounds");
            if(folder!=null&&!folder.endsWith("/"))throw new IllegalArgumentException("map_page_folder");
        }
    }
    private RustMapPages(){}

    /** One page over the whole map: regions x -22..17, z -11..10, 512 blocks each. */
    public static byte[] world(String locationVariantId){
        return pages(List.of(new Page(locationVariantId,-11264,-5632,9216,5632,null)));
    }

    /** Replaces pages sent earlier; the client's own pages stay. */
    public static byte[] pages(List<Page> pages){
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(pages.size());
            for(Page page:pages){
                out.writeUTF(page.id());
                out.writeFloat(page.minX());out.writeFloat(page.minZ());out.writeFloat(page.maxX());out.writeFloat(page.maxZ());
                out.writeBoolean(page.folder()==null); // 1 = absent
                if(page.folder()!=null)out.writeUTF(page.folder());
            }
        }catch(IOException impossible){throw new UncheckedIOException(impossible);}
        return bytes.toByteArray();
    }
}
