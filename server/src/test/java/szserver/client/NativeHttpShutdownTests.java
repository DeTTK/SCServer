package szserver.client;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class NativeHttpShutdownTests {
    public static void main(String[] args) throws Exception {
        var owned = Executors.newCachedThreadPool();
        var other = Executors.newCachedThreadPool();
        try {
            owned.submit(() -> {}).get(3, TimeUnit.SECONDS);
            var closed = new AtomicBoolean();
            ClientStateAdapter.closeHttpTransport(owned, () -> {
                if (!owned.isShutdown()) throw new AssertionError("still accepting requests");
                closed.set(true);
            });
            if (!owned.isTerminated() || !closed.get()) throw new AssertionError("idle workers");
            other.submit(() -> {}).get(3, TimeUnit.SECONDS);
        } finally {
            owned.shutdownNow();
            other.shutdownNow();
        }

        // Closing the transport unblocks a request that was already running.
        var active = Executors.newCachedThreadPool();
        var ready = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        try {
            var task = active.submit(() -> {
                ready.countDown();
                return released.await(5, TimeUnit.SECONDS);
            });
            if (!ready.await(3, TimeUnit.SECONDS)) throw new AssertionError("worker unavailable");
            ClientStateAdapter.closeHttpTransport(active, released::countDown);
            if (!task.get(3, TimeUnit.SECONDS) || !active.isTerminated())
                throw new AssertionError("active request not drained");
        } finally {
            released.countDown();
            active.shutdownNow();
        }

        var failing = Executors.newCachedThreadPool();
        try {
            failing.submit(() -> {}).get(3, TimeUnit.SECONDS);
            IOException original = new IOException("transport close");
            try {
                ClientStateAdapter.closeHttpTransport(failing, () -> { throw original; });
                throw new AssertionError("missing close failure");
            } catch (IOException expected) {
                if (expected != original || !failing.awaitTermination(3, TimeUnit.SECONDS))
                    throw new AssertionError("pool leaked after close failure");
            }
        } finally {
            failing.shutdownNow();
        }
        System.out.println("PASS native HTTP shutdown, loader isolation, active and failed requests");
    }
}
