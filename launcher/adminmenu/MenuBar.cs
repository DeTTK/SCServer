using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace AdminMenu;

/// <summary>The developer menu bar (Shift+Alt), arranged like the Java client's: Операции, Дебаггеры, Редакторы. Only tools that do something in the
/// Rust client are listed. Everything goes through chat commands on the server or the client's own control bridge.</summary>
sealed partial class BarView : Grid
{
    static Brush B(uint v) { var b = new SolidColorBrush(Color.FromArgb((byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v)); b.Freeze(); return b; }
    public static readonly Brush WindowFill = B(0xF00F0F0F), Title = B(0xFF294A7A), Press = B(0x66428FFA), PressHover = B(0xFF428FFA), Line = B(0xFF6E6E80), Text = B(0xFFFFFFFF), Soft = B(0xFFA0A0A0), FieldFill = B(0x8A294A7A), BarFill = B(0xFF242424);
    readonly Api api; readonly Func<string, object, Task<JsonElement?>> client; readonly string assets; readonly Canvas desk = new() { Background = Brushes.Transparent }; readonly Dictionary<string, Border> open = new(); readonly TextBlock status = new() { Foreground = Soft, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(12, 0, 0, 0) };
    readonly Button mode = new() { VerticalAlignment = VerticalAlignment.Center, Content = "Переключить режим на DEV (F7)" }; readonly TextBlock clock = new() { Foreground = Text, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(10, 0, 4, 0) }, weekday = new() { Foreground = Soft, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(4, 0, 10, 0) };
    /// <summary>The player allowed block editing with /blocks on; DEV mode is closed without it.</summary>
    bool Blocks => S(info, "blocks") is "True" or "true";
    /// <summary>DEV = the server's administrator mode: left click breaks blocks there.</summary>
    async void SwitchMode() { bool dev = known && S(info, "mode") == "ADMIN"; Run("/mode " + (dev ? "stalker" : "admin")); await Task.Delay(400); await Refresh(); }
    JsonElement info; bool known; public event Action? CloseRequested, ItemsRequested; readonly Menu menu = new() { Background = BarFill, Foreground = Text, FontSize = 14, FontFamily = new FontFamily("Tahoma") };
    public BarView(Api api, Func<string, object, Task<JsonElement?>> client, string assets)
    {
        this.api = api; this.client = client; this.assets = assets; Focusable = true; Background = new SolidColorBrush(Color.FromArgb(1, 0, 0, 0)); Resources.MergedDictionaries.Add(Style()); Resources["MenuHeight"] = 900.0; SizeChanged += (_, e) => Resources["MenuHeight"] = Math.Max(200, e.NewSize.Height - 50); RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto }); RowDefinitions.Add(new RowDefinition());
        var top = new StackPanel { Background = BarFill, Orientation = Orientation.Horizontal, Height = 26 }; TextElementDefaults(top);
        TextBlock Label(string s, Brush c, string? tip = null) => new() { Text = s, Foreground = c, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(10, 0, 10, 0), ToolTip = tip };
        menu.VerticalAlignment = VerticalAlignment.Center; mode.Click += (_, _) => SwitchMode(); var filters = new Menu { Background = BarFill, Foreground = Text, FontSize = 14, FontFamily = menu.FontFamily, VerticalAlignment = VerticalAlignment.Center };
        // the order of the original bar: title, four menus, mode button, feature flag and location filters, map export, clock
        foreach (var part in new UIElement[] { Label("Контрольная Панель Сталкрафта", Soft), menu, mode, filters, Label("Экспорт карты", Soft, "Это мод BSCPCRAFT для Java-клиента: он читает картинку из OpenGL. Карта та же самая, экспорт из Java-клиента подходит и здесь"), clock, weekday, status }) top.Children.Add(part);
        void Tick() { var now = DateTime.Now; clock.Text = now.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture); weekday.Text = now.DayOfWeek.ToString().ToUpperInvariant(); } Tick(); new System.Windows.Threading.DispatcherTimer(TimeSpan.FromMilliseconds(500), System.Windows.Threading.DispatcherPriority.Background, (_, _) => Tick(), Dispatcher).Start(); Children.Add(top); Children.Add(desk); SetRow(desk, 1); Build(); FilterMenus(filters);
        PreviewKeyDown += (_, e) => { var key = e.Key == Key.System ? e.SystemKey : e.Key; bool bar = key is Key.LeftAlt or Key.RightAlt && (Keyboard.Modifiers & ModifierKeys.Shift) != 0 || key is Key.LeftShift or Key.RightShift && (Keyboard.Modifiers & ModifierKeys.Alt) != 0; if (key == Key.F7) { SwitchMode(); e.Handled = true; } else if (key == Key.Escape || bar) { CloseRequested?.Invoke(); e.Handled = true; } else if (key is Key.LeftAlt or Key.RightAlt) e.Handled = true; };
    }
    static ResourceDictionary Style() => (ResourceDictionary)System.Windows.Markup.XamlReader.Parse("""
<ResourceDictionary xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">
 <Style TargetType="MenuItem"><Setter Property="Foreground" Value="White"/><Setter Property="Template"><Setter.Value><ControlTemplate TargetType="MenuItem">
  <Border x:Name="B" Background="Transparent" Padding="9,0" Height="26"><Grid><Grid.ColumnDefinitions><ColumnDefinition/><ColumnDefinition Width="Auto"/><ColumnDefinition Width="Auto"/></Grid.ColumnDefinitions>
   <ContentPresenter ContentSource="Header" VerticalAlignment="Center"/><TextBlock x:Name="K" Grid.Column="1" Text="{TemplateBinding InputGestureText}" Foreground="#FF808080" Margin="26,0,30,0" VerticalAlignment="Center"/>
   <Path x:Name="A" Grid.Column="2" Data="M0,0 L10,6 0,12 Z" Fill="White" Margin="18,0,0,0" VerticalAlignment="Center" Visibility="Collapsed"/>
   <Popup x:Name="PART_Popup" IsOpen="{Binding IsSubmenuOpen,RelativeSource={RelativeSource TemplatedParent}}" Placement="Right" AllowsTransparency="True" Focusable="False"><Border Background="#FF212426" BorderBrush="#FF484953" BorderThickness="1" CornerRadius="4" Padding="0,5"><ScrollViewer MaxHeight="{DynamicResource MenuHeight}" VerticalScrollBarVisibility="Auto"><ItemsPresenter/></ScrollViewer></Border></Popup></Grid></Border>
  <ControlTemplate.Triggers><Trigger Property="IsHighlighted" Value="True"><Setter TargetName="B" Property="Background" Value="#FF404040"/></Trigger><Trigger Property="IsSubmenuOpen" Value="True"><Setter TargetName="B" Property="Background" Value="#FF404040"/></Trigger>
   <Trigger Property="Role" Value="SubmenuHeader"><Setter TargetName="A" Property="Visibility" Value="Visible"/></Trigger><Trigger Property="Role" Value="TopLevelHeader"><Setter TargetName="PART_Popup" Property="Placement" Value="Bottom"/><Setter TargetName="K" Property="Visibility" Value="Collapsed"/></Trigger></ControlTemplate.Triggers></ControlTemplate></Setter.Value></Setter></Style>
 <Style TargetType="Button"><Setter Property="Foreground" Value="White"/><Setter Property="Margin" Value="2"/><Setter Property="Template"><Setter.Value><ControlTemplate TargetType="Button"><Border x:Name="B" Background="#FF424242" Padding="8,3"><ContentPresenter HorizontalAlignment="{TemplateBinding HorizontalContentAlignment}"/></Border><ControlTemplate.Triggers><Trigger Property="IsMouseOver" Value="True"><Setter TargetName="B" Property="Background" Value="#FF5F5F5F"/></Trigger></ControlTemplate.Triggers></ControlTemplate></Setter.Value></Setter></Style>
 <Style TargetType="TextBox"><Setter Property="Foreground" Value="White"/><Setter Property="CaretBrush" Value="White"/><Setter Property="Background" Value="#8A294A7A"/><Setter Property="BorderThickness" Value="0"/><Setter Property="Padding" Value="4,2"/><Setter Property="Margin" Value="2"/></Style>
 <Style TargetType="CheckBox"><Setter Property="Foreground" Value="White"/><Setter Property="Margin" Value="4,3"/></Style>
</ResourceDictionary>
""");

    // ---- menu: the rows of the Java client's own registry (menu.json, make_menu.py), wired to what does the same job in the Rust client -----
    sealed record Row(string Kind, string Menu, string Name, string Hotkey, string Keys, bool Hidden, string Cls, bool Default, List<string[]>? Options, string Why = "", List<string>? Whys = null);
    static readonly List<Row> Rows0 = JsonDocument.Parse(new StreamReader(typeof(BarView).Assembly.GetManifestResourceStream("menu.json")!).ReadToEnd()).RootElement.EnumerateArray().Select(ReadRow).ToList();
    static Row ReadRow(JsonElement o)
    {
        string T(string n) => o.TryGetProperty(n, out var v) ? v.GetString() ?? "" : ""; bool B(string n) => o.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.True; bool Has(string n, out JsonElement v) => o.TryGetProperty(n, out v) && v.ValueKind == JsonValueKind.Array;
        return new Row(T("kind"), T("menu"), T("name"), T("hotkey"), T("keys"), B("hidden"), T("cls"), B("default"), Has("options", out var a) ? a.EnumerateArray().Select(x => x.EnumerateArray().Select(y => y.GetString() ?? "").ToArray()).ToList() : null, T("why"), Has("whys", out var w) ? w.EnumerateArray().Select(x => x.GetString() ?? "").ToList() : null);
    }
    readonly Dictionary<string, Action> actions = new(); readonly Dictionary<string, Toggle> toggles = new(); FontFamily solid = new("Segoe UI Symbol"), regular = new("Segoe UI Symbol"); bool icons;
    /// <summary>A switch or a group: Read returns the keys that are on (null = not available now), Set changes one key.</summary>
    /// <summary>Only = the keys of a group that work; null = all of them.</summary>
    sealed record Toggle(Func<Task<HashSet<string>?>> Read, Func<string, bool, Task<bool>> Set, HashSet<string>? Only = null);
    static string Plain(string name) => new string(name.Where(c => c < 0xE000 || c >= 0xF900).ToArray()).Trim();
    /// <summary>Row text with the panel's Font Awesome icons and its check box (both fonts are read from the game folder).</summary>
    FrameworkElement Label(string name, bool? check, bool alive)
    {
        var t = new TextBlock { Foreground = alive ? Text : Soft }; if (check is { } on) t.Inlines.Add(new System.Windows.Documents.Run((icons ? on ? "\uf14a" : "\uf0c8" : on ? "☑" : "☐") + "   ") { FontFamily = regular });
        foreach (char c in name) if (c >= 0xE000 && c < 0xF900) { if (icons) t.Inlines.Add(new System.Windows.Documents.Run(c.ToString()) { FontFamily = solid }); } else if (t.Inlines.LastInline is System.Windows.Documents.Run r && r.Tag == null && r.FontFamily.Source == t.FontFamily.Source) r.Text += c; else t.Inlines.Add(new System.Windows.Documents.Run(c.ToString()));
        return t;
    }
    /// <summary>Rows whose action needs no window: their hotkeys work without opening the bar.</summary>
    static readonly HashSet<string> Quiet = new() { "Копировать позицию", "Получить патроны для оружия", "Переключить активный инвентарь", "Перезагрузить чанки" };
    Row? ByKeys(string keys) => Rows0.FirstOrDefault(r => !r.Hidden && r.Keys.Length > 0 && r.Keys == keys && (actions.ContainsKey(Plain(r.Name)) || toggles.ContainsKey(Plain(r.Name)) && r.Kind == "switch"));
    /// <summary>Shift with Ctrl+C copies the position as JSON; Shift+V records the walked path (both work without the bar, as in the original).</summary>
    public bool Knows(string keys) => keys is "340+341+67" or "340+86" || ByKeys(keys) != null;
    /// <summary>Runs the row with this hotkey; true = it opened a window, so the bar has to be shown.</summary>
    public async Task<bool> Hotkey(string keys)
    {
        if (keys == "340+341+67") { await Refresh(); CopyPosition(true); return false; } if (keys == "340+86") { Record(); return false; } if (ByKeys(keys) is not { } r) return false; string name = Plain(r.Name); await Refresh(); if (r.Kind == "switch") { var t = toggles[name]; if (await t.Read() is { } on) await t.Set(r.Name, !on.Contains(r.Name)); return false; } actions[name](); return !Quiet.Contains(name);
    }
    const string Missing = "В Rust-клиенте этого пока нет";
    /// <summary>Why a row is grey: B = drawn inside the engine, C = needs the studio's own files or servers (java-menu-items.tsv).</summary>
    static string Why(string category) => category switch { "B" => "Рисуется внутри движка: в Rust-клиенте этого нет", "C" => "Нужны серверы или файлы студии: без них инструмент пуст", _ => Missing };
    static string WhyRow(string id) => Why(Rows0.FirstOrDefault(r => Plain(r.Name) == id)?.Why ?? "");
    MenuItem Action(string name, string hotkey, string id, string? why = null) { bool ok = actions.TryGetValue(id, out var run); var m = new MenuItem { Header = Label(name, null, ok), InputGestureText = hotkey, ToolTip = ok ? null : why ?? WhyRow(id), StaysOpenOnClick = !ok }; if (ok) m.Click += (_, _) => run!(); return m; }
    MenuItem Check(string name, string hotkey, Toggle? t, string key, HashSet<string>? on, Action refresh, string? why = null)
    {
        bool ok = t != null && on != null && (t.Only == null || t.Only.Contains(key)); var m = new MenuItem { Header = Label(name, on?.Contains(key) ?? false, ok), InputGestureText = hotkey, ToolTip = ok ? null : why ?? Missing, StaysOpenOnClick = true };
        if (ok) m.Click += async (_, _) => { if (!await t!.Set(key, !on!.Contains(key))) Say("клиент не принял изменение"); refresh(); }; return m;
    }
    MenuItem Group(Row r)
    {
        toggles.TryGetValue(Plain(r.Name), out var t); var root = new MenuItem { Header = Label(r.Name, null, t != null), ToolTip = t == null ? Why(r.Whys?.FirstOrDefault() ?? "") : null }; string Reason(int i) => Why(r.Whys?.ElementAtOrDefault(i) ?? "");
        async void Fill() { var on = t == null ? null : await t.Read(); root.Items.Clear(); for (int i = 0; i < r.Options!.Count; i++) root.Items.Add(Check(r.Options[i][1], "", t, r.Options[i][0], on, Fill, Reason(i))); }
        for (int i = 0; i < r.Options!.Count; i++) root.Items.Add(Check(r.Options[i][1], "", null, r.Options[i][0], null, () => { }, Reason(i))); root.SubmenuOpened += (_, e) => { if (e.Source == root && t != null) Fill(); }; return root;
    }
    void Build()
    {
        string fonts = Path.Combine(assets, "gloomycore", "fonts"); if (File.Exists(Path.Combine(fonts, "fa-solid-900.ttf"))) { FontFamily Load(string file) { var g = new GlyphTypeface(new Uri(Path.Combine(fonts, file))); return new FontFamily(new Uri(fonts + Path.DirectorySeparatorChar), "./" + file + "#" + g.Win32FamilyNames.Values.First()); } solid = Load("fa-solid-900.ttf"); regular = Load("fa-regular-400.ttf"); icons = true; }
        Wire(); menu.Items.Clear(); MenuItem Top(string name) { var m = new MenuItem { Header = name }; menu.Items.Add(m); return m; } IEnumerable<Row> Of(string menuName, params string[] kinds) => Rows0.Where(r => !r.Hidden && r.Menu == menuName && kinds.Contains(r.Kind));
        var show = Top("Отображение"); show.SubmenuOpened += async (_, e) =>
        {
            if (e.Source != show) return; var switches = toggles.TryGetValue("", out var t) ? await t.Read() : null; void Again() { show.IsSubmenuOpen = false; }
            show.Items.Clear(); show.Items.Add(Check("Debug Log", "", null, "Debug Log", null, Again)); show.Items.Add(Profiler(toggles["Профайлер"], await toggles["Профайлер"].Read(), Again));
            foreach (var r in Of("DISPLAY", "checks", "choice")) show.Items.Add(Group(r)); foreach (var r in Of("DISPLAY", "switch")) { toggles.TryGetValue(Plain(r.Name), out var own); show.Items.Add(Check(r.Name, r.Hotkey, own, r.Name, own == null ? null : await own.Read(), Again, Why(r.Why))); }
        }; show.Items.Add(new MenuItem { Header = "…" });
        var debug = Top("Дебаггеры"); var net = new MenuItem { Header = Label("Network", null, actions.ContainsKey("Network")) }; net.Items.Add(Action("Network", "", "Network")); debug.Items.Add(net);
        foreach (var r in Of("DEBUGGER", "dropdown")) { var m = new MenuItem { Header = Label(r.Name, null, r.Options!.Any(o => actions.ContainsKey(o[1]))) }; for (int i = 0; i < r.Options!.Count; i++) m.Items.Add(Action(r.Options[i][1], "", r.Options[i][1], Why(r.Whys?.ElementAtOrDefault(i) ?? ""))); debug.Items.Add(m); } foreach (var r in Of("DEBUGGER", "action")) debug.Items.Add(Action(r.Name, r.Hotkey, Plain(r.Name)));
        var edit = Top("Редакторы"); foreach (var r in Of("EDITOR", "action")) edit.Items.Add(Action(r.Name, r.Hotkey, Plain(r.Name)));
        var run = Top("Операции"); foreach (var r in Of("OPERATION", "action")) run.Items.Add(Action(r.Name, r.Hotkey, Plain(r.Name)));
        // our own additions, below the original rows
        run.Items.Add(new Separator { Background = Line, Height = 1, Margin = new Thickness(6, 4, 6, 4) }); foreach (var n in new[] { "Скорость полёта и ходьбы", "Начать выброс", "Выброс через 1 минуту", "Остановить выброс" }) run.Items.Add(Action(n, "", n));
    }
    MenuItem Profiler(Toggle t, HashSet<string>? on, Action again) { var m = new MenuItem { Header = Label("Профайлер", null, on != null) }; foreach (var n in new[] { "CPU профайлер (in-game)", "GPU профайлер (in-game)", "Профайлер аллокаций (in-game)", "Tracy профайлер" }) m.Items.Add(Check(n, "", t, n, on, again, n.StartsWith("Tracy") ? "Нужна отдельная программа Tracy" : "Отдельного окна нет: память видна в окне профайлера")); return m; }
    void Wire()
    {
        actions["Копировать позицию"] = () => CopyPosition((Keyboard.Modifiers & ModifierKeys.Shift) != 0); WireTools();
        actions["Получить патроны для оружия"] = async () => await Do("ammo"); actions["Переключить активный инвентарь"] = SwitchMode;
        actions["Список комманд"] = Commands; actions["Группировки"] = Factions; actions["Карта"] = MapWindow; actions["Редактор погоды"] = Weather; actions["Редактор варпов"] = Warps; actions["Инвентарь торговца"] = Traders; actions["Редактор мутантов"] = Mutants; actions["Редактор предметов"] = () => ItemsRequested?.Invoke();
        actions["Начать выброс"] = () => Run("/ejection"); actions["Выброс через 1 минуту"] = () => Run("/ejection in 1"); actions["Остановить выброс"] = async () => await Do("ejectionStop");
        toggles["Технические объекты"] = new(async () =>
        {
            if (await client("dev.tools.get", new { key = "objectsDebugDisplay" }) is not { } r || !r.TryGetProperty("possibleValues", out var list)) return null; return list.EnumerateArray().Where(v => v.GetProperty("isEnabled").GetBoolean()).Select(v => v.GetProperty("name").GetString()!).ToHashSet();
        }, async (key, on) => await client("dev.tools.set", new { key = "objectsDebugDisplay", value = key, isEnabled = on }) != null);
    }
    void Factions() => Window("Группировки", 80, 60, 360, 300, List(new[] { ("stalker", "Сталкеры"), ("bandit", "Бандиты"), ("merc", "Наёмники"), ("freedom", "Заря"), ("duty", "Рубеж"), ("covenant", "Завет") }.Select(f => (f.Item2, new (string, Action)[] { ("Вступить", () => Run("/fraction " + f.Item1)) }))));
    void Say(string s) => status.Text = s;
    async void Run(string command) { try { await api.Send("command", ("text", command)); Say(command); } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); } }
    async Task Do(string action, params (string, object)[] f) { try { await api.Send(action, f); Say("готово"); } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); } }
    static bool Known(Exception e) => e is InvalidOperationException or System.Net.Http.HttpRequestException or TaskCanceledException or IOException;
    public async Task Refresh() { try { info = await api.Send("info"); known = true; map?.Use(info); FilterTitles(); mode.Content = "Переключить режим на " + (S(info, "mode") == "ADMIN" ? "GAME" : "DEV") + " (F7)"; mode.IsEnabled = Blocks || S(info, "mode") == "ADMIN"; mode.ToolTip = mode.IsEnabled ? null : "Закрыт: в режиме DEV левая кнопка ломает блоки. Открыть: /blocks on"; ToolTipService.SetShowOnDisabled(mode, true); Say($"{S(info, "player")}   x {D(info, "x"):0}  y {D(info, "y"):0}  z {D(info, "z"):0}   {Clock(D(info, "hour"))}   погода: {S(info, "weather")}" + (S(info, "emission").Length > 0 ? "   ВЫБРОС: " + S(info, "emission") : "")); } catch (Exception e) when (Known(e)) { Say("Ошибка: " + e.Message); } }
    static string Clock(double h) => $"{(int)h:00}:{(int)(h % 1 * 60):00}";
    public static string S(JsonElement o, string k) => o.TryGetProperty(k, out var v) ? v.ValueKind == JsonValueKind.String ? v.GetString()! : v.ToString() : ""; public static double D(JsonElement o, string k) => o.TryGetProperty(k, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetDouble() : 0;

    // ---- windows -----------------------------------------------------------------------------------------------------------------
    Border Window(string title, double x, double y, double w, double h, UIElement body)
    {
        if (open.TryGetValue(title, out var old)) { desk.Children.Remove(old); desk.Children.Add(old); return old; }
        var close = new Button { Content = "✕", Margin = new Thickness(0), Padding = new Thickness(0) }; var head = new DockPanel { Background = Title, LastChildFill = true }; DockPanel.SetDock(close, Dock.Right); head.Children.Add(close); head.Children.Add(new TextBlock { Text = title, Foreground = Text, Margin = new Thickness(8, 4, 8, 4), FontSize = 14 });
        var grip = new Thumb { Width = 14, Height = 14, HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Bottom, Cursor = Cursors.SizeNWSE, Opacity = .4 }; var grid = new Grid(); grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto }); grid.RowDefinitions.Add(new RowDefinition()); grid.Children.Add(head); grid.Children.Add(body); SetRow(body, 1); grid.Children.Add(grip); SetRow(grip, 1);
        var b = new Border { Background = WindowFill, BorderBrush = Line, BorderThickness = new Thickness(1), Width = w, Height = h, Child = grid }; TextElementDefaults(b); Canvas.SetLeft(b, x); Canvas.SetTop(b, y); desk.Children.Add(b); open[title] = b;
        close.Click += (_, _) => { desk.Children.Remove(b); open.Remove(title); if (title == "Карта") map = null; }; Point from = default; head.MouseLeftButtonDown += (_, e) => { if (e.OriginalSource is Button) return; from = e.GetPosition(b); head.CaptureMouse(); desk.Children.Remove(b); desk.Children.Add(b); head.CaptureMouse(); };
        head.MouseMove += (_, e) => { if (head.IsMouseCaptured) { var p = e.GetPosition(desk); Canvas.SetLeft(b, Math.Max(-w + 60, p.X - from.X)); Canvas.SetTop(b, Math.Max(0, p.Y - from.Y)); } }; head.MouseLeftButtonUp += (_, _) => head.ReleaseMouseCapture(); grip.DragDelta += (_, e) => { b.Width = Math.Max(240, b.Width + e.HorizontalChange); b.Height = Math.Max(140, b.Height + e.VerticalChange); }; return b;
    }
    static void TextElementDefaults(FrameworkElement e) { System.Windows.Documents.TextElement.SetForeground(e, Text); System.Windows.Documents.TextElement.SetFontFamily(e, new FontFamily("Tahoma")); System.Windows.Documents.TextElement.SetFontSize(e, 14); }
    /// <summary>A searchable list; every row = text plus buttons.</summary>
    static UIElement List(IEnumerable<(string Text, (string Name, Action Click)[] Buttons)> rows, UIElement? above = null)
    {
        var all = rows.ToList(); var panel = new StackPanel(); var search = new TextBox(); void Fill() { panel.Children.Clear(); foreach (var r in all.Where(r => r.Text.Contains(search.Text, StringComparison.OrdinalIgnoreCase)).Take(400)) { var line = new DockPanel(); for (int i = r.Buttons.Length - 1; i >= 0; i--) { var a = r.Buttons[i]; var b = new Button { Content = a.Name }; b.Click += (_, _) => a.Click(); DockPanel.SetDock(b, Dock.Right); line.Children.Add(b); } line.Children.Add(new TextBlock { Text = r.Text, Margin = new Thickness(6, 4, 6, 4), TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = r.Text }); panel.Children.Add(line); } }
        search.TextChanged += (_, _) => Fill(); Fill(); var dock = new DockPanel { Margin = new Thickness(6) }; if (above != null) { DockPanel.SetDock(above, Dock.Top); dock.Children.Add(above); } DockPanel.SetDock(search, Dock.Top); dock.Children.Add(search); dock.Children.Add(new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto }); return dock;
    }
    IEnumerable<JsonElement> Rows(string key) => known && info.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.Array ? v.EnumerateArray() : Enumerable.Empty<JsonElement>();
    static string N(double v) => v.ToString("0.##", CultureInfo.InvariantCulture);
    void Go(JsonElement o) => Run($"/tp {N(D(o, "x"))} {N(D(o, "y") + .5)} {N(D(o, "z"))}");
    void Reopen(string title, Action show) { if (open.Remove(title, out var b)) desk.Children.Remove(b); show(); }

    void Commands()
    {
        if (!known) return; var input = new TextBox(); var rows = info.GetProperty("commands").EnumerateObject().Select(c => (c.Name + "  " + c.Value.GetString(), new (string, Action)[] { ("Вставить", () => { input.Text = c.Name + " "; input.CaretIndex = input.Text.Length; input.Focus(); }), ("Выполнить", () => Run(c.Name)) })).ToList();
        input.KeyDown += (_, e) => { if (e.Key == Key.Enter && input.Text.StartsWith('/')) Run(input.Text.Trim()); }; Window("Список комманд", 60, 60, 640, 560, List(rows, input));
    }
    void Weather()
    {
        var root = new StackPanel { Margin = new Thickness(8) }; var minutes = new TextBox { Text = "10", Width = 60, HorizontalAlignment = HorizontalAlignment.Left }; var time = new Slider { Minimum = 0, Maximum = 24, Value = known ? D(info, "hour") : 12, Margin = new Thickness(4) }; var shown = new TextBlock { Text = Clock(time.Value) }; time.ValueChanged += (_, _) => shown.Text = Clock(time.Value); var set = new Button { Content = "Установить время" }; set.Click += (_, _) => Run("/time set " + (int)((time.Value + 18) % 24 * 1000));
        root.Children.Add(new TextBlock { Text = "Погода (минут):" }); root.Children.Add(minutes); var wrap = new WrapPanel();
        foreach (var (id, name) in new[] { ("auto", "Автоматически"), ("clear", "Ясно"), ("cloudy", "Облачно"), ("cloudy_rainy", "Пасмурно"), ("light_fog", "Лёгкий туман"), ("fog", "Густой туман"), ("light_rain", "Лёгкий дождь"), ("rain", "Дождь"), ("thunder", "Гроза"), ("snow", "Снежная буря"), ("storm", "Шторм"), ("electric_storm", "Электрошторм"), ("ejection", "Небо выброса") })
        { var b = new Button { Content = name }; b.Click += (_, _) => Run($"/weather {id} {(int.TryParse(minutes.Text, out int m) ? Compat.Clamp(m, 1, 1440) : 10) * 60}"); wrap.Children.Add(b); }
        root.Children.Add(wrap); root.Children.Add(new TextBlock { Text = "Время суток:", Margin = new Thickness(0, 10, 0, 0) }); root.Children.Add(time); root.Children.Add(shown); root.Children.Add(set); Window("Редактор погоды", 60, 60, 420, 330, root);
    }
    void Warps()
    {
        var name = new TextBox(); var save = new Button { Content = "Сохранить это место" }; save.Click += async (_, _) => { if (name.Text.Trim().Length == 0) return; await Refresh(); Run($"/warp set \"{name.Text.Trim().Replace("\"", "")}\" {N(D(info, "x"))} {N(D(info, "y"))} {N(D(info, "z"))}"); await Task.Delay(700); await Refresh(); Reopen("Редактор варпов", Warps); };
        var above = new DockPanel(); DockPanel.SetDock(save, Dock.Right); above.Children.Add(save); above.Children.Add(name); var rows = Rows("warps").Select(w => (S(w, "name") + $"   {D(w, "x"):0} {D(w, "y"):0} {D(w, "z"):0}", new (string, Action)[] { ("Перейти", () => Run($"/warp \"{S(w, "name")}\"")), ("Удалить", async () => { Run($"/warp delete \"{S(w, "name")}\""); await Task.Delay(700); await Refresh(); Reopen("Редактор варпов", Warps); }) })); Window("Редактор варпов", 90, 90, 520, 420, List(rows, above));
    }
    /// <summary>Trader NPCs of the living world. Placing and moving works at the player's position (chat command /trader), so a base can be corrected on foot.</summary>
    void Traders()
    {
        const string title = "Инвентарь торговца"; async void Edit(string command) { Run(command); await Task.Delay(1200); await Refresh(); Reopen(title, Traders); }
        var id = new TextBox { Width = 170, ToolTip = "id торговца, например supplier_duty" }; var name = new TextBox { Width = 170, ToolTip = "имя над головой" }; string Name() => name.Text.Trim();
        var near = known ? Rows("traders").OrderBy(Far).FirstOrDefault() : default; bool close = near.ValueKind == JsonValueKind.Object && Far(near) <= 15;
        var place = Across(Words("id", true), id, Words("имя", true), name, Press0("Поставить здесь", () => { if (id.Text.Trim().Length > 0) Edit($"/trader place {id.Text.Trim()} {Name()}".Trim()); }));
        var edit = Across(Words(close ? "Рядом: " + S(near, "name") : "Рядом (15 м) торговца нет", true)); if (close) { edit.Children.Add(Press0("Перенести сюда", () => Edit("/trader move"))); edit.Children.Add(Press0("Переименовать", () => { if (Name().Length > 0) Edit("/trader name " + Name()); })); edit.Children.Add(Press0("Убрать", () => Edit("/trader remove"))); }
        var above = new StackPanel(); above.Children.Add(place); above.Children.Add(edit);
        Window(title, 120, 70, 680, 560, List(Rows("traders").OrderBy(Far).Select(t => ($"{S(t, "name")}   {S(t, "kind")}   {Far(t):0} м", new (string, Action)[] { ("id", () => id.Text = S(t, "kind")), ("Перейти", () => Go(t)) })), above));
    }
    void Mutants()
    {
        var names = new Dictionary<string, string> { ["dog"] = "Слепой пёс", ["boar"] = "Кабан", ["flesh"] = "Плоть", ["snork"] = "Снорк", ["krovosos"] = "Кровосос", ["tushkan"] = "Тушкан" };
        var spawn = Rows("mutants").Select(m => m.GetString()!).Select(m => (names.GetValueOrDefault(m, m), new (string, Action)[] { ("Создать", () => Run("/mob " + m)), ("Мирный", () => Run("/mob " + m + " calm")) })); var dens = Rows("dens").OrderBy(d => Math.Pow(D(d, "x") - D(info, "x"), 2) + Math.Pow(D(d, "z") - D(info, "z"), 2)).Select(d => ("Логово: " + S(d, "name") + $"   {Math.Sqrt(Math.Pow(D(d, "x") - D(info, "x"), 2) + Math.Pow(D(d, "z") - D(info, "z"), 2)):0} м", new (string, Action)[] { ("Перейти", () => Go(d)) }));
        Window("Редактор мутантов", 150, 80, 520, 520, List(spawn.Concat(dens)));
    }
    MapPanel? map;
    void MapWindow() { if (map == null) { map = new MapPanel(assets, (x, z) => _ = Do("teleport", ("x", x), ("z", z))) { Copied = Copy }; if (known) map.Use(info); _ = LoadLayers(map); } Window("Карта", 40, 40, Math.Max(600, ActualWidth * .7), Math.Max(400, ActualHeight * .75), map.WithLayers()); }
    public void Demo(JsonElement data, string window) { info = data; known = true; Say("демо"); if (window == "menus") // all four menus side by side, drawn flat (a pop-up would appear on the screen)
        {
            double x = 4; foreach (MenuItem top in menu.Items) { if (top.Items.Count == 1) ((MenuItem)top).RaiseEvent(new RoutedEventArgs(MenuItem.SubmenuOpenedEvent, top)); var rows = top.Items.Cast<object>().ToList(); top.Items.Clear(); var box = new StackPanel(); foreach (UIElement r in rows) box.Children.Add(r); var b = new Border { Child = box, Background = B(0xFF212426), BorderBrush = B(0xFF484953), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(4), Padding = new Thickness(0, 5, 0, 5) }; TextElementDefaults(b); Canvas.SetLeft(b, x); desk.Children.Add(b); b.Measure(new Size(2000, 2000)); x += b.DesiredSize.Width + 8; }
            return;
        } if (window == "map") MapWindow(); if (window == "weather") Weather(); if (window == "commands") Commands(); if (window == "events") EventsWindow(); if (window == "patrols") Patrols(); if (window == "walk") { for (int i = 0; i < 40; i++) track.Add((D(info, "x") + i * 4, 65, D(info, "z") + Math.Sin(i / 4.0) * 20, i * 1000, i * 4.6)); Walked(); } if (window == "mutants") Mutants(); if (window == "all") { MapWindow(); Weather(); Canvas.SetLeft(open["Редактор погоды"], ActualWidth - 440); Traders(); Canvas.SetLeft(open["Инвентарь торговца"], ActualWidth - 580); Canvas.SetTop(open["Инвентарь торговца"], 400); } }
    public async Task Preload() { if (map != null) await map.Loaded(); }
}

/// <summary>World map from the game's own PDA tiles (512 blocks each). Drag = move, wheel = zoom, double click = teleport there.</summary>
sealed partial class MapPanel : FrameworkElement
{
    readonly string folder; readonly Action<double, double> go; readonly Dictionary<(int, int), BitmapSource?> tiles = new(); double cx = 0, cz = -1500, scale = .12; Point from; double fx, fz; bool drag, placed; JsonElement info; bool known; Point mouse; readonly List<Task> loads = new();
    static readonly Typeface Font = new("Tahoma"); static readonly Brush Back = Brushes.Black, Trader = new SolidColorBrush(Color.FromRgb(0xFF, 0xC8, 0x40)), Den = new SolidColorBrush(Color.FromRgb(0xE0, 0x50, 0x40)), Warp = new SolidColorBrush(Color.FromRgb(0x60, 0xC0, 0xFF));
    public MapPanel(string assets, Action<double, double> go) { folder = Path.Combine(assets, "pda", "map"); this.go = go; ClipToBounds = true; }
    public void Use(JsonElement o) { info = o; known = true; if (!placed) { cx = BarView.D(o, "x"); cz = BarView.D(o, "z"); scale = .35; placed = true; } InvalidateVisual(); }
    public Task Loaded() => Task.WhenAll(loads.ToArray());
    Point At(double x, double z) => new(ActualWidth / 2 + (x - cx) * scale, ActualHeight / 2 + (z - cz) * scale); (double X, double Z) World(Point p) => (cx + (p.X - ActualWidth / 2) / scale, cz + (p.Y - ActualHeight / 2) / scale);
    protected override void OnMouseLeftButtonDown(MouseButtonEventArgs e) { if (e.ClickCount == 2) { var w = World(e.GetPosition(this)); go(Math.Round(w.X, 1), Math.Round(w.Z, 1)); return; } from = e.GetPosition(this); fx = cx; fz = cz; drag = true; CaptureMouse(); }
    protected override void OnMouseLeftButtonUp(MouseButtonEventArgs e) { drag = false; ReleaseMouseCapture(); }
    protected override void OnMouseMove(MouseEventArgs e) { mouse = e.GetPosition(this); if (drag) { cx = fx - (mouse.X - from.X) / scale; cz = fz - (mouse.Y - from.Y) / scale; } InvalidateVisual(); }
    protected override void OnMouseWheel(MouseWheelEventArgs e) { var p = e.GetPosition(this); var w = World(p); scale = Compat.Clamp(scale * (e.Delta > 0 ? 1.25 : .8), .03, 6); cx = w.X - (p.X - ActualWidth / 2) / scale; cz = w.Z - (p.Y - ActualHeight / 2) / scale; InvalidateVisual(); }
    BitmapSource? Tile(int x, int z) { if (tiles.TryGetValue((x, z), out var t)) return t; tiles[(x, z)] = null; string f = Path.Combine(folder, $"r.{x}.{z}.ol"), bar = Path.Combine(folder + "-new_bar", $"r.{x}.{z}.ol"); if (File.Exists(bar)) f = bar; if (File.Exists(f)) loads.Add(Task.Run(() => Textures.Load(f, 512)).ContinueWith(r => Dispatcher.Invoke(() => { tiles[(x, z)] = r.Result; InvalidateVisual(); }))); return null; }
    protected override void OnRender(DrawingContext d)
    {
        d.DrawRectangle(Back, null, new Rect(0, 0, ActualWidth, ActualHeight)); var a = World(new Point(0, 0)); var b = World(new Point(ActualWidth, ActualHeight));
        for (int z = (int)Math.Floor(a.Z / 512); z <= Math.Floor(b.Z / 512); z++) for (int x = (int)Math.Floor(a.X / 512); x <= Math.Floor(b.X / 512); x++) if (Tile(x, z) is { } t) { var p = At(x * 512, z * 512); var q = At(x * 512 + 512, z * 512 + 512); d.DrawImage(t, new Rect(Math.Floor(p.X), Math.Floor(p.Y), Math.Ceiling(q.X) - Math.Floor(p.X), Math.Ceiling(q.Y) - Math.Floor(p.Y))); }
        FormattedText T(string s, double size) => new(s, CultureInfo.InvariantCulture, FlowDirection.LeftToRight, Font, size, Brushes.White, 1.0);
        void Marks(string key, Brush brush, double r) { if (!known || !info.TryGetProperty(key, out var list)) return; foreach (var o in list.EnumerateArray()) { var p = At(BarView.D(o, "x"), BarView.D(o, "z")); if (p.X < -20 || p.Y < -20 || p.X > ActualWidth + 20 || p.Y > ActualHeight + 20) continue; d.DrawEllipse(brush, new Pen(Brushes.Black, 1), p, r, r); if (scale > .5 || (p - mouse).Length < 9) { var t = T(BarView.S(o, "name"), 12); d.DrawRectangle(BarView.WindowFill, null, new Rect(p.X + 7, p.Y - 8, t.Width + 6, 16)); d.DrawText(t, new Point(p.X + 10, p.Y - 8)); } } }
        DrawLayers(d, T); if (Shown("dens")) Marks("dens", Den, 5); if (Shown("warps")) Marks("warps", Warp, 5); if (Shown("traders")) Marks("traders", Trader, 4); if (Shown("patrols")) Marks("patrols", Brushes.White, 5);
        if (known) { var p = At(BarView.D(info, "x"), BarView.D(info, "z")); double yaw = BarView.D(info, "yaw"); d.PushTransform(new RotateTransform(yaw + 180, p.X, p.Y)); var g = new StreamGeometry(); using (var c = g.Open()) { c.BeginFigure(new Point(p.X, p.Y - 10), true, true); c.LineTo(new Point(p.X + 7, p.Y + 8), true, false); c.LineTo(new Point(p.X, p.Y + 4), true, false); c.LineTo(new Point(p.X - 7, p.Y + 8), true, false); } d.DrawGeometry(Brushes.Orange, new Pen(Brushes.Black, 1), g); d.Pop(); }
        var w = World(mouse); var line = T($"x {w.X:0}  z {w.Z:0}    двойной клик — телепорт, колесо — масштаб, правая кнопка — копировать координаты", 12); d.DrawRectangle(BarView.WindowFill, null, new Rect(0, ActualHeight - 20, line.Width + 12, 20)); d.DrawText(line, new Point(6, ActualHeight - 18));
    }
}
