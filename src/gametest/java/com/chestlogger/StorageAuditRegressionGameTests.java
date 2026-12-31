package com.chestlogger;

import com.chestlogger.csv.CsvFile;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.chestlogger.ContainerGameTests.*;

public final class StorageAuditRegressionGameTests {
    @GameTest
    public void removalAndUnloadSettleFinalChanges(GameTestHelper helper) throws Exception {
        var pos = new BlockPos(2, 1, 2);
        for (String cause : List.of("EXPLOSION", "COMMAND", "UNLOAD")) {
            helper.setBlock(pos, Blocks.BARREL);
            var box = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
            box.setItem(0, new ItemStack(Items.DIAMOND, 5));
            StorageAudit.acknowledge(Storage.block(box));
            int start = allRecords(helper).size();
            if (cause.equals("EXPLOSION")) {
                box.getItem(0).shrink(1);
                try (var explosion = StorageAudit.scope(null, cause)) { helper.setBlock(pos, Blocks.AIR); }
            } else try (var command = StorageAudit.scope(null, "COMMAND", Storage.block(box))) {
                if (cause.equals("COMMAND")) {
                    box.setItem(0, new ItemStack(Items.GOLD_INGOT, 3));
                    helper.setBlock(pos, Blocks.AIR);
                } else {
                    box.getItem(0).shrink(2);
                    ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.invoker().onUnload(box, helper.getLevel());
                }
            }
            var rows = allRecords(helper).stream().skip(start).toList();
            boolean correct = switch (cause) {
                case "COMMAND" -> rows.size() == 4 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 5
                        && count(rows, "COMMAND_ADD", "minecraft:gold_ingot") == 3
                        && count(rows, "COMMAND_CONTENTS", "minecraft:gold_ingot") == 3;
                case "EXPLOSION" -> rows.size() == 3 && count(rows, "STORAGE_REMOVE", "minecraft:diamond") == 1
                        && rows.getFirst().get("player_uuid").isEmpty()
                        && count(rows, "EXPLOSION_CONTENTS", "minecraft:diamond") == 4;
                default -> rows.size() == 1 && count(rows, "COMMAND_REMOVE", "minecraft:diamond") == 2;
            };
            helper.assertTrue(correct, cause + " final changes " + rows);
        }
        var player = helper.makeMockServerPlayerInLevel();
        var ender = player.getEnderChestInventory();
        ender.setItem(0, new ItemStack(Items.DIAMOND, 6));
        StorageAudit.acknowledge(Storage.ender(player));
        int start = allRecords(helper).size();
        ender.getItem(0).shrink(3);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents.ENTITY_UNLOAD.invoker().onUnload(player, helper.getLevel());
        var rows = allRecords(helper).stream().skip(start).toList();
        helper.assertTrue(StorageAudit.find(ender) == null && count(rows, "STORAGE_REMOVE", "minecraft:diamond") == 3
                && player.getStringUUID().equals(rows.getFirst().get("storage_owner_uuid")), "Private loss before unload");
        helper.succeed();
    }

    @GameTest
    public void foreignThreadCannotSilenceServer(GameTestHelper helper) throws Exception {
        var player = helper.makeMockServerPlayerInLevel();
        var inventory = player.getEnderChestInventory();
        inventory.setItem(0, new ItemStack(Items.DIAMOND, 4));
        StorageAudit.acknowledge(Storage.ender(player));
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        int start = allRecords(helper).size();
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var task = executor.submit(() -> {
                try (var ignored = StorageAudit.suspend()) {
                    StorageAudit.observe(inventory);
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    return StorageAudit.find(inventory);
                }
            });
            try (var first = StorageAudit.suspend(); var second = StorageAudit.suspend()) {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                inventory.getItem(0).shrink(1);
                StorageAudit.observe(inventory);
            }
            StorageAudit.observe(inventory);
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
            helper.assertTrue(task.get() == null, "No foreign registry access");
        }
        inventory.getItem(0).shrink(1);
        StorageAudit.observe(inventory);
        var rows = allRecords(helper).stream().skip(start).toList();
        helper.assertTrue(rows.size() == 2 && count(rows, "STORAGE_REMOVE", "minecraft:diamond") == 2,
                "Silent edits recorded on both sides of foreign close");
        helper.succeed();
    }

    @GameTest
    public void repeatedWritesReadOnlyAtScopeBoundaries(GameTestHelper helper) throws IOException {
        var pos = helper.absolutePos(new BlockPos(2, 1, 2));
        var chest = new ChestBlockEntity(pos, Blocks.CHEST.defaultBlockState()) {
            int reads;
            @Override public ItemStack getItem(int slot) { reads++; return super.getItem(slot); }
        };
        chest.setItem(0, new ItemStack(Items.DIAMOND, 10));
        chest.setLevel(helper.getLevel());
        var storage = Storage.block(chest);
        StorageAudit.acknowledge(storage);
        try {
            int start = allRecords(helper).size();
            chest.getItem(0).shrink(2); // Pending automation precedes the command.
            try (var outer = StorageAudit.scope(null, "COMMAND", storage)) {
                chest.reads = 0;
                for (int i = 1; i <= 4; i++) chest.setItem(i, new ItemStack(Items.DIAMOND, 2));
                helper.assertTrue(chest.reads == 0, "Repeated setChanged notifications need no intermediate snapshots");
                chest.getItem(0).shrink(1); // Silent edit before the nested boundary.
                try (var inner = StorageAudit.scope(null, "INTERACTION", storage)) {
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 4));
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 2));
                }
                chest.getItem(0).grow(3);
            }
            StorageAudit.observe(storage);
            var rows = allRecords(helper);
            var changes = at(rows.subList(start, rows.size()), pos);
            helper.assertTrue(changes.stream().map(r -> r.get("action")).toList().equals(
                    List.of("STORAGE_REMOVE", "COMMAND_ADD", "REMOVE", "COMMAND_ADD")),
                    "Pending, outer, nested and resumed changes are logged once in order");
            helper.assertTrue(changes.stream().allMatch(r -> r.get("item_id").equals("minecraft:diamond"))
                    && changes.stream().map(r -> r.get("quantity_delta")).toList().equals(List.of("-2", "7", "-5", "3")),
                    "Each boundary includes all notified and silent edits since the previous one");
        } finally {
            StorageAudit.forget(storage);
        }
        helper.succeed();
    }

    @GameTest
    public void hopperPullPreservesPendingChangesAtBothEndpoints(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 2, 2);
        helper.setBlock(pos, Blocks.CHEST);
        helper.setBlock(pos.below(), Blocks.HOPPER);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(pos.below(), net.minecraft.world.level.block.entity.HopperBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        hopper.setItem(0, new ItemStack(Items.GOLD_INGOT, 8));
        StorageAudit.acknowledge(Storage.block(chest));
        StorageAudit.acknowledge(Storage.block(hopper));
        int start = allRecords(helper).size();
        chest.getItem(0).shrink(3);
        hopper.getItem(0).shrink(2);
        helper.assertTrue(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(helper.getLevel(), hopper),
                "Hopper actually pulled one diamond");
        StorageAudit.observe(Storage.block(chest));
        StorageAudit.observe(Storage.block(hopper));
        var rows = allRecords(helper).subList(start, allRecords(helper).size());
        helper.assertTrue(count(at(rows, chest.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 3,
                "Pending source removal survives hopper acknowledgment");
        helper.assertTrue(count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:gold_ingot") == 2,
                "Pending destination removal survives hopper acknowledgment");
        assertSingleTransfer(helper, rows, "minecraft:diamond", 1);
        helper.assertTrue(rows.size() == 4, "Only the two pending changes and transfer pair are logged");
        helper.succeed();
    }

    @GameTest
    public void hopperPushPreservesPendingChangesAtBothEndpoints(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos.east(), Blocks.CHEST);
        helper.setBlock(pos, Blocks.HOPPER.defaultBlockState()
                .setValue(net.minecraft.world.level.block.HopperBlock.FACING, Direction.EAST));
        var hopper = helper.getBlockEntity(pos, net.minecraft.world.level.block.entity.HopperBlockEntity.class);
        var chest = helper.getBlockEntity(pos.east(), RandomizableContainerBlockEntity.class);
        hopper.setItem(0, new ItemStack(Items.DIAMOND, 8));
        chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 8));
        StorageAudit.acknowledge(Storage.block(hopper));
        StorageAudit.acknowledge(Storage.block(chest));
        int start = allRecords(helper).size();
        hopper.getItem(0).shrink(3);
        chest.getItem(0).shrink(2);
        net.minecraft.world.level.block.entity.HopperBlockEntity.pushItemsTick(helper.getLevel(), hopper.getBlockPos(),
                hopper.getBlockState(), hopper);
        helper.assertTrue(hopper.getItem(0).getCount() == 4, "Hopper actually pushed one diamond");
        StorageAudit.observe(Storage.block(hopper));
        StorageAudit.observe(Storage.block(chest));
        var rows = allRecords(helper).subList(start, allRecords(helper).size());
        helper.assertTrue(count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 3,
                "Pending push source removal survives hopper acknowledgment");
        helper.assertTrue(count(at(rows, chest.getBlockPos()), "STORAGE_REMOVE", "minecraft:gold_ingot") == 2,
                "Pending push destination removal survives hopper acknowledgment");
        assertSingleTransfer(helper, rows, "minecraft:diamond", 1);
        helper.assertTrue(rows.size() == 4, "Only the two pending changes and transfer pair are logged");
        helper.succeed();
    }

    @GameTest
    public void looseHopperPickupPreservesPendingDestinationChanges(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.HOPPER);
        var hopper = helper.getBlockEntity(pos, net.minecraft.world.level.block.entity.HopperBlockEntity.class);
        hopper.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(hopper));
        Vec3 absolute = Vec3.atCenterOf(hopper.getBlockPos());
        var item = new ItemEntity(helper.getLevel(), absolute.x, absolute.y, absolute.z, new ItemStack(Items.GOLD_INGOT, 3));
        helper.getLevel().addFreshEntity(item);
        int start = allRecords(helper).size();
        hopper.getItem(0).shrink(2);
        helper.assertTrue(net.minecraft.world.level.block.entity.HopperBlockEntity.addItem(hopper, item),
                "Hopper actually collected the loose stack");
        StorageAudit.observe(Storage.block(hopper));
        var rows = allRecords(helper).subList(start, allRecords(helper).size());
        helper.assertTrue(count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 2,
                "Pending destination removal survives loose-item acknowledgment");
        assertSingleTransfer(helper, rows, "minecraft:gold_ingot", 3);
        helper.assertTrue(rows.size() == 3, "Only the pending change and transfer pair are logged");
        helper.succeed();
    }

    @GameTest
    public void loosePickupPreservesConcurrentDestinationChanges(GameTestHelper helper) throws IOException {
        for (int room : new int[]{1, 3}) {
            var pos = new BlockPos(room, 1, 2);
            helper.setBlock(pos, Blocks.HOPPER);
            var hopper = new net.minecraft.world.level.block.entity.HopperBlockEntity(
                    helper.absolutePos(pos), Blocks.HOPPER.defaultBlockState()) {
                boolean armed;
                @Override public void setChanged() {
                    super.setChanged();
                    if (armed) {
                        armed = false;
                        getItem(1).shrink(2);
                    }
                }
            };
            helper.getLevel().setBlockEntity(hopper);
            hopper.setItem(0, new ItemStack(Items.DIAMOND, 64 - room));
            for (int i = 1; i < 5; i++) hopper.setItem(i, new ItemStack(Items.DIRT, 64));
            StorageAudit.acknowledge(Storage.block(hopper));
            var center = Vec3.atCenterOf(hopper.getBlockPos());
            var item = new ItemEntity(helper.getLevel(), center.x, center.y, center.z, new ItemStack(Items.DIAMOND, 3));
            helper.getLevel().addFreshEntity(item);
            int start = allRecords(helper).size();
            hopper.armed = true;
            boolean complete = net.minecraft.world.level.block.entity.HopperBlockEntity.addItem(hopper, item);
            helper.assertTrue(complete == (room == 3) && !hopper.armed
                    && hopper.getItem(0).getCount() == 64, "Actual partial or complete loose pickup");
            StorageAudit.observe(Storage.block(hopper));
            var all = allRecords(helper);
            var rows = all.subList(start, all.size());
            assertSingleTransfer(helper, rows, "minecraft:diamond", room);
            helper.assertTrue(rows.size() == 3 && count(rows, "STORAGE_REMOVE", "minecraft:dirt") == 2,
                    "Unrelated silent edit logged once: " + rows);
        }
        helper.succeed();
    }

    private static void assertSingleTransfer(GameTestHelper helper, List<Map<String, String>> rows, String item, int quantity) {
        var transfers = rows.stream().filter(r -> r.get("action").startsWith("HOPPER_")).toList();
        helper.assertTrue(transfers.size() == 2 && count(transfers, "HOPPER_REMOVE", item) == quantity
                        && count(transfers, "HOPPER_ADD", item) == quantity,
                "Transfer has exactly one balanced pair");
        helper.assertTrue(transfers.getFirst().get("event_id").equals(transfers.getLast().get("event_id")),
                "Both transfer endpoints share an event");
        helper.assertTrue(rows.stream().allMatch(r -> r.get("player_uuid").isEmpty()), "Unknown changes have no player");
    }


    @GameTest
    public void disabledLootGenerationDoesNotRetainUnloadedStorage(GameTestHelper helper) throws Exception {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
        try (var state = new AuditState()) {
            // Failed initialization leaves no logger or tracked owners.
            state.useLog(null);
            StorageAudit.clear();
            chest.unpackLootTable(null);
            helper.assertTrue(chest.getLootTable() == null && !chest.isEmpty(), "Vanilla actually generated loot");
            ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.invoker().onUnload(chest, helper.getLevel());
            state.assertEmpty(helper, "Disabled loot generation and unload");
        }
        helper.succeed();
    }

    @GameTest
    public void shutdownClearsAuditStateEvenWithoutLogger(GameTestHelper helper) throws Exception {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        try (var state = new AuditState()) {
            StorageAudit.acknowledge(Storage.block(chest));
            state.useLog(null);
            var closeLog = ChestLoggerCsv.class.getDeclaredMethod("closeLog");
            closeLog.setAccessible(true);
            closeLog.invoke(null);
            state.assertEmpty(helper, "Shutdown without a logger");
        }
        helper.succeed();
    }

    @GameTest
    public void failedWriteDoesNotRetainObservedStorage(GameTestHelper helper) throws Exception {
        assertFailedWriteClearsState(helper, false);
    }

    @GameTest
    public void failedWriteDoesNotRetainScopedStorage(GameTestHelper helper) throws Exception {
        assertFailedWriteClearsState(helper, true);
    }

    private static void assertFailedWriteClearsState(GameTestHelper helper, boolean scoped) throws Exception {
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        var path = Files.createTempFile("chestlogger-failed-write-", ".csv");
        try (var state = new AuditState()) {
            StorageAudit.clear();
            var storage = Storage.block(chest);
            StorageAudit.acknowledge(storage);
            // A closed writer deterministically exercises the production IOException path.
            var failedLog = new CsvFile(path);
            failedLog.close();
            state.useLog(failedLog);
            if (scoped) {
                try (var ignored = StorageAudit.scope(null, "COMMAND", storage)) {
                    chest.getItem(0).shrink(1);
                }
            } else {
                chest.getItem(0).shrink(1);
                StorageAudit.observe(storage);
            }
            helper.assertTrue(!ChestLoggerCsv.isLogging(), "Write failure actually disabled logging");
            state.assertEmpty(helper, "Write failure during " + (scoped ? "scope closure" : "observation"));
        } finally {
            Files.delete(path);
        }
        helper.succeed();
    }

    /** Preserve the other GameTests' baselines while exercising static failure/shutdown state. */
    static final class AuditState implements AutoCloseable {
        private final Field log = ChestLoggerCsv.class.getDeclaredField("log");
        private final Object previousLog;
        private final Map<Map<Object, Object>, Map<Object, Object>> maps = new java.util.IdentityHashMap<>();
        private final Map<Collection<Object>, List<Object>> collections = new java.util.IdentityHashMap<>();

        @SuppressWarnings("unchecked")
        AuditState() throws ReflectiveOperationException {
            log.setAccessible(true);
            previousLog = log.get(null);
            for (var field : StorageAudit.class.getDeclaredFields()) {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof Map<?, ?> map) maps.put((Map<Object, Object>) map, new LinkedHashMap<>((Map<Object, Object>) map));
                else if (value instanceof Collection<?> collection) collections.put((Collection<Object>) collection, new ArrayList<>(collection));
            }
        }

        void useLog(CsvFile file) throws IllegalAccessException {
            log.set(null, file);
        }

        private void assertEmpty(GameTestHelper helper, String operation) {
            helper.assertTrue(maps.keySet().stream().allMatch(Map::isEmpty)
                    && collections.keySet().stream().allMatch(Collection::isEmpty), operation + " leaves no retained audit state");
        }

        @Override public void close() throws IllegalAccessException {
            StorageAudit.clear();
            maps.forEach(Map::putAll);
            collections.forEach(Collection::addAll);
            log.set(null, previousLog);
        }
    }

    @GameTest
    public void hopperMergeLeavesUnusedHalfUnopened(GameTestHelper helper) throws IOException {
        checkDoubleChestPush(helper, false, false);
    }

    @GameTest
    public void hopperPushIntoTwoPendingHalvesOpensOnlyTheFirst(GameTestHelper helper) throws IOException {
        checkDoubleChestPush(helper, true, false);
    }

    @GameTest
    public void hopperPushCountsNewlyUnpackedSecondHalf(GameTestHelper helper) throws IOException {
        checkDoubleChestPush(helper, false, true);
    }

    private static void placeHopperDoubleChest(GameTestHelper helper, BlockPos left) {
        var state = Blocks.CHEST.defaultBlockState()
                .setValue(net.minecraft.world.level.block.ChestBlock.FACING, Direction.NORTH);
        helper.setBlock(left, state.setValue(net.minecraft.world.level.block.ChestBlock.TYPE,
                net.minecraft.world.level.block.state.properties.ChestType.LEFT));
        helper.setBlock(left.east(), state.setValue(net.minecraft.world.level.block.ChestBlock.TYPE,
                net.minecraft.world.level.block.state.properties.ChestType.RIGHT));
    }

    private static void checkDoubleChestPush(GameTestHelper helper, boolean bothPending, boolean intoSecond)
            throws IOException {
        BlockPos pos = new BlockPos(2, 1, 2);
        placeHopperDoubleChest(helper, pos.east());
        helper.setBlock(pos, Blocks.HOPPER.defaultBlockState()
                .setValue(net.minecraft.world.level.block.HopperBlock.FACING, Direction.EAST));
        var hopper = helper.getBlockEntity(pos, net.minecraft.world.level.block.entity.HopperBlockEntity.class);
        // Vanilla orders a north-facing pair RIGHT first, even when pushing into LEFT.
        var first = helper.getBlockEntity(pos.east().east(), ChestBlockEntity.class);
        var second = helper.getBlockEntity(pos.east(), ChestBlockEntity.class);
        var combined = net.minecraft.world.level.block.entity.HopperBlockEntity.getContainerAt(
                helper.getLevel(), second.getBlockPos());
        helper.assertTrue(combined instanceof net.minecraft.world.CompoundContainer
                && Containers.atSlot(combined, 0).owner == first, "Hopper addresses a physical double chest");
        if (bothPending) {
            first.setLootTable(BuiltInLootTables.VILLAGE_CARTOGRAPHER);
            first.setLootTableSeed(12345L);
        } else if (intoSecond) {
            // Non-full, incompatible slots let isFullContainer stop before the pending half.
            for (int i = 0; i < first.getContainerSize(); i++) first.setItem(i, new ItemStack(Items.DIRT, 63));
        } else {
            first.setItem(0, new ItemStack(Items.DIAMOND, 6));
        }
        second.setLootTable(BuiltInLootTables.VILLAGE_CARTOGRAPHER);
        second.setLootTableSeed(67890L);
        hopper.setItem(0, new ItemStack(Items.DIAMOND, 2));
        for (var block : List.of(first, second, hopper)) StorageAudit.acknowledge(Storage.block(block));
        int start = allRecords(helper).size();
        hopper.getItem(0).shrink(1);
        net.minecraft.world.level.block.entity.HopperBlockEntity.pushItemsTick(helper.getLevel(),
                hopper.getBlockPos(), hopper.getBlockState(), hopper);
        for (var block : List.of(first, second, hopper)) StorageAudit.observe(Storage.block(block));
        helper.assertTrue(hopper.isEmpty() && first.getLootTable() == null, "Vanilla pushed one diamond");
        helper.assertTrue(intoSecond ? second.getLootTable() == null
                        : second.getLootTable() == BuiltInLootTables.VILLAGE_CARTOGRAPHER
                        && second.getLootTableSeed() == 67890L,
                "Only a visited half may generate its loot");
        var target = intoSecond ? second : first;
        helper.assertTrue(target.countItem(Items.DIAMOND) == (bothPending || intoSecond ? 1 : 7),
                "The receiving half contains exactly the expected diamonds");
        var log = allRecords(helper);
        var rows = log.subList(start, log.size());
        assertSingleTransfer(helper, rows, "minecraft:diamond", 1);
        helper.assertTrue(rows.size() == 3 && count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 1
                        && count(at(rows, target.getBlockPos()), "HOPPER_ADD", "minecraft:diamond") == 1,
                "One pending edit and one transfer to the actual receiver, with no loot or duplicate rows");
        helper.succeed();
    }

    @GameTest
    public void incompatibleDoubleChestPullBoundsReadsAndSettlesBothEnds(GameTestHelper helper) throws Exception {
        var pos = new BlockPos(2, 2, 2);
        placeHopperDoubleChest(helper, pos);
        helper.setBlock(pos.below(), Blocks.HOPPER);
        class CountingChest extends ChestBlockEntity {
            int reads;
            int extractions;
            CountingChest(BlockPos absolute) { super(absolute, helper.getLevel().getBlockState(absolute)); }
            @Override public ItemStack getItem(int slot) { reads++; return super.getItem(slot); }
            @Override public ItemStack removeItem(int slot, int amount) {
                extractions++;
                return super.removeItem(slot, amount);
            }
        }
        var left = new CountingChest(helper.absolutePos(pos));
        var right = new CountingChest(helper.absolutePos(pos.east()));
        var hopper = new net.minecraft.world.level.block.entity.HopperBlockEntity(
                helper.absolutePos(pos.below()), Blocks.HOPPER.defaultBlockState()) {
            int reads;
            @Override public ItemStack getItem(int slot) { reads++; return super.getItem(slot); }
        };
        for (var chest : List.of(left, right)) {
            for (int i = 0; i < 27; i++) chest.setItem(i, new ItemStack(Items.DIRT, 8));
            helper.getLevel().setBlockEntity(chest);
        }
        for (int i = 0; i < 5; i++) hopper.setItem(i, new ItemStack(Items.DIAMOND, 8));
        helper.getLevel().setBlockEntity(hopper);
        for (var block : List.of(left, right, hopper)) StorageAudit.acknowledge(Storage.block(block));
        try (var state = new AuditState()) {
            state.useLog(null);
            left.reads = right.reads = hopper.reads = 0;
            helper.assertFalse(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(
                    helper.getLevel(), hopper), "Disabled logging leaves the failed pull alone");
            helper.assertTrue(left.reads + right.reads == 54 && hopper.reads == 54 * 5,
                    "Disabled logging adds no reads to the vanilla slot loop");
        }
        int start = allRecords(helper).size();
        left.getItem(0).shrink(2);
        right.getItem(0).shrink(3);
        hopper.getItem(0).shrink(4);
        left.reads = right.reads = hopper.reads = left.extractions = right.extractions = 0;
        helper.assertFalse(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(
                helper.getLevel(), hopper), "All incompatible insertions failed");
        helper.assertTrue(left.extractions == 27 && right.extractions == 27, "All 54 real extractions ran");
        // The changed first slot costs one extra cache comparison per inventory.
        helper.assertTrue(left.reads + right.reads <= 54 + 54 + 2 && hopper.reads <= 54 * 5 + 5 + 1,
                "At most one audit pass per inventory, reads were " + (left.reads + right.reads) + " / " + hopper.reads);
        helper.assertTrue(left.countItem(Items.DIRT) == 214 && right.countItem(Items.DIRT) == 213
                        && hopper.countItem(Items.DIAMOND) == 36, "Every rejected extraction rolled back");
        var log = allRecords(helper);
        var rows = log.subList(start, log.size());
        helper.assertTrue(rows.size() == 3 && count(at(rows, left.getBlockPos()), "STORAGE_REMOVE", "minecraft:dirt") == 2
                        && count(at(rows, right.getBlockPos()), "STORAGE_REMOVE", "minecraft:dirt") == 3
                        && count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 4,
                "The failed pull settled earlier edits at both ends with no transfer rows");
        helper.succeed();
    }

    @GameTest
    public void hopperRetryPreservesSilentEditsToTransferredItem(GameTestHelper helper) throws IOException {
        var pos = new BlockPos(2, 2, 2);
        helper.setBlock(pos, Blocks.CHEST);
        helper.setBlock(pos.below(), Blocks.HOPPER);
        var chest = helper.getBlockEntity(pos, ChestBlockEntity.class);
        var hopper = new net.minecraft.world.level.block.entity.HopperBlockEntity(
                helper.absolutePos(pos.below()), Blocks.HOPPER.defaultBlockState()) {
            boolean changed;
            boolean changedDuringWrite;
            @Override public void setChanged() {
                super.setChanged();
                if (changed && !changedDuringWrite) {
                    changedDuringWrite = true;
                    getItem(4).shrink(1);
                }
            }
            @Override public boolean canPlaceItem(int slot, ItemStack stack) {
                if (!changed && slot == 4 && stack.is(Items.DIRT)) {
                    changed = true;
                    chest.getItem(1).shrink(2);
                    getItem(0).shrink(3);
                }
                return super.canPlaceItem(slot, stack);
            }
        };
        helper.getLevel().setBlockEntity(hopper);
        chest.setItem(0, new ItemStack(Items.DIRT, 1));
        chest.setItem(1, new ItemStack(Items.DIAMOND, 8));
        for (int i = 0; i < 4; i++) hopper.setItem(i, new ItemStack(Items.DIAMOND, 8));
        hopper.setItem(4, new ItemStack(Items.GOLD_INGOT, 8));
        StorageAudit.acknowledge(Storage.block(chest));
        StorageAudit.acknowledge(Storage.block(hopper));
        int start = allRecords(helper).size();
        helper.assertTrue(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(
                helper.getLevel(), hopper), "A retry succeeded");
        helper.assertTrue(hopper.changed && hopper.changedDuringWrite && chest.getItem(0).is(Items.DIRT)
                        && chest.getItem(1).getCount() == 5 && hopper.getItem(0).getCount() == 6,
                "The rejected last item was restored and one diamond actually moved after both edits");
        StorageAudit.observe(Storage.block(chest));
        StorageAudit.observe(Storage.block(hopper));
        var log = allRecords(helper);
        var rows = log.subList(start, log.size());
        assertSingleTransfer(helper, rows, "minecraft:diamond", 1);
        helper.assertTrue(rows.size() == 5 && count(at(rows, chest.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 2
                        && count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:diamond") == 3
                        && count(at(rows, hopper.getBlockPos()), "STORAGE_REMOVE", "minecraft:gold_ingot") == 1,
                "Silent edits during retries and the write survive acknowledgment");
        helper.succeed();
    }
}
