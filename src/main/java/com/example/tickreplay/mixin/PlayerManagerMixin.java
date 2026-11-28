package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import net.minecraft.server.PlayerManager;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hides "X joined/left the game" while a ghost is being added or removed. */
@Mixin(PlayerManager.class)
public abstract class PlayerManagerMixin {
    @Inject(method = "broadcast(Lnet/minecraft/text/Text;Z)V", at = @At("HEAD"), cancellable = true)
    private void tickreplay$quiet(Text message, boolean overlay, CallbackInfo ci) {
        if (ReplayManager.quiet) ci.cancel();
    }
}
