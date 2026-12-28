package com.chestlogger;

import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.Slot;

final class GameTestCompat {
    static Slot slot(Container container, int index) {
        return new Slot(container, index, 0, 0);
    }

    static Commands testCommands(GameTestHelper helper) {
        return helper.getLevel().getServer().getCommands();
    }

    static Runnable prepareInfo(Commands commands, CommandSourceStack source) {
        var parse = commands.getDispatcher().parse("chestlogger info", source);
        return () -> commands.performCommand(parse, "chestlogger info");
    }
}
