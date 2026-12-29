// Small helpers that newer .NET has built in and .NET Framework 4.8 does not.
namespace AdminMenu
{
    static class Compat
    {
        public static bool Contains(this string s, string part, StringComparison how) => s.IndexOf(part, how) >= 0;
        public static bool Contains(this string s, char c) => s.IndexOf(c) >= 0;
        public static bool StartsWith(this string s, char c) => s.Length > 0 && s[0] == c;
        public static bool EndsWith(this string s, char c) => s.Length > 0 && s[s.Length - 1] == c;
        public static V? GetValueOrDefault<K, V>(this Dictionary<K, V> map, K key) => map.TryGetValue(key, out var v) ? v : default;
        public static V GetValueOrDefault<K, V>(this Dictionary<K, V> map, K key, V other) => map.TryGetValue(key, out var v) ? v : other;
        public static bool Remove<K, V>(this Dictionary<K, V> map, K key, out V value) { if (!map.TryGetValue(key, out value!)) return false; map.Remove(key); return true; }
        public static void Deconstruct<K, V>(this KeyValuePair<K, V> p, out K key, out V value) { key = p.Key; value = p.Value; }
        public static double Clamp(double v, double low, double high) => v < low ? low : v > high ? high : v;
        public static int Clamp(int v, int low, int high) => v < low ? low : v > high ? high : v;
        public static string Relative(string folder, string file) => file.Substring(folder.TrimEnd('\\', '/').Length + 1);
    }
}
namespace System
{
    readonly struct Index
    {
        readonly int value; public Index(int value, bool fromEnd = false) { this.value = fromEnd ? ~value : value; }
        public static Index Start => new(0); public static Index End => new(0, true); public int Value => value < 0 ? ~value : value; public bool IsFromEnd => value < 0;
        public int GetOffset(int length) => value < 0 ? length + value + 1 : value; public static implicit operator Index(int value) => new(value);
    }
    readonly struct Range
    {
        public Index Start { get; } public Index End { get; } public Range(Index start, Index end) { Start = start; End = end; }
        public static Range StartAt(Index start) => new(start, Index.End); public static Range EndAt(Index end) => new(Index.Start, end); public static Range All => new(Index.Start, Index.End);
    }
}
namespace System.Runtime.CompilerServices
{
    static class IsExternalInit { }
    static class RuntimeHelpers { public static T[] GetSubArray<T>(T[] array, Range range) { int from = range.Start.GetOffset(array.Length), to = range.End.GetOffset(array.Length); var part = new T[to - from]; Array.Copy(array, from, part, 0, to - from); return part; } }
}
