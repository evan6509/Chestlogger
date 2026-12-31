package com.chestlogger.mixin;

import com.chestlogger.ChestLoggerCsv;
import com.chestlogger.Storage;
import com.chestlogger.StorageAudit;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.vehicle.VehicleEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(VehicleEntity.class)
public abstract class VehicleDamageMixin {
    // Creative hits skip destroy(level, source) and go straight to discard().
    @WrapOperation(method = "hurtServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/vehicle/VehicleEntity;discard()V"))
    private void chestlogger$discard(VehicleEntity vehicle, Operation<Void> original,
                                     @Local(argsOnly = true) DamageSource source) {
        var storage = ChestLoggerCsv.isLogging() ? Storage.entity(vehicle) : null;
        if (storage == null || !(source.getEntity() instanceof ServerPlayer player)) {
            original.call(vehicle);
            return;
        }
        try (var scope = StorageAudit.scope(player, "DESTROY", storage)) {
            original.call(vehicle);
        }
    }
}
