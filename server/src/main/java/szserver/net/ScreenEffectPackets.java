package szserver.net;

import static szserver.net.CrucialWire.*;

/**
 * Wounds and screen effects of the own player. Server to client, equal bodies in both clients; Rust ids in brackets.
 *   273  PacketFCContamination (167)            one HUD status: bleeding, burning, frost ...
 *   376  PacketFCContaminationReset (579)       all statuses off: death, respawn, admin heal
 *   1674 PacketFCSuppression (834)              near misses: adds to a 0..1 value that fades by itself
 *   1750 PacketExplosionScreenShake (941)
 *   345  PacketFCShakeEffect (576)              shaking around a point for some time
 *   614  PacketFCContinuousScreenShake (564)    camera kick
 *   600  PacketFCPlayBlur (329)
 *   621  PacketFCInterferences (281)            picture noise
 *   1701 / 1882 PacketFC Show/HideVignette (2037 / 2026)               coloured border
 *   1399 / 688  operations Show/HideVignette (953 / 1584)              frost border
 *   1078 PacketFCTimedEffectSetDuration (471), 1336 PacketFCRemoveGameEffect (1460)
 *   1831 PacketFCUnconsciousEffect (1158)       blackout
 *   1268 PacketFCHealEffect (496), 1012 PacketFCMedicineCooldown (1380), 1742 PacketFCInjuryIndirect (213)
 */
public final class ScreenEffectPackets {
    private ScreenEffectPackets() {}
    /** Status ids of packet 273. */
    public static final String RADIATION = "rad", THERMAL = "thr", BIOLOGICAL = "bio", PSI = "psy", BLEEDING = "bld", TOXIN = "txc", FROST = "frs", STAMINA = "stp", BURNING = "cmb";

    /**
     * dose: source value of the level (stalker/sickness.json); filtered: incoming amount after protection; incoming: per second,
     * 0 without a source; penetration: level that passes the protection; resetSeconds: time until it is gone.
     * With a SicknessRules profile use client/SicknessPackets.update.
     */
    public static byte[] status(String id, double dose, double filtered, double incoming, int penetration, int resetSeconds) {
        return Wire.dynamic("1608929782", Wire.bytes(o -> {
            o.writeUTF(id); o.writeFloat(finite(dose, 0, 1e9)); o.writeFloat(finite(filtered, 0, 1e9)); o.writeFloat(finite(incoming, 0, 1e9));
            o.writeInt(penetration); o.writeInt(resetSeconds);
        }));
    }
    public static byte[] resetStatuses() { return Wire.dynamic("624105238", new byte[0]); }

    /** Added to the current suppression (0..1). */
    public static byte[] suppression(double amount) { return one("186551950", amount, 0, 1); }
    /** Full effect at the point, none at radius. */
    public static byte[] explosionShake(double x, double y, double z, double radius, double power) {
        return Wire.dynamic("138024202", Wire.bytes(o -> { vector(o, x, y, z); o.writeFloat(finite(radius, 0, 1000)); o.writeFloat(finite(power, 0, 10)); }));
    }
    /** intensity > 0 replaces the value computed from strength and distance. */
    public static byte[] shake(double x, double y, double z, double strength, double seconds, double intensity) {
        return Wire.dynamic("657366170", Wire.bytes(o -> {
            o.writeDouble(x); o.writeDouble(y); o.writeDouble(z); o.writeDouble(finite(strength, 0, 1000)); o.writeDouble(finite(seconds, 0, 600));
            o.writeDouble(finite(intensity, 0, 100));
        }));
    }
    /** Four unnamed numbers. */
    public static byte[] cameraKick(double a, double b, double c, double d) {
        return Wire.dynamic("1512074860", Wire.bytes(o -> { o.writeFloat((float) a); o.writeFloat((float) b); o.writeFloat((float) c); o.writeFloat((float) d); }));
    }
    /** Five unnamed numbers. */
    public static byte[] blur(double a, double b, double c, double d, double e) {
        return Wire.dynamic("1473031063", Wire.bytes(o -> { for (double v : new double[]{a, b, c, d, e}) o.writeFloat((float) v); }));
    }
    public static byte[] interference(double a, double b) { return Wire.dynamic("1035576869", Wire.bytes(o -> { o.writeFloat((float) a); o.writeFloat((float) b); })); }

    /** kind: i32, colour or stage. */
    public static byte[] vignette(int kind, double a, double b) { return three("212436867", kind, a, b); }
    public static byte[] hideVignette() { return Wire.dynamic("1340427037", new byte[0]); }
    /** Stage of the frost border and two numbers, probably fade times. */
    public static byte[] frostVignette(int stage, double a, double b) { return three("1037828760", stage, a, b); }
    public static byte[] hideFrostVignette() { return Wire.dynamic("1137117521", new byte[0]); }

    /** Rust accepts only "boss_wall", "psystorm" and "teleport". */
    public static byte[] timedEffect(String name, int value, long until) {
        return Wire.dynamic("752022477", Wire.bytes(o -> { o.writeUTF(name); o.writeInt(value); o.writeLong(until); }));
    }
    public static byte[] removeEffect(String name) { return Wire.dynamic("1764018517", Wire.bytes(o -> o.writeUTF(name))); }
    /** The kit uses (80, 1, 1000, 0.01, true, false) on death. Ticks are 1/20 s. */
    public static byte[] blackout(int ticks, double strength, int fadeTicks, double rest, boolean a, boolean b) {
        return Wire.dynamic("584538531", Wire.bytes(o -> { o.writeInt(ticks); o.writeFloat((float) strength); o.writeInt(fadeTicks); o.writeFloat((float) rest); o.writeBoolean(a); o.writeBoolean(b); }));
    }
    public static byte[] healEffect(int ticks) { return Wire.dynamic("1283160529", Wire.bytes(o -> o.writeInt(ticks))); }
    public static byte[] medicineCooldown(int ticks) { return Wire.dynamic("1384782406", Wire.bytes(o -> o.writeInt(ticks))); }
    /** Red flash without a direction: bleeding, burning, poison. */
    public static byte[] indirectInjury() { return Wire.dynamic("1240564842", new byte[0]); }

    private static byte[] one(String type, double v, double min, double max) { return Wire.dynamic(type, Wire.bytes(o -> o.writeFloat(finite(v, min, max)))); }
    private static byte[] three(String type, int kind, double a, double b) {
        return Wire.dynamic(type, Wire.bytes(o -> { o.writeInt(kind); o.writeFloat((float) a); o.writeFloat((float) b); }));
    }
}
