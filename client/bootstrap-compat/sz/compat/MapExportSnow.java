package sz.compat;

import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import sz.compat.MapExportObjects.Color;
import sz.compat.MapExportObjects.SnowTint;
import static org.lwjgl.opengl.GL45.*;
import static sz.compat.MapExport.call;
import static sz.compat.MapExport.field;
import static sz.compat.MapExportGlb.Bounds;

/** Snapshot of the native snow pass. No client or GL access on the writer thread. */
record MapExportSnow(String resource, int width, int height, byte[] rgb, float[] tint, List<Box> exclusions) {
    // All coordinates here are local to the exported selection, in game (Y up) axes.
    record Box(float x, float y, float z, float dx, float dy, float dz) {
        float distance(float px, float py, float pz) {
            return Math.max(Math.abs(px - x) - dx, Math.max(Math.abs(py - y) - dy, Math.abs(pz - z) - dz));
        }
    }

    static boolean active() throws ReflectiveOperationException {
        // The per-draw toggle is restored as soon as the world pass ends. Read the
        // location and renderer settings instead, even when it isn't snowing.
        Class<?> snow = Class.forName("161960623");
        return (boolean)call(snow, "const", "boolean") && (boolean)call(snow, "do", "boolean");
    }

    static MapExportSnow capture(Bounds bounds) throws ReflectiveOperationException {
        if (!active()) return null;
        Class<?> renderer = Class.forName("1136466748");
        Object texture = renderer.getField("catch").get(null);
        int id = texture == null ? 0 : (int)call(texture, "default", "int");
        int width = glIsTexture(id) ? glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH) : 0;
        int height = width > 0 ? glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT) : 0;
        if (height <= 0) throw new IllegalStateException("Текстура снега ещё не загружена. Повторите экспорт.");
        byte[] rgb = MapExportSky.readRgb(id, Math.multiplyExact(width, Math.multiplyExact(height, 3)));
        Object color = renderer.getField("for").get(null);
        float[] tint = {(float)(double)field(color, "case"), (float)(double)field(color, "void"),
                        (float)(double)field(color, "import")};
        var boxes = new ArrayList<Box>();
        for (Object zone : (Object[])renderer.getField("new").get(null)) {
            Rectangle2D rect = (Rectangle2D)call(zone, "final", "java.awt.geom.Rectangle2D");
            if (rect.isEmpty()) continue;
            // Native rectangles hold centers and half sizes, not corners.
            float half = .5f * (float)call(zone, "enum", "float");
            boxes.add(new Box((float)(rect.getX() - bounds.x()), half - .5f, (float)(rect.getY() - bounds.z()),
                (float)rect.getWidth(), half, (float)rect.getHeight() - .5f));
        }
        return new MapExportSnow(String.valueOf(renderer.getField("abstract").get(null)),
            width, height, rgb, tint, List.copyOf(boxes));
    }

    void include(Map<String, Object> frame, Map<String, byte[]> images) {
        frame.put("snow", Map.of("resource", resource, "width", width, "height", height,
                                 "tint", tint, "exclusions", exclusions));
        images.put("snow", rgb);
    }

    static float clamp(float x) { return Math.min(1, Math.max(0, x)); }

    static float smooth(float x) {
        x = clamp(x);
        return x*x*(3 - 2*x);
    }

    static float sunlight(float sky) {
        return smooth((sky - .8f) / .15f);
    }

    // normalIn.w stores edge, bias, leaves, grass, cancellation and slope bits.
    // The native shader interpolates this mask independently of the mesh's snow factor.
    static float blockMask(int flags, float up, float sky) {
        if ((flags & 48) != 0 || up <= -.9f) return 0;
        boolean plants = (flags & 12) != 0;
        float value = sunlight(sky) * (.6f + .4f * smooth(up / .4f) + (flags & 1));
        if ((flags & 2) != 0 && sky >= .95f) value += .825f;
        return plants ? clamp(value + .75f) - .12f : clamp(value);
    }

    static float amount(float mask, float length) {
        if (mask < .5f) return 0;
        float f = clamp(2 * clamp((mask - .25f) * 1.35f) - length * 1.35f);
        return f*f*f;
    }

    // Portable glTF has no programmable surface pass. Share a small set of
    // albedo variants; keep the exact vertex inputs for the Cycles path.
    record Coat(int level, int plants) {
        float mask() { return level / 8f; }

        private static final Coat[] SLOPES = {new Coat(4, 0), new Coat(6, 0), new Coat(8, 0)};

        static Coat model(float mean) {
            return mean < .5f ? null : SLOPES[Math.round(mean * 4) - 2];
        }
    }

    private float visible(float x, float y, float z) {
        float amount = 1;
        for (Box zone : exclusions) amount = Math.min(amount, zone.distance(x, y, z));
        return amount <= .001f ? 0 : amount;
    }

    Coat block(float[][] quad) {
        float mask = 0;
        for (float[] v : quad) {
            float weight = visible(v[0], v[1], v[2]);
            if (((int)v[15] & 4) != 0) weight *= sunlight(.8f + v[14] * (v[12] - .8f));
            mask += v[13] * v[14] * weight;
        }
        return mask < 2 ? null : new Coat(Math.round(mask * 2), (int)quad[0][15] & 12);
    }

    // Only the vertical row and axis scales affect the orientation test.
    // Objects rotated around Y can still share all of their mesh data.
    record Exposure(float sky, float x, float y, float z, float sx, float sy, float sz, float[] placement) {
        float normal(float[] v, int i) {
            float nx = v[i+3], ny = v[i+4], nz = v[i+5];
            double length = Math.sqrt(sx*nx*nx + sy*ny*ny + sz*nz*nz);
            return length > 0 ? smooth((float)((x*nx + y*ny + z*nz) / length) / .4f) : 0;
        }
    }

    private static float lengthSquared(float[] t, int i) {
        return t[i]*t[i] + t[i+1]*t[i+1] + t[i+2]*t[i+2];
    }

    Exposure exposure(MapExportObjects.Instance instance) {
        float sky = sunlight(((instance.light() >> 20) & 15) / 15f);
        if (sky == 0) return null;
        float[] t = instance.transform();
        float sx = lengthSquared(t, 0), sy = lengthSquared(t, 4), sz = lengthSquared(t, 8);
        float[] placement = exclusions.isEmpty() ? null : t;
        if (t[1] == 0 && t[9] == 0 && Math.abs(sx-sy) + Math.abs(sz-sy) <= sy * .0001f)
            return new Exposure(sky, 0, Math.signum(t[5]), 0, 1, 1, 1, placement);
        return new Exposure(sky, t[1], t[5], t[9], sx, sy, sz, placement);
    }

    float[] modelMask(Exposure exposure, float[] vertices) {
        float[] mask = new float[vertices.length / 8];
        float[] t = exposure.placement;
        for (int i = 0; i < vertices.length; i += 8) {
            float value = exposure.sky * exposure.normal(vertices, i);
            if (value > 0 && t != null) {
                float x = vertices[i], y = vertices[i+1], z = vertices[i+2];
                value *= visible(t[0]*x + t[4]*y + t[8]*z + t[12],
                    t[1]*x + t[5]*y + t[9]*z + t[13], t[2]*x + t[6]*y + t[10]*z + t[14]);
            }
            mask[i/8] = value;
        }
        return mask;
    }

    private static final float[] LINEAR = new float[256];
    private static final int[] DISPLAY = new int[65536];
    private static final float[] BLUE = {.8f, .948f, 1};
    private static final float[] COOL = {.989f, 1.078f, 1.15f};
    static {
        for (int i = 0; i < LINEAR.length; i++) LINEAR[i] = (float)Math.pow(i / 255f, 2.2);
        for (int i = 0; i < DISPLAY.length; i++) DISPLAY[i] = (int)Math.round(255*Math.pow(i / 65535., 1/2.2));
    }

    private static int display(float value) {
        return DISPLAY[Math.round(65535 * clamp(value))];
    }

    // COLOR_0 cannot brighten a glTF texture. Fold the upper bound into
    // albedo once and interpolate the remaining, bounded multiplier per vertex.
    static float branchGain(SnowTint tint) {
        return Math.max(1, tint.color().max()) * COOL[2];
    }

    static float branchMask(SnowTint tint, int shade) {
        return tint.tree() ? shade / 255f : LINEAR[shade];
    }

    static void branchColor(SnowTint tint, int shade, float sky, boolean shaded, float[] out) {
        float mask = (float)Math.pow(branchMask(tint, shade), 1 / 2.2) * sky / 1.1f;
        float gain = (shaded ? shade / 255f : 1) / branchGain(tint);
        Color color = tint.color();
        out[0] = color.r(); out[1] = color.g(); out[2] = color.b();
        for (int i = 0; i < 3; i++)
            out[i] = clamp(gain * (1 + mask*(out[i]-1)) * (1 + sky*(COOL[i]-1)));
    }

    static void bakeBranch(BufferedImage image, SnowTint tint, Color diffuse) {
        float gain = branchGain(tint);
        int[] row = new int[image.getWidth()];
        for (int y = 0; y < image.getHeight(); y++) {
            image.getRGB(0, y, row.length, 1, row, 0, row.length);
            for (int x = 0; x < row.length; x++) {
                int p = row[x];
                row[x] = (p & 0xff000000)
                    | (display(LINEAR[(p >> 16) & 255] * gain * diffuse.r()) << 16)
                    | (display(LINEAR[(p >> 8) & 255] * gain * diffuse.g()) << 8)
                    | display(LINEAR[p & 255] * gain * diffuse.b());
            }
            image.setRGB(0, y, row.length, 1, row, 0, row.length);
        }
    }

    private static float overlay(float a, float b) {
        return a < .5f ? 2*a*b : 1 - 2*(1-a)*(1-b);
    }

    void bake(BufferedImage image, Coat coat, Color diffuse) {
        // Model diffuse is linear; block albedo is still in display space.
        // The portable material uses the existing UVs to preserve all cutouts.
        boolean model = diffuse != null;
        boolean leaves = (coat.plants & 4) != 0, grass = (coat.plants & 8) != 0;
        float[] color = new float[3], scale = new float[3];
        for (int i = 0; i < 3; i++) scale[i] = model ? (float)Math.pow(tint[i], 2.2) : tint[i] / 255f;
        int w = image.getWidth(), h = image.getHeight();
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            int start = (int)((long)y * height / h) * width;
            for (int x = 0; x < w; x++) {
                int pixel = row[x], r = (pixel >> 16) & 255, g = (pixel >> 8) & 255, b = pixel & 255;
                color[0] = model ? LINEAR[r] * diffuse.r() : r / 255f;
                color[1] = model ? LINEAR[g] * diffuse.g() : g / 255f;
                color[2] = model ? LINEAR[b] * diffuse.b() : b / 255f;
                float length = (float)Math.sqrt(color[0]*color[0] + color[1]*color[1] + color[2]*color[2]);
                float blend = amount(coat.mask(), length);
                float lum = clamp(4 * (.2126f*color[0] + .7152f*color[1] + .0722f*color[2]));
                int sample = (start + (int)((long)x * width / w)) * 3;
                int result = pixel & 0xff000000;
                for (int i = 0; i < 3; i++) {
                    int value = Byte.toUnsignedInt(rgb[sample+i]);
                    float frost = (model ? LINEAR[value] : value) * scale[i], blue = lum * BLUE[i];
                    if (leaves) frost = .75f * overlay(blue, blue + blend * (frost - blue));
                    if (grass) frost *= .5f * (1 + blue);
                    float base = color[i] * (blend < .2f ? COOL[i] : 1);
                    float out = clamp(base + (frost - base) * blend);
                    result |= (model ? display(out) : Math.round(255 * out)) << (16 - 8*i);
                }
                row[x] = result;
            }
            image.setRGB(0, y, w, 1, row, 0, w);
        }
    }
}
