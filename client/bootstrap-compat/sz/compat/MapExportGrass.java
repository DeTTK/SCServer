package sz.compat;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import static sz.compat.MapExport.call;
import static sz.compat.MapExport.field;

/** Grass is emitted by the section mesher separately from block draws.
 * Snapshot the pre-cull records, never the transient visible LOD buffers. */
final class MapExportGrass {
    static final int STRIDE = 20;
    record Section(int x, int z, MapExportSpool.Slice data) {}
    final List<Section> sections = new ArrayList<>();
    MapExportObjects.Mesh mesh;
    int texture;
    private Object ref;
    private long started;

    void capture(Object cellMesh, int x, int z, MapExportSpool snapshot) throws Exception {
        byte[] points = (byte[])field(cellMesh, "goto");
        if (points == null || points.length == 0) return;
        if (points.length % STRIDE != 0) throw new IllegalStateException("Неверный формат точек травы");
        sections.add(new Section(x, z, snapshot.append(ByteBuffer.wrap(points))));
        if (ref == null) {
            Object renderer = Class.forName("1729636371").getField("finally").get(null);
            ref = ((Object[])field(renderer, "this"))[0];
            call(ref, "byte", "java.lang.Object");
        }
    }

    boolean pending(MapExport.Capture capture) throws Exception {
        if (ref == null || mesh != null) return false;
        Object model = call(ref, "byte", "java.lang.Object");
        Object library = call(field(ref, "if"), "byte", "java.lang.Object");
        if (model == null || library == null) {
            if (started == 0) started = System.nanoTime();
            if (System.nanoTime() - started > 15_000_000_000L)
                throw new IllegalStateException("Не загрузилась модель травы LOD 0");
            return true;
        }
        var materials = (Map<?,?>)call(library, "continue", "java.util.Map");
        Object material = materials.get("lod_0");
        Object[] parts = (Object[])field(model, "implements");
        if (material == null || parts.length != 1) throw new IllegalStateException("Неизвестный формат травы LOD 0");
        Object path = ((Object[])field(material, "h"))[0];
        Object sampler = ((Object[])field(material, "transient"))[0];
        texture = capture.objects.registerTexture(path, sampler);
        mesh = MapExportObjects.readMesh(field(parts[0], "short"), capture, MapExportObjects.VertexMask.NONE, true);
        return false;
    }

    // Some slopes emit the exact same tuft three times. Include every
    // attribute in the key: distinct slope/light variants must survive.
    static ByteBuffer unique(ByteBuffer points) {
        if (points.remaining() % STRIDE != 0) throw new IllegalArgumentException("Неверный формат точек травы");
        var seen = new HashSet<ByteBuffer>();
        ByteBuffer result = ByteBuffer.allocate(points.remaining()).order(points.order());
        for (int i = points.position(); i < points.limit(); i += STRIDE) {
            ByteBuffer key = points.slice(i, STRIDE);
            if (seen.add(key)) result.put(key.duplicate());
        }
        return result.flip();
    }

    private static float smooth(float t) {
        return t*t*(3-2*t);
    }

    private static float random(float x, float z) {
        float v = (float)Math.sin(x*12.9898f + z*4.1414f)*43758.5453f;
        return v - (float)Math.floor(v);
    }

    private static float noise(float x, float z) {
        float i = (float)Math.floor(x), j = (float)Math.floor(z);
        float u = smooth(x-i), v = smooth(z-j);
        float a = random(i,j)*(1-u) + random(i+1,j)*u;
        float b = random(i,j+1)*(1-u) + random(i+1,j+1)*u;
        float r = a*(1-v)+b*v;
        return r*r;
    }

    // One world-space record -> local glTF TRS + shader attributes.
    // Noise is evaluated before rebasing, so adjoining exports match.
    static void decode(ByteBuffer data, MapExportGlb.Bounds bounds, float[] out) {
        float x = data.getFloat(), y = data.getFloat(), z = data.getFloat();
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z))
            throw new IllegalArgumentException("Некорректная позиция травы");
        out[0] = x-bounds.x();
        out[1] = y;
        out[2] = z-bounds.z();
        int block = data.get() & 255, sky = data.get() & 255;
        double rx = ((data.get() & 255)/255.0-.5)*Math.PI*2;
        double rz = ((data.get() & 255)/255.0-.5)*Math.PI*2;
        double yaw = Math.toRadians(90+noise(-20*x,-20*z)*11810);
        // Vertex shader rotates Y, then Z, then X.
        double sx = Math.sin(rx/2), cx = Math.cos(rx/2), sz = Math.sin(rz/2), cz = Math.cos(rz/2);
        double sy = Math.sin(yaw/2), cy = Math.cos(yaw/2);
        out[3] = (float)(sx*cz*cy-cx*sz*sy);
        out[4] = (float)(cx*cz*sy-sx*sz*cy);
        out[5] = (float)(cx*sz*cy+sx*cz*sy);
        out[6] = (float)(cx*cz*cy+sx*sz*sy);
        float n = noise(x,z), m = noise(z,x);
        out[7] = out[9] = 2;
        out[8] = 3 + n*1.5f + smooth(Math.max(0, (.01f*noise(.45f*z,.45f*x)-.0025f)/.0225f));
        out[10] = (block+8)/256f;
        out[11] = 1-(sky+8)/256f;
        out[12] = 0;
        for (int i=13; i<16; i++) out[i] = (data.get() & 255)/255f;
        data.get(); // padding
        out[16] = .05f+m*.2f;
        out[17] = .025f+m*.1f+n*.05f;
        out[18] = -.05f;
        out[19] = (float)(-Math.sin(rz)*Math.cos(rx));
        out[20] = (float)(Math.cos(rz)*Math.cos(rx));
        out[21] = (float)Math.sin(rx);
    }
}
