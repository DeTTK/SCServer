package szserver.net;

import static szserver.net.CrucialWire.*;

import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import szserver.net.CrucialWire.Text;

/**
 * Signals: the scanner window, the found list and the tracked signal. Numbers are kit ids, field notes in docs/signals/signals.md.
 * Server to client: 258 scan sounds, 350 scanner state, 1547 found entry, 1782 sound, 1059 target, 1247 task block, 1360 task block off.
 * Client to server: 286 open, 576 start the scan, 1479 stop it, 2032 search this signal, 830 examine it. The Rust client puts the
 * scanner UUID in front (651, 700, 1319) and starts the scan with request type 96; "reset" (570) has no kit number, RESET is ours.
 */
public final class SignalPackets {
    private SignalPackets() {}
    public static final int OPEN = 286, START = 576, STOP = 1479, SEARCH = 2032, EXAMINE = 830, RESET = 10570;
    /** State of the window. */
    public static final int INITIAL = 0, SCANNING = 1, FINISHED = 2;
    /** Colour of an entry: green, yellow, red. */
    public static final int STRONG = 0, MEDIUM = 1, WEAK = 2;
    /** Answers to the Rust start request (its response type 32). */
    public static final int LOW_BATTERY = 0, ALREADY_ACTIVE = 1, UNKNOWN_ERROR = 2, SUCCESS = 3, SCAN_REQUIRED = 4, NOT_FOUND = 5;

    /** lines: played as Morse code. guaranteed: the simple scanner offers only these. type: "quest_target" is offered first. */
    public record Signal(UUID id, List<Text> lines, int strength, boolean guaranteed, String type) {}

    static void signal(DataOutput o, Signal s) throws IOException {
        uuid(o, s.id()); texts(o, s.lines()); o.writeInt(s.strength()); o.writeByte(s.guaranteed() ? 1 : 0); o.writeUTF(s.type());
    }
    /** Start sound with a loop, or the end sound. */
    public static byte[] scanning(boolean on) { return Wire.dynamic("681086131", Wire.bytes(o -> o.writeBoolean(on))); }
    /**
     * Opens the window of this scanner item or refreshes the open one. range: index of the chosen radius; seconds: rest of the scan,
     * -1 = none; level: identifier lamp 0..1; item: item id of the scanner.
     */
    public static byte[] state(int state, List<Signal> found, int range, double seconds, double level, int item) {
        return Wire.dynamic("1043653692", Wire.bytes(o -> {
            o.writeInt(range(state, 3, "scanner_state")); o.writeInt(found.size()); for (Signal s : found) signal(o, s);
            o.writeInt(range); o.writeDouble(seconds); o.writeFloat(finite(level, 0, 1)); o.writeInt(item);
        }));
    }
    /** One more entry for the open window. */
    public static byte[] discovered(Signal s) { return Wire.dynamic("448040550", Wire.bytes(o -> signal(o, s))); }
    /** Plays a sound such as "anomalies:scanner.signal_activated". */
    public static byte[] sound(String sound) { return Wire.dynamic("91356435", Wire.bytes(o -> o.writeUTF(sound))); }

    public record Mark(double x, double z) {}
    /** Target of the short range detector and up to 16 more points on its display. Here flag 1 means "present"; null = nothing tracked. */
    public static byte[] tracked(double[] at, List<Mark> marks) {
        range(marks.size(), 17, "signal_marks");
        return Wire.dynamic("1856955257", Wire.bytes(o -> {
            o.writeBoolean(at != null); if (at != null) vector(o, at[0], at[1], at[2]);
            o.writeInt(marks.size()); for (Mark m : marks) { o.writeFloat((float) m.x()); o.writeFloat((float) m.z()); }
        }));
    }
    /** Task block on the screen. */
    public static byte[] task(Text title, List<Text> lines) { return Wire.dynamic("272757592", Wire.bytes(o -> { text(o, title); texts(o, lines); })); }
    public static byte[] clearTask() { return Wire.dynamic("1767382488", new byte[0]); }

    /** Item id of 286. */
    static int item(byte[] body) { return body.length == 4 ? ByteBuffer.wrap(body).getInt() : -1; }
    /** Radius index of 576: {i32} or, from the Rust request, {UUID scanner; i32}. */
    static int rangeIndex(byte[] body) { return body.length == 4 || body.length == 20 ? ByteBuffer.wrap(body).getInt(body.length - 4) : -1; }
    /** The signal of 2032 and 830: one UUID, or two in Rust, where only one of them is a known signal. */
    static UUID chosen(byte[] body, Collection<UUID> known) {
        if (body.length != 16 && body.length != 32) return null;
        var b = ByteBuffer.wrap(body);
        while (b.hasRemaining()) { var id = new UUID(b.getLong(), b.getLong()); if (known.contains(id)) return id; }
        return null;
    }

    // Scanner item state: {f32 used energy; byte 0 + UUID or byte 1; rest}

    static float used(byte[] state) { return state == null || state.length < 5 ? 0 : Math.max(0, ByteBuffer.wrap(state).getFloat()); }
    /** The same state with a full battery. */
    static byte[] full(byte[] state) { if (state == null || state.length < 5) throw new IllegalArgumentException("scanner_state_bytes"); byte[] out = state.clone(); ByteBuffer.wrap(out).putFloat(0); return out; }
    /** The same state with this used energy and scanner UUID. */
    static byte[] withUsed(byte[] state, double used, UUID scanner) {
        if (state == null || state.length < 5 || state[4] == 0 && state.length < 21) throw new IllegalArgumentException("scanner_state_bytes");
        int rest = state[4] == 0 ? 21 : 5;
        return Wire.bytes(o -> {
            o.writeFloat((float) used); o.writeByte(scanner == null ? 1 : 0); if (scanner != null) uuid(o, scanner);
            o.write(state, rest, state.length - rest);
        });
    }
}
