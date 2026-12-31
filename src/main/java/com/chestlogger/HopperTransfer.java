package com.chestlogger;

import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

import java.util.LinkedHashMap;
import java.util.Map;

/** Server-thread state for one native push or pull, including all its rejected slots. */
public final class HopperTransfer implements AutoCloseable {
    private static HopperTransfer active;
    private final HopperTransfer parent = active;
    private Container from;
    private Container to;
    private int sourceSlot;
    private Map<Storage, Map<InventorySnapshot.ItemKey, Integer>> sources;
    private InventorySnapshot.ItemKey item;
    private Map<Storage, Map<InventorySnapshot.ItemKey, Integer>> destinations;

    public HopperTransfer() { active = this; }

    @Override public void close() { active = parent; }

    /** Called before vanilla extracts anything. Never carry a baseline across hopper calls. */
    public static void prepare(Container from, int slot, Container to) {
        if (active == null || !ChestLoggerCsv.isLogging()) return;
        var transfer = active;
        transfer.sourceSlot = slot;
        if (transfer.from != from || transfer.to != to) {
            transfer.from = from;
            transfer.to = to;
            if (from instanceof CompoundContainer) {
                transfer.sources = new LinkedHashMap<>();
                for (var source : Containers.inContainer(from)) {
                    transfer.sources.put(source, StorageAudit.beforeTransfer(source));
                }
            } else {
                var source = StorageAudit.transferStorage(from);
                var contents = source == null ? null : StorageAudit.beforeTransfer(source);
                transfer.sources = contents == null ? Map.of() : Map.of(source, contents);
            }
            StorageAudit.beforeTransfer(to);
        } else if (from instanceof CompoundContainer) {
            // A later slot can open another half. Capture its generated loot once,
            // after vanilla's getItem and before removal, without reading pending loot.
            for (var entry : transfer.sources.entrySet()) {
                if (entry.getValue() == null && !entry.getKey().lootPending()) {
                    entry.setValue(StorageAudit.beforeTransfer(entry.getKey()));
                }
            }
        }
    }

    /** Only real writes reach here, after vanilla has read (and possibly unpacked) this slot. */
    public static void inserting(Container from, Container to, int slot, ItemStack offered) {
        var transfer = active;
        if (transfer == null || transfer.from != from || transfer.to != to
                || transfer.sources == null || transfer.sources.isEmpty() || !ChestLoggerCsv.isLogging()) return;
        var target = physical(to, slot);
        if (target == null) return;
        if (transfer.destinations == null) {
            transfer.item = new InventorySnapshot.ItemKey(offered);
            transfer.destinations = new LinkedHashMap<>();
        }
        if (transfer.destinations.containsKey(target)) return;
        // A rejected slot's hooks may have changed the receiver since prepare().
        var contents = StorageAudit.beforeTransfer(target);
        if (contents != null) transfer.destinations.put(target, contents);
    }

    private static Storage physical(Container container, int slot) {
        return container instanceof CompoundContainer
                ? Containers.atSlot(container, slot) : StorageAudit.transferStorage(container);
    }

    public static void complete(Container from, Container to, int offered, ItemStack remainder) {
        var transfer = active;
        if (transfer == null || transfer.from != from || transfer.to != to || transfer.destinations == null) return;
        try {
            // Both vanilla callers restore the source on any nonempty remainder.
            if (ChestLoggerCsv.isLogging() && offered > 0 && remainder.isEmpty()) transfer.commit(offered);
        } finally {
            transfer.destinations = null;
            transfer.item = null;
        }
    }

    private void commit(int moved) {
        var source = physical(from, sourceSlot);
        if (source == null) return;
        var sourceBefore = sources.get(source);
        if (sourceBefore == null) return;
        var additions = new LinkedHashMap<Storage, Integer>();
        var after = new LinkedHashMap<Storage, Map<InventorySnapshot.ItemKey, Integer>>();
        int added = 0;
        for (var entry : destinations.entrySet()) {
            var target = entry.getKey();
            var contents = target.contents();
            if (contents == null) return;
            int delta = contents.getOrDefault(item, 0) - entry.getValue().getOrDefault(item, 0);
            if (delta <= 0) return;
            additions.put(target, delta);
            after.put(target, contents);
            added += delta;
        }
        if (added != moved) return;
        var sourceAfter = source.contents();
        if (sourceAfter == null) return;
        // Undo only the successful extraction in a private copy. This separates silent
        // edits during retries (even to the same item) without rereading every failure.
        var beforeSuccess = new LinkedHashMap<>(sourceAfter);
        beforeSuccess.merge(item, moved, Integer::sum);
        if (!sourceBefore.equals(beforeSuccess)) {
            ChestLoggerCsv.auditChanges(null, source, sourceBefore, beforeSuccess, "STORAGE_");
        }
        ChestLoggerCsv.hopperTransferred(source, additions, item.stack());
        StorageAudit.acknowledgeMenu(source, sourceAfter);
        // A modded setItem/setChanged hook can also touch other items during the write.
        after.forEach((target, contents) -> reconcile(target, destinations.get(target), contents, item, additions.get(target)));
    }

    public static void collected(Storage source, Storage target, Map<InventorySnapshot.ItemKey, Integer> before,
                                 ItemStack original, int moved) {
        if (!ChestLoggerCsv.isLogging()) return;
        var item = new InventorySnapshot.ItemKey(original);
        var after = target.contents();
        if (after == null) return;
        if (before == null) before = StorageAudit.baseline(target); // Vanilla may have generated loot during insertion.
        ChestLoggerCsv.hopperTransferred(source, Map.of(target, moved), item.stack());
        reconcile(target, before, after, item, moved);
    }

    private static void reconcile(Storage target, Map<InventorySnapshot.ItemKey, Integer> before,
                                  Map<InventorySnapshot.ItemKey, Integer> after, InventorySnapshot.ItemKey item, int moved) {
        if (before != null) {
            var expected = new LinkedHashMap<>(before);
            expected.merge(item, moved, Integer::sum);
            if (!expected.equals(after)) {
                ChestLoggerCsv.auditChanges(null, target, expected, after, "STORAGE_");
            }
        }
        StorageAudit.acknowledgeMenu(target, after);
    }
}
