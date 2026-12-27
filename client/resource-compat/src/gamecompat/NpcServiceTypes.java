package gamecompat;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Tolerant lookup for the client's NPC service enum, see NpcServiceTypeTransformer. */
public final class NpcServiceTypes {
    /** Newer service types -> closest known type. */
    private static final Map<String, String> FALLBACKS = Map.of("MODULES", "REPAIRMAN");
    private static final Set<String> reported = ConcurrentHashMap.newKeySet();

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object resolve(String name, Class<?> type) {
        Class<? extends Enum> service = (Class<? extends Enum>) type;
        try {
            return Enum.valueOf(service, name);
        } catch (IllegalArgumentException unknown) {
            String fallback = FALLBACKS.getOrDefault(name, "TRADER");
            if (reported.add(name)) System.err.println("[NPC service types] unknown '" + name + "' treated as " + fallback);
            return Enum.valueOf(service, fallback);
        }
    }

    private NpcServiceTypes() {}
}
