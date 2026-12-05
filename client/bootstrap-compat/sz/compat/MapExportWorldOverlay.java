package sz.compat;

import imgui.ImDrawList;
import imgui.ImGui;
import java.util.Map;
import sz.compat.MapExportSelection.Area;
import sz.compat.MapExportSelection.Chunk;

/** Projects terrain-following chunk borders onto the game viewport. */
final class MapExportWorldOverlay {
    private static final int CHUNK = 16;
    private static final int VIEW_CHUNKS = 12;
    private static final int BORDER = 0xff53caff;
    private static final int GRID = 0xab53caff;
    private static final int OUTLINE = 0xa6161110;
    private static final double NEAR_W = .06;

    private record Point(double x, double y, double w) {}
    private record View(float left, float top, float width, float height, double[] matrix) {
        Point project(double x, double y, double z) {
            return new Point(
                matrix[0]*x + matrix[4]*y + matrix[8]*z + matrix[12],
                matrix[1]*x + matrix[5]*y + matrix[9]*z + matrix[13],
                matrix[3]*x + matrix[7]*y + matrix[11]*z + matrix[15]);
        }

        float screenX(Point p) { return left + width * (float)(.5 + .5 * p.x / p.w); }
        float screenY(Point p) { return top + height * (float)(.5 - .5 * p.y / p.w); }
    }

    private MapExportWorldOverlay() {}

    static void draw(Area area, Map<Chunk, int[]> heights) throws ReflectiveOperationException {
        var viewport = ImGui.getMainViewport();
        float left = viewport.getPosX(), top = viewport.getPosY();
        float width = viewport.getSizeX(), height = viewport.getSizeY();
        if (width <= 0 || height <= 0 || heights.isEmpty()) return;
        Object camera = MapExport.call(Class.forName("495112732"), "byte", "353488815");
        if (camera == null) return;
        Object origin = MapExport.field(camera, "else");
        int x = (int) Math.floor((double) MapExport.field(origin, "case") / CHUNK);
        int z = (int) Math.floor((double) MapExport.field(origin, "import") / CHUNK);
        int minX = Math.max(area.minX(), x - VIEW_CHUNKS), maxX = Math.min(area.maxX(), x + VIEW_CHUNKS);
        int minZ = Math.max(area.minZ(), z - VIEW_CHUNKS), maxZ = Math.min(area.maxZ(), z + VIEW_CHUNKS);
        if (minX > maxX || minZ > maxZ) return;

        View view = new View(left, top, width, height, matrix(camera));
        ImDrawList draw = ImGui.getBackgroundDrawList(viewport);
        draw.pushClipRect(left, top, left + width, top + height, true);
        try {
            for (int gx = minX; gx <= maxX + 1; gx++) {
                boolean outside = gx == area.minX() || gx == area.maxX() + 1;
                for (int gz = minZ; gz <= maxZ; gz++)
                    edge(draw, view, heights, gx * CHUNK, gz * CHUNK, false, outside);
            }
            for (int gz = minZ; gz <= maxZ + 1; gz++) {
                boolean outside = gz == area.minZ() || gz == area.maxZ() + 1;
                for (int gx = minX; gx <= maxX; gx++)
                    edge(draw, view, heights, gx * CHUNK, gz * CHUNK, true, outside);
            }
        } finally {
            draw.popClipRect();
        }
    }

    private static double[] matrix(Object camera) throws ReflectiveOperationException {
        Object view = MapExport.call(camera, "enum", "1711644939");
        Object projection = MapExport.field(camera, "throws");
        float[] a = (float[]) projection.getClass().getMethod("void", float[].class).invoke(projection, new float[16]);
        double[] b = (double[]) view.getClass().getMethod("instanceof", double[].class).invoke(view, new double[16]);
        double[] product = new double[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                for (int k = 0; k < 4; k++) product[col*4 + row] += a[k*4 + row] * b[col*4 + k];
            }
        }
        return product;
    }

    private static void edge(ImDrawList draw, View view, Map<Chunk, int[]> heights, int x, int z,
                             boolean alongX, boolean outside) {
        Point previous = null;
        for (int offset = 0; offset <= CHUNK; offset += 2) {
            int wx = alongX ? x + offset : x;
            int wz = alongX ? z : z + offset;
            int y = Math.max(height(heights, wx, wz), height(heights, wx - (alongX ? 0 : 1), wz - (alongX ? 1 : 0)));
            if (y < 0 && offset == CHUNK) y = height(heights, wx - (alongX ? 1 : 0), wz - (alongX ? 0 : 1));
            Point point = y >= 0 ? view.project(wx, y + .14, wz) : null;
            if (point != null && previous != null) line(draw, view, previous, point, outside);
            previous = point;
        }
    }

    private static int height(Map<Chunk, int[]> heights, int x, int z) {
        int[] samples = heights.get(new Chunk(Math.floorDiv(x, CHUNK), Math.floorDiv(z, CHUNK)));
        if (samples == null || samples.length != CHUNK * CHUNK) return -1;
        return samples[Math.floorMod(z, CHUNK) * CHUNK + Math.floorMod(x, CHUNK)];
    }

    private static void line(ImDrawList draw, View view, Point start, Point end, boolean outside) {
        if (start.w < NEAR_W && end.w < NEAR_W) return;
        if (start.w < NEAR_W) start = clip(start, end);
        if (end.w < NEAR_W) end = clip(end, start);
        if ((start.x < -start.w && end.x < -end.w) || (start.x > start.w && end.x > end.w) ||
            (start.y < -start.w && end.y < -end.w) || (start.y > start.w && end.y > end.w)) return;
        float x1 = view.screenX(start), y1 = view.screenY(start), x2 = view.screenX(end), y2 = view.screenY(end);
        if (!Float.isFinite(x1 + y1 + x2 + y2)) return;
        if (outside) draw.addLine(x1, y1, x2, y2, OUTLINE, 5);
        draw.addLine(x1, y1, x2, y2, outside ? BORDER : GRID, outside ? 3 : 1.5f);
    }

    private static Point clip(Point behind, Point ahead) {
        double t = (NEAR_W - behind.w) / (ahead.w - behind.w);
        return new Point(behind.x + t * (ahead.x - behind.x), behind.y + t * (ahead.y - behind.y), NEAR_W);
    }
}
