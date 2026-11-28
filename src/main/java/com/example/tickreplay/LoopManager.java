package com.example.tickreplay;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.world.GameRules;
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
    private static UUID realPlayerId;
    private static boolean snapshotSaved;

    private LoopManager() {}

    private static Path root() { return FabricLoader.getInstance().getGameDir().resolve("tickreplay"); }
    private static Path worldPath(MinecraftServer s) { return s.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize(); }
    private static String folderOf(MinecraftServer s) { return worldPath(s).getFileName().toString(); }
    private static Path runDir(String base, int n) { return root().resolve(base).resolve("run" + n); }
    private static Path savesDir(MinecraftServer s) { return worldPath(s).getParent(); }

    /** Called when the real player joins a singleplayer world. */
    public static void onJoin(MinecraftServer server, ServerPlayerEntity player) {
        realPlayerId = player.getUuid();
        snapshotSaved = false;
        // Defaults while the mod is on: one sleeper skips the night, and no advancement spam from ghosts.
        server.getGameRules().get(GameRules.PLAYERS_SLEEPING_PERCENTAGE).set(0, server);
        server.getGameRules().get(GameRules.ANNOUNCE_ADVANCEMENTS).set(false, server);

        String folder = folderOf(server);
        if (tryResume(server, player, folder)) return;
        boolean loopWorld = (sessionActive && folder.equals(currentFolder) && !folder.equals(baseFolder))
                || tryRecoverLoopWorld(folder); // loop world but no saved progress: keep the session, restart ghosts
        TickReplayMod.LOGGER.info("[tickreplay] joined '{}': {}", folder, loopWorld ? "loop world, ghosts start from the beginning" : "new session");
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
        int n = runs.size() + 1;
        ReplayManager.startRecording(player, "run" + n, runDir(baseFolder, n));
    }

    /** Saves the in-progress run and ghost positions when the world closes (quit to title, game exit). */
    public static void onStopping(MinecraftServer server) {
        if (snapshotSaved || !server.isSingleplayer() || !sessionActive || realPlayerId == null) return;
        Recording cur = ReplayManager.peekRecording(realPlayerId);
        if (cur == null) { TickReplayMod.LOGGER.info("[tickreplay] nothing to save (no run in progress)"); return; }
        try {
            String folder = folderOf(server);
            Path dir = root().resolve("sessions");
            Files.createDirectories(dir);
            cur.savePartial();
            NbtCompound n = new NbtCompound();
            n.putString("base", baseFolder);
            n.putInt("loop", loop);
            n.putInt("runs", runs.size());
            n.putBoolean("ended", ReplayManager.isEnded(realPlayerId));
            NbtList gl = new NbtList();
            for (int[] g : ReplayManager.ghostProgress(runs)) {
                NbtCompound c = new NbtCompound();
                c.putInt("run", g[0]); c.putInt("tick", g[1]);
                gl.add(c);
            }
            n.put("ghosts", gl);
            NbtIo.writeCompressed(n, dir.resolve(folder + ".dat").toFile());
            snapshotSaved = true;
            TickReplayMod.LOGGER.info("[tickreplay] saved '{}': {} ticks recorded, {} ghosts", folder, cur.totalFrames, gl.size());
        } catch (IOException e) {
            TickReplayMod.LOGGER.error("Could not save session", e);
        }
    }

    /** If this world was closed mid-run, pick up exactly where it left off. */
    private static boolean tryResume(MinecraftServer server, ServerPlayerEntity player, String folder) {
        Path dir = root().resolve("sessions");
        Path dat = dir.resolve(folder + ".dat");
        if (!Files.exists(dat)) return false;
        try {
            NbtCompound n = NbtIo.readCompressed(dat.toFile());
            String base = n.getString("base");
            int count = n.getInt("runs");
            List<Recording> loaded = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                loaded.add(Recording.open(runDir(base, i)));
            }
            Recording cur = Recording.resume(runDir(base, count + 1));

            runs.clear();
            runs.addAll(loaded);
            sessionActive = true;
            baseFolder = base;
            currentFolder = folder;
            loop = n.getInt("loop");
            ReplayManager.resumeRecording(player, cur, n.getBoolean("ended"));

            List<int[]> ghosts = new ArrayList<>();
            NbtList gl = n.getList("ghosts", NbtElement.COMPOUND_TYPE);
            for (int i = 0; i < gl.size(); i++) {
                NbtCompound c = gl.getCompound(i);
                ghosts.add(new int[]{c.getInt("run"), c.getInt("tick")});
            }
            server.execute(() -> {
                for (int[] g : ghosts) if (g[0] < runs.size()) ReplayManager.playFrom(server, runs.get(g[0]), g[1]);
            });
            Files.deleteIfExists(dat);
            TickReplayMod.LOGGER.info("[tickreplay] resumed '{}': {} ticks recorded, {} ghosts", folder, cur.totalFrames, ghosts.size());
            return true;
        } catch (IOException | RuntimeException e) {
            TickReplayMod.LOGGER.error("Could not resume session", e);
            return false;
        }
    }

    /** A "<base>_loopN" world with no saved progress: rebuild the session from the run folders on disk. */
    private static boolean tryRecoverLoopWorld(String folder) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.+)_loop(\\d+)$").matcher(folder);
        if (!m.matches()) return false;
        String base = m.group(1);
        int n = Integer.parseInt(m.group(2));
        if (!Files.exists(root().resolve(base).resolve("template.dat"))) return false;
        try {
            List<Recording> loaded = new ArrayList<>();
            for (int i = 1; i < n && Files.exists(runDir(base, i).resolve("meta.dat")); i++) loaded.add(Recording.open(runDir(base, i)));
            runs.clear();
            runs.addAll(loaded);
            sessionActive = true;
            baseFolder = base;
            currentFolder = folder;
            loop = n;
            return true;
        } catch (IOException | RuntimeException e) {
            TickReplayMod.LOGGER.error("Could not recover session", e);
            return false;
        }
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
            if (r != null && r.totalFrames > 0) runs.add(r); // already finished and on disk
            loop++;
            String next = baseFolder + "_loop" + loop;
            Path dst = savesDir(s).resolve(next);
            deleteTree(dst); // leftovers from an earlier session with the same name
            Files.deleteIfExists(root().resolve("sessions").resolve(next + ".dat"));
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

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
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
