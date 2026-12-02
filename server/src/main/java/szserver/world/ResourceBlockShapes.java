package szserver.world;

import com.google.gson.JsonObject;
import szserver.util.ItemResources;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Collision and side queries share the resource block declarations used by the actor runtime. */
public final class ResourceBlockShapes {
    private static final double[][] EMPTY = {};
    private static volatile Block[] active = new Block[4096];

    public record Block(int id, boolean collides, boolean rotates, boolean opaque, boolean model,
                        float[] bounds, double[][][] orientations) {}

    public static List<Block> load(Path configs) throws IOException {
        var definitions = ItemResources.definitions(configs);
        var blocks = new ArrayList<Block>();
        for (var entry : definitions.entrySet()) {
            var item = entry.getValue().getAsJsonObject();
            if (!item.get("type").getAsString().equals("block")) continue;
            var row = ItemResources.resolved(item, definitions);
            int id = row.get("item_id").getAsInt();
            if (id <= 0 || id >= 4096) throw new IOException("resource_block_id:" + id);
            float[] bounds = new float[6];
            String[] fields = {"min_x", "min_y", "min_z", "max_x", "max_y", "max_z"};
            for (int i = 0; i < fields.length; i++) {
                bounds[i] = row.has(fields[i]) ? row.get(fields[i]).getAsFloat() : (i < 3 ? 0 : 1);
                if (!Float.isFinite(bounds[i])) throw new IOException("resource_block_bounds:" + id);
            }
            boolean collides = flag(row, "collide"), rotates = flag(row, "rotatable");
            double[][][] orientations = new double[4][][];
            float x = bounds[0], z = bounds[2], xx = bounds[3], zz = bounds[5];
            for (int i = 0; i < 4; i++) {
                orientations[i] = collides ? new double[][]{{x,bounds[1],z,xx,bounds[4],zz}} : EMPTY;
                float nextX = z, nextZ = 1 - xx, nextXX = zz, nextZZ = 1 - x;
                x = nextX; z = nextZ; xx = nextXX; zz = nextZZ;
            }
            blocks.add(new Block(id, collides, rotates, flag(row,"opaque"), row.has("model"), bounds, orientations));
        }
        return List.copyOf(blocks);
    }

    private static boolean flag(JsonObject row, String name) {
        return row.has(name) && row.get(name).getAsBoolean();
    }

    public static void install(Path configs) throws IOException {
        var next = new Block[4096];
        for (var block : load(configs)) next[block.id()] = block;
        active = next;
    }

    private static Block block(int packed) {
        int id = packed >>> 4;
        return id < 4096 ? active[id] : null;
    }

    static double[][] cells(int packed) {
        var block = block(packed);
        int metadata = packed & 15;
        return block == null ? null : block.orientations()[block.rotates() && metadata < 4 ? metadata : 0];
    }

    static int faceMask(int packed) {
        var block = block(packed);
        if (block == null) return -1;
        return block.collides() && !block.model() ? 63 : 0;
    }
}
