package com.chestlogger.plugin;

import com.chestlogger.plugin.AuditLog.Actor;
import com.chestlogger.plugin.AuditLog.Batch;
import com.chestlogger.plugin.AuditLog.Site;
import com.chestlogger.plugin.Changes.Action;
import org.bukkit.ExplosionResult;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.DoubleChestInventory;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.bukkit.event.EventPriority.MONITOR;

final class AuditListener implements Listener, AutoCloseable {
    private final AuditLog log;
    private final Platform platform;
    private final Changes changes;
    private final Map<UUID, List<Storage>> menus = new ConcurrentHashMap<>();

    AuditListener(Platform platform, AuditLog log) {
        this.platform = platform;
        this.log = log;
        changes = new Changes(platform, log);
    }

    private Actor actor(Entity entity) {
        return entity instanceof Player player && platform.owns(player) ? Actor.of(player) : null;
    }

    private void access(List<Storage> targets, Actor actor, String action) {
        var batch = new Batch();
        for (var target : targets) batch.row(target.site(), actor, action, null, 0, null);
        log.write(batch);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        var actor = actor(event.getPlayer());
        if (actor == null) return;
        var targets = Storage.resolve(platform, event.getInventory());
        if (!targets.isEmpty()) {
            menus.put(actor.id(), targets);
            access(targets, actor, "OPEN");
        }
    }

    @EventHandler(priority = MONITOR)
    public void closeMenu(InventoryCloseEvent event) {
        var actor = actor(event.getPlayer());
        if (actor == null) return;
        // Never resolve the old menu's block holder from a new region after a teleport.
        var targets = menus.remove(actor.id());
        if (targets != null) access(targets, actor, "CLOSE");
    }

    @EventHandler(priority = MONITOR)
    public void quit(PlayerQuitEvent event) {
        menus.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !platform.owns(player)) return;
        var targets = menus.get(player.getUniqueId());
        if (targets == null) return;
        var action = Action.click(event, player);
        if (action == null) return;
        int slot = event.getRawSlot();
        if (event.getInventory() instanceof DoubleChestInventory chest && slot >= 0 && slot < chest.getSize()
                && event.getAction() != InventoryAction.COLLECT_TO_CURSOR) {
            var side = slot < chest.getLeftSide().getSize() ? chest.getLeftSide() : chest.getRightSide();
            var selected = Storage.resolve(platform, side);
            for (var target : targets) {
                boolean direct = selected.stream().anyMatch(s -> s.site().equals(target.site()));
                changes.observe(List.of(target), direct ? action : new Action(null, null, null, null));
            }
        } else changes.observe(targets, action);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        var actor = actor(event.getWhoClicked());
        if (actor == null) return;
        var targets = menus.get(actor.id());
        if (targets != null && event.getRawSlots().stream().anyMatch(slot -> slot >= 0 && slot < event.getInventory().getSize())) {
            changes.observe(targets, Action.drag(actor, event, platform, targets));
        }
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void lectern(PlayerTakeLecternBookEvent event) {
        var target = Storage.block(platform, event.getLectern().getBlock());
        if (target != null) changes.observe(List.of(target), new Action(actor(event.getPlayer()), null, event.getBook(), null));
    }

    private static boolean hopper(List<Storage> targets) {
        if (targets.size() != 1) return false;
        String type = targets.getFirst().site().type();
        return type.equals("minecraft:hopper") || type.equals("minecraft:hopper_minecart");
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void move(InventoryMoveItemEvent event) {
        var sources = Storage.resolve(platform, event.getSource());
        var destinations = Storage.resolve(platform, event.getDestination());
        var initiator = event.getInitiator() == event.getSource() ? sources : destinations;
        if (hopper(initiator)) {
            // A double source does not expose the slot or physical half that supplied the item.
            if (event.getSource() instanceof DoubleChestInventory && sources.size() != 2) return;
            changes.transfer(sources, destinations, event.getItem());
        } else if (initiator.size() == 1 && initiator.getFirst().site().type().equals("minecraft:dropper")) {
            var automatic = new Action(null, null, null, null);
            changes.observe(sources, automatic);
            changes.observe(destinations, automatic);
        }
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void pickup(InventoryPickupItemEvent event) {
        var item = event.getItem();
        var destinations = Storage.resolve(platform, event.getInventory());
        if (!platform.owns(item) || !hopper(destinations)) return;
        var site = Site.at(item.getLocation(), "minecraft:item", item.getUniqueId(), null);
        changes.observe(destinations,
                new Action(null, site, null, item.getItemStack()));
    }

    private void automatic(Block block) {
        var target = Storage.block(platform, block);
        if (target != null) changes.observe(List.of(target), new Action(null, null, null, null));
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void cook(BlockCookEvent event) { automatic(event.getBlock()); }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void fuel(FurnaceBurnEvent event) { automatic(event.getBlock()); }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void brew(BrewEvent event) { automatic(event.getBlock()); }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void brewFuel(BrewingStandFuelEvent event) { automatic(event.getBlock()); }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void craft(CrafterCraftEvent event) { automatic(event.getBlock()); }

    private void lifecycle(Storage storage, Actor actor, String action, Storage above) {
        if (storage == null) return;
        boolean placed = action.equals("PLACE");
        var contents = storage.read(platform);
        changes.finish(storage, placed ? null : contents);
        var batch = new Batch();
        batch.row(storage.site(), actor, action, null, 0, null);
        if (contents != null) contents.forEach((item, count) ->
                batch.row(storage.site(), actor, action + "_CONTENTS", item, placed ? count : -count, null));
        if (above != null) batch.row(above.site(), actor, "HOPPER_PLACED_BELOW", null, 0, storage.site());
        log.write(batch);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (!event.canBuild()) return;
        var block = event.getBlockPlaced();
        var storage = Storage.block(platform, block);
        if (storage == null) return;
        var above = block.getType() == Material.HOPPER && block.getY() + 1 < block.getWorld().getMaxHeight()
                ? Storage.block(platform, block.getRelative(BlockFace.UP)) : null;
        lifecycle(storage, actor(event.getPlayer()), "PLACE", above);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        lifecycle(Storage.block(platform, event.getBlock()), actor(event.getPlayer()), "BREAK", null);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void burn(BlockBurnEvent event) {
        lifecycle(Storage.block(platform, event.getBlock()), null, "DESTROY", null);
    }

    private void explosion(ExplosionResult result, List<Block> blocks) {
        if (result != ExplosionResult.DESTROY && result != ExplosionResult.DESTROY_WITH_DECAY) return;
        for (Block block : blocks) lifecycle(Storage.block(platform, block), null, "EXPLOSION", null);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void blockExplosion(BlockExplodeEvent event) {
        explosion(event.getExplosionResult(), event.blockList());
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void entityExplosion(EntityExplodeEvent event) {
        explosion(event.getExplosionResult(), event.blockList());
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void entityPlace(EntityPlaceEvent event) {
        lifecycle(Storage.entity(platform, event.getEntity()), actor(event.getPlayer()), "PLACE", null);
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    public void vehicleDestroy(VehicleDestroyEvent event) {
        lifecycle(Storage.entity(platform, event.getVehicle()), actor(event.getAttacker()), "DESTROY", null);
    }

    @Override
    public void close() {
        log.close();
        changes.clear();
        menus.clear();
    }
}
