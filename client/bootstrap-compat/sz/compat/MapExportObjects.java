package sz.compat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.*;
import java.util.*;
import static sz.compat.MapExportGlb.*;

final class MapExportObjects {
    static final int UNTEXTURED = Integer.MIN_VALUE;

    record Channel(int texture, int component) {}
    record Color(float r, float g, float b) {
        float max() { return Math.max(r, Math.max(g, b)); }
        List<Float> scaled(float scale) { return List.of(unit(r * scale), unit(g * scale), unit(b * scale)); }
        Color multiply(Color other) { return new Color(r * other.r, g * other.g, b * other.b); }
    }
    record Paint(Color color, float strength) {}
    record DiffuseSkin(int texture, Channel mask, float scale) {}
    record Biome(int species, boolean normalMask) {
        String attribute() { return "gameBiome" + species; }
    }
    enum VertexMask { NONE, TREE_ALPHA, COLOR_RED }
    record SnowTint(Color color, boolean tree) {}
    record Surface(String name, int diffuse, int normal, int emission, Channel gloss, Channel ao, Channel specular,
                   Color diffuseColor, Color specularColor, Color emissionColor, String lighting,
                   float alpha, float exponent, float emissionStrength, int alphaMode, boolean twoSided, DiffuseSkin skin,
                   Channel paintMask, boolean glass, Biome biome, boolean treeShading, String water, boolean disableSnow, SnowTint snowTint) {
        boolean leaf() { return isFoliage(alphaMode, treeShading, biome, diffuse); }
        VertexMask mask() {
            if (snowTint != null && !snowTint.tree) return VertexMask.COLOR_RED;
            return treeShading || snowTint != null ? VertexMask.TREE_ALPHA : VertexMask.NONE;
        }
    }
    record Placement(String key, String name, Object renderer, float[] transform, Color tint, Color emission, Paint paint, int light, Object source) {}
    record ModelLoad(Placement placement, long startedAt) {}
    record Instance(String name, float[] transform, List<ModelPart> parts, int light, Map<String,List<Float>> biomeColors) {}
    record ModelPart(CapturedMesh mesh, Surface surface, Color tint, Color emission, Paint paint) {}
    record CapturedMesh(MapExportSpool.Slice data, int attributes, int indices, int tangents, int secondaryUv, int shadeBytes) {
        static CapturedMesh save(Mesh mesh, MapExportSpool snapshot) throws IOException {
            int bytes = Math.multiplyExact(Math.addExact(Math.addExact(mesh.vertices.length, mesh.indices.length),
                Math.addExact(mesh.tangents.length, mesh.secondaryUv.length)), Integer.BYTES);
            ByteBuffer data = ByteBuffer.allocate(Math.addExact(bytes, mesh.shade.length)).order(ByteOrder.LITTLE_ENDIAN);
            for (float value : mesh.vertices) data.putFloat(value);
            for (int index : mesh.indices) data.putInt(index);
            for (float value : mesh.tangents) data.putFloat(value);
            for (float value : mesh.secondaryUv) data.putFloat(value);
            data.put(mesh.shade);
            return new CapturedMesh(snapshot.append(data.flip()), mesh.vertices.length, mesh.indices.length, mesh.tangents.length, mesh.secondaryUv.length, mesh.shade.length);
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
            buffer.position(buffer.position() + Math.multiplyExact(tangents, Float.BYTES));
            float[] secondary = new float[secondaryUv];
            buffer.asFloatBuffer().get(secondary);
            buffer.position(buffer.position() + Math.multiplyExact(secondaryUv, Float.BYTES));
            byte[] shade = new byte[shadeBytes];
            buffer.get(shade);
            return new Mesh(vertices, elements, tangentVectors, secondary, shade);
        }
    }
    record Mesh(float[] vertices, int[] indices, float[] tangents, float[] secondaryUv, byte[] shade) {
        Mesh {
            if (shade.length != 0 && shade.length != vertices.length / 8)
                throw new IllegalArgumentException("Invalid tree shading count");
        }
    }

    private final Map<Object, CapturedMesh> meshes = new IdentityHashMap<>();
    private final Map<Object, CapturedMesh> maskMeshes = new IdentityHashMap<>();
    private final Map<Object, CapturedMesh> shadedMeshes = new IdentityHashMap<>();
    private final Map<Object, Integer> imageKeys = new HashMap<>();
    private final Map<Object, Surface> materials = new IdentityHashMap<>();
    private static final long MODEL_WAIT_NS = 30_000_000_000L;
    private static final int MODEL_LOAD_WINDOW = 16;
    private final ArrayDeque<ModelLoad> loading = new ArrayDeque<>();
    final List<String> skipped = new ArrayList<>();
    final Set<Integer> foliage = new HashSet<>();
    final Map<Integer, Object> textures = new LinkedHashMap<>();
    final List<Instance> instances = new ArrayList<>();
    final List<Placement> placements = new ArrayList<>();
    private int nextRequest;
    private final Method sample;
    private final Map<Object,float[]> crowns = new IdentityHashMap<>();

    private final Set<String> seen = new HashSet<>(), lightSources = new HashSet<>();
    MapExportObjects(Object world, MapExportCycles cycles, MapExportSnow snow) throws Exception {
        sample = cycles == null || snow != null ? null : world.getClass().getMethod("int",
            int.class, int.class, int.class, int.class);
    }
    void clearPage() {
        if (remaining() != 0) throw new IllegalStateException("Объекты участка ещё не готовы");
        placements.clear();
        nextRequest = 0;
    }
    void collect(Object world, Bounds bounds, MapExportCycles cycles, MapExportSnow snow, MapExportPlan.Page page) throws Exception {
        Class<?> managerType = world.getClass().getClassLoader().loadClass("493563411");
        Object manager = MapExport.call(managerType, "try", "493563411", world);
        for (var entry : ((Map<?,?>) MapExport.call(manager, "long", "java.util.Map")).entrySet()) {
            Object object = entry.getValue();
            // The object's optional group can be shared or null. The scene
            // registry key is the persistent identity across reloaded chunks.
            String key = entry.getKey().toString();
            if (cycles != null && lightSources.add(key)) cycles.light(object, bounds);
            Object box = MapExport.field(object, "finally");
            if (box == null || (double) MapExport.field(box, "class") < bounds.x() ||
                (double) MapExport.field(box, "return") >= bounds.endX() ||
                (double) MapExport.field(box, "default") < bounds.z() ||
                (double) MapExport.field(box, "long") >= bounds.endZ()) continue;
            if (page != null && !page.touches((double) MapExport.field(box, "return"), (double) MapExport.field(box,"long"),
                    (double) MapExport.field(box,"class"), (double) MapExport.field(box,"default"))) continue;
            Object definition = MapExport.field(object, "class");
            if ((boolean) MapExport.field(definition, "class")) continue; // invisible_for_players
            Object shape = MapExport.call(object, "double", "513648291");
            if (shape == null || !seen.add(key)) continue;
            // Slot zero always holds the finest geometry. The no-argument
            // getter can skip tessellated variants, and the live LOD can be a billboard.
            Object ref = lodZero((Object[]) MapExport.field(shape, "try"));
            if (ref == null) {
                skipped.add(MapExport.field(definition,"while") + " / LOD 0");
            } else {
                float strength = unit((float)MapExport.field(object,"public"));
                Paint paint = strength > 0 ? new Paint(vectorColor(MapExport.field(object,"extends")), strength) : null;
                float[] transform = matrix(MapExport.field(object,"m"),bounds);
                // The snow shader takes its sky factor directly from the instance
                // (including the all-bits-set default). Sampling the cell at the pivot
                // instead loses snow on buried props, raised shelves and trees.
                int light = snow != null ? (int)MapExport.call(object, "instanceof", "int")
                    : sample == null ? -1 : (int) sample.invoke(world,
                    bounds.x() + (int)Math.floor(transform[12]), (int)Math.floor(transform[13]),
                    bounds.z() + (int)Math.floor(transform[14]), 0);
                placements.add(new Placement(key,
                    (String)MapExport.field(definition,"while"), ref, transform,
                    multiplier(MapExport.field(object,"continue")), multiplier(MapExport.field(object,"do")), paint, light, cycles == null ? null : object));
            }
        }
        placements.sort(Comparator.comparing(Placement::key));
    }

    static Object lodZero(Object[] variants) {
        return variants.length == 0 ? null : variants[0];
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

    void captureNext(MapExport.Capture capture) throws Exception {
        prefetch();
        ModelLoad load = loading.removeFirst();
        Placement placement = load.placement;
        Object model = MapExport.call(placement.renderer, "byte", "java.lang.Object");
        if (model == null) {
            String state = String.valueOf(MapExport.field(placement.renderer, "finally"));
            if ("BROKEN".equals(state) || System.nanoTime() - load.startedAt >= MODEL_WAIT_NS) {
                skipped.add(placement.name + " / " + placement.renderer + " (" + state + ")");
            } else {
                loading.addLast(load);
            }
            return;
        }
        String name = placement.name;
        Color tint = placement.tint;
        Paint paint = placement.paint;
        var parts = new ArrayList<ModelPart>();
        Map<String,List<Float>> biomes = null;
        float[] crown = null;
        for (Object part : (Object[]) MapExport.field(model, "implements")) {
            Object nativeMaterial = MapExport.field(part, "assert");
            Surface style = materials.get(nativeMaterial);
            if (style == null) {
                style = surface(nativeMaterial, capture.cycles, capture.snow != null);
                materials.put(nativeMaterial, style);
                if (style.leaf()) foliage.add(style.diffuse);
            }
            if (placement.source != null && style.biome != null) {
                if (biomes == null) biomes = new HashMap<>();
                if (!biomes.containsKey(style.biome.attribute())) {
                    Color rgb = biomeColor(placement.source, style.biome.species);
                    biomes.put(style.biome.attribute(), List.of(rgb.r, rgb.g, rgb.b));
                }
            }
            Object nativeMesh = MapExport.field(part, "short");
            VertexMask mask = style.mask();
            var cache = switch (mask) {
                case NONE -> meshes;
                case TREE_ALPHA -> shadedMeshes;
                case COLOR_RED -> maskMeshes;
            };
            CapturedMesh mesh = cache.get(nativeMesh);
            if (mesh == null) {
                Mesh geometry = readMesh(nativeMesh, capture, mask, false);
                mesh = CapturedMesh.save(geometry, capture.snapshot);
                if (sample != null && style.leaf()) crowns.put(nativeMesh, leafCenter(geometry.vertices));
                cache.put(nativeMesh, mesh);
            }
            if (sample != null && style.leaf() && crown == null) {
                crown = crowns.get(nativeMesh);
                if (crown == null) {
                    crown = leafCenter(mesh.read(capture.snapshot).vertices);
                    crowns.put(nativeMesh, crown);
                }
            }
            parts.add(new ModelPart(mesh, style, tint, placement.emission, style.paintMask == null ? null : paint));
        }
        if (parts.isEmpty()) return;
        float[] transform = placement.transform;
        int light = placement.light;
        if (crown != null) {
            // The pivot is often buried in a solid block. Sample the live
            // lightmap at the foliage itself, including scale and rotation.
            light = (int) sample.invoke(capture.world,
                capture.bounds.x() + cell(transform, crown, 0), cell(transform, crown, 1),
                capture.bounds.z() + cell(transform, crown, 2), 0);
        }
        if (hasShear(transform)) {
            var baked = new ArrayList<ModelPart>();
            for (var part : parts) {
                Mesh mesh = part.mesh.read(capture.snapshot);
                Mesh transformed = bakeLinearTransform(mesh, transform);
                baked.add(new ModelPart(CapturedMesh.save(transformed, capture.snapshot), part.surface, part.tint, part.emission, part.paint));
            }
            parts = baked;
            Arrays.fill(transform, 0, 12, 0);
            transform[0] = transform[5] = transform[10] = 1;
        }
        instances.add(new Instance(name, transform, List.copyOf(parts), light,
            biomes == null ? Map.of() : Map.copyOf(biomes)));
    }

    static float[] leafCenter(float[] vertices) {
        float[] center = new float[3];
        int count = vertices.length / 8;
        for (int i = 0; i < count; i++) {
            for (int axis = 0; axis < 3; axis++) center[axis] += vertices[8*i+axis];
        }
        if (count > 0) for (int axis = 0; axis < 3; axis++) center[axis] /= count;
        return center;
    }

    static int cell(float[] m, float[] p, int axis) {
        return (int)Math.floor(m[axis]*p[0] + m[axis+4]*p[1] + m[axis+8]*p[2] + m[axis+12]);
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
        return new Mesh(result, indices, tangents, mesh.secondaryUv, mesh.shade);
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

    static float[] matrix(Object nativeMatrix, Bounds bounds) throws Exception {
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

    private Surface surface(Object material, MapExportCycles cycles, boolean winter) throws Exception {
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
                    int key = registerTexture(path, sampler);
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
        Object lightingProperty = properties.get("lighting model");
        String lighting = lightingProperty == null ? "base" : String.valueOf(MapExport.field(lightingProperty, "return"));
        int alphaMode = !flag(properties, "alpha transparency") ? 0 : flag(properties, "alpha blending") ? 2 : 1;
        var skin = diffuseSkin(material, properties, channels, paths, samplers);
        String name = material.toString();
        String slot = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        // Vehicle panes can use BASE lighting but have a separate, authored glass mesh slot.
        boolean glass = alphaMode == 2 && ("glass".equals(lighting) || slot.equals("glass") || slot.endsWith("_glass"));
        Object hook = properties.get("shader hook");
        Map<?,?> hooks = hook == null ? Map.of() : (Map<?,?>)MapExport.field(hook, "volatile");
        boolean treeShading = hooks.containsKey("tree") && flag(properties, "colors as diffuse");
        boolean disableSnow = hooks.containsKey("water") || flag(properties, "disable snow");
        Biome biome = biome(material, hooks);
        boolean foliage = isFoliage(alphaMode, treeShading, biome, diffuse);
        return new Surface(name, diffuse, texture(channels, "normal map"), texture(channels, "emission map"),
            gloss, channels.get("ao map"), specular, color(properties, "diffuse color", 1, foliage),
            color(properties, "specular color", 0, false), color(properties, "emission color", 0, false), lighting,
            alphaMode == 2 ? unit(number(properties, "alpha factor", 1)) : 1,
            number(properties, "specular exponent", 45), Math.max(0, number(properties, "emission glow", 1)),
            alphaMode, flag(properties, "back faces"), skin, paintMask(properties, channels), glass, biome, treeShading,
            cycles != null && hooks.containsKey("water") ? cycles.water.object(material, hooks.get("water")) : null,
            disableSnow, winter && !disableSnow && hooks.containsKey("snow_mask") ? snowTint(material, hooks) : null);
    }

    private static SnowTint snowTint(Object material, Map<?,?> hooks) throws ReflectiveOperationException {
        float[] rgb = (float[])MapExport.call(material, "extends", "java.lang.Object",
            "snow mask color", new float[]{1, 1, 1});
        float strength = (float)MapExport.call(material, "extends", "java.lang.Object", "snow mask strength", 1f);
        return new SnowTint(new Color(rgb[0]*strength, rgb[1]*strength, rgb[2]*strength), hooks.containsKey("tree"));
    }

    private static boolean isFoliage(int alphaMode, boolean treeShading, Biome biome, int diffuse) {
        return alphaMode == 1 && (treeShading || biome != null) && diffuse != UNTEXTURED;
    }

    private static Biome biome(Object material, Map<?,?> hooks) throws ReflectiveOperationException {
        if (!hooks.containsKey("diffuse_multiply_biome")) return null;
        boolean normal = hooks.containsKey("nmap_blue_as_skin_mask");
        if (!normal && !hooks.containsKey("dmap_alpha_as_skin_mask")) return null;
        // The native uniform binder uses Birch when the material has no species.
        var type = material.getClass().getClassLoader().loadClass("1778121647");
        Object species = MapExport.call(material, "extends", "java.lang.Object",
            "biome tree type", type.getField("Birch").get(null));
        return new Biome(((Enum<?>)species).ordinal(), normal);
    }

    private static Color biomeColor(Object object, int species) throws ReflectiveOperationException {
        // Resolving the palette populates the biome override flag on first use.
        // Match the native draw binder even for objects outside the camera frustum.
        int[] palette = (int[])MapExport.call(object, "volatile", "[I");
        if (useTreeMask((boolean)MapExport.field(object, "p"), (boolean)MapExport.field(object, "transient")))
            return multiplier(MapExport.field(object, "extends"));
        return paletteColor(palette[species]);
    }

    static boolean useTreeMask(boolean useMaskAsTreeColor, boolean forceBiome) {
        return useMaskAsTreeColor && !forceBiome;
    }

    static Color paletteColor(int rgb) {
        // The client shader binder specifically divides each channel by 256.
        return new Color(((rgb >>> 16) & 255) / 256f, ((rgb >>> 8) & 255) / 256f, (rgb & 255) / 256f);
    }

    // Diffuse and emission multipliers can exceed 1. Paint masks remain normalized.
    private static Color multiplier(Object vector) throws ReflectiveOperationException {
        return new Color(Math.max(0, (float)MapExport.field(vector, "assert")),
            Math.max(0, (float)MapExport.field(vector, "byte")),
            Math.max(0, (float)MapExport.field(vector, "catch")));
    }

    private static Color vectorColor(Object vector) throws ReflectiveOperationException {
        return new Color(unit((float) MapExport.field(vector, "assert")), unit((float) MapExport.field(vector, "byte")),
            unit((float) MapExport.field(vector, "catch")));
    }

    private static Channel paintMask(Map<?, ?> properties, Map<String, Channel> channels) throws ReflectiveOperationException {
        Object hookProperty = properties.get("shader hook");
        if (hookProperty == null) return null;
        var hooks = (Map<?, ?>) MapExport.field(hookProperty, "volatile");
        if (!hooks.containsKey("diffuse_blend_by_mask")) return null;
        if (hooks.containsKey("nmap_blue_as_skin_mask") && channels.containsKey("normal map"))
            return new Channel(channels.get("normal map").texture(), 2);
        if (hooks.containsKey("dmap_alpha_as_skin_mask") && channels.containsKey("diffuse map"))
            return new Channel(channels.get("diffuse map").texture(), 3);
        return null;
    }

    private DiffuseSkin diffuseSkin(Object material, Map<?, ?> properties, Map<String, Channel> channels,
                                   Object[] paths, Object[] samplers) throws Exception {
        Object hookProperty = properties.get("shader hook");
        if (hookProperty == null || paths == null || samplers == null) return null;
        Map<?, ?> hooks = (Map<?, ?>) MapExport.field(hookProperty, "volatile");
        Map<?, ?> configuration = (Map<?, ?>) MapExport.field(material, "assert");
        if (!hooks.containsKey("skin_mask_unified") || configuration == null) return null;
        Object path = configuration.get("skin mask diffuse");
        Object mapScale = configuration.get("skin mask tex scale");
        float scale = mapScale instanceof Number number ? number.floatValue() : 1;
        boolean usesNormalMask = hooks.containsKey("nmap_blue_as_skin_mask");
        if (!usesNormalMask && !hooks.containsKey("dmap_alpha_as_skin_mask")) return null;
        int maskTexture = texture(channels, usesNormalMask ? "normal map" : "diffuse map");
        int maskChannel = usesNormalMask ? 2 : 3;
        if (path == null || maskTexture == UNTEXTURED || !Float.isFinite(scale)) return null;
        for (int i = 0; i < paths.length; i++) {
            if (!path.equals(paths[i]) || samplers[i] == null) continue;
            int key = registerTexture(path, samplers[i]);
            return new DiffuseSkin(key, new Channel(maskTexture, maskChannel), scale);
        }
        return null;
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

    private static Color color(Map<?, ?> properties, String name, float fallback, boolean allowGain) throws ReflectiveOperationException {
        Object property = properties.get(name);
        if (property == null) return new Color(fallback, fallback, fallback);
        return materialColor((float[]) MapExport.field(property, "else"), allowGain);
    }

    static Color materialColor(float[] rgb, boolean allowGain) {
        // Leaf albedo is multiplied in linear space. GLB stores any excess
        // over the normalized factor in gameDiffuseGain for Cycles.
        if (allowGain) return new Color(Math.max(0, rgb[0]), Math.max(0, rgb[1]), Math.max(0, rgb[2]));
        return new Color(unit(rgb[0]), unit(rgb[1]), unit(rgb[2]));
    }

    static byte[] treeShade(ByteBuffer vertices, int offset, int count) {
        // tree.vsh replaces the RGB wind weights with pow(colorIn.a, 1/2.2).
        // mcsa130.vert converts it back to linear. Alpha is lighting, not opacity.
        if (offset < 0 || count < 0 || offset + 4L * count > vertices.limit())
            throw new IllegalArgumentException("Invalid tree colour buffer");
        byte[] values = new byte[count];
        for (int i = 0; i < count; ++i) values[i] = vertices.get(offset + i * 4 + 3);
        return values;
    }

    int registerTexture(Object path, Object sampler) throws Exception {
        int key = imageKeys.computeIfAbsent(path, unused -> -1 - imageKeys.size());
        if (textures.putIfAbsent(key, sampler) == null) MapExport.call(sampler, "default", "int");
        return key;
    }

    static Mesh readMesh(Object mesh, MapExport.Capture capture, VertexMask mask, boolean grass) throws Exception {
        int count = (int) MapExport.field(mesh, "while");
        Object resource = MapExport.field(mesh, "assert");
        Object scales = MapExport.call(resource, "public", "1184405233");
        // Grass uses the normalized short inputs directly, with an atlas inset.
        float scale = (grass ? 1f : (float) MapExport.field(scales, "extends")) / 32767f;
        float uvScale = (grass ? .98f : (float) MapExport.field(scales, "catch")) / 32767f;
        int pos = (int) MapExport.field(mesh, "char"), uv = (int) MapExport.field(mesh, "boolean"), normal = (int) MapExport.field(mesh, "catch");
        boolean wide = (boolean) MapExport.call(mesh, "final", "boolean");
        boolean tangentPresent = (boolean) MapExport.call(resource, "protected", "boolean");
        boolean secondaryPresent = (boolean) MapExport.call(resource, "strictfp", "boolean")
            || (boolean) MapExport.call(resource, "synchronized", "boolean");
        int uv2 = secondaryPresent ? (int) MapExport.field(mesh, "try") : 0;
        float uv2Scale = (float) MapExport.field(scales, "switch") / 32767f;
        int tangent = tangentPresent ? (int) MapExport.field(mesh, "implements") : 0;
        ByteBuffer data = capture.readBuffer(MapExport.field(mesh, "void"));
        ByteBuffer elements = capture.readBuffer(MapExport.field(mesh, "synchronized"));
        if (count < 1 || pos < 0 || uv < 0 || normal < 0 || pos + (long) count * 8 > data.capacity()
                || uv + (long) count * 4 > data.capacity() || normal + (long) count * 4 > data.capacity()
                || (tangentPresent && (tangent < 0 || tangent + (long) count * 4 > data.capacity()))
                || (secondaryPresent && (uv2 < 0 || uv2 + (long) count * 4 > data.capacity()))
                || elements.capacity() % (wide ? 12 : 6) != 0) {
            throw new IllegalStateException("Неподдерживаемая геометрия объекта: " + mesh);
        }
        int indexCount = elements.capacity() / (wide ? 4 : 2);
        float[] attributes = new float[count * 8];
        float[] tangents = new float[tangentPresent ? count * 4 : 0];
        float[] secondary = new float[secondaryPresent ? count * 2 : 0];
        for (int i = 0; i < count; i++) {
            int o = i * 8, p = pos + i * 8, t = uv + i * 4, n = normal + i * 4;
            for (int axis = 0; axis < 3; axis++) attributes[o + axis] = data.getShort(p + axis * 2) * scale;
            normal(attributes, o + 3, data.get(n), data.get(n + 1), data.get(n + 2));
            attributes[o + 6] = data.getShort(t) * uvScale;
            attributes[o + 7] = data.getShort(t + 2) * uvScale;
            if (grass) {
                attributes[o + 6] += .01f;
                attributes[o + 7] += .01f;
            }
            if (secondaryPresent) {
                secondary[i*2] = data.getShort(uv2 + i*4) * uv2Scale;
                secondary[i*2+1] = data.getShort(uv2 + i*4+2) * uv2Scale;
            }
            if (tangentPresent) {
                int vec = tangent + i * 4;
                float tx = data.get(vec), ty = data.get(vec+1), tz = data.get(vec+2);
                float nx = attributes[o+3], ny = attributes[o+4], nz = attributes[o+5];
                // mcsa130.vert packs the bitangent across all three vertex attributes.
                float bx = data.getShort(p+6) / 32767f, by = data.get(n+3) / 127f, bz = data.get(vec+3) / 127f;
                float handedness = (ny*tz-nz*ty)*bx + (nz*tx-nx*tz)*by + (nx*ty-ny*tx)*bz;
                tangent(tangents, i * 4, attributes, o + 3, tx, ty, tz, handedness);
            }
        }
        int[] indices = new int[indexCount];
        for (int i = 0; i < indices.length; i++) {
            int value = wide ? elements.getInt() : Short.toUnsignedInt(elements.getShort());
            if (value < 0 || value >= count) throw new IllegalStateException("Индекс за границей модели: " + mesh);
            indices[i] = value;
        }
        byte[] shade = new byte[0];
        if (mask != VertexMask.NONE && (boolean)MapExport.call(resource, "this", "boolean")) {
            int offset = (int)MapExport.field(mesh, "package");
            if (mask == VertexMask.COLOR_RED) {
                shade = new byte[count];
                for (int i = 0; i < count; i++) shade[i] = data.get(offset + 4*i);
            } else shade = treeShade(data, offset, count);
        }
        return new Mesh(attributes, indices, tangents, secondary, shade);
    }
}
