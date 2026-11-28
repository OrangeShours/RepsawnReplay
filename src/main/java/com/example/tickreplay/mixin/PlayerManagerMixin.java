package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Ghosts are never written to disk (no playerdata files, and no overwriting the host's saved data). */
@Mixin(PlayerManager.class)
public abstract class PlayerManagerMixin {
    @Inject(method = "savePlayerData(Lnet/minecraft/server/network/ServerPlayerEntity;)V", at = @At("HEAD"), cancellable = true)
    private void tickreplay$noGhostSave(ServerPlayerEntity player, CallbackInfo ci) {
        if (player.getCommandTags().contains(ReplayManager.GHOST_TAG)) ci.cancel();
    }
}
