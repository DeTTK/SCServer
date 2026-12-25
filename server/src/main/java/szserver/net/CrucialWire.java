package szserver.net;

import java.io.DataOutput;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Value writers for the world event, scanner and map packets.
 * nullable = byte 0 then the value, byte 1 = absent; list = i32 count; instant = i64 seconds + i32 nanos;
 * text = i8 type (0 plain, 1 language key), i8 colour (-1 none, 0..15), UTF; a key adds two i32 counts.
 * The *Packets classes return complete kit frames; {@link CrucialRust#convert} changes the bodies that differ in Rust.
 */
public final class CrucialWire {
    private CrucialWire() {}
    /** Plain text or a language key without arguments. */
    public record Text(boolean key, String value, int colour) {
        public static Text of(String value) { return new Text(false, value, -1); }
        public static Text key(String value) { return new Text(true, value, -1); }
    }
    interface Body { void write() throws IOException; }

    static void text(DataOutput o, Text t) throws IOException {
        o.writeByte(t.key() ? 1 : 0); o.writeByte(t.colour());
        o.writeUTF(t.value() == null ? "" : t.value());
        if (t.key()) { o.writeInt(0); o.writeInt(0); } // no arguments, no indexed arguments
    }
    static void optional(DataOutput o, boolean present, Body body) throws IOException { o.writeByte(present ? 0 : 1); if (present) body.write(); }
    static void optionalText(DataOutput o, Text t) throws IOException { optional(o, t != null, () -> text(o, t)); }
    static void texts(DataOutput o, List<Text> all) throws IOException { o.writeInt(all.size()); for (Text t : all) text(o, t); }
    static void uuid(DataOutput o, UUID v) throws IOException { o.writeLong(v.getMostSignificantBits()); o.writeLong(v.getLeastSignificantBits()); }
    static void instant(DataOutput o, long millis) throws IOException {
        Instant i = Instant.ofEpochMilli(millis); o.writeLong(i.getEpochSecond()); o.writeInt(i.getNano());
    }
    static void vector(DataOutput o, double x, double y, double z) throws IOException { o.writeFloat((float) x); o.writeFloat((float) y); o.writeFloat((float) z); }
    static float finite(double v, double min, double max) {
        if (!Double.isFinite(v)) throw new IllegalArgumentException("not_finite");
        return (float) Math.max(min, Math.min(max, v));
    }
    static int range(int v, int count, String what) { if (v < 0 || v >= count) throw new IllegalArgumentException(what); return v; }
}
