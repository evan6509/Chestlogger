package com.chestlogger.mixin;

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
    // Creative attacks can discard the vehicle without calling destroy.
    @WrapOperation(method = "hurtServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/vehicle/VehicleEntity;discard()V"))
    private void chestlogger$discard(VehicleEntity vehicle, Operation<Void> original,
                                     @Local(argsOnly = true) DamageSource source) {
        var storage = Storage.entity(vehicle);
        if (storage == null) {
            original.call(vehicle);
            return;
        }
        try (var scope = StorageAudit.scope(source.getEntity() instanceof ServerPlayer player ? player : null,
                "DESTROY", storage)) {
            original.call(vehicle);
        }
    }
}
