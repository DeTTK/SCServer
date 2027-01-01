package szserver.net;

import com.google.gson.Gson;
import szserver.inventory.WeaponProfile;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Optional world-owned overrides applied after native factories have resolved the item. */
final class StatTuning implements AutoCloseable {
    private record Range(double min, double max) {
        double parse(String raw) {
            double value = Double.parseDouble(raw);
            if (!Double.isFinite(value) || value < min || value > max)
                throw new IllegalArgumentException("Допустимый диапазон: " + min + " … " + max);
            return value;
        }
    }
    private static final Map<String, Range> ITEMS = Map.of(
        "damage", new Range(.01, 10000), "distant_damage", new Range(0, 10000),
        "range", new Range(1, 1024), "rpm", new Range(1, 6000),
        "head_multiplier", new Range(0, 10), "falloff_start", new Range(0, 1024),
        "falloff_end", new Range(0, 1024));
    private static final Map<String, Range> ARMOR = Map.of(
        "health", new Range(-90, 9900), "bullet_resistance", new Range(-90, 2000),
        "heal_efficiency", new Range(-90, 1000));
    enum Target { WEAPON, ARMOR, CHARACTER }
    private static final Map<String, Range> CHARACTERS = Map.of(
        "health", new Range(-90, 9900), "walk", new Range(-90, 300),
        "sprint", new Range(-90, 300), "damage", new Range(-90, 1000));
    private static final Map<String,String> ARMOR_ALIASES = Map.of(
        "health", "health_bonus", "bullet_resistance", "bullet_dmg_factor");
    private static final Map<String,String> CHARACTER_ALIASES = Map.of(
        "health", "health_bonus", "walk", "speed_modifier", "sprint", "sprint_speed_modifier", "damage", "damage_bonus");
    record Field(String id, Double base, Double value, double min, double max) {}
    record View(String item, List<Field> fields) {}
    private final Map<String,Range> armorRules, characterRules;
    private static final Gson JSON = new Gson();
    private static final int LIMIT = 8192;
    private record State(Map<UUID, Map<String, Double>> items, Map<UUID, Map<String, Double>> armor, Map<UUID, Map<String, Double>> characters) {}
    private final Path file;
    private final ExecutorService disk = Executors.newSingleThreadExecutor(r -> new Thread(r, "stat-tuning-save"));
    private volatile State saved;
    private CompletableFuture<String> pending;
    private State seen;
    boolean consumeChange(){
        State current=saved;
        if(seen==current)return false;
        seen=current;
        return true;
    }

    StatTuning(Path file) throws IOException {
        this(file, Set.of());
    }

    StatTuning(Path file, Set<String> nativeKeys) throws IOException {
        this.file = file;
        armorRules = nativeRules(nativeKeys, ARMOR, ARMOR_ALIASES);
        characterRules = nativeRules(nativeKeys, CHARACTERS, CHARACTER_ALIASES);
        if (!Files.exists(file)) {
            saved = new State(Map.of(), Map.of(), Map.of());
        } else {
            if (Files.size(file) > 8 * 1024 * 1024) throw new IOException("stat_tuning_save_too_large");
            try (var input = Files.newBufferedReader(file)) {
                State read = JSON.fromJson(input, State.class);
                saved = new State(validated(read.items, ITEMS), validated(read.armor, armorRules), validated(read.characters, characterRules));
            } catch (RuntimeException invalid) {
                throw new IOException("stat_tuning_invalid_save", invalid);
            }
        }
    }

    private static Map<String,Range> nativeRules(Set<String> keys, Map<String,Range> builtIn, Map<String,String> aliases) {
        var result = new TreeMap<>(builtIn);
        for (String key : keys) {
            if (!key.matches("[a-z][a-z0-9_]{0,63}") || aliases.containsValue(key)) continue;
            Range range = switch (key) {
                case "speed_modifier", "sprint_speed_modifier", "jump_height" -> new Range(-90, 300);
                case "health_bonus" -> new Range(-90, 9900);
                case "bullet_dmg_factor" -> new Range(-90, 2000);
                default -> new Range(-90, 1000);
            };
            result.putIfAbsent(key, range);
        }
        return Collections.unmodifiableMap(result);
    }

    private Map<String,Range> rules(Target target) {
        return switch (target) {
            case WEAPON -> ITEMS;
            case ARMOR -> armorRules;
            case CHARACTER -> characterRules;
        };
    }

    private static Map<UUID, Map<String, Double>> source(State state, Target target) {
        return switch (target) {
            case WEAPON -> state.items;
            case ARMOR -> state.armor;
            case CHARACTER -> state.characters;
        };
    }

    View view(Target target, UUID id, WeaponProfile weapon, Map<String,Float> nativeStats) {
        Map<String,? extends Number> base = weapon == null ? nativeStats : Map.of(
            "damage", weapon.damage(), "distant_damage", weapon.distantDamage(),
            "range", weapon.range(), "rpm", weapon.rpm(), "head_multiplier", weapon.headMultiplier(),
            "falloff_start", weapon.falloffStart(), "falloff_end", weapon.falloffEnd());
        var aliases = target == Target.ARMOR ? ARMOR_ALIASES : target == Target.CHARACTER ? CHARACTER_ALIASES : Map.<String,String>of();
        var changes = source(saved, target).getOrDefault(id, Map.of());
        var fields = new ArrayList<Field>();
        new TreeMap<>(rules(target)).forEach((key, range) -> {
            Number value = base.get(aliases.getOrDefault(key, key));
            fields.add(new Field(key, value == null ? null : value.doubleValue(), changes.get(key), range.min, range.max));
        });
        return new View(id.toString(), List.copyOf(fields));
    }

    private static Map<UUID, Map<String, Double>> validated(Map<UUID, Map<String, Double>> entries, Map<String, Range> rules) {
        if (entries.size() > LIMIT) throw new IllegalArgumentException("stat_tuning_limit");
        var result = new HashMap<UUID, Map<String, Double>>();
        entries.forEach((id, values) -> {
            values.forEach((key, value) -> Objects.requireNonNull(rules.get(key)).parse(value.toString()));
            result.put(Objects.requireNonNull(id), Map.copyOf(values));
        });
        return Map.copyOf(result);
    }

    synchronized CompletableFuture<String> update(Target target, UUID id, List<String> args) {
        var state = saved;
        var source = source(state, target);
        var rules = rules(target);
        var values = new TreeMap<>(source.getOrDefault(id, Map.of()));
        if (args.size() == 1 || args.size() == 2 && args.get(1).equals("show")) {
            String fields = String.join(", ", new TreeSet<>(rules.keySet()));
            return CompletableFuture.completedFuture(
                (values.isEmpty() ? "Активных правок нет" : "Активные правки " + values)
                + ". Поля: " + fields + ". Установка: " + args.get(0) + " <поле> <значение>. Сброс: " + args.get(0) + " reset [поле]");
        }
        if (pending != null && !pending.isDone()) throw new IllegalArgumentException("Дождитесь сохранения предыдущей правки");
        if (args.size() >= 2 && args.get(1).equals("patch") && args.size() % 2 == 0) {
            var edited = new HashSet<String>();
            for (int i = 2; i < args.size(); i += 2) {
                String key = args.get(i);
                Range range = rules.get(key);
                if (range == null || !edited.add(key))
                    throw new IllegalArgumentException("Неизвестный или повторный параметр: " + key);
                String value = args.get(i + 1);
                if (value.equals("reset")) values.remove(key);
                else values.put(key, range.parse(value));
            }
        } else if (args.size() == 2 && args.get(1).equals("reset")) {
            values.clear();
        } else if (args.size() == 3 && args.get(1).equals("reset") && rules.containsKey(args.get(2))) {
            values.remove(args.get(2));
        } else if (args.size() == 3 && rules.containsKey(args.get(1))) {
            values.put(args.get(1), rules.get(args.get(1)).parse(args.get(2)));
        } else {
            throw new IllegalArgumentException("Неизвестная настройка. Список полей: " + args.get(0) + " show");
        }
        if (values.containsKey("falloff_start") && values.containsKey("falloff_end")
                && values.get("falloff_start") > values.get("falloff_end"))
            throw new IllegalArgumentException("Начало падения урона должно быть до окончания");
        if (values.equals(source.getOrDefault(id, Map.of()))) return CompletableFuture.completedFuture("Настройки уже действуют");
        var next = new HashMap<>(source);
        if (values.isEmpty()) next.remove(id); else next.put(id, Map.copyOf(values));
        if (next.size() > LIMIT) throw new IllegalArgumentException("Исчерпан лимит настроенных записей мира");
        var replacement = switch (target) {
            case WEAPON -> new State(Map.copyOf(next), state.armor, state.characters);
            case ARMOR -> new State(state.items, Map.copyOf(next), state.characters);
            case CHARACTER -> new State(state.items, state.armor, Map.copyOf(next));
        };
        pending = CompletableFuture.supplyAsync(() -> {
            try {
                save(replacement);
                saved = replacement;
                return values.isEmpty() ? "Штатные значения восстановлены" : "Правки тюнинга сохранены";
            } catch (IOException error) {
                System.err.println("[stat-tuning] " + error);
                throw new CompletionException(error);
            }
        }, disk);
        return pending;
    }

    private void save(State state) throws IOException {
        Files.createDirectories(file.getParent());
        Path stage = Files.createTempFile(file.getParent(), ".stat-tuning-", ".tmp");
        try {
            try (var output = Files.newBufferedWriter(stage)) { JSON.toJson(state, output); }
            try (var channel = FileChannel.open(stage, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(stage, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    WeaponProfile weapon(UUID item, WeaponProfile profile) {
        var values = saved.items.get(item);
        if (values == null) return profile;
        var range = values.getOrDefault("range", profile.range());
        double start = Math.min(values.getOrDefault("falloff_start", profile.falloffStart()), range);
        double end = Math.max(start, Math.min(values.getOrDefault("falloff_end", profile.falloffEnd()), range));
        return new WeaponProfile(profile.capacity(), profile.ammunition(),
            values.getOrDefault("damage", profile.damage()), values.getOrDefault("distant_damage", profile.distantDamage()),
            range, start, end,
            Math.min(profile.rpm(), values.getOrDefault("rpm", profile.rpm())), profile.reload(), profile.tacticalReload(),
            values.getOrDefault("head_multiplier", profile.headMultiplier()), profile.limbMultiplier(), profile.reloadByRounds(), profile.reloadAnimation(), profile.traits());
    }

    Map<String, Float> stats(UUID person, UUID equippedArmor, Map<String, Float> nativeStats) {
        State current = saved;
        var character = current.characters.get(person);
        var armor = current.armor.get(equippedArmor);
        if (character == null && armor == null) return nativeStats;
        var combined = new HashMap<>(nativeStats);
        add(character, combined, CHARACTER_ALIASES);
        add(armor, combined, ARMOR_ALIASES);
        return Map.copyOf(combined);
    }

    private static void add(Map<String,Double> values, Map<String,Float> stats, Map<String,String> aliases) {
        if (values != null)
            values.forEach((key, value) -> stats.merge(aliases.getOrDefault(key, key), value.floatValue(), Float::sum));
    }

    @Override public void close() throws InterruptedException {
        disk.shutdown();
        if (!disk.awaitTermination(10, TimeUnit.SECONDS)) {
            disk.shutdownNow();
            throw new IllegalStateException("stat_tuning_save_timeout");
        }
    }
}
