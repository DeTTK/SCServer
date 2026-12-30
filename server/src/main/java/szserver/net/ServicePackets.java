package szserver.net;

import java.io.*;
import java.util.*;

/**
 * Mechanic (repair) and researcher (research, charging): kit bodies and the client's price formulas.
 * Bodies are the same in the Rust client, except the item stacks in the RPC lists.
 *
 *   S2C  224 (Rust  910)  mechanic window          -> openRepairman
 *   S2C  855 (Rust 1813)  researcher window        -> openResearch
 *   S2C  203 (Rust  102)  detector charger         -> openCharger
 *   S2C  118 (Rust  675)  researcher energy store  -> disintegration
 *   C2S  963 (Rust 2103)  repair                   C2S 1941 (Rust  547)  research
 *   C2S  185 (Rust 1600)  transform                C2S  879 (Rust  608)  charge an artefact
 *   C2S 1686 (Rust 1226)  charge a container       C2S  745 (Rust 1450)  detector charger, empty
 *   C2S  699 (Rust 1286)  disassemble              C2S  502 (Rust 1926)  bind
 *   RPC  466 (Rust  525)  restoreItem, upgradeItem, overload, restoreArtefact
 */
public final class ServicePackets {
    private ServicePackets() {}
    public static final String REPAIRMAN_CLASS = "1448523958", RESEARCH_CLASS = "683960805", CHARGER_CLASS = "1939267757", DISINTEGRATION_CLASS = "466546927";
    public static final int REPAIRMAN_ID = 224, RESEARCH_ID = 855, CHARGER_ID = 203, DISINTEGRATION_ID = 118;
    public static final int REPAIR_ID = 963, RESEARCH_ITEM_ID = 1941, MODIFY_ID = 185, CHARGE_ID = 879, CHARGE_CONTAINER_ID = 1686, RECHARGE_ID = 745, DISASSEMBLE_ID = 699, BIND_ID = 502;
    /** 41 = trade, 42 = barter, 43 = loot, 46 = letter, 47 = lot. */
    public static final int REPAIR_WINDOW = 45, RESEARCH_WINDOW = 44, CHARGER_WINDOW = 48;
    /** Item to repair. Aggregate 0 is the backpack in both windows. */
    public static final int REPAIR_WORN=2,REPAIR_SLOT = 1;
    /** Researcher aggregates. RESEARCH_IN components: 0 = grid 8 x 4, 1 = artefact, 2 = modifier. */
    public static final int RESEARCH_IN = 1, RESEARCH_OUT = 2, DISINTEGRATION = 3, CHARGE_SLOT = 4, RESEARCH_GRID = 8 * 4;
    /** RPC types {kit, Rust}. */
    public static final int[] RESTORE_ITEM = {12, 78}, UPGRADE_ITEM = {53, 62}, OVERLOAD = {72, 40}, RESTORE_ARTEFACT = {88, 88};
    public static final int[] RESTORE_ITEM_REPLY = {98, 36}, UPGRADE_ITEM_REPLY = {0, 4}, OVERLOAD_REPLY = {36, 92}, RESTORE_ARTEFACT_REPLY = {89, 97};
    /** Item tags: lost durability (double 0..1), lost maximum (float 0..1), researched stats (float -2..2). */
    public static final String LOST = "ndmg", MAX_LOST = "md_k", RESEARCHED = "stats_random", QUALITY = "qlt", POTENTIAL = "ptn", UPGRADE_LEVEL = "upgrade_level";

    // server -> client
    /** Ranks: PICKLOCK NEWBIE STALKER VETERAN MASTER LEGEND, null = no limit. Item id lists, null = none. */
    public record Repairman(String name, String weaponTier, String armourTier, String containerTier, float costFactor, float maxCostFactor, float disassembleFactor,
                            List<Integer> whitelist, List<Integer> blacklist, boolean available, float discountFactor) {
        public static Repairman simple(String name) { return simple(name, 1); }
        public static Repairman simple(String name, float discountFactor) { return limited(name, null, discountFactor); }
        public static Repairman limited(String name, String tier, float discountFactor) { return new Repairman(name, tier, tier, tier, 1, 1, 1, null, null, true, discountFactor); }
    }
    /** research = research tabs, transform = transformation slots, charge = charging and energy tabs. */
    public record Researcher(String id, boolean research, boolean transform, boolean charge, float researchFactor, float discountFactor, boolean available) {
        public static Researcher simple(String id) { return simple(id, 1); }
        public static Researcher simple(String id, float discountFactor) { return new Researcher(id, true, true, true, 1, discountFactor, true); }
    }
    /** One of the six cells that turn artefacts into energy. */
    public record Cell(int percent, boolean active) {}

    public static byte[] openRepairman(Repairman r, int window) {
        return body(o -> {
            o.writeUTF(r.name()); optional(o, r.weaponTier()); optional(o, r.armourTier()); optional(o, r.containerTier());
            o.writeFloat(r.costFactor()); o.writeFloat(r.maxCostFactor()); o.writeFloat(r.disassembleFactor());
            ids(o, r.whitelist()); ids(o, r.blacklist()); o.writeBoolean(r.available()); o.writeFloat(r.discountFactor()); o.writeInt(window);
        });
    }
    public static byte[] openResearch(Researcher r, int window) {
        return body(o -> {
            o.writeBoolean(false); o.writeUTF(r.id()); o.writeBoolean(r.research()); o.writeBoolean(r.transform()); o.writeBoolean(r.charge());
            o.writeFloat(r.researchFactor()); o.writeFloat(r.discountFactor()); o.writeBoolean(r.available()); o.writeInt(window);
        });
    }
    public static byte[] openCharger(int window) { return body(o -> o.writeInt(window)); }
    /** Send together with openResearch, same researcher id. At most 6 cells. */
    public static byte[] disintegration(String researcher, int capacity, int energy, float rate, List<Cell> cells) {
        if (cells.size() > 6) throw new IllegalArgumentException("disintegration_cells");
        return body(o -> {
            o.writeUTF(researcher); o.writeInt(capacity); o.writeInt(energy); o.writeFloat(rate);
            for (int i = 0; i < 6; i++) { Cell c = i < cells.size() ? cells.get(i) : new Cell(0, false); o.writeByte(Math.max(0, Math.min(100, c.percent()))); o.writeBoolean(c.active()); }
        });
    }
    /** RPC reply including its envelope. type = REPLY constant of the requesting client. */
    public static byte[] emptyReply(int seq, int type) { return body(o -> { o.writeInt(seq); o.writeShort(type); }); }
    /** cancelled = unlock the window without a result picture. */
    public static byte[] upgradeReply(int seq, int type, boolean success, boolean cancelled) {
        return body(o -> { o.writeInt(seq); o.writeShort(type); o.writeBoolean(success); o.writeBoolean(cancelled); });
    }

    // client -> server
    /** all = empty slot: repair worn armour, primary and secondary weapon. */
    public record Repair(String currency, boolean all, int window, int seq) {}
    public record Address(int aggregate, int component, int slot) {}

    public static Repair repair(byte[] b) throws IOException { return read(b, in -> new Repair(in.readUTF(), flag(in), in.readShort(), in.readShort())); }
    /** 1941 and 185: purchase token only. */
    public static String token(byte[] b) throws IOException { return read(b, in -> in.readUTF()); }
    /** 879: true = roubles, false = energy. */
    public static boolean chargeWithRoubles(byte[] b) throws IOException { return read(b, ServicePackets::flag); }
    /** 1686: equipped = empty slot, charge the worn container. */
    public record ChargeContainer(boolean roubles, boolean equipped) {}
    public static ChargeContainer chargeContainer(byte[] b) throws IOException { return read(b, in -> new ChargeContainer(flag(in), flag(in))); }
    public static int disassembleWindow(byte[] b) throws IOException { return read(b, in -> { int w = in.readShort(); in.readShort(); return w; }); }
    /** 502; first byte 1 = an address follows. */
    public static Address bind(byte[] b) throws IOException {
        return read(b, in -> flag(in) ? new Address(in.readUnsignedByte(), in.readUnsignedByte(), in.readUnsignedShort()) : null);
    }

    /** Numbers of the RPC requests; the item lists between them are skipped. */
    public record RestoreItem(int seq, int window, int items, int component, int count) {}
    public record UpgradeItem(int seq, int item, boolean animation, int window) {}
    public record Overload(int seq, int window, int items, int catalyst, String token) {}
    /** storage = page of the personal storage, -1 = the component lies in the backpack; slot = its cell there. */
    public record RestoreArtefact(int seq, int window, int items, float amount, int item, int storage, int slot, String token) {}

    public static int rpcType(byte[] b) { return b.length < 6 ? -1 : (b[4] & 255) << 8 | b[5] & 255; }
    public static RestoreItem restoreItem(byte[] b) throws IOException { need(b, 22); return new RestoreItem(i32(b, 0), i32(b, 6), i32(b, 10), i32(b, b.length - 8), i32(b, b.length - 4)); }
    public static UpgradeItem upgradeItem(byte[] b) throws IOException {
        need(b, 27); int flag = b[b.length - 5]; if ((flag & ~1) != 0) throw new IOException("service_flag");
        return new UpgradeItem(i32(b, 0), i32(b, 6), flag == 1, i32(b, b.length - 4));
    }
    /** Second item id of an upgrade request: {id, number of stacks} followed by a stack of the same id. 0 = none. The stacks themselves differ between the clients. */
    public static int secondItem(byte[] b, java.util.function.IntPredicate kind) throws IOException {
        for (int at = 14; at + 11 <= b.length; at++) {
            int id = i32(b, at), stacks = i32(b, at + 4);
            if (id > 0 && id < 65536 && stacks > 0 && stacks < 1024 && b[at + 8] == 1 && ((b[at + 9] & 255) << 8 | b[at + 10] & 255) == id && kind.test(id)) return id;
        }
        return 0;
    }
    public static Overload overload(byte[] b) throws IOException {
        int t = tail(b, 14 + 4); return new Overload(i32(b, 0), i32(b, 6), i32(b, 10), i32(b, t - 4), utf(b, t));
    }
    public static RestoreArtefact restoreArtefact(byte[] b) throws IOException {
        int t = tail(b, 14 + 16); return new RestoreArtefact(i32(b, 0), i32(b, 6), i32(b, 10), Float.intBitsToFloat(i32(b, t - 8)), i32(b, t - 4), i32(b, t - 12), i32(b, t - 16), utf(b, t));
    }
    /** Start of the trailing text: last position whose u16 length ends exactly at the body end and whose bytes are printable. */
    private static int tail(byte[] b, int from) throws IOException {
        for (int at = b.length - 2; at >= from; at--) if (((b[at] & 255) << 8 | b[at + 1] & 255) == b.length - at - 2) {
            boolean text = true; for (int i = at + 2; i < b.length && text; i++) text = b[i] >= 32 && b[i] < 127;
            if (text) return at;
        }
        throw new IOException("service_tail");
    }
    private static String utf(byte[] b, int at) throws IOException { return new DataInputStream(new ByteArrayInputStream(b, at, b.length - at)).readUTF(); }

    // prices, same float arithmetic as the client
    /** Index = upgrade level or potential 0..15 (stalker/upgrade.json, stalker/artefacts.json). */
    private static final float[] LEVEL_COST = {1, 1.01f, 1.04f, 1.08f, 1.11f, 1.15f, 1.2f, 1.25f, 1.29f, 1.32f, 1.35f, 1.38f, 1.41f, 1.44f, 1.47f, 1.5f};
    private static final float[] POTENTIAL_COST = {1, 1, 1.04f, 1.08f, 1.11f, 1.15f, 1.2f, 1.25f, 1.29f, 1.32f, 1.35f, 1.38f, 1.41f, 1.44f, 1.47f, 1.5f};
    /** Quality 0..6 = common uncommon special rare exclusive legendary unique. */
    private static final float[] QUALITY_COST = {1, 1.4f, 1.8f, 2.2f, 2.6f, 3, 4};
    static float qualityCost(int quality) { return at(QUALITY_COST, quality); }
    static float potentialCost(int potential) { return at(POTENTIAL_COST, potential); }
    /** Index = new potential 1..15. */
    private static final double[] OVERLOAD_CHANCE = {0, .5, .167, .1, .071, .056, .042, .033, .028, .024, .02, .017, .015, .014, .012, .011};
    private static final double[] OVERLOAD_BONUS = {0, .5, .0556, .02, .0102, .0062, .0042, .0033, .0028, .0024, .002, .0017, .0015, .0014, .0012, .0011};
    /** The mechanic refuses items below this maximum. */
    public static final float MIN_MAXIMUM = 0.15f;

    /** Durability points restored. lost = ndmg, maxLost = md_k. */
    public static int repairPoints(int durability, double lost, float maxLost) {
        return Math.max(0, (int) (lost * durability) - (int) ((float) durability * maxLost));
    }
    /** Roubles for one item. repairCost = config "repair_cost"; level = upgrade_level tag; factors from Repairman. */
    public static long repairPrice(int durability, double lost, float maxLost, float repairCost, int level, float costFactor, float discountFactor) {
        float p = repairCost * repairPoints(durability, lost, maxLost) * at(LEVEL_COST, level);
        long price = (long) p;
        if (costFactor != 1) price = Math.round((double) ((float) price * costFactor));
        if (discountFactor != 1) price = (long) ((float) price * discountFactor);
        return price;
    }
    /** ndmg after a repair or charge; the lost maximum stays lost. */
    public static double restored(float maxLost) { return Math.max(0, Math.min(1, maxLost)); }
    /** md_k after restoring the maximum; amount = share per component, e.g. 0.05. */
    public static float restoreMaximum(float maxLost, float amount, int count) { return Math.max(0, Math.min(1, maxLost - amount * count)); }

    public static int researchPrice(int researchCost, int quality, float researchFactor, float discountFactor) {
        return (int) (researchCost * discountFactor * researchFactor * at(QUALITY_COST, quality));
    }
    /** Roubles to charge one artefact, discount included. charge = config "charge_money". */
    public static long chargePrice(int charge, double lost, float maxLost, int quality, int potential, float discountFactor) {
        float open = (float) Math.max(0, Math.min(1, lost) - maxLost);
        return (long) (Math.ceil(charge * discountFactor * open * (1 - maxLost) * at(QUALITY_COST, quality)) * at(POTENTIAL_COST, potential));
    }
    /** Energy price, no discount. charge = config "charge_energy". */
    public static int chargeEnergy(int charge, double lost, float maxLost, int quality, int potential) { return (int) chargePrice(charge, lost, maxLost, quality, potential, 1); }
    /** Energy for one overload attempt. */
    public static int overloadEnergy(int charge, float maxLost, int quality, int potential, boolean catalyst) {
        return (int) (Math.ceil(charge * (1 - (catalyst ? 0 : maxLost)) * at(QUALITY_COST, quality)) * at(POTENTIAL_COST, potential));
    }
    /** Chance to raise the potential by one; bonus = tag upgrade_bonus. */
    public static double overloadChance(int potential, float bonus, float maxLost, boolean catalyst) {
        if (potential < 0 || potential >= 15) return 0;
        double c = (OVERLOAD_CHANCE[potential + 1] + bonus) * (catalyst ? 2 : 1 - maxLost); return Math.max(0, Math.min(1, c));
    }
    /** Added to upgrade_bonus after a failed attempt. */
    public static double overloadBonus(int potential) { return potential < 0 || potential >= 15 ? 0 : OVERLOAD_BONUS[potential + 1]; }
    /** Share of the maximum charge restored by a proto-artefact (16719). */
    public static double restoreArtefactShare(int protoQuality, int quality) { return Math.max(0, Math.min(1, .2 / Math.pow(.5, protoQuality - quality))); }
    /** Shown quality in percent from the tags qlt (0..6) and stats_random (-2..2). */
    public static double qualityPercent(int quality, float random) {
        int q = Math.max(0, Math.min(6, quality)); double low = q == 0 ? 85 : 85 + 15 * q, high = 85 + 15 * (q + 1);
        return low + Math.max(0, Math.min(1, random / 4 + .5)) * (high - low);
    }

    // wear
    /** Hit kinds for {@link #armourWear}, client default factors. */
    public enum Hit {
        BULLET(1), TEAR(1), EXPLOSION(1.25f), BURN(.25f), CHEMICAL_BURN(.25f), ELECTROSHOCK(.1f), OTHER(1);
        public final float factor; Hit(float f) { factor = f; }
    }
    /** ndmg of armour or a container after a hit. damage in health points. */
    public static double armourWear(int durability, double lost, float maxLost, Hit hit, float damage) {
        if (!Float.isFinite(damage) || damage <= 0) return lost; return wear(durability, lost, maxLost, Math.min(damage, 100) / 5 * hit.factor);
    }
    /** ndmg after losing points. The configs have no value for weapons; one point per shot is assumed. */
    public static double wear(int durability, double lost, float maxLost, double points) {
        return durability <= 0 ? lost : Math.max(maxLost, Math.min(1, lost + points / durability));
    }
    /** Efficiency of a worn item: full above 25 % durability, then down to half, 0 when broken. */
    public static double efficiency(double lost) { return lost >= 1 ? 0 : lost < .75 ? 1 : 1 - (lost - .75) / .25 * .5; }
    /** Tag objects as read by NativeTypedNbt.encode. */
    public static String lostTag(double lost) { return "{\"" + LOST + "\":{\"type\":\"double\",\"value\":" + lost + "}}"; }
    public static String researchedTag(float random) { return "{\"" + RESEARCHED + "\":{\"type\":\"float\",\"value\":" + Math.max(-2, Math.min(2, random)) + "}}"; }

    private interface Writer { void write(DataOutputStream o) throws IOException; }
    private interface Reader<T> { T read(DataInputStream in) throws IOException; }
    private static byte[] body(Writer w) {
        var b = new ByteArrayOutputStream(); try { w.write(new DataOutputStream(b)); } catch (IOException e) { throw new UncheckedIOException(e); } return b.toByteArray();
    }
    private static <T> T read(byte[] b, Reader<T> r) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(b)); T v = r.read(in); if (in.available() != 0) throw new IOException("service_layout"); return v;
    }
    private static boolean flag(DataInputStream in) throws IOException { int v = in.readUnsignedByte(); if (v > 1) throw new IOException("service_flag"); return v == 1; }
    private static void optional(DataOutputStream o, String s) throws IOException { o.writeBoolean(s == null); if (s != null) o.writeUTF(s); }
    private static void ids(DataOutputStream o, List<Integer> l) throws IOException { o.writeBoolean(l == null); if (l != null) { o.writeInt(l.size()); for (int i : l) o.writeInt(i); } }
    private static void need(byte[] b, int n) throws IOException { if (b.length < n) throw new IOException("service_short"); }
    private static int i32(byte[] b, int at) throws IOException { if (at < 0 || at + 4 > b.length) throw new IOException("service_short"); return (b[at] & 255) << 24 | (b[at + 1] & 255) << 16 | (b[at + 2] & 255) << 8 | b[at + 3] & 255; }
    private static float at(float[] table, int i) { return table[Math.max(0, Math.min(table.length - 1, i))]; }

    // self-check
    private static void check(String what, Object got, Object want) { if (!Objects.equals(got, want)) throw new AssertionError(what + ": " + got + " instead of " + want); System.out.println("ok " + what + " = " + got); }
    public static void main(String[] args) throws IOException {
        check("repairman length", openRepairman(Repairman.simple("m"), REPAIR_WINDOW).length, 3 + 3 + 12 + 2 + 1 + 4 + 4);
        check("research length", openResearch(Researcher.simple("r"), RESEARCH_WINDOW).length, 1 + 3 + 3 + 8 + 1 + 4);
        check("disintegration length", disintegration("r", 0, 0, 0, List.of()).length, 3 + 12 + 12);
        check("repair", repair(body(o -> { o.writeUTF("money"); o.writeBoolean(true); o.writeShort(43); o.writeShort(-1); })), new Repair("money", true, 43, -1));
        check("container", chargeContainer(new byte[]{1, 0}), new ChargeContainer(true, false));
        check("bind", bind(new byte[]{1, 1, 0, 0, 0x25}), new Address(1, 0, 37)); check("bind none", bind(new byte[]{0}), null);
        byte[] list = {1, 2, 3, 0, 0, 0, 9, 0, 0, 0, 2};
        check("restore item", restoreItem(body(o -> { o.writeInt(9); o.writeShort(12); o.writeInt(43); o.writeInt(1); o.write(list); o.writeInt(16582); o.writeInt(3); })), new RestoreItem(9, 43, 1, 16582, 3));
        check("upgrade", upgradeItem(body(o -> { o.writeInt(9); o.writeShort(53); o.writeInt(20000); o.writeInt(1); o.write(list); o.writeInt(16506); o.writeInt(0); o.writeBoolean(true); o.writeInt(43); })), new UpgradeItem(9, 20000, true, 43));
        check("overload", overload(body(o -> { o.writeInt(9); o.writeShort(72); o.writeInt(44); o.writeInt(1); o.write(list); o.writeInt(-1); o.writeUTF("local-token"); })), new Overload(9, 44, 1, -1, "local-token"));
        check("restore artefact", restoreArtefact(body(o -> { o.writeInt(9); o.writeShort(88); o.writeInt(44); o.writeInt(1); o.write(list); o.writeFloat(.2f); o.writeInt(16719); o.writeUTF("t"); })), new RestoreArtefact(9, 44, 1, .2f, 16719, 2, 9, "t"));
        check("restore artefact from the backpack", restoreArtefact(body(o -> { o.writeInt(9); o.writeShort(88); o.writeInt(44); o.writeInt(1); o.write(new byte[]{1, 2, 3, 0, 0, 0, 9, -1, -1, -1, -1}); o.writeFloat(.2f); o.writeInt(16719); o.writeUTF("t"); })), new RestoreArtefact(9, 44, 1, .2f, 16719, -1, 9, "t"));
        check("kedr broken", repairPrice(4500, 1, 0, .1f, 0, 1, 1), 450L);
        check("kedr half", repairPrice(4500, .5, 0, .1f, 0, 1, 1), 225L);
        check("kedr half, maximum 80 %", repairPrice(4500, .5, .2f, .1f, 0, 1, 1), 135L);
        check("kedr repaired", repairPrice(4500, restored(.2f), .2f, .1f, 0, 1, 1), 0L);
        check("armour broken", repairPrice(2790, 1, 0, 14.9f, 0, 1, 1), 41571L);
        check("kedr +15", repairPrice(4500, 1, 0, .1f, 15, 1, 1), 675L);
        check("research rare", researchPrice(10200, 3, 1, 1), 22440);
        check("charge half", chargePrice(17750, .5, 0, 0, 0, 1), 8875L);
        check("charge full energy", chargeEnergy(3550, 1, 0, 0, 0), 3550);
        check("charge nothing", chargePrice(17750, .2, .2f, 0, 0, 1), 0L);
        check("overload chance +1", overloadChance(0, 0, 0, false), .5);
        check("armour bullet 50", armourWear(1000, 0, 0, Hit.BULLET, 50), .01);
        check("wear never below md_k", wear(1000, 0, .3f, 0), (double) .3f);
        check("efficiency", efficiency(.875), .75);
        check("quality common middle", qualityPercent(0, 0), 92.5);
    }
}
