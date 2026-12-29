package com.chestlogger;

import com.chestlogger.csv.InventoryDiff;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.chestlogger.ContainerGameTests.*;

public final class CommandAuditGameTests {
    @GameTest
    public void ordinaryCommandsStillReadEveryTrackedSlotBeforeAndAfter(GameTestHelper helper) throws Exception {
        try (var state = new StorageAuditRegressionGameTests.AuditState()) {
            StorageAudit.clear();
            var chest = new CountingChest(helper.absolutePos(new BlockPos(2, 1, 2)));
            chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
            chest.setLevel(helper.getLevel());
            StorageAudit.acknowledge(Storage.block(chest));
            chest.reads = 0;
            command(helper, helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput(), "chestlogger info");
            helper.assertTrue(chest.reads == 2 * 27, "Command reuses its settling snapshot as before, then captures after");
            chest.reads = 0;
            net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.invoker()
                    .onEndTick(helper.getLevel().getServer());
            helper.assertTrue(chest.reads == 27, "Regular tick scans once, separately from command overhead");

            state.useLog(null);
            chest.reads = 0;
            command(helper, helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput(), "chestlogger info");
            var storage = Storage.block(chest);
            try (var scope = StorageAudit.scope(null, "BREAK", storage)) {
                StorageAudit.beforeRemoval(storage);
                StorageAudit.beforeTransfer(chest);
            }
            helper.assertTrue(chest.reads == 0, "Disabled logging does no audit reads for commands, removal or transfers");
        }
        helper.succeed();
    }

    private static final class CountingChest extends net.minecraft.world.level.block.entity.ChestBlockEntity {
        private int reads;
        private CountingChest(BlockPos pos) { super(pos, Blocks.CHEST.defaultBlockState()); }
        @Override public ItemStack getItem(int slot) { reads++; return super.getItem(slot); }
    }

    @GameTest
    public void unchangedSnapshotsAreReusedButSilentChangesInvalidate(GameTestHelper helper) {
        helper.setBlock(new BlockPos(2, 1, 2), Blocks.CHEST);
        var chest = helper.getBlockEntity(new BlockPos(2, 1, 2), RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        var storage = StorageAudit.track(Storage.block(chest));
        var before = storage.contents();
        helper.assertTrue(storage.contents() == before, "Unchanged slots reuse their immutable totals without new keys/maps");
        boolean immutable = false;
        try { before.clear(); } catch (UnsupportedOperationException expected) { immutable = true; }
        helper.assertTrue(immutable, "Reused totals cannot be corrupted by a caller");
        chest.getItem(0).shrink(3);
        var after = storage.contents();
        helper.assertTrue(before.values().stream().mapToInt(Integer::intValue).sum() == 8
                        && after.values().stream().mapToInt(Integer::intValue).sum() == 5,
                "Silent count changes invalidate snapshots without changing older totals");
        chest.getItem(0).set(DataComponents.CUSTOM_NAME, Component.literal("Changed in place"));
        var renamed = storage.contents();
        helper.assertTrue(!renamed.equals(after) && after.keySet().iterator().next().stack().getCustomName() == null,
                "Silent component edits invalidate snapshots and preserve old component keys");
        chest.setItem(1, chest.removeItemNoUpdate(0));
        helper.assertTrue(storage.contents().equals(renamed), "Slot rearrangement retains equal inventory totals");
        chest.clearContent();
        helper.assertTrue(storage.contents().isEmpty(), "Clearing an inventory invalidates every slot");
        helper.succeed();
    }

    @GameTest
    public void mutableNamesPreserveOldGroupsAndRefreshUnchangedStacks(GameTestHelper helper) {
        var cache = new InventorySnapshot.Cache();
        var left = new ItemStack(Items.DIAMOND, 2);
        var right = new ItemStack(Items.DIAMOND, 3);
        var part = Component.literal("diamond");
        left.set(DataComponents.CUSTOM_NAME, Component.literal("My ").append(part));
        right.set(DataComponents.CUSTOM_NAME, Component.literal("My ").append(Component.literal("diamond")));
        var slots = List.of(left, right);
        var before = cache.contents(slots);
        var original = before.keySet().iterator().next();
        part.append(" edited");
        var split = cache.contents(slots);
        helper.assertTrue(split.size() == 2 && split.get(original) == 3
                        && split.equals(InventorySnapshot.contents(slots)),
                "A sibling edit on an unchanged stack splits duplicate keys");
        helper.assertTrue(before.get(original) == 5 && original.stack().getCustomName().getString().equals("My diamond"),
                "History retains the original name and aggregate");
        right.shrink(1);
        part.append(" again");
        helper.assertTrue(cache.contents(slots).equals(InventorySnapshot.contents(slots)),
                "Refreshing counts also refreshes names on the other slots");
        helper.succeed();
    }

    @GameTest
    public void countChangesReuseKeysWithoutMergingDistinctVariants(GameTestHelper helper) {
        var cache = new InventorySnapshot.Cache();
        var first = new ItemStack(Items.DIAMOND, 8);
        var second = new ItemStack(Items.DIAMOND, 5);
        var slots = List.of(first, second);
        var original = cache.contents(slots);
        var key = original.keySet().iterator().next();
        second.shrink(2);
        var reduced = cache.contents(slots);
        helper.assertTrue(reduced.keySet().iterator().next() == key && original.get(key) == 13
                && reduced.get(key) == 11, "Count changes reuse keys and keep prior totals intact");

        first.grow(1);
        second.set(DataComponents.CUSTOM_NAME, Component.literal("Separate variant"));
        var split = cache.contents(slots);
        helper.assertTrue(split.size() == 2 && split.get(key) == 9 && split.equals(InventorySnapshot.contents(slots)),
                "A later slot's component change is detected even when the first slot changed count");
        second.setCount(0);
        helper.assertTrue(cache.contents(slots).equals(Map.of(key, 9)), "Empty slots drop their keys");
        second.setCount(4);
        second.remove(DataComponents.CUSTOM_NAME);
        helper.assertTrue(cache.contents(slots).equals(original), "Refilled stacks merge with the matching variant");
        helper.succeed();
    }

    @GameTest
    public void nativeCopiesReuseKeysButIndependentComponentsStaySeparate(GameTestHelper helper) {
        var cache = new InventorySnapshot.Cache();
        var original = new ItemStack(Items.DIAMOND, 8);
        var originalName = Component.literal("Stored");
        original.set(DataComponents.CUSTOM_NAME, originalName);
        var before = cache.contents(List.of(original));
        var key = before.keySet().iterator().next();
        var copy = original.copy();
        helper.assertTrue(cache.contents(List.of(copy)) == before, "An exact native copy reuses immutable totals");
        var reduced = copy.copyWithCount(5);
        var after = cache.contents(List.of(reduced));
        helper.assertTrue(after.keySet().iterator().next() == key && after.get(key) == 5 && before.get(key) == 8,
                "A count-only replacement reuses its normalized key and preserves earlier totals");
        reduced.remove(DataComponents.CUSTOM_NAME);
        helper.assertTrue(!cache.contents(List.of(reduced)).containsKey(key) && key.stack().getCustomName() != null,
                "A later silent edit detaches from the shared patch");

        var independent = new ItemStack(Items.DIAMOND, 8);
        independent.set(DataComponents.CUSTOM_NAME, Component.literal("Stored"));
        cache.contents(List.of(original));
        var replacement = cache.contents(List.of(independent));
        helper.assertTrue(replacement.equals(before), "Equal replacements keep the same logical totals");
        originalName.append(" changed");
        helper.assertTrue(Component.literal("Stored").equals(replacement.keySet().iterator().next().stack().getCustomName()),
                "An equal independent stack keeps its own component values");
        independent.set(DataComponents.CUSTOM_NAME, Component.literal("Edited"));
        helper.assertTrue(!cache.contents(List.of(independent)).equals(replacement),
                "An independent replacement remains protected against silent component edits");
        var emerald = independent.transmuteCopy(Items.EMERALD);
        helper.assertTrue(cache.contents(List.of(emerald)).equals(InventorySnapshot.contents(List.of(emerald))),
                "A shared patch cannot hide a different item");
        helper.succeed();
    }

    @GameTest
    public void nativeCopyRefreshesHashAfterInPlaceNameEdit(GameTestHelper helper) {
        var cache = new InventorySnapshot.Cache();
        var original = new ItemStack(Items.DIAMOND, 8);
        var name = Component.literal("Stored");
        original.set(DataComponents.CUSTOM_NAME, name);
        cache.contents(List.of(original));

        // The cached stack and the native copy share the name, even after a direct edit.
        name.append(" changed");
        var copy = original.copy();
        var copied = cache.contents(List.of(copy));
        var freshKey = new InventorySnapshot.ItemKey(copy);
        helper.assertTrue(Integer.valueOf(8).equals(copied.get(freshKey)),
                "A fresh key must find the native copy after its name changed in place");

        var independent = new ItemStack(Items.DIAMOND, 8);
        independent.set(DataComponents.CUSTOM_NAME, Component.literal("Stored").append(" changed"));
        var replaced = cache.contents(List.of(independent));
        helper.assertTrue(InventoryDiff.between(copied, replaced).isEmpty(),
                "An independently equal replacement must not log a removal and addition");
        helper.succeed();
    }

    @GameTest
    public void countChangesRegroupDuplicatesAfterInPlaceNameEdits(GameTestHelper helper) {
        for (int edited = 0; edited < 2; edited++) {
            var cache = new InventorySnapshot.Cache();
            var slots = List.of(new ItemStack(Items.DIAMOND, 5), new ItemStack(Items.DIAMOND, 2));
            var names = List.of(Component.literal("Stored"), Component.literal("Stored"));
            for (int i = 0; i < 2; i++) slots.get(i).set(DataComponents.CUSTOM_NAME, names.get(i));
            helper.assertTrue(cache.contents(slots).size() == 1, "Equal independent stacks initially merge");

            // A mod can mutate a component directly without going through ItemStack.set.
            names.get(edited).append(" changed");
            slots.get(1).shrink(1);
            var split = cache.contents(slots);
            helper.assertTrue(List.copyOf(split.values()).equals(List.of(5, 1))
                            && InventorySnapshot.contents(slots).equals(split),
                    "A count change rebuilds both groups with the current names, counts and hashes");
        }
        helper.succeed();
    }

    @GameTest
    public void duplicateCountChangesPreserveSnapshotAndDiffOrder(GameTestHelper helper) {
        var cache = new InventorySnapshot.Cache();
        var first = new ItemStack(Items.DIAMOND, 5);
        var second = new ItemStack(Items.DIAMOND, 2);
        var iron = new ItemStack(Items.IRON_INGOT, 4);
        first.set(DataComponents.CUSTOM_NAME, Component.literal("Stored"));
        second.set(DataComponents.CUSTOM_NAME, Component.literal("Stored"));
        var slots = List.of(first, iron, second);
        var before = cache.contents(slots);
        var keys = List.copyOf(before.keySet());
        first.grow(4);
        second.shrink(1);
        iron.shrink(1);
        var changed = cache.contents(slots);
        helper.assertTrue(List.copyOf(before.values()).equals(List.of(7, 4))
                        && List.copyOf(changed.values()).equals(List.of(10, 3))
                        && List.copyOf(changed.keySet()).equals(keys),
                "Counts combine across duplicate slots without modifying old snapshots");
        first.setCount(0);
        var reordered = cache.contents(slots);
        helper.assertTrue(List.copyOf(reordered.keySet()).equals(List.of(keys.getLast(), keys.getFirst()))
                        && reordered.get(keys.getFirst()) == 1,
                "Removing the first duplicate restores current slot order");

        var next = InventorySnapshot.contents(List.of(new ItemStack(Items.EMERALD, 2),
                new ItemStack(Items.IRON_INGOT, 1), new ItemStack(Items.GOLD_INGOT, 3)));
        var additions = List.copyOf(next.keySet());
        var diff = InventoryDiff.between(changed, next);
        helper.assertTrue(diff.equals(List.of(new InventoryDiff.Change<>(keys.getFirst(), -10),
                        new InventoryDiff.Change<>(keys.getLast(), -2), new InventoryDiff.Change<>(additions.getFirst(), 2),
                        new InventoryDiff.Change<>(additions.getLast(), 3))) && diff.get(1).item() == keys.getLast(),
                "Changes use original keys in before order followed by new keys in after order");
        helper.succeed();
    }

    @GameTest
    public void modCommandsKeepSameCountComponentAndItemChanges(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 5));
        StorageAudit.acknowledge(Storage.block(chest));
        var player = helper.makeMockServerPlayerInLevel();
        var commands = helper.getLevel().getServer().getCommands();
        commands.getDispatcher().register(Commands.literal("audit_test_name").executes(context -> {
            chest.getItem(0).set(DataComponents.CUSTOM_NAME, Component.literal("Same count variant"));
            return 1;
        }));
        commands.getDispatcher().register(Commands.literal("audit_test_unname").executes(context -> {
            chest.getItem(0).remove(DataComponents.CUSTOM_NAME);
            return 1;
        }));
        commands.getDispatcher().register(Commands.literal("audit_test_same_count_type").executes(context -> {
            chest.setItem(0, new ItemStack(Items.EMERALD, 5));
            return 1;
        }));
        int start = allRecords(helper).size();
        for (String name : List.of("audit_test_name", "audit_test_unname", "audit_test_same_count_type")) {
            commands.performPrefixedCommand(player.createCommandSourceStack(), name);
        }
        StorageAudit.observe(Storage.block(chest));
        var rows = newRows(helper, start, chest.getBlockPos());
        helper.assertTrue(rows.size() == 6 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 15
                && count(rows, "COMMAND_ADD", "minecraft:diamond") == 10
                && count(rows, "COMMAND_ADD", "minecraft:emerald") == 5,
                "Same-count component addition/removal and different-item replacement each retain both deltas");
        helper.assertTrue(rows.stream().filter(r -> r.get("item_data").contains("Same count variant")).count() == 2,
                "The private named variant survives subsequent in-place component removal");
        helper.assertTrue(rows.stream().allMatch(r -> r.get("player_uuid").equals(player.getUUID().toString())),
                "All same-count modded mutations retain their command actor");
        helper.succeed();
    }

    @GameTest
    public void modCommandsKeepBulkComponentPatches(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 5));
        StorageAudit.acknowledge(Storage.block(chest));
        var player = helper.makeMockServerPlayerInLevel();
        var commands = helper.getLevel().getServer().getCommands();
        List<Runnable> changes = List.of(
                () -> chest.getItem(0).applyComponents(DataComponentPatch.builder()
                        .set(DataComponents.CUSTOM_NAME, Component.literal("Applied patch")).build()),
                () -> ((PatchedDataComponentMap) chest.getItem(0).getComponents()).restorePatch(DataComponentPatch.builder()
                        .set(DataComponents.CUSTOM_NAME, Component.literal("Restored patch")).build()),
                () -> ((PatchedDataComponentMap) chest.getItem(0).getComponents()).clearPatch(),
                () -> chest.getItem(0).applyComponents(DataComponentMap.builder()
                        .set(DataComponents.CUSTOM_NAME, Component.literal("Applied map")).build()));
        int start = allRecords(helper).size();
        for (int i = 0; i < changes.size(); i++) {
            var change = changes.get(i);
            String name = "audit_test_bulk_patch_" + i;
            commands.getDispatcher().register(Commands.literal(name).executes(context -> { change.run(); return 1; }));
            commands.performPrefixedCommand(player.createCommandSourceStack(), name);
        }
        StorageAudit.observe(Storage.block(chest));
        var rows = newRows(helper, start, chest.getBlockPos());
        helper.assertTrue(rows.size() == 8 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 20
                && count(rows, "COMMAND_ADD", "minecraft:diamond") == 20,
                "Apply, restore, clear, and set-all each retain both component variants at the same count");
        helper.assertTrue(rows.stream().filter(r -> r.get("item_data").contains("Applied patch")).count() == 2
                && rows.stream().filter(r -> r.get("item_data").contains("Restored patch")).count() == 2,
                "Later bulk edits do not mutate previously recorded component variants");
        helper.assertTrue(rows.stream().allMatch(r -> r.get("player_uuid").equals(player.getUUID().toString())),
                "Bulk component APIs preserve their command actor");
        helper.succeed();
    }

    @GameTest
    public void nestedScopesPreserveSilentChangesAndDistinctActors(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(chest));
        var outer = helper.makeMockServerPlayerInLevel();
        var inner = helper.makeMockServerPlayerInLevel();
        var commands = helper.getLevel().getServer().getCommands();
        commands.getDispatcher().register(Commands.literal("audit_test_inner_scoped").executes(context -> {
            chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 2));
            return 1;
        }));
        commands.getDispatcher().register(Commands.literal("audit_test_outer_scoped").executes(context -> {
            chest.getItem(0).shrink(1); // No setChanged: a mod can bypass every mutation hook.
            try (var scope = StorageAudit.scope(inner, "COMMAND", Storage.block(chest))) {
                commands.getDispatcher().execute("audit_test_inner_scoped", inner.createCommandSourceStack());
            }
            chest.getItem(0).grow(3);
            return 1;
        }));
        int start = allRecords(helper).size();
        chest.getItem(0).shrink(2); // Pending automation must stay outside command attribution.
        commands.performPrefixedCommand(outer.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS), "execute run audit_test_outer_scoped");
        StorageAudit.observe(Storage.block(chest));
        var rows = newRows(helper, start, chest.getBlockPos());
        var unknown = rows.stream().filter(r -> r.get("player_uuid").isEmpty()).toList();
        var first = rows.stream().filter(r -> r.get("player_uuid").equals(outer.getUUID().toString())).toList();
        var second = rows.stream().filter(r -> r.get("player_uuid").equals(inner.getUUID().toString())).toList();
        helper.assertTrue(count(unknown, "STORAGE_REMOVE", "minecraft:diamond") == 2, "Pending mutation stays unattributed");
        helper.assertTrue(count(first, "COMMAND_REMOVE", "minecraft:diamond") == 1
                && count(first, "COMMAND_ADD", "minecraft:gold_ingot") == 3, "Outer changes retain the outer source");
        helper.assertTrue(count(second, "COMMAND_REMOVE", "minecraft:diamond") == 5
                && count(second, "COMMAND_ADD", "minecraft:gold_ingot") == 2, "Nested changes retain the inner source");
        helper.assertTrue(rows.size() == 5, "Nested commands emit each delta once and observation emits no duplicates");
        helper.succeed();
    }

    @GameTest
    public void nestedCommandQueueKeepsCommandDeltas(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(chest));
        var player = helper.makeMockServerPlayerInLevel();
        var commands = helper.getLevel().getServer().getCommands();
        commands.getDispatcher().register(Commands.literal("audit_test_queued_inner").executes(context -> {
            chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 2));
            return 1;
        }));
        commands.getDispatcher().register(Commands.literal("audit_test_queued_outer").executes(context -> {
            chest.getItem(0).shrink(1);
            commands.performPrefixedCommand(context.getSource(), "audit_test_queued_inner");
            // Minecraft queues nested performCommand calls until this callback returns.
            chest.getItem(0).grow(3);
            return 1;
        }));
        int start = allRecords(helper).size();
        chest.getItem(0).shrink(2);
        commands.performPrefixedCommand(player.createCommandSourceStack(), "audit_test_queued_outer");
        StorageAudit.observe(Storage.block(chest));
        var rows = newRows(helper, start, chest.getBlockPos());
        var known = rows.stream().filter(r -> !r.get("player_uuid").isEmpty()).toList();
        helper.assertTrue(chest.getItem(0).is(Items.GOLD_INGOT) && chest.getItem(0).getCount() == 2,
                "Nested performCommand actually ran its queued command");
        helper.assertTrue(count(rows, "STORAGE_REMOVE", "minecraft:diamond") == 2
                && count(known, "COMMAND_REMOVE", "minecraft:diamond") == 6
                && count(known, "COMMAND_ADD", "minecraft:gold_ingot") == 2,
                "Queued nested execution preserves command totals and pending automation");
        helper.assertTrue(known.stream().allMatch(r -> r.get("player_uuid").equals(player.getUUID().toString())),
                "Nested queue retains its command actor");
        helper.succeed();
    }

    @GameTest
    public void executeItemAndDataCommandsKeepComponentsAndConsoleSource(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(chest));
        var player = helper.makeMockServerPlayerInLevel();
        var source = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        int start = allRecords(helper).size();
        command(helper, source, "execute run item replace block " + xyz(chest.getBlockPos())
                + " container.0 with minecraft:gold_ingot[minecraft:custom_name='\"Command gold\"'] 5");
        helper.assertTrue(chest.getItem(0).is(Items.GOLD_INGOT) && chest.getItem(0).getCount() == 5, "Execute actually replaced items");
        command(helper, helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput(),
                "data modify block " + xyz(chest.getBlockPos()) + " Items[0].count set value 2");
        helper.assertTrue(chest.getItem(0).getCount() == 2, "Data command actually changed stack count");
        StorageAudit.observe(Storage.block(chest));
        var rows = newRows(helper, start, chest.getBlockPos());
        helper.assertTrue(rows.size() == 3 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 8
                && count(rows, "COMMAND_ADD", "minecraft:gold_ingot") == 5
                && count(rows, "COMMAND_REMOVE", "minecraft:gold_ingot") == 3, "Exact command deltas without duplicates");
        helper.assertTrue(rows.stream().filter(r -> r.get("item_id").equals("minecraft:gold_ingot"))
                .allMatch(r -> r.get("item_data").contains("Command gold")), "Command components survive serialization");
        helper.assertTrue(rows.stream().filter(r -> r.get("action").equals("COMMAND_REMOVE") && r.get("item_id").equals("minecraft:gold_ingot"))
                .allMatch(r -> r.get("player_uuid").isEmpty()), "Console source stays blank");
        helper.succeed();
    }

    @GameTest
    public void fillAndCloneKeepBulkRemovalContents(GameTestHelper helper) throws IOException {
        var source = helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput();
        BlockPos pos = new BlockPos(2, 1, 2);
        for (int i = 0; i < 2; i++) {
            helper.setBlock(pos.offset(i, 0, 0), Blocks.BARREL);
            var chest = helper.getBlockEntity(pos.offset(i, 0, 0), RandomizableContainerBlockEntity.class);
            chest.setItem(0, new ItemStack(Items.DIAMOND, 4 + i));
            StorageAudit.acknowledge(Storage.block(chest));
        }
        var from = helper.absolutePos(pos);
        int start = allRecords(helper).size();
        command(helper, source, "clone " + xyz(from) + " " + xyz(from) + " " + xyz(from.east()) + " replace");
        var cloned = helper.getBlockEntity(pos.east(), RandomizableContainerBlockEntity.class);
        helper.assertTrue(cloned.getItem(0).getCount() == 4, "Clone actually copied the inventory");
        var cloneRows = newRows(helper, start, from.east());
        helper.assertTrue(count(cloneRows, "COMMAND_CONTENTS", "minecraft:diamond") == 5
                && cloneRows.stream().anyMatch(r -> r.get("action").equals("COMMAND")), "Clone records replaced storage and its contents");
        helper.assertTrue(count(cloneRows, "COMMAND_ADD", "minecraft:diamond") == 4,
                "Clone records incoming contents with the destination coordinates");
        StorageAudit.observe(Storage.block(cloned));
        helper.assertTrue(newRows(helper, start, from.east()).size() == cloneRows.size(),
                "Observing the replacement does not duplicate deposits");
        start = allRecords(helper).size();
        command(helper, source, "fill " + xyz(from) + " " + xyz(from.east()) + " minecraft:air");
        var rows = allRecords(helper).subList(start, allRecords(helper).size());
        helper.assertTrue(count(rows, "COMMAND_CONTENTS", "minecraft:diamond") == 8
                && rows.stream().filter(r -> r.get("action").equals("COMMAND")).count() == 2,
                "Fill records both removed inventories exactly once");
        helper.succeed();
    }

    @GameTest
    public void commandCreatesAndPopulatesNewStorage(GameTestHelper helper) throws IOException {
        var source = helper.makeMockServerPlayerInLevel();
        var commandSource = source.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        var pos = helper.absolutePos(new BlockPos(2, 1, 2));
        int start = allRecords(helper).size();
        command(helper, commandSource, "setblock " + xyz(pos)
                + " minecraft:barrel{Items:[{Slot:0b,id:'minecraft:diamond',count:6}]}");
        command(helper, commandSource, "clone " + xyz(pos) + " " + xyz(pos) + " " + xyz(pos.east()));
        for (var target : List.of(pos, pos.east())) {
            var barrel = (RandomizableContainerBlockEntity) helper.getLevel().getBlockEntity(target);
            helper.assertTrue(barrel != null && barrel.getItem(0).getCount() == 6, "Storage actually populated");
            StorageAudit.observe(Storage.block(barrel));
            var rows = newRows(helper, start, target);
            helper.assertTrue(rows.size() == 1 && count(rows, "COMMAND_ADD", "minecraft:diamond") == 6
                    && rows.getFirst().get("player_uuid").equals(source.getStringUUID()), "One attributed incoming deposit: " + rows);
        }
        helper.succeed();
    }

    @GameTest
    public void queuedDifferentActorsKeepTheirOwnMutations(GameTestHelper helper) throws IOException {
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 12));
        StorageAudit.acknowledge(Storage.block(barrel));
        var first = helper.makeMockServerPlayerInLevel();
        var second = helper.makeMockServerPlayerInLevel();
        var console = helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput();
        var commands = helper.getLevel().getServer().getCommands();
        commands.getDispatcher().register(Commands.literal("audit_test_queued_source").executes(context -> {
            barrel.getItem(0).shrink(context.getSource().getPlayer() == null ? 4 : 3);
            return 1;
        }));
        commands.getDispatcher().register(Commands.literal("audit_test_queued_parent").executes(context -> {
            barrel.getItem(0).shrink(1);
            commands.performPrefixedCommand(second.createCommandSourceStack(), "audit_test_queued_source");
            commands.performPrefixedCommand(console, "audit_test_queued_source");
            barrel.getItem(0).shrink(1);
            return 1;
        }));
        int start = allRecords(helper).size();
        commands.performPrefixedCommand(first.createCommandSourceStack(), "audit_test_queued_parent");
        StorageAudit.observe(Storage.block(barrel));
        var rows = newRows(helper, start, barrel.getBlockPos());
        var totals = new java.util.HashMap<String, Integer>();
        for (var row : rows) {
            helper.assertTrue(row.get("action").equals("COMMAND_REMOVE"), "Only withdrawals");
            totals.merge(row.get("player_uuid"), Integer.valueOf(row.get("quantity")), Integer::sum);
        }
        helper.assertTrue(totals.equals(Map.of(first.getStringUUID(), 2, second.getStringUUID(), 3, "", 4)),
                "Deferred actions retain the submitting source: " + totals);
        helper.succeed();
    }

    @GameTest
    public void commandReplacesThenDestroysContents(GameTestHelper helper) throws IOException {
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(barrel));
        var player = helper.makeMockServerPlayerInLevel();
        var commands = helper.getLevel().getServer().getCommands();
        commands.getDispatcher().register(Commands.literal("audit_test_mutate_destroy").executes(context -> {
            barrel.setItem(0, new ItemStack(Items.GOLD_INGOT, 2));
            helper.getLevel().destroyBlock(barrel.getBlockPos(), true);
            return 1;
        }));
        int start = allRecords(helper).size();
        commands.performPrefixedCommand(player.createCommandSourceStack(), "audit_test_mutate_destroy");
        var rows = newRows(helper, start, barrel.getBlockPos());
        helper.assertTrue(rows.size() == 4 && rows.stream().allMatch(row -> row.get("player_uuid").equals(player.getStringUUID()))
                && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 8
                && count(rows, "COMMAND_ADD", "minecraft:gold_ingot") == 2
                && count(rows, "COMMAND_CONTENTS", "minecraft:gold_ingot") == 2, "Destruction reports current contents: " + rows);
        helper.succeed();
    }

    @GameTest
    public void sameBlockLootReplacementOnlyLogsExplicitItems(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var source = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 7));
        StorageAudit.acknowledge(Storage.block(barrel));
        var replace = "setblock " + xyz(barrel.getBlockPos()) + " minecraft:barrel";
        int start = allRecords(helper).size();
        command(helper, source, replace + "{LootTable:'minecraft:chests/simple_dungeon',LootTableSeed:12345L}");
        StorageAudit.observe(Storage.block(barrel));
        helper.assertTrue(barrel.getLootTable() != null && barrel.getLootTableSeed() == 12345L,
                "The command installed pending loot on the existing barrel without opening it");
        command(helper, source, replace + "{Items:[{Slot:0b,id:'minecraft:gold_ingot',count:3}]}");
        StorageAudit.observe(Storage.block(barrel));
        helper.assertTrue(barrel.getLootTable() == null && barrel.getItem(0).getCount() == 3, "Explicit contents replaced pending loot");
        var rows = newRows(helper, start, barrel.getBlockPos());
        helper.assertTrue(rows.size() == 2 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 7
                        && count(rows, "COMMAND_ADD", "minecraft:gold_ingot") == 3
                        && rows.stream().allMatch(row -> row.get("player_uuid").equals(player.getStringUUID())),
                "Only explicit contents enter the audit: " + rows);
        helper.succeed();
    }

    @GameTest
    public void nestedCommandSettlesOuterLootReplacement(GameTestHelper helper) throws IOException {
        var outer = helper.makeMockServerPlayerInLevel();
        var inner = helper.makeMockServerPlayerInLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 7));
        StorageAudit.acknowledge(Storage.block(barrel));
        int start = allRecords(helper).size();
        try (var scope = StorageAudit.scope(outer, "COMMAND", Storage.block(barrel))) {
            barrel.clearContent();
            barrel.setLootTable(net.minecraft.world.level.storage.loot.BuiltInLootTables.SIMPLE_DUNGEON);
            barrel.setLootTableSeed(12345L);
            command(helper, inner.createCommandSourceStack().withSuppressedOutput(), "chestlogger info");
        }
        StorageAudit.observe(Storage.block(barrel));
        var rows = newRows(helper, start, barrel.getBlockPos());
        helper.assertTrue(barrel.getLootTable() != null && barrel.getLootTableSeed() == 12345L
                        && rows.size() == 1 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 7
                        && rows.getFirst().get("player_uuid").equals(outer.getStringUUID()),
                "Only the outer actor removed the explicit items and the loot stays pending: " + rows);
        helper.succeed();
    }

    @GameTest
    public void commandsSubmittedToBareExecutionContextRetainActors(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var source = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        var console = helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        String replace = "item replace block " + xyz(barrel.getBlockPos()) + " container.0 with minecraft:diamond ";
        int start = allRecords(helper).size();
        Commands.executeCommandInContext(console, ignored -> {
            command(helper, source, replace + "6");
            command(helper, console, replace + "4");
        });
        StorageAudit.observe(Storage.block(barrel));
        var rows = newRows(helper, start, barrel.getBlockPos());
        helper.assertTrue(rows.size() == 2 && rows.getFirst().get("player_uuid").equals(player.getStringUUID())
                        && rows.getLast().get("player_uuid").isEmpty()
                        && count(rows, "COMMAND_ADD", "minecraft:diamond") == 6
                        && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 2,
                "Both deferred commands retain their submitters: " + rows);
        helper.succeed();
    }

    @GameTest
    public void summonedStorageHasAnEmptyCommandBaseline(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var source = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        var pos = helper.absolutePos(new BlockPos(2, 1, 2));
        int start = allRecords(helper).size();
        command(helper, source, "summon minecraft:chest_minecart " + xyz(pos)
                + " {Items:[{Slot:0b,id:'minecraft:diamond',count:9}]}");
        var carts = helper.getLevel().getEntitiesOfClass(net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer.class,
                new net.minecraft.world.phys.AABB(pos).inflate(0.5));
        helper.assertTrue(carts.size() == 1 && carts.getFirst().getItem(0).getCount() == 9, "Summoned a populated minecart");
        var cart = carts.getFirst();
        StorageAudit.observe(Storage.entity(cart));
        var all = allRecords(helper);
        var rows = all.subList(start, all.size()).stream().filter(r -> r.get("entity_uuid").equals(cart.getStringUUID())).toList();
        helper.assertTrue(rows.size() == 1 && rows.getFirst().get("player_uuid").equals(player.getStringUUID())
                && count(rows, "COMMAND_ADD", "minecraft:diamond") == 9, "One deposit for a summoned vehicle: " + rows);
        helper.succeed();
    }

    @GameTest(maxTicks = 50)
    public void killCommandRetainsMountActorThroughDelayedRemoval(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var source = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
        var level = helper.getLevel();
        var donkey = net.minecraft.world.entity.EntityTypes.DONKEY.create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
        donkey.setPos(net.minecraft.world.phys.Vec3.atCenterOf(helper.absolutePos(new BlockPos(2, 1, 2))));
        level.addFreshEntity(donkey);
        helper.assertTrue(donkey.getSlot(499).set(new ItemStack(Items.CHEST)), "Attached cargo chest");
        var inventory = ((com.chestlogger.mixin.HorseInventoryAccessor) donkey).chestlogger$getInventory();
        inventory.setItem(1, new ItemStack(Items.EMERALD, 4));
        StorageAudit.acknowledge(Storage.entity(donkey));
        int start = allRecords(helper).size();
        command(helper, source, "kill " + donkey.getStringUUID());
        helper.assertTrue(donkey.isDeadOrDying(), "The command killed the mount");
        helper.runAfterDelay(24, () -> {
            try {
                var all = allRecords(helper);
                var rows = all.subList(start, all.size()).stream()
                        .filter(row -> row.get("entity_uuid").equals(donkey.getStringUUID())).toList();
                helper.assertTrue(donkey.isRemoved() && rows.size() == 2
                                && count(rows, "COMMAND_CONTENTS", "minecraft:emerald") == 4
                                && rows.stream().allMatch(row -> row.get("player_uuid").equals(player.getStringUUID())),
                        "One command removal with the issuer and cargo: " + rows);
                helper.succeed();
            } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        });
    }

    private static void command(GameTestHelper helper, CommandSourceStack source, String command) {
        helper.getLevel().getServer().getCommands().performPrefixedCommand(source, command);
    }
    private static String xyz(BlockPos pos) { return pos.getX() + " " + pos.getY() + " " + pos.getZ(); }
    private static List<Map<String, String>> newRows(GameTestHelper helper, int start, BlockPos pos) throws IOException {
        var rows = allRecords(helper);
        return at(rows.subList(start, rows.size()), pos);
    }
}
