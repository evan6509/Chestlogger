package com.chestlogger.plugin;

import com.chestlogger.plugin.AuditLog.Item;
import com.chestlogger.plugin.AuditLog.Site;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.EnderChest;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.loot.Lootable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A physical storage address. Re-resolve live contents only on its owning thread. */
record Storage(Site site, Location location, Entity entity) {
    static Storage block(Platform platform, Block block) {
        Location at = block.getLocation();
        if (!platform.owns(at)) return null;
        return block(block.getState(), at);
    }

    private static Storage block(BlockState state, Location at) {
        if (!(state instanceof BlockInventoryHolder || state instanceof EnderChest)) return null;
        return new Storage(Site.at(at, state.getType().getKey().toString(), null, null), at, null);
    }

    static Storage entity(Platform platform, Entity entity) {
        if (!(entity instanceof InventoryHolder) || entity instanceof HumanEntity || !platform.owns(entity)) return null;
        var at = entity.getLocation();
        return new Storage(Site.at(at, entity.getType().getKey().toString(), entity.getUniqueId(), null), at, entity);
    }

    static List<Storage> resolve(Platform platform, Inventory inventory) {
        if (inventory instanceof DoubleChestInventory chest) {
            List<Storage> halves = new ArrayList<>(2);
            halves.addAll(resolve(platform, chest.getLeftSide()));
            halves.addAll(resolve(platform, chest.getRightSide()));
            return halves;
        }
        // CraftInventory.getHolder() can take a block snapshot, so check the location first.
        var at = inventory.getLocation();
        if (at != null && !platform.owns(at)) return List.of();
        var holder = inventory.getHolder();
        Storage storage = null;
        if (holder instanceof BlockState state && at != null) {
            storage = block(state, at);
        } else if (holder instanceof Player player && platform.owns(player)
                && java.util.Objects.equals(inventory, player.getEnderChest())) {
            if (at == null) at = player.getLocation();
            storage = new Storage(Site.at(at, "minecraft:ender_chest", null, player.getUniqueId()), at, player);
        } else if (holder instanceof Entity entity) {
            storage = entity(platform, entity);
        }
        return storage == null ? List.of() : List.of(storage);
    }

    // null means unavailable. Treating that as an empty inventory would log a false removal.
    Map<Item, Integer> read(Platform platform) {
        InventoryHolder holder;
        if (entity != null) {
            if (!platform.owns(entity) || !entity.isValid()) return null;
            if (entity instanceof Player player) {
                if (!player.isOnline()) return null;
                return Item.totals(player.getEnderChest());
            }
            holder = (InventoryHolder) entity;
        } else {
            if (!platform.owns(location) || !location.getWorld().isChunkLoaded(
                    location.getBlockX() >> 4, location.getBlockZ() >> 4)) return null;
            var state = location.getBlock().getState();
            if (!(state instanceof BlockInventoryHolder inventory)
                    || !site.type().equals(state.getType().getKey().toString())) return null;
            holder = inventory;
        }
        if (holder instanceof Lootable lootable && lootable.getLootTable() != null) return null;
        return Item.totals(holder instanceof Chest chest ? chest.getBlockInventory() : holder.getInventory());
    }
}
