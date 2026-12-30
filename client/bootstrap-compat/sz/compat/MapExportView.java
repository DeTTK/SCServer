package sz.compat;

import java.io.DataInput;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import sz.compat.MapExportSelection.Chunk;
import static sz.compat.MapExport.call;

/** Temporary renderer focus, not a second player. Networking just publishes acknowledgements. */
public final class MapExportView implements AutoCloseable {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static volatile MapExportView current;
    private static final int VERSION = 1;
    private final Object game, world, player, connection, camera, proxy;
    private Object savedMode;
    private volatile int request;
    private record Reply(int request, int code, int playerRadius) {}
    private volatile Reply response;
    private final Set<Chunk> initial;
    private MapExportPlan.Page page;
    private int keep = Integer.MAX_VALUE;
    private volatile Throwable problem;
    private long started, lastSend;
    private int cx, cz, radius;
    private double x, y, z;
    private boolean attached;

    MapExportView(Object game, Object world, Set<Chunk> initial) throws Exception {
        this.game = game;
        this.initial = initial;
        this.world = world;
        Field local = game.getClass().getDeclaredField("e");
        local.setAccessible(true);
        player = local.get(game);
        connection = call(game, "transient", "1219970978");
        if (connection == null || player == null) throw new IllegalStateException("Нет соединения с миром");
        camera = call(player,"enum","1389510037");
        proxy = type("961798934").getConstructor(type("1402131154"),type("1500514786"),String.class)
            .newInstance(game,world,"Map export");
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return game.getClass().getClassLoader().loadClass(name);
    }

    // One fixed-size message inside the native dynamic envelope.
    public static byte[] read(DataInput in) throws IOException {
        byte[] body = new byte[10];
        in.readFully(body);
        return body;
    }
    public static void receive(Object source, byte[] body) {
        MapExportView view = current;
        if (view == null || source != view.connection || body.length != 10) return;
        ByteBuffer b = ByteBuffer.wrap(body);
        if (b.get() != VERSION) return;
        int id = b.getInt();
        if (id == view.request) view.response = new Reply(id,b.get() & 255,b.getInt());
    }

    private void send(int size) throws Exception {
        byte[] body = ByteBuffer.allocate(14).put((byte) VERSION).putInt(request).putInt(cx).putInt(cz).put((byte) size).array();
        Object packet = type("szmods.bridge.MapExportRequest").getConstructor(byte[].class).newInstance((Object)body);
        Object envelope = type("385693344").getConstructor(type("499058674")).newInstance(packet);
        call(connection,"else","void",envelope);
        lastSend = System.nanoTime();
    }
    void request(MapExportPlan.Page next) throws Exception {
        release(next);
        page = next;
        int cx=page.x(), cz=page.z(), radius=page.radius();
        if (radius < 1 || radius > 8) throw new IllegalArgumentException("Недопустимый радиус запроса");
        this.cx = cx;
        this.cz = cz;
        this.radius = radius;
        started = System.nanoTime();
        request = IDS.incrementAndGet();
        response = null;
        current = this;
        send(radius);
    }
    boolean tick() throws Exception {
        if (problem != null) throw new IllegalStateException("Ошибка камеры экспорта", problem);
        if (call(game,"throws","1054393445") != world || call(game,"transient","1219970978") != connection
                || call(player,"enum","1389510037") != camera)
            throw new IllegalStateException("Сменился мир или камера");
        long now = System.nanoTime();
        Reply ack = response;
        int reply = ack == null || ack.request != request ? -1 : ack.code;
        if (reply == 0) keep = ack.playerRadius;
        if (reply > 0) throw new IllegalStateException(switch(reply) {
            case 1 -> "Для запроса дальних чанков нужны права редактора";
            case 2 -> "Завершите поездку, полёт или телепортацию и повторите экспорт";
            default -> "Сервер отклонил границы экспорта";
        });
        if (reply < 0 && now - started > 10_000_000_000L)
            throw new IllegalStateException("Сервер не ответил на запрос чанков. Проверьте версию сервера");
        if (now - lastSend > (reply < 0 ? 1_000_000_000L : 4_000_000_000L)) send(radius);
        return reply == 0;
    }

    void aim(double height) throws Exception {
        x = cx * 16.0 + 8;
        y = height;
        z = cz * 16.0 + 8;
        Method pose = proxy.getClass().getMethod("public", double.class,double.class,double.class,float.class,float.class);
        pose.invoke(proxy,x,y,z,0f,75f);
        if (!attached) {
            savedMode = call(camera,"goto","1308185038");
            Object third = type("1308185038").getField("THIRD_PERSON_BACK").get(null);
            call(camera,"abstract","void",third);
            attached = true;
        }
    }

    // Only retire columns introduced by this lease. Player and pre-existing columns
    // are owned by the normal client stream and must survive cancellation.
    private void release(MapExportPlan.Page next) throws Exception {
        if (page == null || call(game,"throws","1054393445") != world) return;
        Object loader = call(world,"short","1554765982");
        Object registry = MapExport.field(loader,"private");
        var chunks = (Collection<?>)call(registry,"do","1018845839");
        Chunk home = MapExport.playerChunk(game);
        if (home == null) return;
        Method unload = loader.getClass().getMethod("implements",type("812508934"));
        for (Object chunk : chunks.toArray()) {
            Chunk c = new Chunk((int)MapExport.field(chunk,"transient"), (int)MapExport.field(chunk,"float"));
            if (!page.requested(c) || initial.contains(c) || next != null && next.requested(c)) continue;
            if (Math.max(Math.abs(c.x()-home.x()),Math.abs(c.z()-home.z())) > keep)
                unload.invoke(loader,chunk);
        }
    }

    public static boolean active() {
        MapExportView view = current;
        return view != null && view.attached;
    }

    public static Object subject(Object original) {
        MapExportView view = current;
        return view != null && view.attached && original == view.player ? view.proxy : null;
    }
    public static boolean camera(Object owner, Object matrix) {
        MapExportView v = current;
        if (v == null || owner != v.camera || !v.attached) return false;
        try {
            Class<?> m = v.type("1102042093");
            Object scratch = m.getConstructor().newInstance();
            Object eye = MapExport.field(owner,"assert");
            eye.getClass().getMethod("enum",double.class,double.class,double.class).invoke(eye,v.x,v.y,v.z);
            call(scratch,"synchronized","1102042093");
            Method rotate = m.getMethod("return",double.class,double.class,double.class,double.class,m);
            rotate.invoke(scratch,Math.toRadians(75),1.,0.,0.,scratch);
            rotate.invoke(scratch,Math.PI,0.,1.,0.,scratch);
            Object offset = v.type("153304200").getConstructor(double.class,double.class,double.class).newInstance(-v.x,-v.y,-v.z);
            call(scratch,"continue","1102042093",offset);
            call(matrix,"interface","1102042093",scratch);
            return true;
        } catch (Exception failure) {
            v.problem = failure;
            return false;
        }
    }
    @Override public void close() {
        if (current != this) return;
        current = null;
        try {
            if (attached) call(camera,"abstract","void",savedMode);
        } catch (Exception failure) {
            System.err.println("[map-export] Camera restore failed: " + failure);
        } finally {
            attached = false;
        }
        try {
            release(null);
        } catch (Exception failure) {
            System.err.println("[map-export] View cleanup failed: " + failure);
        }
        try {
            if (call(game,"transient","1219970978") == connection) send(0);
        } catch (Exception ignored) {
            // The server also releases the lease on expiry or disconnect.
        }
    }
}
