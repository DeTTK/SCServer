package sz.compat;

import com.google.gson.JsonElement;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** The native upgrade window asks for one result cue, including when its animation is skipped. */
public final class UpgradeAudio {
    public static String path(JsonElement config, String category, boolean success, boolean skipped) {
        if (config == null || !config.isJsonObject()) return null;
        JsonElement row = config.getAsJsonObject().get(category);
        if (row == null || !row.isJsonObject()) return null;
        String key = (success ? "upgrade_success" : "upgrade_fail") + (skipped ? "_animation_skipped" : "");
        JsonElement cue = row.getAsJsonObject().get(key);
        return cue != null && cue.isJsonPrimitive() && cue.getAsJsonPrimitive().isString()
                && !cue.getAsString().isBlank() ? cue.getAsString() : null;
    }

    // A null return means the result has already been played and the old cue must be suppressed.
    public static String result(Object stack, boolean success, boolean skipped, String legacy) {
        if (stack == null) return legacy;
        try {
            Class<?> itemType = Class.forName("1366800141");
            Object item = MethodHandles.publicLookup().findVirtual(Class.forName("211097523"), "interface",
                    MethodType.methodType(itemType)).invoke(stack);
            String category;
            if (Class.forName("1745367406").isInstance(item)) category = "weapon";
            else if (Class.forName("1598274006").isInstance(item)) category = "armor";
            else return legacy;
            var id = Class.forName("779455578");
            Object resource = id.getConstructor(String.class, String.class).newInstance("stalker", "upgrade_sounds");
            JsonElement config = (JsonElement) MethodHandles.publicLookup().findStatic(Class.forName("722574430"),
                    "abstract", MethodType.methodType(JsonElement.class, id)).invoke(resource);
            String cue = path(config, category, success, skipped);
            if (cue == null) return legacy;
            var audio = Class.forName("1831969298");
            Object engine = MethodHandles.publicLookup().findStatic(audio, "extends", MethodType.methodType(audio)).invoke();
            int handle = (int) MethodHandles.publicLookup().findVirtual(audio, "class",
                    MethodType.methodType(int.class, String.class, float.class, float.class)).invoke(engine, cue, 1f, 1f);
            return handle == -1 ? legacy : null;
        } catch (Throwable ex) {
            if (ex instanceof Error fatal) throw fatal;
            System.err.println("[upgrade-audio] " + ex);
            return legacy;
        }
    }
}
