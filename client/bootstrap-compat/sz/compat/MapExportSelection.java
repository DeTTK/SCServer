package sz.compat;

import imgui.ImGui;
import imgui.flag.ImGuiDir;
import imgui.flag.ImGuiMouseCursor;
import imgui.type.ImBoolean;
import java.util.Set;

final class MapExportSelection {
    record Chunk(int x, int z) {}

    record Area(int minX, int minZ, int maxX, int maxZ) {
        static Area between(Chunk a, Chunk b) {
            return new Area(Math.min(a.x, b.x), Math.min(a.z, b.z), Math.max(a.x, b.x), Math.max(a.z, b.z));
        }

        long size() {
            return ((long) maxX - minX + 1) * ((long) maxZ - minZ + 1);
        }

        boolean includes(Chunk chunk) {
            return chunk.x >= minX && chunk.x <= maxX && chunk.z >= minZ && chunk.z <= maxZ;
        }

        long count(Set<Chunk> chunks) {
            return chunks.stream().filter(this::includes).count();
        }
    }

    enum Edge {
        WEST("Влево", ImGuiDir.Left, ImGuiMouseCursor.ResizeEW, -1),
        EAST("Вправо", ImGuiDir.Right, ImGuiMouseCursor.ResizeEW, 1),
        NORTH("Вверх", ImGuiDir.Up, ImGuiMouseCursor.ResizeNS, -1),
        SOUTH("Вниз", ImGuiDir.Down, ImGuiMouseCursor.ResizeNS, 1);

        final String label;
        final int direction, cursor, outward;

        Edge(String label, int direction, int cursor, int outward) {
            this.label = label;
            this.direction = direction;
            this.cursor = cursor;
            this.outward = outward;
        }

        boolean horizontal() { return this == WEST || this == EAST; }

        int boundary(Area area) {
            return switch (this) {
                case WEST -> area.minX;
                case EAST -> area.maxX + 1;
                case NORTH -> area.minZ;
                case SOUTH -> area.maxZ + 1;
            };
        }

        Area resize(Area area, int boundary) {
            return switch (this) {
                case WEST -> new Area(Math.min(boundary, area.maxX), area.minZ, area.maxX, area.maxZ);
                case EAST -> new Area(area.minX, area.minZ, Math.max(boundary - 1, area.minX), area.maxZ);
                case NORTH -> new Area(area.minX, Math.min(boundary, area.maxZ), area.maxX, area.maxZ);
                case SOUTH -> new Area(area.minX, area.minZ, area.maxX, Math.max(boundary - 1, area.minZ));
            };
        }
    }

    private static final int[] GRID_SIZES = {13, 25, 49, 97};
    private static final int READY = 0x26262620;
    private static final int BUILDING = 0x7856402c;
    private static final int UNLOADED = 0xff292722;
    private static final int SELECTED = 0xff53caff;
    private static final int SELECTED_FILL = 0x506abdf2;
    private static final int HOVER = 0xffece8e1;
    private static final int PLAYER = 0xffe6d25c;
    private static final int CAPTION = 0xffc2b9ae;
    private static final long REFRESH_NS = 500_000_000L;

    private Object world;
    private Chunk center, player, first, second;
    private boolean choosingSecond;
    private Edge dragging;
    private final MapExportMapPreview mapPreview = new MapExportMapPreview();
    private int zoom;
    private long refreshed;
    private MapExport.Coverage coverage;
    private final ImBoolean showWorld = new ImBoolean(false);
    private Area hoveredArea;
    private long hoveredAt;

    boolean hasWorldOverlay() {
        return world != null && showWorld.get();
    }

    void drawWorld(Object game) throws ReflectiveOperationException {
        if (MapExport.call(game, "throws", "1054393445") != world) {
            world = null;
            return;
        }
        refresh();
        Area shown = hoveredArea != null && System.nanoTime() - hoveredAt < 100_000_000L
            ? hoveredArea : Area.between(first, second);
        MapExportWorldOverlay.draw(shown, coverage.heights());
    }

    Area draw(Object game) throws ReflectiveOperationException {
        Object currentWorld = MapExport.call(game, "throws", "1054393445");
        if (currentWorld == null) {
            world = null;
            ImGui.text("Откройте мир перед экспортом");
            return null;
        }
        player = MapExport.playerChunk(game);
        if (player == null) {
            ImGui.text("Ожидаем появления персонажа");
            return null;
        }
        if (world != currentWorld) {
            world = currentWorld;
            resetAroundPlayer();
            coverage = null;
        }
        refresh();
        ImGui.checkbox("Показать границы в мире", showWorld);
        return drawGrid(coverage);
    }

    private void refresh() throws ReflectiveOperationException {
        long now = System.nanoTime();
        if (coverage == null || now - refreshed >= REFRESH_NS) {
            coverage = MapExport.terrain(world, null, null);
            refreshed = now;
        }
    }

    private void resetAroundPlayer() {
        center = player;
        first = new Chunk(player.x - 1, player.z - 1);
        second = new Chunk(player.x + 1, player.z + 1);
        choosingSecond = false;
        dragging = null;
    }

    private void pick(Chunk chunk) {
        if (choosingSecond) {
            second = chunk;
        } else {
            first = second = chunk;
        }
        choosingSecond = !choosingSecond;
    }

    private static Chunk shift(Chunk point, Chunk offset) {
        return offset.x == 0 && offset.z == 0 ? point : new Chunk(point.x + offset.x, point.z + offset.z);
    }

    private static Chunk arrows(String label, String id, int step) {
        ImGui.text(label);
        ImGui.sameLine();
        int dx = ImGui.arrowButton("##" + id + "-left", ImGuiDir.Left) ? -step : 0;
        ImGui.sameLine();
        if (ImGui.arrowButton("##" + id + "-right", ImGuiDir.Right)) dx += step;
        ImGui.sameLine();
        int dz = ImGui.arrowButton("##" + id + "-up", ImGuiDir.Up) ? -step : 0;
        ImGui.sameLine();
        if (ImGui.arrowButton("##" + id + "-down", ImGuiDir.Down)) dz += step;
        return new Chunk(dx, dz);
    }

    private void setArea(Area area) {
        first = new Chunk(area.minX, area.minZ);
        second = new Chunk(area.maxX, area.maxZ);
    }

    private static Edge edgeAt(Area area, int left, int top, float cell, float x, float z) {
        float nearest = Math.min(7, Math.max(2, cell * .38f));
        Edge found = null;
        for (Edge edge : Edge.values()) {
            boolean horizontal = edge.horizontal();
            float coordinate = horizontal ? x : z, across = horizontal ? z : x;
            float line = (edge.boundary(area) - (horizontal ? left : top)) * cell;
            float start = (horizontal ? area.minZ - top : area.minX - left) * cell;
            float end = (horizontal ? area.maxZ + 1 - top : area.maxX + 1 - left) * cell;
            float distance = Math.abs(coordinate - line);
            if (across >= start - nearest && across <= end + nearest && distance < nearest) {
                found = edge;
                nearest = distance;
            }
        }
        return found;
    }

    private static void handles(imgui.ImDrawList draw, Area area, int left, int top, int gridSize,
                                float cell, float x0, float y0) {
        float endX = x0 + gridSize * cell, endY = y0 + gridSize * cell;
        draw.pushClipRect(x0, y0, endX, endY, true);
        try {
            for (Edge edge : Edge.values()) {
                boolean horizontal = edge.horizontal();
                float x = x0 + (horizontal ? edge.boundary(area) - left : ((long) area.minX + area.maxX + 1) * .5f - left) * cell;
                float y = y0 + (horizontal ? ((long) area.minZ + area.maxZ + 1) * .5f - top : edge.boundary(area) - top) * cell;
                float width = horizontal ? 3 : 7, height = horizontal ? 7 : 3;
                draw.addRectFilled(x - width, y - height, x + width, y + height, SELECTED, 2);
            }
        } finally {
            draw.popClipRect();
        }
    }

    private Area drawGrid(MapExport.Coverage available) {
        if (ImGui.button("-##chunk-zoom") && zoom < GRID_SIZES.length - 1) zoom++;
        ImGui.sameLine();
        if (ImGui.button("+##chunk-zoom") && zoom > 0) zoom--;
        ImGui.sameLine();
        int gridSize = GRID_SIZES[zoom], radius = gridSize / 2;
        ImGui.text("Обзор " + gridSize + " × " + gridSize + " чанков");
        if (ImGui.button("К игроку")) center = player;
        ImGui.sameLine();
        if (ImGui.button("3 × 3 вокруг")) resetAroundPlayer();

        Chunk pan = arrows("Обзор", "pan", Math.max(1, radius));
        center = shift(center, pan);
        ImGui.text("Границы");
        for (Edge edge : Edge.values()) {
            ImGui.sameLine();
            if (ImGui.arrowButton("##boundary-" + edge.name(), edge.direction) && !choosingSecond) {
                Area area = Area.between(first, second);
                int step = ImGui.getIO().getKeyShift() ? -edge.outward : edge.outward;
                setArea(edge.resize(area, edge.boundary(area) + step));
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip(edge.label + " на чанк. Shift сужает выделение.");
        }

        ImGui.text(choosingSecond ? "Выберите второй угол" : "Потяните границу или выберите новый угол");
        float size = Math.max(19, ImGui.getFontSize() * 1.35f) * GRID_SIZES[0];
        float cell = size / gridSize;
        int left = center.x - radius, top = center.z - radius;
        ImGui.text("X " + left + " .. " + (left + gridSize - 1) + "     Z " + top + " .. " + (top + gridSize - 1));
        float x0 = ImGui.getCursorScreenPosX(), y0 = ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##map-export-grid", size, size);
        Chunk hover = null;
        float mouseX = ImGui.getMousePosX() - x0, mouseZ = ImGui.getMousePosY() - y0;
        Area area = Area.between(first, second);
        Edge handle = null;
        if (ImGui.isItemHovered() && mouseX >= 0 && mouseZ >= 0 && mouseX < size && mouseZ < size) {
            hover = new Chunk(left + (int)(mouseX / cell), top + (int)(mouseZ / cell));
            if (dragging == null) {
                handle = choosingSecond ? null : edgeAt(area, left, top, cell, mouseX, mouseZ);
                if (ImGui.isItemClicked(0)) {
                    if (handle == null) pick(hover);
                    else dragging = handle;
                }
                if (handle == null) ImGui.setTooltip("Чанк X " + hover.x + ", Z " + hover.z + ". " +
                    (available.ready().contains(hover) ? "готов" : available.loaded().contains(hover) ? "строится сетка" : "вне загрузки"));
            }
        }
        if (dragging != null && (ImGui.isMouseDown(0) || ImGui.isMouseReleased(0))) {
            handle = dragging;
            int boundary = handle.horizontal() ? left + Math.round(mouseX / cell) : top + Math.round(mouseZ / cell);
            setArea(handle.resize(area, boundary));
        } else {
            dragging = null;
        }
        if (handle != null) ImGui.setMouseCursor(handle.cursor);
        area = Area.between(first, second);
        Area preview = choosingSecond && hover != null ? Area.between(first, hover) : area;
        hoveredArea = preview;
        hoveredAt = System.nanoTime();
        var draw = ImGui.getWindowDrawList();
        float gap = Math.min(1, cell * .15f);
        draw.addRectFilled(x0, y0, x0 + size, y0 + size, UNLOADED);
        if (world != null) mapPreview.draw(draw, x0, y0, cell, left, top, gridSize);
        for (int row = 0; row < gridSize; row++) {
            for (int column = 0; column < gridSize; column++) {
                Chunk chunk = new Chunk(left + column, top + row);
                float x = x0 + column * cell, y = y0 + row * cell;
                boolean loaded = available.loaded().contains(chunk);
                boolean selected = preview.includes(chunk);
                if (!loaded && !selected && !chunk.equals(player) && !chunk.equals(hover)) continue;
                boolean ready = available.ready().contains(chunk);
                int fill = ready ? READY : loaded ? BUILDING : 0x6a292722;
                draw.addRectFilled(x, y, x + cell - gap, y + cell - gap, fill);
                if (selected) {
                    draw.addRectFilled(x, y, x + cell - gap, y + cell - gap, SELECTED_FILL);
                    if (!ready) {
                        draw.addLine(x + gap, y + cell - 2*gap, x + cell - 2*gap, y + gap, SELECTED);
                    }
                }
                if (chunk.equals(hover)) draw.addRect(x, y, x + cell - gap, y + cell - gap, HOVER);
                if (chunk.equals(player)) {
                    draw.addCircleFilled(x + cell * .5f, y + cell * .5f, Math.max(3, cell * .22f), UNLOADED);
                    draw.addCircleFilled(x + cell * .5f, y + cell * .5f, Math.max(2, cell * .15f), PLAYER);
                }
            }
        }
        int visibleGrid = 0x55201b16;
        for (int i = 1; i < gridSize; i++) {
            float line = i * cell;
            draw.addLine(x0 + line, y0, x0 + line, y0 + size, visibleGrid);
            draw.addLine(x0, y0 + line, x0 + size, y0 + line, visibleGrid);
        }
        if (preview.maxX >= left && preview.minX < left + gridSize &&
            preview.maxZ >= top && preview.minZ < top + gridSize) {
            float x = x0 + Math.max(0, preview.minX - left) * cell;
            float y = y0 + Math.max(0, preview.minZ - top) * cell;
            float right = x0 + Math.min(gridSize, preview.maxX - left + 1) * cell - 1;
            float bottom = y0 + Math.min(gridSize, preview.maxZ - top + 1) * cell - 1;
            if (preview.minX >= left) draw.addLine(x, y, x, bottom, SELECTED, 2);
            if (preview.maxX < left + gridSize) draw.addLine(right, y, right, bottom, SELECTED, 2);
            if (preview.minZ >= top) draw.addLine(x, y, right, y, SELECTED, 2);
            if (preview.maxZ < top + gridSize) draw.addLine(x, bottom, right, bottom, SELECTED, 2);
            if (!choosingSecond) handles(draw, area, left, top, gridSize, cell, x0, y0);
        }

        ImGui.textColored(PLAYER, "Игрок");
        ImGui.sameLine();
        ImGui.textColored(SELECTED, "Выделение");
        ImGui.sameLine();
        ImGui.textColored(CAPTION, "/ Ещё не готов");
        long ready = preview.count(available.ready());
        ImGui.text("Готово " + ready + " из " + preview.size() + " чанков");
        ImGui.text("X " + preview.minX + " .. " + preview.maxX + "     Z " + preview.minZ + " .. " + preview.maxZ);
        if (!choosingSecond && ready != area.size()) ImGui.textWrapped("Недостающие чанки запросим у сервера. Камера временно переместится на участок.");
        return choosingSecond ? null : area;
    }
}
