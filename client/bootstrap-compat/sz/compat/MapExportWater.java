package sz.compat;

import java.util.*;
import static org.lwjgl.opengl.GL45.*;
import static sz.compat.MapExport.*;

/** Capture the native block-water pass and MCSA water hook without depending on visibility. */
final class MapExportWater {
    static final int PASS = 2;
    static final String TERRAIN = "terrain";
    private final Map<String, Object> profiles = new LinkedHashMap<>();
    private final Map<String, int[]> sizes = new LinkedHashMap<>();
    private final Map<Object, String> samplers = new LinkedHashMap<>();
    private final Map<String, byte[]> images;
    private final Map<?, ?> cache;
    private final Object[] defaults;
    private final Map<String,Object> terrain;
    private long started;

    MapExportWater(Object game, Object camera, Map<String,Object> state, Map<String,byte[]> images) throws Exception {
        this.images = images;
        cache = (Map<?,?>)field(call(game, "new", "905769397"), "else");
        Class<?> hook = Class.forName("859934431");
        defaults = new Object[]{hook.getField("assert").get(null), hook.getField("void").get(null),
            hook.getField("this").get(null)};
        Object preset = field(call(Class.forName("569545768").getField("void").get(null),
            "synchronized", "648055939"), "void");
        terrain = profile(linear((int)field(preset, "return")), linear((int)field(preset, "while")),
            (float)field(preset, "volatile"), values(preset, "final", "protected", "static", "boolean"),
            values(preset, "else", "do", "case", "public"), values(preset, "float", "default"));
        Object position = call(camera, "double", "1738045740");
        double x = (double)call(position, "super", "double"), z = (double)call(position, "abstract", "double");
        Object clock = Class.forName("1402131154").getField("h").get(null);
        int quality = (int)call(Class.forName("1546247182").getField("cq").get(null), "goto", "int");
        state.put("water", Map.of("profiles", profiles, "textures", sizes, "quality", quality,
            "time", (float)((double)call(clock, "do", "double") % 10000),
            "offset", new double[]{x % 1000 - x, z % 1000 - z}));
    }

    static float[] linear(int rgb) {
        float[] result = new float[3];
        for (int i=0; i<3; i++) result[i] = (float)Math.pow(((rgb >>> (16-8*i)) & 255) / 255f, 2.2);
        return result;
    }

    private static float[] values(Object preset, String... names) throws ReflectiveOperationException {
        float[] result = new float[names.length];
        for (int i=0; i<names.length; i++) result[i] = ((Number)field(preset, names[i])).floatValue();
        return result;
    }

    private static float get(Map<?,?> config, String name, float fallback) {
        return config.get(name) instanceof Number n ? n.floatValue() : fallback;
    }

    private static Map<String,Object> profile(float[] color, float[] reflection, float sky,
            float[] shifts, float[] weights, float[] darkening) {
        var result = new LinkedHashMap<String,Object>();
        result.put("color", Arrays.copyOf(color, 3));
        result.put("reflection", Arrays.copyOf(reflection, 3));
        result.put("sky", sky);
        result.put("shifts", shifts);
        result.put("weights", weights);
        result.put("darkening", darkening);
        return result;
    }

    void blocks() {
        if (!profiles.containsKey(TERRAIN)) add(TERRAIN, terrain, Map.of());
    }

    String object(Object material, Object binder) throws ReflectiveOperationException {
        var config = (Map<?,?>)field(material, "assert");
        if (config == null) config = Map.of();
        // Object parameters are already linear. Defaults match the water hook's uniform binder.
        var params = profile(config.get("water color") instanceof float[] rgb ? rgb : (float[])field(binder,"extends"),
            config.get("reflection color") instanceof float[] tint ? tint : (float[])field(binder,"if"),
            get(config,"skybox brightness",1),
            new float[]{get(config,"subtle waves uv scale",.5f), get(config,"subtle waves shift speed",.3f),
                get(config,"large waves uv scale",4), get(config,"large waves shift speed",.3f)},
            new float[]{get(config,"subtle waves weight",.15f), get(config,"large waves weight",.1f),
                get(config,"opacity factor",1), get(config,"opacity bias",.05f)},
            new float[]{get(config,"underwater darkening opacity factor",1), get(config,"underwater darkening opacity bias",.1f)});
        String id = "surface-" + profiles.size();
        add(id, params, config);
        return id;
    }

    private void add(String id, Map<String,Object> params, Map<?,?> config) {
        var names = new ArrayList<String>();
        for (int i=0; i<3; ++i) {
            Object path = switch (i) {
                case 0 -> config.get("subtle waves map");
                case 1 -> config.get("large waves map");
                default -> null;
            };
            if (path == null) path = defaults[i];
            names.add(samplers.computeIfAbsent(path, unused -> "water-" + samplers.size()));
        }
        params.put("maps", names);
        profiles.put(id, params);
    }

    // One readback per frame. Off-screen water may not have requested its wave maps yet.
    boolean pending() throws Exception {
        if (samplers.isEmpty()) return false;
        if (started == 0) started = System.nanoTime();
        var entry = samplers.entrySet().iterator().next();
        Object path = entry.getKey(), ref = cache.get(path);
        if (ref == null) ref = call(Class.forName("1705762298"), "throw", "722078779", path);
        boolean waiting = ref != null && Class.forName("722078779").isInstance(ref)
            && call(ref, "byte", "java.lang.Object") == null;
        int id = ref == null || waiting ? 0 : (int)call(ref,"default","int");
        if (id <= 0 || !glIsTexture(id)) {
            if (System.nanoTime() - started < 15_000_000_000L) return true;
            throw new IllegalStateException("Не загружена текстура воды " + path);
        }
        int w = glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH);
        int h = glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT);
        if (w < 1 || h < 1 || w > 4096 || h > 4096 || glGetTextureParameteri(id, GL_TEXTURE_TARGET) != GL_TEXTURE_2D)
            throw new IllegalStateException("Неверная текстура воды " + path);
        images.put(entry.getValue(), MapExportSky.readRgb(id, 3*w*h));
        sizes.put(entry.getValue(), new int[]{w,h});
        samplers.remove(path);
        started = 0;
        return true;
    }
}
