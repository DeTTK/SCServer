package sz.compat;

import java.nio.file.Path;
import java.util.List;
import static sz.compat.MapExportObjects.*;

public final class MapExportMaterialTest {
    private static final Color WHITE = new Color(1, 1, 1);
    private static final Color BLACK = new Color(0, 0, 0);

    private static ModelPart part(CapturedMesh mesh, int texture, boolean lit, Color emission) {
        Surface material = new Surface("surface", texture, 9, lit ? 11 : UNTEXTURED, null, null, null,
            WHITE, WHITE, lit ? WHITE : BLACK, "base", 1, 45, 1, 1, true, null, null, false, null);
        return new ModelPart(mesh, material, WHITE, emission, null);
    }

    private static CapturedMesh mesh(MapExportSpool spool, float u) throws Exception {
        return CapturedMesh.save(new Mesh(new float[]{0, 1, 0, 0, 1, 0, u, 1}, new int[]{0, 0, 0},
            new float[0], new float[0]), spool);
    }

    private static void check(MapExportSpool spool, ModelPart part, ModelPart other, boolean covered) throws Exception {
        if (MapExportGlb.coveredByEmission(part, List.of(part, other), spool) != covered)
            throw new AssertionError("Unexpected emissive layer selection");
    }

    public static void main(String[] args) throws Exception {
        if (!paletteColor(0xff804020).equals(new Color(.5f, .25f, .125f)))
            throw new AssertionError("Native biome palette scaling");
        var alpha = java.nio.ByteBuffer.allocate(8);
        if (MapExportGlb.hasCutout(alpha)) throw new AssertionError("Empty alpha");
        alpha.put(3, (byte)255);
        if (!MapExportGlb.hasCutout(alpha)) throw new AssertionError("Missing coverage");
        alpha.put(7, (byte)254);
        if (MapExportGlb.hasCutout(alpha)) throw new AssertionError("Opaque block");
        try (var spool = MapExportSpool.create(Path.of(System.getProperty("java.io.tmpdir"), "test.glb"))) {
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
