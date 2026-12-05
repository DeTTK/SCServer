package sz.compat;

import imgui.ImGui;
import imgui.type.ImString;
import java.awt.Desktop;
import java.io.ByteArrayInputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

public final class SceneLibrary {
    private static final Path ROOT = Path.of("local_go_library").toAbsolutePath();
    private static final ImString name = new ImString(128);
    private static List<Path> files = List.of();
    private static boolean scanned;
    private static String status = "";

    private static CompletableFuture<String> saving;

    public static void menu(Object mode) {
        if (mode == null || !mode.getClass().getName().equals("775872119")) return;
        MapExport.menu();
        if (!ImGui.beginMenu("Библиотека объектов")) return;
        try {
            if (!scanned) refresh();
            ImGui.inputText("Имя набора", name);
            if (saving != null && saving.isDone()) {
                var done = saving;
                saving = null;
                status = done.join();
                refresh();
            }
            if (saving == null && ImGui.button("Сохранить выделение")) {
                Path target = target(name.get());
                if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
                saving = save(mode, target);
                status = "Получаем настройки объектов с сервера…";
            }
            ImGui.sameLine();
            if (ImGui.button("Обновить")) refresh();
            ImGui.sameLine();
            if (ImGui.button("Открыть папку")) Desktop.getDesktop().open(ROOT.toFile());
            for (Path file : files) {
                if (ImGui.button(ROOT.relativize(file).toString())) {
                    load(mode, file);
                    status = "Набор выбран. Вставьте его в сцену через Ctrl+V.";
                }
            }
        } catch (Exception ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            status = cause instanceof FileAlreadyExistsException ? "Набор с таким именем уже есть" :
                    "Ошибка библиотеки: " + cause;
        } finally {
            if (!status.isEmpty()) ImGui.textWrapped(status);
            ImGui.endMenu();
        }
    }

    private static final ImString meshName = new ImString(128);
    private static String meshStatus = "";

    public static String formatObj(String format, Object[] values) {
        return String.format(Locale.ROOT, format, values);
    }

    public static void modeller(Object state) {
        if (!ImGui.collapsingHeader("Local GO Library (.lgo)")) return;
        ImGui.inputText("Имя файла##mesh", meshName);
        if (ImGui.button("Экспортировать сетку в библиотеку объектов")) {
            try {
                Files.createDirectories(ROOT);
                Path out = target(meshName.get());
                exportMesh(state, out);
                scanned = false;
                meshStatus = "Сохранено: " + ROOT.relativize(out);
            } catch (Exception e) {
                meshStatus = e instanceof FileAlreadyExistsException ? "Набор с таким именем уже есть" : "Ошибка экспорта: " + e;
            }
        }
        if (!meshStatus.isEmpty()) ImGui.textWrapped(meshStatus);
    }

    static byte[] meshBytes(Object mesh, Object pivot) throws ReflectiveOperationException, IOException {
        Class<?> geometry = type("1126738422");
        if (((List<?>)geometry.getField("enum").get(mesh)).isEmpty()) throw new IOException("В объекте нет полигонов");
        var bytes = new java.io.ByteArrayOutputStream();
        var output = new java.io.DataOutputStream(bytes);
        var write = geometry.getMethod("void", java.io.DataOutput.class);
        write.invoke(mesh, output);
        Object copy = geometry.getConstructor().newInstance();
        geometry.getMethod("assert", DataInput.class).invoke(copy, new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        var vertex = type("1244167323");
        var position = vertex.getMethod("native");
        var offset = type("1987590071").getMethod("volatile", type("239386075"));
        var refresh = vertex.getMethod("transient");
        for (Object point : (List<?>)geometry.getField("continue").get(copy)) {
            offset.invoke(position.invoke(point), pivot);
            refresh.invoke(point);
        }
        Class<?> vector = type("239386075");
        double x = -(float)vector.getMethod("const").invoke(pivot);
        double y = -(float)vector.getMethod("interface").invoke(pivot);
        double z = -(float)vector.getMethod("double").invoke(pivot);
        var move = type("1994198637").getMethod("extends", double.class, double.class, double.class);
        for (Object box : (List<?>)geometry.getField("throws").get(copy)) move.invoke(box,x,y,z);
        bytes.reset();
        write.invoke(copy, output);
        return bytes.toByteArray();
    }

    static void exportMesh(Object state, Path out) throws Exception {
        Class<?> editor = type("980961458"), compound = type("98008865"), go = type("1886271463");
        byte[] mesh = meshBytes(editor.getField("new").get(state), editor.getField("double").get(state));
        Object object = editor.getField("assert").get(state);
        Class<?> mode = type("1886848284");
        Object data = go.getMethod("boolean",mode,go,compound).invoke(null,mode.getField("FULL_SAVE").get(null),object,compound.getConstructor().newInstance());
        Object behavior;
        try {
            var getCompound = MethodHandles.publicLookup().findVirtual(compound, "strictfp",
                    MethodType.methodType(compound, String.class));
            behavior = getCompound.invoke(data, "bh");
        } catch (Throwable ex) {
            if (ex instanceof Error error) throw error;
            throw new IOException("Не удалось прочитать параметры объекта", ex);
        }
        compound.getMethod("int",String.class,byte[].class).invoke(behavior,"meshData",mesh);
        Object list = type("1553799403").getConstructor().newInstance();
        list.getClass().getMethod("continue",type("724465038")).invoke(list,data);
        writeSet(out,list);
    }

    private static void refresh() throws IOException {
        Files.createDirectories(ROOT);
        if (!scanned) migrateLegacy();
        try (var paths = Files.walk(ROOT)) {
            files = paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".lgo"))
                    .sorted().toList();
        }
        scanned = true;
    }

    private static void migrateLegacy() throws IOException {
        Path legacy = ROOT.resolveSibling("local_asset_library");
        if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(legacy)) {
            for (Path file : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".lasset")).toList()) {
                String relative = legacy.relativize(file).toString();
                Path to = target(relative.substring(0, relative.length() - ".lasset".length()));
                try {
                    Files.move(file, to);
                } catch (FileAlreadyExistsException conflict) {
                    // Preserve both user files when a modern copy already exists.
                }
            }
        }
    }

    static Path target(String name) throws IOException {
        String[] parts = name.strip().replace((char) 92, '/').split("/", -1);
        for (String part : parts) {
            if (part.isBlank() || part.endsWith(".") || part.endsWith(" ") ||
                    part.matches(".*[:*?\"<>|\\p{Cntrl}].*"))
                throw new IOException("Недопустимое имя набора");
        }
        Path parent = ROOT;
        Path rootReal = ROOT.toRealPath();
        for (int i = 0; i < parts.length - 1; i++) {
            parent = parent.resolve(parts[i]);
            Files.createDirectories(parent);
            if (!parent.toRealPath().startsWith(rootReal)) throw new IOException("Папка за пределами библиотеки");
        }
        return parent.resolve(parts[parts.length - 1] + ".lgo");
    }

    private static Class<?> type(String id) throws ClassNotFoundException {
        return Class.forName(id, false, SceneLibrary.class.getClassLoader());
    }

    public static void remapParents(Object group, java.util.Map<java.util.UUID,java.util.UUID> clones)
            throws ReflectiveOperationException {
        if (clones.isEmpty()) return;
        var entryType = type("1064725133");
        var parent = entryType.getField("new");
        var object = entryType.getField("boolean");
        var nativeParent = type("1886271463").getField("throw");
        for (Object entry : objects(group)) {
            var replacement = clones.get(parent.get(entry));
            if (replacement != null) {
                parent.set(entry, replacement);
                nativeParent.set(object.get(entry), replacement);
            }
        }
    }

    private static List<?> objects(Object group) throws ReflectiveOperationException {
        return (List<?>) group.getClass().getField("instanceof").get(group);
    }

    // The server admits eight concurrent inspector reads per player. Leave room for the open inspector.
    private static final int EXPORT_LANES = 4;
    private static final Executor GAME_THREAD = action -> {
        try {
            type("1172351731").getMethod("switch", Runnable.class).invoke(null, action);
        } catch (ReflectiveOperationException ex) {
            throw new CompletionException(ex);
        }
    };

    static CompletableFuture<String> save(Object mode, Path target) throws ReflectiveOperationException, IOException {
        Object group = mode.getClass().getField("instanceof").get(mode);
        var selection = group == null ? List.of() : objects(group);
        if (selection.isEmpty()) throw new IOException("Выберите объекты на сцене");
        var compound = type("98008865");
        var tag = type("724465038");
        var go = type("1886271463");
        var saveMode = type("1886848284");
        var serialize = go.getMethod("boolean", saveMode, go, compound);
        var full = saveMode.getField("FULL_SAVE").get(null);
        var list = type("1553799403").getConstructor().newInstance();
        var append = list.getClass().getMethod("continue", tag);
        var requests = new CompletableFuture<?>[EXPORT_LANES];
        java.util.Arrays.fill(requests, CompletableFuture.completedFuture(null));
        int nextLane = 0;
        var fallbacks = new AtomicInteger();
        for (Object entry : selection) {
            Object object = entry.getClass().getField("boolean").get(entry);
            if (object == null) throw new IOException("Выделение содержит элемент без игрового объекта");
            Object data = serialize.invoke(null, full, object, compound.getConstructor().newInstance());
            append.invoke(list, data);
            Object behavior = go.getField("byte").get(object);
            if (type("1646774359").isInstance(behavior)) {
                int lane = nextLane++ % requests.length;
                requests[lane] = requests[lane].thenComposeAsync(ignored -> serverBehavior(object, behavior), GAME_THREAD)
                        .handle((value, error) -> {
                    if (error == null) {
                        try {
                            compound.getMethod("native", String.class, tag).invoke(data, "bh", value);
                            return null;
                        } catch (ReflectiveOperationException failed) {
                            error = failed;
                        }
                    }
                    fallbacks.incrementAndGet();
                    System.err.println("[scene-library] Using captured behavior: " + error);
                    return null;
                });
            }
        }
        return CompletableFuture.allOf(requests).thenApplyAsync(ignored -> {
            try {
                writeSet(target, list);
                return "Сохранено: " + target.getFileName() + (fallbacks.get() == 0 ? "" :
                        ". Использованы локальные настройки объектов: " + fallbacks.get());
            } catch (IOException | ReflectiveOperationException ex) {
                throw new CompletionException(ex);
            }
        });
    }

    private static void writeSet(Path target, Object list) throws ReflectiveOperationException, IOException {
        Class<?> compound = type("98008865"), tag = type("724465038");
        var root = compound.getConstructor().newInstance();
        compound.getMethod("while", String.class, int.class).invoke(root, "version", 1);
        compound.getMethod("native", String.class, tag).invoke(root, "objects", list);
        byte[] bytes = (byte[]) type("1464336358").getMethod("break", compound).invoke(null, root);
        Path temp = Files.createTempFile(target.getParent(), ".saving-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static CompletableFuture<Object> serverBehavior(Object object, Object behavior) {
        var result = new CompletableFuture<Object>();
        try {
            var callback = type("1206100213");
            var listener = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "SceneLibraryCallback";
                };
                if (!result.isDone()) {
                    try {
                        byte[] payload = (byte[]) type("725415738").getField("public").get(args[0]);
                        result.complete(readBehavior(behavior, payload));
                    } catch (Exception ex) {
                        result.completeExceptionally(ex);
                    }
                }
                return null;
            });
            type("756736275").getMethod("byte", type("1886271463"), callback).invoke(null, object, listener);
        } catch (ReflectiveOperationException ex) {
            result.completeExceptionally(ex);
        }
        return result.orTimeout(10, TimeUnit.SECONDS);
    }

    static Object readBehavior(Object behavior, byte[] payload) throws Exception {
        if (payload.length == 0 || payload.length > 48 * 1024) throw new IOException("Invalid scene reply length");
        try (var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (payload[0] == 10) {
                var nbt = type("724465038").getMethod("native", DataInput.class).invoke(null, input);
                if (input.available() != 0) throw new IOException("Trailing scene NBT");
                return nbt;
            }
            var reader = behavior.getClass().getMethod("native", DataInput.class);
            if (reader.getDeclaringClass() == type("1646774359")) {
                if (payload.length < 4 || java.nio.ByteBuffer.wrap(payload).getInt() != payload.length - 4)
                    throw new IOException("Invalid prefixed scene NBT length");
            }
            Object copy = reader.invoke(behavior, input);
            if (copy == null || input.available() != 0) throw new IOException("Invalid typed scene reply");
            var compound = type("98008865");
            var saveMode = type("1886848284");
            var data = compound.getConstructor().newInstance();
            type("1079929180").getMethod("protected", saveMode, compound)
                    .invoke(copy, saveMode.getField("FULL_SAVE").get(null), data);
            return data;
        }
    }

    @SuppressWarnings("unchecked")
    static void load(Object mode, Path file) throws Exception {
        var compound = type("98008865");
        var root = type("1464336358").getMethod("strictfp", byte[].class).invoke(null, (Object) Files.readAllBytes(file));
        // Obfuscated getters share names and parameters but return different tag types.
        var lookup = MethodHandles.publicLookup();
        var version = lookup.findVirtual(compound, "strictfp", MethodType.methodType(int.class, String.class));
        var listType = type("1553799403");
        var getList = lookup.findVirtual(compound, "public", MethodType.methodType(listType, String.class));
        Object list;
        try {
            if ((int) version.invoke(root, "version") != 1) throw new IOException("Неизвестная версия набора");
            list = getList.invoke(root, "objects");
        } catch (Throwable ex) {
            if (ex instanceof Error error) throw error;
            throw new IOException("Не удалось прочитать набор", ex);
        }
        var go = type("1886271463");
        var factory = lookup.findStatic(go, "throws", MethodType.methodType(go, compound));
        var entry = type("1064725133").getConstructor(go);
        var group = type("1919451700").getConstructor().newInstance();
        var loaded = (List<Object>) objects(group);
        for (Object data : (List<?>) listType.getField("for").get(list)) {
            try {
                loaded.add(entry.newInstance(factory.invoke(data)));
            } catch (Throwable ex) {
                if (ex instanceof Error error) throw error;
                throw new IOException("Не удалось восстановить объект", ex);
            }
        }
        if (loaded.isEmpty()) throw new IOException("Набор пуст");
        mode.getClass().getField("catch").set(mode, group);
        mode.getClass().getField("static").setBoolean(mode, false);
    }
}
