package szserver.net;

import java.io.*;
import java.util.*;

/**
 * Barter tree screen. Methods return a packet body.
 *
 *   S2C 1035 (955926903)   open the tree, no request needed          -> openTree
 *   RPC response (977073877) {i32 seq; i16 type; body}
 *            type 68 answers request 67 "barter tree"                -> treeReply
 *            type 86 answers request 48 "storage items / coupons"    -> storageReply, emptyStorageReply
 *   S2C 2056 (1222010749)  tracked recipes                           -> tasks
 *   S2C 2044 (19350850)    settlement progress screen                -> settlementScreen
 *   C2S  466 (1048773550)  request {i32 seq; i16 type; body}         -> readRpc
 *            type 67 {UTF treeId}; type 48 {i32 kind; i32 place}
 *   C2S 2001 (947027714)   "go to" button of a node                  -> readGo
 *   C2S 1325 (1463162056)  track / untrack button                    -> readTrack
 */
public final class BarterTreePackets {
    private BarterTreePackets() {}
    public static final String OPEN_CLASS = "955926903", RPC_REPLY_CLASS = "977073877", TASKS_CLASS = "1222010749", SETTLEMENT_CLASS = "19350850";
    public static final String RPC_REQUEST_CLASS = "1048773550", GO_CLASS = "947027714", TRACK_CLASS = "1463162056";
    public static final int OPEN_ID = 1035, TASKS_ID = 2056, SETTLEMENT_ID = 2044, RPC_REQUEST_ID = 466, GO_ID = 2001, TRACK_ID = 1325;
    public static final int RPC_TREE = 67, RPC_STORAGE = 48;          // request types
    public static final int REPLY_TREE = 68, REPLY_STORAGE = 86;      // response types, numbered separately
    public static final String DEFAULT_TREE = "default", ARCADES_TREE = "arcades";

    // text component
    /** Literal or language key; null = absent (byte -1). */
    public record Text(String value, boolean key) {
        public static Text literal(String s) { return new Text(s, false); }
        public static Text key(String k) { return new Text(k, true); }
    }
    /** i8 type (-1 null, 0 text, 1 key); i8 colour (-1 none); UTF; a key adds i32 argCount, i32 indexedArgCount. */
    public static void text(DataOutputStream o, Text t) throws IOException {
        if (t == null) { o.writeByte(-1); return; }
        o.writeByte(t.key() ? 1 : 0); o.writeByte(-1); o.writeUTF(t.value());
        if (t.key()) { o.writeInt(0); o.writeInt(0); }
    }

    // settlements
    /**
     * Settlement record. The tree reads only id, name, level and access, the rest is for screen 2044.
     * level is 0-based; a node is enabled when level >= barterTreeLevel - 1. access = false disables all nodes of the settlement.
     */
    public record Settlement(String id, Text name, int level, boolean access, float[] position, float[] rotation, float[] translation,
                             int progress, List<Npc> npcs, List<LevelPerks> levels) {
        public static Settlement simple(String id, int level, boolean access) {
            return new Settlement(id, Text.key("settlement.id." + id + ".title"), level, access, new float[3], new float[2], new float[3], 0, List.of(), List.of());
        }
    }
    /** NPC on the settlement screen. traderId and barterButton enable its barter tree entry. */
    public record Npc(float x, float y, float z, String name, String role, String s3, boolean flag, int value, Text text, boolean barterButton, String traderId) {}
    /** One reputation level with its perks. */
    public record LevelPerks(Text title, Text desc, int level, List<Perk> perks) {}
    /** Config row, e.g. ["trader","settlement.id.general.perk.trader_stock","trader_stock"]. */
    public record Perk(Text text, String s1, String s2) {}

    static void settlement(DataOutputStream o, Settlement s) throws IOException {
        o.writeUTF(s.id());
        for (int i = 0; i < 3; i++) o.writeFloat(s.position()[i]);
        for (int i = 0; i < 2; i++) o.writeFloat(s.rotation()[i]);
        for (int i = 0; i < 3; i++) o.writeFloat(s.translation()[i]);
        text(o, s.name()); o.writeInt(s.level()); o.writeInt(s.progress());
        o.writeInt(s.npcs().size());
        for (Npc n : s.npcs()) {
            o.writeFloat(n.x()); o.writeFloat(n.y()); o.writeFloat(n.z()); o.writeUTF(n.name()); o.writeUTF(n.role()); o.writeUTF(n.s3());
            o.writeBoolean(n.flag()); o.writeInt(n.value()); text(o, n.text()); o.writeBoolean(n.barterButton()); o.writeUTF(n.traderId());
        }
        o.writeInt(s.levels().size());
        for (LevelPerks l : s.levels()) {
            text(o, l.title()); text(o, l.desc()); o.writeInt(l.level()); o.writeInt(l.perks().size());
            for (Perk p : l.perks()) { text(o, p.text()); o.writeUTF(p.s1()); o.writeUTF(p.s2()); }
        }
        o.writeBoolean(s.access());
    }

    // tree
    /** Stored stack or coupon. stack = ItemStack bytes without the presence flag. */
    public record StackEntry(byte[] stack, int a, int b) {}
    static void stacks(DataOutputStream o, List<StackEntry> l) throws IOException {
        o.writeInt(l.size());
        for (StackEntry e : l) { o.writeBoolean(e.stack() != null); if (e.stack() != null) o.write(e.stack()); o.writeInt(e.a()); o.writeInt(e.b()); }
    }
    /** Settlements, visible trader ids, coupons. The rest of the screen comes from the client's configs. */
    static void treeBody(DataOutputStream o, Collection<Settlement> settlements, Collection<String> traders, List<StackEntry> coupons) throws IOException {
        o.writeInt(settlements.size()); for (Settlement s : settlements) { o.writeUTF(s.id()); settlement(o, s); }
        o.writeInt(traders.size()); for (String t : traders) o.writeUTF(t);
        stacks(o, coupons);
    }
    /** 1035. forcedTrader (nullable) replaces the trader with the same barterTreeOrder. */
    public static byte[] openTree(String treeId, Collection<Settlement> settlements, Collection<String> traders, String forcedTrader) throws IOException {
        return bytes(o -> { o.writeUTF(treeId); treeBody(o, settlements, traders, List.of()); nullable(o, forcedTrader); });
    }
    /** Reply to request 67; seq from the request. */
    public static byte[] treeReply(int seq, Collection<Settlement> settlements, Collection<String> traders) throws IOException {
        return bytes(o -> { o.writeInt(seq); o.writeShort(REPLY_TREE); treeBody(o, settlements, traders, List.of()); });
    }
    /** Reply to request 48 without items or coupons. */
    public static byte[] emptyStorageReply(int seq) throws IOException { return storageReply(seq, List.of()); }
    public static byte[] storageReply(int seq, List<StackEntry> items) throws IOException {
        return bytes(o -> { o.writeInt(seq); o.writeShort(REPLY_STORAGE); stacks(o, items); });
    }

    // tracked recipes
    /** Requirement of a task: stack (nullable), amount in the backpack, amount in the storage. */
    public record TaskItem(byte[] stack, int has, int stored) {}
    /** A node is shown as tracked when traderId and resultItem match. */
    public record Task(int extendsValue, int offerIndex, int resultItem, String traderId, Text title, Text desc, List<TaskItem> items, String currency, long cost) {}
    /** 2056: replaces the list of tracked recipes. Sent after C2S 1325 and C2S 314. */
    public static byte[] tasks(List<Task> tasks) throws IOException {
        return bytes(o -> {
            o.writeInt(tasks.size());
            for (Task t : tasks) {
                o.writeInt(t.extendsValue()); o.writeInt(t.offerIndex()); o.writeInt(t.resultItem()); o.writeUTF(t.traderId());
                text(o, t.title()); text(o, t.desc()); o.writeInt(t.items().size());
                for (TaskItem i : t.items()) { o.writeBoolean(i.stack() != null); if (i.stack() != null) o.write(i.stack()); o.writeInt(i.has()); o.writeInt(i.stored()); }
                o.writeUTF(t.currency()); o.writeLong(t.cost());
            }
        });
    }
    /** 2044. raw = optional blob, may be null. */
    public static byte[] settlementScreen(Settlement s, byte[] raw) throws IOException {
        return bytes(o -> { settlement(o, s); o.writeBoolean(raw == null); if (raw != null) { o.writeInt(raw.length); o.write(raw); } });
    }

    // C2S
    /** treeId is set for type 67, kind and place for type 48, otherwise null / -1. */
    public record Rpc(int seq, int type, String treeId, int kind, int place) {}
    public static Rpc readRpc(byte[] body) throws IOException {
        var in = in(body); int seq = in.readInt(), type = in.readUnsignedShort();
        if (type == RPC_TREE) return new Rpc(seq, type, in.readUTF(), -1, -1);
        if (type == RPC_STORAGE) return new Rpc(seq, type, null, in.readInt(), in.readInt());
        return new Rpc(seq, type, null, -1, -1);
    }
    /** 2001: answered with 1936 for traders[traderId].groups[group].entries[barterIndex], offer = variant. */
    public record Go(String traderId, String group, int barterIndex, int variant) {}
    public static Go readGo(byte[] body) throws IOException { var in = in(body); return new Go(in.readUTF(), in.readUTF(), in.readInt(), in.readInt()); }
    public record Track(String traderId, String group, boolean track, int barterIndex, int offer) {}
    public static Track readTrack(byte[] body) throws IOException { var in = in(body); return new Track(in.readUTF(), in.readUTF(), in.readBoolean(), in.readInt(), in.readInt()); }

    // config -> reply
    /** Fields of barters/<file>.json. id = JSON "id", not the file name. Defaults: treeId "default", priority -1, settlement "". */
    public record TreeTrader(String id, boolean useBarterTree, String treeId, int order, int priority, String settlement, boolean visible) {}
    /** Trader ids for the reply: useBarterTree, same treeId, visibility rules passed. The client picks the best priority per order. */
    public static Set<String> visibleTraders(Collection<TreeTrader> all, String treeId) {
        var out = new LinkedHashSet<String>(); for (TreeTrader t : all) if (t.useBarterTree() && t.visible() && t.treeId().equals(treeId)) out.add(t.id()); return out;
    }
    /** Settlements of those traders; level = 0-based reputation level per id, missing = 0. */
    public static List<Settlement> settlements(Collection<TreeTrader> all, Set<String> visible, Map<String, Integer> levels) {
        var out = new LinkedHashMap<String, Settlement>();
        for (TreeTrader t : all) if (visible.contains(t.id())) out.putIfAbsent(t.settlement(), Settlement.simple(t.settlement(), levels.getOrDefault(t.settlement(), 0), true));
        return List.copyOf(out.values());
    }

    interface Body { void write(DataOutputStream o) throws IOException; }
    static byte[] bytes(Body b) throws IOException { var a = new ByteArrayOutputStream(); b.write(new DataOutputStream(a)); return a.toByteArray(); }
    static DataInputStream in(byte[] b) { return new DataInputStream(new ByteArrayInputStream(b)); }
    /** true = null, false = value follows. */
    static void nullable(DataOutputStream o, String s) throws IOException { o.writeBoolean(s == null); if (s != null) o.writeUTF(s); }
}
