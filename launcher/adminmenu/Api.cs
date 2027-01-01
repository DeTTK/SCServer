using System.IO;
using System.Net.Http;
using System.Text;

namespace AdminMenu;

sealed class Cell { public int Slot, Id, Count; public string Raw = ""; }
sealed class MenuState { public string Player = "", Mode = ""; public Cell?[] Slots = new Cell?[84]; public HashSet<int> Sets = new(); public int Selected; }

/// <summary>The local server's admin API (loopback only; the token is read from the world folder for every start of this program).</summary>
sealed class Api
{
    readonly HttpClient http = new() { Timeout = TimeSpan.FromSeconds(12) }; readonly string root, tokenFile, player, login;
    /// <summary>login = the account this window belongs to: only that player's keys open it, only that player is changed.</summary>
    public Api(string root, string tokenFile, string player, string login = "")
    {
        if (!new Uri(root).IsLoopback) throw new ArgumentException("the admin API must be on this PC"); this.root = root.TrimEnd('/'); this.tokenFile = tokenFile; this.player = player; this.login = login;
    }
    async Task<JsonElement> Send(HttpMethod method, string path, string? body = null)
    {
        if (tokenFile.Length == 0) throw new InvalidOperationException("нет связи с сервером"); using var q = new HttpRequestMessage(method, root + path); q.Headers.TryAddWithoutValidation("Authorization", "Bearer " + File.ReadAllText(tokenFile).Trim());
        if (body != null) q.Content = new StringContent(body, Encoding.UTF8, "application/json");
        using var r = await http.SendAsync(q); string text = await r.Content.ReadAsStringAsync(); using var doc = JsonDocument.Parse(text); var o = doc.RootElement.Clone();
        if (!r.IsSuccessStatusCode) throw new InvalidOperationException(o.TryGetProperty("error", out var e) ? e.GetString() : r.StatusCode.ToString()); return o;
    }
    public Task<JsonElement> Send(string action, params (string, object)[] fields)
    {
        var row = new Dictionary<string, object> { ["player"] = player, ["login"] = login, ["action"] = action }; foreach (var (k, v) in fields) row[k] = v; return Send(HttpMethod.Post, "/menu", JsonSerializer.Serialize(row));
    }
    public Task<JsonElement> Items() => Send(HttpMethod.Get, "/menu/items");
    public async Task<(long Seq, long Opened, long Bar, long Hot, string Keys)> Events(long after) { var o = await Send(HttpMethod.Get, "/menu/events?after=" + after + "&login=" + Uri.EscapeDataString(login)); return (o.GetProperty("seq").GetInt64(), o.GetProperty("opened").GetInt64(), o.GetProperty("bar").GetInt64(), o.TryGetProperty("hot", out var h) ? h.GetInt64() : 0, o.TryGetProperty("keys", out var k) ? k.GetString() ?? "" : ""); }
    public async Task<MenuState> Do(string action, params (string, object)[] fields)
    {
        var row = new Dictionary<string, object> { ["player"] = player, ["login"] = login, ["action"] = action }; foreach (var (k, v) in fields) row[k] = v;
        return Read(await Send(HttpMethod.Post, "/menu", JsonSerializer.Serialize(row)));
    }
    public static MenuState Read(JsonElement o)
    {
        var s = new MenuState { Player = o.GetProperty("player").GetString() ?? "", Mode = o.GetProperty("mode").GetString() ?? "", Selected = o.GetProperty("selected").GetInt32() };
        foreach (var c in o.GetProperty("slots").EnumerateArray()) { var cell = new Cell { Slot = c.GetProperty("slot").GetInt32(), Id = c.GetProperty("id").GetInt32(), Count = c.GetProperty("count").GetInt32(), Raw = c.GetProperty("raw").GetString() ?? "" }; s.Slots[cell.Slot] = cell; }
        foreach (var n in o.GetProperty("sets").EnumerateArray()) s.Sets.Add(n.GetInt32()); return s;
    }
}
