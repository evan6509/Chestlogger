package com.chestlogger.plugin;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.logging.Level;

public final class ChestLogger extends JavaPlugin {
    private AuditListener listener;

    @Override
    public void onEnable() {
        var path = getDataFolder().toPath().resolve("ChestLog/chestlog.csv");
        var platform = Platform.detect(this);
        try {
            listener = new AuditListener(platform, new AuditLog(path, getLogger()));
            getServer().getPluginManager().registerEvents(listener, this);
            getLogger().info("Writing container activity to " + path.toAbsolutePath());
        } catch (IOException failure) {
            getLogger().log(Level.SEVERE, "Cannot open chest CSV. Logging disabled.", failure);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (listener != null) listener.close();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1 || !args[0].equalsIgnoreCase("info")) return false;
        sender.sendMessage("Chest Logger CSV version " + getDescription().getVersion());
        return true;
    }
}
