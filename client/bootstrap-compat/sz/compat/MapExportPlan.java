package sz.compat;

import java.util.*;
import sz.compat.MapExportSelection.Area;
import sz.compat.MapExportSelection.Chunk;

/** Lazy, disjoint capture pages. One extra column on each side supplies the native mesher. */
final class MapExportPlan {
    static final int SIDE = 15;
    static final int LIMIT = 30_000_000 / MapExport.CHUNK - 10;
    record Page(Area area, Set<Chunk> shape) {
        int x() { return Math.floorDiv(area.minX() + area.maxX(), 2); }
        int z() { return Math.floorDiv(area.minZ() + area.maxZ(), 2); }
        int radius() { return 1 + Math.max(area.maxX()-x(), area.maxZ()-z()); }
        boolean contains(Chunk c) { return area.includes(c) && (shape == null || shape.contains(c)); }
        boolean requested(Chunk c) { return Math.abs(c.x()-x()) <= radius() && Math.abs(c.z()-z()) <= radius(); }
        int size() { return shape == null ? Math.toIntExact(area.size()) : shape.size(); }
        boolean touches(double minX, double minZ, double maxX, double maxZ) {
            int left = Math.max(area.minX(), (int)Math.floor(minX / 16));
            int right = Math.min(area.maxX(), (int)Math.floor(maxX / 16));
            int top = Math.max(area.minZ(), (int)Math.floor(minZ / 16));
            int bottom = Math.min(area.maxZ(), (int)Math.floor(maxZ / 16));
            if (left > right || top > bottom) return false;
            if (shape == null) return true;
            for (int j=top; j<=bottom; j++) for (int i=left; i<=right; i++)
                if (shape.contains(new Chunk(i,j))) return true;
            return false;
        }
    }

    private final Deque<Page> pending = new ArrayDeque<>();
    final Area area;
    final long total;
    private int x, z;

    MapExportPlan(Area area) {
        validate(area);
        this.area = area;
        total = area.size();
        x = area.minX();
        z = area.minZ();
    }

    MapExportPlan(int[] pairs) {
        if (pairs.length == 0 || (pairs.length & 1) != 0) throw new IllegalArgumentException("Нужны пары координат чанков X и Z");
        Set<Chunk> selection = new HashSet<>();
        for (int i=0; i<pairs.length; i+=2) selection.add(new Chunk(pairs[i],pairs[i+1]));
        area = bounds(selection);
        validate(area);
        total = selection.size();
        z = area.maxZ()+1;
        Map<Long,Set<Chunk>> groups = new TreeMap<>();
        for (Chunk c : selection) {
            long row = (c.z()-area.minZ())/SIDE;
            long column = (c.x()-area.minX())/SIDE;
            groups.computeIfAbsent((row<<32) | column, unused -> new HashSet<>()).add(c);
        }
        for (Set<Chunk> group : groups.values()) pending.add(new Page(bounds(group),Set.copyOf(group)));
    }

    // Optional contours for irregular regions. The file is local to the
    // client. Only the current bounded page goes over the network.
    static int[] read(java.nio.file.Path path) throws java.io.IOException {
        try (var rows=java.nio.file.Files.newBufferedReader(path)) {
            var values=java.util.stream.IntStream.builder();
            String line;
            for (int n=1;(line=rows.readLine())!=null;n++) {
                if (n == 1 && line.startsWith("\uFEFF")) line = line.substring(1);
                line=line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] pair=line.split("\\s+",3);
                if (pair.length!=2) throw new java.io.IOException("Нужны X и Z чанка в строке "+n);
                try {
                    values.add(Integer.parseInt(pair[0])).add(Integer.parseInt(pair[1]));
                } catch (NumberFormatException e) {
                    throw new java.io.IOException("Неверные координаты в строке "+n,e);
                }
            }
            return values.build().toArray();
        }
    }

    private static void validate(Area a) {
        if (a.minX() < -LIMIT || a.minZ() < -LIMIT || a.maxX() > LIMIT || a.maxZ() > LIMIT ||
                a.minX() > a.maxX() || a.minZ() > a.maxZ()) throw new IllegalArgumentException("За пределами игрового мира");
    }
    private static Area bounds(Set<Chunk> shape) {
        int left = Integer.MAX_VALUE, top = left, right = Integer.MIN_VALUE, bottom = right;
        for (Chunk c : shape) {
            left = Math.min(left,c.x());
            top = Math.min(top,c.z());
            right = Math.max(right,c.x());
            bottom = Math.max(bottom,c.z());
        }
        return new Area(left,top,right,bottom);
    }

    Page next() {
        if (!pending.isEmpty()) return pending.removeFirst();
        if (z > area.maxZ()) return null;
        Page page = new Page(new Area(x,z,Math.min(area.maxX(),x+SIDE-1),Math.min(area.maxZ(),z+SIDE-1)),null);
        x += SIDE;
        if (x > area.maxX()) {
            x = area.minX();
            z += SIDE;
        }
        return page;
    }
    void split(Page page) {
        if (page.size() <= 1) throw new IllegalArgumentException("Нельзя разделить один чанк");
        Area a = page.area;
        int hx = page.x(), hz = page.z();
        for (int j=1; j>=0; j--) for (int i=1; i>=0; i--) {
            int left=i==0 ? a.minX() : hx+1, right=i==0 ? hx : a.maxX();
            int top=j==0 ? a.minZ() : hz+1, bottom=j==0 ? hz : a.maxZ();
            if (left > right || top > bottom) continue;
            Area box = new Area(left,top,right,bottom);
            if (page.shape == null) pending.addFirst(new Page(box,null));
            else {
                Set<Chunk> subset = new HashSet<>();
                for (Chunk c : page.shape) if (box.includes(c)) subset.add(c);
                if (!subset.isEmpty()) pending.addFirst(new Page(bounds(subset),Set.copyOf(subset)));
            }
        }
    }
}
