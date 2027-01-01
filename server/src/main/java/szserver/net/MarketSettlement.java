package szserver.net;

import com.google.gson.JsonObject;
import szserver.inventory.Inventory;
import szserver.inventory.InventoryJournal;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Network-owner projection of current trade state. A single inventory-writer entry
 * contains every changed wallet, letter, lot and (if present) the inventory delta.
 * In resident worlds, confirmations must also cross the world save fence.
 */
final class MarketSettlement {
    private static final long COALESCE = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long RETRY = TimeUnit.SECONDS.toNanos(3);
    private final InventoryJournal journal;
    private final Economy economy;
    private final PostOffice post;
    private final Contracts contracts;
    private final List<Consumer<JsonObject>> others = new ArrayList<>();
    private final LongSupplier persisted;
    private final Supplier<CompletableFuture<?>> save;
    private final Consumer<String> warn;
    private final ArrayDeque<Receipt> receipts = new ArrayDeque<>();
    private record Receipt(CompletableFuture<Long> target, Runnable action) {}
    private CompletableFuture<Void> last = CompletableFuture.completedFuture(null);
    private CompletableFuture<?> saving;
    private volatile Throwable failed;
    private long nextSave;
    private boolean retrying;
    private long retries, confirmed;

    MarketSettlement(InventoryJournal journal, Economy economy, PostOffice post, Contracts contracts, LongSupplier persisted,
                     Supplier<CompletableFuture<?>> save, Consumer<String> warn) {
        this.journal = journal;
        this.economy = economy;
        this.post = post;
        this.contracts = contracts;
        this.persisted = persisted;
        this.save = save;
        this.warn = warn;
    }

    /** More state that is written together with the inventories. */
    void also(Consumer<JsonObject> changes) { others.add(changes); }

    boolean available() { return failed == null && !retrying && receipts.size() < 1024; }

    private CompletableFuture<Void> submit(UUID id, Inventory.Plan plan) {
        var changes = new JsonObject();
        economy.drainChanges(changes);
        post.drainChanges(changes);
        contracts.drainChanges(changes);
        others.forEach(o -> o.accept(changes));
        // Pure item-for-item barter still crosses the same world save fence.
        if (changes.isEmpty() && plan == null) return last;
        last = journal.commitMarket(id, plan, changes);
        last.whenComplete((ignored, error) -> { if (error != null) failed = error; });
        return last;
    }

    CompletableFuture<Void> commit(UUID id, Inventory.Plan plan, Runnable change) {
        if (!available()) throw new IllegalStateException("market_busy");
        change.run();
        return submit(id, plan);
    }

    // Can also be called after a successful combined inventory write.
    void confirm(Runnable acknowledgement) {
        var target = submit(null, null).thenApply(ignored -> journal.memoryRevision());
        if (receipts.isEmpty() && !retrying) nextSave = System.nanoTime() + COALESCE;
        receipts.addLast(new Receipt(target, acknowledgement));
    }

    void advance(long now) {
        if (failed != null) {
            if (!retrying) {
                retrying = true;
                warn.accept("Запись сделки отклонена. Торговля остановлена до восстановления сервера.");
                System.err.println("[Market] transaction failed: " + failed);
            }
            return;
        }
        submit(null, null); // Passive changes do not force a full save.
        if (saving != null && saving.isDone()) {
            try { saving.join(); }
            catch (RuntimeException error) {
                if (!retrying) warn.accept("Сохранение задерживается. Сервер повторит запись, не отправляйте сделку заново.");
                System.err.println("[Market] world save failed: " + error);
                retrying = true;
                retries++;
                nextSave = now + RETRY;
            } finally { saving = null; }
        }
        long durable = persisted.getAsLong();
        while (!receipts.isEmpty()) {
            var receipt = receipts.peekFirst();
            if (!receipt.target.isDone() || receipt.target.isCompletedExceptionally()) return;
            if (receipt.target.join() > durable) break;
            receipts.removeFirst();
            confirmed++;
            try { receipt.action.run(); }
            catch (RuntimeException disconnected) { System.err.println("[Market] notification: " + disconnected); }
        }
        if (receipts.isEmpty()) { retrying = false; return; }
        if (saving == null && now - nextSave >= 0) {
            nextSave = now + COALESCE;
            try { saving = save.get(); }
            catch (RuntimeException error) { saving = CompletableFuture.failedFuture(error); }
        }
    }

    // After outstanding inventory callbacks, before sealing the final character cut.
    // The normal world shutdown performs the final disk save.
    void finish() {
        submit(null, null).orTimeout(10, TimeUnit.SECONDS).join();
        if (failed != null) throw new IllegalStateException("market_write_failed", failed);
    }

    Map<String, Object> status() {
        return Map.of("pending", receipts.size(), "confirmed", confirmed, "saveRetries", retries,
            "retrying", retrying, "writerFailed", failed != null);
    }
}
