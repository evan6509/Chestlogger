package com.chestlogger;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.Slot;

final class GameTestCompat {
    static Slot slot(Container container, int index) {
        return new Slot(container, index, 0, 0, Slot.Section.CONTAINER);
    }

    static Runnable prepareInfo(Commands commands, CommandSourceStack source) {
        var parse = commands.parseBox().parse("chestlogger info", ParseContext.of(source));
        return () -> Commands.performCommand(source, parse, "chestlogger info");
    }

    // 26.4 freezes the server command tree at registration. Build a local tree
    // for each test's dynamic commands and run it through vanilla performCommand.
    static GameTestCompat testCommands(GameTestHelper helper) {
        var commands = new GameTestCompat();
        ExecuteCommand.register(commands.dispatcher);
        return commands;
    }

    private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();

    CommandDispatcher<CommandSourceStack> getDispatcher() {
        return dispatcher;
    }

    void performPrefixedCommand(CommandSourceStack source, String command) {
        String text = Commands.trimOptionalPrefix(command);
        var parse = ParseBox.fromFullTree(dispatcher).parse(text, ParseContext.of(source));
        Commands.performCommand(source, parse, text);
    }
}
