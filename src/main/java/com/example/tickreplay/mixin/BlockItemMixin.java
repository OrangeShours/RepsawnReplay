package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import net.minecraft.block.BlockState;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Catches every successful block placement by a player so it can be replayed without needing the item. */
@Mixin(BlockItem.class)
public abstract class BlockItemMixin {
    @Inject(method = "place(Lnet/minecraft/item/ItemPlacementContext;Lnet/minecraft/block/BlockState;)Z", at = @At("RETURN"))
    private void tickreplay$onPlace(ItemPlacementContext ctx, BlockState state, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && ctx.getPlayer() instanceof ServerPlayerEntity p) {
            ReplayManager.recordPlace(p, ctx.getBlockPos(), ctx.getWorld().getBlockState(ctx.getBlockPos()), ctx.getHand());
        }
    }
}
