package com.example.tickreplay.mixin;

import com.example.tickreplay.client.TickReplayClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DeathScreen.class)
public abstract class DeathScreenMixin extends Screen {
    protected DeathScreenMixin(Text title) { super(title); }

    @Inject(method = "init", at = @At("TAIL"))
    private void tickreplay$addRestart(CallbackInfo ci) {
        if (this.client == null || !this.client.isInSingleplayer()) return;
        this.addDrawableChild(ButtonWidget.builder(Text.literal("Restart"),
                b -> TickReplayClient.restart(this.client))
                .dimensions(this.width / 2 - 100, this.height / 4 + 120, 200, 20).build());
    }
}
