package sz.compat;

import com.google.gson.JsonElement;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** The native upgrade window asks for one result cue, including when its animation is skipped. */
public final class UpgradeAudio {
    public static String path(JsonElement config, String category, boolean success, boolean skipped) {
        return path(config, category, resultEvent(success, skipped));
    }

    private static String resultEvent(boolean success, boolean skipped) {
        return (success ? "upgrade_success" : "upgrade_fail") + (skipped ? "_animation_skipped" : "");
    }

    public static String path(JsonElement config, String category, String event) {
        if (config == null || !config.isJsonObject()) return null;
        JsonElement row = category == null ? config : config.getAsJsonObject().get(category);
        if (row == null || !row.isJsonObject()) return null;
        JsonElement cue = row.getAsJsonObject().get(event);
        return cue != null && cue.isJsonPrimitive() && cue.getAsJsonPrimitive().isString()
                && !cue.getAsString().isBlank() ? cue.getAsString() : null;
    }

    private static String configured(Object stack, String event) throws Throwable {
        String category = null;
        if (stack != null) {
            Class<?> itemType = Class.forName("1366800141");
            Object item = MethodHandles.publicLookup().findVirtual(Class.forName("211097523"), "interface",
                    MethodType.methodType(itemType)).invoke(stack);
            if (Class.forName("1745367406").isInstance(item)) category = "weapon";
            else if (Class.forName("1598274006").isInstance(item)) category = "armor";
            else return null;
        }
        var id = Class.forName("779455578");
        Object resource = id.getConstructor(String.class, String.class).newInstance("stalker", "upgrade_sounds");
        JsonElement config = (JsonElement) MethodHandles.publicLookup().findStatic(Class.forName("722574430"),
                "abstract", MethodType.methodType(JsonElement.class, id)).invoke(resource);
        return path(config, category, event);
    }

    public static String service(String legacy, Object stack, String event) {
        if (stack == null && event.equals("repair_process")) event = "repair_process_all_equipped";
        try {
            String cue = configured(stack, event);
            return cue == null ? legacy : cue;
        } catch (Throwable ex) {
            if (ex instanceof Error fatal) throw fatal;
            System.err.println("[service-audio] " + ex);
            return legacy;
        }
    }

    public static final class MaterialSlot {
        private final String event;
        private boolean initialized;
        private Object previous;

        public MaterialSlot(String event) {
            this.event = event;
        }

        public boolean placed(Object stack) throws Throwable {
            if (java.util.Objects.equals(previous, stack)) {
                initialized = true;
                return false;
            }
            boolean placed = initialized && stack != null;
            previous = stack == null ? null : StackCopy.COPY.invoke(stack);
            initialized = true;
            return placed;
        }

        public void update(Object stack) {
            try {
                if (placed(stack)) playGlobal(event);
            } catch (Throwable ex) {
                if (ex instanceof Error fatal) throw fatal;
                System.err.println("[service-audio] " + ex);
            }
        }

        private static final class StackCopy {
            static final java.lang.invoke.MethodHandle COPY;
            static {
                try {
                    var stack = Class.forName("211097523");
                    COPY = MethodHandles.publicLookup().findStatic(stack, "protected", MethodType.methodType(stack, stack));
                } catch (ReflectiveOperationException ex) {
                    throw new ExceptionInInitializerError(ex);
                }
            }
        }
    }

    private static void playGlobal(String event) throws Throwable {
        String cue = configured(null, event);
        if (cue != null) play(cue);
    }

    public static final class SupportSlot {
        private boolean initialized;
        private int previousId;

        public boolean placed(int currentId) {
            boolean changed = initialized && currentId != -1 && previousId != currentId;
            previousId = currentId;
            initialized = true;
            return changed;
        }

        public void update(int currentId) {
            if (!placed(currentId)) return;
            try {
                playGlobal("support_item_placed");
            } catch (Throwable ex) {
                if (ex instanceof Error fatal) throw fatal;
                System.err.println("[service-audio] " + ex);
            }
        }
    }

    private static int play(String cue) throws Throwable {
        var audio = Class.forName("1831969298");
        Object engine = MethodHandles.publicLookup().findStatic(audio, "extends", MethodType.methodType(audio)).invoke();
        return (int) MethodHandles.publicLookup().findVirtual(audio, "class",
                MethodType.methodType(int.class, String.class, float.class, float.class)).invoke(engine, cue, 1f, 1f);
    }

    // A null return means the result has already been played and the old cue must be suppressed.
    public static String result(Object stack, boolean success, boolean skipped, String legacy) {
        if (stack == null) return legacy;
        try {
            String cue = configured(stack, resultEvent(success, skipped));
            if (cue == null) return legacy;
            return play(cue) == -1 ? legacy : null;
        } catch (Throwable ex) {
            if (ex instanceof Error fatal) throw fatal;
            System.err.println("[upgrade-audio] " + ex);
            return legacy;
        }
    }
}
