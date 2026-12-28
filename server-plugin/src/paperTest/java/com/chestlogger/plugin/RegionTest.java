package com.chestlogger.plugin;

import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegionTest {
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
