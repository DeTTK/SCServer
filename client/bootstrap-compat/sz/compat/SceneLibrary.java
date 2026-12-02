package sz.compat;

import imgui.ImGui;
import imgui.type.ImString;
import java.awt.Desktop;
import java.util.Locale;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.*;
import java.util.List;

public final class SceneLibrary {
    private static final Path ROOT = Path.of("local_go_library").toAbsolutePath();
    private static final ImString name = new ImString(128);
    private static List<Path> files = List.of();
    private static boolean scanned;
    private static String status = "";

    public static void menu(Object mode) {
        if (mode == null || !mode.getClass().getName().equals("775872119") ||
                !ImGui.beginMenu("Библиотека объектов")) return;
        try {
            if (!scanned) refresh();
            ImGui.inputText("Имя набора", name);
            if (ImGui.button("Сохранить выделение")) {
                Path target = target(name.get());
                byte[] bytes = encode(mode);
                Path temp = Files.createTempFile(target.getParent(), ".saving-", ".tmp");
                try {
                    Files.write(temp, bytes);
                    Files.move(temp, target);
                } finally {
                    Files.deleteIfExists(temp);
                }
                refresh();
                status = "Сохранено: " + target.getFileName();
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

    private static List<?> objects(Object group) throws ReflectiveOperationException {
        return (List<?>) group.getClass().getField("instanceof").get(group);
    }

    static byte[] encode(Object mode) throws ReflectiveOperationException, IOException {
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
        for (Object entry : selection) {
            Object object = entry.getClass().getField("boolean").get(entry);
            if (object == null) throw new IOException("Выделение содержит элемент без игрового объекта");
            append.invoke(list, serialize.invoke(null, full, object, compound.getConstructor().newInstance()));
        }
        var root = compound.getConstructor().newInstance();
        compound.getMethod("while", String.class, int.class).invoke(root, "version", 1);
        compound.getMethod("native", String.class, tag).invoke(root, "objects", list);
        return (byte[]) type("1464336358").getMethod("break", compound).invoke(null, root);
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
