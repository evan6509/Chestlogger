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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        private int takeHalf = -1;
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
            Action action = switch (event.getAction()) {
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
            // Except for collection, a slot withdrawal cannot take from the other half.
            if (action != null && action.take != null && event.getInventory() instanceof DoubleChestInventory
                    && event.getAction() != org.bukkit.event.inventory.InventoryAction.COLLECT_TO_CURSOR) {
                action.takeHalf = event.getRawSlot() < event.getInventory().getSize() / 2 ? 0 : 1;
            }
            return action;
        }

        static Action drag(Actor actor, InventoryDragEvent event) {
            var action = new Action(actor, null, null, event.getOldCursor());
            if (event.getCursor() != null) {
                action.putLimit = Math.max(0, action.putLimit - event.getCursor().getAmount());
            }
            return action;
        }

        synchronized int claim(Item item, int delta) {
            if (delta > 0 && item.equals(put)) {
                int count = Math.min(delta, putLimit);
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

    // One offer is shared by both source halves. Only destination gains spend its budget.
    private static final class Offer {
        final Item item;
        final int limit;
        final boolean paired;
        int accepted;
        boolean incomplete;

        Offer(Action action, boolean incomplete) {
            item = action.put;
            limit = action.putLimit;
            paired = action.source != null;
            this.incomplete = incomplete;
        }

        int unattributed() {
            int possible = incomplete ? limit : accepted;
            return paired ? possible - accepted : possible;
        }
    }

    // A group waits for its own snapshots and any later offers from those inventories.
    // Dependencies always point to newer groups, even when items travel A -> B -> A.
    private static final class Observation {
        final Action action;
        final List<Pending> targets = new ArrayList<>();
        final List<Observation> predecessors = new ArrayList<>();
        final Offer offer;
        private int remaining = 1; // registration itself
        private boolean discarded;

        Observation(Action action, Offer offer) {
            this.action = action;
            this.offer = offer;
        }

        synchronized void awaitResult() { remaining++; }

        synchronized boolean release(boolean discard) {
            discarded |= discard;
            return --remaining == 0;
        }
    }

    private static final class Pending {
        final Observation observation;
        final Site site;
        final boolean canTake;
        final Map<Item, Integer> before;
        final List<Offer> outgoing = new ArrayList<>();
        Map<Item, Integer> after;

        Pending(Observation observation, Site site, boolean canTake, Map<Item, Integer> before) {
            this.observation = observation;
            this.site = site;
            this.canTake = canTake;
            this.before = before;
        }

        // Undo only paired removals. Recover a netted-out gain for a matching incoming
        // action (e.g. a hopper chain), but never manufacture an unrelated addition.
        void reconcile() {
            for (var offer : outgoing) {
                if (!offer.paired || offer.accepted == 0) continue;
                int loss = before.getOrDefault(offer.item, 0) - after.getOrDefault(offer.item, 0);
                int count = offer.item.equals(observation.action.put) ? offer.accepted
                        : Math.min(offer.accepted, Math.max(0, loss));
                if (count > 0) after.merge(offer.item, count, Integer::sum);
            }
        }
    }

    void observe(List<Storage> targets, Action action) {
        if (log.active() && action != null) observe(targets, new Observation(action, null));
    }

    private void observe(List<Storage> targets, Observation observation) {
        boolean registered = false;
        try {
            for (int index = 0; index < targets.size(); index++) {
                var target = targets.get(index);
                var before = target.read(platform);
                if (before == null) continue;
                finish(target, before);
                Object key = target.site().key();
                int half = observation.action.takeHalf;
                var part = new Pending(observation, target.site(), half < 0 || (targets.size() == 2 && half == index), before);
                observation.targets.add(part);
                observation.awaitResult();
                pending.put(key, part);
                schedule(target, key, part);
            }
            if (observation.offer != null && observation.targets.size() != targets.size()) {
                observation.offer.incomplete = true;
            }
            registered = true;
        } finally {
            release(observation, !registered);
        }
    }

    private void schedule(Storage target, Object key, Pending part) {
        Runnable discard = () -> {
            if (pending.remove(key, part)) release(part.observation, true);
        };
        try {
            platform.next(target.location(), target.entity(), () -> {
                if (!pending.remove(key, part)) return;
                try {
                    if (log.active()) part.after = target.read(platform);
                } finally {
                    release(part.observation, false);
                }
            }, discard);
        } catch (RuntimeException failure) {
            discard.run();
            throw failure;
        }
    }

    void finish(Storage target, Map<Item, Integer> after) {
        var part = pending.remove(target.site().key());
        if (part == null) return;
        // A boundary snapshot can also be the next action's baseline. Never edit it in place.
        part.after = after == null || part.outgoing.isEmpty() ? after : new LinkedHashMap<>(after);
        release(part.observation, false);
    }

    void transfer(List<Storage> sources, List<Storage> destinations, ItemStack offered) {
        transfer(sources, destinations, offered, false);
    }

    void transfer(List<Storage> sources, List<Storage> destinations, ItemStack offered, boolean incompleteDestination) {
        if (!log.active()) return;
        Site from = sources.size() == 1 ? sources.getFirst().site() : null;
        var action = new Action(null, from, null, offered);
        if (action.put == null) return;
        var offer = new Offer(action, incompleteDestination || destinations.isEmpty());
        var transfer = new Observation(action, offer);
        // The source stack may be temporarily removed or resized in the event.
        // Attach to the exact pending observation without reading that stack.
        for (Storage source : sources) {
            var previous = pending.get(source.site().key());
            if (previous == null) continue;
            previous.outgoing.add(offer);
            previous.observation.awaitResult();
            transfer.predecessors.add(previous.observation);
        }
        observe(destinations, transfer);
    }

    // Only the last callback works on saved Java data. Never wait on another region,
    // access its inventory, or recurse down a potentially long hopper chain.
    private void release(Observation observation, boolean discard) {
        if (!observation.release(discard)) return;
        var ready = new ArrayDeque<Observation>();
        ready.add(observation);
        while (!ready.isEmpty()) {
            var current = ready.removeFirst();
            // Retirement and scheduler rejection release dependencies without doing I/O.
            if (!current.discarded && log.active()) compare(current);
            for (var previous : current.predecessors) {
                if (previous.release(current.discarded)) ready.add(previous);
            }
        }
    }

    private void compare(Observation observation) {
        var action = observation.action;
        var batch = new Batch(action.stamp);
        Set<Offer> unpaired = new HashSet<>();
        int loss = 0;
        for (var part : observation.targets) {
            if (part.after == null) {
                if (observation.offer != null) observation.offer.incomplete = true;
                continue;
            }
            part.reconcile();
            if (action.take != null) {
                loss += Math.max(0, part.before.getOrDefault(action.take, 0) - part.after.getOrDefault(action.take, 0));
                for (var offer : part.outgoing) {
                    if (offer.item.equals(action.take) && offer.unattributed() > 0) unpaired.add(offer);
                }
            }
        }
        // A double source has no reliable hopper endpoint. Keep its physical losses
        // as storage rows, reserving the accepted amount just once across both halves.
        // An unreadable destination is not evidence that the offer was rejected.
        for (var offer : unpaired) loss -= offer.unattributed();
        int available = Math.max(0, loss);
        for (var part : observation.targets) {
            if (part.after == null) continue;
            for (var change : InventoryDiff.between(part.before, part.after)) {
                Item item = change.item();
                int delta = change.delta();
                int eligible = part.canTake ? Math.max(delta, -available) : Math.max(delta, 0);
                int matched = action.claim(item, eligible);
                if (matched < 0) available += matched;
                if (matched > 0 && observation.offer != null) observation.offer.accepted += matched;
                if (matched != 0 && action.source != null) {
                    batch.row(action.source, null, "HOPPER_REMOVE", item, -matched, part.site);
                    batch.row(part.site, null, "HOPPER_ADD", item, matched, action.source);
                    delta -= matched;
                } else if (matched != 0 && action.actor != null) {
                    batch.row(part.site, action.actor, matched > 0 ? "ADD" : "REMOVE", item, matched, null);
                    delta -= matched;
                }
                if (delta != 0) batch.row(part.site, null, delta > 0 ? "STORAGE_ADD" : "STORAGE_REMOVE", item, delta, null);
            }
        }
        log.write(batch);
    }

    void clear() { pending.clear(); }
}
