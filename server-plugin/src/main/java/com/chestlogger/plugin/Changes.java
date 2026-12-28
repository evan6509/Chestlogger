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
import org.bukkit.inventory.ItemStack;

import java.util.HashSet;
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

    private static final class Pending {
        final Map<Item, Integer> before;
        final Action action;
        final Set<Item> outgoing = new HashSet<>();

        Pending(Map<Item, Integer> before, Action action) {
            this.before = before;
            this.action = action;
        }
    }

    void observe(List<Storage> targets, Action action) {
        if (!log.active() || action == null) return;
        for (Storage target : targets) {
            var before = target.read(platform);
            if (before == null) continue;
            finish(target, before);
            Object key = target.site().key();
            var observation = new Pending(before, action);
            pending.put(key, observation);
            Runnable discard = () -> pending.remove(key, observation);
            // Retired callbacks only release Java state. They must never touch the server.
            try {
                platform.next(target.location(), target.entity(), () -> {
                    if (pending.remove(key, observation) && log.active()) {
                        compare(target.site(), observation, target.read(platform));
                    }
                }, discard);
            } catch (RuntimeException failure) {
                discard.run();
                throw failure;
            }
        }
    }

    void finish(Storage target, Map<Item, Integer> after) {
        var previous = pending.remove(target.site().key());
        if (previous != null) compare(target.site(), previous, after);
    }

    void transfer(List<Storage> sources, List<Storage> destinations, ItemStack offered) {
        var item = Item.of(offered);
        if (item == null) return;
        // The source slot can be temporarily decremented or resized during this event.
        // Never use its current count as a baseline or count its loss twice.
        for (Storage source : sources) {
            var previous = pending.get(source.site().key());
            if (previous != null) previous.outgoing.add(item);
        }
        Site from = sources.size() == 1 ? sources.getFirst().site() : null;
        observe(destinations, new Action(null, from, null, offered));
    }

    private void compare(Site site, Pending observation, Map<Item, Integer> after) {
        if (after == null) return;
        var action = observation.action;
        var batch = new Batch(action.stamp);
        for (var change : InventoryDiff.between(observation.before, after)) {
            Item item = change.item();
            int delta = change.delta();
            if (delta < 0 && observation.outgoing.contains(item)) continue;
            int matched = action.claim(item, delta);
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
    }

    void clear() { pending.clear(); }
}
