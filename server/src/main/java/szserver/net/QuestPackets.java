package szserver.net;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/**
 * PDA quest packets (kit bodies).
 *
 *   S2C 1491  activeQuestStatus   HUD quest panel and PDA entry
 *   S2C 1121  questLog            PDA journal, applied only while its tab is open
 *   S2C 1969  waypointsSync       quest markers, replaces all
 *   S2C 1146  waypointsVisible    marker ids shown in the world
 *   S2C 1459  dialogQuestTaken    "quest taken" label in the open dialog
 *   S2C 1619  questToast          notification kind "quests"
 *   attribute 156 "activequest"   i32, default -1
 *   C2S 1299  {i32 questId}       track quest, -1 = none
 *   C2S 1157  {i8 tab}            journal request, 0 active, 1 done
 *   C2S 107   {i32 questId}       admin: complete
 *   C2S 553   {i32 questId}       admin: fail
 *   C2S 314   {}                  barter tab opened
 */
public final class QuestPackets {
    // S2C classes and C2S ids
    public static final String STATUS_CLASS = "447872792", LOG_CLASS = "397077885", WAYPOINTS_CLASS = "665495073",
            VISIBILITY_CLASS = "842052961", TAKEN_CLASS = "1763000960", TOAST_CLASS = "56596781";
    public static final String TRACK_CLASS = "404409000", JOURNAL_CLASS = "463407701", COMPLETE_CLASS = "1774802166", FAIL_CLASS = "14131912";
    public static final int TRACK_ID = 1299, JOURNAL_ID = 1157, COMPLETE_ID = 107, FAIL_ID = 553;
    // quest type
    public static final int COMMON = 0, PRIMARY = 1, DAILY = 2;
    // goal mode
    public static final int ALL_GOALS = 0, ANY_GOAL = 1, EXPRESSION = 2;
    // goal type
    public static final int GOAL_ITEM = 0, GOAL_DIALOG = 1, GOAL_KILL = 2, GOAL_LOCATION = 3, GOAL_WAIT = 5, GOAL_CUSTOM = 6;
    public static final int ATTR_ACTIVE_QUEST = 156;

    // goals and status NBT
    /** One goal line. LINE = {CustomLine:1b, Line:str}; TEXTS = {Type:int, StatusList:[TC...]};
     * ITEM = {Type:0, Items:[{Item:TC, Has:int, Required:int}]}; LOCATION = {Type:3, Locs:[{Loc:str, Found:byte}]} */
    public record Goal(Map<String, Object> nbt) {
        /** Free text, shown as is. */
        public static Goal line(String text) { var m = new LinkedHashMap<String, Object>(); m.put("CustomLine", (byte) 1); m.put("Line", text); return new Goal(m); }
        /** Default renderer: one text component per line. */
        public static Goal texts(int type, String... lines) {
            var m = new LinkedHashMap<String, Object>(); m.put("Type", type);
            List<Map<String, Object>> l = new ArrayList<>(); for (String s : lines) l.add(textNbt(s)); m.put("StatusList", l); return new Goal(m);
        }
        /** "<item text> (has/required)", marked done when has >= required. */
        public static Goal items(String itemText, int has, int required) {
            var e = new LinkedHashMap<String, Object>(); e.put("Item", textNbt(itemText)); e.put("Has", has); e.put("Required", required);
            var m = new LinkedHashMap<String, Object>(); m.put("Type", GOAL_ITEM); m.put("Items", List.of(e)); return new Goal(m);
        }
        public static Goal location(String loc, boolean found) {
            var e = new LinkedHashMap<String, Object>(); e.put("Loc", loc); e.put("Found", (byte) (found ? 1 : 0));
            var m = new LinkedHashMap<String, Object>(); m.put("Type", GOAL_LOCATION); m.put("Locs", List.of(e)); return new Goal(m);
        }
    }
    /** Text component {type:0b, text}. */
    public static Map<String, Object> textNbt(String text) { var m = new LinkedHashMap<String, Object>(); m.put("type", (byte) 0); m.put("text", text); return m; }

    /**
     * Status record of 1491 and 1121.
     * @param customLine if set, the only line shown; goals are ignored
     * @param startMs    with limitMs > 0: shows the time left, red below limit / 5
     */
    public record Status(int questId, String title, int type, int mode, List<Goal> goals, String customLine, long startMs, long limitMs) {
        public static Status of(int questId, String title, int type, Goal... goals) { return new Status(questId, title, type, ALL_GOALS, List.of(goals), null, 0, 0); }
    }
    static Map<String, Object> statusNbt(Status s) {
        var m = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> g = new ArrayList<>(); for (Goal x : s.goals()) g.add(x.nbt());
        m.put("GoalsStatus", g);
        if (s.customLine() != null) m.put("CustomStatusLine", textNbt(s.customLine()));
        if (s.startMs() > 0 && s.limitMs() > 0) { m.put("QuestStartTime", s.startMs()); m.put("QuestTimeLimit", s.limitMs()); }
        return m;
    }
    static void status(DataOutputStream o, Status s) throws IOException {
        o.writeInt(s.questId()); o.writeUTF(s.title()); o.writeByte(s.type());
        nbtRoot(o, statusNbt(s));
        o.writeBoolean(s.customLine() != null); o.writeByte(s.mode());
    }

    /** 1491: the HUD shows it only when questId equals attribute 156. */
    public static byte[] activeQuestStatus(Status s) { return bytes(o -> status(o, s)); }

    // reward
    /** Text-only reward. */
    public static void rewardText(DataOutputStream o, String text) throws IOException {
        o.writeBoolean(false);           // no item list
        o.writeInt(0); o.writeInt(0); o.writeInt(0); // packed items, names, tags
        o.writeUTF(text == null ? "" : text);
    }

    // 1121 journal
    public record Entry(Status status, String description, String reward) {}
    /** groups: journal heading -> quest ids; names: display names per heading, may be empty. */
    public static byte[] questLog(Map<String, List<Integer>> groups, Map<String, List<Integer>> names, List<Entry> entries, boolean flag) {
        return bytes(o -> {
            o.writeInt(groups.size());
            for (var e : groups.entrySet()) { o.writeUTF(e.getKey()); o.writeInt(e.getValue().size()); for (int id : e.getValue()) o.writeInt(id); }
            o.writeInt(names.size());
            for (var e : names.entrySet()) { o.writeUTF(e.getKey()); o.writeInt(e.getValue().size()); for (int id : e.getValue()) o.writeInt(id); }
            o.writeInt(entries.size());
            for (Entry e : entries) {
                o.writeInt(e.status().questId()); o.writeBoolean(true);   // record present
                status(o, e.status()); o.writeUTF(e.description() == null ? "" : e.description());
                o.writeBoolean(e.reward() != null); if (e.reward() != null) rewardText(o, e.reward());
            }
            o.writeBoolean(flag);
        });
    }

    // 1969 / 1146 markers
    /**
     * (questId, goal, index) identify a marker; markerId is used by 1146.
     * @param showOnMap   must be true to show anything
     * @param complete    "return" icon instead of the location icon
     * @param hudWaypoint draw in the world while the player is outside radius
     * @param hidden      hides the map icon
     */
    public record Marker(int markerId, int type, String description, String label, float x, float y, float z, float radius,
                         boolean hidden, boolean hudWaypoint, boolean complete, boolean showOnMap, int questId, int goal, int index) {}
    static void marker(DataOutputStream o, Marker m) throws IOException {
        o.writeInt(m.markerId()); o.writeInt(m.type()); o.writeUTF(m.description());
        tcWire(o, m.label());
        o.writeFloat(m.x()); o.writeFloat(m.y()); o.writeFloat(m.z()); o.writeFloat(m.radius());
        o.writeBoolean(m.hidden()); o.writeBoolean(m.hudWaypoint()); o.writeBoolean(m.complete()); o.writeBoolean(m.showOnMap());
        o.writeInt(m.questId()); o.writeInt(m.goal()); o.writeInt(m.index());
    }
    /** 1969: replaces all markers; an empty map clears them. */
    public static byte[] waypointsSync(Map<Integer, List<Marker>> byQuest) {
        return bytes(o -> {
            o.writeInt(byQuest.size());
            for (var e : byQuest.entrySet()) { o.writeInt(e.getKey()); o.writeInt(e.getValue().size()); for (Marker m : e.getValue()) marker(o, m); }
        });
    }
    /** 1146: listed markers are shown in the world, all others are not. */
    public static byte[] waypointsVisibility(Collection<Integer> markerIds) {
        return bytes(o -> { o.writeInt(markerIds.size()); for (int id : markerIds) o.writeInt(id); });
    }

    // 1459
    /** reward null = no reward line. */
    public static byte[] dialogQuestTaken(String questName, String reward) {
        return bytes(o -> { o.writeUTF(questName); o.writeBoolean(reward == null); if (reward != null) rewardText(o, reward); }); // true = null
    }

    // 1619, kind "quests"
    /** type: "new", "quest_finished", "quest_failed" or "mail_reward". */
    public static byte[] questToast(String type, String questTitle, int questType, int questId, long now) {
        var m = new LinkedHashMap<String, Object>();
        m.put("type", type); m.put("QuestTitle", questTitle); m.put("quest_type", questType); m.put("QuestId", questId);
        return toast(m, now);
    }
    /** Type "custom": free title and message. */
    public static byte[] questToastCustom(String title, String message, int questType, long now) {
        var m = new LinkedHashMap<String, Object>();
        m.put("type", "custom"); m.put("title", title); m.put("msg", textNbt(message)); m.put("quest_type", questType);
        return toast(m, now);
    }
    static byte[] toast(Map<String, Object> nbt, long now) {
        return bytes(o -> { o.writeInt(0); o.writeUTF("quests"); o.writeLong(now); o.writeLong(now + 60_000); nbtRoot(o, nbt); });
    }
    public static byte[] toastNbt(Map<String, Object> nbt) { return bytes(o -> nbtRoot(o, nbt)); }

    // attribute 156
    public static byte[] activeQuestValue(int questId) { return bytes(o -> o.writeInt(questId)); }

    // C2S
    public static int readTrack(byte[] b) throws IOException { return readInt(b); }          // 1299
    public static int readForceComplete(byte[] b) throws IOException { return readInt(b); }  // 107
    public static int readForceFail(byte[] b) throws IOException { return readInt(b); }      // 553
    public static int readJournalRequest(byte[] b) throws IOException {                     // 1157
        var in = new DataInputStream(new ByteArrayInputStream(b)); int t = in.readByte(); if (in.available() != 0) throw new IOException("trailing"); return t;
    }
    static int readInt(byte[] b) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(b)); int v = in.readInt(); if (in.available() != 0) throw new IOException("trailing"); return v;
    }

    // text component: i8 type, i8 colour (-1 = none), body
    static void tcWire(DataOutputStream o, String text) throws IOException { o.writeByte(0); o.writeByte(-1); o.writeUTF(text); }

    // NBT: named root compound, uncompressed
    private static final int TAG_END = 0, TAG_BYTE = 1, TAG_INT = 3, TAG_LONG = 4, TAG_STRING = 8, TAG_LIST = 9, TAG_COMPOUND = 10;
    static void nbtRoot(DataOutputStream o, Map<String, Object> root) throws IOException { o.writeByte(TAG_COMPOUND); o.writeUTF(""); compound(o, root); }
    /** Keys in java.util.HashMap order, as the client writes them. */
    @SuppressWarnings("unchecked")
    static void compound(DataOutputStream o, Map<String, Object> tags) throws IOException {
        Map<String, Object> order = new HashMap<>(0);
        for (var e : tags.entrySet()) order.put(e.getKey(), e.getValue());
        for (var e : order.entrySet()) {
            Object v = e.getValue(); String k = e.getKey();
            if (v instanceof Integer i) { o.writeByte(TAG_INT); o.writeUTF(k); o.writeInt(i); }
            else if (v instanceof Byte b) { o.writeByte(TAG_BYTE); o.writeUTF(k); o.writeByte(b); }
            else if (v instanceof Long l) { o.writeByte(TAG_LONG); o.writeUTF(k); o.writeLong(l); }
            else if (v instanceof String s) { o.writeByte(TAG_STRING); o.writeUTF(k); o.writeUTF(s); }
            else if (v instanceof Map<?, ?> m) { o.writeByte(TAG_COMPOUND); o.writeUTF(k); compound(o, (Map<String, Object>) m); }
            else if (v instanceof List<?> l) {
                o.writeByte(TAG_LIST); o.writeUTF(k); o.writeByte(l.isEmpty() ? TAG_END : TAG_COMPOUND); o.writeInt(l.size());
                for (Object x : l) compound(o, (Map<String, Object>) x);
            } else throw new IllegalArgumentException("nbt value " + v);
        }
        o.writeByte(TAG_END);
    }

    interface W { void write(DataOutputStream o) throws IOException; }
    static byte[] bytes(W w) {
        try { var b = new ByteArrayOutputStream(); var o = new DataOutputStream(b); w.write(o); o.flush(); return b.toByteArray(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    static String hex(byte[] b) { var s = new StringBuilder(); for (byte x : b) s.append(String.format("%02X", x & 255)); return s.toString(); }
    private QuestPackets() {}
}
