package sz.compat;

import imgui.ImGui;
import java.lang.reflect.Method;
import java.util.List;

public final class ModellerMenu {
    private static final String POPUP = "##modeller-selection-actions";
    private static final Class<?> STATE = nativeType("980961458");
    private static final Class<?> MODE = nativeType("653947343");

    private enum Action {
        REMOVE("Удалить выделение", "1300164775", "11300934", "final", MODE),
        INSET("Inset", "1921640702", "502733386", "const", nativeType("1921640702")),
        SUBDIVIDE("Subdivide", "1928054763", "129384558", "super", nativeType("1928054763")),
        ALIGN_UV("Выровнять UV", "1573564839", "110175110", "volatile", null),
        FIT_UV("Вписать UV", "1573564839", "1401392996", "goto", nativeType("1573564839"));

        final String label;
        final Class<?> panel;
        final Class<?> parameter;
        final Method available;
        final Method callback;

        Action(String label, String tool, String factory, String method, Class<?> parameter) {
            this.label = label;
            this.panel = nativeType(tool);
            this.parameter = parameter;
            try {
                available = panel.getMethod("float", STATE);
                callback = nativeType(factory).getMethod(method, parameter == null
                        ? new Class<?>[]{STATE} : new Class<?>[]{parameter, STATE});
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    private static Class<?> nativeType(String name) {
        try {
            return Class.forName(name, false, ModellerMenu.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static void draw(Object modeller, Object state) throws ReflectiveOperationException {
        if (state == null) return;
        var io = ImGui.getIO();
        if (!io.getWantTextInput() && !io.getKeyCtrl() && !io.getKeyAlt() && !io.getKeySuper()
                && !ImGui.isAnyItemActive() && ImGui.isKeyPressed(88, false)) ImGui.openPopup(POPUP);
        if (!ImGui.beginPopup(POPUP)) return;
        try {
            for (Action action : Action.values()) {
                Object panel = panel(modeller, action);
                boolean enabled = enabled(state, panel, action);
                if (ImGui.menuItem(action.label, "", false, enabled) && enabled)
                    apply(state, panel, action);
            }
        } finally {
            ImGui.endPopup();
        }
    }

    private static Object panel(Object modeller, Action action) throws ReflectiveOperationException {
        for (Object tool : (List<?>) modeller.getClass().getField("private").get(modeller))
            if (action.panel.isInstance(tool)) return tool;
        throw new IllegalStateException("Missing modeller tool " + action.panel.getName());
    }

    private static boolean enabled(Object state, Object panel, Action action) throws ReflectiveOperationException {
        return (boolean) STATE.getMethod("const").invoke(state) && (boolean) action.available.invoke(panel, state);
    }

    private static void apply(Object state, Object panel, Action action) throws ReflectiveOperationException {
        Object argument = action.parameter == MODE ? STATE.getMethod("enum").invoke(state) : panel;
        Object operation = action.callback.invoke(null, action.parameter == null
                ? new Object[]{state} : new Object[]{argument, state});
        Object history = STATE.getField("byte").get(state);
        history.getClass().getMethod("float", Runnable.class).invoke(history, operation);
    }
}
