package tuning;

import imgui.ImGui;
import imgui.flag.ImGuiCond;
import imgui.type.ImBoolean;
import imgui.type.ImString;
import java.lang.reflect.Method;
import szmods.api.*;

public final class TuningPanel implements ClientMod {
    private static final int HOME = 268;
    private static final int SCREENSHOT_KEY = 291;
    private static final int F13 = 302, F24 = 313;
    private record Field(String id, String title) {}
    private static final Field[] WEAPON = {
        new Field("damage", "Урон вблизи"), new Field("distant_damage", "Урон вдали"),
        new Field("range", "Дальность, м"), new Field("rpm", "Лимит скорострельности, выстр./мин"),
        new Field("head_multiplier", "Множитель попадания в голову")
    };
    private static final Field[] CHARACTER = {
        new Field("health", "Макс. здоровье, + ед."), new Field("walk", "Скорость движения, + %"),
        new Field("sprint", "Бонус спринта, + %"), new Field("damage", "Урон, + %")
    };
    private static final Field[] ARMOR = {
        new Field("health", "Макс. здоровье, + ед."), new Field("bullet_resistance", "Пулестойкость, + ед."),
        new Field("heal_efficiency", "Эффективность лечения, + %")
    };

    private final ImBoolean open = new ImBoolean(false);
    private final ImString value = new ImString(32);
    private SettingsRegistry.NumberSetting hotkey;
    private Method nativeKeyDown;
    private Object player;
    private boolean down, chord, returnFocus;
    private int target, selected;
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
            if (!chord && player != null) open.set(!open.get());
            chord = false;
        }
        down = pressed;
    }
    private boolean keyDown(InputSnapshot input, int key) throws ReflectiveOperationException {
        return input.keyDown(key) || nativeKeyDown != null && (boolean) nativeKeyDown.invoke(null, key);
    }
    @Override public Object onClientHook(String hook, Object... args) {
        return hook.equals("input.ui-capture.v1") && open.get() && player != null ? Boolean.TRUE : null;
    }
    @Override public void onFrame(ClientFrame frame) throws Exception {
        Object game = frame.game();
        var playerField = game.getClass().getDeclaredField("e");
        playerField.setAccessible(true);
        Object current = playerField.get(game);
        if (current != player) {
            open.set(false);
            chord = down;
            returnFocus = false;
            notice = "";
            player = current;
        }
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
        ImGui.setNextWindowSize(420, 245, ImGuiCond.FirstUseEver);
        boolean visible = ImGui.begin("Тюнинг###stat-tuning", open);
        try {
            if (visible) panel();
        } finally {
            ImGui.end();
        }
    }

    private void panel() throws Exception {
        selectTarget("Оружие в руках", 0);
        ImGui.sameLine();
        selectTarget("Броня", 1);
        ImGui.sameLine();
        selectTarget("Персонаж", 2);
        Field[] fields = target == 0 ? WEAPON : target == 1 ? ARMOR : CHARACTER;
        if (ImGui.beginCombo("Параметр", fields[selected].title())) {
            try {
                for (int i = 0; i < fields.length; i++) {
                    if (ImGui.selectable(fields[i].title(), i == selected)) {
                        selected = i;
                        value.set("");
                    }
                }
            } finally {
                ImGui.endCombo();
            }
        }
        ImGui.inputText("Значение", value);
        String prefix = target == 0 ? "/itemstats" : target == 1 ? "/itemstats armor" : "/charactertune";
        if (ImGui.button("Применить")) {
            String raw = value.get().trim().replace(',', '.');
            try {
                double number = Double.parseDouble(raw);
                if (!Double.isFinite(number)) throw new NumberFormatException();
                send(prefix + " " + fields[selected].id() + " " + number);
            } catch (NumberFormatException invalid) {
                notice = "Введите число";
            }
        }
        ImGui.sameLine();
        if (ImGui.button("Сбросить параметр")) send(prefix + " reset " + fields[selected].id());
        ImGui.sameLine();
        if (ImGui.button("Показать правки")) send(prefix + " show");
        if (!notice.isEmpty()) ImGui.textWrapped(notice);
    }

    private void selectTarget(String label, int index) {
        if (ImGui.radioButton(label, target == index) && target != index) {
            target = index;
            selected = 0;
            value.set("");
            notice = "";
        }
    }

    private void send(String command) throws Exception {
        Object packet = Class.forName("1284573787").getConstructor(String.class).newInstance(command);
        call(packet, "boolean", "void");
        notice = "Ответ сервера в чате";
    }
    private static Object call(Object receiver, String name, String returns) throws ReflectiveOperationException {
        Class<?> type = receiver instanceof Class<?> c ? c : receiver.getClass();
        for (Method method : type.getMethods())
            if (method.getName().equals(name) && method.getParameterCount() == 0 && method.getReturnType().getName().equals(returns))
                return method.invoke(receiver instanceof Class<?> ? null : receiver);
        throw new NoSuchMethodException(type.getName() + "." + name);
    }
}
