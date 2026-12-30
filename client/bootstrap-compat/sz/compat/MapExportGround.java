package sz.compat;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import sz.compat.MapExportGlb.Texture;

/** Optional four-way ground splats. Only meshes with an explicit atlas
 * contract use the spare vertex bits. Ordinary terrain, paint and water
 * retain the native exporter path. */
final class MapExportGround {
    static final String DESCRIPTOR = "/META-INF/bscpcraft/terrain-mix-v1.txt";
    private final Map<Integer,Integer> types = new LinkedHashMap<>();
    private final List<int[]> tiles = new ArrayList<>();
    private final List<String> names = new ArrayList<>();
    private boolean mixed;

    static MapExportGround open(Map<Integer,String> layers) throws IOException {
        try (InputStream input = MapExportGround.class.getResourceAsStream(DESCRIPTOR)) {
            if (input == null) return null;
            return new MapExportGround(new String(input.readAllBytes(), StandardCharsets.UTF_8),layers);
        }
    }

    MapExportGround(String descriptor, Map<Integer,String> layers) throws IOException {
        var ids = new HashMap<String,Integer>();
        layers.forEach((key,name) -> ids.put(name,key));
        for (String line : descriptor.lines().toList()) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length!=3) throw new IOException("Некорректная палитра рельефа");
            int side = Integer.parseInt(fields[0]), stride = Integer.parseInt(fields[1]);
            if (side<1 || side>8 || stride<side || stride>64) throw new IOException("Размер тайла рельефа");
            int[] layersByTile = new int[side*side];
            for (int j=0;j<layersByTile.length;j++) {
                String name = fields[2]+"/"+(j/side*stride+j%side);
                Integer layer = ids.get(name);
                if (layer==null || types.put(layer,tiles.size())!=null)
                    throw new IOException("Не найден уникальный слой рельефа " + name);
                layersByTile[j]=layer;
            }
            tiles.add(layersByTile);
            names.add(fields[2]);
        }
        if (tiles.size()!=11) throw new IOException("Неполная палитра рельефа");
    }

    // Only the three paving materials preserve an original tile override.
    int profile(int layer, ByteBuffer source, int p, int stride) {
        int flags = source.getShort(p+6) & 0x7000;
        if ((flags & 0x1000)!=0 || flags==0) return 0;
        Integer kind = types.get(layer);
        if (kind==null) return 0;
        for (int i=0;i<4;i++,p+=stride) {
            int mask = source.getInt(p+20) & 8191;
            if ((source.getShort(p+6)&0x7000)!=flags || mask==0 || Integer.bitCount(mask)>4) return 0;
        }
        return (flags >>> 13) | (kind>=6 && kind<=8 ? (kind-5)<<2 : 0);
    }

    void observe(ByteBuffer source, int stride, Set<Integer> pending) {
        if (mixed) return;
        for (int p=0; p<source.limit(); p+=4*stride) {
            if (profile(source.getShort(p+24)&65535,source,p,stride)!=0) { mixed=true; break; }
        }
        if (mixed) pending.addAll(types.keySet());
    }

    // Keep an exact sum of 255 after quantizing the 63 native steps. One
    // vertex fits in four glTF RGBA attributes, including biome modulation.
    static void vertex(ByteBuffer source, int p, byte[] result, int offset) {
        Arrays.fill(result,offset,offset+13,(byte)0);
        int word=source.getInt(p+20), mask=word & 8191, shares=word>>>13, left=63, last=255;
        while (mask!=0) {
            int index=Integer.numberOfTrailingZeros(mask);
            mask&=mask-1;
            left -= mask==0 ? left : Math.min(left, shares & 63);
            shares >>>= 6;
            int next=(left*255+31)/63;
            result[offset+index]=(byte)(last-next);
            last=next;
        }
        int scale = 1 << (source.get(p+7)&3);
        for (int i=0;i<3;i++) result[offset+13+i]=(byte)Math.min(255,(source.get(p+8+i)&255)*scale);
    }

    void collect(Map<Integer,Texture> textures, MapExportSpool spool, Map<String,Object> frame,
                 Map<String,byte[]> images) throws IOException {
        if (!mixed) return;
        var layers = new ArrayList<Object>();
        for (int i=0; i<tiles.size(); i++) {
            int[] ids=tiles.get(i);
            int side=(int)Math.sqrt(ids.length);
            Texture sample=textures.get(ids[0]);
            int w=sample.width(),h=sample.height(), row=w*side*4;
            byte[] data=new byte[Math.multiplyExact(row,h*side)];
            for (int k=0;k<ids.length;k++) {
                Texture t=textures.get(ids[k]);
                if (t.width()!=w || t.height()!=h) throw new IOException("Разное разрешение тайлов "+names.get(i));
                var source=spool.read(t.rgba());
                for (int y=0;y<h;y++) source.get(data,(k/side*h+y)*row+k%side*w*4,w*4);
            }
            String key="ground-"+i;
            images.put(key,data);
            layers.add(Map.of("key",key,"name",names.get(i),"width",w*side,"height",h*side,"side",side));
        }
        frame.put("groundMix",layers);
    }
}
