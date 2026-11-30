package tuning;

import com.google.gson.Gson;
import imgui.ImGui;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import imgui.flag.ImGuiCond;
import imgui.type.ImBoolean;
import imgui.type.ImString;
import java.lang.reflect.Method;
import szmods.api.*;

public final class TuningPanel implements ClientMod {
    private static final int HOME = 268;
    private static final int SCREENSHOT_KEY = 291;
    private static final int F13 = 302, F24 = 313;
    private static final Gson JSON = new Gson();
    private static final String[] TARGETS = {"Оружие в руках", "Надетая броня", "Персонаж"};
    private record Field(String id, Double base, Double value, double min, double max) {}
    private record View(String item, List<Field> fields) {}
    private record Reply(int sequence, boolean ok, String message, View view) {}
    private record Incoming(Object connection, byte[] data) {}

    private final ImBoolean open = new ImBoolean(false);
    private final ImString filter = new ImString(96);
    private final ArrayBlockingQueue<Incoming> replies = new ArrayBlockingQueue<>(8);
    private final Map<String,ImString> values = new LinkedHashMap<>();
    private SettingsRegistry.NumberSetting hotkey;
    private Method nativeKeyDown, sendPacket;
    private Object player, connection;
    private boolean down, chord, returnFocus, needsRefresh;
    private int target, sequence, pending;
    private long deadline;
    private View view;
    private String notice = "";

    @Override public void registerKeybinds(KeybindRegistry keys) {
        keys.register("panel", "Тюнинг: открыть панель", HOME);
    }
    @Override public void registerSettings(SettingsRegistry settings) {
        var tab = settings.registerTab("panel", "Тюнинг");
        hotkey = tab.numberSetting("key", "Клавиша панели (GLFW, Home = 268)", HOME, 32, 348);
        hotkey.onChange(value -> { down = false; chord = false; });
    }
    @Override public void onClientReady(ClientContext context) throws Exception {
        nativeKeyDown = Class.forName("877572775").getMethod("szmods$original$interface", int.class);
        int savedKey = Math.round(hotkey.get().floatValue());
        if (savedKey == SCREENSHOT_KEY || savedKey == F24) hotkey.set((double) HOME);
    }
    @Override public void onInput(InputSnapshot input) throws Exception {
        int key = hotkey == null ? HOME : Math.round(hotkey.get().floatValue());
        boolean pressed = keyDown(input, key);
        if (pressed || down) {
            // The stock client uses extended F-key chords. Wait for release so a
            // chord starting with our key cannot open the panel on its first press.
            for (int other = F13; other <= F24 && !chord; other++)
                chord = other != key && keyDown(input, other);
            for (int modifier = 340; modifier <= 347 && !chord; modifier++)
                chord = modifier != key && keyDown(input, modifier);
        }
        if (!pressed && down) {
            if (!chord && player != null) {
                open.set(!open.get());
                if (open.get()) needsRefresh = true;
            }
            chord = false;
        }
        down = pressed;
    }
    private boolean keyDown(InputSnapshot input, int key) throws ReflectiveOperationException {
        return input.keyDown(key) || nativeKeyDown != null && (boolean) nativeKeyDown.invoke(null, key);
    }
    @Override public Object onClientHook(String hook, Object... args) {
        if (hook.equals("stat-tuning.reply.v1")) {
            replies.offer(new Incoming(args[0], (byte[]) args[1]));
            return Boolean.TRUE;
        }
        return hook.equals("input.ui-capture.v1") && open.get() && player != null ? Boolean.TRUE : null;
    }
    @Override public void onFrame(ClientFrame frame) throws Exception {
        Object game = frame.game();
        var playerField = game.getClass().getDeclaredField("e");
        playerField.setAccessible(true);
        Object current = playerField.get(game);
        Object activeConnection = call(game, "transient", "1219970978");
        if (current != player || activeConnection != connection) {
            open.set(false);
            chord = down;
            returnFocus = false;
            notice = "";
            pending = 0;
            view = null;
            values.clear();
            player = current;
            connection = activeConnection;
            sendPacket = null;
        }
        receiveReplies();
        Object screen = call(game, "float", "622415611");
        if (screen != null) {
            open.set(false);
            returnFocus = false;
        }
        if (!open.get() || player == null) {
            if (returnFocus) {
                returnFocus = false;
                call(game, "extends", "void");
            }
            return;
        }
        returnFocus |= (Boolean) call(game, "try", "boolean");
        call(game, "import", "void");
        call(call(Class.forName("976516049"), "try", "976516049"), "throw", "void");
        if (needsRefresh && pending == 0) {
            needsRefresh = false;
            request(null);
        }
        float width = Math.min(940, ImGui.getIO().getDisplaySizeX() * 0.90f);
        float height = Math.min(680, ImGui.getIO().getDisplaySizeY() * 0.88f);
        ImGui.setNextWindowSize(width, height, ImGuiCond.FirstUseEver);
        boolean visible = ImGui.begin("Тюнинг###stat-tuning-editor", open);
        try {
            if (visible) panel();
        } finally {
            ImGui.end();
        }
    }

    private void receiveReplies() {
        for (Incoming packet; (packet = replies.poll()) != null;) {
            if (packet.connection() != connection || pending == 0) continue;
            try {
                Reply reply = JSON.fromJson(new String(packet.data(), StandardCharsets.UTF_8), Reply.class);
                if (reply.sequence() != pending) continue;
                pending = 0;
                notice = reply.message();
                if (reply.ok() && reply.view() != null) {
                    view = reply.view();
                    values.clear();
                    for (Field field : view.fields()) {
                        ImString input = new ImString(32);
                        if (field.value() != null) input.set(number(field.value()));
                        values.put(field.id(), input);
                    }
                }
            } catch (RuntimeException error) {
                notice = "Не удалось прочитать ответ сервера";
                pending = 0;
            }
        }
        if (pending != 0 && System.nanoTime() >= deadline) {
            pending = 0;
            notice = "Сервер не ответил. Проверьте версию сервера и нажмите «Обновить».";
        }
    }

    private void panel() {
        for (int i = 0; i < TARGETS.length; i++) {
            if (i != 0) ImGui.sameLine();
            if (ImGui.radioButton(TARGETS[i], i == target) && i != target && pending == 0) {
                target = i;
                view = null;
                values.clear();
                filter.set("");
                request(null);
            }
        }
        ImGui.separator();
        ImGui.textWrapped("Пустое поле возвращает штатное значение. Для брони и персонажа правки записываются как прибавки.");
        ImGui.setNextItemWidth(250);
        ImGui.inputText("Поиск параметра", filter);
        ImGui.sameLine();
        if (ImGui.button("Обновить") && pending == 0) {
            view = null;
            values.clear();
            request(null);
        }
        if (view != null) {
            String query = filter.get().trim().toLowerCase(Locale.ROOT);
            ImGui.beginChild("stat-tuning-fields", 0, Math.max(85, ImGui.getContentRegionAvailY() - 96), true);
            try {
                for (Field field : view.fields()) {
                    String title = title(field.id());
                    if (!field.id().contains(query) && !title.toLowerCase(Locale.ROOT).contains(query)) continue;
                    ImGui.pushID(field.id());
                    try {
                        ImGui.setNextItemWidth(118);
                        ImGui.inputText("##value", values.get(field.id()));
                        ImGui.sameLine();
                        ImGui.text(title + "  ·  база " + (field.base() == null ? "—" : number(field.base())));
                    } finally {
                        ImGui.popID();
                    }
                }
            } finally {
                ImGui.endChild();
            }
            if (ImGui.button("Применить изменения") && pending == 0) apply();
            ImGui.sameLine();
            if (ImGui.button("Очистить поля") && pending == 0) values.values().forEach(input -> input.set(""));
        }
        if (!notice.isEmpty()) ImGui.textWrapped(notice);
    }

    private void apply() {
        var changes = new LinkedHashMap<String,Double>();
        for (Field field : view.fields()) {
            String value = values.get(field.id()).get().trim().replace(',', '.');
            if (value.isEmpty()) {
                if (field.value() != null) changes.put(field.id(), null);
                continue;
            }
            try {
                double parsed = Double.parseDouble(value);
                if (!Double.isFinite(parsed) || parsed < field.min() || parsed > field.max()) throw new NumberFormatException();
                if (field.value() == null || parsed != field.value()) changes.put(field.id(), parsed);
            } catch (NumberFormatException invalid) {
                notice = title(field.id()) + ": допустимый диапазон " + number(field.min()) + " … " + number(field.max());
                return;
            }
        }
        if (changes.isEmpty()) notice = "Нет изменений";
        else request(changes);
    }

    private void request(Map<String,Double> changes) {
        if (connection == null) {
            notice = "Подключитесь к миру";
            return;
        }
        try {
            if (sendPacket == null)
                sendPacket = connection.getClass().getMethod("else", Class.forName("1884662238"));
            int serial = sequence == Integer.MAX_VALUE ? 1 : sequence + 1;
            sequence = serial;
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeByte(1);
                out.writeInt(serial);
                out.writeByte(target);
                out.writeBoolean(changes != null);
                if (changes != null) {
                    UUID item = UUID.fromString(view.item());
                    out.writeLong(item.getMostSignificantBits());
                    out.writeLong(item.getLeastSignificantBits());
                    out.writeByte(changes.size());
                    for (var entry : changes.entrySet()) {
                        out.writeUTF(entry.getKey());
                        out.writeBoolean(entry.getValue() != null);
                        if (entry.getValue() != null) out.writeDouble(entry.getValue());
                    }
                }
            }
            Object packet = Class.forName("szmods.bridge.TuningRequest").getConstructor(byte[].class)
                .newInstance((Object) bytes.toByteArray());
            Object envelope = Class.forName("385693344").getConstructor(Class.forName("499058674")).newInstance(packet);
            sendPacket.invoke(connection, envelope);
            pending = serial;
            deadline = System.nanoTime() + 8_000_000_000L;
            notice = changes == null ? "Читаем параметры…" : "Сохраняем изменения…";
        } catch (Exception error) {
            pending = 0;
            notice = "Не удалось отправить запрос тюнинга";
            System.err.println("[stat-tuning] " + error);
        }
    }

    private static String number(double value) {
        return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String title(String id) {
        return switch (id) {
            case "damage" -> "Урон";
            case "distant_damage" -> "Урон вдали";
            case "range" -> "Дальность";
            case "rpm" -> "Предел скорострельности";
            case "head_multiplier" -> "Множитель попадания в голову";
            case "falloff_start" -> "Начало падения урона";
            case "falloff_end" -> "Конец падения урона";
            case "health", "health_bonus" -> "Максимальное здоровье";
            case "walk", "speed_modifier" -> "Скорость движения";
            case "sprint", "sprint_speed_modifier" -> "Бонус спринта";
            case "bullet_resistance", "bullet_dmg_factor" -> "Пулестойкость";
            case "heal_efficiency" -> "Эффективность лечения";
            default -> id;
        };
    }
    private static Object call(Object receiver, String name, String returns) throws ReflectiveOperationException {
        Class<?> type = receiver instanceof Class<?> c ? c : receiver.getClass();
        for (Method method : type.getMethods())
            if (method.getName().equals(name) && Modifier.isStatic(method.getModifiers()) == (receiver instanceof Class<?>) && method.getParameterCount() == 0 && method.getReturnType().getName().equals(returns))
                return method.invoke(receiver instanceof Class<?> ? null : receiver);
        throw new NoSuchMethodException(type.getName() + "." + name);
    }
}
