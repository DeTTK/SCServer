package sz.compat;

public final class TracerVisibility {
    private TracerVisibility() {}

    public static boolean visible(int mode, Object shooter, Object localPlayer) {
        return mode != 2 && (mode != 1 || localPlayer != null && shooter == localPlayer);
    }
}
