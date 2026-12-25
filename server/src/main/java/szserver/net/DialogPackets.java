package szserver.net;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/**
 * NPC dialog packets.
 *
 *   S2C 1434 (125334344)   open or update the dialog -> {@link #open}
 *   S2C  177 (1936652290)  close it, empty           -> {@link #close}
 *   C2S  128 (483699689)   option clicked            -> {@link #readOptionClick}
 *   C2S  967 (802387123)   step done, empty: after a non-quit option and on close
 *   C2S  177 (1936652290)  dialog closed, empty
 */
public final class DialogPackets {
    /** C2S ids and S2C classes. */
    public static final int OPTION_ID=128,CLOSED_ID=177,STEP_ID=967;
    public static final String OPEN_CLASS="125334344",CLOSE_CLASS="1936652290";
    public static byte[] openPacket(byte[] body){return Wire.dynamic(OPEN_CLASS,body);}
    public static byte[] closePacket(){return Wire.dynamic(CLOSE_CLASS,new byte[0]);}


    // enums
    /** NBT "OptionType"; only these values can be sent as int. */
    public static final int QUIT = 0, DIALOG = 1, DISABLED = 2, ROLE = 3, COMMAND = 4, QUEST = 5, ATTEMPT = 6,
            DELIVER_PACK = 7, RETURN_DELIVERY_PACK = 8, FACTION_SELECTION = 9;
    /** Icon kind, sent as int. */
    public static final int ICON_NONE = 0, ICON_SPECIAL = 1, ICON_AVAILABLE_QUEST = 2, ICON_COMPLETE_QUEST = 3,
            ICON_FACTION_SELECTION = 4, ICON_CLOSE_DIALOG = 5, ICON_RUMOURS = 6;
    /** Names for ICON_SPECIAL: stalker:textures/gui/icons/dialog_response/&lt;name&gt;.png */
    public static final Set<String> SPECIAL_ICONS = Set.of("mail", "task", "auctioneer", "trader", "supplier", "bank",
            "barter", "gunarmortrader", "guide", "provisiontrader", "researcher", "techtrader", "ammotrader", "question", "base", "ticket", "bandit",
            "stalker", "duty", "freedom", "merc", "zavet", "trader_signal", "postman", "contract_supplier", "quest_supplier");
    public static final int DEFAULT_OPTION_COLOR = 0xE0E0E0; // used by the client when DialogColor == 0

    // model
    /** slot = NBT "OptionSlot", returned in C2S 128. */
    public record Option(int slot, String title, int type, int targetDialog, boolean closeDialog, String command) {
        public static Option of(int slot, String title, int type) { return new Option(slot, title, type, -1, false, ""); }
    }
    /** Decoration of one option. suffix (nullable) is appended to the label. */
    public record Decoration(int iconKind, String specialIcon, String suffix, boolean highlight) {
        public static Decoration special(String name) {
            if (!SPECIAL_ICONS.contains(name)) throw new IllegalArgumentException("unknown dialog icon " + name);
            return new Decoration(ICON_SPECIAL, name, null, false);
        }
        public static Decoration of(int kind) { return new Decoration(kind, null, null, false); }
    }
    /** statusTitle replaces the NPC name in the header ("" = entity name). The client turns a literal "\n" in text into a line break. */
    public record Dialog(int id, String title, String text, String statusTitle, List<Option> options, String[] voice) {
        public Dialog(int id, String title, String text, String statusTitle, List<Option> options) { this(id, title, text, statusTitle, options, null); }
    }
    /** All zero = default framing on the NPC. */
    public record Camera(float orbitRotation, float gx, float gy, float gz, float fx, float fy, float fz) {
        public static final Camera DEFAULT = new Camera(0, 0, 0, 0, 0, 0, 0);
    }

    // S2C 1434
    /** {i32 entityId; bool flag; nullable DialogState; Camera}. flag has no visible effect, send false. */
    public static byte[] open(int entityId, boolean flag, Dialog dialog, Map<Integer, Decoration> decorations, Camera camera) {
        return bytes(o -> {
            o.writeInt(entityId);
            o.writeBoolean(flag);
            if (dialog == null) o.writeBoolean(true); // absent
            else { o.writeBoolean(false); dialogState(o, dialog, decorations); }
            camera(o, camera == null ? Camera.DEFAULT : camera);
        });
    }

    /** NBT blob (i32 length + compressed root compound); i32 n; n * (i32 slot, Decoration). */
    static void dialogState(DataOutputStream o, Dialog dialog, Map<Integer, Decoration> decorations) throws IOException {
        byte[] blob = gzip(dialogNbt(dialog));
        o.writeInt(blob.length);
        o.write(blob);
        Map<Integer, Decoration> d = decorations == null ? Map.of() : new TreeMap<>(decorations);
        o.writeInt(d.size());
        for (var e : d.entrySet()) { o.writeInt(e.getKey()); decoration(o, e.getValue()); }
    }

    /** {i32 kind; nullable UTF name; nullable text suffix; bool highlight}. */
    static void decoration(DataOutputStream o, Decoration d) throws IOException {
        o.writeInt(d.iconKind());
        if (d.specialIcon() == null) o.writeBoolean(true); else { o.writeBoolean(false); o.writeUTF(d.specialIcon()); }
        if (d.suffix() == null) o.writeBoolean(true);
        else { o.writeBoolean(false); o.writeByte(0); o.writeByte(-1); o.writeUTF(d.suffix()); } // text, no colour
        o.writeBoolean(d.highlight());
    }

    /** {f32 orbitRotation; 3 f32 globalTranslate; 3 f32 focusTranslate}. */
    static void camera(DataOutputStream o, Camera c) throws IOException {
        o.writeFloat(c.orbitRotation());
        o.writeFloat(c.gx()); o.writeFloat(c.gy()); o.writeFloat(c.gz());
        o.writeFloat(c.fx()); o.writeFloat(c.fy()); o.writeFloat(c.fz());
    }

    // S2C 177 and C2S
    public static byte[] close() { return new byte[0]; }

    /** C2S 128 -> {dialogId, optionSlot}. */
    public static int[] readOptionClick(byte[] body) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(body));
        int dialogId = in.readInt(), slot = in.readInt();
        if (in.available() != 0) throw new IOException("dialog_option_trailing");
        return new int[]{dialogId, slot};
    }

    // NBT
    private static final int TAG_END = 0, TAG_BYTE = 1, TAG_INT = 3, TAG_STRING = 8, TAG_LIST = 9, TAG_COMPOUND = 10;

    /**
     * Uncompressed root compound with an empty name. Keys are written in java.util.HashMap(0) order, as the client does,
     * so a decoded and re-encoded dialog is byte-identical (used by the self-check).
     */
    public static byte[] dialogNbt(Dialog d) {
        if (d.id() <= 0) throw new IllegalArgumentException("dialog id must be > 0");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("DialogId", d.id());
        root.put("DialogTitle", d.title() == null ? "" : d.title());
        root.put("DialogText", d.text() == null ? "" : d.text());
        root.put("statusTitle", d.statusTitle() == null ? "" : d.statusTitle());
        List<Map<String, Object>> options = new ArrayList<>();
        for (Option op : d.options()) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("Title", op.title());
            option.put("OptionType", op.type());
            option.put("Dialog", op.targetDialog());
            option.put("DialogColor", DEFAULT_OPTION_COLOR);
            option.put("DialogCommand", op.command() == null ? "" : op.command());
            option.put("CloseDialog", (byte) (op.closeDialog() ? 1 : 0));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("OptionSlot", op.slot());
            entry.put("Option", option);
            options.add(entry);
        }
        root.put("Options", options);
        if (d.voice() != null) { // recording {bank, event, template}; the client adds the language to the bank name
            Map<String, Object> voice = new LinkedHashMap<>();
            voice.put("bankName", d.voice()[0]); voice.put("eventPath", d.voice()[1]); voice.put("templateId", d.voice()[2]);
            root.put("VoiceOver", voice);
        }
        return bytes(o -> { o.writeByte(TAG_COMPOUND); o.writeUTF(""); compound(o, root); });
    }
    /** Named tags in HashMap order, then TAG_END. Values: Integer, Byte, String, Map, List of Map. */
    @SuppressWarnings("unchecked")
    private static void compound(DataOutputStream o, Map<String, Object> tags) throws IOException {
        Map<String, Object> order = new HashMap<>(0);
        for (var e : tags.entrySet()) order.put(e.getKey(), e.getValue()); // putAll would pre-size the table and change the order
        for (var e : order.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Integer i) { o.writeByte(TAG_INT); o.writeUTF(e.getKey()); o.writeInt(i); }
            else if (v instanceof Byte b) { o.writeByte(TAG_BYTE); o.writeUTF(e.getKey()); o.writeByte(b); }
            else if (v instanceof String s) { o.writeByte(TAG_STRING); o.writeUTF(e.getKey()); o.writeUTF(s); }
            else if (v instanceof Map<?, ?> m) { o.writeByte(TAG_COMPOUND); o.writeUTF(e.getKey()); compound(o, (Map<String, Object>) m); }
            else if (v instanceof List<?> l) {
                o.writeByte(TAG_LIST); o.writeUTF(e.getKey()); o.writeByte(TAG_COMPOUND); o.writeInt(l.size());
                for (Object x : l) compound(o, (Map<String, Object>) x);
            } else throw new IllegalArgumentException("nbt value " + v);
        }
        o.writeByte(TAG_END);
    }

    public static byte[] gzip(byte[] raw) {
        try { var b = new ByteArrayOutputStream(); try (var g = new GZIPOutputStream(b)) { g.write(raw); } return b.toByteArray(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    /** Zstd alternative: single-segment frame with one raw block, at most 128 KiB. */
    public static byte[] zstdRaw(byte[] c) {
        if (c.length > 128 * 1024) throw new IllegalArgumentException("zstd raw block too large");
        return bytes(o -> {
            o.write(new byte[]{0x28, (byte) 0xb5, 0x2f, (byte) 0xfd});
            if (c.length < 256) { o.writeByte(0x20); o.writeByte(c.length); }                       // 1-byte content size
            else if (c.length < 65536 + 256) { o.writeByte(0x60); int v = c.length - 256; o.writeByte(v); o.writeByte(v >>> 8); } // 2-byte content size
            else { o.writeByte(0xA0); int v = c.length; o.writeByte(v); o.writeByte(v >>> 8); o.writeByte(v >>> 16); o.writeByte(v >>> 24); }
            int h = (c.length << 3) | 1; // last block, raw
            o.writeByte(h); o.writeByte(h >>> 8); o.writeByte(h >>> 16);
            o.write(c);
        });
    }

    public static final int SLOT_TRADE = 1, SLOT_QUIT = 2;
    /**
     * Greeting with trade and quit. Trade sends C2S 128 {dialogId, 1} and 967, the dialog stays locked until 899 opens the
     * window. Quit sends C2S 128 {dialogId, 2}, then the client closes the dialog (177, 967).
     */
    public static byte[] traderGreeting(int entityId, int dialogId, String speech) {
        return traderGreeting(entityId, dialogId, "", speech, "Давай глянем, что ты продаешь");
    }
    public static byte[] traderGreeting(int entityId, int dialogId, String name, String speech, String tradeLabel) {
        var d = new Dialog(dialogId, "", speech, name == null ? "" : name, List.of(
                Option.of(SLOT_TRADE, tradeLabel, ROLE),
                Option.of(SLOT_QUIT, "Мне пора идти.", QUIT)));
        Map<Integer, Decoration> deco = Map.of(SLOT_TRADE, Decoration.special("trader"), SLOT_QUIT, Decoration.of(ICON_CLOSE_DIALOG));
        return open(entityId, false, d, deco, Camera.DEFAULT);
    }

    interface W { void write(DataOutputStream o) throws IOException; }
    static byte[] bytes(W w) {
        try { var b = new ByteArrayOutputStream(); var o = new DataOutputStream(b); w.write(o); o.flush(); return b.toByteArray(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private DialogPackets() {}
}
