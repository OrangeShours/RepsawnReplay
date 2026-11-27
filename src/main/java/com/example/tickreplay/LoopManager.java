package com.example.tickreplay;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** Holds the "loop session": the base world, every finished run, and which loop world is current. */
public final class LoopManager {
    private static boolean sessionActive;
    private static String baseFolder, currentFolder;
    private static int loop = 1;
    private static final List<Recording> runs = new ArrayList<>();
    private static Path toDelete;

    private LoopManager() {}

    private static Path root() { return FabricLoader.getInstance().getGameDir().resolve("tickreplay"); }
    private static Path worldPath(MinecraftServer s) { return s.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize(); }
    private static String folderOf(MinecraftServer s) { return worldPath(s).getFileName().toString(); }
    private static Path savesDir(MinecraftServer s) { return worldPath(s).getParent(); }

    /** Called when the real player joins a singleplayer world. */
    public static void onJoin(MinecraftServer server, ServerPlayerEntity player) {
        String folder = folderOf(server);
        boolean loopWorld = sessionActive && folder.equals(currentFolder) && !folder.equals(baseFolder);
        if (loopWorld) {
            server.execute(() -> {
                for (int i = runs.size() - 1; i >= 0; i--) { // newest first; the cap drops the oldest
                    if (ReplayManager.activeCount() >= ReplayManager.maxConcurrent) break;
                    ReplayManager.play(server, runs.get(i), 1);
                }
            });
        } else {
            beginSession(server, folder);
        }
        ReplayManager.startRecording(player, "run" + (runs.size() + 1));
    }

    private static void beginSession(MinecraftServer server, String folder) {
        runs.clear();
        sessionActive = true;
        baseFolder = currentFolder = folder;
        loop = 1;
        try {
            makeTemplate(savesDir(server).resolve(folder).resolve("level.dat"),
                    root().resolve(folder).resolve("template.dat"));
        } catch (IOException e) {
            TickReplayMod.LOGGER.error("Could not create world template", e);
        }
    }

    /** level.dat with the player, time, weather and other runtime state stripped; seed and settings kept. */
    private static void makeTemplate(Path levelDat, Path out) throws IOException {
        NbtCompound root = NbtIo.readCompressed(levelDat.toFile());
        NbtCompound data = root.getCompound("Data");
        data.remove("Player");
        data.putLong("Time", 0L);
        data.putLong("DayTime", 0L);
        data.putBoolean("raining", false);
        data.putBoolean("thundering", false);
        data.putInt("rainTime", 0);
        data.putInt("thunderTime", 0);
        data.putInt("clearWeatherTime", 0);
        for (String k : List.of("ScheduledEvents", "CustomBossEvents", "DragonFight",
                "WanderingTraderId", "WanderingTraderSpawnChance", "WanderingTraderSpawnDelay")) data.remove(k);
        Files.createDirectories(out.getParent());
        NbtIo.writeCompressed(root, out.toFile());
    }

    /** Runs on the server thread. Saves the finished run and creates the next world folder. Returns its name. */
    public static String finishAndPrepare(MinecraftServer s, UUID playerId) {
        try {
            Recording r = ReplayManager.finishRecording(playerId);
            if (r != null && !r.frames.isEmpty()) {
                runs.add(r);
                r.save(root().resolve(baseFolder).resolve("run" + runs.size() + ".rec"));
            }
            loop++;
            String next = baseFolder + "_loop" + loop;
            Path dst = savesDir(s).resolve(next);
            Files.createDirectories(dst);

            NbtCompound nbt = NbtIo.readCompressed(root().resolve(baseFolder).resolve("template.dat").toFile());
            nbt.getCompound("Data").putString("LevelName", next);
            nbt.getCompound("Data").putLong("LastPlayed", System.currentTimeMillis());
            NbtIo.writeCompressed(nbt, dst.resolve("level.dat").toFile());

            toDelete = currentFolder.equals(baseFolder) ? null : savesDir(s).resolve(currentFolder);
            currentFolder = next;
            return next;
        } catch (IOException e) {
            TickReplayMod.LOGGER.error("Restart failed", e);
            return null;
        }
    }

    public static Path takeToDelete() { Path p = toDelete; toDelete = null; return p; }

    /** Deletes a finished loop world once the old server has released its files. */
    public static void deleteLater(Path dir) {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 60; i++) {
                try {
                    if (!Files.exists(dir)) return;
                    try (Stream<Path> walk = Files.walk(dir)) {
                        for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
                    }
                    return;
                } catch (IOException e) {
                    try { Thread.sleep(500); } catch (InterruptedException ignored) { return; }
                }
            }
        }, "tickreplay-cleanup");
        t.setDaemon(true);
        t.start();
    }

    /** Action bar status. */
    public static void tick(MinecraftServer server) {
        if (!sessionActive || server.getTicks() % 20 != 0) return;
        Text t = Text.literal("Loop " + loop + " | Ghosts " + ReplayManager.activeCount() + "/" + ReplayManager.maxConcurrent);
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (!p.getCommandTags().contains(ReplayManager.GHOST_TAG)) p.sendMessage(t, true);
        }
    }
}
