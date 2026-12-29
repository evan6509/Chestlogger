package com.chestlogger.plugin;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.entity.minecart.HopperMinecart;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegionTest {
    @Test void hopperSettlementUsesOnlyOwnedSnapshotsAndRetirementDropsDependencies(@TempDir Path dir) throws Exception {
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        var platform = Platform.detect(plugin);
        var path = dir.resolve("chestlog.csv");
        try (var log = new AuditLog(path, Logger.getAnonymousLogger());
             var first = Executors.newSingleThreadExecutor(); var second = Executors.newSingleThreadExecutor()) {
            var changes = new Changes(platform, log);
            class Cart {
                final HopperMinecart entity = mock(HopperMinecart.class);
                final Inventory inventory = mock(Inventory.class);
                final EntityScheduler scheduler = mock(EntityScheduler.class);
                final Storage storage = new Storage(new AuditLog.Site("world", "minecraft:hopper_minecart",
                        1, 2, 3, UUID.randomUUID(), null), new Location(null, 1, 2, 3), entity);
                volatile Thread owner = Thread.currentThread();
                Runnable task;
                Runnable retire;

                Cart() {
                    when(server.isOwnedByCurrentRegion(entity)).thenAnswer(call -> owner == Thread.currentThread());
                    when(entity.isValid()).thenReturn(true);
                    when(entity.getInventory()).thenAnswer(call -> {
                        assertSame(owner, Thread.currentThread());
                        return inventory;
                    });
                    when(entity.getScheduler()).thenReturn(scheduler);
                    when(scheduler.execute(eq(plugin), any(), any(), eq(1L))).thenAnswer(call -> {
                        task = call.getArgument(1);
                        retire = call.getArgument(2);
                        return true;
                    });
                }
            }
            var source = new Cart();
            var target = new Cart();
            var full = AuditTest.diamonds(64);
            var remaining = AuditTest.diamonds(31);
            var one = AuditTest.diamonds(1);
            when(source.inventory.getContents()).thenReturn(new ItemStack[]{full}, new ItemStack[]{remaining});
            when(target.inventory.getContents()).thenReturn(new ItemStack[0], new ItemStack[]{one});
            var actor = new AuditLog.Actor("Alex", UUID.randomUUID());
            var from = List.of(source.storage);
            var to = List.of(target.storage);
            changes.observe(from, new Changes.Action(actor, null, full, null));
            changes.transfer(from, to, one);
            first.submit(() -> {
                source.owner = Thread.currentThread();
                source.task.run();
            }).get();
            second.submit(() -> {
                target.owner = Thread.currentThread();
                target.task.run();
            }).get();
            var rows = AuditTest.parse(path);
            assertEquals(4, rows.size());
            assertEquals("REMOVE", rows.getLast().get(12));
            assertEquals("-32", rows.getLast().get(16));

            source.owner = target.owner = Thread.currentThread();
            when(source.inventory.getContents()).thenReturn(new ItemStack[]{full}, new ItemStack[]{remaining});
            changes.observe(from, new Changes.Action(actor, null, full, null));
            changes.transfer(from, to, one);
            source.task.run();
            source.owner = target.owner = null;
            clearInvocations(source.entity, target.entity, server);
            second.submit(target.retire).get();
            second.submit(target.task).get(); // stale callback cannot reacquire the retired observation
            verifyNoInteractions(source.entity, target.entity, server);
            assertEquals(rows, AuditTest.parse(path));
        }
    }

    @Test void simultaneousRegionsUseOwnedChunksAndSkipLostOwnership(@TempDir Path dir) throws Exception {
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        var world = mock(World.class);
        var scheduler = mock(RegionScheduler.class);
        var owners = new ConcurrentHashMap<Integer, Thread>();
        var callbacks = new ConcurrentHashMap<Integer, Consumer<ScheduledTask>>();
        when(plugin.getServer()).thenReturn(server);
        when(server.getRegionScheduler()).thenReturn(scheduler);
        when(server.isOwnedByCurrentRegion(any(Location.class))).thenAnswer(call -> {
            Location at = call.getArgument(0);
            return owners.get(at.getBlockX() >> 4) == Thread.currentThread();
        });
        when(world.getKey()).thenReturn(NamespacedKey.minecraft("world"));
        when(world.isChunkLoaded(anyInt(), eq(-1))).thenReturn(true);
        when(scheduler.run(eq(plugin), eq(world), anyInt(), eq(-1), any())).thenAnswer(call -> {
            callbacks.put(call.getArgument(2), call.getArgument(4));
            return mock(ScheduledTask.class);
        });

        var platform = Platform.detect(plugin);
        var path = dir.resolve("chestlog.csv");
        try (var log = new AuditLog(path, Logger.getAnonymousLogger());
             var workers = Executors.newFixedThreadPool(3)) {
            var changes = new Changes(platform, log);
            var barrier = new CyclicBarrier(3);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int chunk : List.of(-17, 4, 32)) {
                var location = new Location(world, chunk * 16 + 15, 4, -1);
                var block = mock(Block.class);
                var state = mock(Container.class);
                var inventory = mock(Inventory.class);
                when(world.getBlockAt(location)).thenReturn(block);
                when(world.getBlockAt(location.getBlockX(), 4, -1)).thenReturn(block);
                when(block.getState()).thenReturn(state);
                when(state.getType()).thenReturn(Material.BARREL);
                when(state.getInventory()).thenReturn(inventory);
                var stack = AuditTest.diamonds(11);
                when(inventory.getContents()).thenAnswer(call -> {
                    assertSame(Thread.currentThread(), owners.get(chunk));
                    return new ItemStack[]{stack};
                }).thenAnswer(call -> {
                    assertSame(Thread.currentThread(), owners.get(chunk));
                    return new ItemStack[0];
                });
                var storage = new Storage(AuditLog.Site.at(location, "minecraft:barrel", null, null), location, null);
                futures.add(workers.submit(() -> {
                    owners.put(chunk, Thread.currentThread());
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    changes.observe(List.of(storage), new Changes.Action(null, null, null, null));
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    if (chunk == 32) owners.remove(chunk);
                    callbacks.get(chunk).accept(mock(ScheduledTask.class));
                    verify(inventory, times(chunk == 32 ? 1 : 2)).getContents();
                    return null;
                }));
            }
            for (var future : futures) future.get();
            assertEquals(3, Files.readAllLines(path).size());
            assertEquals(2, Files.readString(path).split("STORAGE_REMOVE", -1).length - 1);
            verify(server, never()).getScheduler();
        }
    }
}
