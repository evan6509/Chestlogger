package com.chestlogger;

import com.chestlogger.csv.CsvCell;
import com.chestlogger.csv.CsvFile;
import com.chestlogger.csv.InventoryDiff;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ChestLoggerCsv implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("chestlogger_csv");
    private static CsvFile log;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** Reuse immutable values across every row in the same flushed action. */
    private record Stamp(CsvCell id, CsvCell timestamp, CsvCell date, CsvCell time, CsvCell zone) {
        static Stamp now() {
            var now = ZonedDateTime.now().withNano(0);
            return new Stamp(CsvCell.text(UUID.randomUUID().toString()),
                    CsvCell.text(now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)),
                    CsvCell.text(now.toLocalDate().toString()), CsvCell.text(now.format(CLOCK)),
                    CsvCell.text(now.getZone().getId()));
        }
    }

    @Override
    public void onInitialize() {
        ChestLoggerCommands.register();
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            var path = server.getWorldPath(LevelResource.ROOT).resolve("ChestLog").resolve("chestlog.csv");
            try {
                log = new CsvFile(path);
                LOGGER.info("Writing container activity to {}", path.toAbsolutePath());
            } catch (IOException e) {
                LOGGER.error("Cannot open chest CSV; container logging is disabled", e);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> closeLog());
        StorageAudit.initialize();
    }

    private static void closeLog() {
        try { if (log != null) log.close(); }
        catch (IOException e) { LOGGER.error("Cannot close chest CSV", e); }
        finally { log = null; StorageAudit.clear(); }
    }

    public static void opened(ServerPlayer player, List<Storage> stores) {
        event(player, stores, "OPEN", null);
    }

    public static void closed(ServerPlayer player, List<Storage> stores) {
        event(player, stores, "CLOSE", null);
    }

    public static boolean isLogging() { return StorageAudit.onServerThread() && log != null; }

    public static void hopperTransferred(Storage source,
                                         Map<Storage, Integer> additions, ItemStack item) {
        if (log == null) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        // All rows describe the same stack. Its components may change between transfers.
        var transfer = new HopperItemData();
        for (var entry : additions.entrySet()) {
            var destination = entry.getKey();
            int quantity = entry.getValue();
            rows.add(row(null, source, stamp, "HOPPER_REMOVE", item, -quantity, destination, transfer));
            rows.add(row(null, destination, stamp, "HOPPER_ADD", item, quantity, source, transfer));
        }
        write(rows);
    }

    public static void changed(ServerPlayer player,
            Map<Storage, Map<InventorySnapshot.ItemKey, Integer>> before) {
        if (log == null || before.isEmpty()) return;
        Stamp stamp = null;
        List<List<CsvCell>> rows = null;
        for (var entry : before.entrySet()) {
            var container = entry.getKey();
            if (!StorageAudit.tracked(container)) continue;
            var after = container.contents();
            if (after == null) continue;
            for (var change : InventoryDiff.between(entry.getValue(), after)) {
                if (rows == null) {
                    stamp = Stamp.now();
                    rows = new ArrayList<>();
                }
                rows.add(row(player, container, stamp, change.delta() > 0 ? "ADD" : "REMOVE",
                        change.item().stack(), change.delta(), null));
            }
            // A failed append disables logging and clears all acknowledged state.
            StorageAudit.acknowledgeMenu(container, after);
        }
        if (rows != null) write(rows);
    }

    public static void placed(BlockPlaceContext context) {
        if (!isLogging() || !(context.getPlayer() instanceof ServerPlayer player)) return;
        BlockPos pos = context.getClickedPos();
        var level = context.getLevel();
        var placed = StorageAudit.track(Storage.block(level.getBlockEntity(pos)));
        if (placed == null) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        rows.add(row(player, placed, stamp, "PLACE", null, 0, null));
        if (level.getBlockState(pos).is(Blocks.HOPPER)
                && Storage.block(level.getBlockEntity(pos.above())) != null) {
            // The directly affected physical half is enough; duplicating it inflates query totals.
            rows.add(row(player, Storage.block(level.getBlockEntity(pos.above())), stamp, "HOPPER_PLACED_BELOW", null, 0, placed));
        }
        var contents = placed.contents();
        if (contents != null) for (var entry : contents.entrySet()) {
            rows.add(row(player, placed, stamp, "PLACE_CONTENTS", entry.getKey().stack(), entry.getValue(), null));
        }
        write(rows);
        StorageAudit.acknowledge(placed);
    }

    public static void auditChanges(ServerPlayer player, Storage storage,
            Map<InventorySnapshot.ItemKey, Integer> before, Map<InventorySnapshot.ItemKey, Integer> after,
            String prefix) {
        if (log == null || before == null || after == null) return;
        var changes = InventoryDiff.between(before, after);
        if (changes.isEmpty()) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        for (var change : changes) {
            rows.add(row(player, storage, stamp, prefix + (change.delta() > 0 ? "ADD" : "REMOVE"),
                    change.item().stack(), change.delta(), null));
        }
        write(rows);
    }

    public static void placedEntity(ServerPlayer player, Storage storage) {
        if (log == null) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        rows.add(row(player, storage, stamp, "PLACE", null, 0, null));
        var contents = storage.contents();
        if (contents != null) for (var entry : contents.entrySet()) {
            rows.add(row(player, storage, stamp, "PLACE_CONTENTS", entry.getKey().stack(), entry.getValue(), null));
        }
        write(rows);
        StorageAudit.acknowledge(storage);
    }

    public static void destroyed(ServerPlayer player, Storage storage,
            Map<InventorySnapshot.ItemKey, Integer> contents, String action) {
        if (log == null) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        rows.add(row(player, storage, stamp, action, null, 0, null));
        if (contents != null) for (var entry : contents.entrySet()) {
            rows.add(row(player, storage, stamp, action + "_CONTENTS", entry.getKey().stack(), -entry.getValue(), null));
        }
        write(rows);
    }

    private static void event(ServerPlayer player, List<Storage> containers,
                              String action, Storage related) {
        if (log == null || containers.isEmpty()) return;
        Stamp stamp = Stamp.now();
        List<List<CsvCell>> rows = new ArrayList<>();
        for (var container : containers) {
            rows.add(row(player, container, stamp, action, null, 0, related));
        }
        write(rows);
    }

    private static final class HopperItemData {
        private RegistryAccess registries;
        private String json;
    }

    private static String encodeItem(ItemStack item, RegistryAccess registries, HopperItemData transfer) {
        if (transfer != null && transfer.registries == registries) return transfer.json;
        var ops = registries.createSerializationContext(JsonOps.INSTANCE);
        var encoded = ItemStack.CODEC.encodeStart(ops, item);
        String json = encoded.resultOrPartial(error -> LOGGER.warn("Unable to encode logged item data: {}", error))
                .map(Object::toString).orElse("");
        // Partial results still belong in the row, but each failed encode must report its own warning.
        if (transfer != null && encoded.isSuccess()) {
            transfer.registries = registries;
            transfer.json = json;
        }
        return json;
    }

    private static List<CsvCell> row(ServerPlayer player, Storage container,
                                    Stamp stamp, String action,
                                    ItemStack item, int delta, Storage related) {
        return row(player, container, stamp, action, item, delta, related, null);
    }

    private static List<CsvCell> row(ServerPlayer player, Storage container,
                                    Stamp stamp, String action,
                                    ItemStack item, int delta, Storage related, HopperItemData transfer) {
        var level = container.level();
        BlockPos pos = container.pos();
        String itemData = item == null ? "" : encodeItem(item, level.registryAccess(), transfer);
        return List.of(
                stamp.id(), stamp.timestamp(), stamp.date(), stamp.time(), stamp.zone(),
                CsvCell.text(level.dimension().identifier().toString()),
                CsvCell.text(container.type()),
                CsvCell.number(pos.getX()), CsvCell.number(pos.getY()), CsvCell.number(pos.getZ()),
                CsvCell.text(player == null ? "" : player.getGameProfile().name()),
                CsvCell.text(player == null ? "" : player.getUUID().toString()),
                CsvCell.text(action),
                CsvCell.text(item == null ? "" : BuiltInRegistries.ITEM.getKey(item.getItem()).toString()),
                CsvCell.text(item == null ? "" : item.getHoverName().getString()),
                item == null ? CsvCell.text("") : CsvCell.number(Math.abs(delta)),
                item == null ? CsvCell.text("") : CsvCell.number(delta),
                CsvCell.text(itemData),
                related == null ? CsvCell.text("") : CsvCell.number(related.pos().getX()),
                related == null ? CsvCell.text("") : CsvCell.number(related.pos().getY()),
                related == null ? CsvCell.text("") : CsvCell.number(related.pos().getZ()),
                CsvCell.text(container.entityUuid),
                CsvCell.text(related == null ? "" : related.entityUuid),
                CsvCell.text(container.ownerUuid));
    }

    private static void write(List<List<CsvCell>> rows) {
        if (rows.isEmpty() || log == null) return;
        try { log.append(rows); }
        catch (IOException e) {
            LOGGER.error("Cannot write chest CSV; logging is disabled until the server restarts", e);
            closeLog();
        }
    }
}
