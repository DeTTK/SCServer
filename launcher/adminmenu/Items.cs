using System.Collections.Concurrent;
using System.IO;
using System.Text;
using System.Windows.Media.Imaging;

namespace AdminMenu;

sealed class Item
{
    public int Id; public string Type = "", Key = "", Name = "", Description = ""; public string? Texture, Back; public string Search = "";
}

/// <summary>Item table (from the server), names (from the game's language files), pictures (from the game's texture folders).</summary>
sealed class ItemTable
{
    /// <summary>Category buttons and the item types behind them, in the original order.</summary>
    public static readonly (string Name, string[] Types)[] Categories =
    {
        ("Билдерское", new[]{"notag","block","contamination_leaves","contamination_water","biome","carpenter_color","contamination","landmine","simple_render"}),
        ("Обвесы", new[]{"acc","handle","sight","forend","butt","butt_mount","barrel_att","magazine","handgrip","side_att","sight_mount"}),
        ("Разное", new[]{"custom","audio_player","quest_item","command_item","package","custom_renderer","tracerfx","armor_plate","restore_component","upgrade_level_setter","revive_item","faction_rep_boost","currency_type","currency_token","artillery_summoner","blizzard_battlepass","remove_unlocker","summoner","lootbox","scanner","grenade","music_instrument","megaphone","metal_detector","signal_detector","game_object","siege_supplies_item","siege_flare","siege_airdrop_summoner","siege_tent_item","siege_flag_item"}),
        ("Артефакты", new[]{"recharge_component","art_modifier","artefakt"}),
        ("Рюкзаки", new[]{"tradepack","backpack","custom_backpack_only"}),
        ("Патроны", new[]{"bullet"}),
        ("Броня", new[]{"armor","armor_subtype","armor_upgrade"}),
        ("Оружие", new[]{"weapon","melee_weapon","flamethrower","launcher","weapon_subtype"}),
        ("Медикаменты", new[]{"medicine"}),
        ("Скины", new[]{"item_skin","player_skin"}),
    };
    static readonly HashSet<int> Hidden = new() { 29,33,30,39,40,50,44,125,126,139,97,171,58,65,67,108,109,114,128,134,135,136,156,69,70,71,72,74,76,77,78,85,96,107,111,131,143,147,148,149,150,151,173,3118,3128,4005,4007,4009,4010,4011,4013,4014,4015,4016,5831,5784,137,3135,3140,1525,4001,4002,4003,4004,5404,2411,2412,6080 };

    public readonly List<Item> All = new(); public readonly Dictionary<int, Item> ById = new();
    readonly string assets; readonly Dictionary<string, List<(string Space, string Path)>> files = new(StringComparer.OrdinalIgnoreCase);
    readonly ConcurrentDictionary<string, BitmapSource?> images = new(); readonly ConcurrentDictionary<string, byte> loading = new();
    public event Action? ImageReady;

    public ItemTable(string assets, JsonElement rows)
    {
        this.assets = assets; var names = Names();
        foreach (var r in rows.EnumerateArray())
        {
            string S(string k) => r.TryGetProperty(k, out var v) ? v.GetString() ?? "" : "";
            var it = new Item { Id = r.GetProperty("i").GetInt32(), Type = S("t"), Key = S("n"), Texture = r.TryGetProperty("x", out var x) ? x.GetString() : null, Back = r.TryGetProperty("b", out var b) ? b.GetString() : null };
            names.TryGetValue("item." + it.Key + ".name", out var name); names.TryGetValue("item." + it.Key + ".description", out var text);
            if (string.IsNullOrEmpty(name)) names.TryGetValue(S("m"), out name); if (string.IsNullOrEmpty(name) && names.TryGetValue("item." + S("p") + ".name", out var parent)) name = parent;
            it.Name = string.IsNullOrEmpty(name) ? it.Key.Length > 0 ? it.Key : it.Texture ?? "#" + it.Id : name; it.Description = (text ?? "").Replace("\\n", "\n").Trim();
            it.Search = it.Name + "\n" + it.Key + "\n" + it.Description; ById[it.Id] = it; if (!Hidden.Contains(it.Id)) All.Add(it);
        }
        All.Sort((p, q) => p.Id - q.Id);
        foreach (string space in Directory.EnumerateDirectories(assets)) foreach (string kind in new[] { "items", "blocks" })
        {
            string root = Path.Combine(space, "textures", kind); if (!Directory.Exists(root)) continue;
            foreach (string f in Directory.EnumerateFiles(root, "*", SearchOption.AllDirectories))
            {
                if (!f.EndsWith(".ol", StringComparison.OrdinalIgnoreCase) && !f.EndsWith(".mic", StringComparison.OrdinalIgnoreCase)) continue;
                string key = Path.ChangeExtension(Compat.Relative(root, f), null)!.Replace('\\', '/');
                if (!files.TryGetValue(key, out var list)) files[key] = list = new(); list.Add((Path.GetFileName(space), f));
            }
        }
    }

    Dictionary<string, string> Names()
    {
        var o = new Dictionary<string, string>();
        foreach (string space in new[] { "gloomycore", "stalker" })
        {
            string f = Path.Combine(assets, space, "lang", "ru.lang"); if (!File.Exists(f)) continue;
            foreach (string line in File.ReadLines(f, Encoding.UTF8)) if (line.StartsWith("item.", StringComparison.Ordinal)) { int e = line.IndexOf('='); if (e > 0) o[line[..e]] = line[(e + 1)..]; }
        }
        return o;
    }

    /// <summary>Texture names are "space:path" or just "path" (the space then depends on the item type; the file index settles it).</summary>
    string? Find(string? texture)
    {
        if (string.IsNullOrEmpty(texture)) return null; string space = "", path = texture; int c = texture.IndexOf(':'); if (c > 0) { space = texture[..c]; path = texture[(c + 1)..]; }
        foreach (string end in new[] { ".dds", ".png" }) if (path.EndsWith(end, StringComparison.OrdinalIgnoreCase)) path = path[..^4];
        if (!files.TryGetValue(path, out var list)) return null; foreach (var f in list) if (f.Space.Equals(space, StringComparison.OrdinalIgnoreCase)) return f.Path; return list[0].Path;
    }
    public bool HasImage(Item it) => Find(it.Texture) != null;

    /// <summary>The picture if it is loaded; otherwise starts loading it and returns null.</summary>
    public BitmapSource? Image(string? texture)
    {
        if (texture == null) return null; if (images.TryGetValue(texture, out var ready)) return ready;
        if (loading.TryAdd(texture, 0)) ThreadPool.QueueUserWorkItem(_ => { string? f = Find(texture); images[texture] = f == null ? null : Textures.Load(f, 64); ImageReady?.Invoke(); });
        return null;
    }
    public void Preload(IEnumerable<Item> list) { foreach (var it in list) foreach (string? t in new[] { it.Texture, it.Back }) if (t != null && !images.ContainsKey(t)) { string? f = Find(t); images[t] = f == null ? null : Textures.Load(f, 64); } }

    /// <summary>The original's filter: a number is an exact id; text is searched in name and description; types come from the category buttons.
    /// Without any filter the id gaps are shown as "[from- -to] (n)" cells: those entries have a null item.</summary>
    public List<(Item? Item, int From, int To)> Filter(string text, HashSet<string> types)
    {
        var o = new List<(Item?, int, int)>(); text = text.Trim();
        if (text.Length == 0 && types.Count == 0)
        {
            int last = -1; foreach (var it in All) { if (last >= 0 && it.Id - last > 1) o.Add((null, last + 1, it.Id - 1)); o.Add((it, 0, 0)); last = it.Id; }
            return o;
        }
        if (int.TryParse(text, out int id)) { if (ById.TryGetValue(id, out var one) && !Hidden.Contains(id)) o.Add((one, 0, 0)); return o; }
        foreach (var it in All) if ((text.Length == 0 || it.Search.Contains(text, StringComparison.OrdinalIgnoreCase)) && (types.Count == 0 || types.Contains(it.Type.Length == 0 ? "notag" : it.Type))) o.Add((it, 0, 0));
        return o;
    }
}
