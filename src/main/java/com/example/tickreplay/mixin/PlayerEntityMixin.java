package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every way a player can drop an item (Q key, inventory throw, ...) funnels through this method. */
@Mixin(PlayerEntity.class)
public abstract class PlayerEntityMixin {
    @Inject(method = "dropItem(Lnet/minecraft/item/ItemStack;ZZ)Lnet/minecraft/entity/ItemEntity;", at = @At("HEAD"))
    private void tickreplay$onDrop(ItemStack stack, boolean throwRandomly, boolean retainOwnership,
                                   CallbackInfoReturnable<ItemEntity> cir) {
        if ((Object) this instanceof ServerPlayerEntity p) ReplayManager.recordDrop(p, stack, throwRandomly, retainOwnership);
    }
}
