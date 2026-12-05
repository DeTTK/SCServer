package sz.compat;

import imgui.ImDrawList;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import sz.compat.MapExportSelection.Chunk;

/** Uses the same 512-block PDA tiles as the full world map. */
final class MapExportMapPreview {
    private static final int CHUNKS_PER_TILE = 32;
    private static final int MAP_TINT = 0xffffffff;
    private NativeTiles nativeTiles;
    private final Map<Chunk, TileResource> visibleTiles = new HashMap<>();
    private boolean disabled;

    void draw(ImDrawList draw, float x, float y, float cell, int left, int top, int gridSize) {
        if (disabled) return;
        try {
            if (nativeTiles == null) nativeTiles = new NativeTiles();
            int right = left + gridSize, bottom = top + gridSize;
            int firstX = Math.floorDiv(left, CHUNKS_PER_TILE), lastX = Math.floorDiv(right - 1, CHUNKS_PER_TILE);
            int firstZ = Math.floorDiv(top, CHUNKS_PER_TILE), lastZ = Math.floorDiv(bottom - 1, CHUNKS_PER_TILE);
            visibleTiles.keySet().removeIf(tile -> tile.x() < firstX || tile.x() > lastX || tile.z() < firstZ || tile.z() > lastZ);
            for (int tileZ = firstZ; tileZ <= lastZ; tileZ++) {
                for (int tileX = firstX; tileX <= lastX; tileX++) {
                    var tile = new Chunk(tileX, tileZ);
                    TileResource resource = visibleTiles.get(tile);
                    if (resource == null) {
                        resource = nativeTiles.request(tile);
                        visibleTiles.put(tile, resource);
                    }
                    int texture = nativeTiles.texture(resource);
                    if (texture <= 0) continue;
                    int tx = tileX * CHUNKS_PER_TILE, tz = tileZ * CHUNKS_PER_TILE;
                    int x1 = Math.max(left, tx), z1 = Math.max(top, tz);
                    int x2 = Math.min(right, tx + CHUNKS_PER_TILE), z2 = Math.min(bottom, tz + CHUNKS_PER_TILE);
                    draw.addImage(texture,
                        x + (x1 - left) * cell, y + (z1 - top) * cell, x + (x2 - left) * cell, y + (z2 - top) * cell,
                        (x1 - tx) / (float) CHUNKS_PER_TILE, (z1 - tz) / (float) CHUNKS_PER_TILE,
                        (x2 - tx) / (float) CHUNKS_PER_TILE, (z2 - tz) / (float) CHUNKS_PER_TILE, MAP_TINT);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            disabled = true;
            visibleTiles.clear();
            System.err.println("[map-export] Could not draw PDA tiles: " + failure);
        }
    }

    private record TileResource(Object path, Object sampler) {}

    private static final class NativeTiles {
        private final Constructor<?> location;
        private final Method request, ready, texture;

        NativeTiles() throws ReflectiveOperationException {
            Class<?> key = Class.forName("779455578");
            Class<?> cache = Class.forName("1705762298");
            Class<?> sampler = Class.forName("722078779");
            location = key.getConstructor(String.class, String.class);
            request = find(cache, sampler, key);
            ready = find(cache, boolean.class, key);
            texture = sampler.getMethod("default");
        }

        private static Method find(Class<?> owner, Class<?> result, Class<?> key) throws NoSuchMethodException {
            for (Method method : owner.getMethods()) {
                if (method.getName().equals("extends") && method.getReturnType() == result &&
                    method.getParameterCount() == 1 && method.getParameterTypes()[0] == key) return method;
            }
            throw new NoSuchMethodException("PDA texture cache: " + result.getName());
        }

        TileResource request(Chunk tile) throws ReflectiveOperationException {
            Object path = location.newInstance("pda", "map/r." + tile.x() + "." + tile.z() + ".ol");
            return new TileResource(path, request.invoke(null, path));
        }

        int texture(TileResource resource) throws ReflectiveOperationException {
            if (resource.sampler == null) return 0;
            int id = (int) texture.invoke(resource.sampler); // Native cache schedules the texture if needed.
            return (boolean) ready.invoke(null, resource.path) ? id : 0;
        }
    }
}
