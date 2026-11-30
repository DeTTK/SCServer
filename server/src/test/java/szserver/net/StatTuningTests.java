package szserver.net;

import szserver.inventory.WeaponProfile;
import java.nio.file.Path;
import java.util.*;

public final class StatTuningTests {
    static double number(Map<String, Float> stats, String key) { return stats.getOrDefault(key, 0f); }
    static void check(boolean valid) { if (!valid) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        var save = Path.of(args[0]).resolve("stat-tuning.json");
        UUID gun = UUID.randomUUID(), other = UUID.randomUUID(), armor = UUID.randomUUID(), player = UUID.randomUUID();
        WeaponProfile nativeGun = new WeaponProfile(30, List.of(102), 50, 31, 120, 20, 100, 800, 3, 2, 1.2);
        try (var mod = new StatTuning(save)) {
            check(mod.weapon(gun, nativeGun) == nativeGun);
            try {
                mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "rpm", "NaN"));
                throw new AssertionError("Accepted NaN");
            } catch (IllegalArgumentException expected) {}
            mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "rpm", "320")).get();
            mod.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "damage", "72")).get();
            mod.update(StatTuning.Target.CHARACTER, player, List.of("/charactertune", "walk", "25")).get();
            mod.update(StatTuning.Target.ARMOR, armor, List.of("/itemstats armor", "bullet_resistance", "12")).get();
            var weapon = mod.weapon(gun, nativeGun);
            check(weapon.rpm() == 320 && weapon.damage() == 72 && weapon.capacity() == 30 && weapon.reload() == 3);
            check(mod.weapon(other, nativeGun) == nativeGun);
            check(mod.consumeChange() && !mod.consumeChange());
        }
        try (var restored = new StatTuning(save)) {
            check(restored.weapon(gun, nativeGun).damage() == 72);
            var base = Map.of("speed_modifier", 5f, "bullet_dmg_factor", 21f);
            var stats = restored.stats(player, armor, base);
            check(number(stats, "speed_modifier") == 30 && number(stats, "bullet_dmg_factor") == 33);
            check(number(restored.stats(player, other, base), "bullet_dmg_factor") == 21);
            check(number(restored.stats(other, armor, base), "bullet_dmg_factor") == 33);
            restored.update(StatTuning.Target.WEAPON, gun, List.of("/itemstats", "reset", "damage")).get();
            check(restored.weapon(gun, nativeGun).damage() == 50 && restored.weapon(gun, nativeGun).rpm() == 320);
        }
        System.out.println("PASS optional stat tuning: native profile, item identity, wear/unwear, independence, validation, reset, restart");
    }
}
