package com.chestlogger.mixin;

import com.chestlogger.StorageAudit;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.ExecutionContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(ExecutionContext.class)
public abstract class CommandQueueMixin {
    @ModifyVariable(method = "queueNext", at = @At("HEAD"), argsOnly = true)
    private CommandQueueEntry<?> chestlogger$rememberSource(CommandQueueEntry<?> entry) {
        return StorageAudit.queued(entry);
    }
}
