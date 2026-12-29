using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace AdminMenu;

/// <summary>Layers of the map: the original has a column of check boxes at the left; names are the original ones where the data is the same.</summary>
sealed partial class MapPanel
{
    public List<MapLayer> Layers = new(); public Action<string>? Copied; readonly HashSet<string> off = new(); StackPanel? boxes; DockPanel? frame;
    static readonly (string Key, string Name)[] Own = { ("traders", "НПС"), ("dens", "Точки Событий"), ("patrols", "Патрули"), ("warps", "Варпы") };
    bool Shown(string key) => !off.Contains(key);
    public void Look(double x, double z, double wanted) { cx = x; cz = z; if (wanted > 0) scale = wanted; else if (!placed) scale = .8; placed = true; InvalidateVisual(); }
    public void Add(MapLayer l) { l.On = false; Layers.RemoveAll(o => o.Key == l.Key); Layers.Add(l); Boxes(); }
    public void Turn(string key, bool on) { foreach (var l in Layers) if (l.Key == key) l.On = on; Boxes(); InvalidateVisual(); }
    /// <summary>The panel with its column of layer switches.</summary>
    public UIElement WithLayers() { if (frame != null) return frame; boxes = new StackPanel { Width = 190, Margin = new Thickness(4) }; frame = new DockPanel(); DockPanel.SetDock(boxes, Dock.Left); frame.Children.Add(boxes); frame.Children.Add(this); Boxes(); return frame; }
    void Boxes()
    {
        if (boxes == null) return; boxes.Children.Clear(); void Box(string name, bool on, Action<bool> set) { var c = new CheckBox { Content = new TextBlock { Text = name, Foreground = Brushes.White }, IsChecked = on }; c.Click += (_, _) => { set(c.IsChecked == true); InvalidateVisual(); }; boxes.Children.Add(c); }
        foreach (var (key, name) in Own) Box(name, Shown(key), v => { if (v) off.Remove(key); else off.Add(key); }); foreach (var l in Layers) Box(l.Name, l.On, v => l.On = v);
        var centre = new Button { Content = "центрировать на игроке" }; centre.Click += (_, _) => { if (known) Look(BarView.D(info, "x"), BarView.D(info, "z"), 0); }; boxes.Children.Add(centre);
    }
    protected override void OnMouseRightButtonDown(MouseButtonEventArgs e) { var w = World(e.GetPosition(this)); Copied?.Invoke(FormattableString.Invariant($"{w.X:0.0}, {w.Z:0.0}")); }
    void DrawLayers(DrawingContext d, Func<string, double, FormattedText> text)
    {
        void Name(Point p, string s) { var t = text(s, 12); d.DrawRectangle(BarView.WindowFill, null, new Rect(p.X + 7, p.Y - 8, t.Width + 6, 16)); d.DrawText(t, new Point(p.X + 10, p.Y - 8)); } bool Near(Point p) => p.X > -20 && p.Y > -20 && p.X < ActualWidth + 20 && p.Y < ActualHeight + 20;
        foreach (var l in Layers.Where(l => l.On))
        {
            var pen = new Pen(l.Colour, 2); foreach (var (a, b) in l.Lines) d.DrawLine(pen, At(a.X, a.Y), At(b.X, b.Y));
            foreach (var (name, points) in l.Areas) { if (points.Count < 3) continue; var g = new StreamGeometry(); using (var c = g.Open()) { c.BeginFigure(At(points[0].X, points[0].Y), true, true); c.PolyLineTo(points.Skip(1).Select(p => At(p.X, p.Y)).ToList(), true, false); } var fill = l.Colour.Clone(); fill.Opacity = .15; d.DrawGeometry(fill, pen, g); var m = At(points.Average(p => p.X), points.Average(p => p.Y)); if (Near(m) && scale > .15) Name(m, name); }
            for (int i = 1; i < l.Shape.Count; i++) d.DrawLine(pen, At(l.Shape[i - 1].X, l.Shape[i - 1].Y), At(l.Shape[i].X, l.Shape[i].Y)); foreach (var p in l.Shape) d.DrawEllipse(l.Colour, null, At(p.X, p.Y), 2.5, 2.5);
            foreach (var (x, z, name) in l.Marks) { var p = At(x, z); if (!Near(p)) continue; d.DrawEllipse(l.Colour, new Pen(Brushes.Black, 1), p, 5, 5); if (scale > .5 || (p - mouse).Length < 9) Name(p, name); }
        }
    }
}
