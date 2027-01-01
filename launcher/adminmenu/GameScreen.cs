using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Text.RegularExpressions;

namespace AdminMenu;

/// <summary>Asks the test client's own control bridge (developer option -Dcontrol_bridge, loopback) whether one of its screens is open:
/// the client reports key presses while the player types in the chat, and those must not open the menu.</summary>
static class GameScreen
{
    /// <summary>true = no game screen is open, or the question cannot be answered (no bridge).</summary>
    public static async Task<bool> Free(string file)
    {
        if (file.Length == 0 || !File.Exists(file)) return true;
        try
        {
            using var info = JsonDocument.Parse(File.ReadAllText(file)); using var stop = new CancellationTokenSource(1500); using var ws = new ClientWebSocket();
            await ws.ConnectAsync(new Uri("ws://127.0.0.1:" + info.RootElement.GetProperty("port").GetInt32() + "/"), stop.Token);
            await Ask(ws, 1, "session.hello", new { token = info.RootElement.GetProperty("token").GetString() }, stop.Token); var o = await Ask(ws, 2, "session.status", new { }, stop.Token);
            return !o.TryGetProperty("result", out var r) || (r.GetProperty("screen").ValueKind == JsonValueKind.Null && r.GetProperty("isInGameFocused").GetBoolean());
        }
        catch (Exception e) when (e is IOException or WebSocketException or JsonException or OperationCanceledException or KeyNotFoundException or InvalidOperationException) { return true; }
    }
    /// <summary>One call to the client's control bridge; null when it is unavailable or refuses.</summary>
    public static async Task<JsonElement?> Call(string file, string method, object fields)
    {
        if (file.Length == 0 || !File.Exists(file)) return null;
        try
        {
            using var info = JsonDocument.Parse(File.ReadAllText(file)); using var stop = new CancellationTokenSource(2500); using var ws = new ClientWebSocket();
            await ws.ConnectAsync(new Uri("ws://127.0.0.1:" + info.RootElement.GetProperty("port").GetInt32() + "/"), stop.Token);
            await Ask(ws, 1, "session.hello", new { token = info.RootElement.GetProperty("token").GetString() }, stop.Token); var o = await Ask(ws, 2, method, fields, stop.Token); return o.TryGetProperty("result", out var r) ? r : null;
        }
        catch (Exception e) when (e is IOException or WebSocketException or JsonException or OperationCanceledException or KeyNotFoundException or InvalidOperationException) { return null; }
    }
    static async Task<JsonElement> Ask(ClientWebSocket ws, int id, string method, object fields, CancellationToken stop)
    {
        await ws.SendAsync(new ArraySegment<byte>(JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, object> { ["jsonrpc"] = "2.0", ["id"] = id, ["method"] = method, ["params"] = fields })), WebSocketMessageType.Text, true, stop); var part = new byte[65536];
        while (true)
        {
            using var all = new MemoryStream(); WebSocketReceiveResult r; do { r = await ws.ReceiveAsync(new ArraySegment<byte>(part), stop); all.Write(part, 0, r.Count); } while (!r.EndOfMessage); if (r.MessageType != WebSocketMessageType.Text) continue;
            using var d = JsonDocument.Parse(Regex.Replace(Encoding.UTF8.GetString(all.ToArray()), "[\\x00-\\x1f]", " ")); if (d.RootElement.TryGetProperty("id", out var n) && n.ValueKind == JsonValueKind.Number && n.GetInt32() == id) return d.RootElement.Clone();
        }
    }
}
