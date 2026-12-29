package com.chestlogger.mixin;

import com.chestlogger.StorageAudit;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.level.block.ShelfBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ShelfBlock.class)
public abstract class ShelfBlockMixin {
    // Use vanilla's actual connected shelves, in order and before the first swap on each.
    @ModifyExpressionValue(method = "swapHotbar", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;"))
    private BlockEntity chestlogger$participatingShelf(BlockEntity shelf) {
        StorageAudit.includeShelf(shelf);
        return shelf;
    }
}
