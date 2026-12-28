package com.chestlogger.mixin;

import com.chestlogger.StorageAudit;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Commands.class)
public abstract class StorageCommandMixin {
    @WrapMethod(method = "performCommand")
    private static void chestlogger$command(CommandSourceStack source, ParseBox.Result parse, String command,
                                            Operation<Void> original) {
        try (var scope = StorageAudit.scope(source.getPlayer(), "COMMAND")) {
            StorageAudit.prepareCommand(scope);
            original.call(source, parse, command);
        }
    }
}
