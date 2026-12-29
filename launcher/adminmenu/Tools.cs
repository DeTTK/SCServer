using System.Globalization;
using System.IO;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace AdminMenu;

/// <summary>The tool windows behind the menu rows (labels from the Java client). Data comes from the server's
/// /menu actions (info, tools, packets, config) and from read-only calls of the Rust client's control bridge.</summary>
sealed partial class BarView
{
    static readonly string Out = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "BSCPCRAFT");
    async Task<JsonElement?> Config(string path) { try { using var d = JsonDocument.Parse(S(await api.Send("config", ("path", path)), "text").TrimStart('\uFEFF'), true); return d.RootElement.Clone(); } catch (Exception e) when (Known(e) || e is JsonException) { Say("Файл не прочитан: " + path); return null; } }
    async Task<List<string>> Names(string folder, string ending) { try { return (await api.Send("config", ("path", folder), ("list", ending))).GetProperty("names").EnumerateArray().Select(n => n.GetString()!).ToList(); } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); return new(); } }
    void Copy(string s) { try { Clipboard.SetDataObject(s, true); Say("Скопировано: " + s); } catch (System.Runtime.InteropServices.ExternalException) { Say("буфер обмена занят"); } }

    // ---- switches that are player attributes (server action "tools") ---------------------------------------------------------------
    JsonElement Tools() => known && info.TryGetProperty("tools", out var t) ? t : default;
    async Task<bool> SetTools(params (string, object)[] f) { try { await api.Send("tools", f); await Refresh(); return true; } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); return false; } }
    /// <summary>A key for the game window, as if typed: only after the user clicked a row that stands for this key.</summary>
    async Task<bool> GameKey(string modifier, string key)
    {
        bool ok = await client("input.key", new { key = "key:" + modifier, action = "press" }) != null; await Task.Delay(60); ok &= await client("input.key", new { key = "key:" + key, action = "tap" }) != null; await Task.Delay(120); await client("input.key", new { key = "key:" + modifier, action = "release" }); return ok;
    }
    bool hud; const string HudOn = "Включить отладочный HUD"; static readonly string[] InGame = { "CPU профайлер (in-game)", "GPU профайлер (in-game)" };
    string KeyOf(string row, string option) => Rows0.First(r => Plain(r.Name) == row).Options!.First(o => o[1] == option)[0];
    void WireTools()
    {
        string noclip = Rows0.First(r => Plain(r.Name) == "No clip").Name;
        toggles["No clip"] = new(() => Task.FromResult<HashSet<string>?>(!known ? null : Tools().ValueKind == JsonValueKind.Object && Tools().GetProperty("noclip").GetBoolean() ? new() { noclip } : new()), (_, on) => SetTools(("noclip", on)));
        string hudKey = KeyOf("Отладочный HUD", HudOn); toggles["Отладочный HUD"] = new(() => Task.FromResult<HashSet<string>?>(hud ? new() { hudKey } : new()), async (_, on) => { if (!await GameKey("LEFT_SHIFT", "F3")) return false; hud = on; return true; }, new() { hudKey });
        toggles["Профайлер"] = new(async () => await client("dev.egui.state", new { }) is { } s ? s.GetProperty("isDevOverlayVisible").GetBoolean() ? InGame.ToHashSet() : new() : null, async (_, on) => on ? await client("profiler.panel", new { }) != null : await GameKey("LEFT_CONTROL", "F3"), InGame.ToHashSet());
        // on = nothing is drawn: every technical layer off, both filters back to "show all"
        const string layers = "Технические объекты"; string none = Rows0.First(r => Plain(r.Name) == "Отключить всё отладочное отображение").Name;
        toggles["Отключить всё отладочное отображение"] = new(async () => await toggles[layers].Read() is not { } on ? null : on.Count == 0 && (Tools().ValueKind != JsonValueKind.Object || D(Tools(), "flagFilter") == 1 && D(Tools(), "locationFilter") == 1) ? new() { none } : new(), async (_, on) => { if (!on) return true; foreach (var k in await toggles[layers].Read() ?? new()) await toggles[layers].Set(k, false); return await SetTools(("flagFilter", 1), ("locationFilter", 1)); });
        actions["Перезагрузить чанки"] = async () => { await Refresh(); Run($"/tp {N(D(info, "x"))} {N(D(info, "y"))} {N(D(info, "z"))}"); Say("Chunks are being reloaded!"); };
        actions["Скорость полёта и ходьбы"] = Speeds;
        actions["Редактор пакетов"] = Packets; actions["Отладчик событий"] = EventsWindow; actions["Дебаггер патрулей"] = Patrols; actions["Дебаггер пройденного пути"] = Walked; actions["Просмотр атласов"] = Atlases; actions["Список звуков в ассетах"] = Sounds; actions["Редактор регионов"] = Regions; actions["Редактор графа дорог"] = async () => { MapWindow(); await Task.Delay(1500); map?.Turn("roads", true); };
        actions["GameObject Debugger"] = () => Inspect("GameObject Debugger", "observe.gameObjects", new { radius = 25 }); actions["UI Debugger"] = () => Inspect("UI Debugger", "ui.tree", new { }); actions["Effekseer Viewer"] = () => Inspect("Effekseer Viewer", "dev.effects.list", new { });
        actions["Дебаггер стейта персонажа"] = () => Inspect("Дебаггер стейта персонажа", "dev.movement.state", new { }, "observe.player", "dev.specialVision.state"); actions["Дебаггер ресурсов"] = () => Inspect("Дебаггер ресурсов", "dev.gpu.memory", new { }, "dev.textures.resident"); actions["World debugger"] = () => Inspect("World debugger", "dev.weather.sample", new { }, "observe.lookTarget", "dev.freeze.get");
        actions["Дебаггер барьеров локаций"] = () => Inspect("Дебаггер барьеров локаций", "dev.zones.state", new { }); actions["Network"] = () => Inspect("Network", "session.status", new { }); actions["Дебаггер серверов"] = () => Inspect("Дебаггер серверов", "session.status", new { });
    }
    void Speeds()
    {
        var root = new StackPanel { Margin = new Thickness(8) }; void One(string text, string key, double max)
        {
            double now = Tools().ValueKind == JsonValueKind.Object ? D(Tools(), key) : 1; var label = Words($"{text}: x{N(now)}"); var s = new Slider { Minimum = .1, Maximum = max, Value = now, Margin = new Thickness(4), IsMoveToPointEnabled = true }; s.ValueChanged += (_, _) => label.Text = $"{text}: x{N(s.Value)}"; void Send() => _ = SetTools((key, Math.Round(s.Value, 2)));
            s.PreviewMouseLeftButtonUp += (_, _) => Dispatcher.BeginInvoke(Send); s.AddHandler(Thumb.DragCompletedEvent, new DragCompletedEventHandler((_, _) => Send())); root.Children.Add(label); root.Children.Add(s);
        }
        One("Полёт (No clip)", "fly", 20); One("Ходьба", "walk", 5); root.Children.Add(Press0("Вернуть обычную", async () => { await SetTools(("fly", 1), ("walk", 1)); Reopen("Скорость полёта и ходьбы", Speeds); })); Window("Скорость полёта и ходьбы", 200, 80, 380, 210, root);
    }
    void CopyPosition(bool json)
    {
        if (!known) return; string x = $"{Math.Floor(D(info, "x")):0}.5", y = $"{Math.Floor(D(info, "y")):0}", z = $"{Math.Floor(D(info, "z")):0}.5"; Copy(json ? $"{{\"pos\": [{x}, {y}, {z}], \"yaw\": {N(D(info, "yaw"))}}}" : $"{x} {y} {z}");
    }

    // ---- the two filter menus of the bar ----------------------------------------------------------------------------------------------
    readonly MenuItem flagMenu = new() { Header = "FF: <все>" }, placeMenu = new() { Header = "Фильтр локаций: <ВСЕ>" };
    void FilterMenus(Menu bar)
    {
        MenuItem Pick(string text, Func<bool> on, Func<Task> run) { var m = new MenuItem(); void Show() => m.Header = Label(text, on(), true); Show(); m.Click += async (_, _) => { await run(); Show(); }; return m; }
        int Mode(string k) => Tools().ValueKind == JsonValueKind.Object ? (int)D(Tools(), k) : 1;
        flagMenu.SubmenuOpened += (_, e) =>
        {
            if (e.Source != flagMenu) return; flagMenu.Items.Clear(); flagMenu.Items.Add(Pick("Показать все", () => Mode("flagFilter") == 1, () => SetTools(("flagFilter", 1)))); flagMenu.Items.Add(Pick("Скрыть все", () => Mode("flagFilter") == 0, () => SetTools(("flagFilter", 0))));
            var choose = new MenuItem { Header = Label("Выбрать флаги для отображения", Mode("flagFilter") == 2, true) }; choose.Click += (_, _) => Flags(); flagMenu.Items.Add(choose);
        };
        placeMenu.SubmenuOpened += (_, e) =>
        {
            if (e.Source != placeMenu) return; placeMenu.Items.Clear(); placeMenu.Items.Add(Pick("Включить все", () => Mode("locationFilter") == 1, () => SetTools(("locationFilter", 1)))); placeMenu.Items.Add(Pick("Выключить все", () => Mode("locationFilter") == 0, () => SetTools(("locationFilter", 0))));
            foreach (var n in new[] { "Фильтр по локации", "Выбрать локацию" }) placeMenu.Items.Add(new MenuItem { Header = Label(n, null, false), ToolTip = "На локальном сервере весь мир — одна локация, выбирать не из чего", StaysOpenOnClick = true });
        };
        flagMenu.Items.Add(new MenuItem { Header = "…" }); placeMenu.Items.Add(new MenuItem { Header = "…" }); bar.Items.Add(flagMenu); bar.Items.Add(placeMenu);
    }
    void FilterTitles()
    {
        var t = Tools(); if (t.ValueKind != JsonValueKind.Object) return; int f = (int)D(t, "flagFilter"), p = (int)D(t, "locationFilter"), n = t.GetProperty("flags").GetArrayLength(); flagMenu.Header = "FF: " + (f == 1 ? "<все>" : f == 0 ? "<none>" : $"<{n}>"); placeMenu.Header = "Фильтр локаций: " + (p == 1 ? "<ВСЕ>" : "<ВЫКЛ>");
    }
    async void Flags()
    {
        if (await Config("assets/bundle/feature_flags.json") is not { } o) return; var chosen = Tools().ValueKind == JsonValueKind.Object ? Tools().GetProperty("flags").EnumerateArray().Select(v => v.GetString()!).ToHashSet() : new HashSet<string>(); var panel = new StackPanel(); var search = new TextBox(); var names = o.EnumerateObject().Select(p => p.Name).OrderBy(n => n).ToList();
        void Fill() { panel.Children.Clear(); foreach (var n in names.Where(n => n.Contains(search.Text, StringComparison.OrdinalIgnoreCase))) { var c = new CheckBox { Content = new TextBlock { Text = n }, IsChecked = chosen.Contains(n) }; c.Click += async (_, _) => { if (c.IsChecked == true) chosen.Add(n); else chosen.Remove(n); await SetTools(("flags", chosen.ToArray()), ("flagFilter", 2)); }; panel.Children.Add(c); } }
        search.TextChanged += (_, _) => Fill(); Fill(); Window("Выбрать флаги для отображения", 300, 40, 420, 560, Stack(search, new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto }));
    }

    // ---- small helpers for windows ----------------------------------------------------------------------------------------------------
    static DockPanel Stack(params UIElement[] parts) { var d = new DockPanel { Margin = new Thickness(6) }; for (int i = 0; i < parts.Length; i++) { if (i < parts.Length - 1) DockPanel.SetDock(parts[i], Dock.Top); d.Children.Add(parts[i]); } return d; }
    static StackPanel Across(params UIElement[] parts) { var s = new StackPanel { Orientation = Orientation.Horizontal }; foreach (var p in parts) s.Children.Add(p); return s; }
    static TextBlock Words(string s, bool soft = false) => new() { Text = s, Foreground = soft ? Soft : Text, Margin = new Thickness(6, 4, 6, 4), VerticalAlignment = VerticalAlignment.Center };
    static Button Press0(string s, Action run) { var b = new Button { Content = s }; b.Click += (_, _) => run(); return b; }
    /// <summary>Runs an update at once and then every period, until the window is closed.</summary>
    void Every(string title, double seconds, Func<Task> update)
    {
        bool busy = false; var t = new DispatcherTimer(DispatcherPriority.Background, Dispatcher) { Interval = TimeSpan.FromSeconds(seconds) }; async void Go() { if (busy) return; busy = true; try { await update(); } finally { busy = false; } } t.Tick += (_, _) => { if (!open.ContainsKey(title)) t.Stop(); else if (IsVisible) Go(); }; t.Start(); Go();
    }
    sealed class Grid0
    {
        readonly Grid grid = new(); readonly ScrollViewer scroll; readonly double[] widths; public UIElement View => scroll;
        public Grid0(params double[] widths) { this.widths = widths; foreach (double w in widths) grid.ColumnDefinitions.Add(new ColumnDefinition { Width = w == 0 ? new GridLength(1, GridUnitType.Star) : new GridLength(w) }); scroll = new ScrollViewer { Content = grid, VerticalScrollBarVisibility = ScrollBarVisibility.Auto }; }
        public void Fill(IEnumerable<object[]> rows)
        {
            double at = scroll.VerticalOffset; grid.Children.Clear(); grid.RowDefinitions.Clear(); int y = 0;
            foreach (var r in rows) { grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto }); for (int x = 0; x < r.Length && x < widths.Length; x++) { var e = r[x] as UIElement ?? new TextBlock { Text = r[x]?.ToString() ?? "", Margin = new Thickness(6, 3, 6, 3), TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = r[x]?.ToString(), Foreground = y == 0 ? Soft : Text }; Grid.SetRow(e, y); Grid.SetColumn(e, x); grid.Children.Add(e); } y++; }
            scroll.ScrollToVerticalOffset(at);
        }
    }

    // ---- Перехватчик пакетов ------------------------------------------------------------------------------------------------------------
    void Packets()
    {
        const string title = "Перехватчик пакетов"; var on = new CheckBox { Content = Words("Включить запись пакетов") }; var searchA = new TextBox(); var searchB = new TextBox(); var a = new Grid0(0, 70, 80, 90); var b = new Grid0(0, 70, 80, 90); var body = new Grid(); body.ColumnDefinitions.Add(new ColumnDefinition()); body.ColumnDefinitions.Add(new ColumnDefinition());
        var left = Stack(Words("Отправленные"), searchA, a.View); var right = Stack(Words("Полученные"), searchB, b.View); body.Children.Add(left); body.Children.Add(right); Grid.SetColumn(right, 1); JsonElement last = default;
        void Show() { if (last.ValueKind != JsonValueKind.Object) return; void One(Grid0 g, string key, string filter, string when) => g.Fill(new[] { new object[] { "Класс", "Всего", "Байт", when } }.Concat(last.GetProperty(key).EnumerateArray().Where(r => S(r, "name").Contains(filter, StringComparison.OrdinalIgnoreCase)).OrderByDescending(r => D(r, "last")).Take(300).Select(r => new object[] { S(r, "name"), D(r, "count"), D(r, "bytes"), DateTimeOffset.FromUnixTimeMilliseconds((long)D(r, "last")).LocalDateTime.ToString("HH:mm:ss") }))); One(a, "sent", searchA.Text, "Отправка"); One(b, "received", searchB.Text, "Получение"); }
        async Task Ask(params (string, object)[] f) { try { last = await api.Send("packets", f); on.IsChecked = last.GetProperty("on").GetBoolean(); Show(); } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); } }
        searchA.TextChanged += (_, _) => Show(); searchB.TextChanged += (_, _) => Show(); on.Click += (_, _) => _ = Ask(("on", on.IsChecked == true)); Window(title, 60, 40, Math.Min(1100, Math.Max(700, ActualWidth * .7)), 560, Stack(Across(on, Press0("Очистить", () => _ = Ask(("clear", true)))), body)); Every(title, 1, () => Ask());
    }

    // ---- Отладчик событий: dens of the current rotation, patrols and the emission ----------------------------------------------------------
    readonly HashSet<string> watched = new();
    double Far(JsonElement o) => Math.Sqrt(Math.Pow(D(o, "x") - D(info, "x"), 2) + Math.Pow(D(o, "z") - D(info, "z"), 2));
    void EventsWindow()
    {
        const string title = "Отладчик событий"; bool only = false; var search = new TextBox(); var table = new Grid0(40, 0, 210, 90, 150, 90); var head = Words("", true);
        void Show()
        {
            static string State(JsonElement d) => D(d, "cleared") > 0 ? $"зачищено, ещё {Math.Ceiling(D(d, "cleared") / 60):0} мин" : D(d, "left") > 0 ? $"активно, живых {D(d, "left"):0}" : "ожидает игрока"; int n = 0;
            var rows = Rows("dens").Select(d => (d, Id: $"{D(d, "x"):0};{D(d, "z"):0}", Name: S(d, "name"), State: State(d))).Concat(Rows("patrols").Select(p => (d: p, Id: "p" + S(p, "id"), Name: S(p, "name") + " (патруль)", State: $"в пути, живых {D(p, "alive"):0}"))).Where(r => r.Name.Contains(search.Text, StringComparison.OrdinalIgnoreCase) && (!only || watched.Contains(r.Id))).OrderBy(r => Far(r.d));
            table.Fill(new[] { new object[] { "#", "пресет", "состояние", "расстояние", "", "" } }.Concat(rows.Select(r => new object[] { ++n, r.Name, r.State, $"{Far(r.d):0} м", Press0(watched.Contains(r.Id) ? "Остановить наблюдение" : "Начать наблюдение", () => { if (!watched.Remove(r.Id)) watched.Add(r.Id); Show(); }), Press0("Телепорт", () => Go(r.d)) })));
            head.Text = (S(info, "emission").Length > 0 ? "Выброс: " + S(info, "emission") : D(info, "emissionNext") > 0 ? "Следующий выброс: " + DateTimeOffset.FromUnixTimeMilliseconds((long)D(info, "emissionNext")).LocalDateTime.ToString("HH:mm") : "Выброс не запланирован") + $"     логов: {Rows("dens").Count()}     патрулей: {Rows("patrols").Count()}";
        }
        search.TextChanged += (_, _) => Show(); Window(title, 80, 60, 860, 520, Stack(Across(Press0("Поиск событий", () => { only = false; Show(); }), Press0("Список наблюдения", () => { only = true; Show(); })), head, search, table.View)); Every(title, 1, async () => { await Refresh(); if (known) Show(); });
    }

    // ---- Дебаггер патрулей ------------------------------------------------------------------------------------------------------------------
    void Patrols()
    {
        const string title = "Patrol Debugger"; string chosen = ""; var list = new StackPanel { Width = 230 }; var details = Words(""); var chart = new MapPanel(assets, (x, z) => _ = Do("teleport", ("x", x), ("z", z))) { Layers = new() }; var go = Press0("Телепорт", () => { foreach (var p in Rows("patrols")) if (S(p, "id") == chosen) { Go(p); return; } });
        void Show()
        {
            var all = Rows("patrols").ToList(); list.Children.Clear(); list.Children.Add(Words("Patrol Groups:", true)); if (all.Count == 0) list.Children.Add(new TextBlock { Text = "Сейчас патрулей нет. Они появляются на дорогах рядом с игроком.", TextWrapping = TextWrapping.Wrap, Margin = new Thickness(6) }); if (all.All(p => S(p, "id") != chosen)) { chosen = all.Count > 0 ? S(all[0], "id") : ""; if (all.Count > 0) chart.Look(D(all[0], "x"), D(all[0], "z"), 1.2); }
            foreach (var p in all) { var b = Press0($"#{S(p, "id")} {S(p, "name")} (alive: {D(p, "alive"):0})", () => { chosen = S(p, "id"); chart.Look(D(p, "x"), D(p, "z"), 1.2); Show(); }); b.HorizontalContentAlignment = HorizontalAlignment.Left; list.Children.Add(b); }
            chart.Layers.RemoveAll(l => l.Key == "route"); foreach (var p in all.Where(p => S(p, "id") == chosen)) { details.Text = $"Config ID: {S(p, "name")}     Used Road Graphs: {S(p, "roads")}     Active Patrols: {all.Count}     alive: {D(p, "alive"):0}     {Far(p):0} м"; chart.Layers.Add(new MapLayer("route", "Маршрут", Brushes.White) { Shape = p.GetProperty("route").EnumerateArray().Select(n => new Point(n[0].GetDouble(), n[1].GetDouble())).ToList(), Marks = { (D(p, "x"), D(p, "z"), S(p, "name")) } }); } if (all.Count == 0) details.Text = ""; if (known) chart.Use(info);
        }
        var body = new DockPanel(); DockPanel.SetDock(list, Dock.Left); body.Children.Add(list); body.Children.Add(chart); Window(title, 80, 50, Math.Max(760, ActualWidth * .6), 560, Stack(Across(go, details), body)); Every(title, 2, async () => { await Refresh(); if (known) Show(); });
    }

    // ---- Дебаггер пройденного пути (SHIFT + V) ---------------------------------------------------------------------------------------------
    readonly List<(double X, double Y, double Z, double Ms, double Dist)> track = new(); DispatcherTimer? recorder; DateTime trackStart; double period = 1; Action? trackChanged;
    double Total => track.Count == 0 ? 0 : track[^1].Dist;
    void Record()
    {
        if (recorder != null) { recorder.Stop(); recorder = null; Say($"Запись закончена: {Total:0} м"); trackChanged?.Invoke(); return; } track.Clear(); trackStart = DateTime.UtcNow; Say("Запись пути начата");
        recorder = new DispatcherTimer(DispatcherPriority.Background, Dispatcher) { Interval = TimeSpan.FromSeconds(period) }; recorder.Tick += async (_, _) => { try { var o = await api.Send("info"); double x = D(o, "x"), y = D(o, "y"), z = D(o, "z"), step = track.Count == 0 ? 0 : Math.Sqrt(Math.Pow(x - track[^1].X, 2) + Math.Pow(y - track[^1].Y, 2) + Math.Pow(z - track[^1].Z, 2)); if (track.Count == 0 || step > 1) track.Add((x, y, z, (DateTime.UtcNow - trackStart).TotalMilliseconds, Total + step)); trackChanged?.Invoke(); } catch (Exception e) when (Known(e)) { } }; recorder.Start(); trackChanged?.Invoke();
    }
    void Walked()
    {
        const string title = "Дебаггер пройденного пути"; var every = new TextBox { Text = N(period), Width = 60 }; var text = Words(""); var chart = new MapPanel(assets, (x, z) => _ = Do("teleport", ("x", x), ("z", z))) { Layers = new() }; Button start = null!;
        void Show() { start.Content = recorder != null ? "Закончить запись (SHIFT + V)" : "Начать запись (SHIFT + V)"; double s = track.Count == 0 ? 0 : track[^1].Ms / 1000; text.Text = $"Суммарная дистанция: {Total:0.0}     Суммарное время: {s:0.0} сек.     точек: {track.Count}"; chart.Layers.Clear(); chart.Layers.Add(new MapLayer("walk", "Путь", Brushes.DeepSkyBlue) { Shape = track.Select(p => new Point(p.X, p.Z)).ToList() }); if (track.Count > 0) chart.Look(track[^1].X, track[^1].Z, 0); if (known) chart.Use(info); }
        start = Press0("", () => { if (double.TryParse(every.Text.Replace(',', '.'), NumberStyles.Float, CultureInfo.InvariantCulture, out double p)) period = Compat.Clamp(p, .25, 60); Record(); });
        var save = Press0("Сохранить запись", () => { if (track.Count == 0) return; Directory.CreateDirectory(Out); string f = Path.Combine(Out, $"DistanceMetrics_{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}.csv"); File.WriteAllLines(f, track.Select(p => string.Join(",", new[] { p.X, p.Y, p.Z, Math.Round(p.Ms), p.Dist }.Select(N)))); Say("Сохранено: " + f); });
        var load = Press0("Загрузить запись", () => { var last = Directory.Exists(Out) ? new DirectoryInfo(Out).GetFiles("DistanceMetrics_*.csv").OrderByDescending(f => f.LastWriteTimeUtc).FirstOrDefault() : null; if (last == null) { Say("Сохранённых записей нет"); return; } track.Clear(); foreach (var l in File.ReadLines(last.FullName)) { var v = l.Split(',').Select(p => double.TryParse(p, NumberStyles.Float, CultureInfo.InvariantCulture, out double n) ? n : 0).ToArray(); if (v.Length >= 5) track.Add((v[0], v[1], v[2], v[3], v[4])); } Say("Загружено: " + last.Name); Show(); });
        trackChanged = () => { if (open.ContainsKey(title)) Show(); }; Show(); Window(title, 100, 60, 760, 520, Stack(Across(Words("Период обновления (в секундах)", true), every, start, load), Across(Press0("Скопировать краткую сводку", () => Copy(text.Text)), save, Press0("Очистить", () => { track.Clear(); Show(); })), text, chart));
    }

    // ---- Просмотр атласов ------------------------------------------------------------------------------------------------------------------
    async void Atlases()
    {
        const string title = "Atlas Viewer"; var names = await Names("assets", ".sheet.json"); if (names.Count == 0) return; var view = new AtlasView(Copy); var head = Words(""); var rows = names.Select(n => (n["assets/".Length..^".sheet.json".Length], new (string, Action)[] { ("Открыть", async () =>
        {
            if (await Config(n) is not { } o || !o.TryGetProperty("frames", out var frames)) return; string stem = Path.Combine(assets, n["assets/".Length..^".sheet.json".Length].Replace('/', Path.DirectorySeparatorChar)); string? file = new[] { ".ol", ".png.ol", ".png", ".dds" }.Select(e => stem + e).FirstOrDefault(File.Exists); var picture = file == null ? null : await Task.Run(() => Textures.Load(file, 4096));
            view.Show(picture, frames.EnumerateObject().Select(f => (f.Name, f.Value.GetProperty("frame"))).Select(f => (f.Name, new Rect(D(f.Item2, "x"), D(f.Item2, "y"), D(f.Item2, "w"), D(f.Item2, "h")))).ToList()); head.Text = $"Atlas: {n["assets/".Length..^".sheet.json".Length]} ({(picture == null ? "картинка не найдена" : picture.PixelWidth + "x" + picture.PixelHeight)}, {frames.EnumerateObject().Count()} icons)";
        }) }));
        var list = (FrameworkElement)List(rows); list.Width = 400; var body = new DockPanel(); DockPanel.SetDock(list, Dock.Left); body.Children.Add(list); body.Children.Add(Stack(head, new ScrollViewer { Content = view, HorizontalScrollBarVisibility = ScrollBarVisibility.Auto, VerticalScrollBarVisibility = ScrollBarVisibility.Auto })); Window(title, 40, 30, Math.Min(1200, Math.Max(800, ActualWidth * .75)), Math.Max(480, ActualHeight * .75), body);
    }

    // ---- Список звуков в ассетах -------------------------------------------------------------------------------------------------------------
    List<string>? sounds;
    async void Sounds()
    {
        const string title = "Отладчик звуков"; Say("Поиск звуков…"); sounds ??= await Task.Run(() => Directory.EnumerateFiles(assets, "*.ogg", SearchOption.AllDirectories).Select(f => Compat.Relative(assets, f).Replace('\\', '/')).OrderBy(f => f, StringComparer.Ordinal).ToList()); Say($"звуков: {sounds.Count}");
        Window(title, 90, 50, 800, 600, List(sounds.Select(f => (f, new (string, Action)[] { ("Запустить", () => { try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(Path.Combine(assets, f)) { UseShellExecute = true }); } catch (System.ComponentModel.Win32Exception) { Say("В Windows нет программы для .ogg"); } }), ("Скопировать имя и путь", () => Copy(f)) })), Words($"Assets OGG: {sounds.Count}. Показаны первые 400 по поиску; «Запустить» открывает файл в вашем проигрывателе.", true)));
    }

    // ---- Редактор регионов: the areas we have data for ------------------------------------------------------------------------------------------
    async void Regions()
    {
        const string title = "Regions Editor"; var layer = await AreaLayer(); if (layer == null) return; var rows = layer.Areas.Select(a => (a.Name + $"   вершин: {a.Points.Count}", new (string, Action)[] { ("Показать на карте", () => { MapWindow(); map!.Turn("areas", true); map!.Look(a.Points.Average(p => p.X), a.Points.Average(p => p.Y), .8); }), ("Скопировать", () => Copy("[" + string.Join(", ", a.Points.Select(p => $"[{N(p.X)}, {N(p.Y)}]")) + "]")), ("Телепортироваться", () => _ = Do("teleport", ("x", Math.Round(a.Points.Average(p => p.X), 1)), ("z", Math.Round(a.Points.Average(p => p.Y), 1)))) }));
        Window(title, 120, 70, 640, 480, List(rows, Words("Охраняемые зоны баз (stalker/protected_areas.json). Только просмотр.", true)));
    }
    async Task<MapLayer?> AreaLayer()
    {
        if (await Config("assets/stalker/protected_areas.json") is not { } o) return null; var l = new MapLayer("areas", "Регионы", Brushes.Yellow); foreach (var a in o.GetProperty("areas").EnumerateArray()) l.Areas.Add((S(a, "id"), a.GetProperty("polygon").EnumerateArray().Select(p => new Point(p[0].GetDouble(), p[1].GetDouble())).ToList())); return l;
    }
    /// <summary>Layers of the map window that come from the game's own configs; loaded once, all switched off at first.</summary>
    async Task LoadLayers(MapPanel panel)
    {
        if (await AreaLayer() is { } areas) panel.Add(areas);
        if (await Config("assets/bundle/savepoints.json") is { } points) { var l = new MapLayer("points", "Точки Сохранения", Brushes.LightGreen); foreach (var p in points.EnumerateArray()) if (p.TryGetProperty("respawn_position", out var at) && at.TryGetProperty("pos", out var v)) l.Marks.Add((v[0].GetDouble(), v[2].GetDouble(), S(p, "id"))); panel.Add(l); }
        if (await Config("assets/bundle/home_outposts.json") is { } posts) { var l = new MapLayer("posts", "Базы (аванпосты)", Brushes.Orange); foreach (var p in posts.EnumerateObject()) if (p.Value.ValueKind == JsonValueKind.Object && p.Value.TryGetProperty("spawnPos", out var at) && at.TryGetProperty("pos", out var v)) l.Marks.Add((v[0].GetDouble(), v[2].GetDouble(), p.Name)); panel.Add(l); }
        var roads = new MapLayer("roads", "Пути мутантов/нпс", Brushes.Violet); foreach (var f in await Names("assets/stalker/roads", ".json")) if (await Config(f) is { } r && r.TryGetProperty("nodes", out var nodes)) { var at = nodes.EnumerateArray().Select(n => new Point(n[0].GetDouble(), n[2].GetDouble())).ToList(); foreach (var e in r.GetProperty("edges").EnumerateArray()) { int a = e[0].GetInt32(), b = e[1].GetInt32(); if (a < at.Count && b < at.Count) roads.Lines.Add((at[a], at[b])); } if (at.Count > 0) roads.Marks.Add((at[0].X, at[0].Y, S(r, "id"))); } panel.Add(roads);
    }

    // ---- live values of the client, read only -------------------------------------------------------------------------------------------------
    void Inspect(string title, string method, object fields, params string[] more)
    {
        var search = new TextBox(); var table = new Grid0(0, 340); var rows = new List<(string Name, string Value)>(); var live = new CheckBox { Content = Words("обновлять каждую секунду"), IsChecked = true };
        void Show() => table.Fill(new[] { new object[] { "параметр", "значение" } }.Concat(rows.Where(r => (r.Name + " " + r.Value).Contains(search.Text, StringComparison.OrdinalIgnoreCase)).Take(300).Select(r => new object[] { r.Name, r.Value })));
        void Walk(string name, JsonElement o, int depth)
        {
            if (rows.Count > 4000 || depth > 12) return;
            if (o.ValueKind == JsonValueKind.Object) { foreach (var p in o.EnumerateObject()) Walk(name.Length == 0 ? p.Name : name + "." + p.Name, p.Value, depth + 1); }
            else if (o.ValueKind == JsonValueKind.Array) { if (o.GetArrayLength() is > 0 and <= 4 && o.EnumerateArray().All(v => v.ValueKind == JsonValueKind.Number)) rows.Add((name, string.Join("  ", o.EnumerateArray().Select(v => v.GetDouble().ToString("0.###", CultureInfo.InvariantCulture))))); else { int i = 0; foreach (var v in o.EnumerateArray()) { string tag = v.ValueKind == JsonValueKind.Object ? new[] { "definition", "effect", "name", "id", "label" }.Select(k => S(v, k)).FirstOrDefault(t => t.Length > 0) ?? "" : ""; Walk($"{name}[{i++}{(tag.Length > 0 ? " " + tag : "")}]", v, depth + 1); } } }
            else rows.Add((name, o.ValueKind == JsonValueKind.Null ? "—" : o.ToString()));
        }
        search.TextChanged += (_, _) => Show(); Window(title, 70, 50, 860, 560, Stack(Across(live, Press0("Скопировать всё", () => Copy(string.Join("\r\n", rows.Select(r => r.Name + "\t" + r.Value))))), search, table.View));
        Every(title, 1, async () => { if (live.IsChecked != true && rows.Count > 0) return; var next = new List<JsonElement?> { await client(method, fields) }; foreach (var m in more) next.Add(await client(m, new { })); rows.Clear(); if (next.All(n => n == null)) rows.Add(("клиент не ответил", "")); foreach (var n in next) if (n is { } o) Walk("", o, 0); Show(); });
    }
}

/// <summary>One layer of the map: points, closed areas, single lines and one route.</summary>
sealed class MapLayer
{
    public readonly string Key, Name; public readonly Brush Colour; public bool On = true; public readonly List<(double X, double Z, string Name)> Marks = new(); public readonly List<(string Name, List<Point> Points)> Areas = new(); public readonly List<(Point A, Point B)> Lines = new(); public List<Point> Shape = new();
    public MapLayer(string key, string name, Brush colour) { Key = key; Name = name; Colour = colour; }
}

/// <summary>An atlas picture with the outline of every icon; a click copies the icon's id.</summary>
sealed class AtlasView : FrameworkElement
{
    BitmapSource? picture; List<(string Name, Rect At)> cells = new(); Point mouse = new(-1, -1); readonly Action<string> copy; static readonly Pen Thin = new(new SolidColorBrush(Color.FromArgb(0x90, 0x42, 0x8F, 0xFA)), 1), Hot = new(Brushes.Orange, 2);
    public AtlasView(Action<string> copy) { this.copy = copy; HorizontalAlignment = HorizontalAlignment.Left; VerticalAlignment = VerticalAlignment.Top; }
    public void Show(BitmapSource? p, List<(string, Rect)> c) { picture = p; cells = c; double w = p?.PixelWidth ?? 0, h = p?.PixelHeight ?? 0; foreach (var (_, r) in c) { w = Math.Max(w, r.Right); h = Math.Max(h, r.Bottom); } Width = w; Height = h; InvalidateVisual(); }
    protected override void OnMouseMove(MouseEventArgs e) { mouse = e.GetPosition(this); InvalidateVisual(); }
    protected override void OnMouseLeave(MouseEventArgs e) { mouse = new(-1, -1); InvalidateVisual(); }
    protected override void OnMouseLeftButtonDown(MouseButtonEventArgs e) { foreach (var (n, r) in cells) if (r.Contains(e.GetPosition(this))) { copy(n); return; } }
    protected override void OnRender(DrawingContext d)
    {
        d.DrawRectangle(Brushes.Black, null, new Rect(0, 0, ActualWidth, ActualHeight)); if (picture != null) d.DrawImage(picture, new Rect(0, 0, picture.PixelWidth, picture.PixelHeight)); (string Name, Rect At)? hot = null; foreach (var c in cells) { d.DrawRectangle(null, Thin, c.At); if (c.At.Contains(mouse)) hot = c; }
        if (hot is not { } h) return; d.DrawRectangle(null, Hot, h.At); var t = new FormattedText($"{h.Name}\nUV: {h.At.X:0}, {h.At.Y:0}   Size: {h.At.Width:0}x{h.At.Height:0}\nPress LMB to copy id", CultureInfo.InvariantCulture, FlowDirection.LeftToRight, new Typeface("Tahoma"), 13, Brushes.White, 1); var p = new Point(Math.Max(0, Math.Min(mouse.X + 14, ActualWidth - t.Width - 10)), Math.Max(0, Math.Min(mouse.Y + 14, ActualHeight - t.Height - 8))); d.DrawRectangle(BarView.WindowFill, null, new Rect(p.X - 4, p.Y - 2, t.Width + 8, t.Height + 4)); d.DrawText(t, p);
    }
}
