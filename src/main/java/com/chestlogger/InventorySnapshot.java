package com.chestlogger;

import com.chestlogger.mixin.ItemStackComponentsAccessor;
import com.chestlogger.mixin.PatchedComponentsAccessor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class InventorySnapshot {
    /** A private, count-normalized copy keeps component changes distinct and keys immutable. */
    public static final class ItemKey {
        private final ItemStack stack;
        private final int hash;

        public ItemKey(ItemStack stack) {
            this.stack = stack.copyWithCount(1);
            // Native component writes detach from this copy. Cache its hash for merges and diffs.
            this.hash = ItemStack.hashItemAndComponents(this.stack);
        }
        public ItemStack stack() { return stack.copy(); }

        @Override
        public boolean equals(Object other) {
            return other instanceof ItemKey key && ItemStack.isSameItemSameComponents(stack, key.stack);
        }

        @Override
        public int hashCode() { return hash; }
    }

    private InventorySnapshot() { }

    /** Server-thread cache: compare every slot before reusing immutable totals. */
    public static final class Cache {
        private int[] counts;
        private ItemStack[] stacks;
        private Object[] patches;
        private ItemKey[] keys;
        private Map<ItemKey, Integer> totals = Map.of();

        public Map<ItemKey, Integer> contents(Iterable<ItemStack> inventory) {
            int size = counts == null ? 0 : counts.length;
            int slot = 0;
            boolean unchanged = true;
            for (var stack : inventory) {
                int count = stack.getCount();
                if (slot >= size || stack != stacks[slot] || count != counts[slot]
                        || count != 0 && patch(stack) != patches[slot]) {
                    unchanged = false;
                    break;
                }
                slot++;
            }
            if (unchanged && slot == size) return totals;

            return refresh(inventory, size);
        }

        private Map<ItemKey, Integer> refresh(Iterable<ItemStack> inventory, int size) {
            var current = new ArrayList<ItemStack>(size);
            for (var stack : inventory) current.add(stack);
            var nextStacks = current.toArray(ItemStack[]::new);
            var nextCounts = new int[nextStacks.length];
            var nextPatches = new Object[nextStacks.length];
            var nextKeys = new ItemKey[nextStacks.length];
            int occupied = 0;
            boolean sameKeys = nextStacks.length == size;
            for (int i = 0; i < nextStacks.length; i++) {
                var stack = nextStacks[i];
                if (!stack.isEmpty()) {
                    occupied++;
                    nextCounts[i] = stack.getCount();
                    nextPatches[i] = patch(stack);
                    nextKeys[i] = i < size ? keyFor(i, stack, nextPatches[i]) : new ItemKey(stack);
                }
                if (sameKeys && nextKeys[i] != keys[i]) sameKeys = false;
            }

            // Reuse totals only for exact slot-for-slot copies without merged duplicates.
            // On count changes, sum current counts in slot order instead of applying deltas
            // to groups that may have split since the last observation.
            if (!sameKeys || occupied != totals.size() || !Arrays.equals(counts, nextCounts)) {
                var updated = aggregate(nextKeys, nextCounts);
                if (sameKeys && updated.size() != totals.size()) {
                    // A component value was mutated directly without replacing its patch.
                    // Regroup with fresh hashes so lookups by the new variants work too.
                    for (int i = 0; i < nextKeys.length; i++) {
                        if (nextKeys[i] != null) nextKeys[i] = new ItemKey(nextStacks[i]);
                    }
                    updated = aggregate(nextKeys, nextCounts);
                }
                totals = Collections.unmodifiableMap(updated);
            }
            stacks = nextStacks;
            counts = nextCounts;
            patches = nextPatches;
            keys = nextKeys;
            return totals;
        }

        private static Map<ItemKey, Integer> aggregate(ItemKey[] keys, int[] counts) {
            var updated = new LinkedHashMap<ItemKey, Integer>();
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] != null) updated.merge(keys[i], counts[i], Integer::sum);
            }
            return updated;
        }

        private ItemKey keyFor(int slot, ItemStack stack, Object patch) {
            var key = keys[slot];
            // Independent patches can hold equal but separately mutable values. Keep their own keys.
            if (key == null || patch != patches[slot]) return new ItemKey(stack);
            if (stack == stacks[slot]) return key;

            // A direct edit to a shared component can leave the keys equal but the old hash stale.
            // Normalizing the replacement also arms copy-on-write for later native edits.
            var replacement = new ItemKey(stack);
            return key.hashCode() == replacement.hashCode() && key.equals(replacement) ? key : replacement;
        }

        private static Object patch(ItemStack stack) {
            var components = ((ItemStackComponentsAccessor) (Object) stack).chestlogger$getComponents();
            return ((PatchedComponentsAccessor) (Object) components).chestlogger$getPatch();
        }
    }

    public static Map<ItemKey, Integer> contents(Iterable<ItemStack> container) {
        Map<ItemKey, Integer> result = new LinkedHashMap<>();
        for (ItemStack stack : container) {
            if (!stack.isEmpty()) result.merge(new ItemKey(stack), stack.getCount(), Integer::sum);
        }
        return result;
    }

    public static Map<Storage, Map<ItemKey, Integer>> capture(AbstractContainerMenu menu, ServerPlayer player) {
        if (!ChestLoggerCsv.isLogging()) return Map.of();
        var containers = Containers.inMenu(menu, player);
        if (containers.isEmpty()) return Map.of();

        Map<Storage, Map<ItemKey, Integer>> result = LinkedHashMap.newLinkedHashMap(containers.size());
        for (var container : containers) {
            var contents = StorageAudit.beforeMenu(container);
            if (!ChestLoggerCsv.isLogging()) return Map.of();
            if (contents != null) result.put(container, contents);
        }
        StorageAudit.beginMenu(player, result);
        return result;
    }
}
