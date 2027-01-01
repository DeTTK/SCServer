package gamecompat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Tab "Новогодняя ёлочка" of the game menu. The screen itself is in the client, this version of the menu only lacks the way to it. */
public final class NewYearTab {
    private static final String MENU = "1589113048", TREE = "1759701471", SCREEN = "622415611", FLAGS = "1801511953", TEXTS = "255753289";
    private static final int COLOUR = 0x86B4F0;
    private static boolean broken;

    private NewYearTab() {}

    /** row = right part of the menu's top line. */
    public static void add(Object menu, Object row) {
        if (broken) return;
        try {
            ClassLoader loader = menu.getClass().getClassLoader();
            Class<?> flags = Class.forName(FLAGS, true, loader), tree = Class.forName(TREE, true, loader);
            Field running = flags.getField("return"); // event/new_year
            if (!running.getBoolean(method(flags, "char", flags).invoke(null))) return;
            Method open = method(tree, "abstract", void.class, Class.forName(SCREEN, true, loader));
            Class<?> type = Class.forName(MENU, true, loader), button = Class.forName("1224329780", true, loader), part = Class.forName("36549396", true, loader);
            String title = (String) method(Class.forName(TEXTS, true, loader), "else", String.class, String.class).invoke(null, "gui.pause.navigation.newyear");
            Object tab = method(type, "transient", button, String.class, boolean.class, int.class).invoke(menu, title, false, COLOUR);
            Consumer<Object> click = pressed -> {
                try { open.invoke(null, menu); } catch (ReflectiveOperationException failed) { report(failed); }
            };
            method(button, "package", button, Consumer.class).invoke(tab, click);
            for (Method m : row.getClass().getMethods())
                if (m.getName().equals("try") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == part) { m.invoke(row, tab); return; }
            throw new NoSuchMethodException("row");
        } catch (ReflectiveOperationException | RuntimeException failed) {
            broken = true; // the menu must open without the tab
            report(failed);
        }
    }

    /** Title and level icon are only in the folder of the new season; the other pictures stayed where this client looks. */
    public static Object picture(Object place, String path) {
        int at = path.indexOf("gui/newyear26/");
        if (at < 0 || !path.startsWith("iconLvl", at + 14) && !path.startsWith("logos/tree_", at + 14)) return place;
        try {
            return place.getClass().getConstructor(String.class, String.class).newInstance("stalker", path.replace("newyear26", "newyear27"));
        } catch (ReflectiveOperationException failed) {
            report(failed);
            return place;
        }
    }

    private static void report(Exception failed) {
        System.err.println("[New Year tab] " + (failed.getCause() == null ? failed : failed.getCause()));
    }

    /** Names are used more than once in the client, so the result type decides. */
    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... parameters) throws NoSuchMethodException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass())
            for (Method m : c.getDeclaredMethods())
                if (m.getName().equals(name) && m.getReturnType() == result && java.util.Arrays.equals(m.getParameterTypes(), parameters)) { m.setAccessible(true); return m; }
        throw new NoSuchMethodException(owner.getName() + "." + name);
    }
}
