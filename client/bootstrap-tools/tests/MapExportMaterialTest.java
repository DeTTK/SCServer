package sz.compat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import static sz.compat.MapExportObjects.*;

public final class MapExportMaterialTest {
    private static final Color WHITE = new Color(1, 1, 1);
    private static final Color BLACK = new Color(0, 0, 0);

    private static ModelPart part(CapturedMesh mesh, int texture, boolean lit, Color emission) {
        Surface material = new Surface("surface", texture, 9, lit ? 11 : UNTEXTURED, null, null, null,
            WHITE, WHITE, lit ? WHITE : BLACK, "base", 1, 45, 1, 1, true, null, null, false, null, false, null);
        return new ModelPart(mesh, material, WHITE, emission, null);
    }

    private static CapturedMesh mesh(MapExportSpool spool, float u) throws Exception {
        return CapturedMesh.save(new Mesh(new float[]{0, 1, 0, 0, 1, 0, u, 1}, new int[]{0, 0, 0},
            new float[0], new float[0], new byte[0]), spool);
    }

    private static void check(MapExportSpool spool, ModelPart part, ModelPart other, boolean covered) throws Exception {
        if (MapExportGlb.coveredByEmission(part, List.of(part, other), spool) != covered)
            throw new AssertionError("Unexpected emissive layer selection");
    }

    private static void grass() {
        ByteBuffer b = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN);
        for (int i=0; i<3; i++) {
            b.putFloat(-31.5f).putFloat(57.65f).putFloat(17.25f);
            b.put((byte)16).put((byte)240).put((byte)127).put((byte)(i == 2 ? 110 : 109));
            b.put((byte)200).put((byte)195).put((byte)178).put((byte)0);
        }
        ByteBuffer unique = MapExportGrass.unique(b.flip());
        if (unique.remaining() != 40) throw new AssertionError("Only identical grass records may merge");
        float[] a = new float[22], shifted = new float[22];
        MapExportGrass.decode(unique, new MapExportGlb.Bounds(-32, 16, -16, 32), a);
        MapExportGrass.decode(b, new MapExportGlb.Bounds(-48, 0, 0, 48), shifted);
        if (a[0] != .5f || a[1] != 57.65f || a[2] != 1.25f || shifted[0] != 16.5f || shifted[2] != 17.25f
                || a[7] != 2 || a[8] < 3 || a[8] > 5.5 || a[9] != 2
                || a[10] != 24/256f || a[11] != 8/256f || a[13] != 200/255f || a[15] != 178/255f
                || Math.abs(a[3]*a[3] + a[4]*a[4] + a[5]*a[5] + a[6]*a[6] - 1) > .00001)
            throw new AssertionError("Grass position, rotation, light or biome mismatch");
        for (int i=3; i<a.length; i++)
            if (!Float.isFinite(a[i]) || a[i] != shifted[i]) throw new AssertionError("Grass changed across tile origins");
        try {
            MapExportGrass.unique(ByteBuffer.allocate(19));
            throw new AssertionError("Truncated grass record accepted");
        } catch (IllegalArgumentException expected) {}
    }

    public static void main(String[] args) throws Exception {
        grass();
        if (MapExport.textureRows(4096, 4096) != 256 || MapExport.textureRows(512, 3) != 3
                || MapExport.textureRows(3000, 450) % 4 != 0)
            throw new AssertionError("Texture readback exceeded the native buffer budget");
        float[] water = MapExportWater.linear(0xff0080);
        if (water[0] != 1 || water[1] != 0 || Math.abs(water[2] - .21952) > .00001)
            throw new AssertionError("Block water must be linearized once in RGB order");
        float[] crown = leafCenter(new float[]{1, 2, 1, 0, 0, 0, 0, 0, 3, 6, 1, 0, 0, 0, 0, 0});
        float[] placement = {0, 0, -1, 0, 0, 2, 0, 0, 1, 0, 0, 0, 1, 57, -1.5f, 1};
        if (cell(placement, crown, 0) != 2 || cell(placement, crown, 1) != 65 || cell(placement, crown, 2) != -4)
            throw new AssertionError("Leaf light must follow the transformed crown, not the root");
        Object first = new Object();
        if (lodZero(new Object[]{first, new Object(), new Object()}) != first
                || lodZero(new Object[0]) != null || lodZero(new Object[]{null, first}) != null)
            throw new AssertionError("Export must never substitute a distant LOD");
        float[] diffuse = {1.16f, 1.05f, .9f};
        if (!materialColor(diffuse, true).equals(new Color(1.16f, 1.05f, .9f))
                || !materialColor(diffuse, false).equals(new Color(1, 1, .9f)))
            throw new AssertionError("Leaf albedo lost its linear gain");
        if (!useTreeMask(true, false) || useTreeMask(true, true)
                || useTreeMask(false, true) || useTreeMask(false, false))
            throw new AssertionError("The biome override must take precedence over a painted tree");
        if (!paletteColor(0xff804020).equals(new Color(.5f, .25f, .125f)))
            throw new AssertionError("Native biome palette scaling");
        float[] weights = MapExportCycles.gradeWeights(new float[]{.4f, .3f, 0f, 0f});
        if (weights.length != 3 || Math.abs(weights[0] - .5f) > 1e-6f || Math.abs(weights[2] - .1f) > 1e-6f)
            throw new AssertionError("Native colour table blending");
        var alpha = java.nio.ByteBuffer.allocate(8);
        if (MapExportGlb.hasCutout(alpha)) throw new AssertionError("Empty alpha");
        alpha.put(3, (byte)255);
        if (!MapExportGlb.hasCutout(alpha)) throw new AssertionError("Missing coverage");
        alpha.put(7, (byte)254);
        if (MapExportGlb.hasCutout(alpha)) throw new AssertionError("Opaque block");
        try (var spool = MapExportSpool.create(Path.of(System.getProperty("java.io.tmpdir"), "test.glb"))) {
            var data = java.nio.ByteBuffer.wrap(new byte[]{1, 2, 12, 24, 48, 0, 3, 5, 6, (byte)255});
            byte[] shade = treeShade(data, 2, 2);
            if (shade[0] != 0 || shade[1] != -1) throw new AssertionError("Tree wind weights leaked into shading");
            var tree = new Mesh(new float[16], new int[]{0, 1, 0}, new float[8], new float[4], shade);
            if (!java.util.Arrays.equals(CapturedMesh.save(tree, spool).read(spool).shade(), shade))
                throw new AssertionError("Tree lighting lost during capture");
            var a = mesh(spool, 0);
            var b = mesh(spool, 0);
            for (var color : List.of(BLACK, new Color(1, .035f, 0))) {
                var base = part(a, 2, false, color);
                var lit = part(b, 2, true, color);
                check(spool, base, lit, true);
                check(spool, lit, base, false);
                check(spool, base, part(b, 3, true, color), false);
                check(spool, base, part(mesh(spool, 1), 2, true, color), false);
                check(spool, base, part(b, 2, false, color), false);
            }
        }
        System.out.println("Map emissive layers: PASS");
    }
}
