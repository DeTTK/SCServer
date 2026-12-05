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
import sz.compat.MapExportObjects.Surface;

final class MapExportGlb {
    private static final int TERRAIN_BATCH_BYTES = 8 * 1024 * 1024;
    private static final long GLB_LIMIT = 0xffff_ffffL;
    record Bounds(int x, int z, int endX, int endZ) {}
    record Draw(int x, int y, int z, int pass, MapExportSpool.Slice bytes) {}
    record Texture(int width, int height, int internalFormat, MapExportSpool.Slice rgba) {}
    record Material(int layer, int pass) {}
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
        final float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        final float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        int count;

        void quad(float[][] v) throws IOException {
            boolean first = triangle(v, 0, 1, 2);
            boolean second = triangle(v, 0, 2, 3);
            if (!first && !second) return;
            for (float[] vertex : v) {
                vertex(vertex, 0);
            }
            count += 4;
        }

        Primitive() {}

        Primitive(MapExportObjects.Mesh mesh) throws IOException {
            float[] values = mesh.vertices();
            for (int i = 0; i < values.length; i += 8) vertex(values, i);
            count = values.length / 8;
            for (int index : mesh.indices()) putInt(indices, index);
            for (float value : mesh.tangents()) putInt(tangents, Float.floatToRawIntBits(value));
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

    private static void decodeTerrain(Draw draw, BufferTerrain batch, Bounds bounds, int stride, MapExportSpool snapshot) throws IOException {
        ByteBuffer data = snapshot.read(draw.bytes);
        float[][] quad = batch.quad;
        for (int base = 0; base < data.limit(); base += 4 * stride) {
            int layer = Short.toUnsignedInt(data.getShort(base + 24));
            for (int i = 0; i < 4; i++) {
                int offset = base + i * stride;
                float[] v = quad[i];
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
            }
            batch.geometry.computeIfAbsent(new Material(layer, draw.pass), unused -> new Primitive()).quad(quad);
        }
    }

    private static final class BufferTerrain {
        final Map<Material, Primitive> geometry = new LinkedHashMap<>();
        final float[][] quad = new float[4][8];
    }

    static Result write(Path target, Bounds bounds, int stride, List<Draw> draws, Map<Integer, Texture> textures,
                       List<MapExportObjects.Instance> objects, List<String> skipped, MapExportSpool snapshot) throws IOException {
        Set<List<Integer>> sections = new HashSet<>();
        List<Object> views = new ArrayList<>(), accessors = new ArrayList<>(), primitives = new ArrayList<>();
        Materials appearance = new Materials(textures, snapshot);
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path binary = Files.createTempFile(parent, ".export-", ".bin");
        Path pending = null;
        List<Object> nodes = new ArrayList<>(), meshes = new ArrayList<>();
        List<Integer> roots = new ArrayList<>();
        roots.add(add(nodes, Map.of("name", "Terrain", "mesh", add(meshes, Map.of("primitives", primitives)),
            "extras", Map.of("worldOrigin", List.of(bounds.x, 0, bounds.z), "columns", List.of(bounds.x, bounds.z, bounds.endX, bounds.endZ)))));
        long triangles = 0;
        try {
            pending = Files.createTempFile(parent, ".export-", ".glb");
            long binarySize;
            try (var bin = new Binary(binary, views)) {
                BufferTerrain batch = new BufferTerrain();
                int bytes = 0;
                for (int next = 0; next < draws.size(); next++) {
                    Draw draw = draws.get(next);
                    sections.add(List.of(draw.x, draw.y, draw.z));
                    decodeTerrain(draw, batch, bounds, stride, snapshot);
                    bytes += draw.bytes.size();
                    if (bytes < TERRAIN_BATCH_BYTES && next + 1 < draws.size()) continue;
                    for (var entry : batch.geometry.entrySet()) {
                        Primitive primitive = entry.getValue();
                        if (primitive.count == 0) continue;
                        Material style = entry.getKey();
                        int material = appearance.terrain(style, bin);
                        primitives.add(primitive(bin, accessors, primitive, material, false));
                        triangles += primitive.indices.size() / (3 * Integer.BYTES);
                    }
                    batch.geometry.clear();
                    bytes = 0;
                }
                Map<MapExportObjects.ModelPart, Map<String,Object>> emitted = new HashMap<>();
                Map<List<MapExportObjects.ModelPart>, Integer> shared = new HashMap<>();
                for (var object : objects) {
                    Integer mesh = shared.get(object.parts());
                    if (mesh == null) {
                        var parts = new ArrayList<>();
                        for (var part : object.parts()) {
                            var exported = emitted.get(part);
                            if (exported == null) {
                                int material = appearance.surface(part.surface(), bin);
                                exported = primitive(bin, accessors, new Primitive(part.mesh().read(snapshot)), material, textures.containsKey(part.surface().normal()));
                                emitted.put(part, exported);
                                triangles += part.mesh().indices() / 3;
                            }
                            parts.add(exported);
                        }
                        mesh = add(meshes, Map.of("primitives", parts));
                        shared.put(object.parts(), mesh);
                    }
                    roots.add(add(nodes, Map.of("name", object.name(), "mesh", mesh, "matrix", object.transform())));
                }
                binarySize = bin.pad();
            }
            if (primitives.isEmpty()) throw new IOException("В выбранной области нет полигонов");
            var document = new LinkedHashMap<String,Object>();
            document.put("asset", Map.of("version", "2.0", "generator", "BSCPCRAFT Map Export"));
            document.put("scene", 0);
            document.put("scenes", List.of(Map.of("nodes", roots)));
            document.put("nodes", nodes);
            document.put("meshes", meshes);
            document.put("buffers", List.of(Map.of("byteLength", binarySize)));
            document.put("bufferViews", views);
            document.put("accessors", accessors);
            document.put("materials", appearance.materials);
            document.put("textures", appearance.textures);
            document.put("images", appearance.images);
            if (!appearance.extensions.isEmpty()) document.put("extensionsUsed", appearance.extensions);
            if (!skipped.isEmpty()) document.put("extras", Map.of("unavailableSceneAssets", skipped));
            document.put("samplers", List.of(Map.of("magFilter",9729,"minFilter",9987,"wrapS",10497,"wrapT",10497)));
            byte[] json = new Gson().toJson(document).getBytes(StandardCharsets.UTF_8);
            int jsonSize = (json.length + 3) & ~3;
            long totalSize = 28L + jsonSize + binarySize;
            if (totalSize > GLB_LIMIT) throw new IOException("Один файл GLB может занимать до 4 ГиБ. Выберите меньшую область.");
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(pending))) {
                putInt(out, 0x46546c67);
                putInt(out, 2);
                putInt(out, (int) totalSize);
                putInt(out, jsonSize);
                putInt(out, 0x4e4f534a);
                out.write(json);
                for (int i = json.length; i < jsonSize; i++) out.write(' ');
                putInt(out, (int) binarySize);
                putInt(out, 0x004e4942);
                Files.copy(binary, out);
            }
            try {
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(pending, target);
            }
        } finally {
            if (pending != null) Files.deleteIfExists(pending);
            Files.deleteIfExists(binary);
        }
        return new Result(target.toAbsolutePath(), triangles, appearance.textures.size(), sections.size(), objects.size(), skipped.size());
    }

    private static Map<String,Object> primitive(Binary bin, List<Object> accessors, Primitive primitive, int material, boolean useTangents) throws IOException {
        int vertexView = bin.view(primitive.vertices, 34962, 32);
        int indexView = bin.view(primitive.indices, 34963, 0);
        var position = accessor(vertexView, 0, 5126, primitive.count, "VEC3");
        position.put("min", primitive.min);
        position.put("max", primitive.max);
        var attrs = new LinkedHashMap<String,Integer>();
        attrs.put("POSITION", add(accessors, position));
        attrs.put("NORMAL", add(accessors, accessor(vertexView, 12, 5126, primitive.count, "VEC3")));
        attrs.put("TEXCOORD_0", add(accessors, accessor(vertexView, 24, 5126, primitive.count, "VEC2")));
        if (useTangents && primitive.tangents.size() != 0) {
            attrs.put("TANGENT", add(accessors, accessor(bin.view(primitive.tangents, 34962, 0), 0, 5126, primitive.count, "VEC4")));
        }
        int indices = primitive.indices.size() / Integer.BYTES;
        return Map.of("attributes", attrs, "indices", add(accessors, accessor(indexView, 0, 5125, indices, "SCALAR")), "material", material);
    }

    private enum ImageUse { COLOR, NORMAL, ROUGHNESS, OCCLUSION, SPECULAR }

    private record ImageKey(int layer, ImageUse use, int component) {}

    private static final class Materials {
        final List<Object> materials = new ArrayList<>(), images = new ArrayList<>(), textures = new ArrayList<>();
        final Set<String> extensions = new LinkedHashSet<>();
        final Map<Material, Integer> terrain = new HashMap<>();
        final Map<Surface, Integer> objects = new HashMap<>();
        final Map<ImageKey, Integer> imagesByKey = new HashMap<>();
        final Map<Integer, Texture> pixels;
        final MapExportSpool snapshot;

        Materials(Map<Integer, Texture> pixels, MapExportSpool snapshot) {
            this.pixels = pixels;
            this.snapshot = snapshot;
        }

        int terrain(Material style, Binary bin) throws IOException {
            Integer cached = terrain.get(style);
            if (cached != null) return cached;
            String name = "Terrain " + style.layer + " / " + style.pass;
            var result = new LinkedHashMap<String,Object>();
            var pbr = new LinkedHashMap<String,Object>(Map.of("metallicFactor", 0, "roughnessFactor", 1));
            if (!texture(pbr, "baseColorTexture", style.layer, ImageUse.COLOR, 0, bin)) {
                throw new IOException("Текстурный слой отсутствует: " + style.layer);
            }
            result.put("name", name);
            result.put("pbrMetallicRoughness", pbr);
            transparency(result, style.pass, style.pass != 0);
            int index = add(materials, result);
            terrain.put(style, index);
            return index;
        }

        int surface(Surface style, Binary bin) throws IOException {
            Integer cached = objects.get(style);
            if (cached != null) return cached;
            var result = new LinkedHashMap<String,Object>();
            var pbr = new LinkedHashMap<String,Object>();
            result.put("name", style.name());
            result.put("pbrMetallicRoughness", pbr);
            pbr.put("metallicFactor", 0);
            pbr.put("baseColorFactor", List.of(1, 1, 1, style.alpha()));
            texture(pbr, "baseColorTexture", style.diffuse(), ImageUse.COLOR, 0, bin);
            texture(result, "normalTexture", style.normal(), ImageUse.NORMAL, 0, bin);
            if (!texture(pbr, "metallicRoughnessTexture", style.gloss(), ImageUse.ROUGHNESS, bin)) {
                // Approximate the native Phong lobe with an equivalent GGX roughness.
                pbr.put("roughnessFactor", Math.sqrt(2 / (Math.max(0, style.exponent()) + 2)));
            }
            texture(result, "occlusionTexture", style.ao(), ImageUse.OCCLUSION, bin);
            var activeExtensions = new LinkedHashMap<String,Object>();
            if (texture(result, "emissiveTexture", style.emission(), ImageUse.COLOR, 0, bin)) {
                float emission = Math.min(1, style.emissionStrength());
                result.put("emissiveFactor", List.of(emission, emission, emission));
                if (style.emissionStrength() > 1) {
                    activeExtensions.put("KHR_materials_emissive_strength", Map.of("emissiveStrength", style.emissionStrength()));
                }
            }
            var specular = new LinkedHashMap<String,Object>();
            if (texture(specular, "specularTexture", style.specular(), ImageUse.SPECULAR, bin)) {
                activeExtensions.put("KHR_materials_specular", specular);
            }
            if (!activeExtensions.isEmpty()) {
                result.put("extensions", activeExtensions);
                extensions.addAll(activeExtensions.keySet());
            }
            transparency(result, style.alphaMode(), style.twoSided());
            int index = add(materials, result);
            objects.put(style, index);
            return index;
        }

        private boolean texture(Map<String,Object> owner, String name, Channel channel, ImageUse use, Binary bin) throws IOException {
            return channel != null && texture(owner, name, channel.texture(), use, channel.component(), bin);
        }

        private boolean texture(Map<String,Object> owner, String name, int layer, ImageUse use, int component, Binary bin) throws IOException {
            Texture source = pixels.get(layer);
            if (source == null) return false;
            ImageKey key = new ImageKey(layer, use, component);
            Integer index = imagesByKey.get(key);
            if (index == null) {
                var png = new ByteArrayOutputStream();
                ImageIO.write(image(source, snapshot.read(source.rgba), key), "PNG", png);
                String label = (layer < 0 ? "Object " + (-layer) : "Terrain " + layer) + " " + use.name();
                int image = add(images, Map.of("name", label, "mimeType", "image/png", "bufferView", bin.view(png, 0, 0)));
                index = add(textures, Map.of("sampler", 0, "source", image));
                imagesByKey.put(key, index);
            }
            owner.put(name, Map.of("index", index));
            return true;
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
                    case NORMAL -> 0xff000000 | r << 16 | g << 8 | normalBlue(texture.internalFormat, r, g, b);
                    case ROUGHNESS -> 0xff000000 | (255 - channel) << 8;
                    case OCCLUSION -> 0xff000000 | channel << 16;
                    case SPECULAR -> channel << 24 | 0x00ffffff;
                };
            }
            image.setRGB(0,y,row.length,1,row,0,row.length);
        }
        return image;
    }

    private static int normalBlue(int format, int red, int green, int blue) {
        // Unsigned BC5 stores only tangent X and Y.
        if (format != 0x8dbd) return blue;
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

    private static int add(List<Object> list, Object value) {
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
        final OutputStream out;
        final List<Object> views;
        long offset;

        Binary(Path path, List<Object> views) throws IOException {
            out = new BufferedOutputStream(Files.newOutputStream(path));
            this.views = views;
        }

        int view(ByteArrayOutputStream data, int target, int stride) throws IOException {
            pad();
            if (offset + data.size() > GLB_LIMIT) throw new IOException("Один файл GLB может занимать до 4 ГиБ. Выберите меньшую область.");
            var view = new LinkedHashMap<String,Object>(Map.of("buffer", 0, "byteOffset", offset, "byteLength", data.size()));
            if (target != 0) view.put("target", target);
            if (stride != 0) view.put("byteStride", stride);
            data.writeTo(out);
            offset += data.size();
            return add(views, view);
        }

        long pad() throws IOException {
            while ((offset & 3) != 0) {
                out.write(0);
                offset++;
            }
            return offset;
        }

        public void close() throws IOException { out.close(); }
    }
}
