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
            WHITE, WHITE, lit ? WHITE : BLACK, "base", 1, 45, 1, 1, true, null, null, false, null, false, null, false, null);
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

    private static void snow() {
        if (MapExportSnow.blockMask(0, 1, 1) != 1 || MapExportSnow.blockMask(0, 0, 1) != .6f
                || MapExportSnow.blockMask(0, -1, 1) != 0 || MapExportSnow.blockMask(0, 1, .8f) != 0
                || MapExportSnow.blockMask(1, 0, 1) != 1 || MapExportSnow.blockMask(2, 0, 1) != 1
                || MapExportSnow.blockMask(16, 1, 1) != 0 || MapExportSnow.blockMask(32, 1, 1) != 0
                || MapExportSnow.blockMask(4, 1, 1) != .88f || MapExportSnow.blockMask(8, 1, 1) != .88f)
            throw new AssertionError("Native block snow mask");
        if (MapExportSnow.amount(.49f, 0) != 0 || MapExportSnow.amount(1, .1f) != 1
                || MapExportSnow.amount(1, 1.7f) != 0)
            throw new AssertionError("Snow exposure and albedo threshold");

        var box = new MapExportSnow.Box(5, 6, 7, 1, 2, 3);
        var snow = new MapExportSnow("test", 1, 1, new byte[]{(byte)205, (byte)221, (byte)251},
            new float[]{1, 1, 1}, List.of(box));
        float[][] quad = new float[4][16];
        for (float[] vertex : quad) vertex[13] = 1;
        if (snow.block(quad) != null) throw new AssertionError("Zero snow factor");
        for (float[] vertex : quad) vertex[14] = 1;
        if (snow.block(quad).mask() != 1) throw new AssertionError("Exposed block");
        for (float[] vertex : quad) vertex[15] = 4;
        if (snow.block(quad) != null) throw new AssertionError("Sheltered leaves");
        for (float[] vertex : quad) vertex[12] = 1;
        if (snow.block(quad).plants() != 4) throw new AssertionError("Exposed leaves");
        float[] transform = {0, 2, 0, 0, -1, 0, 0, 0, 0, 0, 1, 0, 5, 6, 7, 1};
        var instance = new Instance("rotated", transform, List.of(), -1, java.util.Map.of());
        float[] masks = snow.modelMask(snow.exposure(instance), new float[]{
            0, 0, 0, 1, 0, 0, 0, 0,    // excluded
            2, 0, 0, 1, 0, 0, 0, 0,    // local X points up
            2, 0, 0, 0, 1, 0, 0, 0,    // local Y is a wall
            1.25f, 0, 0, 1, 0, 0, 0, 0 // half a block past the exclusion
        });
        if (!java.util.Arrays.equals(masks, new float[]{0, 1, 0, .5f})
                || snow.exposure(new Instance("unlit", transform, List.of(), 12 << 20, java.util.Map.of())) != null)
            throw new AssertionError("Snow mask must follow instance lighting, orientation and exclusion boxes");
        var image = new java.awt.image.BufferedImage(2, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1, 0, 0x7f111111);
        snow.bake(image, MapExportSnow.Coat.model(1), WHITE);
        if ((image.getRGB(0, 0) >>> 24) != 0 || image.getRGB(1, 0) != 0x7fcdddfb)
            throw new AssertionError("Portable snow lost model tint or alpha coverage");
        var hook = new SnowTint(new Color(2, 3, 4), true);
        float[] rgb = new float[3];
        MapExportSnow.branchColor(hook, 128, 1, false, rgb);
        if (MapExportSnow.branchMask(hook, 128) != 128/255f
                || MapExportSnow.branchMask(new SnowTint(WHITE, false), 128) >= .25f
                || !(rgb[0] > 0 && rgb[0] < rgb[1] && rgb[1] < rgb[2] && rgb[2] <= 1))
            throw new AssertionError("Tree wind alpha and shader red masks have different encodings");
        MapExportSnow.bakeBranch(image, hook, WHITE);
        if ((image.getRGB(1, 0) >>> 24) != 127) throw new AssertionError("Winter foliage alpha");
    }

    private static void winterExport(MapExportSpool spool) throws Exception {
        // Exercise both export paths from the same raw quad. The visible GLB
        // needs a baked material, the Cycles input must keep the original atlas.
        var raw = ByteBuffer.allocate(4*30).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 4; ++i) {
            int v = 30*i;
            raw.putShort(v, (short)((i & 1)*256)).putShort(v+4, (short)((i >> 1)*256));
            raw.putInt(v+8, 0xf0ffffff).put(v+17, (byte)127).putShort(v+24, (short)1).putFloat(v+26, 1);
        }
        var draw = new MapExportGlb.Draw(0, 0, 0, 0, spool.append(raw));
        var layer = new MapExportGlb.Texture(1, 1, 0, spool.append(ByteBuffer.wrap(new byte[]{1, 1, 1, -1})), "block");
        var snow = new MapExportSnow("sample", 1, 1, new byte[]{-1,-1,-1}, new float[]{1,1,1}, List.of());
        var shape = CapturedMesh.save(new Mesh(new float[]{
            0,0,0, 0,1,0, 0,0, 1,0,0, 0,1,0, 1,0, 0,0,1, 0,1,0, 0,1,
            0,0,0, 0,-1,0, 0,0, 1,0,0, 0,-1,0, 1,0, 0,0,1, 0,-1,0, 0,1
        }, new int[]{0,2,1, 3,4,5}, new float[0], new float[0], new byte[0]), spool);
        float[] identity = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        var instance = new Instance("plate", identity, List.of(part(shape, 1, false, BLACK)), -1, java.util.Map.of());
        Path path = java.nio.file.Files.createTempFile("winter-test-", ".glb");
        try {
            for (boolean winter : new boolean[]{true, false}) for (boolean cycles : new boolean[]{true, false}) {
                var out = MapExportGlb.write(path, new MapExportGlb.Bounds(0, 0, 16, 16), 30, List.of(draw),
                    java.util.Map.of(1, layer), List.of(instance), new MapExportGrass(), List.of(), spool, cycles, winter ? snow : null);
                ByteBuffer file = ByteBuffer.wrap(java.nio.file.Files.readAllBytes(out.file())).order(ByteOrder.LITTLE_ENDIAN);
                String json = new String(file.array(), 20, file.getInt(12), java.nio.charset.StandardCharsets.UTF_8);
                if (out.triangles() != 4 || json.contains("\"_SNOW\"") != (winter && cycles)
                        || json.contains("surface snow 8") != (winter && !cycles) || json.contains("TEXCOORD_1") != cycles
                        || !json.contains("\"name\":\"surface\"") || json.contains("gameLightUV") != cycles)
                    throw new AssertionError("GLB snow encoding winter=" + winter + ", cycles=" + cycles);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(path);
        }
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

    private static void pages() throws Exception {
        if (MapExport.exposedSections(0) != 0 || MapExport.exposedSections(1) != 1
                || MapExport.exposedSections(0b0111_1001) != 0b0100_1001
                || MapExport.exposedSections(0b1110_0111) != 0b1010_0101
                || MapExport.exposedSections(0xffff) != 0x8001)
            throw new AssertionError("Wait for all visible bands, including the floor");
        var seen = new java.util.HashSet<MapExportSelection.Chunk>();
        var plan = new MapExportPlan(new MapExportSelection.Area(-330,-57,-282,-3));
        if (plan.total!=2695) throw new AssertionError("rectangle size");
        var first=plan.next();
        plan.split(first);
        int pageCount=0;
        for (var p=plan.next();p!=null;p=plan.next()) {
            if (p.radius()>8 || p.size()>225) throw new AssertionError("unbounded demand");
            pageCount++;
            for (int z=p.area().minZ();z<=p.area().maxZ();z++)
                for (int x=p.area().minX();x<=p.area().maxX();x++) {
                    var c=new MapExportSelection.Chunk(x,z);
                    if (!p.contains(c) || !seen.add(c) || !plan.area.includes(c)) throw new AssertionError("repeated page");
                    for (int i=-1;i<=1;i++) for (int j=-1;j<=1;j++)
                        if (!p.requested(new MapExportSelection.Chunk(x+i,z+j))) throw new AssertionError("missing border");
                }
        }
        if (seen.size()!=plan.total || pageCount!=19) throw new AssertionError("rectangle partition");
        Path list=java.nio.file.Files.createTempFile("export-area-", ".chunks");
        try {
            java.nio.file.Files.writeString(list,"\uFEFF# boundary\n-1 -1\n-1 -1\n0 0\n1 1\n\n-300 99\n");
            plan=new MapExportPlan(MapExportPlan.read(list));
            if (plan.total!=4) throw new AssertionError("duplicate columns");
            seen.clear();
            for (var p=plan.next();p!=null;p=plan.next()) {
                if (p.size()>1) {plan.split(p);continue;}
                if (p.shape().size()!=1 || !seen.addAll(p.shape())) throw new AssertionError("sparse split");
                var c=p.shape().iterator().next();
                if (!p.touches(c.x()*16+.1,c.z()*16+.3,c.x()*16+1.,c.z()*16+2.)
                        || p.touches(c.x()*16-2.,c.z()*16-3.,c.x()*16-.1,c.z()*16-.1))
                    throw new AssertionError("negative object footprint");
            }
            if (seen.size()!=4) throw new AssertionError("missing sparse column");
            for (String invalid : List.of("0","0 1 1","x 2","0 1\n-2 2f")) {
                java.nio.file.Files.writeString(list,invalid);
                try { MapExportPlan.read(list); throw new AssertionError("bad line"); }
                catch (java.io.IOException expected) {}
            }
        } finally {java.nio.file.Files.deleteIfExists(list);}
        for (int[] invalid : List.of(new int[0],new int[]{1},new int[]{Integer.MIN_VALUE,0})) {
            try { new MapExportPlan(invalid); throw new AssertionError("bounds"); }
            catch (IllegalArgumentException expected) {}
        }
    }

    private static void ground() throws Exception {
        var table = new java.util.LinkedHashMap<Integer,String>();
        var description = new StringBuilder();
        for (int i=0;i<11;i++) {
            description.append("1 1 layer").append(i).append('\n');
            table.put(100+i,"layer"+i+"/0");
        }
        for (int stride : new int[]{26,30}) {
            MapExportGround mix = new MapExportGround(description.toString(),table);
            var data = ByteBuffer.allocate(stride*4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i=0; i<4;i++) {
                int p=i*stride;
                data.putShort(p+6,(short)0x4000);
                data.putInt(p+20,1 | (1<<3) | (1<<7) | (1<<12) | 3<<13 | 20<<19 | 29<<25);
                data.put(p+8,(byte)193).put(p+9,(byte)250).put(p+10,(byte)99).putShort(p+24,(short)107);
            }
            if (mix.profile(107,data,0,stride)!=10 || mix.profile(101,data,0,stride)!=2 ||
                    mix.profile(93,data,0,stride)!=0) throw new AssertionError("ground profile");
            var rgba = new byte[16];
            MapExportGround.vertex(data,stride,rgba,0);
            int sum=0;
            for (int i=0;i<13;i++) sum += rgba[i]&255;
            if (sum!=255 || Math.abs((rgba[7]&255)-29*255./63)>1 || Math.abs((rgba[12]&255)-11*255./63)>1 ||
                    (rgba[13]&255)!=193 || (rgba[14]&255)!=250 || rgba[15]!=99)
                throw new AssertionError("ground weights or tint");
            var layers = new java.util.HashSet<Integer>();
            mix.observe(data,stride,layers);
            if (!table.keySet().equals(layers)) throw new AssertionError("missing connected tiles");
            data.putShort(6+3*stride,(short)0x5000);
            if (mix.profile(107,data,0,stride)!=0) throw new AssertionError("paint collision");
            data.putShort(6+3*stride,(short)0x4000).putInt(20+2*stride,0);
            if (mix.profile(107,data,0,stride)!=0) throw new AssertionError("empty palette");
        }
    }

    private static void blenderJob() throws Exception {
        String script=MapExportCycles.windowsBuild("Program Files/3D % Editor!/blender.exe");
        if (!script.contains("\"Program Files/3D %% Editor!/blender.exe\" --background")
                || !script.contains("--python \"%~dp0cycles.py\"") || !script.contains("--disable-autoexec"))
            throw new AssertionError("deferred scene assembly");
        for (String invalid : List.of("test\nline", "test\rline", "quote\"here")) {
            try { MapExportCycles.windowsBuild(invalid); throw new AssertionError("invalid Blender path"); }
            catch (java.io.IOException expected) {}
        }
    }

    public static void main(String[] args) throws Exception {
        blenderJob();
        pages();
        ground();
        grass();
        snow();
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
            winterExport(spool);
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
        System.out.println("Map emissive layers and seasonal export: PASS");
    }
}
