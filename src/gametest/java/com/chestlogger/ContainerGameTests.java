package com.chestlogger;

import com.chestlogger.csv.CsvFile;
import com.chestlogger.csv.CsvTests;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ContainerGameTests {
    @GameTest
    public void clicksAndCustomItems(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.CHEST);
        var chest = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var player = helper.makeMockServerPlayerInLevel();
        chest.setItem(0, new ItemStack(Items.DIAMOND, 8));
        helper.useBlock(pos, player);
        helper.assertTrue(player.containerMenu.slots.size() == 63, "Chest menu opened");
        player.containerMenu.clicked(0, 0, ContainerInput.PICKUP, player);
        player.containerMenu.clicked(1, 0, ContainerInput.PICKUP, player);
        player.containerMenu.clicked(1, 0, ContainerInput.QUICK_MOVE, player);
        ItemStack special = new ItemStack(Items.DIAMOND, 3);
        special.set(DataComponents.CUSTOM_NAME, Component.literal("=Rare, \"diamond\" 日本語"));
        player.getInventory().setItem(0, special);
        int inventorySlot = player.containerMenu.findSlot(player.getInventory(), 0).orElseThrow();
        player.containerMenu.clicked(inventorySlot, 0, ContainerInput.QUICK_MOVE, player);
        player.doCloseContainer();
        var records = records(helper, player);
        helper.assertTrue(count(records, "REMOVE", "minecraft:diamond") == 16, "Pickup and shift-click removals logged");
        helper.assertTrue(count(records, "ADD", "minecraft:diamond") == 11, "Deposits logged");
        helper.assertTrue(records.stream().anyMatch(r -> r.get("action").equals("OPEN")), "Open hook logged");
        helper.assertTrue(records.stream().anyMatch(r -> r.get("action").equals("CLOSE")), "Close hook logged");
        var named = records.stream().filter(r -> r.get("quantity").equals("3")).findFirst().orElseThrow();
        helper.assertTrue(named.get("item_name").equals("'=Rare, \"diamond\" 日本語"), "Spreadsheet formula protected");
        helper.assertTrue(named.get("item_data").contains("minecraft:custom_name"), "Custom item data preserved");
        helper.succeed();
    }

    @GameTest
    public void menuTracksReplacedSlotsAndPendingChanges(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var menu = player.inventoryMenu;
        var pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.BARREL);
        helper.setBlock(pos.east(), Blocks.BARREL);
        var first = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var second = helper.getBlockEntity(pos.east(), RandomizableContainerBlockEntity.class);
        first.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.block(first));
        int slot = menu.findSlot(player.getInventory(), 9).orElseThrow();
        helper.assertTrue(Containers.inMenu(menu, player).isEmpty(), "Player inventory has no storage");
        // Simulate a mod replacing slots in place with interleaved physical inventories.
        var original = List.copyOf(menu.slots);
        try {
            menu.slots.set(slot, new Slot(first, 0, 0, 0));
            menu.slots.set(slot + 1, new Slot(second, 0, 0, 0));
            menu.slots.set(slot + 2, new Slot(first, 1, 0, 0));
            helper.assertTrue(Containers.inMenu(menu, player).equals(List.of(Storage.block(first), Storage.block(second))),
                    "Each physical inventory appears once in first-slot order");
            int start = allRecords(helper).size();
            first.getItem(0).shrink(2);
            menu.clicked(slot + 3, 0, ContainerInput.PICKUP, player);
            var pending = allRecords(helper);
            helper.assertTrue(pending.size() == start + 1 && pending.getLast().get("action").equals("STORAGE_REMOVE")
                    && pending.getLast().get("quantity").equals("2") && pending.getLast().get("player_uuid").isEmpty(),
                    "A no-op settles pending automation without a player row");
            first.getItem(0).grow(3);
            menu.clicked(slot, 0, ContainerInput.PICKUP, player);
            menu.clicked(slot + 1, 0, ContainerInput.PICKUP, player);
            StorageAudit.observe(Storage.block(first));
            StorageAudit.observe(Storage.block(second));
            var records = allRecords(helper);
            var rows = records.subList(start + 1, records.size());
            helper.assertTrue(rows.size() == 3 && rows.getFirst().get("action").equals("STORAGE_ADD")
                    && rows.getFirst().get("quantity").equals("3") && rows.getFirst().get("player_uuid").isEmpty(),
                    "Silent growth precedes the pickup and re-observation adds no rows");
            var moves = rows.stream().filter(r -> r.get("player_uuid").equals(player.getStringUUID())).toList();
            helper.assertTrue(count(at(moves, first.getBlockPos()), "REMOVE", "minecraft:diamond") == 9
                    && count(at(moves, second.getBlockPos()), "ADD", "minecraft:diamond") == 9,
                    "The replacement slots identify the correct source and destination");
        } finally {
            for (int i = slot; i < slot + 3; i++) menu.slots.set(i, original.get(i));
        }
        helper.assertTrue(Containers.inMenu(menu, player).isEmpty(), "Restored menu drops the storage aliases");
        helper.succeed();
    }

    @GameTest
    public void nestedActionsOnSameBarrelAreCountedOnce(GameTestHelper helper) throws IOException {
        var outer = helper.makeMockServerPlayerInLevel();
        var inner = helper.makeMockServerPlayerInLevel();
        var pos = new BlockPos(2, 2, 2);
        helper.setBlock(pos, Blocks.BARREL);
        helper.setBlock(pos.below(), Blocks.HOPPER);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(pos.below(), HopperBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 10));
        helper.useBlock(pos, outer);
        helper.useBlock(pos, inner);
        int start = allRecords(helper).size();
        try (var command = StorageAudit.scope(null, "COMMAND", Storage.block(barrel), Storage.block(hopper))) {
            try (var menu = StorageAudit.menu(outer.containerMenu, outer)) {
                barrel.getItem(0).shrink(2);
                inner.containerMenu.clicked(0, 1, ContainerInput.PICKUP, inner);
                barrel.getItem(0).shrink(1);
            }
            helper.assertTrue(HopperBlockEntity.suckInItems(helper.getLevel(), hopper), "Nested pull succeeded");
        }
        var rows = allRecords(helper).stream().skip(start).toList();
        helper.assertTrue(rows.size() == 5 && count(records(helper, outer), "REMOVE", "minecraft:diamond") == 3
                && count(records(helper, inner), "REMOVE", "minecraft:diamond") == 4
                && count(rows, "HOPPER_REMOVE", "minecraft:diamond") == 1
                && count(rows, "HOPPER_ADD", "minecraft:diamond") == 1, "No duplicated command deltas " + rows);
        outer.doCloseContainer();
        inner.doCloseContainer();
        helper.succeed();
    }

    @GameTest
    public void pendingHalfIsUntouchedByHopperAccounting(GameTestHelper helper) throws IOException {
        var pos = new BlockPos(2, 1, 2);
        var state = Blocks.CHEST.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        helper.setBlock(pos, state.setValue(ChestBlock.TYPE, ChestType.LEFT));
        helper.setBlock(pos.east(), state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        helper.setBlock(pos.west(), Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.EAST));
        var hopper = helper.getBlockEntity(pos.west(), HopperBlockEntity.class);
        var pending = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var first = helper.getBlockEntity(pos.east(), RandomizableContainerBlockEntity.class);
        first.setItem(0, new ItemStack(Items.DIAMOND, 3));
        var loot = net.minecraft.world.level.storage.loot.BuiltInLootTables.SIMPLE_DUNGEON;
        pending.setLootTable(loot);
        pending.setLootTableSeed(12345);
        var combined = new net.minecraft.world.CompoundContainer(first, pending);
        int start = allRecords(helper).size();
        try (var rejected = new HopperTransfer()) {
            HopperTransfer.prepare(hopper, 0, combined);
            HopperTransfer.complete(hopper, combined, 1, new ItemStack(Items.DIRT));
        }
        helper.assertTrue(loot.equals(pending.getLootTable()) && pending.getLootTableSeed() == 12345
                && allRecords(helper).size() == start, "Rejected offer leaves both loot and log unchanged");
        hopper.setItem(0, new ItemStack(Items.DIAMOND));
        helper.succeedWhen(() -> {
            helper.assertTrue(hopper.isEmpty() && first.getItem(0).getCount() == 4, "First half accepted merge");
            helper.assertTrue(loot.equals(pending.getLootTable()) && pending.getLootTableSeed() == 12345,
                    "Neither rejected nor accepted accounting generated loot");
            try {
                var rows = hopperRecords(helper, start, hopper.getBlockPos(), first.getBlockPos(), pending.getBlockPos());
                helper.assertTrue(rows.size() == 2, "One transfer");
                assertHopperPairs(helper, rows);
            } catch (IOException error) { throw new UncheckedIOException(error); }
        });
    }

    @GameTest
    public void nestedMenuClickKeepsSeparateSnapshots(GameTestHelper helper) throws IOException {
        var outer = helper.makeMockServerPlayerInLevel();
        var inner = helper.makeMockServerPlayerInLevel();
        var pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.BARREL);
        helper.setBlock(pos.east(), Blocks.BARREL);
        var first = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        var second = helper.getBlockEntity(pos.east(), RandomizableContainerBlockEntity.class);
        first.setItem(0, new ItemStack(Items.DIAMOND, 8));
        second.setItem(0, new ItemStack(Items.EMERALD, 4));
        helper.useBlock(pos, outer);
        helper.useBlock(pos.east(), inner);
        int start = allRecords(helper).size();
        try (var scope = StorageAudit.menu(outer.containerMenu, outer)) {
            first.getItem(0).shrink(2);
            inner.containerMenu.clicked(0, 0, ContainerInput.QUICK_MOVE, inner);
            first.getItem(0).shrink(1);
        }
        StorageAudit.observe(Storage.block(first));
        StorageAudit.observe(Storage.block(second));
        helper.assertTrue(allRecords(helper).size() == start + 2
                && count(records(helper, outer), "REMOVE", "minecraft:diamond") == 3
                && count(records(helper, inner), "REMOVE", "minecraft:emerald") == 4,
                "Each menu action has its own actor and is acknowledged exactly once");
        outer.doCloseContainer();
        inner.doCloseContainer();
        helper.succeed();
    }

    @GameTest
    public void reentrantMenuOnSameBarrelSettlesBothPlayersOnce(GameTestHelper helper) throws IOException {
        var first = helper.makeMockServerPlayerInLevel();
        var second = helper.makeMockServerPlayerInLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 8));
        helper.useBlock(pos, first);
        helper.useBlock(pos, second);
        int start = allRecords(helper).size();
        try (var command = StorageAudit.scope(first, "COMMAND", Storage.block(barrel));
             var outer = StorageAudit.menu(first.containerMenu, first)) {
            barrel.getItem(0).shrink(2);
            second.containerMenu.clicked(0, 1, ContainerInput.PICKUP, second);
            barrel.getItem(0).shrink(1);
        }
        StorageAudit.observe(Storage.block(barrel));
        var all = allRecords(helper);
        var rows = at(all.subList(start, all.size()), barrel.getBlockPos());
        helper.assertTrue(rows.size() == 3 && count(rows, "REMOVE", "minecraft:diamond") == 6
                && count(records(helper, first), "REMOVE", "minecraft:diamond") == 3
                && count(records(helper, second), "REMOVE", "minecraft:diamond") == 3,
                "A nested menu withdrawal is excluded from both outer transactions: " + rows);
        first.doCloseContainer();
        second.doCloseContainer();
        helper.succeed();
    }

    @GameTest
    public void staleMenuNeverReRegistersOwners(GameTestHelper helper) throws IOException {
        var viewer = helper.makeMockServerPlayerInLevel();
        var breaker = helper.makeMockServerPlayerInLevel();
        var pos = new BlockPos(1, 1, 2);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        helper.useBlock(pos, viewer);
        helper.assertTrue(breaker.gameMode.destroyBlock(helper.absolutePos(pos)), "Other player broke barrel");
        viewer.doCloseContainer();
        helper.assertTrue(StorageAudit.find(barrel) == null, "Closing a stale menu cannot register dead storage");
        helper.assertTrue(at(records(helper, viewer), barrel.getBlockPos()).stream()
                .filter(row -> row.get("action").equals("CLOSE")).count() == 1, "One close record for the removed barrel");

        helper.setBlock(pos, Blocks.CHEST);
        helper.useBlock(pos, viewer);
        var ender = viewer.getEnderChestInventory();
        helper.assertTrue(StorageAudit.find(ender) != null && viewer.hasContainerOpen(), "Simulate disconnect with a tracked inventory");
        ender.setItem(0, new ItemStack(Items.DIAMOND, 8));
        StorageAudit.acknowledge(Storage.ender(viewer));
        int start = allRecords(helper).size();
        ender.getItem(0).shrink(3);
        var oldMenu = viewer.containerMenu;
        viewer.remove(net.minecraft.world.entity.Entity.RemovalReason.UNLOADED_WITH_PLAYER);
        helper.assertTrue(Containers.inMenu(oldMenu, viewer).isEmpty(),
                "A late callback on the removed viewer cannot register storage");
        try (var command = StorageAudit.scope(null, "COMMAND")) { StorageAudit.prepareCommand(command); }
        var all = allRecords(helper);
        var privateRows = all.subList(start, all.size()).stream()
                .filter(row -> row.get("storage_owner_uuid").equals(viewer.getStringUUID())).toList();
        helper.assertTrue(privateRows.size() == 1 && count(privateRows, "STORAGE_REMOVE", "minecraft:diamond") == 3,
                "Disconnect settles the final silent ender inventory edit: " + privateRows);
        helper.assertTrue(StorageAudit.find(ender) == null && StorageAudit.find(barrel) == null,
                "Neither unloaded player nor destroyed barrel returned to the scan");
        helper.succeed();
    }

    @GameTest
    public void simultaneousPlayersAndExternalChanges(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.BARREL);
        var barrel = helper.getBlockEntity(pos, RandomizableContainerBlockEntity.class);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 10));
        var first = helper.makeMockServerPlayerInLevel();
        var second = helper.makeMockServerPlayerInLevel();
        helper.useBlock(pos, first);
        helper.useBlock(pos, second);
        first.containerMenu.clicked(0, 1, ContainerInput.PICKUP, first);
        second.containerMenu.clicked(0, 1, ContainerInput.PICKUP, second);
        // Represents an automation or command change between player actions.
        barrel.removeItem(0, 1);
        first.containerMenu.clicked(1, 0, ContainerInput.PICKUP, first);
        helper.assertTrue(count(records(helper, first), "REMOVE", "minecraft:diamond") == 5, "First player attributed 5");
        helper.assertTrue(count(records(helper, second), "REMOVE", "minecraft:diamond") == 3, "Second player attributed 3");
        helper.assertTrue(count(records(helper, first), "ADD", "minecraft:diamond") == 5, "Only actual deposit attributed");
        first.doCloseContainer();
        second.doCloseContainer();
        helper.succeed();
    }

    @GameTest
    public void doubleChestDoesNotDuplicateItemTotals(GameTestHelper helper) throws IOException {
        BlockPos leftPos = new BlockPos(1, 1, 1);
        BlockPos rightPos = leftPos.east();
        var state = Blocks.CHEST.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        helper.setBlock(leftPos, state.setValue(ChestBlock.TYPE, ChestType.LEFT));
        helper.setBlock(rightPos, state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        var left = helper.getBlockEntity(leftPos, RandomizableContainerBlockEntity.class);
        var right = helper.getBlockEntity(rightPos, RandomizableContainerBlockEntity.class);
        left.setItem(0, new ItemStack(Items.DIAMOND, 4));
        right.setItem(0, new ItemStack(Items.GOLD_INGOT, 7));
        var player = helper.makeMockServerPlayerInLevel();
        helper.useBlock(leftPos, player);
        helper.assertTrue(player.containerMenu.slots.size() == 90, "Double chest opened");
        player.containerMenu.clicked(0, 0, ContainerInput.QUICK_MOVE, player);
        player.containerMenu.clicked(27, 0, ContainerInput.QUICK_MOVE, player);
        var rows = records(helper, player);
        helper.assertTrue(count(rows, "REMOVE", "minecraft:diamond") == 4, "Diamonds logged once");
        helper.assertTrue(count(rows, "REMOVE", "minecraft:gold_ingot") == 7, "Gold logged once");
        for (var row : rows) {
            if (row.get("action").equals("REMOVE")) {
                BlockPos physicalPos = row.get("item_id").equals("minecraft:diamond") ? left.getBlockPos() : right.getBlockPos();
                helper.assertTrue(row.get("x").equals(Integer.toString(physicalPos.getX())), "Actual half coordinates");
                helper.assertTrue(row.get("z").equals(Integer.toString(physicalPos.getZ())), "Actual half coordinates");
            }
        }
        player.doCloseContainer();
        helper.succeed();
    }

    @GameTest
    public void storagePlacementsIdentifyPlayerAndPhysicalBlock(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        var blocks = List.of(Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.BARREL, Blocks.SHULKER_BOX,
                Blocks.DYED_SHULKER_BOX.blue(), Blocks.HOPPER, Blocks.DISPENSER, Blocks.DROPPER);
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            BlockPos pos = new BlockPos(1 + (i % 4) * 2, 1, 1 + (i / 4) * 2);
            placeOnFloor(helper, player, pos, (BlockItem) block.asItem());
            var rows = at(records(helper, player), helper.absolutePos(pos));
            helper.assertTrue(rows.size() == 1 && rows.getFirst().get("action").equals("PLACE"),
                    "Exactly one placement for " + block);
            var row = rows.getFirst();
            helper.assertTrue(row.get("container").equals(BuiltInRegistries.BLOCK.getKey(block).toString()),
                    "Placed block type recorded");
            helper.assertTrue(row.get("item_id").isEmpty() && row.get("quantity").isEmpty()
                            && row.get("quantity_delta").isEmpty() && row.get("related_x").isEmpty()
                            && row.get("related_y").isEmpty() && row.get("related_z").isEmpty(),
                    "Placement is not an item transfer");
        }
        helper.assertTrue(records(helper, player).size() == blocks.size(), "No extra placement rows");

        BlockPos firstPos = new BlockPos(1, 1, 5);
        BlockPos secondPos = firstPos.east();
        placeOnFloor(helper, player, firstPos, (BlockItem) Items.CHEST);
        placeOnFloor(helper, player, secondPos, (BlockItem) Items.CHEST);
        helper.assertTrue(helper.getLevel().getBlockState(helper.absolutePos(firstPos)).getValue(ChestBlock.TYPE)
                != ChestType.SINGLE, "Placed chests joined into a double chest");
        var rows = records(helper, player);
        helper.assertTrue(rows.size() == blocks.size() + 2
                        && at(rows, helper.absolutePos(firstPos)).size() == 1
                        && at(rows, helper.absolutePos(secondPos)).size() == 1,
                "Joining a double chest logs only the newly placed half");
        helper.succeed();
    }

    @GameTest
    public void failedAndUnsupportedPlacementsAreNotLogged(GameTestHelper helper) throws IOException {
        var player = helper.makeMockServerPlayerInLevel();
        BlockPos pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos.below(), Blocks.STONE);
        helper.setBlock(pos, Blocks.BEDROCK);
        BlockPos support = helper.absolutePos(pos.below());
        ItemStack hopper = new ItemStack(Items.HOPPER);
        player.setItemInHand(InteractionHand.MAIN_HAND, hopper);
        var hit = new BlockHitResult(Vec3.atCenterOf(support), Direction.UP, support, false);
        var context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, hopper, hit);
        helper.assertFalse(((BlockItem) Items.HOPPER).place(context).consumesAction(), "Occupied placement fails");
        helper.assertTrue(helper.getLevel().getBlockState(helper.absolutePos(pos)).is(Blocks.BEDROCK),
                "Failed placement left the block intact");
        placeOnFloor(helper, player, pos.east(2), (BlockItem) Items.STONE);
        helper.assertTrue(records(helper, player).isEmpty(), "Failed and non-storage placements have no rows");
        helper.succeed();
    }

    @GameTest
    public void hopperPlacementAndSuccessfulBreak(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(2, 2, 2);
        helper.setBlock(pos, Blocks.CHEST);
        var player = helper.makeMockServerPlayerInLevel();
        BlockPos absolute = helper.absolutePos(pos);
        ItemStack hopper = new ItemStack(Items.HOPPER, 1);
        player.setItemInHand(InteractionHand.MAIN_HAND, hopper);
        var hit = new BlockHitResult(Vec3.atCenterOf(absolute), Direction.DOWN, absolute, false);
        var context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, hopper, hit);
        var result = ((BlockItem) Items.HOPPER).place(context);
        helper.assertTrue(result.consumesAction(), "Hopper placed successfully");
        helper.assertTrue(helper.getLevel().getBlockState(absolute.below()).is(Blocks.HOPPER), "Actual hopper placed");
        var rows = records(helper, player);
        var placements = at(rows, absolute.below());
        helper.assertTrue(placements.size() == 1 && placements.getFirst().get("action").equals("PLACE")
                        && placements.getFirst().get("container").equals("minecraft:hopper"),
                "Hopper placement records its own position and placer");
        helper.assertTrue(rows.stream().filter(r -> r.get("action").equals("HOPPER_PLACED_BELOW")).count() == 1,
                "Single hopper event");
        helper.assertTrue(rows.size() == 2 && rows.getFirst().get("event_id").equals(rows.getLast().get("event_id")),
                "Placement and affected-container rows share one player action ID");
        helper.assertTrue(rows.getLast().get("related_y").equals(Integer.toString(absolute.getY() - 1)), "Hopper coordinates logged");
        helper.assertTrue(player.gameMode.destroyBlock(absolute), "Chest broken through player game mode");
        helper.assertTrue(records(helper, player).stream().filter(r -> r.get("action").equals("BREAK")).count() == 1,
                "Successful break logged once");
        helper.succeed();
    }

    @GameTest
    public void canceledBreakIsNotLogged(GameTestHelper helper) throws IOException {
        BlockPos pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.SHULKER_BOX);
        var player = helper.makeMockServerPlayerInLevel();
        // Cancel only this player's break, leaving the other tests unaffected.
        PlayerBlockBreakEvents.BEFORE.register((level, actor, blockPos, state, entity) -> !actor.getUUID().equals(player.getUUID()));
        boolean broken = player.gameMode.destroyBlock(helper.absolutePos(pos));
        helper.assertFalse(broken, "Break canceled by server protection");
        helper.assertTrue(records(helper, player).stream().noneMatch(r -> r.get("action").equals("BREAK")), "No false break record");
        helper.succeed();
    }

    @GameTest(maxTicks = 700)
    public void hopperMovesWholeStackWithoutBlamingOpenPlayer(GameTestHelper helper) throws IOException {
        int firstRow = allRecords(helper).size();
        BlockPos topPos = new BlockPos(2, 2, 2);
        BlockPos hopperPos = topPos.below();
        BlockPos bottomPos = hopperPos.east();
        helper.setBlock(topPos, Blocks.CHEST);
        helper.setBlock(bottomPos, Blocks.CHEST);
        helper.setBlock(hopperPos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.EAST));
        var top = helper.getBlockEntity(topPos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(hopperPos, HopperBlockEntity.class);
        var bottom = helper.getBlockEntity(bottomPos, RandomizableContainerBlockEntity.class);
        var player = helper.makeMockServerPlayerInLevel();
        player.getInventory().setItem(0, new ItemStack(Items.DIRT, 64));
        helper.useBlock(topPos, player);
        int slot = player.containerMenu.findSlot(player.getInventory(), 0).orElseThrow();
        player.containerMenu.clicked(slot, 0, ContainerInput.QUICK_MOVE, player);
        // Keep the menu open while real server ticks move the entire stack through the hopper.
        helper.succeedWhen(() -> {
            helper.assertTrue(top.isEmpty() && hopper.isEmpty() && bottom.getItem(0).getCount() == 64,
                    "Entire stack reached the lower chest");
            try {
                var rows = hopperRecords(helper, firstRow, top.getBlockPos(), hopper.getBlockPos(), bottom.getBlockPos());
                assertHopperPairs(helper, rows);
                helper.assertTrue(rows.size() == 256, "Exactly two rows per move on each of the two hops");
                helper.assertTrue(count(at(rows, top.getBlockPos()), "HOPPER_REMOVE", "minecraft:dirt") == 64,
                        "Top chest lost 64 through hopper transfers");
                helper.assertTrue(count(at(rows, hopper.getBlockPos()), "HOPPER_ADD", "minecraft:dirt") == 64
                                && count(at(rows, hopper.getBlockPos()), "HOPPER_REMOVE", "minecraft:dirt") == 64,
                        "Hopper received and forwarded 64");
                helper.assertTrue(count(at(rows, bottom.getBlockPos()), "HOPPER_ADD", "minecraft:dirt") == 64,
                        "Lower chest received 64");
                var playerRows = records(helper, player);
                helper.assertTrue(count(playerRows, "ADD", "minecraft:dirt") == 64
                                && count(playerRows, "REMOVE", "minecraft:dirt") == 0,
                        "Only the actual deposit is attributed to the player with the menu open");
                player.doCloseContainer();
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
    }

    @GameTest(maxTicks = 80)
    public void hopperToShulkerCanBeTracedToPlacer(GameTestHelper helper) throws IOException {
        int firstRow = allRecords(helper).size();
        BlockPos chestPos = new BlockPos(2, 2, 2);
        BlockPos hopperPos = chestPos.below();
        BlockPos shulkerPos = hopperPos.east();
        helper.setBlock(chestPos, Blocks.CHEST);
        var placer = helper.makeMockServerPlayerInLevel();
        placeOnFloor(helper, placer, shulkerPos, (BlockItem) Items.SHULKER_BOX);
        BlockPos absoluteShulker = helper.absolutePos(shulkerPos);
        ItemStack hopperItem = new ItemStack(Items.HOPPER);
        placer.setItemInHand(InteractionHand.MAIN_HAND, hopperItem);
        var hit = new BlockHitResult(Vec3.atCenterOf(absoluteShulker), Direction.WEST, absoluteShulker, false);
        var context = new BlockPlaceContext(placer, InteractionHand.MAIN_HAND, hopperItem, hit);
        helper.assertTrue(((BlockItem) Items.HOPPER).place(context).consumesAction(), "Player placed the transfer hopper");
        helper.assertTrue(helper.getLevel().getBlockState(helper.absolutePos(hopperPos)).getValue(HopperBlock.FACING)
                == Direction.EAST, "Hopper points into the shulker box");
        var chest = helper.getBlockEntity(chestPos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(hopperPos, HopperBlockEntity.class);
        var shulker = helper.getBlockEntity(shulkerPos, RandomizableContainerBlockEntity.class);
        chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
        helper.succeedWhen(() -> {
            helper.assertTrue(chest.isEmpty() && hopper.isEmpty() && shulker.getItem(0).getCount() == 3,
                    "Diamonds moved from the chest through the hopper into the shulker");
            try {
                var transfers = hopperRecords(helper, firstRow, chest.getBlockPos(), hopper.getBlockPos(), shulker.getBlockPos());
                assertHopperPairs(helper, transfers);
                helper.assertTrue(transfers.size() == 12
                                && count(at(transfers, chest.getBlockPos()), "HOPPER_REMOVE", "minecraft:diamond") == 3
                                && count(at(transfers, shulker.getBlockPos()), "HOPPER_ADD", "minecraft:diamond") == 3,
                        "Both hops logged with actual quantities");
                var playerRows = records(helper, placer);
                for (var placed : List.of(hopper, shulker)) {
                    var rows = at(playerRows, placed.getBlockPos());
                    helper.assertTrue(rows.size() == 1 && rows.getFirst().get("action").equals("PLACE"),
                            "Transfer endpoint links to the player's placement history");
                }
                helper.assertTrue(playerRows.size() == 3 && at(playerRows, chest.getBlockPos()).getFirst()
                        .get("action").equals("HOPPER_PLACED_BELOW"), "Affected chest also links to the hopper placer");
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
    }

    @GameTest(maxTicks = 60)
    public void fullAndPoweredHoppersDoNotLogTransfers(GameTestHelper helper) throws IOException {
        int firstRow = allRecords(helper).size();
        BlockPos topPos = new BlockPos(2, 2, 2);
        BlockPos hopperPos = topPos.below();
        helper.setBlock(topPos, Blocks.CHEST);
        helper.setBlock(hopperPos, Blocks.HOPPER);
        var top = helper.getBlockEntity(topPos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(hopperPos, HopperBlockEntity.class);
        for (int slot = 0; slot < hopper.getContainerSize(); slot++) hopper.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        // Force vanilla's failed insertion/restore path for both a last item and a larger stack.
        for (int quantity : List.of(1, 8)) {
            top.setItem(0, new ItemStack(Items.DIRT, quantity));
            helper.assertFalse(HopperBlockEntity.suckInItems(helper.getLevel(), hopper), "Full hopper rejects insertion");
            helper.assertTrue(top.getItem(0).getCount() == quantity, "Rejected pull restores source stack");
        }
        BlockPos poweredPos = new BlockPos(5, 1, 2);
        helper.setBlock(poweredPos.above(), Blocks.CHEST);
        helper.setBlock(poweredPos.west(), Blocks.REDSTONE_BLOCK);
        helper.setBlock(poweredPos, Blocks.HOPPER);
        // Deliver the power-source notification explicitly before observing subsequent server ticks.
        helper.getLevel().neighborChanged(helper.absolutePos(poweredPos), Blocks.REDSTONE_BLOCK, null);
        helper.assertTrue(helper.getLevel().hasNeighborSignal(helper.absolutePos(poweredPos)), "Power source reaches hopper");
        var powered = helper.getBlockEntity(poweredPos, HopperBlockEntity.class);
        var poweredTop = helper.getBlockEntity(poweredPos.above(), RandomizableContainerBlockEntity.class);
        poweredTop.setItem(0, new ItemStack(Items.DIRT, 4));
        helper.runAtTickTime(40, () -> {
            helper.assertBlockProperty(poweredPos, HopperBlock.ENABLED, false);
            helper.assertTrue(powered.isEmpty() && poweredTop.getItem(0).getCount() == 4, "Powered hopper did not pull");
            helper.assertTrue(top.getItem(0).getCount() == 8, "Full hopper did not pull on subsequent ticks");
            try {
                helper.assertTrue(hopperRecords(helper, firstRow, top.getBlockPos(), hopper.getBlockPos(),
                        powered.getBlockPos(), poweredTop.getBlockPos()).isEmpty(), "No false transfer records");
            } catch (IOException e) { throw new UncheckedIOException(e); }
            helper.succeed();
        });
    }

    @GameTest(maxTicks = 60)
    public void rejectedHopperPushRestoresItemsWithoutLogging(GameTestHelper helper) throws IOException {
        int firstRow = allRecords(helper).size();
        BlockPos hopperPos = new BlockPos(2, 1, 2);
        BlockPos targetPos = hopperPos.east();
        helper.setBlock(targetPos, Blocks.CHEST);
        helper.setBlock(hopperPos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.EAST));
        var hopper = helper.getBlockEntity(hopperPos, HopperBlockEntity.class);
        var target = helper.getBlockEntity(targetPos, RandomizableContainerBlockEntity.class);
        for (int slot = 0; slot < target.getContainerSize(); slot++) target.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        // This destination is not full, but its remaining space cannot accept dirt.
        target.setItem(0, new ItemStack(Items.COBBLESTONE, 63));
        hopper.setItem(0, new ItemStack(Items.DIRT, 1));
        helper.runAtTickTime(20, () -> {
            helper.assertTrue(hopper.getItem(0).getCount() == 1, "Failed push restores the last item");
            hopper.setItem(0, new ItemStack(Items.DIRT, 8));
        });
        helper.runAtTickTime(40, () -> {
            helper.assertTrue(hopper.getItem(0).getCount() == 8 && target.getItem(0).getCount() == 63,
                    "Rejected pushes preserve both inventories");
            try {
                helper.assertTrue(hopperRecords(helper, firstRow, hopper.getBlockPos(), target.getBlockPos()).isEmpty(),
                        "No records for rejected pushes");
            } catch (IOException e) { throw new UncheckedIOException(e); }
            helper.succeed();
        });
    }

    @GameTest
    public void hopperTransfersUsePhysicalDoubleChestHalvesAndItemComponents(GameTestHelper helper) throws IOException {
        int firstRow = allRecords(helper).size();
        BlockPos sourceLeftPos = new BlockPos(2, 2, 2);
        BlockPos sourceRightPos = sourceLeftPos.east();
        BlockPos hopperPos = sourceLeftPos.below();
        BlockPos targetLeftPos = hopperPos.east();
        BlockPos targetRightPos = targetLeftPos.east();
        var state = Blocks.CHEST.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        helper.setBlock(sourceLeftPos, state.setValue(ChestBlock.TYPE, ChestType.LEFT));
        helper.setBlock(sourceRightPos, state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        helper.setBlock(targetLeftPos, state.setValue(ChestBlock.TYPE, ChestType.LEFT));
        helper.setBlock(targetRightPos, state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        helper.setBlock(hopperPos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.EAST));
        var sourceLeft = helper.getBlockEntity(sourceLeftPos, RandomizableContainerBlockEntity.class);
        var sourceRight = helper.getBlockEntity(sourceRightPos, RandomizableContainerBlockEntity.class);
        var hopper = helper.getBlockEntity(hopperPos, HopperBlockEntity.class);
        var targetLeft = helper.getBlockEntity(targetLeftPos, RandomizableContainerBlockEntity.class);
        var targetRight = helper.getBlockEntity(targetRightPos, RandomizableContainerBlockEntity.class);
        for (var target : List.of(targetLeft, targetRight)) {
            for (int slot = 0; slot < target.getContainerSize(); slot++) target.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        }
        targetRight.setItem(26, ItemStack.EMPTY);
        ItemStack named = new ItemStack(Items.DIRT, 1);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("=Hopper, \"dirt\" 日本語"));
        sourceRight.setItem(0, named);
        helper.succeedWhen(() -> {
            helper.assertTrue(sourceRight.isEmpty() && hopper.isEmpty() && targetRight.getItem(26).is(Items.DIRT),
                    "Named dirt moved through both hops");
            try {
                var rows = hopperRecords(helper, firstRow, sourceLeft.getBlockPos(), sourceRight.getBlockPos(),
                        hopper.getBlockPos(), targetLeft.getBlockPos(), targetRight.getBlockPos());
                assertHopperPairs(helper, rows);
                helper.assertTrue(rows.size() == 4, "No duplicated rows for unaffected chest halves");
                helper.assertTrue(at(rows, sourceLeft.getBlockPos()).isEmpty() && at(rows, targetLeft.getBlockPos()).isEmpty(),
                        "Unchanged halves have no item rows");
                helper.assertTrue(count(at(rows, sourceRight.getBlockPos()), "HOPPER_REMOVE", "minecraft:dirt") == 1
                                && count(at(rows, targetRight.getBlockPos()), "HOPPER_ADD", "minecraft:dirt") == 1,
                        "Actual source and destination halves logged");
                helper.assertTrue(rows.stream().allMatch(r -> r.get("item_name").equals("'=Hopper, \"dirt\" 日本語")
                                && r.get("item_data").contains("minecraft:custom_name")),
                        "Item components and spreadsheet protection preserved on both sides");
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
    }

    static void placeOnFloor(GameTestHelper helper, ServerPlayer player, BlockPos pos, BlockItem item) {
        helper.setBlock(pos.below(), Blocks.STONE);
        BlockPos support = helper.absolutePos(pos.below());
        ItemStack stack = new ItemStack(item);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        var hit = new BlockHitResult(Vec3.atCenterOf(support), Direction.UP, support, false);
        var context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, stack, hit);
        helper.assertTrue(item.place(context).consumesAction(), "Block placed through player item use");
        helper.assertTrue(helper.getLevel().getBlockState(helper.absolutePos(pos)).is(item.getBlock()),
                "Actual block placed at the expected coordinates");
    }

    static List<Map<String, String>> at(List<Map<String, String>> rows, BlockPos pos) {
        return rows.stream().filter(r -> r.get("x").equals(Integer.toString(pos.getX()))
                && r.get("y").equals(Integer.toString(pos.getY()))
                && r.get("z").equals(Integer.toString(pos.getZ()))).toList();
    }

    private static List<Map<String, String>> hopperRecords(GameTestHelper helper, int firstRow, BlockPos... positions)
            throws IOException {
        var rows = allRecords(helper);
        return rows.subList(firstRow, rows.size()).stream()
                .filter(r -> r.get("action").equals("HOPPER_ADD") || r.get("action").equals("HOPPER_REMOVE"))
                .filter(r -> java.util.Arrays.stream(positions).anyMatch(pos -> !at(List.of(r), pos).isEmpty())).toList();
    }

    private static void assertHopperPairs(GameTestHelper helper, List<Map<String, String>> rows) {
        Map<String, List<Map<String, String>>> events = new LinkedHashMap<>();
        for (var row : rows) {
            helper.assertTrue(row.get("player").isEmpty() && row.get("player_uuid").isEmpty(), "Automation has no player");
            java.util.UUID.fromString(row.get("event_id"));
            java.time.OffsetDateTime.parse(row.get("timestamp"));
            events.computeIfAbsent(row.get("event_id"), ignored -> new ArrayList<>()).add(row);
        }
        for (var event : events.values()) {
            helper.assertTrue(event.size() == 2, "Exactly two rows share a transfer ID");
            var remove = event.get(0);
            var add = event.get(1);
            helper.assertTrue(remove.get("action").equals("HOPPER_REMOVE") && add.get("action").equals("HOPPER_ADD"),
                    "Source removal followed by destination addition");
            helper.assertTrue(remove.get("quantity").equals("1") && add.get("quantity").equals("1")
                            && remove.get("quantity_delta").equals("-1") && add.get("quantity_delta").equals("1"),
                    "Actual vanilla transfer quantity and balanced deltas");
            helper.assertTrue(remove.get("item_data").equals(add.get("item_data"))
                            && remove.get("timestamp").equals(add.get("timestamp"))
                            && remove.get("dimension").equals(add.get("dimension")), "Pair has the same item, time and dimension");
            for (String axis : List.of("x", "y", "z")) {
                helper.assertTrue(remove.get(axis).equals(add.get("related_" + axis))
                                && add.get(axis).equals(remove.get("related_" + axis)), "Both endpoints are linked");
            }
        }
    }

    static int count(List<Map<String, String>> rows, String action, String item) {
        return rows.stream().filter(r -> r.get("action").equals(action) && r.get("item_id").equals(item))
                .mapToInt(r -> Integer.parseInt(r.get("quantity"))).sum();
    }

    static List<Map<String, String>> records(GameTestHelper helper, ServerPlayer player) throws IOException {
        var result = allRecords(helper).stream().filter(row -> row.get("player_uuid").equals(player.getUUID().toString())).toList();
        for (var row : result) {
            helper.assertTrue(row.get("player").equals(player.getGameProfile().name()), "Actual player name");
            helper.assertTrue(row.get("dimension").equals(helper.getLevel().dimension().identifier().toString()), "Dimension ID");
            java.time.OffsetDateTime.parse(row.get("timestamp"));
        }
        return result;
    }

    static List<Map<String, String>> allRecords(GameTestHelper helper) throws IOException {
        var path = helper.getLevel().getServer().getWorldPath(LevelResource.ROOT).resolve("ChestLog/chestlog.csv");
        var csv = CsvTests.parse(path);
        List<Map<String, String>> result = new ArrayList<>();
        for (int i = 1; i < csv.size(); i++) {
            helper.assertTrue(csv.get(i).size() == CsvFile.COLUMN_COUNT, "CSV schema intact");
            Map<String, String> row = new LinkedHashMap<>();
            for (int c = 0; c < csv.get(0).size(); c++) row.put(csv.get(0).get(c), csv.get(i).get(c));
            result.add(row);
        }
        return result;
    }
}
