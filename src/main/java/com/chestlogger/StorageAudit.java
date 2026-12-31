package com.chestlogger;

import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Audit only loaded inventories. Known operations acknowledge their changes to avoid duplicate totals. */
public final class StorageAudit {
    // Scan in load order for locality while retaining identity-based owner lookups.
    private static final Map<Object, Storage> stores = new Reference2ObjectLinkedOpenHashMap<>();
    private static final Map<Container, Storage> inventories = new IdentityHashMap<>();
    private static final Map<Storage, Map<InventorySnapshot.ItemKey, Integer>> last = new LinkedHashMap<>();
    private static final java.util.Set<Object> destroyedOwners = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static final Map<Object, java.util.List<Removal>> pendingRemovals = new IdentityHashMap<>();
    private static Scope active;
    private static int suspended;

    private static volatile Thread serverThread;

    public static boolean onServerThread() { return Thread.currentThread() == serverThread; }

    public static void initialize() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> serverThread = Thread.currentThread());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> serverThread = null);
        ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register((entity, level) -> {
            if (!ChestLoggerCsv.isLogging()) return;
            var storage = track(Storage.block(entity));
            // /clone and /setblock apply their inventory NBT after registration.
            // Already populated block entities loaded from disk retain their own baseline.
            if (active != null && active.command && storage != null && !active.before.containsKey(storage)) {
                var contents = storage.contents();
                active.before.put(storage, contents);
            }
        });
        ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register((entity, level) -> {
            unload(entity);
        });
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> {
            if (ChestLoggerCsv.isLogging()) chunk.getBlockEntities().values().forEach(entity -> acknowledge(Storage.block(entity)));
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (!ChestLoggerCsv.isLogging()) return;
            var storage = track(Storage.entity(entity));
            acknowledge(storage);
            if (entity instanceof ServerPlayer player) acknowledge(track(Storage.ender(player)));
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            unload(entity);
            destroyedOwners.remove(entity);
            if (entity instanceof ServerPlayer player) unload(player.getEnderChestInventory());
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (ChestLoggerCsv.isLogging()) new ArrayList<>(stores.values()).forEach(StorageAudit::observe);
        });
    }

    public static Storage track(Storage storage) {
        if (storage == null || !ChestLoggerCsv.isLogging()) return storage;
        if (storage.owner instanceof BlockEntity block && block.isRemoved()
                || storage.owner instanceof Entity entity && (entity.isRemoved() || destroyedOwners.contains(entity))) return null;
        var existing = stores.get(storage.owner);
        // Horses can resize their inventory after a chest is attached.
        if (existing != null && existing.inventory == storage.inventory) return existing;
        // Retain the previous total when an inventory is resized/replaced. Old snapshots
        // still resolve the owner's current contents, so discarded slots remain auditable.
        if (existing != null && existing.inventory != null) inventories.remove(existing.inventory);
        stores.put(storage.owner, storage);
        if (storage.inventory != null) inventories.put(storage.inventory, storage);
        return storage;
    }
    public static Storage find(Container inventory) { return onServerThread() ? inventories.get(inventory) : null; }
    public static void acknowledge(Storage storage) {
        if (storage == null || !ChestLoggerCsv.isLogging()) return;
        storage = track(storage);
        if (storage == null || !stores.containsKey(storage.owner)) return;
        var contents = storage.contents();
        if (contents != null) {
            last.put(storage, contents);
            rebase(storage, contents);
        } else last.remove(storage);
    }
    /** Keep the menu transaction on the same stack as commands and interactions. */
    public static Scope menu(AbstractContainerMenu menu, ServerPlayer player) {
        if (!ChestLoggerCsv.isLogging()) return null;
        var targets = Containers.inMenu(menu, player);
        if (targets.isEmpty()) return null;
        var scope = new Scope(player, "MENU");
        for (var storage : targets) scope.prepare(storage);
        if (!ChestLoggerCsv.isLogging()) return null;
        active = scope;
        suspended++;
        return scope;
    }

    static boolean tracked(Storage storage) { return stores.containsKey(storage.owner); }

    static void acknowledgeMenu(Storage storage, Map<InventorySnapshot.ItemKey, Integer> after) {
        if (!ChestLoggerCsv.isLogging() || !stores.containsKey(storage.owner)) return;
        // Entity snapshots follow the current inventory, even if a horse resized mid-click.
        storage = track(storage.current());
        if (storage != null) {
            last.put(storage, after);
            rebase(storage, after);
        }
    }

    public static void observe(Storage storage) {
        if (!onServerThread() || suspended > 0) return;
        observeNow(storage);
    }
    /** Explicit baselines precede native extraction, even when its notifications are silenced. */
    public static void beforeTransfer(Container... containers) {
        if (!ChestLoggerCsv.isLogging()) return;
        for (var container : containers) {
            if (container instanceof CompoundContainer) {
                Containers.inContainer(container).forEach(StorageAudit::beforeTransfer);
            } else {
                beforeTransfer(transferStorage(container));
            }
        }
    }
    public static Map<InventorySnapshot.ItemKey, Integer> beforeTransfer(Storage storage) {
        if (active == null) return observeNow(storage);
        if (storage == null || !ChestLoggerCsv.isLogging()) return null;
        var contents = storage.contents();
        if (contents != null) settleEnclosing(storage, contents);
        return contents;
    }

    // Reuse the tracked block adapter, never the observation.
    static Storage transferStorage(Container container) {
        if (!onServerThread()) return null;
        if (container instanceof BlockEntity block) {
            if (block.isRemoved()) return null;
            var storage = stores.get(block);
            if (storage != null && storage.inventory == container
                    && block.getLevel() != null && !block.getLevel().isClientSide()) return storage;
        }
        return Containers.resolve(container);
    }
    private static Map<InventorySnapshot.ItemKey, Integer> observeNow(Storage storage) {
        if (storage == null || !ChestLoggerCsv.isLogging()) return null;
        storage = track(storage.current());
        if (storage == null || !tracked(storage) || destroyedOwners.contains(storage.owner)) return null;
        var contents = storage.contents();
        if (contents == null) {
            last.remove(storage);
            return null;
        }
        if (active != null) {
            if (!active.before.containsKey(storage)) active.before.put(storage, last.getOrDefault(storage, contents));
            return contents;
        }
        var previous = last.get(storage);
        if (previous == contents) return contents;
        ChestLoggerCsv.auditChanges(null, storage, previous, contents, "STORAGE_");
        if (ChestLoggerCsv.isLogging()) last.put(storage, contents);
        return contents;
    }
    public static void observe(Object owner) {
        if (!ChestLoggerCsv.isLogging() || suspended > 0) return;
        // setChanged needs only the first baseline. Scope.prepare still reads fresh totals
        // for nested scopes, and a separate owner may have replaced its inventory.
        if (active != null && owner instanceof Container container) {
            if (owner instanceof BlockEntity block && (block.getLevel() == null || block.getLevel().isClientSide())) return;
            var tracked = find(container);
            if (tracked != null && tracked.owner == owner && active.before.containsKey(tracked)) return;
        }
        if (owner instanceof BlockEntity entity) observe(Storage.block(entity));
        else if (owner instanceof Container container) observe(find(container));
    }
    private static void unload(Object owner) {
        var storage = stores.get(owner);
        if (storage == null) return;
        if (ChestLoggerCsv.isLogging() && !pendingRemovals.containsKey(owner) && !destroyedOwners.contains(owner)) {
            if (storage.lootPending()) settlePendingLoot(storage);
            else settleEnclosing(storage, storage.contents());
        }
        forget(storage);
    }

    public static void forget(Storage storage) {
        if (storage == null) return;
        for (Scope scope = active; scope != null; scope = scope.parent) scope.before.remove(storage);
        stores.remove(storage.owner);
        if (storage.inventory != null) inventories.remove(storage.inventory);
        last.remove(storage);
    }
    public static void clear() { stores.clear(); inventories.clear(); last.clear(); destroyedOwners.clear(); pendingRemovals.clear(); active = null; suspended = 0; }
    public static void prepareCommand(Scope scope) {
        if (scope == null || !ChestLoggerCsv.isLogging()) return;
        for (var storage : new ArrayList<>(stores.values())) scope.prepare(storage);
    }

    // Nested performCommand calls enqueue their bodies and return before execution.
    // Capture the submitter, not the effective entity selected by /execute as.
    public static <T> CommandQueueEntry<T> queued(CommandQueueEntry<T> entry) {
        if (active == null || !active.command || !ChestLoggerCsv.isLogging()) return entry;
        ServerPlayer submitter = active.actor;
        return new CommandQueueEntry<>(entry.frame(), (context, frame) -> {
            if (active != null && active.command && active.actor == submitter) {
                entry.execute(context);
                return;
            }
            try (var child = scope(submitter, "COMMAND")) {
                prepareCommand(child);
                entry.execute(context);
            }
        });
    }

    public static boolean inCommand() { return active != null && active.command; }

    public static void summoned(Entity root) {
        if (!inCommand() || !ChestLoggerCsv.isLogging()) return;
        // Summon loads entity NBT before adding it to the world. Limit this
        // empty baseline to the successful command, never ordinary chunk loads.
        root.getSelfAndPassengers().forEach(entity -> {
            var storage = track(Storage.entity(entity));
            if (storage != null && tracked(storage)) active.before.put(storage, Map.of());
        });
    }

    public static void includeShelf(BlockEntity entity) {
        if (active == null || !active.cause.equals("INTERACTION") || !ChestLoggerCsv.isLogging()) return;
        var storage = Storage.block(entity);
        if (storage != null && !active.attributed.contains(storage)) active.prepare(storage);
    }

    private static Scope enclosing(Storage storage) {
        for (Scope scope = active; scope != null; scope = scope.parent) {
            if (scope.before.containsKey(storage)) return scope;
        }
        return null;
    }

    // Preserve the outer actor's changes up to this explicit operation. Once it
    // succeeds, rebase() skips precisely the change the child has already logged.
    private static void settleEnclosing(Storage storage, Map<InventorySnapshot.ItemKey, Integer> contents) {
        var owner = enclosing(storage);
        if (owner != null) {
            owner.flush(storage, owner.before.get(storage), contents);
            owner.before.put(storage, contents);
        } else {
            ChestLoggerCsv.auditChanges(null, storage, last.get(storage), contents, "STORAGE_");
            if (ChestLoggerCsv.isLogging() && tracked(storage)) last.put(storage, contents);
        }
    }

    private static void rebase(Storage storage, Map<InventorySnapshot.ItemKey, Integer> after) {
        var scope = enclosing(storage);
        if (scope != null) scope.before.put(storage, after);
    }

    public static Scope scope(ServerPlayer actor, String cause, Storage... targets) {
        if (!ChestLoggerCsv.isLogging()) return null;
        var scope = new Scope(actor, cause);
        for (var target : targets) scope.prepare(target);
        if (ChestLoggerCsv.isLogging()) active = scope;
        return scope;
    }
    public static Silence suspend() {
        if (!onServerThread()) return null;
        suspended++;
        return new Silence();
    }
    public static final class Silence implements AutoCloseable {
        @Override public void close() { suspended = Math.max(0, suspended - 1); }
    }
    public static final class Scope implements AutoCloseable {
        private final Scope parent = active;
        public final ServerPlayer actor;
        public final String cause;
        private final boolean command;
        private final Map<Storage, Map<InventorySnapshot.ItemKey, Integer>> before;
        private final java.util.Set<Storage> attributed = new java.util.HashSet<>();
        private Scope(ServerPlayer actor, String cause) {
            this.actor = actor;
            this.cause = cause;
            command = cause.equals("COMMAND");
            before = LinkedHashMap.newLinkedHashMap(command ? stores.size() : 2);
        }
        public void prepare(Storage storage) {
            if (storage == null || !ChestLoggerCsv.isLogging()) return;
            storage = track(storage.current());
            if (storage == null || !tracked(storage)) return;
            Map<InventorySnapshot.ItemKey, Integer> contents = null;
            var previous = active;
            active = parent;
            // Settling pending changes already reads the complete before state.
            try {
                if (suspended == 0 && parent == null) contents = observeNow(storage);
                else contents = storage.contents();
                if (!ChestLoggerCsv.isLogging()) return;
                if (parent != null) {
                    if (contents == null) settlePendingLoot(storage);
                    else settleEnclosing(storage, contents);
                }
            } finally {
                if (ChestLoggerCsv.isLogging()) active = previous;
            }
            // A pending table has no explicit items. Keep the null marker so
            // replacing it with NBT is distinguishable from a first observation.
            if (contents != null || command) before.put(storage, contents);
            // Command scopes already attribute every tracked storage to their actor.
            if (!command) attributed.add(storage);
        }
        @Override public void close() {
            if (active != this) return; // A failed append clears the entire audit stack.
            active = parent;
            if (cause.equals("MENU")) {
                suspended--;
                ChestLoggerCsv.changed(actor, before);
                return;
            }
            for (var entry : before.entrySet()) {
                if (!stores.containsKey(entry.getKey().owner)) continue;
                var after = entry.getKey().contents();
                flush(entry.getKey(), entry.getValue(), after);
                if (!ChestLoggerCsv.isLogging()) return;
                if (after == null) {
                    last.remove(entry.getKey());
                    if (parent != null && parent.command) rebase(entry.getKey(), null);
                } else {
                    last.put(entry.getKey(), after);
                    if (parent != null) rebase(entry.getKey(), after);
                }
            }
        }
        private void flush(Storage storage, Map<InventorySnapshot.ItemKey, Integer> before, Map<InventorySnapshot.ItemKey, Integer> after) {
            // A natural loot fill rebases before the next comparison. Only
            // explicit items disappearing into or replacing a table count here.
            if (command) {
                if (before == null) before = Map.of();
                if (after == null) after = Map.of();
            }
            boolean known = command || attributed.contains(storage);
            ChestLoggerCsv.auditChanges(known ? actor : null, storage, before, after,
                    known ? command ? "COMMAND_" : "" : "STORAGE_");
        }
    }

    private static void settlePendingLoot(Storage storage) {
        // A nested action must settle the disappearance of explicit items
        // before replacing the parent's baseline with the pending marker.
        var owner = enclosing(storage);
        if (owner != null && owner.command && owner.before.get(storage) != null) {
            owner.flush(storage, owner.before.get(storage), null);
            owner.before.put(storage, null);
        }
        last.remove(storage);
    }

    public static Map<InventorySnapshot.ItemKey, Integer> beforeRemoval(Storage storage) {
        if (storage == null || !ChestLoggerCsv.isLogging()) return null;
        storage = track(storage);
        if (storage == null) return null;
        if (storage.lootPending()) {
            // A loot table may have been attached to an already observed container.
            // Only vanilla's subsequent fill can supply the correct contents.
            settlePendingLoot(storage);
            return null;
        }
        var current = storage.contents();
        settleEnclosing(storage, current);
        return current;
    }
    public static void removed(Storage storage, Map<InventorySnapshot.ItemKey, Integer> contents) {
        if (storage == null) return;
        String action = active == null ? "DESTROY" : active.cause;
        if (!java.util.Set.of("BREAK", "EXPLOSION", "COMMAND", "DESTROY").contains(action)) action = "DESTROY";
        ChestLoggerCsv.destroyed(active == null ? null : active.actor, storage, contents, action);
        if (ChestLoggerCsv.isLogging() && storage.owner instanceof Entity) destroyedOwners.add(storage.owner);
        forget(storage);
    }
    public static void entityRemoved(Entity entity, Entity.RemovalReason reason) {
        if (!ChestLoggerCsv.isLogging() || entity.level().isClientSide() || suspended > 0 || !reason.shouldDestroy() || destroyedOwners.contains(entity)) return;
        var storage = track(Storage.entity(entity));
        if (storage != null) {
            removed(storage, beforeRemoval(storage));
        }
    }

    public static Removal captureRemoval(Storage storage) { return new Removal(storage); }
    public static final class Removal implements AutoCloseable {
        public final Storage storage;
        private Map<InventorySnapshot.ItemKey, Integer> contents;
        private Removal(Storage storage) {
            this.storage = track(storage);
            contents = beforeRemoval(this.storage);
            if (this.storage != null) pendingRemovals.computeIfAbsent(this.storage.owner, ignored -> new ArrayList<>()).add(this);
        }
        public void finish() {
            if (storage != null && !destroyedOwners.contains(storage.owner)) removed(storage, contents);
        }
        @Override public void close() {
            if (storage == null) return;
            var pending = pendingRemovals.get(storage.owner);
            if (pending != null) {
                pending.remove(this);
                if (pending.isEmpty()) pendingRemovals.remove(storage.owner);
            }
        }
    }
    static Map<InventorySnapshot.ItemKey, Integer> baseline(Storage storage) {
        return last.get(storage);
    }

    public static void lootGenerated(Container container) {
        if (!ChestLoggerCsv.isLogging()) return;
        var storage = Containers.resolve(container);
        if (storage == null) return;
        var contents = storage.contents();
        if (contents == null) return;
        if (tracked(storage)) last.put(storage, contents);
        var pending = pendingRemovals.get(storage.owner);
        if (pending != null) for (var removal : pending) if (removal.contents == null) removal.contents = contents;
        if (active != null && !active.cause.equals("MENU")) active.before.put(storage, contents);
    }
}
