package sz.compat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.*;
import java.util.*;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL45;
import static sz.compat.MapExportGlb.*;

final class MapExportObjects {
    static final int UNTEXTURED = Integer.MIN_VALUE;

    record TextureSource(int id, int width, int height) {}
    record Instance(String name, float[] transform, List<ModelPart> parts) {}
    record ModelPart(CapturedMesh mesh, int image) {}
    record CapturedMesh(MapExportSpool.Slice data, int attributes, int indices) {
        static CapturedMesh save(Mesh mesh, MapExportSpool snapshot) throws IOException {
            int bytes = Math.multiplyExact(Math.addExact(mesh.vertices.length, mesh.indices.length), Integer.BYTES);
            ByteBuffer data = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (float value : mesh.vertices) data.putFloat(value);
            for (int index : mesh.indices) data.putInt(index);
            return new CapturedMesh(snapshot.append(data.flip()), mesh.vertices.length, mesh.indices.length);
        }

        Mesh read(MapExportSpool snapshot) throws IOException {
            ByteBuffer buffer = snapshot.read(data);
            float[] vertices = new float[attributes];
            int[] elements = new int[indices];
            buffer.asFloatBuffer().get(vertices);
            buffer.position(Math.multiplyExact(attributes, Float.BYTES));
            buffer.asIntBuffer().get(elements);
            return new Mesh(vertices, elements);
        }
    }
    record Mesh(float[] vertices, int[] indices) {}

    private final Map<Object, CapturedMesh> meshes = new IdentityHashMap<>();
    private final Map<Integer, Integer> imageKeys = new HashMap<>();
    final Map<Integer, TextureSource> textures = new LinkedHashMap<>();
    final List<Instance> instances = new ArrayList<>();
    final List<Object> placements = new ArrayList<>();

    MapExportObjects(Object world, Bounds bounds) throws Exception {
        Class<?> managerType = world.getClass().getClassLoader().loadClass("493563411");
        Object manager = MapExport.call(managerType, "try", "493563411", world);
        for (Object object : ((Map<?,?>) MapExport.call(manager, "long", "java.util.Map")).values()) {
            float x = (float) MapExport.call(object, "case", "float"), z = (float) MapExport.call(object, "throw", "float");
            if (x < bounds.x() || x >= bounds.endX() || z < bounds.z() || z >= bounds.endZ()) continue;
            Object definition = MapExport.field(object, "class");
            Object ref = MapExport.call(definition, "default", "1304833431");
            if (ref != null && MapExport.field(ref, "implements") != null) placements.add(object);
        }
        placements.sort(Comparator.comparing(o -> String.valueOf(MapExport.fieldUnchecked(o, "import"))));
    }

    void capture(Object placement, Bounds bounds, MapExport.Capture capture) throws Exception {
        Object definition = MapExport.field(placement, "class");
        Object ref = MapExport.call(definition, "default", "1304833431");
        Object model = MapExport.field(ref, "implements");
        if (model == null) return;
        String name = (String) MapExport.field(definition, "while");
        var parts = new ArrayList<ModelPart>();
        for (Object part : (Object[]) MapExport.field(model, "implements")) {
            Object nativeMaterial = MapExport.field(part, "assert");
            TextureSource image = diffuse(nativeMaterial);
            Object nativeMesh = MapExport.field(part, "short");
            CapturedMesh mesh = meshes.get(nativeMesh);
            if (mesh == null) {
                mesh = CapturedMesh.save(readMesh(nativeMesh, capture), capture.snapshot);
                meshes.put(nativeMesh, mesh);
            }
            int key = UNTEXTURED;
            if (image != null) {
                key = imageKeys.computeIfAbsent(image.id, unused -> -1 - imageKeys.size());
                textures.putIfAbsent(key, image);
            }
            parts.add(new ModelPart(mesh, key));
        }
        if (parts.isEmpty()) return;
        float[] transform = matrix(MapExport.field(placement, "m"), bounds);
        if (hasShear(transform)) {
            var baked = new ArrayList<ModelPart>();
            for (var part : parts) {
                Mesh mesh = part.mesh.read(capture.snapshot);
                Mesh transformed = bakeLinearTransform(mesh, transform);
                baked.add(new ModelPart(CapturedMesh.save(transformed, capture.snapshot), part.image));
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
        for (int offset = 0; offset < result.length; offset += 8) {
            float x = result[offset], y = result[offset + 1], z = result[offset + 2];
            float nx = result[offset + 3], ny = result[offset + 4], nz = result[offset + 5];
            for (int i = 0; i < 3; i++) result[offset + i] = m[i] * x + m[4+i] * y + m[8+i] * z;
            normal(result, offset + 3, sign * (a[0]*nx+b[0]*ny+c[0]*nz),
                sign * (a[1]*nx+b[1]*ny+c[1]*nz), sign * (a[2]*nx+b[2]*ny+c[2]*nz));
        }
        if (sign < 0) {
            indices = indices.clone();
            for (int i = 0; i < indices.length; i += 3) {
                int second = indices[i + 1];
                indices[i + 1] = indices[i + 2];
                indices[i + 2] = second;
            }
        }
        return new Mesh(result, indices);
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

    private static TextureSource diffuse(Object material) throws Exception {
        Object diffuse = null;
        for (Object property : (List<?>) MapExport.field(material, "f")) {
            if ("diffuse map".equals(MapExport.field(property, "volatile"))) {
                diffuse = MapExport.field(property, "if");
                break;
            }
        }
        if (diffuse == null) return null;
        Object[] paths = (Object[]) MapExport.field(material, "h");
        if (paths == null) return null;
        Object[] samplers = (Object[]) MapExport.field(material, "transient");
        for (int i = 0; i < paths.length; i++) {
            if (!diffuse.equals(paths[i])) continue;
            int id = (int) MapExport.call(samplers[i], "default", "int");
            if (id <= 0 || !GL11.glIsTexture(id)) return null;
            int width = GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_WIDTH);
            int height = GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_HEIGHT);
            return width > 0 && height > 0 ? new TextureSource(id, width, height) : null;
        }
        return null;
    }

    private static Mesh readMesh(Object mesh, MapExport.Capture capture) throws Exception {
        int count = (int) MapExport.field(mesh, "while");
        Object resource = MapExport.field(mesh, "assert");
        Object scales = MapExport.call(resource, "public", "1184405233");
        float scale = (float) MapExport.field(scales, "extends") / 32767f;
        float uvScale = (float) MapExport.field(scales, "catch") / 32767f;
        int pos = (int) MapExport.field(mesh, "char"), uv = (int) MapExport.field(mesh, "boolean"), normal = (int) MapExport.field(mesh, "catch");
        boolean wide = (boolean) MapExport.call(mesh, "final", "boolean");
        ByteBuffer data = capture.readBuffer(MapExport.field(mesh, "void"));
        ByteBuffer elements = capture.readBuffer(MapExport.field(mesh, "synchronized"));
        if (count < 1 || pos < 0 || uv < 0 || normal < 0 || pos + (long) count * 8 > data.capacity()
                || uv + (long) count * 4 > data.capacity() || normal + (long) count * 4 > data.capacity()
                || elements.capacity() % (wide ? 12 : 6) != 0) {
            throw new IllegalStateException("Неподдерживаемая геометрия объекта: " + mesh);
        }
        int indexCount = elements.capacity() / (wide ? 4 : 2);
        float[] attributes = new float[count * 8];
        for (int i = 0; i < count; i++) {
            int o = i * 8, p = pos + i * 8, t = uv + i * 4, n = normal + i * 4;
            for (int axis = 0; axis < 3; axis++) attributes[o + axis] = data.getShort(p + axis * 2) * scale;
            normal(attributes, o + 3, data.get(n), data.get(n + 1), data.get(n + 2));
            attributes[o + 6] = data.getShort(t) * uvScale;
            attributes[o + 7] = data.getShort(t + 2) * uvScale;
        }
        int[] indices = new int[indexCount];
        for (int i = 0; i < indices.length; i++) {
            int value = wide ? elements.getInt() : Short.toUnsignedInt(elements.getShort());
            if (value < 0 || value >= count) throw new IllegalStateException("Индекс за границей модели: " + mesh);
            indices[i] = value;
        }
        return new Mesh(attributes, indices);
    }
}
