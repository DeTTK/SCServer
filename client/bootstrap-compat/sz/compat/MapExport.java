package sz.compat;

import imgui.ImGui;
import java.io.IOException;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryUtil;
import static sz.compat.MapExportGlb.*;
import sz.compat.MapExportSelection.Area;
import sz.compat.MapExportSelection.Chunk;

public final class MapExport {
    static final int CHUNK = 16;
    private static final long TEXTURE_WAIT_NS = 30_000_000_000L;
    private static final int BUFFER_BLOCK = 4 * 1024 * 1024;
    private static final int[] PACK_NAMES = {0x0d02, 0x806c, 0x0d03, 0x0d04, 0x806b, 0x0d05};
    private static final MapExportSelection selection = new MapExportSelection();
    private static final imgui.type.ImBoolean blend = new imgui.type.ImBoolean(false);
    private static Capture current;
    private static CompletableFuture<Result> writing;
    private static volatile String status = "";
    private static boolean overlayFailed;

    private MapExport() {}

    public static void controlPanel() {
        if (!ImGui.beginMenu("Экспорт карты")) return;
        try {
            if (current == null && writing == null) {
                Object game = game();
                Area area = selection.draw(game);
                ImGui.checkbox("Собрать .blend для Cycles", blend);
                if (blend.get()) ImGui.textWrapped("Нужен установленный Blender. Геометрия также сохранится отдельно.");
                if (area != null && ImGui.button("Сохранить")) {
                    int x = Math.multiplyExact(area.minX(), CHUNK);
                    int z = Math.multiplyExact(area.minZ(), CHUNK);
                    int endX = Math.multiplyExact(Math.addExact(area.maxX(), 1), CHUNK);
                    int endZ = Math.multiplyExact(Math.addExact(area.maxZ(), 1), CHUNK);
                    Path path = Path.of("map-exports", "terrain-" + x + "-" + z + "-" + System.currentTimeMillis() + (blend.get() ? ".blend" : ".glb"));
                    begin(game, x, z, endX, endZ, path);
                }
            } else if (current != null && ImGui.button("Отменить захват")) {
                closeCapture();
                status = "Захват отменён";
            }
        } catch (Exception | OutOfMemoryError failure) {
            fail(failure);
        } finally {
            if (!status.isEmpty()) ImGui.textWrapped(status);
            ImGui.endMenu();
        }
    }

    public static void drawWorldSelection() {
        if (!selection.hasWorldOverlay()) return;
        try {
            selection.drawWorld(game());
            overlayFailed = false;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            if (!overlayFailed) System.err.println("[map-export] Could not draw selection: " + failure);
            overlayFailed = true;
        }
    }

    public static String status() { return status; }

    public static void begin(Object game, int x, int z, int endX, int endZ, Path target) throws Exception {
        if (current != null || writing != null) throw new IllegalStateException("Экспорт уже выполняется");
        if (x % CHUNK != 0 || z % CHUNK != 0 || endX % CHUNK != 0 || endZ % CHUNK != 0 || x >= endX || z >= endZ) {
            throw new IllegalArgumentException("Границы области должны совпадать с границами чанков");
        }
        if (!GL.getCapabilities().OpenGL45) throw new IllegalStateException("Для экспорта требуется OpenGL 4.5");
        current = new Capture(game, new Bounds(x, z, endX, endZ), target);
        status = "Захватываем сетку: 0 из " + current.cells.size();
    }

    public static void frame() {
        if (current == null && writing == null) return;
        try {
            if (writing != null) {
                if (!writing.isDone()) return;
                var completed = writing;
                writing = null;
                Result result = completed.join();
                status = "Сохранено: " + result.file() + " | треугольников " + result.triangles()
                    + ", текстур " + result.textures() + ", объектов " + result.objects() + ", секций " + result.sections()
                    + (result.skipped() == 0 ? "" : ". Пропущено ресурсов: " + result.skipped());
                return;
            }
            Capture job = current;
            if (call(job.game, "throws", "1054393445") != job.world) throw new IllegalStateException("Мир сменился во время захвата");
            if (job.nextCell < job.cells.size()) {
                job.objects.prefetch();
                job.captureCell(job.cells.get(job.nextCell++));
                status = "Захватываем сетку: " + job.nextCell + " из " + job.cells.size();
            } else if (job.objects.remaining() > 0) {
                job.objects.captureNext(job);
                status = "Захватываем объекты: " + (job.objects.placements.size() - job.objects.remaining())
                    + " из " + job.objects.placements.size();
            } else if (!job.pendingLayers.isEmpty()) {
                int layer = job.pendingLayers.iterator().next();
                job.captureTexture(layer);
                job.pendingLayers.remove(layer);
                status = "Читаем текстуры: " + job.textures.size() + " из " + (job.textures.size() + job.pendingLayers.size());
            } else if (job.grass.pending(job)) {
                status = "Загружаем траву LOD 0…";
            } else if (job.hasObjectTextures()) {
                job.captureObjectTexture();
                status = "Читаем материалы объектов: " + (job.objects.textures.size() - job.objectTextures.size())
                    + " из " + job.objects.textures.size();
            } else if (job.cycles != null && job.cycles.water.pending()) {
                status = "Читаем карты волн…";
            } else {
                if ((job.snow != null) != MapExportSnow.active())
                    throw new IllegalStateException("Сезон сменился во время захвата. Повторите экспорт.");
                for (Cell cell : job.cells) {
                    if (field(cell.nativeCell, "boolean") != cell.mesh || (boolean) field(cell.mesh, "extends")) {
                        throw new IllegalStateException("Геометрия изменилась во время захвата. Повторите экспорт.");
                    }
                }
                if (job.cycles != null) job.cycles.sky.release();
                status = "Записываем карту…";
                writing = CompletableFuture.supplyAsync(() -> {
                    try {
                        Result model;
                        try (var snapshot = job.snapshot) {
                            model = write(job.target, job.bounds, job.stride, job.draws, job.textures,
                                job.objects.instances, job.grass, job.objects.skipped, snapshot, job.cycles != null, job.snow);
                        }
                        if (job.cycles == null) return model;
                        status = "Blender собирает сцену Cycles…";
                        return job.cycles.build(model,job.output);
                    } catch (Exception failure) {
                        throw new CompletionException(failure);
                    }
                });
                current = null;
            }
        } catch (Exception | OutOfMemoryError failure) {
            fail(failure);
        }
    }

    private record Cell(Object nativeCell, Object mesh, int x, int y, int z) {}
    private record Atlas(int id, int layers, Map<Integer, String> names) {}

    // Bound the native readback buffer to 4 MiB. Keep compressed texture
    // sub-rectangles aligned to 4-row blocks except at the bottom edge.
    static int textureRows(int width, int height) {
        return Math.min(height, Math.max(4, ((1 << 20) / width) & ~3));
    }

    static final class Capture {
        final Object game, world;
        final Bounds bounds;
        final Path target, output;
        final MapExportCycles cycles;
        final MapExportSnow snow;
        final int stride;
        final Atlas low, high;
        final MapExportObjects objects;
        final MapExportGrass grass = new MapExportGrass();
        final List<Cell> cells = new ArrayList<>();
        final List<Draw> draws = new ArrayList<>();
        final Map<Integer, Texture> textures = new HashMap<>();
        final Set<Integer> pendingLayers = new LinkedHashSet<>();
        final MapExportSpool snapshot;
        int nextCell;
        ArrayDeque<Map.Entry<Integer, Object>> objectTextures;
        final Map<Integer, Long> textureRequests = new HashMap<>();
        final Set<Integer> mipRequests = new HashSet<>();

        boolean hasObjectTextures() {
            if (objectTextures == null) {
                objectTextures = new ArrayDeque<>(objects.textures.entrySet());
            }
            return !objectTextures.isEmpty();
        }

        void captureObjectTexture() throws Exception {
            var entry = objectTextures.removeFirst();
            Object ref = entry.getValue();
            long started = textureRequests.computeIfAbsent(entry.getKey(), unused -> System.nanoTime());
            Object resource = call(ref, "byte", "java.lang.Object");
            int id = resource == null ? 0 : (int) call(ref, "default", "int");
            int width = id <= 0 ? 0 : GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_WIDTH);
            int height = id <= 0 ? 0 : GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_HEIGHT);
            boolean optimal = false;
            if (resource != null) {
                Object header = call(resource, "abstract", "778734261");
                int sourceWidth = (int) field(header, "for"), sourceHeight = (int) field(header, "interface");
                Object stream = field(resource, "public");
                int residentMip = stream == null ? 0 : (int) field(stream, "abstract");
                optimal = width >= sourceWidth && height >= sourceHeight && residentMip == 0;
                if (!optimal && (int) field(header, "public") > 1 && residentMip >= 0
                        && mipRequests.add(entry.getKey())) {
                    call(ref, "if", "void", resource, 0);
                }
            }
            boolean expired = System.nanoTime() - started >= TEXTURE_WAIT_NS;
            if (optimal || (expired && width > 0 && height > 0)) {
                if (!optimal) objects.skipped.add("Полный mip текстуры недоступен: " + ref);
                readTexture(entry.getKey(), id, 0, ref.toString());
                if (cycles != null && objects.foliage.contains(entry.getKey()))
                    cycles.leafMasks(entry.getKey(), id);
            } else if ("BROKEN".equals(String.valueOf(field(ref, "finally"))) || expired) {
                objects.skipped.add("Текстура: " + ref);
            } else {
                objectTextures.addLast(entry);
            }
        }

        Capture(Object game, Bounds bounds, Path target) throws Exception {
            this.game = game;
            this.bounds = bounds;
            this.output = target;
            String name = target.getFileName().toString();
            this.target = name.endsWith(".blend") ? target.resolveSibling(name.substring(0,name.length()-6)+".glb") : target;
            ClassLoader loader = game.getClass().getClassLoader();
            stride = loader.loadClass("32347481").getField("import").getInt(null);
            if (stride != 26 && stride != 30) throw new IllegalStateException("Неподдерживаемый формат вершин: " + stride);
            world = call(game, "throws", "1054393445");
            if (world == null) throw new IllegalStateException("Откройте мир перед экспортом");
            Area area = new Area(bounds.x() / CHUNK, bounds.z() / CHUNK, bounds.endX() / CHUNK - 1, bounds.endZ() / CHUNK - 1);
            Coverage coverage = terrain(world, area, cells);
            if (coverage.loaded().size() != area.size()) throw new IllegalStateException("Выбранные чанки ещё не загружены");
            if (coverage.ready().size() != area.size()) throw new IllegalStateException("Сетка выбранных чанков ещё не собрана. Подойдите ближе.");
            snow = MapExportSnow.capture(bounds);
            cycles = output.equals(this.target) ? null : new MapExportCycles(game, bounds, world, snow);
            objects = new MapExportObjects(world, bounds, cycles, snow);
            cells.sort(Comparator.comparingInt(Cell::x).thenComparingInt(Cell::z).thenComparingInt(Cell::y));
            Object atlas = field(call(game, "const", "1535940098"), "default");
            low = atlas(field(atlas, "double"));
            high = atlas(field(atlas, "int"));
            snapshot = MapExportSpool.create(target);
            if (cycles != null) cycles.sky.arm();
        }

        void captureCell(Cell cell) throws Exception {
            if ((boolean) field(cell.mesh, "extends")) throw new IllegalStateException("Сетка была заменена. Повторите экспорт.");
            grass.capture(cell.mesh, cell.x, cell.z, snapshot);
            Object[] passes = (Object[]) field(cell.mesh, "throws");
            for (int pass = 0; pass < passes.length; pass++) {
                Object vbo = field(passes[pass], "double");
                if (vbo == null) continue;
                if (cycles != null && pass == MapExportWater.PASS) cycles.water.blocks();
                int size = (int) field(vbo, "goto");
                if ((int) field(vbo, "finally") != GL15.GL_ARRAY_BUFFER || size <= 0 ||
                    size % (stride * 4) != 0 || (boolean) field(vbo, "const") || (boolean) field(vbo, "implements")) {
                    throw new IllegalStateException("Вершинный буфер недоступен");
                }
                int block = BUFFER_BLOCK / (stride * 4) * (stride * 4);
                ByteBuffer data = MemoryUtil.memAlloc(Math.min(size, block)).order(ByteOrder.LITTLE_ENDIAN);
                try {
                    for (int offset = 0; offset < size;) {
                        int amount = Math.min(size - offset, block);
                        data.clear().limit(amount);
                        GL45.glGetNamedBufferSubData((int) field(vbo, "byte"), offset, data);
                        pendingLayers.addAll(layers(data, stride));
                        draws.add(new Draw(cell.x, cell.y, cell.z, pass, snapshot.append(data)));
                        offset += amount;
                    }
                } finally {
                    MemoryUtil.memFree(data);
                }
            }
        }

        void captureTexture(int id) throws IOException {
            Atlas atlas = id < low.layers ? low : high;
            int layer = id < low.layers ? id : id - low.layers;
            if (layer >= atlas.layers) throw new IllegalStateException("Неизвестный текстурный слой: " + id);
            String name = atlas.names.get(layer);
            // Some materials appear in both native arrays. Prefer the larger authored layer when it exists.
            if (atlas == low && name != null) {
                Integer sharper = high.names.entrySet().stream().filter(entry -> name.equals(entry.getValue()))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
                if (sharper != null) {
                    readTexture(id, high.id, sharper, name);
                    return;
                }
            }
            readTexture(id, atlas.id, layer, name);
        }

        void readTexture(int id, int handle, int layer, String resource) throws IOException {
            int width = GL45.glGetTextureLevelParameteri(handle, 0, GL11.GL_TEXTURE_WIDTH);
            int height = GL45.glGetTextureLevelParameteri(handle, 0, GL11.GL_TEXTURE_HEIGHT);
            if (width <= 0 || height <= 0) throw new IOException("Текстура без основного уровня: " + resource);
            int size = Math.multiplyExact(Math.multiplyExact(width, height), 4);
            int pbo = GL11.glGetInteger(0x88ed);
            int[] previous = new int[PACK_NAMES.length];
            for (int i = 0; i < previous.length; i++) previous[i] = GL11.glGetInteger(PACK_NAMES[i]);
            int rows = textureRows(width, height);
            ByteBuffer data = MemoryUtil.memAlloc(rows * width * 4);
            try {
                GL15.glBindBuffer(0x88eb, 0);
                for (int i = 0; i < previous.length; i++) GL11.glPixelStorei(PACK_NAMES[i], i == previous.length - 1 ? 1 : 0);
                long start = snapshot.size();
                for (int y = 0; y < height; y += rows) {
                    int count = Math.min(rows, height - y);
                    data.clear().limit(count * width * 4);
                    GL45.glGetTextureSubImage(handle, 0, 0, y, layer, width, count, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, data);
                    snapshot.append(data);
                }
                int internal = GL45.glGetTextureLevelParameteri(handle, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                textures.put(id, new Texture(width, height, internal, new MapExportSpool.Slice(start, size), resource));
            } finally {
                MemoryUtil.memFree(data);
                for (int i = 0; i < previous.length; i++) GL11.glPixelStorei(PACK_NAMES[i], previous[i]);
                GL15.glBindBuffer(0x88eb, pbo);
            }
        }

        ByteBuffer readBuffer(Object vbo) throws Exception {
            if (vbo == null || (boolean) field(vbo, "const") || (boolean) field(vbo, "implements")) {
                throw new IllegalStateException("Вершинный буфер объекта недоступен");
            }
            int size = (int) field(vbo, "goto");
            if (size <= 0) throw new IllegalStateException("Неверный размер буфера объекта");
            ByteBuffer data = MemoryUtil.memAlloc(size);
            try {
                GL45.glGetNamedBufferSubData((int) field(vbo, "byte"), 0L, data);
                byte[] result = new byte[size];
                data.get(result);
                return ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN);
            } finally {
                MemoryUtil.memFree(data);
            }
        }

    }

    record Coverage(Set<Chunk> loaded, Set<Chunk> ready, Map<Chunk, int[]> heights) {}

    static Chunk playerChunk(Object game) throws ReflectiveOperationException {
        Field active = game.getClass().getDeclaredField("e");
        active.setAccessible(true);
        Object player = active.get(game);
        if (player == null) return null;
        Object point = call(player, "if", "153304200");
        int x = (int) Math.floor(((Number) field(point, "case")).doubleValue() / CHUNK);
        int z = (int) Math.floor(((Number) field(point, "import")).doubleValue() / CHUNK);
        return new Chunk(x, z);
    }

    static Coverage terrain(Object world, Area area, List<Cell> output) throws ReflectiveOperationException {
        Object registry = field(call(world, "short", "1554765982"), "private");
        Set<Chunk> loaded = new HashSet<>(), ready = new HashSet<>();
        Map<Chunk, int[]> heights = output == null ? new HashMap<>() : Map.of();
        for (Object chunk : (Iterable<?>) call(registry, "do", "1018845839")) {
            Chunk column = new Chunk((int) field(chunk, "transient"), (int) field(chunk, "float"));
            if (area != null && !area.includes(column)) continue;
            loaded.add(column);
            if (output == null) heights.put(column, (int[]) field(chunk, "volatile"));
        }
        if (loaded.isEmpty()) return new Coverage(loaded, ready, heights);
        Object grid = field(call(world, "throw", "1376962110"), "strictfp");
        ClassLoader loader = world.getClass().getClassLoader();
        Class<?> cellType = loader.loadClass("949691181");
        Field size = cellType.getField("double"), meshField = cellType.getField("boolean");
        Method xPosition = method(cellType, "new", "int"), zPosition = method(cellType, "default", "int");
        Method yPosition = output == null ? null : method(cellType, "return", "int");
        Class<?> meshType = loader.loadClass("1488007653");
        Object empty = meshType.getField("protected").get(null);
        Field disposed = meshType.getField("extends");
        for (Object cell : (Object[]) field(grid, "case")) {
            if (cell == null || size.getInt(cell) != CHUNK) continue;
            Object mesh = meshField.get(cell);
            if (mesh == null || mesh == empty || disposed.getBoolean(mesh)) continue;
            int x = (int) xPosition.invoke(cell), z = (int) zPosition.invoke(cell);
            Chunk column = new Chunk(x / CHUNK, z / CHUNK);
            if (!loaded.contains(column)) continue;
            ready.add(column);
            if (output != null) output.add(new Cell(cell, mesh, x, (int) yPosition.invoke(cell), z));
        }
        return new Coverage(loaded, ready, heights);
    }

    private static Atlas atlas(Object texture) throws ReflectiveOperationException {
        var names = new HashMap<Integer, String>();
        var index = (Map<?, ?>) field(field(texture, "long"), "private");
        for (var entry : index.entrySet()) names.put(Short.toUnsignedInt((short) field(entry.getValue(), "for")), (String) entry.getKey());
        return new Atlas((int) field(texture, "super"), (int) field(texture, "final"), names);
    }

    private static Object game() throws ReflectiveOperationException {
        return call(Class.forName("1402131154"), "try", "1402131154");
    }

    static Object field(Object owner, String name) throws ReflectiveOperationException {
        return owner.getClass().getField(name).get(owner);
    }

    static Object fieldUnchecked(Object owner, String name) {
        try {
            return field(owner, name);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static Object call(Object owner, String name, String result, Object... args) throws ReflectiveOperationException {
        Class<?> type = owner instanceof Class<?> c ? c : owner.getClass();
        return method(type, name, result, args).invoke(owner instanceof Class<?> ? null : owner, args);
    }

    private static Method method(Class<?> type, String name, String result, Object... args) throws NoSuchMethodException {
        for (Method method : type.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == args.length &&
                method.getReturnType().getName().equals(result) &&
                (args.length == 0 || method.getParameterTypes()[0].isInstance(args[0]))) {
                return method;
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name + " -> " + result);
    }

    private static void closeCapture() throws IOException {
        Capture job = current;
        current = null;
        if (job != null) {
            if (job.cycles != null) job.cycles.sky.release();
            job.snapshot.close();
        }
    }

    private static void fail(Throwable failure) {
        try {
            closeCapture();
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String message = cause instanceof OutOfMemoryError
            ? "Недостаточно памяти. Освободите память и повторите экспорт." : cause.getLocalizedMessage();
        status = "Экспорт остановлен. " + (message == null ? cause.getClass().getSimpleName() : message);
        failure.printStackTrace(System.err);
    }
}
