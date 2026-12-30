package sz.compat;

import java.util.*;
import sz.compat.MapExport.Cell;
import sz.compat.MapExportSelection.Chunk;
import static sz.compat.MapExport.field;

/** Capture one native mesh window at a time. Never hold a live VBO across page changes. */
final class MapExportStream implements AutoCloseable {
    private static final long POLL = 160_000_000L;
    private static final long STABLE = 900_000_000L;
    private static final long STALLED = 22_000_000_000L;
    private static final long LIMIT = 120_000_000_000L;
    private final MapExport.Capture job;
    private final MapExportPlan plan;
    private final MapExportView view;
    private MapExportPlan.Page page;
    private long done, start, progress, stable, poll;
    private int best, attempts, ready, drawBase, grassBase;
    private String previous;
    private enum Step { REQUEST, WAIT, READ, OBJECTS, DONE }
    private Step step = Step.REQUEST;

    MapExportStream(MapExport.Capture job, MapExportPlan plan, Set<Chunk> initial) throws Exception {
        this.job = job;
        this.plan = plan;
        this.view = new MapExportView(job.game,job.world,initial);
    }

    private void trace(String message) {
        if (Boolean.getBoolean("sz.export.trace")) System.out.println("[map-export] " + message);
    }
    boolean pending() { return step != Step.DONE; }

    String tick() throws Exception {
        long now = System.nanoTime();
        if (step == Step.REQUEST) {
            page = plan.next();
            if (page == null) {
                close();
                if (done != plan.total) throw new IllegalStateException("Неполное покрытие карты");
                return "Все чанки собраны. Читаем материалы…";
            }
            start = progress = now;
            poll = stable = 0;
            best = ready = attempts = 0;
            previous = null;
            view.request(page);
            trace("request " + page.area() + " radius=" + page.radius() + " chunks=" + page.size());
            step = Step.WAIT;
        }
        String label = "Чанки " + done + " из " + plan.total + " · ";
        if (!view.tick()) return label + "запрос к серверу";
        if (step == Step.WAIT) {
            if (poll == 0) view.aim(94);
            if (poll == 0 || now - poll >= POLL) {
                poll = now;
                inspect(now);
            }
            return label + "сетка участка " + ready + " из " + page.size();
        }
        if (step == Step.READ) {
            // The land may finish relighting between frames. Retry only the affected
            // page before observing any of its scene objects, never the full export.
            if (!job.meshesValid()) {
                job.draws.subList(drawBase,job.draws.size()).clear();
                job.grass.sections.subList(grassBase,job.grass.sections.size()).clear();
                job.cells.clear();
                job.nextCell = 0;
                if (++attempts >= 5) throw new IllegalStateException("Постоянно меняется сетка участка " + page.area());
                step = Step.WAIT;
                stable = poll = 0;
                progress = now;
                return label + "обновляем сетку";
            }
            job.captureCells();
            if (job.nextCell == job.cells.size()) {
                if (job.draws.size() == drawBase) throw new IllegalStateException("Пустая сетка участка " + page.area());
                job.objects.collect(job.world,job.bounds,job.cycles,job.snow,page);
                job.cells.clear();
                job.nextCell = 0;
                step = Step.OBJECTS;
            }
            return label + "читаем поверхность";
        }
        if (job.objects.remaining() > 0) {
            job.captureModels();
            return label + "объекты участка " + (job.objects.placements.size() - job.objects.remaining())
                + " из " + job.objects.placements.size();
        }
        job.objects.clearPage();
        done += page.size();
        trace("captured " + page.area() + " done=" + done + "/" + plan.total + " draws=" + job.draws.size()
              + " objects=" + job.objects.instances.size() + " skipped=" + job.objects.skipped.size()
              + " bytes=" + job.snapshot.size() + " ms=" + ((now-start)/1_000_000));
        step = Step.REQUEST;
        return label + "участок готов";
    }

    private void inspect(long now) throws Exception {
        List<Cell> candidate = new ArrayList<>();
        var coverage = MapExport.terrain(job.world,page.area(),candidate);
        candidate.removeIf(c -> !page.contains(new Chunk(c.x()/16,c.z()/16)));
        ready = 0;
        for (Chunk c : coverage.ready()) if (page.contains(c)) ready++;
        int loaded = 0;
        for (Chunk c : coverage.loaded()) if (page.contains(c)) loaded++;
        int score = (loaded + ready)*4096 + candidate.size();
        if (score > best) { best = score; progress = now; }
        // A far corner of an otherwise complete page may stay outside the
        // renderer's vertical view distance. Recenter those smaller pages early.
        long stall = loaded == page.size() && ready < loaded && page.size() > 1
            && page.radius() >= 5 ? 5_000_000_000L : STALLED;
        if (now-progress >= stall || now-start >= LIMIT) {
            if (page.size() <= 1) throw new IllegalStateException("Не получен чанк X " + page.x() + ", Z " + page.z()
                + (loaded == 0 ? " с сервера" : " от построителя сетки"));
            trace("split " + page.area() + " loaded=" + loaded + " ready=" + ready);
            plan.split(page);
            step = Step.REQUEST;
            return;
        }
        if (ready != page.size()) {
            stable = 0;
            previous = null;
            return;
        }
        candidate.sort(Cell.ORDER);
        var revision = new StringBuilder();
        Set<Chunk> visible = new HashSet<>();
        for (Cell c : candidate) {
            revision.append(c.x()).append('/').append(c.y()).append('/').append(c.z()).append('/')
                .append(System.identityHashCode(c.mesh())).append(',');
            if (c.hasGeometry()) visible.add(new Chunk(c.x()/16,c.z()/16));
        }
        if (visible.size() != page.size()) { stable=0; return; }
        String signature = revision.toString();
        if (stable == 0 || !signature.equals(previous)) {
            previous = signature;
            stable = now;
            return;
        }
        if (now-stable < STABLE) return;
        job.cells.addAll(candidate);
        drawBase = job.draws.size();
        grassBase = job.grass.sections.size();
        step = Step.READ;
    }
    @Override public void close() {
        step = Step.DONE;
        view.close();
    }
}
