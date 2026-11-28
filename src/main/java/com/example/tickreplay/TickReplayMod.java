package com.example.tickreplay;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.*;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.TypedActionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.stream.Stream;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public class TickReplayMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("tickreplay");

    @Override
    public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(server -> { ReplayManager.tick(server); LoopManager.tick(server); });
        ServerLifecycleEvents.SERVER_STOPPING.register(LoopManager::onStopping);
        // Also save the moment the player leaves, while ghosts and the run are still fully intact.
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (server.isSingleplayer() && !handler.player.getCommandTags().contains(ReplayManager.GHOST_TAG)) LoopManager.onStopping(server);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> ReplayManager.onStop());

        // Auto-record the real player in singleplayer; ghosts are skipped via their tag.
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.player;
            if (!server.isSingleplayer() || p.getCommandTags().contains(ReplayManager.GHOST_TAG)) return;
            LoopManager.onJoin(server, p);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayerEntity p) ReplayManager.endRecording(p.getUuid());
        });

        // Event capture
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) ->
                ReplayManager.recordChat(sender, message.getContent().getString()));
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, be) -> {
            if (player instanceof ServerPlayerEntity sp) ReplayManager.recordBreak(sp, pos, state);
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient && player instanceof ServerPlayerEntity sp) ReplayManager.recordUseBlock(sp, hand, hit);
            return ActionResult.PASS;
        });
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (!world.isClient && player instanceof ServerPlayerEntity sp) ReplayManager.recordUseItem(sp, hand);
            return TypedActionResult.pass(player.getStackInHand(hand));
        });
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!world.isClient && player instanceof ServerPlayerEntity sp) ReplayManager.recordEntity(sp, "attack", hand, entity);
            return ActionResult.PASS;
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!world.isClient && player instanceof ServerPlayerEntity sp) ReplayManager.recordEntity(sp, "use_entity", hand, entity);
            return ActionResult.PASS;
        });

        // Manual commands (the death-screen Restart button does the normal flow)
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> dispatcher.register(
            literal("replay").requires(src -> src.hasPermissionLevel(2))
                .then(literal("record").then(argument("name", StringArgumentType.word()).executes(c -> {
                    String nm = StringArgumentType.getString(c, "name");
                    ReplayManager.startRecording(c.getSource().getPlayerOrThrow(), nm,
                            ReplayManager.dir(c.getSource().getServer()).resolve(nm));
                    msg(c, "Recording started. Use /replay stop to save.");
                    return 1;
                })))
                .then(literal("stop").executes(c -> {
                    var p = c.getSource().getPlayerOrThrow();
                    try {
                        var r = ReplayManager.stopRecording(c.getSource().getServer(), p.getUuid());
                        if (r == null) { msg(c, "You are not recording."); return 0; }
                        msg(c, "Saved '" + r.name + "' (" + r.totalFrames + " ticks).");
                    } catch (IOException e) { msg(c, "Save failed: " + e.getMessage()); return 0; }
                    return 1;
                }))
                .then(literal("play").then(argument("name", StringArgumentType.word())
                    .executes(c -> play(c, 1))
                    .then(argument("count", IntegerArgumentType.integer(1, 1000))
                        .executes(c -> play(c, IntegerArgumentType.getInteger(c, "count"))))))
                .then(literal("stopall").executes(c -> {
                    msg(c, "Stopped " + ReplayManager.stopAll() + " replays.");
                    return 1;
                }))
                .then(literal("max").then(argument("n", IntegerArgumentType.integer(1, 10000)).executes(c -> {
                    ReplayManager.maxConcurrent = IntegerArgumentType.getInteger(c, "n");
                    msg(c, "Max concurrent replays = " + ReplayManager.maxConcurrent);
                    return 1;
                })))
                .then(literal("status").executes(c -> {
                    msg(c, ReplayManager.activeCount() + " / " + ReplayManager.maxConcurrent + " replays running.");
                    return 1;
                }))
                .then(literal("list").executes(c -> {
                    var dir = ReplayManager.dir(c.getSource().getServer());
                    try (Stream<Path> files = Files.exists(dir) ? Files.list(dir) : Stream.empty()) {
                        String names = String.join(", ", files.filter(f -> Files.exists(f.resolve("meta.dat")))
                                .map(f -> f.getFileName().toString()).toList());
                        msg(c, names.isEmpty() ? "No recordings." : names);
                    } catch (IOException e) { msg(c, "List failed: " + e.getMessage()); }
                    return 1;
                }))
        ));
    }

    private static int play(CommandContext<ServerCommandSource> c, int count) {
        try {
            var rec = ReplayManager.get(c.getSource().getServer(), StringArgumentType.getString(c, "name"));
            if (rec == null) { msg(c, "No such recording."); return 0; }
            int n = ReplayManager.play(c.getSource().getServer(), rec, count);
            msg(c, "Started " + n + "/" + count + " (" + ReplayManager.activeCount() + "/" + ReplayManager.maxConcurrent + " running).");
            return n;
        } catch (IOException e) { msg(c, "Load failed: " + e.getMessage()); return 0; }
    }

    private static void msg(CommandContext<ServerCommandSource> c, String s) {
        c.getSource().sendFeedback(() -> Text.literal(s), false);
    }
}
