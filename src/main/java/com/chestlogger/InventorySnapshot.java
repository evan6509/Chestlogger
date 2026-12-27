package com.chestlogger;

import com.chestlogger.mixin.ItemStackComponentsAccessor;
import com.chestlogger.mixin.PatchedComponentsAccessor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.ArrayList;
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
            // The private copy is immutable. Snapshot merges and diffs can share one component hash.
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

            var current = new ArrayList<ItemStack>();
            for (var stack : inventory) current.add(stack);
            // ItemKey copies mark every populated stack's component patch copy-on-write.
            // Keep that patch identity as an exact token: native component mutators must
            // replace it before writing. Count is captured separately; a different stack
            // always rebuilds (its item and component prototype may differ).
            var updated = new LinkedHashMap<ItemKey, Integer>();
            var nextStacks = current.toArray(ItemStack[]::new);
            var nextCounts = new int[nextStacks.length];
            var nextPatches = new Object[nextStacks.length];
            var nextKeys = new ItemKey[nextStacks.length];
            for (int i = 0; i < nextStacks.length; i++) {
                var stack = nextStacks[i];
                if (stack.isEmpty()) continue;
                nextCounts[i] = stack.getCount();
                nextPatches[i] = patch(stack);
                // Counts do not affect normalized keys. Reuse only the same stack and patch.
                var key = i < size && keys[i] != null && stack == stacks[i] && nextPatches[i] == patches[i]
                        ? keys[i] : new ItemKey(stack);
                nextKeys[i] = key;
                updated.merge(key, nextCounts[i], Integer::sum);
            }
            stacks = nextStacks;
            counts = nextCounts;
            patches = nextPatches;
            keys = nextKeys;
            totals = Collections.unmodifiableMap(updated);
            return totals;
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
        return result;
    }
}
