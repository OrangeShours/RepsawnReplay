package com.example.tickreplay.mixin;

import com.example.tickreplay.ReplayManager;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Mobs ignore ghosts, so only the real player gets chased. */
@Mixin(MobEntity.class)
public abstract class MobEntityMixin {
    @Inject(method = "setTarget", at = @At("HEAD"), cancellable = true)
    private void tickreplay$ignoreGhosts(LivingEntity target, CallbackInfo ci) {
        if (target != null && target.getCommandTags().contains(ReplayManager.GHOST_TAG)) ci.cancel();
    }
}
