package szserver.net;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/** Kit body -> Rust body for world event and scanner packets whose layouts differ. */
public final class CrucialRust {
    private CrucialRust() {}
    /** Status object of packet 613: kit type -> Rust type. */
    private static final Map<Integer, Integer> STATUS = Map.of(102, 23, 45, 84, 115, 19);

    /** The same array when nothing changes, null when the body cannot be converted. scanner: UUID of the receiver's scanner item,
     * used by the three signal packets; without it they are not sent. */
    public static byte[] convert(String simpleName, byte[] kit, UUID scanner) { return convert(simpleName, kit, scanner, false); }
    /** later: build 96c7a884, whose scanner packets differ once more. */
    public static byte[] convert(String simpleName, byte[] kit, UUID scanner, boolean later) {
        try {
            return switch (simpleName) {
                case "PacketWorldEventMarker" -> marker(new In(kit));
                case "PacketFCWorldEventStatus" -> status(kit);
                case "PacketFCScanningSwitch" -> scanner == null || kit.length != 1 ? null : Wire.bytes(o -> { CrucialWire.uuid(o, scanner); o.writeInt(kit[0] != 0 ? 1 : 0); });
                case "PacketFCUpdateScannerState" -> scanner == null ? null : scanner(new In(kit), scanner, later);
                case "PacketFCSignalDiscovered" -> scanner == null ? null : discovered(new In(kit), scanner, later);
                default -> kit;
            };
        } catch (RuntimeException malformed) { return null; }
    }

    /** Renumbers the status type of a converted packet 613 for a later build. */
    static byte[] statusType(byte[] rust, java.util.function.IntUnaryOperator number) {
        In in = new In(rust); in.skip(16); in.utf(); int at = in.b.position();
        byte[] out = rust.clone(); ByteBuffer.wrap(out).putShort(at, (short) number.applyAsInt(in.b.getShort() & 65535)); return out;
    }
    private static byte[] status(byte[] kit) {
        In in = new In(kit); in.skip(16); in.utf();
        int at = in.b.position(); Integer type = STATUS.get(in.b.getShort() & 65535);
        if (type == null) return null;
        byte[] out = kit.clone(); ByteBuffer.wrap(out).putShort(at, (short) (int) type); return out;
    }
    /**
     * Marker: the icon colour became nullable and is followed by a second name; two fields were added at the end.
     * In the season stage and the added number 0 and 1 draw a frame around the icon, so "none" is -1.
     */
    private static byte[] marker(In in) {
        return Wire.bytes(o -> {
            o.write(in.take(16 + 12));                                  // UUID, position
            int start = in.b.position(); if (in.b.get() == 0) in.utf(); // icon
            o.write(in.since(start));
            o.writeByte(0); o.writeInt(in.b.getInt() | 0xFF000000);     // icon colour, now nullable
            o.writeByte(1);                                             // added: second name, absent
            o.writeInt(in.b.getInt() | 0xFF000000);                     // title colour
            start = in.b.position(); in.skip(4 + 4);                    // radius, area colour
            in.optionalText(); in.optionalText();
            in.skip(4 + 1);                                             // distance, in world
            o.write(in.since(start));
            int stage = in.b.getInt(); o.writeInt(stage == 0 ? -1 : stage); // season stage
            o.write(in.take(4 + 1 + 1));                                // heat map, primary, no flicker
            o.writeInt(-1); o.writeByte(1);                             // added: number, text
            o.write(in.rest());
        });
    }
    /** Signal entry: a flag added at the end; the first build has no number. */
    private static void signal(In in, java.io.DataOutput o, boolean later) throws java.io.IOException {
        int start = in.b.position(); in.skip(16); in.texts(); o.write(in.since(start));
        if (!later) in.skip(4); start = in.b.position(); in.skip(later ? 5 : 1); in.utf(); o.write(in.since(start)); o.writeBoolean(false);
    }
    private static byte[] discovered(In in, UUID item, boolean later) { return Wire.bytes(o -> { CrucialWire.uuid(o, item); signal(in, o, later); in.end(); }); }
    /** kit {state; list; i32; f64; f32; slot} -> Rust {UUID; state; f64; list; i32; f32; (later: flag); item}. */
    private static byte[] scanner(In in, UUID item, boolean later) {
        int state = in.b.getInt(), n = in.b.getInt(); if (n < 0 || n > 4096) return null;
        byte[] list = Wire.bytes(o -> { for (int i = 0; i < n; i++) signal(in, o, later); });
        int count = in.b.getInt(); long seconds = in.b.getLong(); byte[] level = in.take(4), type = in.take(4); in.end();
        return Wire.bytes(o -> { CrucialWire.uuid(o, item); o.writeInt(state); o.writeLong(seconds); o.writeInt(n); o.write(list); o.writeInt(count); o.write(level); if (later) o.writeByte(0); o.write(type); });
    }

    private static final class In {
        final ByteBuffer b; private final byte[] all;
        In(byte[] all) { this.all = all; b = ByteBuffer.wrap(all); }
        void skip(int n) { b.position(b.position() + n); }
        byte[] take(int n) { byte[] v = new byte[n]; b.get(v); return v; }
        byte[] since(int start) { return java.util.Arrays.copyOfRange(all, start, b.position()); }
        byte[] rest() { return take(b.remaining()); }
        String utf() { return new String(take(b.getShort() & 65535), StandardCharsets.UTF_8); }
        void end() { if (b.hasRemaining()) throw new IllegalArgumentException("trailing"); }
        void optionalText() { if (b.get() == 0) text(); }
        void texts() { int n = b.getInt(); if (n < 0 || n > 4096) throw new IllegalArgumentException("texts"); for (int i = 0; i < n; i++) text(); }
        /** Only the two forms written by CrucialWire. */
        void text() {
            int type = b.get(); b.get(); utf();
            if (type == 1) { if (b.getInt() != 0 || b.getInt() != 0) throw new IllegalArgumentException("text_arguments"); }
            else if (type != 0) throw new IllegalArgumentException("text_type");
        }
    }
}
