package com.chestlogger.plugin;

import com.chestlogger.csv.CsvFile;
import com.chestlogger.plugin.AuditLog.*;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditTest {
    @TempDir Path dir;
    Path file;
    AuditLog log;
    AuditListener listener;
    final List<Runnable> tasks = new ArrayList<>();
    final World world = mock(World.class);
    final Player player = mock(Player.class);
    final Plugin plugin = mock(Plugin.class);
    final Server server = mock(Server.class);

    @BeforeEach
    void setup() throws IOException {
        when(world.getKey()).thenReturn(NamespacedKey.minecraft("overworld"));
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn("Alex");
        when(plugin.getServer()).thenReturn(server);
        var scheduler = mock(BukkitScheduler.class);
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            tasks.add(call.getArgument(1));
            return null;
        });
        file = dir.resolve("ChestLog/chestlog.csv");
        log = new AuditLog(file, Logger.getAnonymousLogger());
        listener = new AuditListener(new Platform(plugin), log);
    }

    @AfterEach void stop() { if (listener != null) listener.close(); }

    void tick() {
        List.copyOf(tasks).forEach(Runnable::run);
        tasks.clear();
    }

    class Box {
        final Block block = mock(Block.class);
        final Inventory inventory = mock(Inventory.class);
        final Container holder;

        Box(int x, Material type, ItemStack... contents) {
            var at = new Location(world, x, 60, -37);
            when(world.getBlockAt(x, 60, -37)).thenReturn(block);
            when(world.getBlockAt(at)).thenReturn(block);
            when(block.getLocation()).thenReturn(at);
            when(block.getType()).thenReturn(type);
            if (type == Material.CHEST) {
                var chest = mock(Chest.class);
                when(chest.getBlockInventory()).thenReturn(inventory);
                holder = chest;
            } else {
                holder = mock(Container.class);
                when(holder.getInventory()).thenReturn(inventory);
            }
            when(holder.getType()).thenReturn(type);
            when(block.getState()).thenReturn(holder);
            when(inventory.getHolder()).thenReturn(holder);
            when(inventory.getLocation()).thenReturn(at);
            when(inventory.getSize()).thenReturn(27);
            set(contents);
        }

        void set(ItemStack... items) { when(inventory.getContents()).thenReturn(items); }
    }

    static ItemStack diamonds(int count) {
        var stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(Material.DIAMOND);
        when(stack.getAmount()).thenReturn(count);
        return stack;
    }

    void open(Inventory inventory) {
        var event = mock(InventoryOpenEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.getInventory()).thenReturn(inventory);
        listener.open(event);
    }

    void click(Inventory inventory, ItemStack stack) {
        var event = mock(InventoryClickEvent.class);
        when(event.getWhoClicked()).thenReturn(player);
        when(event.getInventory()).thenReturn(inventory);
        when(event.getCurrentItem()).thenReturn(stack);
        when(event.getAction()).thenReturn(InventoryAction.PICKUP_ALL);
        listener.click(event);
    }

    void offer(Inventory source, Inventory destination, int amount) {
        var move = mock(InventoryMoveItemEvent.class);
        when(move.getSource()).thenReturn(source);
        when(move.getDestination()).thenReturn(destination);
        when(move.getInitiator()).thenReturn(destination instanceof DoubleChestInventory ? source : destination);
        var offered = diamonds(amount);
        when(move.getItem()).thenReturn(offered);
        listener.move(move);
    }

    DoubleChestInventory pair(Box left, Box right) {
        var pair = mock(DoubleChestInventory.class);
        when(pair.getLeftSide()).thenReturn(left.inventory);
        when(pair.getRightSide()).thenReturn(right.inventory);
        when(pair.getSize()).thenReturn(54);
        return pair;
    }

    @Test void packagedDescriptorAndIsolation() throws Exception {
        var resource = ChestLogger.class.getResource("/plugin.yml");
        assertEquals("jar", resource.getProtocol());
        try (var in = resource.openStream()) {
            var description = new PluginDescriptionFile(in);
            assertEquals(ChestLogger.class, Class.forName(description.getMain()));
            assertEquals(System.getProperty("pluginVersion"), description.getVersion());
            assertEquals("26.2", description.getAPIVersion());
            assertTrue(description.getCommands().containsKey("chestlogger"));
        }
        assertTrue(Files.isRegularFile(Path.of(ChestLogger.class.getProtectionDomain().getCodeSource().getLocation().toURI())));
        assertEquals(1, Collections.list(getClass().getClassLoader().getResources("org/bukkit/Server.class")).size());
        boolean spigot = System.getProperty("platform").startsWith("Spigot");
        assertEquals(spigot, Platform.detect(plugin).getClass() == Platform.class);
        if (spigot) assertThrows(ClassNotFoundException.class,
                () -> Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler"));
    }

    @Test void cancelledEventsAreSkippedByBukkitAndBuildDenialIsHonoured() throws Exception {
        for (var method : AuditListener.class.getDeclaredMethods()) {
            var handler = method.getAnnotation(EventHandler.class);
            if (handler == null) continue;
            assertEquals(EventPriority.MONITOR, handler.priority());
            if (Cancellable.class.isAssignableFrom(method.getParameterTypes()[0])) assertTrue(handler.ignoreCancelled());
        }
        var place = mock(BlockPlaceEvent.class);
        listener.place(place);
        verify(place, never()).getBlockPlaced();
        assertTrue(rows().isEmpty());
    }

    @Test void accessClicksDragAndUnrelatedAutomaticChange() throws Exception {
        var box = new Box(-8, Material.CHEST, diamonds(4), diamonds(7));
        open(box.inventory);
        click(box.inventory, diamonds(7));
        box.set(diamonds(5), diamonds(6));
        tick(); // rearrangement
        click(box.inventory, diamonds(6));
        box.set(diamonds(8));
        var drag = mock(InventoryDragEvent.class);
        when(drag.getWhoClicked()).thenReturn(player);
        when(drag.getInventory()).thenReturn(box.inventory);
        when(drag.getRawSlots()).thenReturn(Set.of(1, 2));
        var cursor = diamonds(4);
        when(drag.getOldCursor()).thenReturn(cursor);
        var deposited = diamonds(2);
        when(drag.getNewItems()).thenReturn(Map.of(1, deposited, 2, deposited));
        listener.drag(drag); // delimit previous click before the scheduled tick
        var named = diamonds(1);
        var meta = mock(ItemMeta.class);
        when(named.hasItemMeta()).thenReturn(true);
        when(named.getItemMeta()).thenReturn(meta);
        when(meta.hasDisplayName()).thenReturn(true);
        when(meta.getDisplayName()).thenReturn(" =SUM(1,2)\"\r\n日本語");
        when(meta.getAsComponentString()).thenReturn("[minecraft:custom_name=...]");
        box.set(diamonds(12), named);
        tick();
        var close = mock(InventoryCloseEvent.class);
        when(close.getPlayer()).thenReturn(player);
        listener.closeMenu(close);
        var rows = rows();
        assertEquals(List.of("OPEN", "REMOVE", "ADD", "STORAGE_ADD", "CLOSE"), actions(rows));
        assertEquals(List.of("3", "-3"), rows.get(1).subList(15, 17));
        assertEquals("4", rows.get(2).get(16));
        assertEquals("Alex", rows.get(2).get(10));
        assertEquals("", rows.get(3).get(10));
        assertEquals("' =SUM(1,2)\"\r\n日本語", rows.get(3).get(14));
        assertEquals("-8", rows.getFirst().get(7));
        assertTrue(rows.get(3).get(17).contains("\"count\":1"));
        assertTrue(rows.get(3).get(17).contains("custom_name"));
    }

    @Test void outgoingOffersOnlyAccountForConfirmedQuantities() throws Exception {
        for (int accepted : List.of(0, 1, 2)) {
            int start = rows().size();
            var source = new Box(10, Material.CHEST, diamonds(20));
            var destination = new Box(11, Material.HOPPER);
            open(source.inventory);
            click(source.inventory, diamonds(20));
            source.set(diamonds(10));
            var move = mock(InventoryMoveItemEvent.class);
            when(move.getSource()).thenReturn(source.inventory);
            when(move.getDestination()).thenReturn(destination.inventory);
            when(move.getInitiator()).thenReturn(destination.inventory);
            var offer = diamonds(2);
            when(move.getItem()).thenReturn(offer);
            listener.move(move);
            destination.set(diamonds(accepted));
            listener.move(move);
            destination.set(diamonds(accepted + 1));
            source.set(diamonds(9 - accepted));
            if (accepted == 1) Collections.reverse(tasks);
            tick();
            var rows = rows().stream().skip(start).toList();
            assertEquals(accepted + 1, rows.stream().filter(r -> r.get(12).equals("HOPPER_ADD"))
                    .mapToInt(r -> Integer.parseInt(r.get(16))).sum());
            var withdrawals = rows.stream().filter(r -> r.get(12).equals("REMOVE")).toList();
            assertEquals(1, withdrawals.size());
            assertTrue(withdrawals.stream().allMatch(r -> r.get(10).equals("Alex") && r.get(16).equals("-10")));
            assertFalse(actions(rows).contains("STORAGE_REMOVE"));
        }
    }

    @Test void doubleSourceKeepsUnpairedLossAndKnownWithdrawal() throws Exception {
        var left = new Box(7, Material.CHEST, diamonds(20));
        var right = new Box(8, Material.CHEST);
        var source = pair(left, right);
        var target = new Box(9, Material.HOPPER);
        open(source);
        click(source, diamonds(20));
        var move = mock(InventoryMoveItemEvent.class);
        when(move.getSource()).thenReturn(source);
        when(move.getInitiator()).thenReturn(target.inventory);
        when(move.getDestination()).thenReturn(target.inventory);
        var offer = diamonds(1);
        when(move.getItem()).thenReturn(offer);
        listener.move(move);
        left.set(diamonds(9));
        target.set(offer);
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "OPEN", "STORAGE_ADD", "REMOVE", "STORAGE_REMOVE"), actions(rows));
        assertEquals("-10", rows.get(3).get(16));
        assertEquals("-1", rows.get(4).get(16));
        assertEquals("", rows.get(4).get(10));
    }

    @Test void directSlotsAndMixedDragsUsePhysicalBudgetsInEitherOrder() throws Exception {
        var left = new Box(7, Material.CHEST);
        var right = new Box(8, Material.CHEST);
        var pair = pair(left, right);
        open(pair);
        for (boolean reverse : List.of(true, false)) {
            left.set(diamonds(6));
            right.set(diamonds(6));
            var event = mock(InventoryClickEvent.class);
            when(event.getInventory()).thenReturn(pair);
            when(event.getRawSlot()).thenReturn(27);
            when(event.getWhoClicked()).thenReturn(player);
            var two = diamonds(2);
            when(event.getCurrentItem()).thenReturn(two);
            when(event.getAction()).thenReturn(InventoryAction.PICKUP_ALL);
            listener.click(event);
            left.set(diamonds(4));
            right.set(diamonds(4));
            if (reverse) Collections.reverse(tasks);
            tick();
            var drag = mock(InventoryDragEvent.class);
            when(drag.getInventory()).thenReturn(pair);
            when(drag.getWhoClicked()).thenReturn(player);
            when(drag.getRawSlots()).thenReturn(Set.of(0, 27, 54));
            var cursor = diamonds(5);
            var three = diamonds(3);
            when(drag.getOldCursor()).thenReturn(cursor);
            when(pair.getItem(27)).thenReturn(two);
            when(drag.getNewItems()).thenReturn(Map.of(0, two, 27, three, 54, two));
            listener.drag(drag);
            left.set(diamonds(8));
            right.set(diamonds(7));
            if (reverse) Collections.reverse(tasks);
            tick();
        }
        var rows = rows();
        assertEquals(List.of("8", "8"), rows.stream().filter(r -> r.get(12).equals("REMOVE")).map(r -> r.get(7)).toList());
        assertEquals(List.of("7", "7"), rows.stream().filter(r -> r.get(12).equals("STORAGE_REMOVE")).map(r -> r.get(7)).toList());
        assertEquals(List.of("7:2", "7:2", "8:1", "8:1"), rows.stream().filter(r -> r.get(12).equals("ADD"))
                .map(r -> r.get(7) + ":" + r.get(16)).sorted().toList());
    }

    @Test void unavailableDestinationKeepsOnlyOfferedLossUnattributed() throws Exception {
        var box = new Box(7, Material.CHEST, diamonds(20));
        var changes = new Changes(new Platform(plugin), log);
        var source = Storage.resolve(new Platform(plugin), box.inventory);
        changes.observe(source, new Changes.Action(Actor.of(player), null, diamonds(20), null));
        changes.transfer(source, List.of(), diamonds(1));
        box.set(diamonds(9));
        tick();
        var rows = rows();
        assertEquals(List.of("REMOVE", "STORAGE_REMOVE"), actions(rows));
        assertEquals("-10", rows.getFirst().get(16));
        assertEquals("-1", rows.getLast().get(16));
        assertEquals("", rows.getLast().get(10));
    }

    @Test void oldRetirementCannotDiscardReplacementOwner() throws Exception {
        var retired = new ArrayList<Runnable>();
        var platform = new Platform(plugin) {
            @Override void next(Location at, org.bukkit.entity.Entity entity, Runnable task, Runnable discard) {
                tasks.add(task);
                retired.add(discard);
            }
        };
        var changes = new Changes(platform, log);
        var inventory = mock(Inventory.class);
        var site = new Site("minecraft:overworld", "minecraft:ender_chest", 1, 60, 2, null, player.getUniqueId());
        var at = new Location(world, 1, 60, 2);
        var stack = diamonds(5);
        when(inventory.getContents()).thenReturn(new ItemStack[]{stack});
        for (var owner : List.of(player, mock(Player.class))) {
            when(owner.getEnderChest()).thenReturn(inventory);
            when(owner.isValid()).thenReturn(true);
            when(owner.isOnline()).thenReturn(true);
            var storage = new Storage(site, at, owner);
            changes.observe(List.of(storage), new Changes.Action(Actor.of(player), null, stack, null));
        }
        assertEquals(2, tasks.size());
        retired.getFirst().run();
        when(inventory.getContents()).thenReturn(new ItemStack[0]);
        tick();
        assertEquals(List.of("REMOVE"), actions(rows()));
        assertEquals("-5", rows().getFirst().get(16));
    }

    @Test void burstUsesOneWakeupAndKeepsEachDelta() throws Exception {
        var box = new Box(7, Material.CHEST, diamonds(64));
        open(box.inventory);
        for (int count = 64; count > 0; count--) {
            click(box.inventory, diamonds(count));
            box.set(diamonds(count - 1));
        }
        assertEquals(1, tasks.size());
        tick();
        assertEquals(64, rows().stream().filter(r -> r.get(12).equals("REMOVE") && r.get(16).equals("-1")).count());
    }

    @Test void hopperCountsOnlyConfirmedIncreasesAndLinksEndpoints() throws Exception {
        var source = new Box(-1, Material.HOPPER, diamonds(1));
        var target = new Box(0, Material.CHEST, diamonds(60));
        var move = mock(InventoryMoveItemEvent.class);
        when(move.getInitiator()).thenReturn(source.inventory);
        when(move.getSource()).thenReturn(source.inventory);
        when(move.getDestination()).thenReturn(target.inventory);
        var offered = diamonds(4);
        when(move.getItem()).thenReturn(offered);
        listener.move(move);
        tick();
        assertTrue(rows().isEmpty());
        listener.move(move);
        target.set(diamonds(62));
        listener.move(move);
        target.set(diamonds(64));
        tick();
        var rows = rows();
        assertEquals(List.of("HOPPER_REMOVE", "HOPPER_ADD", "HOPPER_REMOVE", "HOPPER_ADD"), actions(rows));
        for (int i : List.of(0, 2)) {
            assertEquals(rows.get(i).get(0), rows.get(i + 1).get(0));
            assertEquals("-2", rows.get(i).get(16));
            assertEquals("2", rows.get(i + 1).get(16));
            assertEquals("0", rows.get(i).get(18));
            assertEquals("-1", rows.get(i + 1).get(18));
            assertEquals("", rows.get(i).get(10));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1})
    void oneItemOfferPreservesTheEntireEarlierWithdrawal(int accepted) throws Exception {
        var source = new Box(1, Material.CHEST, diamonds(64));
        var hopper = new Box(2, Material.HOPPER, diamonds(63));
        open(source.inventory);
        click(source.inventory, diamonds(64));
        source.set(diamonds(1)); // temporary event-time stack size
        offer(source.inventory, hopper.inventory, 1);
        source.set(diamonds(32 - accepted));
        hopper.set(diamonds(63 + accepted));
        tick();
        var rows = rows();
        assertEquals(accepted == 0 ? List.of("OPEN", "REMOVE")
                : List.of("OPEN", "HOPPER_REMOVE", "HOPPER_ADD", "REMOVE"), actions(rows));
        assertEquals("Alex", rows.getLast().get(10));
        assertEquals("-32", rows.getLast().get(16));
    }

    @Test void partialRepeatedOffersChargeOnlyTheAcceptedAmountsBeforeTheNextClick() throws Exception {
        var source = new Box(1, Material.CHEST, diamonds(64));
        var hopper = new Box(2, Material.HOPPER, diamonds(61));
        open(source.inventory);
        click(source.inventory, diamonds(64));
        offer(source.inventory, hopper.inventory, 4);
        hopper.set(diamonds(63));
        offer(source.inventory, hopper.inventory, 1);
        hopper.set(diamonds(64));
        offer(source.inventory, hopper.inventory, 1); // failed
        source.set(diamonds(29));
        click(source.inventory, diamonds(29)); // finish the source before the last destination
        source.set(diamonds(26));
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "HOPPER_REMOVE", "HOPPER_ADD", "HOPPER_REMOVE",
                "HOPPER_ADD", "REMOVE", "REMOVE"), actions(rows));
        assertEquals(List.of("-2", "2", "-1", "1", "-32", "-3"),
                rows.stream().skip(1).map(row -> row.get(16)).toList());
        assertTrue(rows.subList(1, 5).stream().allMatch(row -> row.get(10).isEmpty()));
        assertTrue(rows.subList(5, 7).stream().allMatch(row -> row.get(10).equals("Alex")));
    }

    @Test void chainedHoppersReconcileThroughAnUnchangedMiddleInventory() throws Exception {
        var source = new Box(1, Material.CHEST, diamonds(64));
        var middle = new Box(2, Material.HOPPER);
        var last = new Box(3, Material.HOPPER);
        open(source.inventory);
        click(source.inventory, diamonds(64));
        offer(source.inventory, middle.inventory, 1);
        source.set(diamonds(31));
        offer(middle.inventory, last.inventory, 1);
        last.set(diamonds(1));
        tick();
        var rows = rows();
        assertEquals(6, rows.size());
        assertEquals(List.of("1", "2"), rows.stream().filter(row -> row.get(12).equals("HOPPER_REMOVE"))
                .map(row -> row.get(7)).sorted().toList());
        assertEquals(List.of("2", "3"), rows.stream().filter(row -> row.get(12).equals("HOPPER_ADD"))
                .map(row -> row.get(7)).sorted().toList());
        assertEquals(List.of("-32"), rows.stream().filter(row -> row.get(10).equals("Alex"))
                .skip(1).map(row -> row.get(16)).toList());
    }

    @Test void doubleSourceDoesNotGuessAHopperEndpointOrBlameThePlayerForTheOtherHalf() throws Exception {
        var left = new Box(1, Material.CHEST, diamonds(64));
        var right = new Box(2, Material.CHEST, diamonds(10));
        var pair = pair(left, right);
        var hopper = new Box(3, Material.HOPPER);
        open(pair);
        click(pair, diamonds(64));
        offer(pair, hopper.inventory, 1);
        left.set(diamonds(32));
        right.set(diamonds(9));
        hopper.set(diamonds(1));
        Collections.reverse(tasks);
        tick();
        var rows = rows();
        assertEquals(5, rows.size());
        assertEquals(List.of("1:Alex:REMOVE:-32", "2::STORAGE_REMOVE:-1", "3::STORAGE_ADD:1"),
                rows.stream().skip(2).map(row -> String.join(":", row.get(7), row.get(10), row.get(12), row.get(16)))
                        .sorted().toList());
    }

    @Test void sameHalfWithdrawalAndHopperLossStaySeparateAcrossDoubleSource() throws Exception {
        var left = new Box(1, Material.CHEST, diamonds(64));
        var right = new Box(2, Material.CHEST, diamonds(10));
        var pair = pair(left, right);
        var hopper = new Box(3, Material.HOPPER);
        open(pair);
        click(pair, diamonds(64));
        offer(pair, hopper.inventory, 4);
        left.set(diamonds(31));
        hopper.set(diamonds(1));
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "OPEN", "STORAGE_ADD", "REMOVE", "STORAGE_REMOVE"), actions(rows));
        assertEquals(List.of("1", "-32", "-1"), rows.stream().skip(2).map(row -> row.get(16)).toList());
        assertEquals("Alex", rows.get(3).get(10));
        assertEquals("", rows.get(4).get(10));
    }

    @Test void doubleDestinationSpendsOneSharedBudgetAndDoesNotInventAWithdrawal() throws Exception {
        var source = new Box(1, Material.HOPPER, diamonds(64));
        var left = new Box(2, Material.CHEST, diamonds(63));
        var right = new Box(3, Material.CHEST);
        var pair = pair(left, right);
        open(source.inventory);
        click(source.inventory, diamonds(64)); // no actual click result
        offer(source.inventory, pair, 3);
        source.set(diamonds(61));
        left.set(diamonds(64));
        right.set(diamonds(4)); // two beyond the offer
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "HOPPER_REMOVE", "HOPPER_ADD", "HOPPER_REMOVE",
                "HOPPER_ADD", "STORAGE_ADD"), actions(rows));
        assertEquals(List.of("-1", "1", "-2", "2", "2"), rows.stream().skip(1).map(row -> row.get(16)).toList());
        assertTrue(rows.stream().skip(1).allMatch(row -> row.get(10).isEmpty()));
    }

    @Test void automationKeepsOnlyTheUnpairedLossAndNeverClaimsAPlayer() throws Exception {
        var source = new Box(1, Material.FURNACE, diamonds(10));
        var hopper = new Box(2, Material.HOPPER);
        open(source.inventory);
        var burn = mock(FurnaceBurnEvent.class);
        when(burn.getBlock()).thenReturn(source.block);
        listener.fuel(burn);
        offer(source.inventory, hopper.inventory, 4);
        source.set(diamonds(7)); // one fuel and two transferred
        hopper.set(diamonds(2));
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "HOPPER_REMOVE", "HOPPER_ADD", "STORAGE_REMOVE"), actions(rows));
        assertEquals("-1", rows.getLast().get(16));
        assertTrue(rows.stream().skip(1).allMatch(row -> row.get(10).isEmpty()));
    }

    @Test void unreadableDestinationDoesNotTurnAutomationIntoAWithdrawal() throws Exception {
        var source = new Box(1, Material.CHEST, diamonds(64));
        var hopper = new Box(2, Material.HOPPER);
        open(source.inventory);
        click(source.inventory, diamonds(64));
        offer(source.inventory, hopper.inventory, 1);
        source.set(diamonds(63));
        when(hopper.holder.getType()).thenReturn(Material.BARREL);
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "STORAGE_REMOVE"), actions(rows));
        assertEquals("-1", rows.getLast().get(16));
        assertEquals("", rows.getLast().get(10));
    }

    @Test void placementMiningAndExplosionPreservePhysicalContents() throws Exception {
        var box = new Box(10, Material.CHEST, diamonds(13), diamonds(2));
        var place = mock(BlockPlaceEvent.class);
        when(place.getPlayer()).thenReturn(player);
        when(place.canBuild()).thenReturn(true);
        when(place.getBlockPlaced()).thenReturn(box.block);
        listener.place(place);
        var mine = mock(BlockBreakEvent.class);
        when(mine.getPlayer()).thenReturn(player);
        when(mine.getBlock()).thenReturn(box.block);
        listener.mine(mine);
        var boom = mock(BlockExplodeEvent.class);
        when(boom.blockList()).thenReturn(List.of(box.block));
        when(boom.getExplosionResult()).thenReturn(org.bukkit.ExplosionResult.KEEP, org.bukkit.ExplosionResult.DESTROY);
        listener.blockExplosion(boom);
        listener.blockExplosion(boom);
        var rows = rows();
        assertEquals(List.of("PLACE", "PLACE_CONTENTS", "BREAK", "BREAK_CONTENTS", "EXPLOSION", "EXPLOSION_CONTENTS"), actions(rows));
        assertEquals("15", rows.get(1).get(16));
        assertEquals("-15", rows.get(3).get(16));
        assertEquals(rows.get(2).get(0), rows.get(3).get(0));
        assertEquals("", rows.get(5).get(10));
        verify((Chest) box.holder, never()).getInventory();
    }

    @Test void cancelledBreakIsFilteredByRealRegisteredListener() throws Exception {
        var metadata = AuditListener.class.getMethod("mine", BlockBreakEvent.class).getAnnotation(EventHandler.class);
        var registered = new org.bukkit.plugin.RegisteredListener(listener,
                (target, event) -> ((AuditListener) target).mine((BlockBreakEvent) event),
                metadata.priority(), plugin, metadata.ignoreCancelled());
        var box = new Box(34, Material.CHEST, diamonds(1));
        var event = new BlockBreakEvent(box.block, player);
        event.setCancelled(true);
        registered.callEvent(event);
        assertTrue(rows().isEmpty());
        event.setCancelled(false);
        registered.callEvent(event);
        assertEquals(List.of("BREAK", "BREAK_CONTENTS"), actions(rows()));
    }

    @Test void splitChestUsesPhysicalHalvesAndOneTransferBudget() throws Exception {
        var source = new Box(6, Material.HOPPER, diamonds(3));
        var left = new Box(7, Material.CHEST, diamonds(63));
        var right = new Box(8, Material.CHEST);
        var pair = pair(left, right);
        open(pair);
        offer(source.inventory, pair, 3);
        left.set(diamonds(64));
        right.set(diamonds(4));
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "OPEN", "HOPPER_REMOVE", "HOPPER_ADD", "HOPPER_REMOVE",
                "HOPPER_ADD", "STORAGE_ADD"), actions(rows));
        assertEquals(rows.get(0).get(0), rows.get(1).get(0));
        assertEquals(rows.get(2).get(0), rows.get(5).get(0));
        assertEquals("7", rows.get(3).get(7));
        assertEquals("1", rows.get(3).get(16));
        assertEquals("8", rows.get(5).get(7));
        assertEquals("2", rows.get(5).get(16));
        assertEquals("2", rows.get(6).get(16));
        assertTrue(rows.subList(2, rows.size()).stream().allMatch(row -> row.get(10).isEmpty()));
    }

    @Test void burnWithViewerIsAutomaticAndUnloadedOrReplacedInventoriesAreSkipped() throws Exception {
        var furnace = new Box(33, Material.FURNACE, diamonds(3));
        open(furnace.inventory);
        var event = mock(FurnaceBurnEvent.class);
        when(event.getBlock()).thenReturn(furnace.block);
        listener.fuel(event);
        furnace.set(diamonds(2));
        tick();
        listener.fuel(event);
        furnace.set();
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(false);
        tick();
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        listener.fuel(event);
        when(furnace.holder.getType()).thenReturn(Material.BARREL);
        furnace.set(diamonds(55));
        tick();
        var rows = rows();
        assertEquals(List.of("OPEN", "STORAGE_REMOVE"), actions(rows));
        assertEquals("", rows.get(1).get(10));
        assertEquals("-1", rows.get(1).get(16));
    }

    @Test void concurrentBatchesRemainTogetherAndRestartValidatesFile() throws Exception {
        var item = new Item("minecraft:diamond", "💎", "[]");
        try (var threads = Executors.newFixedThreadPool(6)) {
            var writes = new ArrayList<java.util.concurrent.Future<?>>();
            for (int index = 0; index < 6; ++index) {
                var site = new Site("minecraft:overworld", "minecraft:barrel", index, 63, -2, null, null);
                writes.add(threads.submit(() -> {
                    for (int i = 1; i <= 80; ++i) {
                        var batch = new Batch();
                        batch.row(site, null, "BREAK", null, 0, null);
                        batch.row(site, null, "BREAK_CONTENTS", item, -i, null);
                        log.write(batch);
                    }
                }));
            }
            for (var future : writes) future.get();
        }
        listener.close();
        var original = Files.readString(file);
        assertTrue(original.startsWith("\uFEFF" + CsvFile.HEADER + "\r\n"));
        var rows = rows();
        assertEquals(960, rows.size());
        var ids = new HashSet<String>();
        for (int i = 0; i < rows.size(); i += 2) {
            assertTrue(ids.add(rows.get(i).get(0)));
            assertEquals(rows.get(i).get(0), rows.get(i + 1).get(0));
            assertEquals(rows.get(i).get(7), rows.get(i + 1).get(7));
        }
        try (var reopened = new AuditLog(file, Logger.getAnonymousLogger())) {
            var batch = new Batch();
            batch.row(new Site("world", "minecraft:chest", 1, 2, 3, null, null), null, "DESTROY", null, 0, null);
            reopened.write(batch);
        }
        assertEquals(961, rows().size());
        Files.writeString(file, original + "partial");
        assertThrows(IOException.class, () -> new AuditLog(file, Logger.getAnonymousLogger()));
        assertEquals(original + "partial", Files.readString(file));
    }

    private static List<String> actions(List<List<String>> rows) {
        return rows.stream().map(r -> r.get(12)).toList();
    }

    private List<List<String>> rows() throws IOException {
        var rows = parse(file);
        assertEquals(CsvFile.HEADER, String.join(",", rows.removeFirst()));
        assertTrue(rows.stream().allMatch(row -> row.size() == 24));
        return rows;
    }

    public static List<List<String>> parse(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else quoted = !quoted;
            } else if (c == ',' && !quoted) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' && !quoted) {
                row.add(cell.toString());
                rows.add(List.copyOf(row));
                row.clear();
                cell.setLength(0);
            } else if (c != '\r' || quoted) cell.append(c);
        }
        if (quoted || !row.isEmpty() || !cell.isEmpty()) throw new IOException("Unfinished CSV record");
        return rows;
    }
}
