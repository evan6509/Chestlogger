package com.chestlogger.mixin;

import com.chestlogger.ChestLoggerCsv;
import com.chestlogger.Containers;
import com.chestlogger.Storage;
import com.chestlogger.StorageAudit;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.Container;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.OptionalInt;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    // Closing invalid menus can run after ENTITY_UNLOAD or block destruction. Never
    // resolve old slot owners into the live registry from the close callback.
    @Unique private List<Storage> chestlogger$openedStores = List.of();

    @Unique private void chestlogger$mount(net.minecraft.world.entity.Entity mount) {
        if (!ChestLoggerCsv.isLogging()) return;
        var storage = StorageAudit.track(Storage.entity(mount));
        if (storage == null) return;
        chestlogger$openedStores = List.of(storage);
        ChestLoggerCsv.opened((ServerPlayer) (Object) this, chestlogger$openedStores);
    }

    @Inject(method = "openHorseInventory", at = @At("RETURN"))
    private void chestlogger$horse(AbstractHorse horse, Container inventory, CallbackInfo ci) {
        chestlogger$mount(horse);
    }
    @Inject(method = "openNautilusInventory", at = @At("RETURN"))
    private void chestlogger$nautilus(AbstractNautilus nautilus, Container inventory, CallbackInfo ci) {
        chestlogger$mount(nautilus);
    }
    @Inject(method = "openMenu", at = @At("RETURN"))
    private void chestlogger$opened(MenuProvider provider, CallbackInfoReturnable<OptionalInt> cir) {
        if (ChestLoggerCsv.isLogging() && cir.getReturnValue().isPresent()) {
            ServerPlayer player = (ServerPlayer) (Object) this;
            chestlogger$openedStores = Containers.inMenu(player.containerMenu, player);
            ChestLoggerCsv.opened(player, chestlogger$openedStores);
        }
    }

    @Inject(method = "doCloseContainer", at = @At("HEAD"))
    private void chestlogger$closed(CallbackInfo ci) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        var opened = chestlogger$openedStores;
        chestlogger$openedStores = List.of();
        ChestLoggerCsv.closed(player, opened);
    }
}
