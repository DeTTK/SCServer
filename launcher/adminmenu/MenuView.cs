using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace AdminMenu;

/// <summary>The admin item menu, laid out with the coordinates of the original screen.
/// One unit = one pixel of the original interface.</summary>
sealed class MenuView : Canvas
{
    const int Rows = 14; // hotbar length and row length of the slot grid
    static readonly Typeface Font = new(new FontFamily("Tahoma"), FontStyles.Normal, FontWeights.Normal, FontStretches.Normal);
    static Brush B(uint argb) { var b = new SolidColorBrush(Color.FromArgb((byte)(argb >> 24), (byte)(argb >> 16), (byte)(argb >> 8), (byte)argb)); b.Freeze(); return b; }
    static readonly Brush Shade = B(0x77000000), Plate = B(0xF0222222), PlateHover = B(0xF0343434), PlateEdge = B(0xF0191919), SlotEdge = B(0x55DDDDDD), Hover = B(0x55DDDDDD), GapFill = B(0x552D2D2D), GapEdge = B(0x66AAAAAA),
        GapText = B(0xFFE5E5E5), GapCount = B(0xFFD0D0D0), White = B(0xFFFFFFFF), Yellow = B(0xFFFFFF00), Orange = B(0xFFFF9853), EventEdge = B(0xFFFF2D2D), EventFill = B(0x66000000), EventText = B(0xFFFF7A7A), Bracket = B(0xFFC8C8C8), TipFill = B(0xF0141414), Dim = B(0xFF9A9A9A), Error = B(0xFFFF6A5A);

    public readonly ItemTable Items; public MenuState State = new(); readonly Action<string, (string, object)[]> act;
    readonly HashSet<string> types = new(); readonly List<Button> buttons = new(); List<(Item? Item, int From, int To)> list = new(); int first; Point mouse = new(-1, -1);
    readonly TextBox hotbar, icons, amount, search; Cell? cursor; public string Status = ""; public bool StatusBad; public event Action? CloseRequested; public event Action<double>? HotbarScaleChanged;
    sealed record Button(Rect Area, string Text, Func<Brush> Color, Action Click, Func<bool>? Visible = null);

    public MenuView(ItemTable items, Action<string, (string, object)[]> act)
    {
        Items = items; this.act = act; Focusable = true; Background = Brushes.Transparent; SnapsToDevicePixels = true; TextOptions.SetTextFormattingMode(this, TextFormattingMode.Display);
        hotbar = Field("2.5"); icons = Field("1.0"); amount = Field("1"); search = Field("");
        hotbar.TextChanged += (_, _) => { if (Number(hotbar.Text, out double v)) HotbarScaleChanged?.Invoke(v); };
        icons.TextChanged += (_, _) => InvalidateVisual(); search.TextChanged += (_, _) => Refilter();
        SizeChanged += (_, _) => Arrange(); Refilter();
    }
    TextBox Field(string text)
    {
        var t = new TextBox { Text = text, FontFamily = new FontFamily("Tahoma"), FontSize = 15, Foreground = White, Background = Brushes.Transparent, BorderThickness = new Thickness(0), CaretBrush = White, Padding = new Thickness(6, 0, 6, 0), VerticalContentAlignment = VerticalAlignment.Center };
        t.PreviewKeyDown += (_, e) => { if (e.Key == Key.Escape) { CloseRequested?.Invoke(); e.Handled = true; } else if (e.Key == Key.Enter) { Focus(); e.Handled = true; } };
        Children.Add(t); return t;
    }
    static bool Number(string s, out double v) => double.TryParse(s.Replace(',', '.'), NumberStyles.Float, CultureInfo.InvariantCulture, out v) && v is >= .25 and <= 8;

    // ---- layout ----------------------------------------------------------------------------------------------------------------
    double W => ActualWidth; double H => ActualHeight;
    double PanelWidth => W <= 900 ? 650 : Math.Floor(W / 2); double PanelX => W - PanelWidth; double PanelH => Math.Max(0, H - 100);
    double IconScale => Number(icons.Text, out double v) ? v : 1; double Pitch => 34 * IconScale;
    int Columns => Math.Max(1, (int)(PanelWidth / Pitch)); int Lines => Math.Max(1, (int)(PanelH / Pitch)); int PageSize => Columns * Lines;
    /// <summary>The original moves the options down when the window is small.</summary>
    double OptionsY => W < 1366 || H < 840 ? 140 : 20;
    Point SearchAt => new(PanelX + Math.Floor(PanelWidth / 2) - 100, H - 45);
    Rect SlotRect(int i) => new(200 + i % Rows * 34, 400 - i / Rows * 34 + (i < Rows ? 10 : 0), 32, 32);
    Rect ItemRect(int n) { double x = PanelX + PanelWidth % Pitch, y = PanelH % Pitch; return new(Math.Floor(x + n % Columns * Pitch), Math.Floor(y + n / Columns * Pitch), Math.Floor(32 * IconScale), Math.Floor(32 * IconScale)); }

    void Arrange()
    {
        void Put(TextBox t, double x, double y, double w, double h) { SetLeft(t, x); SetTop(t, y); t.Width = w; t.Height = h; }
        double ox = PanelX - 100, oy = OptionsY; Put(hotbar, ox, oy, 70, 30); Put(icons, ox, oy + 40, 70, 30); Put(amount, ox, oy + 80, 70, 30); Put(search, SearchAt.X, SearchAt.Y, 300, 40);
        buttons.Clear(); int k = 0;
        foreach (var c in ItemTable.Categories)
        {
            var area = new Rect(5 + k % 5 * 125, 5 + k / 5 * 40, 120, 35); k++;
            buttons.Add(new(area, c.Name, () => c.Types.All(types.Contains) ? Yellow : White, () => { if (c.Types.All(types.Contains)) types.ExceptWith(c.Types); else types.UnionWith(c.Types); Refilter(); }));
        }
        string[] times = { "Рассвет", "Полдень", "Сумерки", "Полночь" };
        for (int i = 0; i < 4; i++) { int n = i; buttons.Add(new(new Rect(5 + i * 125, 90, 120, 35), times[i], () => Orange, () => act("time", new (string, object)[] { ("index", n) }))); }
        buttons.Add(new(new Rect(505, 90, 120, 35), "Выкл. выброс", () => Orange, () => act("ejectionStop", Array.Empty<(string, object)>())));
        for (int i = 0; i < 5; i++)
        {
            int n = i; var at = new Rect(5, 150 + 50 * i, 120, 35);
            buttons.Add(new(at, "", () => White, () => act(State.Sets.Contains(n) ? "load" : "save", new (string, object)[] { ("set", n) })) { });
            buttons.Add(new(new Rect(130, at.Y, 35, 35), "X", () => White, () => act("remove", new (string, object)[] { ("set", n) }), () => State.Sets.Contains(n)));
        }
        buttons.Add(new(new Rect(SearchAt.X - 45, SearchAt.Y, 40, 40), "<", () => White, () => Page(-1))); buttons.Add(new(new Rect(SearchAt.X + 305, SearchAt.Y, 40, 40), ">", () => White, () => Page(1)));
        InvalidateVisual();
    }
    void Refilter() { list = Items.Filter(search.Text, types); first = 0; InvalidateVisual(); }
    void Page(int step)
    {
        int size = PageSize, was = first; first += step * size; if (first >= list.Count) first = 0; if (first < 0) first = was > 0 ? 0 : Math.Max(0, (list.Count - 1) / size * size); InvalidateVisual();
    }
    public void Opened() { cursor = null; Status = ""; mouse = new(-1, -1); Focus(); InvalidateVisual(); }
    public void SelectCategory(string name) { foreach (var c in ItemTable.Categories) if (c.Name == name) types.UnionWith(c.Types); Refilter(); }
    public void SetSearch(string s) => search.Text = s; public void MouseAt(Point p) { mouse = p; InvalidateVisual(); }

    // ---- input -----------------------------------------------------------------------------------------------------------------
    int SlotAt(Point p) { for (int i = 0; i < 84; i++) if (SlotRect(i).Contains(p)) return i; return -1; }
    int ItemAt(Point p) { if (p.X < PanelX || p.Y >= PanelH) return -1; for (int n = 0; n < PageSize && first + n < list.Count; n++) if (ItemRect(n).Contains(p)) return first + n; return -1; }
    protected override void OnMouseMove(MouseEventArgs e) { mouse = e.GetPosition(this); InvalidateVisual(); }
    protected override void OnMouseWheel(MouseWheelEventArgs e) { if (mouse.X >= PanelX && mouse.Y < PanelH) Page(e.Delta > 0 ? -1 : 1); }
    protected override void OnMouseDown(MouseButtonEventArgs e)
    {
        if (e.Source is TextBox) return; Focus(); var p = e.GetPosition(this); int button = e.ChangedButton switch { MouseButton.Left => 0, MouseButton.Right => 1, MouseButton.Middle => 2, _ => -1 }; if (button < 0) return; e.Handled = true;
        if (button == 0) foreach (var b in buttons) if ((b.Visible == null || b.Visible()) && b.Area.Contains(p)) { b.Click(); InvalidateVisual(); return; }
        int item = ItemAt(p); if (item >= 0)
        {
            if (list[item].Item is { } it && button <= 1) { int n = 0; if (button == 1 && (!int.TryParse(amount.Text, out n) || n < 1)) { Say("Число предметов должно быть больше 0", true); return; } act("give", new (string, object)[] { ("id", it.Id), ("count", Math.Min(n, 10000)) }); }
            return;
        }
        int slot = SlotAt(p); if (slot >= 0) { SlotClick(slot, button); return; }
        cursor = null; InvalidateVisual(); // the original drops the held stack when clicking outside
    }
    public void Say(string text, bool bad) { Status = text; StatusBad = bad; InvalidateVisual(); }
    void Set(int slot, Cell? c) { State.Slots[slot] = c == null ? null : new Cell { Slot = slot, Id = c.Id, Count = c.Count, Raw = c.Raw }; if (c == null) act("slot", new (string, object)[] { ("slot", slot) }); else act("slot", new (string, object)[] { ("slot", slot), ("raw", c.Raw), ("count", c.Count) }); }
    static Cell With(Cell c, int count) => new() { Id = c.Id, Count = count, Raw = c.Raw };
    /// <summary>Left: pick up, put down or swap; Shift+left: move between hotbar and grid; right: take half / put one; middle: copy.</summary>
    void SlotClick(int slot, int button)
    {
        var here = State.Slots[slot]; bool same = here != null && cursor != null && here.Id == cursor.Id && here.Raw.Length == cursor.Raw.Length && here.Count > 0 && Stackable(here.Id);
        if (button == 2) { if (here != null) cursor = With(here, here.Count); }
        else if (button == 1)
        {
            if (here != null && cursor == null) { int half = here.Count / 2; if (half > 0) { cursor = With(here, half); Set(slot, With(here, here.Count - half)); } else { cursor = here; Set(slot, null); } }
            else if (cursor != null && (here == null || same)) { Set(slot, With(here ?? cursor, (here?.Count ?? 0) + 1)); cursor = cursor.Count > 1 ? With(cursor, cursor.Count - 1) : null; }
        }
        else if (cursor == null && here != null && (Keyboard.Modifiers & ModifierKeys.Shift) != 0)
        {
            int from = slot < Rows ? Rows : 0, to = slot < Rows ? 84 : Rows; for (int i = from; i < to; i++) if (State.Slots[i] == null) { Set(i, here); Set(slot, null); break; }
        }
        else if (same) { Set(slot, With(here!, Math.Min(65535, here!.Count + cursor!.Count))); cursor = null; }
        else { var held = cursor; cursor = here; if (held != null || here != null) Set(slot, held); }
        InvalidateVisual();
    }
    bool Stackable(int id) => Items.ById.TryGetValue(id, out var it) && it.Type is not ("weapon" or "armor" or "backpack" or "melee_weapon" or "artefakt");
    protected override void OnKeyDown(KeyEventArgs e)
    {
        if (e.OriginalSource is TextBox) return;
        if (e.Key is Key.Escape or Key.I) { CloseRequested?.Invoke(); e.Handled = true; return; }
        if (e.Key is >= Key.D1 and <= Key.D9 && SlotAt(mouse) is var s and >= 0) { int n = e.Key - Key.D1; if (n != s) { var a = State.Slots[s]; var b = State.Slots[n]; if (a != null || b != null) { Set(n, a); Set(s, b); } } e.Handled = true; InvalidateVisual(); }
    }

    // ---- drawing ---------------------------------------------------------------------------------------------------------------
    FormattedText T(string s, double size, Brush c, double max = 0) { var t = new FormattedText(s, CultureInfo.GetCultureInfo("ru-RU"), FlowDirection.LeftToRight, Font, size, c, 1.0) { }; if (max > 0) t.MaxTextWidth = max; return t; }
    void Mid(DrawingContext d, string s, double size, Brush c, double x, double y) { var t = T(s, size, c); d.DrawText(t, new Point(Math.Round(x - t.Width / 2), Math.Round(y - t.Height / 2))); }
    static void Edge(DrawingContext d, Brush b, Rect r) { d.DrawRectangle(b, null, new Rect(r.X, r.Y, r.Width, 1)); d.DrawRectangle(b, null, new Rect(r.X, r.Bottom - 1, r.Width, 1)); d.DrawRectangle(b, null, new Rect(r.X, r.Y + 1, 1, r.Height - 2)); d.DrawRectangle(b, null, new Rect(r.Right - 1, r.Y + 1, 1, r.Height - 2)); }
    void DrawPlate(DrawingContext d, Rect r, bool hover, bool notch)
    {
        d.DrawRectangle(hover ? PlateHover : Plate, null, r);
        if (notch) foreach (bool right in new[] { false, true })
        {
            double x = right ? r.Right : r.X, s = right ? -1 : 1; var g = new StreamGeometry(); using (var c = g.Open()) { c.BeginFigure(new Point(x, r.Y + 3), true, true); c.PolyLineTo(new[] { new Point(x + 5 * s, r.Y + 3), new Point(x + 9 * s, r.Y + 8), new Point(x + 9 * s, r.Bottom - 8), new Point(x + 5 * s, r.Bottom - 3), new Point(x, r.Bottom - 3) }, false, false); }
            d.DrawGeometry(PlateEdge, null, g);
        }
        foreach (var (cx, cy, sx, sy) in new[] { (r.X, r.Y, 1, 1), (r.Right, r.Y, -1, 1), (r.X, r.Bottom, 1, -1), (r.Right, r.Bottom, -1, -1) })
        { d.DrawRectangle(Bracket, null, new Rect(sx > 0 ? cx : cx - 5, sy > 0 ? cy : cy - 1, 5, 1)); d.DrawRectangle(Bracket, null, new Rect(sx > 0 ? cx : cx - 1, sy > 0 ? cy : cy - 5, 1, 5)); }
    }
    public static void Picture(DrawingContext d, ItemTable items, Item it, Rect r)
    {
        if (items.Image(it.Back) is { } back) d.DrawImage(back, r);
        if (items.Image(it.Texture) is { } p) { double k = Math.Min(r.Width / p.PixelWidth, r.Height / p.PixelHeight), w = p.PixelWidth * k, h = p.PixelHeight * k; d.DrawImage(p, new Rect(r.X + (r.Width - w) / 2, r.Y + (r.Height - h) / 2, w, h)); }
    }
    void DrawItem(DrawingContext d, Item it, Rect r)
    {
        Picture(d, Items, it, r);
        if (it.Texture == null || Items.Image(it.Texture) == null && !Items.HasImage(it)) { d.DrawRectangle(GapFill, null, r); var t = T(it.Id.ToString(), Math.Max(8, 9 * IconScale), Dim); d.DrawText(t, new Point(r.X + (r.Width - t.Width) / 2, r.Y + (r.Height - t.Height) / 2)); }
        if (it.Id is >= 9000 and <= 9999) Edge(d, EventEdge, r);
    }
    protected override void OnRender(DrawingContext d)
    {
        base.OnRender(d); if (W < 10) return; d.DrawRectangle(Shade, null, new Rect(0, 0, W, H));
        for (int i = 0; i < 84; i++)
        {
            var r = SlotRect(i); if (State.Slots[i] is { } c && Items.ById.TryGetValue(c.Id, out var it)) { Picture(d, Items, it, r); Count(d, c.Count, r); if (it.Id is >= 9000 and <= 9997) { d.DrawRectangle(EventFill, null, r); Mid(d, "Ивентовое", 7, EventText, r.X + 16, r.Y + 16); } }
            if (r.Contains(mouse)) d.DrawRectangle(Hover, null, r); Edge(d, SlotEdge, r);
        }
        for (int n = 0; n < PageSize && first + n < list.Count; n++)
        {
            var r = ItemRect(n); var e = list[first + n];
            if (e.Item == null)
            {
                d.DrawRectangle(GapFill, null, r); Edge(d, GapEdge, r); var lines = e.From == e.To ? new[] { "[" + e.From + "]", "(1)" } : new[] { "[" + e.From + "-", "-" + e.To + "]", "(" + (e.To - e.From + 1) + ")" };
                double y = r.Y + (r.Height - 15 * lines.Length) / 2 + 7.5; for (int k = 0; k < lines.Length; k++, y += 15) Mid(d, lines[k], 13, k == lines.Length - 1 ? GapCount : GapText, r.X + r.Width / 2, y);
            }
            else { DrawItem(d, e.Item, r); if (r.Contains(mouse)) d.DrawRectangle(Hover, null, r); }
        }
        foreach (var b in buttons) if (b.Visible == null || b.Visible()) { DrawPlate(d, b.Area, b.Area.Contains(mouse), true); Mid(d, b.Text.Length > 0 ? b.Text : SetName(b.Area), 15, b.Color(), b.Area.X + b.Area.Width / 2, b.Area.Y + b.Area.Height / 2); }
        foreach (var t in new[] { hotbar, icons, amount, search }) DrawPlate(d, new Rect(GetLeft(t), GetTop(t), t.Width, t.Height), false, false);
        void Label(string s, TextBox t) { var f = T(s, 15, White); d.DrawText(f, new Point(GetLeft(t) - 10 - f.Width, GetTop(t) + (t.Height - f.Height) / 2)); }
        Label("Скейл хотбара", hotbar); Label("Скейл иконок", icons); Label("Выдать предметов (ПКМ)", amount);
        int size = PageSize, pages = (list.Count + size - 1) / size; Mid(d, (pages == 0 ? 0 : first / size + 1) + " / " + pages, 15, White, SearchAt.X + 150, SearchAt.Y - 13);
        if (Status.Length > 0) { var t = T(Status, 15, StatusBad ? Error : White, Math.Max(100, PanelX - 40)); d.DrawText(t, new Point(5, H - 10 - t.Height)); }
        if (cursor != null && Items.ById.TryGetValue(cursor.Id, out var held)) { var r = new Rect(mouse.X - 16, mouse.Y - 16, 32, 32); Picture(d, Items, held, r); Count(d, cursor.Count, r); }
        else Tip(d);
    }
    string SetName(Rect area) { int n = (int)Math.Round((area.Y - 150) / 50); return (State.Sets.Contains(n) ? "Загрузить " : "Сохранить ") + n; }
    public static void Count(DrawingContext d, int count, Rect r)
    {
        if (count <= 1) return; foreach (var (dx, b) in new[] { (1.0, (Brush)Brushes.Black), (0.0, (Brush)Brushes.White) }) { var t = new FormattedText(count.ToString(), CultureInfo.InvariantCulture, FlowDirection.LeftToRight, Font, Math.Max(10, r.Height * .34), b, 1.0); d.DrawText(t, new Point(r.Right - t.Width - 1 + dx, r.Bottom - t.Height + dx)); }
    }
    void Tip(DrawingContext d)
    {
        Item? it = null; int n = 0; Rect cell = default; int at = ItemAt(mouse); if (at >= 0) { it = list[at].Item; cell = ItemRect(at - first); } else { int s = SlotAt(mouse); if (s >= 0 && State.Slots[s] is { } c && Items.ById.TryGetValue(c.Id, out it)) { n = c.Count; cell = SlotRect(s); } }
        if (it == null) return; var name = T(it.Name + (n > 1 ? "  ×" + n : ""), 16, White, 340); var info = T("#" + it.Id + "  " + it.Key + (it.Type.Length > 0 ? "\n" + it.Type : ""), 13, Dim, 340); var text = it.Description.Length > 0 ? T(it.Description.Length > 700 ? it.Description[..700] + "…" : it.Description, 13, GapCount, 340) : null;
        double w = Math.Max(name.Width, Math.Max(info.Width, text?.Width ?? 0)) + 20, h = name.Height + info.Height + 20 + (text == null ? 0 : text.Height + 6), x = cell.Right + 4, y = cell.Y; if (x + w > W) x = Math.Max(0, cell.X - w - 4); if (y + h > H) y = Math.Max(0, H - h);
        d.DrawRectangle(TipFill, null, new Rect(x, y, w, h)); Edge(d, GapEdge, new Rect(x, y, w, h)); y += 8; d.DrawText(name, new Point(x + 10, y)); y += name.Height + 2; d.DrawText(info, new Point(x + 10, y)); y += info.Height + 6; if (text != null) d.DrawText(text, new Point(x + 10, y));
    }
}

/// <summary>The hotbar of the admin mode: first 14 slots, centred at the bottom of the game window.</summary>
sealed class HotbarView : FrameworkElement
{
    public MenuState State = new(); public double Scale = 2.5; readonly ItemTable items; public HotbarView(ItemTable items) { this.items = items; IsHitTestVisible = false; }
    static readonly Brush Back = new SolidColorBrush(Color.FromArgb(0x88, 0x18, 0x18, 0x18)); static readonly Pen Line = new(new SolidColorBrush(Color.FromArgb(0x55, 0xDD, 0xDD, 0xDD)), 1), Chosen = new(Brushes.White, 2);
    protected override void OnRender(DrawingContext d)
    {
        double s = 16 * Scale, x = Math.Floor((ActualWidth - 14 * (s + 2)) / 2), y = Math.Floor(ActualHeight - s - 6);
        for (int i = 0; i < 14; i++, x += s + 2) { var r = new Rect(x + .5, y + .5, s, s); d.DrawRectangle(Back, i == State.Selected ? Chosen : Line, r); if (State.Slots[i] is { } c && items.ById.TryGetValue(c.Id, out var it)) { MenuView.Picture(d, items, it, r); MenuView.Count(d, c.Count, r); } }
    }
}
