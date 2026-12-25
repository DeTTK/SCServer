package szmods.api;

public interface HudRegistry {
    void register(String id, HudOverlay overlay);
    default void element(String id, String figmaNode, Anchor anchor, float x, float y, float width, float height) {
        throw new UnsupportedOperationException("HUD element bridge unavailable");
    }
    default void hide(String channel) { throw new UnsupportedOperationException("HUD visibility bridge unavailable"); }
    default void setVisible(String channel, boolean visible) { if(!visible) hide(channel); }
    /** Native HUD toast, shown for 10 s, at most 3 at a time. Can be called from any thread. */
    default void notify(String title, String message) { notify(title, message, null); }
    /** icon = notification icon id: generic, ejection, outpost, clock, mail, gift, quest_white, ... (null = generic). */
    default void notify(String title, String message, String icon) {
        throw new UnsupportedOperationException("HUD notification bridge unavailable");
    }
    enum Anchor { TOP_LEFT, TOP_CENTER, TOP_RIGHT, CENTER, BOTTOM_LEFT, BOTTOM_CENTER, BOTTOM_RIGHT }
    interface HudOverlay { void render(Object hud, int width, int height, float partialTick); }
}
