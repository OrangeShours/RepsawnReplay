package com.example.tickreplay.client;

import com.example.tickreplay.LoopManager;
import com.example.tickreplay.TickReplayMod;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.MessageScreen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.server.MinecraftServer;
import net.minecraft.text.Text;

import java.nio.file.Path;
import java.util.UUID;

public class TickReplayClient implements ClientModInitializer {
    private static String pendingWorld;
    private static int delay;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (pendingWorld == null) return;
            if (mc.world != null || mc.getServer() != null) { delay = 0; return; }
            if (++delay < 10) return; // give the old server a moment to fully stop
            String name = pendingWorld;
            pendingWorld = null;
            mc.createIntegratedServerLoader().start(new TitleScreen(), name);
        });
    }

    /** Called by the Restart button on the death screen. */
    public static void restart(MinecraftClient mc) {
        MinecraftServer server = mc.getServer();
        if (server == null || mc.player == null) return;
        UUID id = mc.player.getUuid();
        String next;
        try {
            next = server.submit(() -> LoopManager.finishAndPrepare(server, id)).join();
        } catch (Exception e) {
            TickReplayMod.LOGGER.error("Restart failed", e);
            return;
        }
        if (next == null) return;
        Path old = LoopManager.takeToDelete();
        pendingWorld = next;
        delay = 0;
        if (mc.world != null) mc.world.disconnect();
        mc.disconnect(new MessageScreen(Text.translatable("menu.savingLevel")));
        if (old != null) LoopManager.deleteLater(old);
    }
}
