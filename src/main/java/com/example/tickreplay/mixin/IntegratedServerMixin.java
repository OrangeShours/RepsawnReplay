package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.integrated.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The game decides who the singleplayer "host" is by NAME. Ghosts share the host's name, so without this
 * they were treated as the host: saving over the host's data, and stopping the world when a ghost left.
 */
@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
    @Inject(method = "isHost(Lcom/mojang/authlib/GameProfile;)Z", at = @At("HEAD"), cancellable = true)
    private void tickreplay$ghostsAreNotHost(GameProfile profile, CallbackInfoReturnable<Boolean> cir) {
        if (ReplayManager.isGhostUuid(profile.getId())) cir.setReturnValue(false);
    }
}
