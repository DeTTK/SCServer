package sz.compat;

import com.google.gson.Gson;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.lwjgl.opengl.GL45.*;
import static sz.compat.MapExport.*;
import static sz.compat.MapExportGlb.*;

/** Immutable numeric state from the active game renderer. Only the sky is filled on the next sky pass. */
final class MapExportCycles {
    private final Map<String,Object> state = new LinkedHashMap<>();
    private final List<Map<String,Object>> lights = new ArrayList<>();
    private final Map<String,byte[]> images = new LinkedHashMap<>();
    private final Map<Integer,List<List<Object>>> masks = new LinkedHashMap<>();
    final MapExportWater water;
    final MapExportSky sky = new MapExportSky();
    private final float lightScale;

    private static float number(Object o, String name) throws ReflectiveOperationException {
        return ((Number)field(o, name)).floatValue();
    }

    private static float[] vector(Object o) throws ReflectiveOperationException {
        return new float[]{number(o, "assert"), number(o, "byte"), number(o, "catch")};
    }

    MapExportCycles(Object game, Bounds bounds, Object world, MapExportSnow snow) throws Exception {
        if (snow != null) snow.include(state, images);
        Object camera = call(Class.forName("495112732"), "byte", "353488815");
        if (camera == null) throw new IllegalStateException("Нет активной камеры");
        Object view = call(camera, "enum", "1711644939"), projection = field(camera, "throws");
        state.put("view", view.getClass().getMethod("instanceof", double[].class).invoke(view, new double[16]));
        state.put("projection", projection.getClass().getMethod("void", float[].class).invoke(projection, new float[16]));
        int[] vp = new int[4];
        glGetIntegerv(GL_VIEWPORT, vp);
        state.put("size", new int[]{vp[2], vp[3]});
        state.put("origin", new int[]{bounds.x(),bounds.z()});
        // EnvironmentClock.nativeTicks has a 160000 tick day and a one-hour offset.
        // The bootstrap's legacy clock may still hold the time from the login packet.
        long nativeTicks = (long)call(world, "if", "long");
        state.put("nativeTicks", nativeTicks);
        state.put("ticks", Math.round(nativeTicks * (24000d / 160000d)) + 1000L);
        Object info = call(world, "private", "249504617");
        state.put("weather", String.valueOf(field(info, "boolean")).toLowerCase(Locale.ROOT));
        state.put("lights", lights);
        Object lightmaps = field(call(game,"const","1535940098"),"char");
        float[] table = (float[])field(field(lightmaps,"int"),"const");
        if (table.length != 16*16*3) throw new IllegalStateException("Неверный формат карты освещения");
        state.put("lightmap", table.clone());
        Object renderer = Class.forName("569545768").getField("assert").get(null);
        Object environment = call(renderer, "finally", "648055939");
        Object light = field(environment, "goto");
        Object effect = field(field(Class.forName("1311607083").getField("short").get(null), "const"), "new");
        float storm = ((Double)call(effect, "new", "double")).floatValue();
        lightScale = number(light,"assert") * (1 - .7f * Math.max(0,storm));
        state.put("storm", storm);
        state.put("exposure", number(light,"if"));
        // The native shader binder combines day/night, weather and cloud cover before linearization.
        Class<?> uniforms = Class.forName("634030213");
        float[] sun = ((float[])uniforms.getField("char").get(null)).clone();
        float cover = (float)call(renderer,"finally","float");
        float factor = Math.max(0, 1 - cover * number(field(environment,"catch"), "const"));
        var linear = Class.forName("1820049250").getMethod("static",float.class);
        for (int i=0; i<3; i++) sun[i] = (float)linear.invoke(null, sun[i]*factor);
        state.put("sun", sun);
        state.put("direction", vector(field(renderer,"finally")));
        state.put("cloudCover", cover);
        int fog = Class.forName("324057923").getField("if").getInt(null);
        if (fog != 0 && glIsBuffer(fog) && glGetNamedBufferParameteri(fog,GL_BUFFER_SIZE) >= 88) {
            float[] values = new float[22];
            glGetNamedBufferSubData(fog, 0, values);
            state.put("fog", values);
        }
        // Fixed sampler slots used by the world lighting module.
        environmentMap(11, "reflection");
        environmentMap(12, "diffuse");
        captureGrade();
        water = new MapExportWater(game, camera, state, images);
    }

    // The native postprocess sorts by descending weight, keeps three LUTs and
    // spreads any remaining weight evenly. Preblend equal-sized tables once.
    static float[] gradeWeights(float[] descending) {
        float[] result = Arrays.copyOf(descending, Math.min(3, descending.length));
        float sum = 0;
        for (float weight : result) sum += weight;
        if (result.length > 0 && sum < 1) {
            float extra = (1 - sum) / result.length;
            for (int i = 0; i < result.length; ++i) result[i] += extra;
        }
        return result;
    }

    private void captureGrade() throws ReflectiveOperationException {
        Class<?> post = Class.forName("1086612467");
        if (post.getField("do").getBoolean(null)) return;
        Object env = call(Class.forName("569545768"), "final", "648055939");
        var active = (Map<?,?>)field(field(env, "goto"), "strictfp");
        if (active.isEmpty()) active = Map.of(post.getField("interface").get(null), 1f);
        var cache = (Map<?,?>)post.getField("enum").get(null);
        var layers = active.entrySet().stream()
            .sorted(Comparator.comparingDouble(e -> -((Number)e.getValue()).doubleValue())).limit(3).toList();
        float[] weights = new float[layers.size()];
        for (int i=0; i<weights.length; ++i) weights[i] = ((Number)layers.get(i).getValue()).floatValue();
        weights = gradeWeights(weights);
        int size = 0;
        float[] rgb = null;
        for (int i=0; i<weights.length; ++i) {
            if (weights[i] == 0) continue;
            Object resource = cache.get(layers.get(i).getKey());
            if (resource == null) return;
            int id = (int)field(resource, "double");
            if (!glIsTexture(id) || glGetTextureParameteri(id, GL_TEXTURE_TARGET) != GL_TEXTURE_3D) return;
            int n = glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH);
            if (n < 2 || n > 64 || size != 0 && size != n ||
                glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT) != n ||
                glGetTextureLevelParameteri(id, 0, GL_TEXTURE_DEPTH) != n) return;
            size = n;
            if (rgb == null) rgb = new float[3 * n * n * n];
            byte[] data = MapExportSky.readRgb(id, rgb.length);
            for (int j=0; j<data.length; ++j) rgb[j] += weights[i] * Byte.toUnsignedInt(data[j]);
        }
        if (rgb != null) {
            state.put("gradeSize", size);
            state.put("gradeRGB", rgb);
        }
    }

    // The client ships coverage-corrected alpha, which cannot be reconstructed
    // by filtering level zero. Keep the original albedo at full resolution.
    void leafMasks(int key, int id) {
        if (glGetTextureParameteri(id, GL_TEXTURE_TARGET) != GL_TEXTURE_2D) return;
        for (int level = 1; level < 16; level++) {
            int w = glGetTextureLevelParameteri(id, level, GL_TEXTURE_WIDTH);
            int h = glGetTextureLevelParameteri(id, level, GL_TEXTURE_HEIGHT);
            if (w == 0 || h == 0) break;
            if (Math.max(w,h) > 2048) continue;
            byte[] rgba = MapExportSky.readPixels(id, level, GL_RGBA, 4*w*h);
            byte[] alpha = new byte[w*h];
            for (int i=0; i<alpha.length; i++) alpha[i] = rgba[i*4+3];
            String name = "leaf-" + key + "-" + level;
            images.put(name, alpha);
            masks.computeIfAbsent(key, k -> new ArrayList<>()).add(List.of(name,w,h));
            if (w == 1 && h == 1) break;
        }
    }

    private void environmentMap(int unit, String name) {
        int tex = glGetIntegeri(GL_TEXTURE_BINDING_CUBE_MAP,unit);
        if (tex == 0 || !glIsTexture(tex)) return;
        int size = glGetTextureLevelParameteri(tex,0,GL_TEXTURE_WIDTH);
        if (size > 0 && size <= 2048) images.put(name, MapExportSky.read(tex,size));
    }

    void light(Object object, Bounds bounds) throws Exception {
        Object behavior = field(object,"byte");
        if (behavior == null || !behavior.getClass().getName().equals("123380613") || !(boolean)call(object,"native","boolean")) return;
        Object params = field(behavior,"instanceof");
        if (params == null) return;
        float range = number(params,"assert");
        if (!(range > 0)) return;
        float[] m = MapExportObjects.matrix(field(object,"m"),bounds);
        if (m[12]+range < 0 || m[12]-range > bounds.endX()-bounds.x() ||
            m[14]+range < 0 || m[14]-range > bounds.endZ()-bounds.z()) return;
        var lamp = new LinkedHashMap<String,Object>();
        lamp.put("position",new float[]{m[12],m[13],m[14]});
        lamp.put("direction",new float[]{-m[4],-m[5],-m[6]});
        lamp.put("type",String.valueOf(field(params,"for")));
        lamp.put("range",range);
        lamp.put("scale",lightScale);
        lamp.put("linear",number(params,"new"));
        lamp.put("quadratic",number(params,"extends"));
        lamp.put("inner",number(params,"double"));
        lamp.put("outer",number(params,"super"));
        lamp.put("color",vector(field(params,"if")));
        lamp.put("ambient",vector(field(params,"volatile")));
        lamp.put("ambientNormals",field(params,"import"));
        lamp.put("shadows",field(params,"throws"));
        lights.add(lamp);
    }

    void ground(MapExportGround ground, Map<Integer,Texture> textures, MapExportSpool spool) throws IOException {
        ground.collect(textures,spool,state,images);
    }

    Result build(Result model, Path output, boolean prepareOnly) throws Exception {
        output = output.toAbsolutePath();
        Path log = output.resolveSibling(output.getFileName()+".log");
        if (sky.pixels != null) images.put("sky",sky.pixels);
        else if (sky.problem == null && images.containsKey("reflection")) {
            // Some weather presets skip the visible dome. Use the same frame's
            // linear environment probe without hiding an actual GL read failure.
            images.put("sky", images.get("reflection"));
            state.put("skySource", "reflection");
        } else throw new IOException("Нет кадра неба (" + Objects.toString(sky.problem,"рендер неба отключён") + "). Геометрия: "+model.file());
        Path dir = Files.createTempDirectory(output.getParent(),".cycles-");
        boolean saved = false, retained = false;
        try {
            Path script = dir.resolve("cycles.py");
            try (InputStream source = getClass().getResourceAsStream("/szcustom/cycles.py")) {
                if (source == null) throw new IOException("Не найден сборщик Cycles");
                Files.copy(source,script);
            }
            if (!masks.isEmpty()) state.put("leafMasks", masks);
            Files.writeString(dir.resolve("frame.json"),new Gson().toJson(state));
            for (var entry : images.entrySet()) Files.write(dir.resolve(entry.getKey()+".rgb"),entry.getValue());
            Path temp = dir.resolve("scene.blend");
            // Store relative paths so that a prepared job can move with its geometry.
            Files.writeString(dir.resolve("geometry.txt"),dir.relativize(model.file().toAbsolutePath().normalize()).toString().replace('\\','/'));
            Files.writeString(dir.resolve("output.txt"),output.getFileName().toString());
            if (prepareOnly) {
                if (File.separatorChar == (char)92) {
                    String program;
                    try { program = blender(); } catch (IOException absent) { program = "blender.exe"; }
                    Files.writeString(dir.resolve("Build.cmd"), windowsBuild(program));
                }
                Path kit = output.resolveSibling(output.getFileName()+".sources");
                Files.move(dir,kit);
                retained = true;
                return new Result(kit,model.triangles(),model.textures(),model.sections(),model.objects(),model.skipped());
            }
            ProcessBuilder builder = new ProcessBuilder(blender(),"--background","--factory-startup","--disable-autoexec",
                "--python-exit-code","1","--python",script.toString(),"--",model.file().toString(),temp.toString())
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
            Process process = startBlender(builder, dir);
            try {
                if (!process.waitFor(90,TimeUnit.MINUTES)) throw new IOException("Blender превысил время ожидания");
                if (process.exitValue()!=0 || !Files.isRegularFile(temp) || Files.size(temp)<12)
                    throw new IOException("Ошибка сборки Blender. Журнал: "+log);
                Files.move(temp,output);
                saved = true;
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            return new Result(output,model.triangles(),model.textures(),model.sections(),model.objects(),model.skipped());
        } finally {
            if (!saved && !retained) System.err.println("[map-export] Scene inputs retained at " + dir);
            if (saved) try (var files=Files.list(dir)) {
                for (Path file:files.toList()) Files.deleteIfExists(file);
                Files.delete(dir);
            } catch (IOException cleanup) { System.err.println("[map-export] "+cleanup); }
        }
    }

    static String windowsBuild(String program) throws IOException {
        // Only a locally resolved executable is embedded. No world name,
        // server data or paths to user-supplied geometry enter shell syntax.
        if (program.indexOf('"') >= 0 || program.indexOf('\r') >= 0 || program.indexOf('\n') >= 0)
            throw new IOException("Недопустимый путь к Blender");
        return "@echo off\r\nsetlocal DisableDelayedExpansion\r\nchcp 65001 >nul\r\n"
            + "\"" + program.replace("%","%%") + "\" --background --factory-startup --disable-autoexec"
            + " --python-exit-code 1 --python \"%~dp0cycles.py\"\r\n"
            + "if errorlevel 1 (pause & exit /b 1)\r\n";
    }

    private static Process startBlender(ProcessBuilder builder, Path dir) throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return builder.start();
            } catch (IOException e) {
                if (attempt == 0 && String.valueOf(e.getMessage()).contains("error=1455")) {
                    // On Windows a simultaneous renderer can exhaust the system commit limit temporarily.
                    TimeUnit.SECONDS.sleep(10);
                    continue;
                }
                throw new IOException("Не удалось запустить Blender. Данные для повторной сборки: " + dir
                    + ". " + e.getMessage(), e);
            }
        }
    }

    private static String blender() throws IOException {
        String override = System.getenv("BSCP_BLENDER");
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (p.isAbsolute() && Files.isRegularFile(p)) return p.toString();
            throw new IOException("Проверьте путь BSCP_BLENDER");
        }
        boolean windows = File.separatorChar == (char)92;
        if (!windows) return "blender";
        List<Path> paths = new ArrayList<>();
        Path programs = Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"),"Blender Foundation");
        if (Files.isDirectory(programs)) try (var versions = Files.list(programs)) {
            versions.sorted(Comparator.reverseOrder()).forEach(v -> paths.add(v.resolve("blender.exe")));
        }
        paths.add(Path.of(System.getenv().getOrDefault("ProgramFiles(x86)", "C:/Program Files (x86)"),"Steam/steamapps/common/Blender/blender.exe"));
        for (File root : File.listRoots()) paths.add(root.toPath().resolve("SteamLibrary/steamapps/common/Blender/blender.exe"));
        for (String folder:System.getenv().getOrDefault("PATH", "").split(";")) {
            try { if (Path.of(folder).isAbsolute()) paths.add(Path.of(folder,"blender.exe")); }
            catch (InvalidPathException ignored) {}
        }
        return paths.stream().filter(Files::isRegularFile).map(Path::toString).findFirst().orElseThrow(() ->
            new IOException("Установите Blender 4.3+ или задайте BSCP_BLENDER. Геометрия уже сохранена."));
    }
}
