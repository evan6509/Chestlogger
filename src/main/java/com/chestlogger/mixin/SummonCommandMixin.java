package com.chestlogger.mixin;

import com.chestlogger.StorageAudit;
import net.minecraft.server.commands.SummonCommand;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SummonCommand.class)
public abstract class SummonCommandMixin {
    @Inject(method = "createEntity", at = @At("RETURN"))
    private static void chestlogger$summoned(CallbackInfoReturnable<Entity> result) {
        StorageAudit.summoned(result.getReturnValue());
    }
}
