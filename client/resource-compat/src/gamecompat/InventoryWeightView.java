package gamecompat;

import java.lang.ref.WeakReference;

/** Keep the replicated capacity through local equipment-stat refreshes. */
public final class InventoryWeightView {
    private static WeakReference<Object> owner = new WeakReference<>(null);
    private static float limit;

    public static void received(Object state, float capacity) {
        if (WorldMapView.localWorld()) {
            if (owner.get() != state) owner = new WeakReference<>(state);
            limit = capacity;
        }
    }

    public static float maximum(Object state, float calculated) {
        return owner.get() == state && WorldMapView.localWorld() ? limit : calculated;
    }
}
