package com.chestlogger.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList;
import io.papermc.paper.threadedregions.scheduler.FoliaEntityScheduler;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FoliaSchedulerTest {
    @Test void privateInventoryFollowsPlayerAcrossRegionsThenRetires(@TempDir Path dir) throws Exception {
        var craft = new CraftEntity();
        var scheduler = new FoliaEntityScheduler(craft);
        var firstRegion = new EntitySchedulerTickList();
        var nextRegion = new EntitySchedulerTickList();
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        var player = mock(Player.class);
        var inventory = mock(Inventory.class);
        var item = mock(ItemStack.class);
        var owner = UUID.randomUUID();
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getServer()).thenReturn(server);
        when(server.isOwnedByCurrentRegion(player)).thenAnswer(call -> TickThread.isTickThreadFor(craft.getHandleRaw()));
        when(player.getScheduler()).thenReturn(scheduler);
        when(player.isOnline()).thenReturn(true);
        when(player.isValid()).thenReturn(true);
        when(player.getEnderChest()).thenAnswer(call -> {
            TickThread.ensureTickThread(craft.getHandleRaw(), "Off-region ender chest access");
            return inventory;
        });
        when(item.getType()).thenReturn(Material.DIAMOND);
        when(item.getAmount()).thenReturn(4);
        when(inventory.getContents()).thenReturn(new ItemStack[]{item}, new ItemStack[0]);
        var storage = new Storage(new AuditLog.Site("minecraft:overworld", "minecraft:ender_chest",
                5, 60, -4, null, owner), new Location(null, 5, 60, -4), player);
        var platform = Platform.detect(plugin);
        var file = dir.resolve("chestlog.csv");
        try (var log = new AuditLog(file, Logger.getAnonymousLogger());
             var first = Executors.newSingleThreadExecutor(); var next = Executors.newSingleThreadExecutor()) {
            var changes = new Changes(platform, log);
            var action = new Changes.Action(new AuditLog.Actor("Alex", owner), null, item, null);
            first.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(firstRegion);
                changes.observe(List.of(storage), action);
            }).get();
            assertEquals(1, firstRegion.getAllSchedulers().length);
            assertThrows(IllegalStateException.class, craft.taskScheduler::executeTick);
            next.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(nextRegion);
                for (var task : nextRegion.getAllSchedulers()) task.executeTick();
            }).get();
            assertEquals(0, firstRegion.getAllSchedulers().length);
            assertTrue(Files.readString(file).contains(",REMOVE,minecraft:diamond,diamond,4,-4,"));
            assertTrue(Files.readString(file).endsWith("," + owner + "\r\n"));
            AtomicInteger retired = new AtomicInteger();
            next.submit(() -> {
                changes.observe(List.of(storage), action);
                platform.next(storage.location(), player, () -> fail("retired"), retired::incrementAndGet);
                craft.getHandleRaw().owner = null;
                craft.taskScheduler.retire();
            }).get();
            assertEquals(1, retired.get());
            assertEquals(0, nextRegion.getAllSchedulers().length);
            platform.next(storage.location(), player, () -> fail("already retired"), retired::incrementAndGet);
            assertEquals(2, retired.get());
            verify(player, times(3)).getEnderChest();
        }
    }
}
