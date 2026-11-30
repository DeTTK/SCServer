package szserver.net;

import szserver.inventory.WeaponProfile;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public final class StatTuningTests {
    static double number(Map<String, Float> stats, String key) { return stats.getOrDefault(key, 0f); }
    static void check(boolean valid) { if (!valid) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        var save = Path.of(args[0]).resolve("stat-tuning.json");
        UUID gun = UUID.randomUUID(), other = UUID.randomUUID(), armor = UUID.randomUUID(), player = UUID.randomUUID();
        WeaponProfile nativeGun = new WeaponProfile(30, List.of(102), 50, 31, 120, 20, 100, 800, 3, 2, 1.2);
        try (var mod = new StatTuning(save, Set.of("stamina_regeneration"))) {
            check(mod.weapon(gun, nativeGun) == nativeGun);
            try {
                mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "rpm", "NaN"));
                throw new AssertionError("Accepted NaN");
            } catch (IllegalArgumentException expected) {}
            mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "rpm", "320")).get();
            mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "damage", "72")).get();
            byte[] panel = Wire.bytes(out -> {
                out.writeByte(1); out.writeInt(42); out.writeByte(0); out.writeBoolean(true);
                out.writeLong(gun.getMostSignificantBits()); out.writeLong(gun.getLeastSignificantBits());
                out.writeByte(2);
                out.writeUTF("falloff_start"); out.writeBoolean(true); out.writeDouble(25);
                out.writeUTF("falloff_end"); out.writeBoolean(true); out.writeDouble(95);
            });
            var request = StatTuningPackets.read(panel);
            check(request.sequence() == 42 && request.item().equals(gun));
            check(mod.update(request.target(), request.item(), request.command()).get().contains("сохранены"));
            var view = mod.view(request.target(), gun, nativeGun, Map.of());
            check(view.fields().stream().anyMatch(field -> field.id().equals("falloff_start") && field.base() == 20 && field.value() == 25));
            check(StatTuningPackets.reply(new StatTuningPackets.Response(42, true, "ok", view)).length > 0);
            try {
                StatTuningPackets.read(Arrays.copyOf(panel, panel.length - 1));
                throw new AssertionError("Accepted a truncated edit");
            } catch (IOException expected) {}
            try {
                mod.update(request.target(), gun, List.of("/itemstats", "patch", "damage", "80", "bad", "1"));
                throw new AssertionError("Accepted an unknown field");
            } catch (IllegalArgumentException expected) {}
            check(mod.weapon(gun, nativeGun).damage() == 72);
            mod.update(StatTuning.Target.CHARACTER, player, List.of("/charactertune", "patch", "stamina_regeneration", "8")).get();
            mod.update(StatTuning.Target.CHARACTER, player, List.of("/charactertune", "walk", "25")).get();
            mod.update(StatTuning.Target.ARMOR, armor, List.of("/itemstats armor", "bullet_resistance", "12")).get();
            var weapon = mod.weapon(gun, nativeGun);
            check(weapon.rpm() == 320 && weapon.damage() == 72 && weapon.capacity() == 30 && weapon.reload() == 3 && weapon.falloffStart() == 25 && weapon.falloffEnd() == 95);
            check(mod.weapon(other, nativeGun) == nativeGun);
            check(mod.consumeChange() && !mod.consumeChange());
        }
        try (var restored = new StatTuning(save, Set.of("stamina_regeneration"))) {
            check(restored.weapon(gun, nativeGun).damage() == 72);
            var base = Map.of("speed_modifier", 5f, "bullet_dmg_factor", 21f);
            var stats = restored.stats(player, armor, base);
            check(number(stats, "speed_modifier") == 30 && number(stats, "bullet_dmg_factor") == 33 && number(stats, "stamina_regeneration") == 8);
            check(number(restored.stats(player, other, base), "bullet_dmg_factor") == 21);
            check(number(restored.stats(other, armor, base), "bullet_dmg_factor") == 33);
            restored.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "reset", "damage")).get();
            check(restored.weapon(gun, nativeGun).damage() == 50 && restored.weapon(gun, nativeGun).rpm() == 320);
        }
        System.out.println("PASS optional stat tuning: native profile, item identity, wear/unwear, independence, validation, reset, restart");
    }
}
