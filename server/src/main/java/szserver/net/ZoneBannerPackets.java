package szserver.net;

import static szserver.net.CrucialWire.*;

import java.util.List;
import szserver.net.CrucialWire.Text;

/**
 * Banners and overlays for bases and closed areas. Server to client, equal bodies in both clients; Rust ids in brackets.
 *   992  PacketFCampEnteringNotification (1941)         camp banner, weapon unloaded
 *   672  PacketFCSettlementEnteringNotification (1407)  base banner with reputation
 *   1169 PacketFCShowRelationsProgress (303)            reputation gained: bar in the middle of the screen
 *   1352 / 1680 PacketFCSettlementPlayerInfoSync (1651 / 1027)      base info in the PDA
 *   494 / 1348 PacketFC Show/HideProtectedAreaOverlay (1340 / 640)  closed area overlay
 *   1494 PacketScreenCenterMessage (1320)               line in the middle of the screen
 */
public final class ZoneBannerPackets {
    private ZoneBannerPackets() {}
    /** Owner ids that have a text in the client. */
    public static final List<String> OWNERS = List.of("all", "stalkers", "bandits", "loners", "duty", "freedom", "merc", "covenant");

    /** Shown for about 3 seconds. */
    public static byte[] camp(Text name, String owner) { return Wire.dynamic("77054780", Wire.bytes(o -> { text(o, name); o.writeUTF(owner(owner)); })); }
    /** Bar = (points - levelStart) / (levelEnd - levelStart); levelEnd -1 = highest level, full bar. */
    public static byte[] settlement(Text name, Text level, String owner, int levelStart, int points, int levelEnd) {
        return Wire.dynamic("1745439433", Wire.bytes(o -> { text(o, name); text(o, level); o.writeUTF(owner(owner)); o.writeInt(levelStart); o.writeInt(points); o.writeInt(levelEnd); }));
    }
    /** "Reputation points: +gained" with a bar from levelStart to levelEnd. On a new level nextLevel/nextStart describe it and levelEnd is its end, -1 = highest. */
    public static byte[] progress(Text name, int gained, int before, Text level, int levelStart, Text nextLevel, int nextStart, boolean levelUp, int levelEnd) {
        return Wire.dynamic("1511084560", Wire.bytes(o -> { text(o, name); o.writeInt(gained); o.writeInt(before); text(o, level); o.writeInt(levelStart); text(o, nextLevel); o.writeInt(nextStart); o.writeBoolean(levelUp); o.writeInt(levelEnd); }));
    }
    private static String owner(String id) { return OWNERS.contains(id) ? id : "all"; }

    /** state: 0 NOT_VISITED, 1 ALLIANCE_JOIN_REQUIRED, 2 AVAILABLE, 3 NOT_AVAILABLE. Both lists are text lines. */
    public record BaseInfo(String settlement, List<Text> first, List<Text> second, int state) {}
    public static byte[] bases(List<BaseInfo> all) { return Wire.dynamic("1844570615", Wire.bytes(o -> { o.writeInt(all.size()); for (BaseInfo b : all) base(o, b); })); }
    public static byte[] base(BaseInfo one) { return Wire.dynamic("1337293402", Wire.bytes(o -> base(o, one))); }
    private static void base(java.io.DataOutput o, BaseInfo b) throws java.io.IOException { o.writeUTF(b.settlement()); texts(o, b.first()); texts(o, b.second()); o.writeInt(range(b.state(), 4, "base_state")); }

    /** areaId: id in the client's stalker/protected_areas.json. */
    public static byte[] protectedArea(String areaId) { return Wire.dynamic("1911503616", Wire.bytes(o -> o.writeUTF(areaId))); }
    public static byte[] hideProtectedArea() { return Wire.dynamic("309453991", new byte[0]); }

    public static final int ALERT = 0, TIMER = 1, AUTOBALANCE = 2, RESTRICTED_ITEMS = 3;
    /** The same id replaces the running message. ticks (1/20 s) -1 = until clear. A lower priority cannot replace a higher one. */
    public static byte[] centre(String id, int type, Text message, int priority, int ticks) {
        return Wire.dynamic("414671441", Wire.bytes(o -> { o.writeUTF(id); o.writeInt(range(type, 4, "message_type")); text(o, message); o.writeInt(priority); o.writeInt(ticks); o.writeInt(0); o.writeBoolean(false); o.writeFloat(0.5f); }));
    }
}
