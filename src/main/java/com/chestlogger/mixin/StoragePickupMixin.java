package com.chestlogger.mixin;

import com.chestlogger.ChestLoggerCsv;
import com.chestlogger.InventorySnapshot;
import com.chestlogger.Storage;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;
import java.util.Map;

@Mixin(ItemEntity.class)
public abstract class StoragePickupMixin {
    @WrapMethod(method = "playerTouch")
    private void chestlogger$pickup(Player actor, Operation<Void> original) {
        var item = (ItemEntity) (Object) this;
        if (!(actor instanceof ServerPlayer player) || !ChestLoggerCsv.isLogging()) { original.call(actor); return; }
        var before = item.getItem().copy();
        original.call(actor);
        // A complete pickup discards the entity and restores its stack count.
        boolean removed = item.isRemoved();
        if (!removed && ItemStack.matches(before, item.getItem())) return;
        var storage = Storage.item(item);
        ChestLoggerCsv.auditChanges(player, storage, InventorySnapshot.contents(List.of(before)),
                removed ? Map.of() : storage.contents(), "PICKUP_");
    }
}
