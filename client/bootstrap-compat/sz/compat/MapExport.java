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
    private static final imgui.type.ImBoolean prepare = new imgui.type.ImBoolean(false);
    private static Capture current;
    private static CompletableFuture<Result> writing;
    private static volatile String status = "";
    private static boolean overlayFailed;

    private MapExport() {}

    private static List<Path> contours = List.of();
    private static boolean readingContours;
    private static void savedAreas(Object game) throws Exception {
        if (!ImGui.beginMenu("Экспорт по списку чанков")) {
            readingContours=false;
            return;
        }
        try {
            if (!readingContours) {
                Path dir = Path.of("map-exports","areas");
                contours = List.of();
                if (Files.isDirectory(dir)) {
                    try (var list = Files.list(dir)) {
                        contours = list.filter(p -> p.getFileName().toString().endsWith(".chunks"))
                            .filter(p -> Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).sorted().toList();
                    }
                }
                readingContours=true;
            }
            ImGui.text("map-exports/areas/*.chunks");
            ImGui.text("В каждой строке X и Z чанка через пробел.");
            if (!contours.isEmpty()) {
                ImGui.separator();
                ImGui.text("Начать экспорт в " + (blend.get() ? ".blend" : ".glb"));
                for (Path path : contours) {
                    String file = path.getFileName().toString();
                    String name = file.substring(0,file.length()-7);
                    if (ImGui.menuItem(name+"##"+file)) {
                        String filename = name + "-" + System.currentTimeMillis() + (blend.get() ? ".blend" : ".glb");
                        beginChunks(game,MapExportPlan.read(path),Path.of("map-exports",filename));
                        break;
                    }
                }
            }
        } finally {
            ImGui.endMenu();
        }
    }

    public static void controlPanel() {
        if (!ImGui.beginMenu("Экспорт карты")) { readingContours=false; return; }
        try {
            if (current == null && writing == null) {
                Object game = game();
                Area area = selection.draw(game);
                ImGui.checkbox("Собрать .blend для Cycles", blend);
                if (blend.get()) {
                    ImGui.checkbox("Подготовить файлы без запуска Blender", prepare);
                    ImGui.textWrapped(prepare.get()
                        ? "Для больших карт. После выхода из игры запустите сборку из сохранённой папки."
                        : "Нужен установленный Blender. Геометрия также сохранится отдельно.");
                }
                if (area != null && ImGui.button("Сохранить")) {
                    int x = Math.multiplyExact(area.minX(), CHUNK);
                    int z = Math.multiplyExact(area.minZ(), CHUNK);
                    int endX = Math.multiplyExact(Math.addExact(area.maxX(), 1), CHUNK);
                    int endZ = Math.multiplyExact(Math.addExact(area.maxZ(), 1), CHUNK);
                    Path path = Path.of("map-exports", "terrain-" + x + "-" + z + "-" + System.currentTimeMillis() + (blend.get() ? ".blend" : ".glb"));
                    begin(game, x, z, endX, endZ, path);
                } else savedAreas(game);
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
        start(game,new Bounds(x,z,endX,endZ),target,null);
    }

    /** Explicit X,Z chunk pairs, e.g. the non-rectangular outline of a location. */
    public static void beginChunks(Object game, int[] chunks, Path target) throws Exception {
        if (current != null || writing != null) throw new IllegalStateException("Экспорт уже выполняется");
        if (!GL.getCapabilities().OpenGL45) throw new IllegalStateException("Для экспорта требуется OpenGL 4.5");
        MapExportPlan plan = new MapExportPlan(chunks);
        Area a = plan.area;
        start(game,new Bounds(a.minX()*CHUNK,a.minZ()*CHUNK,(a.maxX()+1)*CHUNK,(a.maxZ()+1)*CHUNK),target,plan);
    }

    private static void start(Object game, Bounds bounds, Path target, MapExportPlan plan) throws Exception {
        current = new Capture(game,bounds,target,plan);
        status = current.stream != null ? "Запрашиваем чанки у сервера…" : "Захватываем сетку: 0 из " + current.cells.size();
    }

    public static void frame() {
        if (current == null && writing == null) return;
        try {
            if (writing != null) {
                if (!writing.isDone()) return;
                var completed = writing;
                writing = null;
                Result result = completed.join();
                status = (Files.isDirectory(result.file()) ? "Файлы для сборки Blender: " : "Сохранено: ") + result.file() + " | треугольников " + result.triangles()
                    + ", текстур " + result.textures() + ", объектов " + result.objects() + ", секций " + result.sections()
                    + (result.skipped() == 0 ? "" : ". Пропущено ресурсов: " + result.skipped());
                return;
            }
            Capture job = current;
            if (call(job.game, "throws", "1054393445") != job.world) throw new IllegalStateException("Мир сменился во время захвата");
            if (job.stream != null && job.stream.pending()) {
                status = job.stream.tick();
            } else if (job.nextCell < job.cells.size()) {
                job.objects.prefetch();
                job.captureCells();
                status = "Захватываем сетку: " + job.nextCell + " из " + job.cells.size();
            } else if (job.objects.remaining() > 0) {
                job.captureModels();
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
                status = "Читаем материалы объектов: " + (job.objects.textures.size() - job.texturesRemaining())
                    + " из " + job.objects.textures.size();
            } else if (job.cycles != null && job.cycles.water.pending()) {
                status = "Читаем карты волн…";
            } else {
                if ((job.snow != null) != MapExportSnow.active())
                    throw new IllegalStateException("Сезон сменился во время захвата. Повторите экспорт.");
                if (!job.meshesValid()) throw new IllegalStateException("Геометрия изменилась во время захвата. Повторите экспорт.");
                if (job.cycles != null) job.cycles.sky.release();
                status = "Записываем карту…";
                writing = CompletableFuture.supplyAsync(() -> {
                    try {
                        Result model;
                        try (var snapshot = job.snapshot) {
                            model = write(job.target, job.bounds, job.stride, job.draws, job.textures,
                                job.objects.instances, job.grass, job.objects.skipped, snapshot, job.cycles != null, job.snow, job.ground,
                                update -> status = update);
                            if (job.ground != null) job.cycles.ground(job.ground,job.textures,snapshot);
                        }
                        if (job.cycles == null) return model;
                        status = job.prepareOnly ? "Сохраняем файлы для Blender…" : "Blender собирает сцену Cycles…";
                        return job.cycles.build(model,job.output,job.prepareOnly);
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

    record Cell(Object nativeCell, Object mesh, int x, int y, int z) {
        static final Comparator<Cell> ORDER = Comparator.comparingInt(Cell::x).thenComparingInt(Cell::z).thenComparingInt(Cell::y);
        boolean hasGeometry() throws ReflectiveOperationException {
            for (Object pass : (Object[])field(mesh,"throws")) {
                Object vbo = field(pass,"double");
                if (vbo != null && (int)field(vbo,"goto") > 0) return true;
            }
            return false;
        }
    }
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
        final boolean prepareOnly;
        final MapExportSnow snow;
        final int stride;
        final Atlas low, high;
        final MapExportGround ground;
        final MapExportObjects objects;
        final MapExportGrass grass = new MapExportGrass();
        final List<Cell> cells = new ArrayList<>();
        final List<Draw> draws = new ArrayList<>();
        final Map<Integer, Texture> textures = new HashMap<>();
        final Set<Integer> pendingLayers = new LinkedHashSet<>();
        final MapExportSpool snapshot;
        final MapExportStream stream;
        int nextCell;
        // The native streamer can evict a high mip in less time than it takes
        // to visit every texture in a location. Revisit only a small active set.
        private static final int IN_FLIGHT = 12;
        private ArrayDeque<Map.Entry<Integer, Object>> queuedTextures;
        private final ArrayDeque<Map.Entry<Integer, Object>> activeTextures = new ArrayDeque<>();
        final Map<Integer, Long> textureRequests = new HashMap<>();
        final Map<Integer, Long> mipRequests = new HashMap<>();

        boolean hasObjectTextures() {
            if (queuedTextures == null) queuedTextures = new ArrayDeque<>(objects.textures.entrySet());
            return texturesRemaining() > 0;
        }

        int texturesRemaining() { return queuedTextures.size() + activeTextures.size(); }

        void captureObjectTexture() throws Exception {
            while (activeTextures.size() < IN_FLIGHT && !queuedTextures.isEmpty())
                activeTextures.addLast(queuedTextures.removeFirst());
            long until = System.nanoTime() + 2_000_000L;
            int remaining = activeTextures.size();
            while (remaining-- > 0) {
                if (tryTexture(activeTextures.removeFirst())) break; // at most one readback per frame
                if (System.nanoTime() >= until) break;
            }
        }

        private boolean tryTexture(Map.Entry<Integer, Object> entry) throws Exception {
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
                        && System.nanoTime() - mipRequests.getOrDefault(entry.getKey(), started - 1_000_000_000L) >= 500_000_000L) {
                    mipRequests.put(entry.getKey(),System.nanoTime());
                    if (Boolean.getBoolean("sz.export.trace")) System.out.println("[map-export] mip " + ref
                        + " " + width + "x" + height + " / " + sourceWidth + "x" + sourceHeight + " resident=" + residentMip
                        + " ref=" + ref.getClass().getName() + " sampler=" + resource.getClass().getName());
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
                activeTextures.addLast(entry);
                return false;
            }
            return true;
        }

        Capture(Object game, Bounds bounds, Path target, MapExportPlan selection) throws Exception {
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
            Coverage coverage = terrain(world, null, null);
            if (selection == null) {
                if (area.count(coverage.ready()) < area.size() || area.count(terrain(world,area,cells).ready()) < area.size()) {
                    cells.clear();
                    selection = new MapExportPlan(area);
                } else cells.sort(Cell.ORDER);
            }
            snow = MapExportSnow.capture(bounds);
            cycles = output.equals(this.target) ? null : new MapExportCycles(game, bounds, world, snow);
            prepareOnly = cycles != null && prepare.get();
            objects = new MapExportObjects(world, cycles, snow);
            stream = selection == null ? null : new MapExportStream(this,selection,coverage.loaded());
            if (stream == null) objects.collect(world,bounds,cycles,snow,null);
            Object atlas = field(call(game, "const", "1535940098"), "default");
            low = atlas(field(atlas, "double"));
            high = atlas(field(atlas, "int"));
            ground = cycles == null ? null : MapExportGround.open(low.names);
            snapshot = MapExportSpool.create(target);
            try {
                if (cycles != null) cycles.sky.arm();
            } catch (Exception failure) {
                snapshot.close();
                throw failure;
            }
        }

        boolean meshesValid() throws ReflectiveOperationException {
            for (Cell cell : cells)
                if (field(cell.nativeCell,"boolean") != cell.mesh || (boolean)field(cell.mesh,"extends")) return false;
            return true;
        }

        void captureCells() throws Exception {
            long deadline = System.nanoTime()+5_000_000L;
            int stop = Math.min(cells.size(),nextCell+32);
            while (nextCell<stop) {
                captureCell(cells.get(nextCell++));
                if (System.nanoTime() >= deadline) break;
            }
        }

        void captureModels() throws Exception {
            long deadline = System.nanoTime()+5_000_000L;
            int batch = Math.min(16,objects.remaining());
            for (int i=0; i<batch; i++) {
                objects.captureNext(this);
                if (System.nanoTime() >= deadline) break;
            }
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
                        if (ground != null && pass == 0) ground.observe(data,stride,pendingLayers);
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

    // The renderer can build the surface before the floor of a column or vice versa.
    // Require full-resolution grid coverage at both ends of each occupied band.
    // The upper end may contain only invisible blockers and never receive a VBO.
    // The floor is exposed from below and must finish meshing before we read it.
    static int exposedSections(int occupied) {
        return occupied & ~((occupied << 1) & (occupied >>> 1));
    }

    static Coverage terrain(Object world, Area area, List<Cell> output) throws ReflectiveOperationException {
        Object registry = field(call(world, "short", "1554765982"), "private");
        Set<Chunk> loaded = new HashSet<>(), ready = new HashSet<>();
        Map<Chunk, int[]> heights = output == null ? new HashMap<>() : Map.of();
        Map<Chunk,Integer> pending = output == null ? null : new HashMap<>();
        Field blockCount = null;
        for (Object chunk : (Iterable<?>) call(registry, "do", "1018845839")) {
            Chunk column = new Chunk((int) field(chunk, "transient"), (int) field(chunk, "float"));
            if (area != null && !area.includes(column)) continue;
            loaded.add(column);
            if (output == null) heights.put(column, (int[]) field(chunk, "volatile"));
            else {
                Object[] sections = (Object[]) field(chunk,"extends");
                int occupied = 0;
                for (int i=0; i<sections.length; i++) {
                    if (sections[i] == null) continue;
                    if (blockCount == null) blockCount = sections[i].getClass().getField("goto");
                    if (blockCount.getInt(sections[i]) != 0) occupied |= 1 << i;
                }
                pending.put(column,exposedSections(occupied));
            }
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
        Object blank = meshType.getField("char").get(null);
        Field disposed = meshType.getField("extends");
        for (Object cell : (Object[]) field(grid, "case")) {
            if (cell == null || size.getInt(cell) != CHUNK) continue;
            Object mesh = meshField.get(cell);
            if (mesh == null || disposed.getBoolean(mesh)) continue;
            if (output == null && (mesh == empty || mesh == blank)) continue;
            int x = (int) xPosition.invoke(cell), z = (int) zPosition.invoke(cell);
            Chunk column = new Chunk(x / CHUNK, z / CHUNK);
            if (!loaded.contains(column)) continue;
            if (output != null) {
                int y = (int) yPosition.invoke(cell);
                if (y != 0 || mesh != empty) pending.put(column,pending.get(column) & ~(1 << (y / CHUNK)));
                if (mesh == empty || mesh == blank) continue;
                output.add(new Cell(cell, mesh, x, y, z));
            }
            ready.add(column);
        }
        if (pending != null) ready.removeIf(c -> pending.get(c) != 0);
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
            if (job.stream != null) job.stream.close();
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
