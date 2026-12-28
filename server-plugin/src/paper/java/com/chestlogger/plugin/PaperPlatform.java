package com.chestlogger.plugin;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

final class PaperPlatform extends Platform {
    PaperPlatform(Plugin plugin) { super(plugin); }

    @Override
    boolean owns(Location location) {
        return plugin.getServer().isOwnedByCurrentRegion(location);
    }

    @Override
    boolean owns(Entity entity) {
        return plugin.getServer().isOwnedByCurrentRegion(entity);
    }

    @Override
    void next(Location location, Entity entity, Runnable task, Runnable retired) {
        if (entity == null) {
            plugin.getServer().getRegionScheduler().run(plugin, location.getWorld(),
                    location.getBlockX() >> 4, location.getBlockZ() >> 4, ignored -> task.run());
        } else if (!entity.getScheduler().execute(plugin, task, retired, 1L)) {
            retired.run();
        }
    }
}
