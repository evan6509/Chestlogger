package com.chestlogger;

import com.chestlogger.mixin.ItemStackComponentsAccessor;
import com.chestlogger.mixin.PatchedComponentsAccessor;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.NbtContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class InventorySnapshot {
    /** A private, count-normalized copy keeps component changes distinct and keys immutable. */
    public static final class ItemKey {
        private final ItemStack stack;
        private final Component name;
        private final int hash;

        public ItemKey(ItemStack stack) {
            this.stack = stack.copyWithCount(1);
            // getCustomName() also returns a written book's title, which isn't a custom name.
            var original = stack.get(DataComponents.CUSTOM_NAME);
            name = original == null ? null : copyName(original);
            if (name != null) this.stack.set(DataComponents.CUSTOM_NAME, name);
            this.hash = ItemStack.hashItemAndComponents(this.stack);
        }

        private static Component copyName(Component source) {
            // Component.copy() shares the contents, style and individual siblings.
            var copy = MutableComponent.create(copyContents(source.getContents())).setStyle(copyStyle(source.getStyle()));
            for (var sibling : source.getSiblings()) copy.append(copyName(sibling));
            return copy;
        }

        private static ComponentContents copyContents(ComponentContents contents) {
            if (contents instanceof TranslatableContents translation && translation.getArgs().length != 0) {
                var args = translation.getArgs();
                var detached = new Object[args.length];
                for (int i = 0; i < args.length; i++) {
                    detached[i] = args[i] instanceof Component text ? copyName(text) : args[i];
                }
                return new TranslatableContents(translation.getKey(), translation.getFallback(), detached);
            }
            if (contents instanceof SelectorContents selector && selector.separator().isPresent()) {
                return new SelectorContents(selector.selector(), selector.separator().map(ItemKey::copyName));
            }
            if (contents instanceof NbtContents nbt && nbt.separator().isPresent()) {
                return new NbtContents(nbt.nbtPath(), nbt.interpreting(), nbt.plain(),
                        nbt.separator().map(ItemKey::copyName), nbt.dataSource());
            }
            return contents;
        }

        private static Style copyStyle(Style style) {
            HoverEvent hover = style.getHoverEvent();
            if (hover instanceof HoverEvent.ShowText text) {
                hover = new HoverEvent.ShowText(copyName(text.value()));
            } else if (hover instanceof HoverEvent.ShowItem shown) {
                // Preserve count, component removals and unrelated patches, without
                // materializing a stack or converting prototype defaults to overrides.
                var item = shown.item();
                var patch = item.components().split();
                var customName = patch.added().get(DataComponents.CUSTOM_NAME);
                var itemName = patch.added().get(DataComponents.ITEM_NAME);
                if (customName == null && itemName == null) return style;
                var copy = DataComponentPatch.builder().set(patch.added());
                patch.removed().forEach(copy::remove);
                if (customName != null) copy.set(DataComponents.CUSTOM_NAME, copyName(customName));
                if (itemName != null) copy.set(DataComponents.ITEM_NAME, copyName(itemName));
                hover = new HoverEvent.ShowItem(new ItemStackTemplate(item.item(), item.count(), copy.build()));
            } else if (hover instanceof HoverEvent.ShowEntity entity && entity.entity().name.isPresent()) {
                var info = entity.entity();
                hover = new HoverEvent.ShowEntity(new HoverEvent.EntityTooltipInfo(
                        info.type, info.uuid, info.name.map(ItemKey::copyName)));
            } else {
                return style;
            }
            // withHoverEvent keeps the old event when its replacement compares equal.
            return style.withHoverEvent(null).withHoverEvent(hover);
        }

        private boolean matchesName(ItemStack live) {
            // Adding a name to an unnamed stack already changes the patch token.
            return name == null || name.equals(live.get(DataComponents.CUSTOM_NAME));
        }

        public ItemStack stack() {
            var copy = stack.copy();
            if (name != null) copy.set(DataComponents.CUSTOM_NAME, copyName(name));
            return copy;
        }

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
                        || count != 0 && (patch(stack) != patches[slot] || !keys[slot].matchesName(stack))) {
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
            if (key == null || patch != patches[slot] || !key.matchesName(stack)) return new ItemKey(stack);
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
}
