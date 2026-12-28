package com.chestlogger.plugin;

import com.chestlogger.csv.CsvCell;
import com.chestlogger.csv.CsvFile;
import com.google.gson.Gson;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.chestlogger.csv.CsvCell.number;
import static com.chestlogger.csv.CsvCell.text;

final class AuditLog implements AutoCloseable {
    record Actor(String name, UUID id) {
        static Actor of(Player player) {
            return new Actor(player.getName(), player.getUniqueId());
        }
    }

    record Site(String world, String type, int x, int y, int z, UUID entity, UUID owner) {
        static Site at(Location location, String type, UUID entity, UUID owner) {
            return new Site(location.getWorld().getKey().toString(), type, location.getBlockX(),
                    location.getBlockY(), location.getBlockZ(), entity, owner);
        }

        // Entity inventories follow their holder. Private storage follows its owner.
        Object key() {
            return owner != null ? owner : entity != null ? entity : this;
        }
    }

    record Item(String id, String name, String components) {
        private static final Gson JSON = new Gson();

        static Item of(ItemStack stack) {
            if (stack == null || stack.getAmount() <= 0 || stack.getType() == Material.AIR) return null;
            var key = stack.getType().getKey();
            String name = key.getKey();
            String components = "[]";
            if (stack.hasItemMeta()) {
                var meta = stack.getItemMeta();
                if (meta.hasDisplayName()) name = meta.getDisplayName();
                else if (meta.hasItemName()) name = meta.getItemName();
                components = meta.getAsComponentString();
            }
            return new Item(key.toString(), name, components);
        }

        static Map<Item, Integer> totals(Inventory inventory) {
            var counts = new LinkedHashMap<Item, Integer>();
            for (var stack : inventory.getContents()) {
                Item item = of(stack);
                if (item != null) counts.merge(item, stack.getAmount(), Integer::sum);
            }
            return counts;
        }

        String data() {
            return JSON.toJson(Map.of("id", id, "count", 1, "bukkit_components", components));
        }
    }

    // An immutable stamp can be shared across region callbacks for both halves of a chest.
    record Stamp(String id, ZonedDateTime time) {
        Stamp() {
            this(UUID.randomUUID().toString(), ZonedDateTime.now().withNano(0));
        }
    }

    static final class Batch {
        private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
        private final List<List<CsvCell>> rows = new ArrayList<>();
        private final Stamp stamp;

        Batch() { this(new Stamp()); }
        Batch(Stamp stamp) { this.stamp = stamp; }

        void row(Site site, Actor actor, String action, Item item, int delta, Site related) {
            var time = stamp.time;
            rows.add(List.of(text(stamp.id), text(time.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)),
                    text(time.toLocalDate().toString()), text(time.format(CLOCK)), text(time.getZone().getId()),
                    text(site.world), text(site.type), number(site.x), number(site.y), number(site.z),
                    text(actor == null ? "" : actor.name), text(actor == null ? "" : actor.id.toString()),
                    text(action), text(item == null ? "" : item.id), text(item == null ? "" : item.name),
                    item == null ? text("") : number(Math.abs(delta)), item == null ? text("") : number(delta),
                    text(item == null ? "" : item.data()), related == null ? text("") : number(related.x),
                    related == null ? text("") : number(related.y), related == null ? text("") : number(related.z),
                    text(site.entity == null ? "" : site.entity.toString()),
                    text(related == null || related.entity == null ? "" : related.entity.toString()),
                    text(site.owner == null ? "" : site.owner.toString())));
        }
    }

    private final Logger logger;
    private final CsvFile csv;
    private volatile boolean closed;

    AuditLog(Path path, Logger logger) throws IOException {
        this.logger = logger;
        csv = new CsvFile(path);
    }

    boolean active() { return !closed; }

    synchronized void write(Batch batch) {
        if (closed || batch.rows.isEmpty()) return;
        try {
            csv.append(batch.rows);
        } catch (IOException failure) {
            close();
            logger.log(Level.SEVERE, "Chest logging stopped after a CSV write failure", failure);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            csv.close();
        } catch (IOException failure) {
            logger.log(Level.SEVERE, "Failed to close chest CSV", failure);
        }
    }
}
