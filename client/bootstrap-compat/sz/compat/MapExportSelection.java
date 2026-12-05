package sz.compat;

import imgui.ImGui;
import imgui.flag.ImGuiDir;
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

    private static final int GRID_SIZE = 13;
    private static final int PAN = GRID_SIZE / 2;
    private static final int READY = 0xff53514a;
    private static final int BUILDING = 0xff56402c;
    private static final int UNLOADED = 0xff292722;
    private static final int SELECTED = 0xff53caff;
    private static final int SELECTED_FILL = 0x746abdf2;
    private static final int HOVER = 0xffece8e1;
    private static final int PLAYER = 0xffe6d25c;
    private static final int CAPTION = 0xffc2b9ae;
    private static final long REFRESH_NS = 500_000_000L;

    private Object world;
    private Chunk center, player, first, second;
    private boolean choosingSecond;
    private long refreshed;
    private MapExport.Coverage coverage;
    private final ImBoolean showWorld = new ImBoolean(true);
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
    }

    private void pick(Chunk chunk) {
        if (choosingSecond) {
            second = chunk;
        } else {
            first = second = chunk;
        }
        choosingSecond = !choosingSecond;
    }

    private Area drawGrid(MapExport.Coverage available) {
        if (ImGui.arrowButton("##chunk-left", ImGuiDir.Left)) center = new Chunk(center.x - PAN, center.z);
        ImGui.sameLine();
        if (ImGui.arrowButton("##chunk-right", ImGuiDir.Right)) center = new Chunk(center.x + PAN, center.z);
        ImGui.sameLine();
        if (ImGui.arrowButton("##chunk-up", ImGuiDir.Up)) center = new Chunk(center.x, center.z - PAN);
        ImGui.sameLine();
        if (ImGui.arrowButton("##chunk-down", ImGuiDir.Down)) center = new Chunk(center.x, center.z + PAN);
        ImGui.sameLine();
        if (ImGui.button("К игроку")) center = player;
        ImGui.sameLine();
        if (ImGui.button("3 × 3 вокруг")) resetAroundPlayer();

        ImGui.text(choosingSecond ? "Выберите второй угол" : "Выберите первый угол");
        float cell = Math.max(19, ImGui.getFontSize() * 1.35f), size = cell * GRID_SIZE;
        int left = center.x - PAN, top = center.z - PAN;
        ImGui.text("X " + left + " .. " + (left + GRID_SIZE - 1) + "     Z " + top + " .. " + (top + GRID_SIZE - 1));
        float x0 = ImGui.getCursorScreenPosX(), y0 = ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##map-export-grid", size, size);
        Chunk hover = null;
        float mouseX = ImGui.getMousePosX() - x0, mouseZ = ImGui.getMousePosY() - y0;
        if (ImGui.isItemHovered() && mouseX >= 0 && mouseZ >= 0 && mouseX < size && mouseZ < size) {
            hover = new Chunk(left + (int)(mouseX / cell), top + (int)(mouseZ / cell));
            if (ImGui.isItemClicked(0)) pick(hover);
            ImGui.setTooltip("Чанк X " + hover.x + ", Z " + hover.z + ". " +
                (available.ready().contains(hover) ? "готов" : available.loaded().contains(hover) ? "строится сетка" : "вне загрузки"));
        }

        Area area = Area.between(first, second);
        Area preview = choosingSecond && hover != null ? Area.between(first, hover) : area;
        hoveredArea = preview;
        hoveredAt = System.nanoTime();
        var draw = ImGui.getWindowDrawList();
        for (int row = 0; row < GRID_SIZE; row++) {
            for (int column = 0; column < GRID_SIZE; column++) {
                Chunk chunk = new Chunk(left + column, top + row);
                float x = x0 + column * cell, y = y0 + row * cell;
                int fill = available.ready().contains(chunk) ? READY : available.loaded().contains(chunk) ? BUILDING : UNLOADED;
                draw.addRectFilled(x, y, x + cell - 1, y + cell - 1, fill);
                if (preview.includes(chunk)) {
                    draw.addRectFilled(x, y, x + cell - 1, y + cell - 1, SELECTED_FILL);
                    if (!available.ready().contains(chunk)) {
                        draw.addLine(x + 2, y + cell - 3, x + cell - 3, y + 2, SELECTED);
                    }
                }
                if (chunk.equals(hover)) draw.addRect(x, y, x + cell - 1, y + cell - 1, HOVER);
                if (chunk.equals(player)) {
                    draw.addCircleFilled(x + cell * .5f, y + cell * .5f, cell * .22f, UNLOADED);
                    draw.addCircleFilled(x + cell * .5f, y + cell * .5f, cell * .15f, PLAYER);
                }
            }
        }
        if (preview.maxX >= left && preview.minX < left + GRID_SIZE &&
            preview.maxZ >= top && preview.minZ < top + GRID_SIZE) {
            float x = x0 + Math.max(0, preview.minX - left) * cell;
            float y = y0 + Math.max(0, preview.minZ - top) * cell;
            float right = x0 + Math.min(GRID_SIZE, preview.maxX - left + 1) * cell - 1;
            float bottom = y0 + Math.min(GRID_SIZE, preview.maxZ - top + 1) * cell - 1;
            draw.addRect(x, y, right, bottom, SELECTED, 0, 0, 2);
        }

        ImGui.textColored(PLAYER, "Игрок");
        ImGui.sameLine();
        ImGui.textColored(SELECTED, "Выделение");
        ImGui.sameLine();
        ImGui.textColored(CAPTION, "/ Ещё не готов");
        long ready = preview.count(available.ready());
        ImGui.text("Готово " + ready + " из " + preview.size() + " чанков");
        ImGui.text("X " + preview.minX + " .. " + preview.maxX + "     Z " + preview.minZ + " .. " + preview.maxZ);
        if (!choosingSecond && ready != area.size()) ImGui.text("Дождитесь прогрузки выделенной области");
        return !choosingSecond && ready == area.size() ? area : null;
    }
}
