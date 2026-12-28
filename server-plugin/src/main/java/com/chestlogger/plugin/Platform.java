package com.chestlogger.plugin;

import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

class Platform {
    final Plugin plugin;

    Platform(Plugin plugin) { this.plugin = plugin; }

    static Platform detect(Plugin plugin) {
        try {
            Server.class.getMethod("getRegionScheduler");
        } catch (NoSuchMethodException spigot) {
            return new Platform(plugin);
        }
        try {
            return (Platform) Class.forName("com.chestlogger.plugin.PaperPlatform")
                    .getDeclaredConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot initialize region scheduling", failure);
        }
    }

    boolean owns(Location location) { return true; }
    boolean owns(Entity entity) { return true; }

    void next(Location location, Entity entity, Runnable task, Runnable retired) {
        plugin.getServer().getScheduler().runTask(plugin, task);
    }
}
