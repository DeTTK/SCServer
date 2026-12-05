package sz.compat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.*;
import java.util.*;
import static sz.compat.MapExportGlb.*;

final class MapExportObjects {
    static final int UNTEXTURED = Integer.MIN_VALUE;

    record Channel(int texture, int component) {}
    record Surface(String name, int diffuse, int normal, int emission, Channel gloss, Channel ao, Channel specular,
                   float alpha, float exponent, float emissionStrength, int alphaMode, boolean twoSided) {}
    record Placement(Object object, Object renderer) {}
    record ModelLoad(Placement placement, long startedAt) {}
    record Instance(String name, float[] transform, List<ModelPart> parts) {}
    record ModelPart(CapturedMesh mesh, Surface surface) {}
    record CapturedMesh(MapExportSpool.Slice data, int attributes, int indices, int tangents) {
        static CapturedMesh save(Mesh mesh, MapExportSpool snapshot) throws IOException {
            int bytes = Math.multiplyExact(Math.addExact(Math.addExact(mesh.vertices.length, mesh.indices.length), mesh.tangents.length), Integer.BYTES);
            ByteBuffer data = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (float value : mesh.vertices) data.putFloat(value);
            for (int index : mesh.indices) data.putInt(index);
            for (float value : mesh.tangents) data.putFloat(value);
            return new CapturedMesh(snapshot.append(data.flip()), mesh.vertices.length, mesh.indices.length, mesh.tangents.length);
        }

        Mesh read(MapExportSpool snapshot) throws IOException {
            ByteBuffer buffer = snapshot.read(data);
            float[] vertices = new float[attributes];
            int[] elements = new int[indices];
            buffer.asFloatBuffer().get(vertices);
            buffer.position(Math.multiplyExact(attributes, Float.BYTES));
            buffer.asIntBuffer().get(elements);
            buffer.position(Math.multiplyExact(Math.addExact(attributes, indices), Integer.BYTES));
            float[] tangentVectors = new float[tangents];
            buffer.asFloatBuffer().get(tangentVectors);
            return new Mesh(vertices, elements, tangentVectors);
        }
    }
    record Mesh(float[] vertices, int[] indices, float[] tangents) {}

    private final Map<Object, CapturedMesh> meshes = new IdentityHashMap<>();
    private final Map<Object, Integer> imageKeys = new HashMap<>();
    private final Map<Object, Surface> materials = new IdentityHashMap<>();
    private static final long MODEL_WAIT_NS = 30_000_000_000L;
    private static final int MODEL_LOAD_WINDOW = 16;
    private final ArrayDeque<ModelLoad> loading = new ArrayDeque<>();
    final List<String> skipped = new ArrayList<>();
    final Map<Integer, Object> textures = new LinkedHashMap<>();
    final List<Instance> instances = new ArrayList<>();
    final List<Placement> placements = new ArrayList<>();
    private int nextRequest;

    MapExportObjects(Object world, Bounds bounds) throws Exception {
        Class<?> managerType = world.getClass().getClassLoader().loadClass("493563411");
        Object manager = MapExport.call(managerType, "try", "493563411", world);
        for (Object object : ((Map<?,?>) MapExport.call(manager, "long", "java.util.Map")).values()) {
            Object box = MapExport.field(object, "finally");
            if (box == null || (double) MapExport.field(box, "class") < bounds.x() ||
                (double) MapExport.field(box, "return") >= bounds.endX() ||
                (double) MapExport.field(box, "default") < bounds.z() ||
                (double) MapExport.field(box, "long") >= bounds.endZ()) continue;
            Object definition = MapExport.field(object, "class");
            if ((boolean) MapExport.field(definition, "class")) continue; // invisible_for_players
            Object shape = MapExport.call(object, "double", "513648291");
            if (shape == null) continue;
            Object ref = MapExport.call(shape, "implements", "1304833431");
            if (ref != null) placements.add(new Placement(object, ref));
        }
        placements.sort(Comparator.comparing(p -> String.valueOf(MapExport.fieldUnchecked(p.object, "import"))));
    }

    void prefetch() throws Exception {
        while (loading.size() < MODEL_LOAD_WINDOW && nextRequest < placements.size()) {
            Placement placement = placements.get(nextRequest++);
            MapExport.call(placement.renderer, "byte", "java.lang.Object");
            loading.addLast(new ModelLoad(placement, System.nanoTime()));
        }
    }

    int remaining() {
        return placements.size() - nextRequest + loading.size();
    }

    void captureNext(Bounds bounds, MapExport.Capture capture) throws Exception {
        prefetch();
        ModelLoad load = loading.removeFirst();
        Placement placement = load.placement;
        Object object = placement.object;
        Object definition = MapExport.field(object, "class");
        Object model = MapExport.call(placement.renderer, "byte", "java.lang.Object");
        if (model == null) {
            String state = String.valueOf(MapExport.field(placement.renderer, "finally"));
            if ("BROKEN".equals(state) || System.nanoTime() - load.startedAt >= MODEL_WAIT_NS) {
                skipped.add(String.valueOf(MapExport.field(definition, "while")) + " / " + placement.renderer + " (" + state + ")");
            } else {
                loading.addLast(load);
            }
            return;
        }
        String name = (String) MapExport.field(definition, "while");
        var parts = new ArrayList<ModelPart>();
        for (Object part : (Object[]) MapExport.field(model, "implements")) {
            Object nativeMaterial = MapExport.field(part, "assert");
            Surface style = materials.get(nativeMaterial);
            if (style == null) {
                style = surface(nativeMaterial);
                materials.put(nativeMaterial, style);
            }
            Object nativeMesh = MapExport.field(part, "short");
            CapturedMesh mesh = meshes.get(nativeMesh);
            if (mesh == null) {
                mesh = CapturedMesh.save(readMesh(nativeMesh, capture), capture.snapshot);
                meshes.put(nativeMesh, mesh);
            }
            parts.add(new ModelPart(mesh, style));
        }
        if (parts.isEmpty()) return;
        float[] transform = matrix(MapExport.field(object, "m"), bounds);
        if (hasShear(transform)) {
            var baked = new ArrayList<ModelPart>();
            for (var part : parts) {
                Mesh mesh = part.mesh.read(capture.snapshot);
                Mesh transformed = bakeLinearTransform(mesh, transform);
                baked.add(new ModelPart(CapturedMesh.save(transformed, capture.snapshot), part.surface));
            }
            parts = baked;
            Arrays.fill(transform, 0, 12, 0);
            transform[0] = transform[5] = transform[10] = 1;
        }
        instances.add(new Instance(name, transform, List.copyOf(parts)));
    }

    private static boolean hasShear(float[] m) {
        for (int a = 0; a < 12; a += 4) {
            for (int b = a + 4; b < 12; b += 4) {
                float dot = m[a] * m[b] + m[a+1] * m[b+1] + m[a+2] * m[b+2];
                float length = length(m[a], m[a+1], m[a+2]) * length(m[b], m[b+1], m[b+2]);
                if (Math.abs(dot) > 0.00001f * length) return true;
            }
        }
        return false;
    }

    private static Mesh bakeLinearTransform(Mesh mesh, float[] m) {
        // A glTF node must decompose into translation, rotation and scale.
        // Bake the linear component into vertices when the Scene Editor applied shear.
        float[] a = cross(m, 4, 8), b = cross(m, 8, 0), c = cross(m, 0, 4);
        float sign = m[0] * a[0] + m[1] * a[1] + m[2] * a[2] < 0 ? -1 : 1;
        float[] result = mesh.vertices.clone();
        int[] indices = mesh.indices;
        float[] tangents = mesh.tangents.clone();
        for (int offset = 0; offset < result.length; offset += 8) {
            float x = result[offset], y = result[offset + 1], z = result[offset + 2];
            float nx = result[offset + 3], ny = result[offset + 4], nz = result[offset + 5];
            for (int i = 0; i < 3; i++) result[offset + i] = m[i] * x + m[4+i] * y + m[8+i] * z;
            normal(result, offset + 3, sign * (a[0]*nx+b[0]*ny+c[0]*nz),
                sign * (a[1]*nx+b[1]*ny+c[1]*nz), sign * (a[2]*nx+b[2]*ny+c[2]*nz));
            if (tangents.length != 0) {
                int t = offset / 2;
                float tx = tangents[t], ty = tangents[t+1], tz = tangents[t+2];
                tangent(tangents, t, result, offset + 3, m[0]*tx+m[4]*ty+m[8]*tz,
                    m[1]*tx+m[5]*ty+m[9]*tz, m[2]*tx+m[6]*ty+m[10]*tz, sign * tangents[t+3]);
            }
        }
        if (sign < 0) {
            indices = indices.clone();
            for (int i = 0; i < indices.length; i += 3) {
                int second = indices[i + 1];
                indices[i + 1] = indices[i + 2];
                indices[i + 2] = second;
            }
        }
        return new Mesh(result, indices, tangents);
    }

    private static float[] cross(float[] v, int a, int b) {
        return new float[]{v[a+1]*v[b+2]-v[a+2]*v[b+1], v[a+2]*v[b]-v[a]*v[b+2], v[a]*v[b+1]-v[a+1]*v[b]};
    }

    private static float length(float x, float y, float z) {
        return (float) Math.sqrt(x*x+y*y+z*z);
    }

    private static void normal(float[] values, int first, float x, float y, float z) {
        float length = length(x, y, z);
        values[first] = length == 0 ? 0 : x / length;
        values[first+1] = length == 0 ? 1 : y / length;
        values[first+2] = length == 0 ? 0 : z / length;
    }

    private static void tangent(float[] vectors, int to, float[] normals, int normal,
                                float x, float y, float z, float handedness) {
        float nx = normals[normal], ny = normals[normal+1], nz = normals[normal+2];
        float parallel = x*nx + y*ny + z*nz;
        x -= parallel*nx;
        y -= parallel*ny;
        z -= parallel*nz;
        if (length(x, y, z) < 1e-6f) {
            // Any perpendicular basis is valid at degenerate UVs.
            x = Math.abs(nx) < .9f ? 0 : -nz;
            y = Math.abs(nx) < .9f ? -nz : 0;
            z = Math.abs(nx) < .9f ? ny : nx;
        }
        normal(vectors, to, x, y, z);
        vectors[to+3] = handedness < 0 ? -1 : 1;
    }

    private static float[] matrix(Object nativeMatrix, Bounds bounds) throws Exception {
        Method method = nativeMatrix.getClass().getMethod("class", int.class, FloatBuffer.class);
        FloatBuffer buffer = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        method.invoke(nativeMatrix, 0, buffer);
        float[] values = new float[16];
        // The game writes three affine rows. glTF stores its matrix by column.
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 4; col++) values[col * 4 + row] = buffer.get(row * 4 + col);
        }
        values[12] -= bounds.x();
        values[14] -= bounds.z();
        values[15] = 1;
        return values;
    }

    private Surface surface(Object material) throws Exception {
        Map<?, ?> properties = (Map<?, ?>) MapExport.field(material, "void");
        Map<String, Channel> channels = new HashMap<>();
        Object[] paths = (Object[]) MapExport.field(material, "h");
        Object[] samplers = (Object[]) MapExport.field(material, "transient");
        if (paths != null && samplers != null) {
            for (Object property : (List<?>) MapExport.field(material, "f")) {
                Object path = MapExport.field(property, "if");
                if (path == null) continue;
                for (int i = 0; i < paths.length; i++) {
                    if (!path.equals(paths[i]) || samplers[i] == null) continue;
                    Object sampler = samplers[i];
                    int key = imageKeys.computeIfAbsent(path, unused -> -1 - imageKeys.size());
                    if (textures.putIfAbsent(key, sampler) == null) MapExport.call(sampler, "default", "int");
                    String channel = String.valueOf(MapExport.field(property, "package"));
                    int component = switch (channel) {
                        case "GREEN" -> 1;
                        case "BLUE" -> 2;
                        case "ALPHA" -> 3;
                        default -> 0;
                    };
                    channels.put((String) MapExport.field(property, "volatile"), new Channel(key, component));
                    break;
                }
            }
        }
        int diffuse = texture(channels, "diffuse map");
        Channel gloss = flag(properties, "alpha as gloss") && diffuse != UNTEXTURED
            ? new Channel(diffuse, 3) : channels.get("gloss map");
        Channel specular = flag(properties, "alpha as specular") && diffuse != UNTEXTURED
            ? new Channel(diffuse, 3) : channels.get("specular map");
        int alphaMode = flag(properties, "alpha blending") ? 2 : flag(properties, "alpha transparency") ? 1 : 0;
        return new Surface(material.toString(), diffuse, texture(channels, "normal map"), texture(channels, "emission map"),
            gloss, channels.get("ao map"), specular, unit(number(properties, "alpha factor", 1)),
            number(properties, "specular exponent", 45), Math.max(0, number(properties, "emission glow", 1)),
            alphaMode, flag(properties, "back faces"));
    }

    private static int texture(Map<String, Channel> channels, String name) {
        Channel channel = channels.get(name);
        return channel == null ? UNTEXTURED : channel.texture;
    }

    private static boolean flag(Map<?, ?> properties, String name) throws ReflectiveOperationException {
        Object property = properties.get(name);
        return property != null && (boolean) MapExport.field(property, "throw");
    }

    private static float number(Map<?, ?> properties, String name, float fallback) throws ReflectiveOperationException {
        Object property = properties.get(name);
        float value = property == null ? fallback : (float) MapExport.field(property, "default");
        return Float.isFinite(value) ? value : fallback;
    }

    private static float unit(float value) {
        return Math.max(0, Math.min(1, value));
    }

    private static Mesh readMesh(Object mesh, MapExport.Capture capture) throws Exception {
        int count = (int) MapExport.field(mesh, "while");
        Object resource = MapExport.field(mesh, "assert");
        Object scales = MapExport.call(resource, "public", "1184405233");
        float scale = (float) MapExport.field(scales, "extends") / 32767f;
        float uvScale = (float) MapExport.field(scales, "catch") / 32767f;
        int pos = (int) MapExport.field(mesh, "char"), uv = (int) MapExport.field(mesh, "boolean"), normal = (int) MapExport.field(mesh, "catch");
        boolean wide = (boolean) MapExport.call(mesh, "final", "boolean");
        boolean tangentPresent = (boolean) MapExport.call(resource, "protected", "boolean");
        int tangent = tangentPresent ? (int) MapExport.field(mesh, "implements") : 0;
        ByteBuffer data = capture.readBuffer(MapExport.field(mesh, "void"));
        ByteBuffer elements = capture.readBuffer(MapExport.field(mesh, "synchronized"));
        if (count < 1 || pos < 0 || uv < 0 || normal < 0 || pos + (long) count * 8 > data.capacity()
                || uv + (long) count * 4 > data.capacity() || normal + (long) count * 4 > data.capacity()
                || (tangentPresent && (tangent < 0 || tangent + (long) count * 4 > data.capacity()))
                || elements.capacity() % (wide ? 12 : 6) != 0) {
            throw new IllegalStateException("Неподдерживаемая геометрия объекта: " + mesh);
        }
        int indexCount = elements.capacity() / (wide ? 4 : 2);
        float[] attributes = new float[count * 8];
        float[] tangents = new float[tangentPresent ? count * 4 : 0];
        for (int i = 0; i < count; i++) {
            int o = i * 8, p = pos + i * 8, t = uv + i * 4, n = normal + i * 4;
            for (int axis = 0; axis < 3; axis++) attributes[o + axis] = data.getShort(p + axis * 2) * scale;
            normal(attributes, o + 3, data.get(n), data.get(n + 1), data.get(n + 2));
            attributes[o + 6] = data.getShort(t) * uvScale;
            attributes[o + 7] = data.getShort(t + 2) * uvScale;
            if (tangentPresent) {
                int vec = tangent + i * 4;
                tangent(tangents, i * 4, attributes, o + 3, data.get(vec), data.get(vec+1), data.get(vec+2), data.get(vec+3));
            }
        }
        int[] indices = new int[indexCount];
        for (int i = 0; i < indices.length; i++) {
            int value = wide ? elements.getInt() : Short.toUnsignedInt(elements.getShort());
            if (value < 0 || value >= count) throw new IllegalStateException("Индекс за границей модели: " + mesh);
            indices[i] = value;
        }
        return new Mesh(attributes, indices, tangents);
    }
}
