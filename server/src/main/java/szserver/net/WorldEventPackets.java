package szserver.net;

import static szserver.net.CrucialWire.*;

import java.io.DataOutput;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import szserver.net.CrucialWire.Text;

/**
 * World events on the map, in the world and on the HUD. Server to client; Rust ids in brackets.
 *   124  PacketWorldEventMarker (315)              create or replace a marker, converted by CrucialRust
 *   664  PacketFCWorldEventRemoveMarker (1958)     remove one
 *   694  PacketFClearWorldEventMarkers (980)       remove all, sent on join and after a location change
 *   613  PacketFCWorldEventStatus (1928)           task block or event panel, converted by CrucialRust
 *   1763 PacketFCWorldEventStatusClear (2012)      remove the task block or panel
 *   226  PacketFCWorldEventScoreGained (174)       participation counter
 */
public final class WorldEventPackets {
    private WorldEventPackets() {}
    /** Kit types of the status object; Rust: 23, 84, 19. */
    static final int SIMPLE = 102, COMPOSITE = 45, EMPTY = 115;

    /**
     * icon: client name such as mutant, zombies, camp, clash, rescue, anomaly_node, airdrop, stash (texture waypoint_event_[name]).
     * Colours are 0xRRGGBB. areaRadius: circle on the map in blocks, 0 = none. worldDistance: range in blocks in which the icon
     * is drawn, 0 = MAP_DISTANCE. occupied: ring and "players take part" line. difficulty 0..4, -1 = no line.
     * rewards: item ids. reputationAt: base name or null.
     */
    public record Marker(UUID id, double x, double y, double z, String icon, int iconColour, int titleColour, double areaRadius, int areaColour,
            Text title, Text description, double worldDistance, boolean inWorld, boolean occupied, List<Integer> rewards, Text goal, int difficulty,
            Text reputationAt) {
        /** White icon without a circle, map only. */
        public static Marker map(UUID id, double x, double y, double z, String icon, String title, String goal, int difficulty, List<Integer> rewards) {
            return new Marker(id, x, y, z, icon, 0xFFFFFF, 0xFFFFFF, 0, 0xFFFFFF, Text.of(title), null, 0, false, false, rewards,
                    goal == null ? null : Text.of(goal), difficulty, null);
        }
    }

    /** Default range, about one map wide. */
    public static final float MAP_DISTANCE = 2500;
    public static byte[] marker(Marker m) { return Wire.dynamic("455095104", markerBody(m)); }
    static byte[] markerBody(Marker m) {
        return Wire.bytes(o -> {
            uuid(o, m.id()); vector(o, m.x(), m.y(), m.z());
            optional(o, m.icon() != null, () -> o.writeUTF(m.icon()));
            o.writeInt(m.iconColour()); o.writeInt(m.titleColour()); o.writeFloat(finite(m.areaRadius(), 0, 4096)); o.writeInt(m.areaColour());
            optionalText(o, m.title()); optionalText(o, m.description());
            o.writeFloat(finite(m.worldDistance(), 0, 100_000)); o.writeBoolean(m.inWorld());
            o.writeInt(-1);         // stage of the season's daily task, none; 0 to 2 add a line to the text
            o.writeInt(0);          // heat map intensity
            o.writeBoolean(false);  // primary objective: hides the "occupied" ring
            o.writeBoolean(false);  // disable flicker
            o.writeBoolean(m.occupied());
            o.writeInt(m.rewards().size()); for (int item : m.rewards()) o.writeInt(item);
            optionalText(o, m.goal());
            if (m.difficulty() < -1 || m.difficulty() > 4) throw new IllegalArgumentException("event_difficulty");
            o.writeInt(m.difficulty()); o.writeFloat(m.worldDistance() > 0 ? finite(m.worldDistance(), 0, 100_000) : MAP_DISTANCE); // 3D distance up to which the icon is shown
            optional(o, m.reputationAt() != null, () -> { o.writeBoolean(true); text(o, m.reputationAt()); o.writeByte(1); }); // {bool enabled; base name; optional text}
        });
    }
    /** PacketFCActorSpotted: red on the minimap and a marker above the enemy until then, also behind cover. */
    public static byte[] enemyMark(int entity,long untilMillis) {
        return Wire.dynamic("162178445", Wire.bytes(o -> { o.writeInt(entity); o.writeBoolean(false); o.writeLong(Math.floorDiv(untilMillis,1000L)); o.writeInt((int)Math.floorMod(untilMillis,1000L)*1_000_000); o.writeBoolean(false); }));
    }
    public static byte[] removeMarker(UUID id) { return Wire.dynamic("122778958", Wire.bytes(o -> uuid(o, id))); }
    public static byte[] clearMarkers() { return Wire.dynamic("1546428723", new byte[0]); }
    public static byte[] scoreGained(int points) { return Wire.dynamic("1191660415", Wire.bytes(o -> o.writeInt(points))); }

    /** Task block under the minimap. event = internal name, shown to creative players only. */
    public static byte[] task(UUID event, String name, Text title, List<Text> lines) {
        return status(event, name, SIMPLE, o -> { text(o, title); texts(o, lines); });
    }
    public static byte[] clearStatus() { return Wire.dynamic("1497051897", new byte[0]); }

    /** Kinds of icon rows and the counter. */
    public static final int GENERIC = 0, ENEMY = 1, ENEMY_BOSS = 2, FRIENDLY = 3, ENEMY_OBJECT = 4, RESCUE = 5;
    /** Row of icons, lit of total. */
    public record Icons(int kind, int lit, int total) {}
    /** goal 0 shows the plain number. */
    public record Counter(int kind, int progress, int goal) {}
    /** Name and health of an entity: destroy = red, else green. */
    public record Target(boolean destroy, UUID actor, int entity) {}

    /** Event panel under the compass; every part may be null. */
    public record Panel(Integer accent, Text title, Text line, Target target, Float progress, Long endsAt, Icons small, Icons big, Counter counter) {
        public static Panel boss(Text title, UUID actor, int entity) { return new Panel(0xC04040, title, null, new Target(true, actor, entity), null, null, null, null, null); }
        public static Panel wave(Text title, Text line, int killed, int total, Long endsAt) {
            return new Panel(null, title, line, null, null, endsAt, null, null, new Counter(ENEMY, killed, total));
        }
    }
    public static byte[] panel(UUID event, String name, Panel p) {
        return status(event, name, COMPOSITE, o -> {
            optional(o, p.accent() != null, () -> o.writeInt(p.accent()));
            optionalText(o, p.title()); optionalText(o, p.line());
            optional(o, p.target() != null, () -> {
                o.writeInt(p.target().destroy() ? 1 : 0);
                optional(o, p.target().actor() != null, () -> uuid(o, p.target().actor()));
                o.writeInt(p.target().entity());
            });
            optional(o, p.progress() != null, () -> o.writeFloat(finite(p.progress(), 0, 1)));
            optional(o, p.endsAt() != null, () -> instant(o, p.endsAt()));
            icons(o, p.small()); icons(o, p.big());
            optional(o, p.counter() != null, () -> {
                o.writeInt(range(p.counter().kind(), 6, "event_kind")); o.writeInt(p.counter().progress()); o.writeInt(p.counter().goal());
            });
        });
    }
    private static void icons(DataOutput o, Icons row) throws IOException {
        optional(o, row != null, () -> { o.writeInt(range(row.kind(), 6, "event_kind")); o.writeInt(row.lit()); o.writeInt(row.total()); });
    }
    private interface Part { void write(DataOutput o) throws IOException; }
    private static byte[] status(UUID event, String name, int type, Part part) {
        return Wire.dynamic("45808668", Wire.bytes(o -> { uuid(o, event); o.writeUTF(name); o.writeShort(type); part.write(o); }));
    }
}
