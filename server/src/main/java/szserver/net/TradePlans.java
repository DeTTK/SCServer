package szserver.net;

import java.util.*;
import java.util.function.*;
import szserver.inventory.Inventory;
import szserver.inventory.ItemStack;

/** Pure plans for a single inventory revision. Nothing is withdrawn while planning. */
final class TradePlans {
    private TradePlans() {}

    @FunctionalInterface interface TransferRule { boolean allowed(ItemStack stack) throws Exception; }
    @FunctionalInterface interface ItemPrice { long of(ItemStack stack, long base) throws Exception; }
    record Fetch(List<Contracts.Def> orders, Map<Integer,Integer> required) {}
    record Sale(Inventory.Plan plan, long payment) {}

    static Map<Integer,Integer> reward(Contracts.Def order, Function<String,Integer> resolve) {
        var items = new LinkedHashMap<Integer,Integer>();
        if (order.reward() < 0) throw new IllegalArgumentException("reward_money");
        order.posting().items().forEach((token, count) -> {
            Integer id = resolve.apply(token);
            if (id == null || count <= 0) throw new IllegalArgumentException("reward_item:" + token);
            items.merge(id, count, Math::addExact);
        });
        return Map.copyOf(items);
    }

    // Match the exact acceptance. Re-accepting the same ID while a factory is busy
    // must not complete the new contract with the old request.
    static boolean unchanged(List<Contracts.Active> before, List<Contracts.Active> now, Contracts.Def d) {
        return now.stream().anyMatch(a -> a.id.equals(d.id()) && before.contains(a));
    }

    static Fetch select(List<Contracts.Def> offers, Function<String,Integer> resolve, IntUnaryOperator available) {
        var orders = new ArrayList<Contracts.Def>();
        var required = new LinkedHashMap<Integer,Integer>();
        var remaining = new HashMap<Integer,Integer>();
        for (var order : offers) {
            var id = resolve.apply(order.target());
            if (id == null || order.count() <= 0) continue;
            int left = remaining.computeIfAbsent(id, available::applyAsInt);
            if (left < order.count()) continue;
            remaining.put(id, left - order.count());
            required.merge(id, order.count(), Math::addExact);
            orders.add(order);
        }
        return new Fetch(List.copyOf(orders), Map.copyOf(required));
    }

    static Inventory.Plan remove(Inventory before, Map<Integer,Integer> wanted, TransferRule rule) throws Exception {
        return remove(before, wanted, rule, List.of());
    }
    /** first: cells to take from before the others. */
    static Inventory.Plan remove(Inventory before, Map<Integer,Integer> wanted, TransferRule rule, Collection<Inventory.Address> first) throws Exception {
        var left = new HashMap<>(wanted);
        int total = 0;
        var changes = new LinkedHashMap<Inventory.Address,ItemStack>();
        var order = new LinkedHashSet<>(first);
        order.addAll(before.items().keySet());
        for (var address : order) {
            var item = before.at(address);
            int need = item == null ? 0 : left.getOrDefault(item.id(), 0);
            if (need <= 0 || !address.inBackpack() || !rule.allowed(item)) continue;
            int count = Math.min(need, item.count());
            changes.put(address, count == item.count() ? null : item.count(item.count()-count));
            total = Math.addExact(total, count);
            if (need == count) left.remove(item.id());
            else left.put(item.id(), need - count);
            if (left.isEmpty()) break;
        }
        if (!left.isEmpty() || total == 0) throw new IllegalArgumentException("economy_insufficient_items");
        return before.replace(changes, total);
    }

    /** Compute the result in the space freed by the inputs. If even one stack
     * does not fit, the original revision (including custom NBT) stays intact. */
    static Inventory.Plan exchange(Inventory before, Map<Integer,Integer> required, List<ItemStack> incoming,
                                   TransferRule rule) throws Exception {
        return exchange(before, required, incoming, rule, List.of());
    }
    static Inventory.Plan exchange(Inventory before, Map<Integer,Integer> required, List<ItemStack> incoming,
                                   TransferRule rule, Collection<Inventory.Address> first) throws Exception {
        if (incoming.isEmpty()) throw new IllegalArgumentException("empty_barter");
        if (required.isEmpty()) return GameInventory.receiveAll(before, incoming);
        var debit = remove(before, required, rule, first);
        var credit = GameInventory.receiveAll(debit.after(), incoming);
        var changes = new LinkedHashMap<>(debit.changes());
        changes.putAll(credit.changes());
        return before.replace(changes, credit.moved());
    }

    static Sale sell(Inventory before, List<VendorCart.Ref> refs, List<Traders.Offer> offers, TransferRule rule) throws Exception {
        return sell(before, refs, offers, rule, (stack, base) -> base);
    }
    /** price: what one piece is worth; only for goods sold singly. */
    static Sale sell(Inventory before, List<VendorCart.Ref> refs, List<Traders.Offer> offers, TransferRule rule, ItemPrice price) throws Exception {
        var selected = new LinkedHashMap<Inventory.Address,Integer>();
        var byItem = new LinkedHashMap<Integer,List<Inventory.Address>>();
        for (var ref : refs) {
            var item = before.at(ref.from());
            if (!ref.from().inBackpack() || !ref.matches(item)) throw new IllegalArgumentException("item_changed");
            if (!selected.containsKey(ref.from())) {
                if (!rule.allowed(item)) throw new IllegalArgumentException("personal_item");
                byItem.computeIfAbsent(item.id(), key -> new ArrayList<>()).add(ref.from());
            }
            if (selected.merge(ref.from(),ref.count(),Math::addExact)>item.count())
                throw new IllegalArgumentException("item_changed");
        }
        long paid = 0;
        int sold = 0;
        var changes = new LinkedHashMap<Inventory.Address,ItemStack>();
        for (var entry : byItem.entrySet()) {
            var offer = offers.stream().filter(o -> o.item()==entry.getKey()).findFirst().orElse(null);
            if (offer == null || !offer.locks().isEmpty() || offer.price() <= 0 || offer.count() <= 0) continue;
            int quantity = 0;
            for (var address : entry.getValue()) quantity = Math.addExact(quantity, selected.get(address));
            int bundles = quantity / offer.count();
            int left = bundles * offer.count();
            sold = Math.addExact(sold, left);
            if (offer.count() > 1) paid = Math.addExact(paid, Math.multiplyExact(offer.price(),(long)bundles));
            for (var address : entry.getValue()) {
                if (left == 0) break;
                var stack = before.at(address);
                int n = Math.min(left, selected.get(address));
                if (offer.count() == 1) {
                    long each = price.of(stack, offer.price());
                    if (each <= 0) { sold -= n; left -= n; continue; }
                    paid = Math.addExact(paid, Math.multiplyExact(each,(long)n));
                }
                changes.put(address, n==stack.count()?null:stack.count(stack.count()-n));
                left -= n;
            }
        }
        if (paid == 0 || sold == 0) throw new IllegalArgumentException("nothing_to_sell");
        return new Sale(before.replace(changes, sold), paid);
    }
}
