package gamecompat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.List;

/** Read the replicated personal inventory with the stock stack and equipment weight factories. */
public final class InventoryWeightView {
    private static WeakReference<Object> owner = new WeakReference<>(null);
    private static long refreshed;
    private static float carried, limit;
    private static boolean valid, reported;

    private static final class Native {
        static final MethodHandle manager, inventory, stacks, sum, stats, bonus, base;
        static final Object maxWeightBonus;
        static {
            try {
                var lookup = MethodHandles.publicLookup();
                var state = Class.forName("1409908300");
                var controller = Class.forName("276406255");
                var personal = Class.forName("1526856946");
                var modifiers = Class.forName("964863275");
                var stat = Class.forName("1924679062");
                manager = lookup.findGetter(state, "default", controller);
                inventory = lookup.findGetter(controller, "short", personal);
                stacks = lookup.findVirtual(personal, "private", MethodType.methodType(List.class));
                sum = lookup.findStatic(Class.forName("249605442"), "final", MethodType.methodType(float.class, List.class));
                stats = lookup.findGetter(state, "float", modifiers);
                bonus = lookup.findVirtual(modifiers, "volatile", MethodType.methodType(float.class, stat));
                maxWeightBonus = stat.getField("MAX_WEIGHT_BONUS").get(null);
                base = lookup.findStaticGetter(Class.forName("1962705707"), "default", float.class);
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    private static boolean refresh(Object state) {
        if (!WorldMapView.localWorld() || state == null) return false;
        long now = System.nanoTime();
        if (state == owner.get() && now - refreshed < 100_000_000L) return valid;
        if (state != owner.get()) owner = new WeakReference<>(state);
        refreshed = now;
        valid = false;
        try {
            Object controller = Native.manager.invoke(state);
            if (controller == null) return false;
            Object inventory = Native.inventory.invoke(controller);
            Object stats = Native.stats.invoke(state);
            if (inventory == null || stats == null) return false;
            carried = (float) Native.sum.invoke((List<?>) Native.stacks.invoke(inventory));
            limit = (float) Native.base.invoke() + (float) Native.bonus.invoke(stats, Native.maxWeightBonus);
            valid = Float.isFinite(carried) && Float.isFinite(limit) && limit > 0;
        } catch (Throwable error) {
            if (error instanceof VirtualMachineError fatal) throw fatal;
            if (error instanceof ThreadDeath death) throw death;
            if (!reported) { reported = true; System.err.println("[inventory-weight] " + error); }
        }
        return valid;
    }

    public static float current(Object state, float original) { return refresh(state) ? carried : original; }
    public static float maximum(Object state, float original) { return refresh(state) ? limit : original; }
}
