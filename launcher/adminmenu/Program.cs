using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace AdminMenu;

/// <summary>usage: AdminMenu --api http://127.0.0.1:29844 --token-file FILE --assets DIR [--player NAME] [--login ACCOUNT] [--process stalzoner] [--bridge control-bridge.json]
/// Draws the menu in its own window over the game window. It never touches the game process: the server reports the key press,
/// Windows reports where the game window is.   Test without a game: --render OUT.png [--items FILE] [--size 1920x1009] [--category NAME] [--search TEXT] [--mouse X,Y]</summary>
static class Program
{
    static readonly Dictionary<string, string> Args = new();
    static string Arg(string name, string fallback = "") => Args.TryGetValue(name, out var v) ? v : fallback;

    [STAThread]
    static int Main(string[] args)
    {
        for (int i = 0; i + 1 < args.Length; i += 2) Args[args[i].TrimStart('-')] = args[i + 1];
        try { return Arg("render").Length > 0 ? Render() : Run(); }
        catch (Exception e) { File.WriteAllText(Path.Combine(AppContext.BaseDirectory, "adminmenu-error.txt"), DateTime.Now + "\n" + e); return 1; }
    }

    static int Render()
    {
        JsonElement rows; if (Arg("items").Length > 0) rows = JsonDocument.Parse(File.ReadAllText(Arg("items"))).RootElement; else rows = new Api(Arg("api", "http://127.0.0.1:29844"), Arg("token-file"), "").Items().GetAwaiter().GetResult();
        var clock = Stopwatch.StartNew(); var table = new ItemTable(Arg("assets"), rows); long built = clock.ElapsedMilliseconds; var size = Arg("size", "1920x1009").Split('x').Select(double.Parse).ToArray();
        var view = new MenuView(table, (_, _) => { }) { Width = size[0], Height = size[1] }; if (Arg("category").Length > 0) view.SelectCategory(Arg("category")); if (Arg("search").Length > 0) view.SetSearch(Arg("search"));
        if (Arg("state").Length > 0) view.State = Api.Read(JsonDocument.Parse(File.ReadAllText(Arg("state"))).RootElement);
        if (Arg("bar").Length > 0)
        {
            var tools = new BarView(new Api("http://127.0.0.1:1", "", ""), (_, _) => Task.FromResult<JsonElement?>(null), Arg("assets")) { Width = size[0], Height = size[1] }; void Lay() { tools.Measure(new Size(size[0], size[1])); tools.Arrange(new Rect(0, 0, size[0], size[1])); tools.UpdateLayout(); }
            Lay(); tools.Demo(JsonDocument.Parse(File.ReadAllText(Arg("info"))).RootElement, Arg("bar")); for (int i = 0; i < 40; i++) { Lay(); var f = new DispatcherFrame(); new DispatcherTimer(TimeSpan.FromMilliseconds(50), DispatcherPriority.Background, (s, _) => { ((DispatcherTimer)s!).Stop(); f.Continue = false; }, Dispatcher.CurrentDispatcher).Start(); Dispatcher.PushFrame(f); }
            var shot = new RenderTargetBitmap((int)size[0], (int)size[1], 96, 96, PixelFormats.Pbgra32); shot.Render(tools); var file = new PngBitmapEncoder(); file.Frames.Add(BitmapFrame.Create(shot)); using (var o = File.Create(Arg("render"))) file.Save(o); return 0;
        }
        clock.Restart(); table.Preload(table.All); long loaded = clock.ElapsedMilliseconds;
        view.Measure(new Size(size[0], size[1])); view.Arrange(new Rect(0, 0, size[0], size[1])); view.UpdateLayout(); if (Arg("mouse").Length > 0) { var m = Arg("mouse").Split(',').Select(double.Parse).ToArray(); view.MouseAt(new Point(m[0], m[1])); view.UpdateLayout(); }
        view.InvalidateVisual(); view.UpdateLayout(); var target = new RenderTargetBitmap((int)size[0], (int)size[1], 96, 96, PixelFormats.Pbgra32); var back = new DrawingVisual(); using (var d = back.RenderOpen()) d.DrawRectangle(new SolidColorBrush(Color.FromRgb(96, 100, 96)), null, new Rect(0, 0, size[0], size[1])); target.Render(back); target.Render(view);
        var png = new PngBitmapEncoder(); png.Frames.Add(BitmapFrame.Create(target)); using (var o = File.Create(Arg("render"))) png.Save(o);
        int with = table.All.Count(table.HasImage), shown = table.All.Count(i => table.Image(i.Texture) != null);
        File.WriteAllText(Arg("render") + ".txt", $"items {table.All.Count}, with a picture file {with}, decoded {shown}, table {built} ms, all pictures {loaded} ms"); return 0;
    }

    static int Run()
    {
        using var once = new Mutex(false, "BSCPCRAFT.AdminMenu"); try { if (!once.WaitOne(8000)) return 0; } catch (AbandonedMutexException) { } // the window of the game before may still be closing
        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown }; var api = new Api(Arg("api", "http://127.0.0.1:29844"), Arg("token-file"), Arg("player"), Arg("login")); string process = Arg("process", "stalzoner"); int.TryParse(Arg("pid"), out Pid);
        app.Startup += async (_, _) =>
        {
            ItemTable? table = null; while (table == null) try { var rows = await api.Items(); table = await Task.Run(() => new ItemTable(Arg("assets"), rows)); } catch (Exception e) when (e is not OutOfMemoryException) { if (!Alive(process)) { app.Shutdown(); return; } await Task.Delay(1500); }
            var host = new Host(api, table, process, Arg("bridge")); await host.Loop(); app.Shutdown();
        };
        app.Run(); return 0;
    }
    public static string Value(string name) => Arg(name);
    static int Pid; /// <summary>The game this menu belongs to (--pid); without it any game window.</summary>
    public static Process[] Games(string process) => Process.GetProcessesByName(process).Where(p => Pid == 0 || p.Id == Pid).ToArray();
    public static bool Alive(string process) => Games(process).Length > 0;
}

/// <summary>Two windows over the game window: the menu (takes input) and the hotbar (clicks pass through).</summary>
sealed class Host
{
    readonly string bridge; readonly Api api; readonly ItemTable table; readonly string process; readonly MenuView view; readonly HotbarView bar; readonly Window menu, strip, barWindow; readonly BarView tools; IntPtr game; bool open, barOpen; long seq = -1, opened = -1, barCount = -1, hotCount = -1; DateTime openedAt;
    public Host(Api api, ItemTable table, string process, string bridge)
    {
        this.bridge = bridge;         this.api = api; this.table = table; this.process = process; view = new MenuView(table, Act); bar = new HotbarView(table); menu = Make(view, true); strip = Make(bar, false); tools = new BarView(api, (m, f) => GameScreen.Call(bridge, m, f), Arg0("assets")); barWindow = Make(tools, true); tools.CloseRequested += () => CloseBar(true); tools.ItemsRequested += () => { CloseBar(false); Open(true); }; barWindow.Deactivated += (_, _) => { if (barOpen && (DateTime.UtcNow - openedAt).TotalMilliseconds > 700) CloseBar(false); };
        view.CloseRequested += Close; view.HotbarScaleChanged += v => { bar.Scale = v; bar.InvalidateVisual(); }; menu.Deactivated += (_, _) => { if (open && (DateTime.UtcNow - openedAt).TotalMilliseconds > 700) Close(false); };
        bool queued = false; table.ImageReady += () => { if (queued) return; queued = true; menu.Dispatcher.BeginInvoke(DispatcherPriority.Background, () => { queued = false; view.InvalidateVisual(); bar.InvalidateVisual(); }); };
        new DispatcherTimer(TimeSpan.FromMilliseconds(250), DispatcherPriority.Normal, (_, _) => Follow(), menu.Dispatcher).Start();
    }
    Window Make(UIElement content, bool input)
    {
        var w = new Window { WindowStyle = WindowStyle.None, AllowsTransparency = true, Background = Brushes.Transparent, ResizeMode = ResizeMode.NoResize, ShowInTaskbar = false, Topmost = true, ShowActivated = input, Content = content, Title = "AdminMenu" };
        w.SourceInitialized += (_, _) => { var h = new WindowInteropHelper(w).Handle; long style = GetWindowLongPtr(h, -20).ToInt64() | 0x80; if (!input) style |= 0x20 | 0x08000000; SetWindowLongPtr(h, -20, new IntPtr(style)); }; return w;
    }
    public async Task Loop()
    {
        int gone = 0;
        while (gone < 5)
        {
            try
            {
                var e = await api.Events(seq); bool first = seq < 0, key = !first && e.Opened > opened, dev = !first && e.Bar > barCount, hot = !first && e.Hot > hotCount; bool any = first || e.Seq > seq; seq = e.Seq; opened = e.Opened; barCount = e.Bar; hotCount = e.Hot;
                if (any) await Refresh(); if (key) { if (open) Close(); else if (await Free()) Open(); }
                if (hot && !open && !barOpen && tools.Knows(e.Keys) && await Free() && Find() && GetForegroundWindow() == game && await tools.Hotkey(e.Keys)) OpenBar();
                if (dev && !open && !barOpen && await Free()) { OpenBar(); await tools.Refresh(); }
            }
            catch (Exception e) when (e is not OutOfMemoryException) { await Task.Delay(1000); }
            gone = Program.Alive(process) ? 0 : gone + 1; if (gone > 0) await Task.Delay(500);
        }
    }
    async Task Refresh() { try { Use(await api.Do("state")); } catch (InvalidOperationException) { } }
    void Use(MenuState s) { view.State = s; bar.State = s; view.InvalidateVisual(); bar.InvalidateVisual(); }
    async void Act(string action, (string, object)[] fields)
    {
        try
        {
            var s = await api.Do(action, fields); if (action != "slot") Use(s); else bar.InvalidateVisual();
            if (action == "give") { int id = (int)fields[0].Item2; view.Say("Выдано: " + (table.ById.TryGetValue(id, out var it) ? it.Name : "#" + id), false); }
        }
        catch (Exception e) when (e is InvalidOperationException or System.Net.Http.HttpRequestException or TaskCanceledException or IOException) { view.Say("Ошибка: " + Explain(e.Message), true); if (action == "slot") await Refresh(); }
    }
    static string Explain(string m) => m switch { "menu_player_offline" => "игрок не в мире", "menu_requires_admin" => "нужны права администратора", "menu_player_dead" => "персонаж мёртв", "creative_inventory_full" => "нет места в сетке", "inventory_full" => "нет места в рюкзаке", _ => m };

    /// <summary>The game is in front and none of its screens or the chat is open. The game reports keys typed in the chat too; then the mouse arrow is shown.</summary>
    async Task<bool> Free()
    {
        if (!Find() || GetForegroundWindow() != game) return false; var i = new CURSORINFO { Size = Marshal.SizeOf(typeof(CURSORINFO)) };
        if (GetCursorInfo(ref i) && (i.Flags & 1) != 0 && i.Cursor != IntPtr.Zero) return false; return await GameScreen.Free(bridge);
    }
    static string Arg0(string name) => Program.Value(name);
    void OpenBar() { if (!Find() || GetForegroundWindow() != game) return; barOpen = true; openedAt = DateTime.UtcNow; Place(barWindow); if (!barWindow.IsVisible) barWindow.Show(); Place(barWindow); Front(barWindow); tools.Focus(); Mouse(barWindow); }
    void CloseBar(bool back) { if (!barOpen) return; barOpen = false; barWindow.Hide(); if (back && game != IntPtr.Zero) SetForegroundWindow(game); }
    void Open(bool fromBar = false)
    {
        if (!Find() || !fromBar && GetForegroundWindow() != game) return; open = true; openedAt = DateTime.UtcNow; Place(menu); if (!menu.IsVisible) menu.Show(); Place(menu); Front(menu); view.Opened(); Mouse(menu);
    }
    /// <summary>Windows refuses the focus to a program that was started in the background, unless it shares the input of the window in front.</summary>
    static void Front(Window w)
    {
        w.Activate(); var h = new WindowInteropHelper(w).Handle; var before = GetForegroundWindow(); if (before == h) return;
        uint own = GetCurrentThreadId(), other = GetWindowThreadProcessId(before, IntPtr.Zero); bool shared = other != 0 && other != own && AttachThreadInput(own, other, true);
        try { BringWindowToTop(h); SetForegroundWindow(h); w.Activate(); } finally { if (shared) AttachThreadInput(own, other, false); }
    }
    static void Mouse(Window w) { ClipCursor(IntPtr.Zero); System.Windows.Input.Mouse.Capture(null); }
    void Close() => Close(true);
    void Close(bool back) { if (!open) return; open = false; menu.Hide(); if (back && game != IntPtr.Zero) SetForegroundWindow(game); }
    bool Find() { if (game != IntPtr.Zero && IsWindow(game)) return true; game = Program.Games(process).Select(p => p.MainWindowHandle).FirstOrDefault(h => h != IntPtr.Zero); return game != IntPtr.Zero; }
    int ticks;
    void Follow()
    {
        bool front = Find() && !IsIconic(game) && GetForegroundWindow() == game; if (front && (DateTime.UtcNow - openedAt).TotalMilliseconds > 700) { Close(false); CloseBar(false); } // never lies over a game that kept the focus
        if (open) Place(menu); if (barOpen) { Place(barWindow); if (++ticks % 12 == 0) _ = tools.Refresh(); }
        if (front && !open && !barOpen && view.State.Mode == "ADMIN") { if (!strip.IsVisible) strip.Show(); Place(strip); } else if (strip.IsVisible) strip.Hide();
    }
    void Place(Window w)
    {
        if (!GetClientRect(game, out var r)) return; var p = new POINT(); ClientToScreen(game, ref p); var h = new WindowInteropHelper(w).EnsureHandle(); SetWindowPos(h, new IntPtr(-1), p.X, p.Y, r.Right, r.Bottom, 0x10);
    }
    [StructLayout(LayoutKind.Sequential)] struct RECT { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct CURSORINFO { public int Size, Flags; public IntPtr Cursor; public POINT At; }
    [DllImport("user32.dll")] static extern bool GetCursorInfo(ref CURSORINFO i);
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool ClientToScreen(IntPtr h, ref POINT p);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int w, int hh, uint flags);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool BringWindowToTop(IntPtr h);
    [DllImport("user32.dll")] static extern bool AttachThreadInput(uint from, uint to, bool on);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, IntPtr pid);
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern bool ClipCursor(IntPtr r);
    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")] static extern IntPtr GetWindowLongPtr(IntPtr h, int i);
    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtrW")] static extern IntPtr SetWindowLongPtr(IntPtr h, int i, IntPtr v);
}
