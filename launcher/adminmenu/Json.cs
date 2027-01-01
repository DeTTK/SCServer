using System.Collections;
using System.Globalization;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace AdminMenu
{

enum JsonValueKind { Undefined, Object, Array, String, Number, True, False, Null }
sealed class JsonException : Exception { public JsonException(string message, Exception cause) : base(message, cause) { } }
readonly struct JsonProperty { public readonly string Name; public readonly JsonElement Value; public JsonProperty(string name, JsonElement value) { Name = name; Value = value; } }

/// <summary>Reading and writing JSON with what every Windows already has (.NET Framework 4.8), so the menu is one single file.</summary>
readonly struct JsonElement
{
    readonly object? value; readonly bool set;
    public JsonElement(object? value) { this.value = value; set = true; }
    public JsonValueKind ValueKind => !set ? JsonValueKind.Undefined : value switch
    {
        null => JsonValueKind.Null, string => JsonValueKind.String, true => JsonValueKind.True, false => JsonValueKind.False,
        IDictionary<string, object> => JsonValueKind.Object, IList => JsonValueKind.Array, _ => JsonValueKind.Number
    };
    public bool TryGetProperty(string name, out JsonElement found)
    {
        found = default; if (value is not IDictionary<string, object> row) throw new InvalidOperationException("not an object");
        if (!row.TryGetValue(name, out var v)) return false; found = new JsonElement(v); return true;
    }
    public JsonElement GetProperty(string name) => TryGetProperty(name, out var v) ? v : throw new KeyNotFoundException(name);
    public JsonElement this[int i] => new(((IList)value!)[i]);
    public int GetArrayLength() => ((IList)value!).Count;
    public IEnumerable<JsonElement> EnumerateArray() => value is IList list ? list.Cast<object?>().Select(v => new JsonElement(v)) : throw new InvalidOperationException("not a list");
    public IEnumerable<JsonProperty> EnumerateObject() => value is IDictionary<string, object> row ? row.Select(p => new JsonProperty(p.Key, new JsonElement(p.Value))) : throw new InvalidOperationException("not an object");
    public string? GetString() => value is null or string ? (string?)value : throw new InvalidOperationException("not a text");
    object Number => ValueKind == JsonValueKind.Number ? value! : throw new InvalidOperationException("not a number");
    public int GetInt32() => Convert.ToInt32(Number, CultureInfo.InvariantCulture);
    public long GetInt64() => Convert.ToInt64(Number, CultureInfo.InvariantCulture);
    public double GetDouble() => Convert.ToDouble(Number, CultureInfo.InvariantCulture);
    public bool GetBoolean() => value is bool b ? b : throw new InvalidOperationException("not yes or no");
    public JsonElement Clone() => this;
    public string GetRawText() => JsonSerializer.Serialize(value);
    public override string ToString() => value switch { null => "", string s => s, bool b => b ? "True" : "False", IDictionary<string, object> or IList => GetRawText(), _ => Convert.ToString(value, CultureInfo.InvariantCulture) ?? "" };
}
sealed class JsonDocument : IDisposable
{
    public JsonElement RootElement { get; private set; }
    /// <summary>loose = the game's own files: remarks and commas before a closing bracket are allowed.</summary>
    public static JsonDocument Parse(string text, bool loose = false)
    {
        if (loose) { text = Regex.Replace(text, "(\"(?:\\\\.|[^\"\\\\])*\")|//[^\n]*|/\\*.*?\\*/", m => m.Groups[1].Value, RegexOptions.Singleline); text = Regex.Replace(text, "(\"(?:\\\\.|[^\"\\\\])*\")|,(?=\\s*[\\]}])", m => m.Groups[1].Value, RegexOptions.Singleline); }
        try { return new JsonDocument { RootElement = new JsonElement(JsonSerializer.New().DeserializeObject(text)) }; }
        catch (Exception e) when (e is ArgumentException or InvalidOperationException) { throw new JsonException("no JSON", e); }
    }
    public void Dispose() { }
}
static class JsonSerializer
{
    public static JavaScriptSerializer New() => new() { MaxJsonLength = int.MaxValue, RecursionLimit = 200 };
    public static string Serialize(object? value) => New().Serialize(value);
    public static byte[] SerializeToUtf8Bytes(object value) => System.Text.Encoding.UTF8.GetBytes(Serialize(value));
}
}
