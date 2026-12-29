using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace AdminMenu;

/// <summary>Reads the game's item pictures from the user's own installation. Nothing is copied or cached on disk.
/// .ol = {4 bytes magic; i32 w, h, mips; 16 bytes format xor 'g'; 0; i32 raw size x mips; i32 packed size x mips; UTF hash; LZ4 blocks}; .mic = PNG with another magic.</summary>
static class Textures
{
    public static BitmapSource? Load(string path, int wanted)
    {
        try
        {
            byte[] f = File.ReadAllBytes(path);
            if (f.Length > 8 && f[0] == 0x89 && f[1] == 'M')
            {
                f[1] = (byte)'P'; f[2] = (byte)'N'; f[3] = (byte)'G';
                var png = BitmapFrame.Create(new MemoryStream(f), BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
                png.Freeze(); return png;
            }
            return path.EndsWith(".ol", StringComparison.OrdinalIgnoreCase) ? Ol(f, wanted) : null;
        }
        catch (Exception e) when (e is IOException or InvalidDataException or IndexOutOfRangeException or ArgumentException or NotSupportedException or FileFormatException) { return null; }
    }

    static BitmapSource Ol(byte[] f, int wanted)
    {
        int I(int at) => f[at] << 24 | f[at + 1] << 16 | f[at + 2] << 8 | f[at + 3];
        if ((uint)I(0) != 0x0a9523fd) throw new InvalidDataException("magic");
        int w = I(4), h = I(8), mips = I(12);
        if (w < 1 || h < 1 || w > 8192 || h > 8192 || mips < 1 || mips > 16) throw new InvalidDataException("size");
        var name = new char[16]; for (int i = 0; i < 16; i++) name[i] = (char)(f[16 + i] ^ 0x67);
        string format = new string(name).Trim();
        int raw = 33, packed = 33 + 4 * mips, at = 33 + 8 * mips; at += 2 + (f[at] << 8 | f[at + 1]);
        int level = 0; while (level + 1 < mips && Math.Min(w >> (level + 1), h >> (level + 1)) >= wanted) { at += I(packed + 4 * level); level++; }
        int lw = Math.Max(1, w >> level), lh = Math.Max(1, h >> level);
        byte[] data = Lz4(f, at, I(packed + 4 * level), I(raw + 4 * level));
        byte[] pixels = format switch
        {
            "DXT1" => Dxt(data, lw, lh, 1), "DXT3" => Dxt(data, lw, lh, 3), "DXT5" => Dxt(data, lw, lh, 5),
            "BGRA8" => data, "RGBA8" => Swap(data), _ => throw new InvalidDataException(format)
        };
        var image = BitmapSource.Create(lw, lh, 96, 96, PixelFormats.Bgra32, null, pixels, lw * 4); image.Freeze(); return image;
    }

    static byte[] Swap(byte[] d) { for (int i = 0; i + 3 < d.Length; i += 4) (d[i], d[i + 2]) = (d[i + 2], d[i]); return d; }

    static byte[] Lz4(byte[] s, int at, int size, int expected)
    {
        if (expected < 0 || expected > 64 << 20) throw new InvalidDataException("lz4");
        var o = new byte[expected]; int end = at + size, p = 0;
        while (at < end)
        {
            int token = s[at++], n = token >> 4; if (n == 15) { int b; do { b = s[at++]; n += b; } while (b == 255); }
            Buffer.BlockCopy(s, at, o, p, n); at += n; p += n; if (at >= end) break;
            int back = s[at] | s[at + 1] << 8; at += 2; int m = (token & 15) + 4; if ((token & 15) == 15) { int b; do { b = s[at++]; m += b; } while (b == 255); }
            if (back == 0 || back > p) throw new InvalidDataException("lz4"); for (int i = 0; i < m; i++, p++) o[p] = o[p - back];
        }
        return o;
    }

    static byte[] Dxt(byte[] d, int w, int h, int kind)
    {
        var o = new byte[w * h * 4]; int at = 0; var c = new int[4, 3]; var alpha = new int[16]; var a = new int[8];
        for (int by = 0; by < h; by += 4) for (int bx = 0; bx < w; bx += 4)
        {
            for (int i = 0; i < 16; i++) alpha[i] = 255;
            if (kind == 3) { for (int i = 0; i < 16; i++) alpha[i] = (d[at + i / 2] >> (i % 2 * 4) & 15) * 17; at += 8; }
            else if (kind == 5)
            {
                a[0] = d[at]; a[1] = d[at + 1]; ulong bits = 0; for (int i = 0; i < 6; i++) bits |= (ulong)d[at + 2 + i] << 8 * i;
                if (a[0] > a[1]) for (int i = 1; i < 7; i++) a[i + 1] = ((7 - i) * a[0] + i * a[1]) / 7;
                else { for (int i = 1; i < 5; i++) a[i + 1] = ((5 - i) * a[0] + i * a[1]) / 5; a[6] = 0; a[7] = 255; }
                for (int i = 0; i < 16; i++) alpha[i] = a[(int)(bits >> 3 * i & 7)]; at += 8;
            }
            int c0 = d[at] | d[at + 1] << 8, c1 = d[at + 2] | d[at + 3] << 8;
            void Set(int n, int v) { c[n, 0] = (v & 31) * 255 / 31; c[n, 1] = (v >> 5 & 63) * 255 / 63; c[n, 2] = (v >> 11 & 31) * 255 / 31; }
            Set(0, c0); Set(1, c1); bool four = kind != 1 || c0 > c1;
            for (int k = 0; k < 3; k++) { c[2, k] = four ? (2 * c[0, k] + c[1, k]) / 3 : (c[0, k] + c[1, k]) / 2; c[3, k] = four ? (c[0, k] + 2 * c[1, k]) / 3 : 0; }
            uint index = BitConverter.ToUInt32(d, at + 4); at += 8;
            for (int i = 0; i < 16; i++)
            {
                int x = bx + i % 4, y = by + i / 4, n = (int)(index >> 2 * i & 3); if (x >= w || y >= h) continue; int q = (y * w + x) * 4;
                o[q] = (byte)c[n, 0]; o[q + 1] = (byte)c[n, 1]; o[q + 2] = (byte)c[n, 2]; o[q + 3] = (byte)(!four && n == 3 ? 0 : alpha[i]);
            }
        }
        return o;
    }
}
