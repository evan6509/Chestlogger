package com.chestlogger.plugin;

import com.chestlogger.csv.InventoryDiff;
import com.chestlogger.plugin.AuditLog.Actor;
import com.chestlogger.plugin.AuditLog.Batch;
import com.chestlogger.plugin.AuditLog.Item;
import com.chestlogger.plugin.AuditLog.Site;
import com.chestlogger.plugin.AuditLog.Stamp;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Delimit observations at the next event on this inventory or its next owning tick. */
final class Changes {
    private final Platform platform;
    private final AuditLog log;
    private final Map<Object, Pending> pending = new ConcurrentHashMap<>();

    Changes(Platform platform, AuditLog log) {
        this.platform = platform;
        this.log = log;
    }

    // The same action may span both halves of a double chest. Share one budget,
    // never attributing more than the proposed stack even across callbacks.
    static final class Action {
        private final Stamp stamp = new Stamp();
        private final Actor actor;
        private final Site source;
        private final Item take;
        private final Item put;
        private Offer offer;
        private Map<Site, Integer> dragLimits;
        private int takeLimit;
        private int putLimit;

        Action(Actor actor, Site source, ItemStack take, ItemStack put) {
            this.actor = actor;
            this.source = source;
            this.take = Item.of(take);
            this.put = Item.of(put);
            takeLimit = take == null ? 0 : take.getAmount();
            putLimit = put == null ? 0 : put.getAmount();
        }

        static Action click(InventoryClickEvent event, Player player) {
            boolean top = event.getRawSlot() >= 0 && event.getRawSlot() < event.getInventory().getSize();
            var actor = Actor.of(player);
            var current = event.getCurrentItem();
            return switch (event.getAction()) {
                case MOVE_TO_OTHER_INVENTORY -> top ? new Action(actor, null, current, null)
                        : new Action(actor, null, null, current);
                case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, PICKUP_SOME, DROP_ALL_SLOT, DROP_ONE_SLOT -> {
                    if (!top) yield null;
                    var take = new Action(actor, null, current, null);
                    take.takeLimit = switch (event.getAction()) {
                        case PICKUP_ONE, DROP_ONE_SLOT -> Math.min(1, take.takeLimit);
                        case PICKUP_HALF -> (take.takeLimit + 1) / 2;
                        default -> take.takeLimit;
                    };
                    yield take;
                }
                case PLACE_ALL, PLACE_ONE, PLACE_SOME -> {
                    if (!top) yield null;
                    var put = new Action(actor, null, null, event.getCursor());
                    if (event.getAction() == org.bukkit.event.inventory.InventoryAction.PLACE_ONE) {
                        put.putLimit = Math.min(1, put.putLimit);
                    }
                    yield put;
                }
                case SWAP_WITH_CURSOR -> top ? new Action(actor, null, current, event.getCursor()) : null;
                case HOTBAR_MOVE_AND_READD, HOTBAR_SWAP -> {
                    if (!top) yield null;
                    var incoming = event.getClick() == ClickType.SWAP_OFFHAND ? player.getInventory().getItemInOffHand()
                            : event.getHotbarButton() >= 0 ? player.getInventory().getItem(event.getHotbarButton()) : null;
                    yield new Action(actor, null, current, incoming);
                }
                case COLLECT_TO_CURSOR -> {
                    var collect = new Action(actor, null, event.getCursor(), null);
                    if (collect.take != null) collect.takeLimit = Math.max(0,
                            event.getCursor().getMaxStackSize() - event.getCursor().getAmount());
                    yield collect;
                }
                default -> null;
            };
        }

        static Action drag(Actor actor, InventoryDragEvent event, Platform platform, List<Storage> targets) {
            var action = new Action(actor, null, null, event.getOldCursor());
            action.dragLimits = new HashMap<>();
            int remaining = event.getCursor() == null ? 0 : event.getCursor().getAmount();
            action.putLimit = Math.max(0, action.putLimit - remaining);
            var inventory = event.getInventory();
            if (inventory instanceof DoubleChestInventory chest) {
                int split = chest.getLeftSide().getSize();
                action.dragSlots(event, Storage.resolve(platform, chest.getLeftSide()), 0, split);
                action.dragSlots(event, Storage.resolve(platform, chest.getRightSide()), split, inventory.getSize());
            } else action.dragSlots(event, targets, 0, inventory.getSize());
            return action;
        }

        private void dragSlots(InventoryDragEvent event, List<Storage> side, int start, int end) {
            if (side.size() != 1 || put == null) return;
            int deposited = 0;
            for (var entry : event.getNewItems().entrySet()) {
                int slot = entry.getKey();
                if (slot < start || slot >= end) continue;
                var stack = entry.getValue();
                if (!put.equals(Item.of(stack))) continue;
                var old = event.getInventory().getItem(slot);
                int previous = put.equals(Item.of(old)) ? old.getAmount() : 0;
                deposited += Math.max(0, stack.getAmount() - previous);
            }
            dragLimits.put(side.getFirst().site(), deposited);
        }

        synchronized int claim(Site site, Item item, int delta) {
            if (delta > 0 && item.equals(put)) {
                int count = Math.min(delta, putLimit);
                if (dragLimits != null) {
                    int available = dragLimits.getOrDefault(site, 0);
                    count = Math.min(count, available);
                    dragLimits.put(site, available - count);
                }
                putLimit -= count;
                return count;
            }
            if (delta < 0 && item.equals(take)) {
                int count = Math.min(-delta, takeLimit);
                takeLimit -= count;
                return -count;
            }
            return 0;
        }
    }

    // Destination callbacks can run after the source, or on another region. Only
    // immutable item deltas cross that boundary, never inventories or world reads.
    private static final class Offer {
        final CompletableFuture<Integer> accepted = new CompletableFuture<>();
        final int limit;
        final boolean linked;
        int remaining;
        int gained;
        boolean unavailable;

        Offer(int limit, boolean linked, int destinations) {
            this.limit = limit;
            this.linked = linked;
            remaining = destinations;
            if (destinations == 0) accepted.complete(limit);
        }

        synchronized void finish(int amount, boolean available) {
            gained += amount;
            unavailable |= !available;
            if (--remaining == 0) accepted.complete(unavailable ? limit : gained);
        }
    }

    private static final class Pending {
        final Storage target;
        final Object generation;
        final Map<Item, Integer> before;
        final Action action;
        final Map<Item, List<Offer>> outgoing = new HashMap<>();

        Pending(Storage target, Object generation, Map<Item, Integer> before, Action action) {
            this.target = target;
            this.generation = generation;
            this.before = before;
            this.action = action;
        }
    }

    void observe(List<Storage> targets, Action action) {
        if (!log.active() || action == null) return;
        for (Storage target : targets) {
            var before = target.read(platform);
            if (before == null) {
                if (action.offer != null) action.offer.finish(0, false);
                continue;
            }
            Object key = target.site().key();
            var previous = pending.get(key);
            if (previous != null && previous.target.entity() == target.entity()
                    && previous.target.location().getWorld() == target.location().getWorld()
                    && pending.replace(key, previous, new Pending(target, previous.generation, before, action))) {
                compare(previous, before);
                continue;
            }
            Object generation = new Object();
            var displaced = pending.put(key, new Pending(target, generation, before, action));
            if (displaced != null) compare(displaced, null);
            schedule(target, key, generation);
        }
    }

    private void schedule(Storage target, Object key, Object generation) {
        Runnable discard = () -> wake(key, generation, false);
        try {
            platform.next(target.location(), target.entity(), () -> wake(key, generation, true), discard);
        } catch (RuntimeException failure) {
            discard.run();
            throw failure;
        }
    }

    private void wake(Object key, Object generation, boolean available) {
        Pending current;
        do {
            current = pending.get(key);
            if (current == null || current.generation != generation) return;
        } while (!pending.remove(key, current));
        compare(current, available && log.active() ? current.target.read(platform) : null);
    }

    void finish(Storage target, Map<Item, Integer> after) {
        var previous = pending.remove(target.site().key());
        if (previous != null) compare(previous, after);
    }

    void transfer(List<Storage> sources, List<Storage> destinations, ItemStack offered) {
        var item = Item.of(offered);
        if (item == null) return;
        Site from = sources.size() == 1 ? sources.getFirst().site() : null;
        var action = new Action(null, from, null, offered);
        // The source may be temporarily decremented during dispatch.
        for (Storage source : sources) {
            var previous = pending.get(source.site().key());
            if (previous == null) continue;
            if (action.offer == null) action.offer = new Offer(offered.getAmount(), from != null, destinations.size());
            previous.outgoing.computeIfAbsent(item, ignored -> new ArrayList<>()).add(action.offer);
        }
        observe(destinations, action);
    }

    private void compare(Pending observation, Map<Item, Integer> after) {
        var action = observation.action;
        if (after == null) {
            if (action.offer != null) action.offer.finish(0, false);
            return;
        }
        var site = observation.target.site();
        var batch = new Batch(action.stamp);
        int gained = 0;
        for (var change : InventoryDiff.between(observation.before, after)) {
            Item item = change.item();
            int delta = change.delta();
            var offers = observation.outgoing.get(item);
            if (delta < 0 && offers != null) {
                reconcileLoss(site, action, item, delta, offers);
                continue;
            }
            int matched = action.claim(site, item, delta);
            if (matched > 0) gained += matched;
            if (matched != 0 && action.source != null) {
                batch.row(action.source, null, "HOPPER_REMOVE", item, -matched, site);
                batch.row(site, null, "HOPPER_ADD", item, matched, action.source);
                delta -= matched;
            } else if (matched != 0 && action.actor != null) {
                batch.row(site, action.actor, matched > 0 ? "ADD" : "REMOVE", item, matched, null);
                delta -= matched;
            }
            if (delta != 0) batch.row(site, null, delta > 0 ? "STORAGE_ADD" : "STORAGE_REMOVE", item, delta, null);
        }
        log.write(batch);
        if (action.offer != null) action.offer.finish(gained, true);
    }

    private void reconcileLoss(Site site, Action action, Item item, int delta, List<Offer> offers) {
        CompletableFuture.allOf(offers.stream().map(o -> o.accepted).toArray(CompletableFuture[]::new)).thenRun(() -> {
            // Paired gains already have a source row. An unresolved offer can
            // limit attribution, but never erase an observed unpaired loss.
            int loss = -delta;
            long ambiguous = 0;
            for (var offer : offers) {
                int maximum = offer.accepted.join();
                int paired = offer.linked ? offer.gained : 0;
                loss -= Math.min(loss, paired);
                ambiguous += maximum - paired;
            }
            var batch = new Batch(action.stamp);
            int matched = action.claim(site, item, -(int) Math.max(0, loss - ambiguous));
            if (matched != 0 && action.actor != null) {
                batch.row(site, action.actor, "REMOVE", item, matched, null);
                loss += matched;
            }
            if (loss > 0) batch.row(site, null, "STORAGE_REMOVE", item, -loss, null);
            log.write(batch);
        });
    }

    void clear() { pending.clear(); }
}
