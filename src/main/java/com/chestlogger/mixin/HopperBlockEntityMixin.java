package com.chestlogger.mixin;

import com.chestlogger.ChestLoggerCsv;
import com.chestlogger.Containers;
import com.chestlogger.HopperTransfer;
import com.chestlogger.Storage;
import com.chestlogger.StorageAudit;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityMixin {
    @WrapMethod(method = "ejectItems")
    private static boolean chestlogger$pushAttempt(Level level, BlockPos pos, HopperBlockEntity hopper,
                                                  Operation<Boolean> original) {
        if (!ChestLoggerCsv.isLogging()) return original.call(level, pos, hopper);
        try (var transfer = new HopperTransfer(); var ignored = StorageAudit.suspend()) {
            return original.call(level, pos, hopper);
        }
    }

    @WrapOperation(method = "ejectItems", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/HopperBlockEntity;getAttachedContainer(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/entity/HopperBlockEntity;)Lnet/minecraft/world/Container;"))
    private static Container chestlogger$pushBaselines(Level level, BlockPos pos, HopperBlockEntity hopper,
                                                     Operation<Container> original) {
        Container destination = original.call(level, pos, hopper);
        if (destination != null) HopperTransfer.prepare(hopper, 0, destination);
        return destination;
    }

    @WrapMethod(method = "suckInItems")
    private static boolean chestlogger$pullAttempt(Level level, Hopper hopper, Operation<Boolean> original) {
        if (!ChestLoggerCsv.isLogging()) return original.call(level, hopper);
        try (var transfer = new HopperTransfer(); var ignored = StorageAudit.suspend()) {
            return original.call(level, hopper);
        }
    }

    @WrapOperation(method = "tryTakeInItemFromSlot", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/Container;removeItem(II)Lnet/minecraft/world/item/ItemStack;"))
    private static ItemStack chestlogger$pullBaselines(Container source, int slot, int amount,
                                                     Operation<ItemStack> original, @Local(argsOnly = true) Hopper hopper) {
        HopperTransfer.prepare(source, slot, hopper);
        return original.call(source, slot, amount);
    }

    @WrapMethod(method = "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z")
    private static boolean chestlogger$looseItem(Container destination, ItemEntity entity, Operation<Boolean> original) {
        if (!ChestLoggerCsv.isLogging() || entity.level().isClientSide()) return original.call(destination, entity);
        var source = Storage.item(entity);
        var target = Containers.resolve(destination);
        ItemStack item = entity.getItem().copy();
        var before = StorageAudit.beforeTransfer(target);
        try (var ignored = StorageAudit.suspend()) {
            boolean result = original.call(destination, entity);
            int moved = item.getCount() - (entity.isRemoved() ? 0 : entity.getItem().getCount());
            if (target != null && moved > 0) {
                HopperTransfer.collected(source, target, before, item, moved);
            }
            return result;
        }
    }

    @WrapOperation(method = {"ejectItems", "tryTakeInItemFromSlot"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/HopperBlockEntity;addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/Container;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/Direction;)Lnet/minecraft/world/item/ItemStack;"))
    private static ItemStack chestlogger$insert(Container source, Container destination, ItemStack item,
                                               Direction direction, Operation<ItemStack> original) {
        if (!ChestLoggerCsv.isLogging()) return original.call(source, destination, item, direction);
        int offered = item.getCount();
        ItemStack remainder = original.call(source, destination, item, direction);
        HopperTransfer.complete(source, destination, offered, remainder);
        return remainder;
    }

    @WrapOperation(method = "tryMoveInItem", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/Container;setItem(ILnet/minecraft/world/item/ItemStack;)V"))
    private static void chestlogger$emptySlot(Container destination, int slot, ItemStack item, Operation<Void> original,
                                              @Local(argsOnly = true, ordinal = 0) Container source) {
        HopperTransfer.inserting(source, destination, slot, item);
        original.call(destination, slot, item);
    }

    @WrapOperation(method = "tryMoveInItem", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V"))
    private static void chestlogger$merge(ItemStack item, int amount, Operation<Void> original,
                                         @Local(argsOnly = true, ordinal = 0) Container source,
                                         @Local(argsOnly = true, ordinal = 1) Container destination,
                                         @Local(argsOnly = true) int slot) {
        // Vanilla also calls shrink(0) for a matching, full stack.
        if (amount > 0) HopperTransfer.inserting(source, destination, slot, item);
        original.call(item, amount);
    }
}
