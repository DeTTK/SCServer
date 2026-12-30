package sz.compat;

import com.google.gson.Gson;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import sz.compat.MapExportObjects.Channel;
import sz.compat.MapExportSnow.Coat;
import sz.compat.MapExportSnow.Exposure;
import sz.compat.MapExportObjects.Color;
import sz.compat.MapExportObjects.Paint;
import sz.compat.MapExportObjects.ModelPart;
import sz.compat.MapExportObjects.Surface;

final class MapExportGlb {
    private static final int TERRAIN_TILE_BLOCKS = 8 * MapExport.CHUNK;
    private static final int TERRAIN_BATCH_BYTES = 32 * 1024 * 1024;
    private static final long GLB_LIMIT = 0xffff_ffffL;
    private static final long BUFFER_TARGET = 1L << 30;
    record Bounds(int x, int z, int endX, int endZ) {}
    record Draw(int x, int y, int z, int pass, MapExportSpool.Slice bytes) {}
    record Texture(int width, int height, int internalFormat, MapExportSpool.Slice rgba, String resource) {}
    private record TerrainTile(int x, int z) {
        static TerrainTile containing(Draw draw, Bounds bounds) {
            return containing(draw.x, draw.z, bounds);
        }
        static TerrainTile containing(int originX, int originZ, Bounds bounds) {
            int x = bounds.x + Math.floorDiv(originX - bounds.x, TERRAIN_TILE_BLOCKS) * TERRAIN_TILE_BLOCKS;
            int z = bounds.z + Math.floorDiv(originZ - bounds.z, TERRAIN_TILE_BLOCKS) * TERRAIN_TILE_BLOCKS;
            return new TerrainTile(x, z);
        }
    }
    record TerrainPaint(Paint paint, Color light) {}
    record Material(int layer, int pass, TerrainPaint paint, Coat cover, int ground) {}
    private record ModelInstance(List<ModelPart> parts, Exposure exposure) {}
    private record LitPart(ModelPart part, Exposure exposure) {}
    record Result(Path file, long triangles, int textures, int sections, int objects, int skipped) {}

    static Set<Integer> layers(ByteBuffer data, int stride) {
        Set<Integer> result = new LinkedHashSet<>();
        for (int base = 0; base < data.limit(); base += 4 * stride) {
            int index = Short.toUnsignedInt(data.getShort(base + 24));
            for (int vertex = 1; vertex < 4; vertex++) {
                if (index != Short.toUnsignedInt(data.getShort(base + 24 + vertex * stride))) {
                    throw new IllegalStateException("Разные текстурные слои в одном полигоне");
                }
            }
            result.add(index);
        }
        return result;
    }

    private static final class Primitive {
        final ByteArrayOutputStream vertices = new ByteArrayOutputStream();
        final ByteArrayOutputStream indices = new ByteArrayOutputStream();
        final ByteArrayOutputStream tangents = new ByteArrayOutputStream();
        final ByteArrayOutputStream colors = new ByteArrayOutputStream();
        final ByteArrayOutputStream secondaryUv = new ByteArrayOutputStream();
        final ByteArrayOutputStream snow = new ByteArrayOutputStream();
        final ByteArrayOutputStream snowTint = new ByteArrayOutputStream();
        final float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        final float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        ByteArrayOutputStream[] weights;
        int count;

        void quad(float[][] v, boolean lightmap, boolean winter, byte[] mix) throws IOException {
            boolean first = triangle(v, 0, 1, 2);
            boolean second = triangle(v, 0, 2, 3);
            if (!first && !second) return;
            if (mix != null) {
                if (weights == null) {
                    weights = new ByteArrayOutputStream[4];
                    Arrays.setAll(weights,i -> new ByteArrayOutputStream());
                }
                for (int i=0;i<4;i++) for (int channel=0;channel<4;channel++)
                    weights[channel].write(mix,i*16+channel*4,4);
            }
            for (float[] vertex : v) {
                vertex(vertex, 0);
                if (lightmap) {
                    putInt(secondaryUv, Float.floatToRawIntBits(vertex[11]));
                    putInt(secondaryUv, Float.floatToRawIntBits(vertex[12]));
                }
                if (winter) {
                    snow.write(Math.round(vertex[13] * 255));
                    snow.write(Math.round(vertex[14] * 255));
                    snow.write(((int)vertex[15] & 4) == 0 ? 0 : 255);
                    snow.write(((int)vertex[15] & 8) == 0 ? 0 : 255);
                }
                for (int channel = 8; channel < 11; channel++) putInt(colors, Float.floatToRawIntBits(vertex[channel]));
            }
            count += 4;
        }

        Primitive() {}

        Primitive(MapExportObjects.Mesh mesh, boolean useSecondaryUv, Surface surface, boolean cycles) throws IOException {
            float[] values = mesh.vertices();
            for (int i = 0; i < values.length; i += 8) vertex(values, i);
            count = values.length / 8;
            // glTF COLOR_0 multiplies diffuse colour. Keep leaf cutout coverage
            // in the texture and do not export wind vectors as RGB.
            if (surface != null && surface.treeShading()) {
                for (byte shade : mesh.shade()) {
                    int bits = Float.floatToRawIntBits(Byte.toUnsignedInt(shade) / 255f);
                    for (int channel = 0; channel < 3; channel++) putInt(colors, bits);
                }
            }
            if (cycles && surface != null && surface.snowTint() != null) {
                for (int i = 0; i < count; ++i) {
                    int shade = mesh.shade().length == 0 ? 255 : Byte.toUnsignedInt(mesh.shade()[i]);
                    putInt(snowTint, Float.floatToRawIntBits(MapExportSnow.branchMask(surface.snowTint(), shade)));
                }
            }

            for (float value : mesh.tangents()) putInt(tangents, Float.floatToRawIntBits(value));
            if (useSecondaryUv) {
                for (float value : mesh.secondaryUv()) putInt(secondaryUv, Float.floatToRawIntBits(value));
            }
        }

        private void vertex(float[] values, int start) throws IOException {
            for (int axis = 0; axis < 3; axis++) {
                min[axis] = Math.min(min[axis], values[start + axis]);
                max[axis] = Math.max(max[axis], values[start + axis]);
            }
            for (int i = start; i < start + 8; i++) {
                float value = values[i];
                if (!Float.isFinite(value)) throw new IOException("Недопустимый атрибут вершины");
                putInt(vertices, Float.floatToRawIntBits(value));
            }
        }

        private boolean triangle(float[][] v, int a, int b, int c) throws IOException {
            float[] u = v[a], p = v[b], q = v[c];
            float ux = p[0] - u[0], uy = p[1] - u[1], uz = p[2] - u[2];
            float vx = q[0] - u[0], vy = q[1] - u[1], vz = q[2] - u[2];
            float x = uy * vz - uz * vy, y = uz * vx - ux * vz, z = ux * vy - uy * vx;
            if (x == 0 && y == 0 && z == 0) return false;
            boolean reverse = x * (u[3] + p[3] + q[3]) + y * (u[4] + p[4] + q[4]) + z * (u[5] + p[5] + q[5]) < 0;
            putInt(indices, count + a);
            putInt(indices, count + (reverse ? c : b));
            putInt(indices, count + (reverse ? b : c));
            return true;
        }
    }

    private static void decodeTerrain(Draw draw, BufferTerrain batch, Bounds bounds, int stride, MapExportSpool snapshot,
                                      boolean lightmap, MapExportSnow snow, MapExportGround ground) throws IOException {
        ByteBuffer data = snapshot.read(draw.bytes);
        float[][] quad = batch.quad;
        for (int base = 0; base < data.limit(); base += 4 * stride) {
            int layer = Short.toUnsignedInt(data.getShort(base + 24));
            TerrainPaint paint = terrainPaint(data, base, stride);
            boolean winter = snow != null && draw.pass != MapExportWater.PASS;
            int blend = ground != null && draw.pass == 0 ? ground.profile(layer,data,base,stride) : 0;
            for (int i = 0; i < 4; i++) {
                int offset = base + i * stride;
                float[] v = quad[i];
                if (blend != 0) MapExportGround.vertex(data,offset,batch.mix,i*16);
                v[0] = draw.x - bounds.x + data.getShort(offset) / 256f;
                v[1] = draw.y + data.getShort(offset + 2) / 256f;
                v[2] = draw.z - bounds.z + data.getShort(offset + 4) / 256f;
                float x = data.get(offset + 16), y = data.get(offset + 17), z = data.get(offset + 18);
                float length = (float) Math.sqrt(x*x + y*y + z*z);
                v[3] = length == 0 ? 0 : x / length;
                v[4] = length == 0 ? 1 : y / length;
                v[5] = length == 0 ? 0 : z / length;
                v[6] = half(data.getShort(offset + 12));
                v[7] = half(data.getShort(offset + 14));
                if (lightmap || winter) {
                    v[11] = (Byte.toUnsignedInt(data.get(offset + 6)) + 8) / 256f;
                    v[12] = (Byte.toUnsignedInt(data.get(offset + 11)) + 8) / 256f;
                }
                if (winter) {
                    int flags = Byte.toUnsignedInt(data.get(offset + 19));
                    v[13] = MapExportSnow.blockMask(flags, y / 127f, v[12]);
                    v[14] = stride == 30 ? MapExportSnow.clamp(data.getFloat(offset + 26)) : 0;
                    v[15] = flags;
                }
                int power = 1 << ((data.getShort(offset + 6) >>> 8) & 3);
                for (int channel = 0; channel < 3; channel++) {
                    // The block shader multiplies atlas RGB by baked AO before converting to linear.
                    double value = Byte.toUnsignedInt(data.get(offset + 8 + channel)) * power / 255.0;
                    v[8 + channel] = paint == null ? (float) Math.pow(Math.min(1, value), 2.2) : 1;
                }
            }
            Coat cover = winter && !lightmap ? snow.block(quad) : null;
            batch.geometry.computeIfAbsent(new Material(layer, draw.pass, paint, cover, blend), unused -> new Primitive())
                .quad(quad, lightmap, winter && lightmap, blend == 0 ? null : batch.mix);
        }
    }

    private static TerrainPaint terrainPaint(ByteBuffer data, int base, int stride) {
        int flags = Short.toUnsignedInt(data.getShort(base+6));
        if ((flags & 4096) == 0) return null;
        int packed = data.getInt(base+20);
        for (int vertex = 1; vertex < 4; vertex++) {
            int offset = base + vertex*stride;
            if ((Short.toUnsignedInt(data.getShort(offset+6)) & 7168) != (flags & 7168)
                    || data.getInt(offset+20) != packed) return null;
        }
        float factor = (1 << ((flags >>> 10) & 3)) / 255f;
        Paint paint = new Paint(new Color((packed & 255)*factor, ((packed >>> 8) & 255)*factor,
            ((packed >>> 16) & 255)*factor), (packed >>> 24)/255f);
        float[] light = new float[3];
        for (int vertex = 0; vertex < 4; vertex++) {
            int offset = base + vertex*stride;
            int power = 1 << ((data.getShort(offset+6) >>> 8) & 3);
            for (int channel = 0; channel < 3; channel++) {
                light[channel] += Byte.toUnsignedInt(data.get(offset+8+channel))*power;
            }
        }
        // The tint is added after baked light in the block shader. Baking the two together also preserves
        // the hue when a vertex-light channel is zero. Use the quad's mean for interpolated vertex light.
        return new TerrainPaint(paint, new Color(light[0]/1020f, light[1]/1020f, light[2]/1020f));
    }

    private static final class BufferTerrain {
        final Map<Material, Primitive> geometry = new LinkedHashMap<>();
        final float[][] quad = new float[4][16];
        final byte[] mix = new byte[64];
    }

    // Some models draw a base pass and a lit pass on the very same triangles.
    // Cycles has no draw order for coincident faces. Retain the complete lit
    // material, including when this instance has its emission switched off.
    static boolean coveredByEmission(ModelPart part, List<ModelPart> parts, MapExportSpool snapshot) throws IOException {
        var base = part.surface();
        if (base.diffuse() == MapExportObjects.UNTEXTURED || base.emission() != MapExportObjects.UNTEXTURED
            || base.emissionColor().max() > 0) return false;
        var a = part.mesh();
        for (var candidate : parts) {
            var lit = candidate.surface();
            if (lit.emission() == MapExportObjects.UNTEXTURED || lit.emissionStrength() <= 0
                || lit.emissionColor().max() <= 0 || lit.diffuse() != base.diffuse() || lit.normal() != base.normal()
                || lit.alphaMode() != base.alphaMode() || lit.alpha() != base.alpha()
                || !lit.diffuseColor().equals(base.diffuseColor()) || !candidate.tint().equals(part.tint())
                || !Objects.equals(candidate.paint(), part.paint()) || !Objects.equals(lit.skin(), base.skin())) continue;
            var b = candidate.mesh();
            if (a.attributes() != b.attributes() || a.indices() != b.indices()
                || a.tangents() != b.tangents() || a.secondaryUv() != b.secondaryUv() || a.shadeBytes() != b.shadeBytes()) continue;
            if (a.equals(b) || snapshot.read(a.data()).equals(snapshot.read(b.data()))) return true;
        }
        return false;
    }

    static Result write(Path target, Bounds bounds, int stride, List<Draw> draws, Map<Integer, Texture> textures,
                       List<MapExportObjects.Instance> objects, MapExportGrass grass, List<String> skipped, MapExportSpool snapshot, boolean lightmap, MapExportSnow snow) throws IOException {
        return write(target,bounds,stride,draws,textures,objects,grass,skipped,snapshot,lightmap,snow,null,unused -> {});
    }

    static Result write(Path target, Bounds bounds, int stride, List<Draw> draws, Map<Integer, Texture> textures,
                       List<MapExportObjects.Instance> objects, MapExportGrass grass, List<String> skipped, MapExportSpool snapshot, boolean lightmap, MapExportSnow snow,
                       MapExportGround ground, java.util.function.Consumer<String> progress) throws IOException {
        Set<List<Integer>> sections = new HashSet<>();
        List<Map<String,Object>> views = new ArrayList<>();
        List<Object> accessors = new ArrayList<>();
        Materials appearance = new Materials(textures, snapshot, snow, ground);
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path staging = Files.createTempDirectory(parent, ".export-");
        Path result = target;
        var buffers = new ArrayList<Map<String, Object>>();
        List<Object> nodes = new ArrayList<>(), meshes = new ArrayList<>();
        List<Integer> roots = new ArrayList<>();
        List<Integer> terrainNodes = new ArrayList<>();
        roots.add(add(nodes, Map.of("name", "Terrain", "children", terrainNodes,
            "extras", Map.of("worldOrigin", List.of(bounds.x, 0, bounds.z), "tileSize", TERRAIN_TILE_BLOCKS, "columns", List.of(bounds.x, bounds.z, bounds.endX, bounds.endZ)))));
        long triangles;
        try {
            try (var bin = new Binary(staging, views, buffers)) {
                var tiles = new LinkedHashMap<TerrainTile, List<Draw>>();
                for (Draw draw : draws) {
                    sections.add(List.of(draw.x, draw.y, draw.z));
                    tiles.computeIfAbsent(TerrainTile.containing(draw, bounds), unused -> new ArrayList<>()).add(draw);
                }
                triangles = 0;
                int completedTiles = 0;
                for (var entry : tiles.entrySet()) {
                    progress.accept("Записываем рельеф: участок " + (++completedTiles) + " из " + tiles.size());
                    TerrainTile tile = entry.getKey();
                    List<Object> primitives = new ArrayList<>();
                    triangles += writeTerrainTile(entry.getValue(), bounds, stride, snapshot, bin, accessors, appearance, primitives, lightmap);
                    if (primitives.isEmpty()) continue;
                    String name = "Terrain X" + tile.x + " Z" + tile.z;
                    int mesh = add(meshes, Map.of("name", name, "primitives", primitives));
                    terrainNodes.add(add(nodes, Map.of("name", name, "mesh", mesh)));
                }
                if (terrainNodes.isEmpty()) throw new IOException("В выбранной области нет полигонов");
                Map<LitPart, List<Map<String,Object>>> emitted = new HashMap<>();
                Map<ModelInstance, Integer> shared = new HashMap<>();
                Map<ModelPart, Map<String,Integer>> vertices = new HashMap<>();
                int completedObjects = 0, lastImages = -1;
                for (var object : objects) {
                    if (lastImages != appearance.images.size() || (completedObjects & 127) == 0) {
                        lastImages = appearance.images.size();
                        progress.accept("Записываем объекты: " + completedObjects + " из " + objects.size()
                            + " · текстур сохранено " + lastImages);
                    }
                    completedObjects++;
                    Exposure exposure = snow == null || lightmap ? null : snow.exposure(object);
                    var instance = new ModelInstance(object.parts(), exposure);
                    Integer mesh = shared.get(instance);
                    if (mesh == null) {
                        var parts = new ArrayList<>();
                        for (var part : object.parts()) {
                            if (coveredByEmission(part, object.parts(), snapshot)) continue;
                            var key = new LitPart(part, part.surface().disableSnow() ? null : exposure);
                            var exported = emitted.get(key);
                            if (exported == null) {
                                exported = writeModelPart(key, appearance, bin, accessors, vertices, lightmap);
                                emitted.put(key, exported);
                                triangles += part.mesh().indices() / 3;
                            }
                            parts.addAll(exported);
                        }
                        mesh = add(meshes, Map.of("primitives", parts));
                        shared.put(instance, mesh);
                    }
                    var node = new LinkedHashMap<String,Object>();
                    node.put("name", object.name());
                    node.put("mesh", mesh);
                    node.put("matrix", object.transform());
                    if (lightmap) {
                        var extras = new LinkedHashMap<String,Object>(object.biomeColors());
                        extras.put("gameLightUV", List.of(
                            (((object.light() >> 4) & 15) + .5f) / 16,
                            1 - (((object.light() >> 20) & 15) + .5f) / 16, 0f));
                        node.put("extras", extras);
                    }
                    roots.add(add(nodes, node));
                }
                if (grass.mesh != null) {
                    progress.accept("Записываем траву…");
                    writeGrass(grass, bounds, snapshot, lightmap, appearance, bin, accessors, meshes, nodes, roots);
                    triangles += (long)grass.mesh.indices().length / 3;
                }
            }
            var document = new LinkedHashMap<String,Object>();
            document.put("asset", Map.of("version", "2.0", "generator", "BSCPCRAFT Map Export"));
            document.put("scene", 0);
            document.put("scenes", List.of(Map.of("nodes", roots)));
            document.put("nodes", nodes);
            document.put("meshes", meshes);
            document.put("buffers", buffers);
            document.put("bufferViews", views);
            document.put("accessors", accessors);
            document.put("materials", appearance.materials);
            document.put("textures", appearance.textures);
            document.put("images", appearance.images);
            if (!appearance.extensions.isEmpty()) document.put("extensionsUsed", appearance.extensions);
            if (appearance.extensions.contains("EXT_mesh_gpu_instancing"))
                document.put("extensionsRequired", List.of("EXT_mesh_gpu_instancing"));
            if (!skipped.isEmpty()) document.put("extras", Map.of("unavailableSceneAssets", skipped));
            document.put("samplers", List.of(Map.of("magFilter",9729,"minFilter",9987,"wrapS",10497,"wrapT",10497)));
            long binarySize = buffers.stream().mapToLong(buffer -> (long) buffer.get("byteLength")).sum();
            progress.accept("Собираем файл карты · " + (binarySize >> 20) + " МиБ");
            Gson gson = new Gson();
            // The Cycles importer maps external buffers instead of reserving
            // another multi-gigabyte heap beside the game. Keep plain GLB unchanged.
            if ((!lightmap || binarySize <= BUFFER_TARGET) && glbLength(new byte[0], binarySize) <= GLB_LIMIT) {
                document.put("bufferViews", mergedBufferReferences(views, buffers));
                document.put("buffers", List.of(Map.of("byteLength", binarySize)));
                byte[] embeddedJson = gson.toJson(document).getBytes(StandardCharsets.UTF_8);
                if (glbLength(embeddedJson, binarySize) <= GLB_LIMIT) {
                    writeGlb(staging, target, buffers, embeddedJson, binarySize);
                } else {
                    document.put("buffers", buffers);
                    document.put("bufferViews", views);
                    result = writeGltf(staging, target, gson, document);
                }
            } else {
                result = writeGltf(staging, target, gson, document);
            }
        } finally {
            if (Files.isDirectory(staging)) {
                try (var entries = Files.newDirectoryStream(staging)) {
                    for (Path entry : entries) Files.delete(entry);
                }
                Files.delete(staging);
            }
        }
        return new Result(result.toAbsolutePath(), triangles, appearance.textures.size(), sections.size(), objects.size(), skipped.size());
    }

    private static void writeGrass(MapExportGrass grass, Bounds bounds, MapExportSpool snapshot, boolean cycles,
            Materials appearance, Binary bin, List<Object> accessors, List<Object> meshes, List<Object> nodes,
            List<Integer> roots) throws IOException {
        var pbr = new LinkedHashMap<String,Object>();
        pbr.put("metallicFactor", 0);
        if (!appearance.texture(pbr, "baseColorTexture", grass.texture, ImageUse.COLOR, 0, bin))
            throw new IOException("Недоступна текстура травы LOD 0");
        int material = add(appearance.materials, Map.of("name", "Grass LOD 0", "pbrMetallicRoughness", pbr,
            "alphaMode", "MASK", "alphaCutoff", .4, "doubleSided", true, "extras", Map.of("gameGrass", true),
            "extensions", Map.of("KHR_materials_specular", Map.of("specularFactor", 0))));
        appearance.extensions.add("KHR_materials_specular");
        Primitive blades = new Primitive(grass.mesh, false, null, false);
        for (int index : grass.mesh.indices()) putInt(blades.indices, index);
        var template = primitive(bin, accessors, blades, material, false);
        int mesh = add(meshes, Map.of("name", "Grass LOD 0", "primitives", List.of(template)));
        // Blender expands EXT_mesh_gpu_instancing to one object per tuft and
        // drops its custom attributes. Pass the same buffers as point clouds
        // to the Cycles builder, which instances the template in Geometry Nodes.
        if (cycles) roots.add(add(nodes, Map.of("name", "Grass LOD 0", "mesh", mesh,
            "extras", Map.of("gameGrassTemplate", true))));
        else appearance.extensions.add("EXT_mesh_gpu_instancing");
        var tiles = new LinkedHashMap<TerrainTile, List<MapExportSpool.Slice>>();
        for (var section : grass.sections) {
            var tile = TerrainTile.containing(section.x(), section.z(), bounds);
            tiles.computeIfAbsent(tile, unused -> new ArrayList<>()).add(section.data());
        }
        float[] record = new float[22];
        for (var tile : tiles.entrySet()) {
            var buffer = new ByteArrayOutputStream();
            float[] min = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE};
            float[] max = {-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
            int count = 0;
            for (var section : tile.getValue()) {
                ByteBuffer data = MapExportGrass.unique(snapshot.read(section));
                while (data.hasRemaining()) {
                    MapExportGrass.decode(data, bounds, record);
                    for (int i=0; i<3; i++) {
                        min[i] = Math.min(min[i], record[i]);
                        max[i] = Math.max(max[i], record[i]);
                    }
                    for (float value : record) putInt(buffer, Float.floatToRawIntBits(value));
                    count++;
                }
            }
            int view = bin.view(buffer, 34962, record.length * Float.BYTES);
            var position = accessor(view, 0, 5126, count, "VEC3");
            position.put("min", min);
            position.put("max", max);
            var attrs = new LinkedHashMap<String,Integer>();
            attrs.put(cycles ? "POSITION" : "TRANSLATION", add(accessors, position));
            if (cycles) {
                attrs.put("_ROTATION", add(accessors, accessor(view, 12, 5126, count, "VEC3")));
                attrs.put("_W", add(accessors, accessor(view, 24, 5126, count, "SCALAR")));
            } else attrs.put("ROTATION", add(accessors, accessor(view, 12, 5126, count, "VEC4")));
            attrs.put(cycles ? "_SCALE" : "SCALE", add(accessors, accessor(view, 28, 5126, count, "VEC3")));
            attrs.put("_LIGHT", add(accessors, accessor(view, 40, 5126, count, "VEC3")));
            attrs.put("_BIOME", add(accessors, accessor(view, 52, 5126, count, "VEC3")));
            attrs.put("_TINT", add(accessors, accessor(view, 64, 5126, count, "VEC3")));
            attrs.put("_GROUND", add(accessors, accessor(view, 76, 5126, count, "VEC3")));
            String name = "Grass " + tile.getKey().x + " " + tile.getKey().z;
            if (cycles) {
                int points = add(meshes, Map.of("name", name, "primitives", List.of(Map.of("mode", 0, "attributes", attrs))));
                roots.add(add(nodes, Map.of("name", name, "mesh", points, "extras", Map.of("gameGrassCount", count))));
            } else {
                roots.add(add(nodes, Map.of("name", name, "mesh", mesh, "extensions",
                    Map.of("EXT_mesh_gpu_instancing", Map.of("attributes", attrs)))));
            }
        }
    }

    private static long writeTerrainTile(List<Draw> draws, Bounds bounds, int stride, MapExportSpool snapshot,
                                         Binary bin, List<Object> accessors, Materials appearance,
                                         List<Object> primitives, boolean lightmap) throws IOException {
        BufferTerrain batch = new BufferTerrain();
        long triangles = 0, bytes = 0;
        for (int i = 0; i < draws.size(); i++) {
            Draw draw = draws.get(i);
            decodeTerrain(draw, batch, bounds, stride, snapshot, lightmap, appearance.snow, appearance.ground);
            bytes += draw.bytes.size();
            if (bytes < TERRAIN_BATCH_BYTES && i + 1 < draws.size()) continue;
            for (var entry : batch.geometry.entrySet()) {
                Primitive geometry = entry.getValue();
                if (geometry.count == 0) continue;
                int material = appearance.terrain(entry.getKey(), bin);
                primitives.add(primitive(bin, accessors, geometry, material, false));
                triangles += geometry.indices.size() / (3 * Integer.BYTES);
            }
            batch.geometry.clear();
            bytes = 0;
        }
        return triangles;
    }

    private static long glbLength(byte[] json, long binarySize) {
        return 28L + ((json.length + 3L) & ~3L) + binarySize;
    }

    private static Path writeGltf(Path staging, Path target, Gson gson, Map<String,Object> document) throws IOException {
        String name = target.getFileName().toString();
        String stem = name.substring(0, name.length() - ".glb".length());
        Path directory = target.resolveSibling(stem);
        Path scene = Path.of("scene.gltf");
        try (var writer = Files.newBufferedWriter(staging.resolve(scene))) {
            gson.toJson(document, writer);
        }
        move(staging, directory);
        return directory.resolve(scene);
    }

    private static void writeGlb(Path staging, Path target, List<Map<String,Object>> buffers,
                                 byte[] json, long binarySize) throws IOException {
        Path pending = staging.resolve("scene.glb");
        int jsonSize = (int) ((json.length + 3L) & ~3L);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(pending))) {
            putInt(out, 0x46546c67);
            putInt(out, 2);
            putInt(out, (int) glbLength(json, binarySize));
            putInt(out, jsonSize);
            putInt(out, 0x4e4f534a);
            out.write(json);
            for (int i = json.length; i < jsonSize; i++) out.write(' ');
            putInt(out, (int) binarySize);
            putInt(out, 0x004e4942);
            for (var buffer : buffers) Files.copy(staging.resolve((String) buffer.get("uri")), out);
        }
        move(pending, target);
    }

    private static void move(Path pending, Path target) throws IOException {
        try {
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(pending, target);
        }
    }

    private static List<Map<String,Object>> mergedBufferReferences(List<Map<String,Object>> views,
                                                                  List<Map<String,Object>> buffers) {
        long[] offsets = new long[buffers.size()];
        for (int i = 1; i < offsets.length; i++)
            offsets[i] = offsets[i - 1] + (long) buffers.get(i - 1).get("byteLength");
        var merged = new ArrayList<Map<String,Object>>(views.size());
        for (var view : views) {
            var copy = new LinkedHashMap<>(view);
            copy.put("byteOffset", (long) view.get("byteOffset") + offsets[(int) view.get("buffer")]);
            copy.put("buffer", 0);
            merged.add(copy);
        }
        return merged;
    }

    private static Map<String,Object> primitive(Binary bin, List<Object> accessors, Primitive primitive, int material, boolean useTangents) throws IOException {
        return indexed(bin, accessors, attributes(bin, accessors, primitive, useTangents), primitive.indices, material);
    }

    private static Map<String,Integer> attributes(Binary bin, List<Object> accessors, Primitive primitive,
                                                  boolean useTangents) throws IOException {
        int vertexView = bin.view(primitive.vertices, 34962, 32);
        var position = accessor(vertexView, 0, 5126, primitive.count, "VEC3");
        position.put("min", primitive.min);
        position.put("max", primitive.max);
        var attrs = new LinkedHashMap<String,Integer>();
        attrs.put("POSITION", add(accessors, position));
        attrs.put("NORMAL", add(accessors, accessor(vertexView, 12, 5126, primitive.count, "VEC3")));
        attrs.put("TEXCOORD_0", add(accessors, accessor(vertexView, 24, 5126, primitive.count, "VEC2")));
        if (primitive.colors.size() != 0) {
            attrs.put("COLOR_0", add(accessors, accessor(bin.view(primitive.colors, 34962, 0), 0, 5126, primitive.count, "VEC3")));
        }
        if (primitive.snowTint.size() != 0) {
            attrs.put("_SNOW_TINT", add(accessors, accessor(bin.view(primitive.snowTint, 34962, 0), 0, 5126, primitive.count, "SCALAR")));
        }
        if (primitive.weights != null) {
            for (int i=0;i<4;i++) {
                var rgba = accessor(bin.view(primitive.weights[i],34962,0),0,5121,primitive.count,"VEC4");
                rgba.put("normalized",true);
                attrs.put("_SOIL_"+i,add(accessors,rgba));
            }
        }
        if (primitive.snow.size() != 0) {
            var mask = accessor(bin.view(primitive.snow, 34962, 0), 0, 5121, primitive.count, "VEC4");
            mask.put("normalized", true);
            attrs.put("_SNOW", add(accessors, mask));
        }
        if (primitive.secondaryUv.size() != 0) {
            attrs.put("TEXCOORD_1", add(accessors, accessor(bin.view(primitive.secondaryUv, 34962, 0), 0, 5126, primitive.count, "VEC2")));
        }
        if (useTangents && primitive.tangents.size() != 0) {
            attrs.put("TANGENT", add(accessors, accessor(bin.view(primitive.tangents, 34962, 0), 0, 5126, primitive.count, "VEC4")));
        }
        return attrs;
    }

    private static Map<String,Object> indexed(Binary bin, List<Object> accessors, Map<String,Integer> attrs,
                                               ByteArrayOutputStream data, int material) throws IOException {
        int indexView = bin.view(data, 34963, 0);
        int indices = data.size() / Integer.BYTES;
        return Map.of("attributes", attrs, "indices", add(accessors, accessor(indexView, 0, 5125, indices, "SCALAR")), "material", material);
    }

    private static List<Map<String,Object>> writeModelPart(LitPart key, Materials appearance, Binary bin,
            List<Object> accessors, Map<ModelPart, Map<String,Integer>> vertices, boolean cycles) throws IOException {
        ModelPart part = key.part;
        Surface style = part.surface();
        var mesh = part.mesh().read(appearance.snapshot);
        var attrs = vertices.get(part);
        if (attrs == null) {
            var ao = style.ao();
            var data = new Primitive(mesh, ao != null && appearance.pixels.containsKey(ao.texture()), style, cycles);
            attrs = attributes(bin, accessors, data, appearance.pixels.containsKey(style.normal()));
            vertices.put(part, attrs);
        }

        // Split only index ranges in a portable file. All material variants and
        // differently oriented instances reference the same LOD 0 vertex buffers.
        int[] indices = mesh.indices();
        if (key.exposure == null || style.snowTint() != null) {
            Coat coat = null;
            if (key.exposure != null) {
                int count = mesh.vertices().length / 8;
                var colors = new ByteArrayOutputStream();
                float[] rgb = new float[3];
                for (int i = 0; i < count; ++i) {
                    int shade = mesh.shade().length == 0 ? 255 : Byte.toUnsignedInt(mesh.shade()[i]);
                    MapExportSnow.branchColor(style.snowTint(), shade, key.exposure.sky(), style.treeShading(), rgb);
                    for (float channel : rgb) putInt(colors, Float.floatToRawIntBits(channel));
                }
                attrs = new LinkedHashMap<>(attrs);
                attrs.put("COLOR_0", add(accessors, accessor(bin.view(colors, 34962, 0), 0, 5126, count, "VEC3")));
                coat = Coat.model(1);
            }
            var buffer = new ByteArrayOutputStream();
            for (int index : indices) putInt(buffer, index);
            return List.of(indexed(bin, accessors, attrs, buffer, appearance.surface(part, mesh, coat, bin)));
        }
        float[] mask = appearance.snow.modelMask(key.exposure, mesh.vertices());
        var groups = new LinkedHashMap<Coat, ByteArrayOutputStream>();
        for (int i = 0; i < indices.length; i += 3) {
            float value = (mask[indices[i]] + mask[indices[i+1]] + mask[indices[i+2]]) / 3;
            var buffer = groups.computeIfAbsent(Coat.model(value), unused -> new ByteArrayOutputStream());
            for (int j = 0; j < 3; j++) putInt(buffer, indices[i+j]);
        }
        var result = new ArrayList<Map<String,Object>>();
        for (var group : groups.entrySet()) {
            int material = appearance.surface(part, mesh, group.getKey(), bin);
            result.add(indexed(bin, accessors, attrs, group.getValue(), material));
        }
        return result;
    }

    private enum ImageUse { COLOR, NORMAL, BIOME_NORMAL, ROUGHNESS, PHONG, OCCLUSION, SPECULAR, GLASS_ALPHA }

    private record ImageKey(int layer, ImageUse use, int component, float exponent) {}

    static boolean hasCutout(ByteBuffer rgba) {
        // An unpainted atlas layer may contain coverage even on the first terrain pass.
        // Count only actual holes, not low-level compression noise on solid blocks.
        boolean hole = false, filled = false;
        for (int i = 3; i < rgba.limit(); i += 4) {
            int alpha = Byte.toUnsignedInt(rgba.get(i));
            hole |= alpha < 3;
            filled |= alpha >= 128;
            if (hole && filled) return true;
        }
        return false;
    }

    private static final class Materials {
        final List<Object> materials = new ArrayList<>(), images = new ArrayList<>(), textures = new ArrayList<>();
        final Set<String> extensions = new LinkedHashSet<>();
        final Map<Material, Integer> terrain = new HashMap<>();
        final Map<Integer, Boolean> cutoutLayers = new HashMap<>();
        final Map<Integer, Boolean> translucentLayers = new HashMap<>();
        final Map<ObjectMaterial, Integer> objects = new HashMap<>();
        final Map<ImageKey, Integer> imagesByKey = new HashMap<>();
        final Map<Integer, Texture> pixels;
        final MapExportSpool snapshot;

        final MapExportSnow snow;

        final MapExportGround ground;

        Materials(Map<Integer, Texture> pixels, MapExportSpool snapshot, MapExportSnow snow, MapExportGround ground) {
            this.ground = ground;
            this.snow = snow;
            this.pixels = pixels;
            this.snapshot = snapshot;
        }

        int terrain(Material style, Binary bin) throws IOException {
            Integer cached = terrain.get(style);
            if (cached != null) return cached;
            String name = "Terrain " + style.layer + " / " + style.pass;
            var result = new LinkedHashMap<String,Object>();
            var pbr = new LinkedHashMap<String,Object>(Map.of("metallicFactor", 0, "roughnessFactor", 1));
            Texture layer = pixels.get(style.layer);
            if (layer == null) {
                throw new IOException("Текстурный слой отсутствует: " + style.layer);
            }
            String resource = layer.resource == null ? "" : layer.resource.toLowerCase(Locale.ROOT);
            boolean plant = resource.startsWith("vegetation:") || resource.contains("flower_") || resource.contains("poppy")
                || resource.contains("tallgrass") || resource.contains("tall_grass") || resource.contains("lily_pad")
                || resource.contains("sapling") || resource.contains("leaves_");
            boolean glass = style.paint == null && (resource.contains("glass_transparent") || resource.contains("glass_pane")
                || resource.equals("stalcraft:glass") || (style.pass != 0 && resource.contains("glass") && !resource.contains("non_transparent")));
            ImageUse use = glass ? ImageUse.GLASS_ALPHA : ImageUse.COLOR;
            if (style.paint == null && style.cover == null) {
                texture(pbr, "baseColorTexture", style.layer, use, 0, bin);
            } else {
                var baked = image(layer, snapshot.read(layer.rgba), new ImageKey(style.layer, use, 0, 0));
                if (style.paint != null) MapExportSkin.terrainPaint(baked, style.paint.paint, style.paint.light, plant);
                if (style.cover != null) {
                    snow.bake(baked, style.cover, null);
                    name += " snow " + style.cover.level();
                }
                pbr.put("baseColorTexture", Map.of("index", writeImage(baked, name + " tint", bin)));
            }
            result.put("name", name);
            result.put("pbrMetallicRoughness", pbr);
            result.put("extensions", Map.of("KHR_materials_specular", Map.of("specularFactor", 0)));
            extensions.add("KHR_materials_specular");
            if (style.pass == MapExportWater.PASS)
                result.put("extras", Map.of("textureResource", resource, "gameWater", MapExportWater.TERRAIN));
            else if (style.ground != 0) result.put("extras", Map.of("textureResource",resource,"gameGroundMix",style.ground));
            else if (!resource.isEmpty()) result.put("extras", Map.of("textureResource", resource));
            int alphaMode = plant ? 1 : glass ? 2 : style.paint == null ? style.pass : 0;
            // Painted blocks use alpha as the tint mask, never as inferred coverage.
            if (alphaMode == 0 && style.paint == null) {
                Boolean cutout = cutoutLayers.get(style.layer);
                if (cutout == null) {
                    cutout = hasCutout(snapshot.read(layer.rgba));
                    cutoutLayers.put(style.layer, cutout);
                }
                if (cutout) alphaMode = 1;
            } else if (alphaMode == 1 && !plant) {
                Boolean translucent = translucentLayers.get(style.layer);
                if (translucent == null) {
                    translucent = hasTranslucentFill(snapshot.read(layer.rgba));
                    translucentLayers.put(style.layer, translucent);
                }
                if (translucent) alphaMode = 2;
            }
            transparency(result, alphaMode, alphaMode != 0 || style.pass != 0);
            if (alphaMode == 1) result.put("alphaCutoff", .4);
            int index = add(materials, result);
            terrain.put(style, index);
            return index;
        }

        private record ObjectMaterial(Surface surface, MapExportObjects.CapturedMesh skinMesh, boolean secondaryUv, Color tint, Color emission, Paint paint, Coat cover) {}

        int surface(MapExportObjects.ModelPart part, MapExportObjects.Mesh geometry, Coat cover, Binary bin) throws IOException {
            Surface style = part.surface();
            boolean secondaryUv = geometry.secondaryUv().length != 0;
            var key = new ObjectMaterial(style, style.skin() == null ? null : part.mesh(),
                secondaryUv && style.ao() != null, part.tint(), part.emission(), part.paint(), cover);
            Integer cached = objects.get(key);
            if (cached != null) return cached;
            var result = new LinkedHashMap<String,Object>();
            var pbr = new LinkedHashMap<String,Object>();
            result.put("name", style.name());
            result.put("pbrMetallicRoughness", pbr);
            pbr.put("metallicFactor", 0);
            Color diffuse = style.diffuseColor().multiply(part.tint());
            // glTF baseColorFactor cannot exceed 1. Keep the missing gain for Cycles.
            boolean phong = !style.glass() && !"pbr".equals(style.lighting()) && !"unlit".equals(style.lighting());
            float gain = Math.max(1, diffuse.max());
            var extras = new LinkedHashMap<String,Object>();
            extras.put("gameDiffuseGain", gain);
            extras.put("gameDiffusePeak", diffuse.max());
            extras.put("gamePhong", phong);
            extras.put("gameCutout", style.alphaMode() == 1);
            if (snow != null && style.disableSnow()) extras.put("gameDisableSnow", true);
            if (style.snowTint() != null) {
                Color tint = style.snowTint().color();
                extras.put("gameSnowTint", List.of(tint.r(), tint.g(), tint.b()));
            }
            if (style.water() != null) extras.put("gameWater", style.water());
            if (style.leaf()) extras.put("gameLeafTexture", style.diffuse());
            if (style.biome() != null) {
                extras.put("gameBiomeAttribute", style.biome().attribute());
                extras.put("gameBiomeNormalMask", style.biome().normalMask());
            }
            result.put("extras", extras);
            if (gain > 1) {
                diffuse = new Color(diffuse.r()/gain, diffuse.g()/gain, diffuse.b()/gain);
            }
            BufferedImage baked = skinColor(style, geometry, diffuse, part.paint());
            if (cover != null) {
                boolean tinted = baked != null;
                if (!tinted) {
                    Texture base = pixels.get(style.diffuse());
                    if (base != null) baked = colorImage(base, style.diffuse());
                    else {
                        baked = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
                        baked.setRGB(0, 0, 0xffffffff);
                    }
                }
                Color base = tinted ? new Color(1, 1, 1) : style.diffuseColor().multiply(part.tint());
                if (style.snowTint() != null) MapExportSnow.bakeBranch(baked, style.snowTint(), base);
                else snow.bake(baked, cover, base);
                result.put("name", style.name() + " snow " + cover.level());
            }
            float opacity = style.glass() ? 1 : style.alpha();
            pbr.put("baseColorFactor", baked == null ? List.of(diffuse.r(), diffuse.g(), diffuse.b(), opacity) : List.of(1,1,1,opacity));
            if (baked == null) texture(pbr, "baseColorTexture", style.diffuse(), ImageUse.COLOR, 0, bin);
            else pbr.put("baseColorTexture", Map.of("index", writeImage(baked, style.name() + " diffuse", bin)));
            // Preserve the original blue mask as alpha while reconstructing normal Z.
            boolean biomeNormal = style.biome() != null && style.biome().normalMask();
            texture(result, "normalTexture", style.normal(), biomeNormal ? ImageUse.BIOME_NORMAL : ImageUse.NORMAL, 0, bin);
            float specularPeak = style.specularColor().max();
            boolean pbrLighting = "pbr".equals(style.lighting());
            if (specularPeak == 0 && pbrLighting) specularPeak = .04f;
            boolean hasGloss = specularPeak > 0 &&
                texture(pbr, "metallicRoughnessTexture", style.gloss(), pbrLighting ? ImageUse.ROUGHNESS : ImageUse.PHONG, style.exponent(), bin);
            if (!hasGloss) {
                pbr.put("roughnessFactor", specularPeak == 0 ? 1 : pbrLighting ? .01 : phongRoughness(style.exponent()));
            }
            if (style.glass()) {
                pbr.remove("metallicRoughnessTexture");
                pbr.put("roughnessFactor", .08);
            }
            texture(result, "occlusionTexture", style.ao(), ImageUse.OCCLUSION, bin);
            if (key.secondaryUv && result.get("occlusionTexture") instanceof Map<?,?> ao) {
                result.put("occlusionTexture", Map.of("index", ao.get("index"), "texCoord", 1));
            }
            var activeExtensions = new LinkedHashMap<String,Object>();
            if (style.glass() && style.alpha() < 1) {
                // Keep texture coverage in alpha. The native pane's scalar opacity controls transmission.
                activeExtensions.put("KHR_materials_transmission", Map.of("transmissionFactor", Math.min(1f, 2f*(1f-style.alpha()))));
            }
            Color emission = style.emissionColor().multiply(part.emission());
            float emissionPeak = emission.max() * style.emissionStrength();
            if (emissionPeak > 0) {
                texture(result, "emissiveTexture", style.emission(), ImageUse.COLOR, 0, bin);
                result.put("emissiveFactor", emission.scaled(style.emissionStrength() / Math.max(1, emissionPeak)));
                if (emissionPeak > 1) {
                    activeExtensions.put("KHR_materials_emissive_strength", Map.of("emissiveStrength", emissionPeak));
                }
            }
            var specular = new LinkedHashMap<String,Object>();
            if ("unlit".equals(style.lighting())) {
                activeExtensions.put("KHR_materials_unlit", Map.of());
            } else {
                specular.put("specularFactor", Math.min(1f, specularPeak / .04f));
                if (style.specularColor().max() > 0) {
                    specular.put("specularColorFactor", style.specularColor().scaled(1 / specularPeak));
                    texture(specular, "specularTexture", style.specular(), ImageUse.SPECULAR, bin);
                }
                if (specularPeak > .04f) {
                    double root = Math.sqrt(Math.min(.99, specularPeak));
                    activeExtensions.put("KHR_materials_ior", Map.of("ior", (1+root)/(1-root)));
                }
                activeExtensions.put("KHR_materials_specular", specular);
            }
            if (!activeExtensions.isEmpty()) {
                result.put("extensions", activeExtensions);
                extensions.addAll(activeExtensions.keySet());
            }
            transparency(result, style.alphaMode(), style.twoSided());
            if (style.alphaMode() == 1) result.put("alphaCutoff", .4);
            int index = add(materials, result);
            objects.put(key, index);
            return index;
        }

        private BufferedImage skinColor(Surface style, MapExportObjects.Mesh geometry, Color diffuse, Paint paint) throws IOException {
            var skin = style.skin();
            if (skin == null && paint == null) return null;
            Texture base = pixels.get(style.diffuse());
            if (base == null) return null;
            BufferedImage baked = null;
            if (skin != null && geometry.secondaryUv().length != 0) {
                var mask = sampled(skin.mask().texture());
                var replacement = sampled(skin.texture());
                if (mask != null && replacement != null) {
                    baked = MapExportSkin.bake(colorImage(base, style.diffuse()), mask, replacement, geometry, skin, diffuse);
                }
            }
            if (paint != null) {
                var mask = sampled(style.paintMask().texture());
                if (mask != null) {
                    boolean replaced = baked != null;
                    if (!replaced) baked = colorImage(base, style.diffuse());
                    MapExportSkin.paint(baked, mask, style.paintMask().component(), replaced ? new Color(1,1,1) : diffuse, paint);
                }
            }
            return baked;
        }

        private BufferedImage colorImage(Texture texture, int layer) throws IOException {
            return image(texture, snapshot.read(texture.rgba), new ImageKey(layer, ImageUse.COLOR, 0, 0));
        }

        private MapExportSkin.Pixels sampled(int layer) throws IOException {
            Texture texture = pixels.get(layer);
            return texture == null ? null : new MapExportSkin.Pixels(texture, snapshot.read(texture.rgba));
        }

        private static boolean hasTranslucentFill(ByteBuffer rgba) {
            // Fringes on coverage textures are sparse. A broad mid-alpha plateau encodes a pane or decal.
            int[] values = new int[256];
            for (int i = 3; i < rgba.limit(); i += 4) values[Byte.toUnsignedInt(rgba.get(i))]++;
            for (int value = 32; value <= 223; value++) {
                if ((values[value-1] + values[value] + values[value+1])*8L >= rgba.limit()/4) return true;
            }
            return false;
        }

        private boolean texture(Map<String,Object> owner, String name, Channel channel, ImageUse use, Binary bin) throws IOException {
            return channel != null && texture(owner, name, channel.texture(), use, channel.component(), bin);
        }

        private boolean texture(Map<String,Object> owner, String name, Channel channel, ImageUse use, float exponent, Binary bin) throws IOException {
            return channel != null && texture(owner, name, channel.texture(), use, channel.component(),
                use == ImageUse.PHONG ? exponent : 0, bin);
        }

        private boolean texture(Map<String,Object> owner, String name, int layer, ImageUse use, int component, Binary bin) throws IOException {
            return texture(owner, name, layer, use, component, 0, bin);
        }

        private boolean texture(Map<String,Object> owner, String name, int layer, ImageUse use, int component, float exponent, Binary bin) throws IOException {
            Texture source = pixels.get(layer);
            if (source == null) return false;
            ImageKey key = new ImageKey(layer, use, component, exponent);
            Integer index = imagesByKey.get(key);
            if (index == null) {
                String label = (layer < 0 ? "Object " + (-layer) : "Terrain " + layer) + " " + use.name();
                index = writeImage(image(source, snapshot.read(source.rgba), key), label, bin);
                imagesByKey.put(key, index);
            }
            owner.put(name, Map.of("index", index));
            return true;
        }

        private int writeImage(BufferedImage pixels, String label, Binary bin) throws IOException {
            var png = new ByteArrayOutputStream();
            ImageIO.write(pixels, "PNG", png);
            int image = add(images, Map.of("name", label, "mimeType", "image/png", "bufferView", bin.view(png, 0, 0)));
            return add(textures, Map.of("sampler", 0, "source", image));
        }

        private static void transparency(Map<String,Object> output, int mode, boolean twoSided) {
            if (twoSided) output.put("doubleSided", true);
            if (mode == 1) output.put("alphaMode", "MASK");
            if (mode == 2) output.put("alphaMode", "BLEND");
        }
    }

    private static BufferedImage image(Texture texture, ByteBuffer rgba, ImageKey key) {
        var image = new BufferedImage(texture.width, texture.height, BufferedImage.TYPE_INT_ARGB);
        int[] row = new int[texture.width];
        for (int y = 0; y < texture.height; y++) {
            for (int x = 0; x < row.length; x++) {
                int r = rgba.get() & 255, g = rgba.get() & 255, b = rgba.get() & 255, a = rgba.get() & 255;
                int channel = switch (key.component) {
                    case 1 -> g;
                    case 2 -> b;
                    case 3 -> a;
                    default -> r;
                };
                row[x] = switch (key.use) {
                    case COLOR -> a << 24 | r << 16 | g << 8 | b;
                    case BIOME_NORMAL -> b << 24 | r << 16 | g << 8 | normalBlue(r, g);
                    case NORMAL -> 0xff000000 | r << 16 | g << 8 | normalBlue(r, g);
                    case ROUGHNESS -> 0xff000000 | (255 - channel) << 8;
                    case PHONG -> 0xff000000 | (int) Math.round(255 * phongRoughness(key.exponent * channel / 255f)) << 8;
                    case OCCLUSION -> 0xff000000 | channel << 16;
                    case SPECULAR -> (int) Math.round(255 * Math.pow(channel / 255.0, 2.2)) << 24 | 0x00ffffff;
                    case GLASS_ALPHA -> (int) Math.round(a * .55) << 24 | r << 16 | g << 8 | b;
                };
            }
            image.setRGB(0,y,row.length,1,row,0,row.length);
        }
        return image;
    }

    private static double phongRoughness(float exponent) {
        // The glTF perceptual roughness is squared by the GGX distribution.
        return Math.sqrt(Math.sqrt(2 / (Math.max(0, exponent) + 2)));
    }

    private static int normalBlue(int red, int green) {
        // MCSA reconstructs Z even when the blue channel contains a material mask.
        double x = red / 127.5 - 1, y = green / 127.5 - 1;
        return (int) Math.round(127.5 * (1 + Math.sqrt(Math.max(0, 1 - x*x - y*y))));
    }

    private static float half(short raw) {
        int bits = Short.toUnsignedInt(raw), exponent = (bits >>> 10) & 31, fraction = bits & 1023;
        float value = exponent == 0 ? Math.scalb((float) fraction, -24)
            : exponent == 31 ? (fraction == 0 ? Float.POSITIVE_INFINITY : Float.NaN)
            : Math.scalb(1 + fraction / 1024f, exponent - 15);
        return (bits & 32768) == 0 ? value : -value;
    }

    private static Map<String,Object> accessor(int view, int offset, int component, int count, String type) {
        return new LinkedHashMap<>(Map.of("bufferView", view, "byteOffset", offset, "componentType", component, "count", count, "type", type));
    }

    private static <T> int add(List<T> list, T value) {
        int index = list.size();
        list.add(value);
        return index;
    }

    private static void putInt(OutputStream out, int value) throws IOException {
        out.write(value & 255);
        out.write((value >>> 8) & 255);
        out.write((value >>> 16) & 255);
        out.write(value >>> 24);
    }

    private static final class Binary implements AutoCloseable {
        final Path directory;
        final List<Map<String,Object>> views, buffers;
        OutputStream out;
        String filename;
        long offset;

        Binary(Path directory, List<Map<String,Object>> views, List<Map<String,Object>> buffers) {
            this.directory = directory;
            this.views = views;
            this.buffers = buffers;
        }

        int view(ByteArrayOutputStream data, int target, int stride) throws IOException {
            if (out != null && offset + data.size() > BUFFER_TARGET) close();
            if (out == null) {
                filename = "data-" + buffers.size() + ".bin";
                out = new BufferedOutputStream(Files.newOutputStream(directory.resolve(filename)));
                offset = 0;
            }
            var view = new LinkedHashMap<String,Object>(Map.of(
                "buffer", buffers.size(), "byteOffset", offset, "byteLength", data.size()));
            if (target != 0) view.put("target", target);
            if (stride != 0) view.put("byteStride", stride);
            data.writeTo(out);
            offset += data.size();
            while ((offset & 3) != 0) {
                out.write(0);
                offset++;
            }
            return add(views, view);
        }

        public void close() throws IOException {
            if (out == null) return;
            var stream = out;
            out = null;
            stream.close();
            buffers.add(Map.of("uri", filename, "byteLength", offset));
        }
    }
}
