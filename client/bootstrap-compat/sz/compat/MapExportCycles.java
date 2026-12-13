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
    private final Map<String,byte[]> cubes = new LinkedHashMap<>();
    final MapExportSky sky = new MapExportSky();
    private final float lightScale;

    private static float number(Object o, String name) throws ReflectiveOperationException {
        return ((Number)field(o, name)).floatValue();
    }

    private static float[] vector(Object o) throws ReflectiveOperationException {
        return new float[]{number(o, "assert"), number(o, "byte"), number(o, "catch")};
    }

    MapExportCycles(Object game, Bounds bounds, Object world) throws Exception {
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
    }

    private void environmentMap(int unit, String name) {
        int tex = glGetIntegeri(GL_TEXTURE_BINDING_CUBE_MAP,unit);
        if (tex == 0 || !glIsTexture(tex)) return;
        int size = glGetTextureLevelParameteri(tex,0,GL_TEXTURE_WIDTH);
        if (size > 0 && size <= 2048) cubes.put(name, MapExportSky.read(tex,size));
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

    Result build(Result model, Path output) throws Exception {
        output = output.toAbsolutePath();
        Path log = output.resolveSibling(output.getFileName()+".log");
        if (sky.pixels != null) cubes.put("sky",sky.pixels);
        else throw new IOException("Нет кадра неба (" + Objects.toString(sky.problem,"рендер неба отключён") + "). Геометрия: "+model.file());
        Path dir = Files.createTempDirectory(output.getParent(),".cycles-");
        boolean saved = false;
        try {
            Path script = dir.resolve("cycles.py");
            try (InputStream source = getClass().getResourceAsStream("/szcustom/cycles.py")) {
                if (source == null) throw new IOException("Не найден сборщик Cycles");
                Files.copy(source,script);
            }
            Files.writeString(dir.resolve("frame.json"),new Gson().toJson(state));
            for (var entry : cubes.entrySet()) Files.write(dir.resolve(entry.getKey()+".rgb"),entry.getValue());
            Path temp = dir.resolve("scene.blend");
            Files.writeString(dir.resolve("geometry.txt"),model.file().toAbsolutePath().normalize().toString());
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
            if (!saved) System.err.println("[map-export] Scene inputs retained at " + dir);
            else try (var files=Files.list(dir)) {
                for (Path file:files.toList()) Files.deleteIfExists(file);
                Files.delete(dir);
            } catch (IOException cleanup) { System.err.println("[map-export] "+cleanup); }
        }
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
