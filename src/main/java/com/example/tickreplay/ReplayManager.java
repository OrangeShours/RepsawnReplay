package com.example.tickreplay;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import net.minecraft.network.message.MessageType;
import net.minecraft.network.message.SignedMessage;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.PacketCallbacks;
import net.minecraft.network.packet.Packet;
import net.minecraft.block.BedBlock;
import net.minecraft.block.BlockState;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.sound.SoundCategory;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public final class ReplayManager {
    public static final String GHOST_TAG = "tickreplay_ghost";
    /** Hard cap on simultaneously playing replays (/replay max <n>). */
    public static int maxConcurrent = 20;

    private static final EquipmentSlot[] SLOTS = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    private static final String[] KEYS = {"m", "o", "h", "c", "l", "f"};

    private static final class Active {
        final Recording rec; boolean ended; final ItemStack[] last = new ItemStack[6];
        Active(Recording rec) { this.rec = rec; }
    }

    private static final class Replay {
        final Recording rec; final ServerPlayerEntity dummy; int tick = 0;
        // only the current block of the run is held in memory
        int block = -1; NbtCompound header; Recording.Frame[] frames; List<NbtCompound> evs = List.of(); int evPos = 0;
        Replay(Recording rec, ServerPlayerEntity dummy) { this.rec = rec; this.dummy = dummy; }
    }

    /** Swallows every packet (no socket, no queue growth). */
    private static final class FakeConnection extends ClientConnection {
        FakeConnection() { super(NetworkSide.SERVERBOUND); }
        @Override public void send(Packet<?> packet) {}
        @Override public void send(Packet<?> packet, @Nullable PacketCallbacks callbacks) {}
        @Override public void disableAutoRead() {}
        @Override public void handleDisconnection() {}
    }

    private static final Map<UUID, Active> recording = new HashMap<>();
    private static final Map<String, Recording> cache = new HashMap<>();
    private static final List<Replay> replays = new ArrayList<>();
    private static int counter = 0;
    /** UUIDs of live ghosts. IntegratedServerMixin uses this so ghosts are never treated as the host. */
    private static final Set<UUID> GHOST_IDS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static boolean isGhostUuid(UUID id) { return GHOST_IDS.contains(id); }
    private static final Map<UUID, String[]> SKINS = new java.util.concurrent.ConcurrentHashMap<>();

    private ReplayManager() {}

    public static Path dir(MinecraftServer s) { return s.getSavePath(WorldSavePath.ROOT).resolve("tickrecordings"); }
    public static int activeCount() { return replays.size(); }

    // ================= recording =================
    public static void startRecording(ServerPlayerEntity p, String name, Path dir) {
        Recording r = Recording.create(dir, name);
        r.dimension = p.getWorld().getRegistryKey().getValue().toString();
        captureSkin(p, r);
        recording.put(p.getUuid(), new Active(r));
    }

    /** Remembers the player's name and skin texture so ghosts can look like them. */
    private static void captureSkin(ServerPlayerEntity p, Recording r) {
        GameProfile gp = p.getGameProfile();
        r.playerName = gp.getName();
        String[] cached = SKINS.get(gp.getId());
        if (cached == null) {
            for (Property t : gp.getProperties().get("textures")) {
                cached = new String[]{t.getValue(), t.hasSignature() ? t.getSignature() : ""};
                SKINS.put(gp.getId(), cached);
                break;
            }
        }
        if (cached != null) { r.texValue = cached[0]; r.texSig = cached[1]; return; }

        // Singleplayer profiles often have no skin data yet: ask Mojang in the background.
        MinecraftServer s = p.getServer();
        UUID id = gp.getId();
        String nm = gp.getName();
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                GameProfile filled = s.getSessionService().fillProfileProperties(new GameProfile(id, nm), true);
                for (Property t : filled.getProperties().get("textures")) {
                    String[] v = {t.getValue(), t.hasSignature() ? t.getSignature() : ""};
                    SKINS.put(id, v);
                    s.execute(() -> { r.texValue = v[0]; r.texSig = v[1]; });
                    break;
                }
            } catch (Exception ex) {
                TickReplayMod.LOGGER.warn("Skin lookup failed", ex);
            }
        });
    }

    /** Stop capturing (e.g. on death) but keep the data until it's finished/saved. */
    public static void endRecording(UUID id) {
        Active a = recording.get(id);
        if (a != null) a.ended = true;
    }

    public static Recording peekRecording(UUID id) { Active a = recording.get(id); return a == null ? null : a.rec; }
    public static boolean isEnded(UUID id) { Active a = recording.get(id); return a != null && a.ended; }

    /** Continue an in-progress recording after the player left and came back. */
    public static void resumeRecording(ServerPlayerEntity p, Recording rec, boolean ended) {
        Active a = new Active(rec);
        a.ended = ended;
        recording.put(p.getUuid(), a);
    }

    /** For saving: {runIndex, nextTick, nextEvent} for every ghost that belongs to one of `runs`. */
    public static List<int[]> ghostProgress(List<Recording> runs) {
        List<int[]> out = new ArrayList<>();
        for (Replay r : replays) {
            int i = runs.indexOf(r.rec);
            if (i >= 0) out.add(new int[]{i, r.tick});
        }
        return out;
    }

    public static Recording finishRecording(UUID id) {
        Active a = recording.remove(id);
        if (a == null) return null;
        a.rec.finish();
        return a.rec;
    }

    /** Manual save into the world folder (used by /replay stop). */
    public static Recording stopRecording(MinecraftServer s, UUID id) throws IOException {
        Recording r = finishRecording(id);
        if (r == null) return null;
        cache.put(r.name, r);
        return r;
    }

    public static Recording get(MinecraftServer s, String name) throws IOException {
        Recording r = cache.get(name);
        if (r == null) {
            Path f = dir(s).resolve(name);
            if (!Files.exists(f.resolve("meta.dat"))) return null;
            r = Recording.open(f);
            cache.put(name, r);
        }
        return r;
    }

    private static Active active(ServerPlayerEntity p) {
        Active a = recording.get(p.getUuid());
        return (a == null || a.ended) ? null : a;
    }

    private static NbtCompound ev(Active a, String kind) {
        NbtCompound e = new NbtCompound();
        e.putInt("t", a.rec.totalFrames);
        e.putString("k", kind);
        return e;
    }

    /** Records held item + armor whenever any of it changes. */
    private static void syncEquip(ServerPlayerEntity p, Active a) {
        ItemStack[] cur = new ItemStack[6];
        boolean changed = false;
        for (int i = 0; i < 6; i++) {
            cur[i] = p.getEquippedStack(SLOTS[i]).copy();
            if (a.last[i] == null || !ItemStack.areEqual(a.last[i], cur[i])) changed = true;
        }
        if (!changed) return;
        NbtCompound e = ev(a, "equip");
        for (int i = 0; i < 6; i++) e.put(KEYS[i], cur[i].writeNbt(new NbtCompound()));
        a.rec.addEvent(e);
        System.arraycopy(cur, 0, a.last, 0, 6);
    }

    private static int handId(Hand h) { return h == Hand.MAIN_HAND ? 0 : 1; }

    public static void recordBreak(ServerPlayerEntity p, BlockPos pos, BlockState state) {
        Active a = active(p); if (a == null) return;
        syncEquip(p, a);
        NbtCompound e = ev(a, "break");
        e.putInt("x", pos.getX()); e.putInt("y", pos.getY()); e.putInt("z", pos.getZ());
        e.putString("b", Registries.BLOCK.getId(state.getBlock()).toString());
        a.rec.addEvent(e);
    }

    public static void recordUseBlock(ServerPlayerEntity p, Hand hand, BlockHitResult hit) {
        Active a = active(p); if (a == null) return;
        syncEquip(p, a);
        NbtCompound e = ev(a, "use_block");
        e.putInt("hand", handId(hand));
        e.putDouble("hx", hit.getPos().x); e.putDouble("hy", hit.getPos().y); e.putDouble("hz", hit.getPos().z);
        e.putInt("side", hit.getSide().getId());
        e.putInt("x", hit.getBlockPos().getX()); e.putInt("y", hit.getBlockPos().getY()); e.putInt("z", hit.getBlockPos().getZ());
        e.putBoolean("in", hit.isInsideBlock());
        e.putString("i", Registries.ITEM.getId(p.getStackInHand(hand).getItem()).toString());
        a.rec.addEvent(e);
    }

    /** Fired (via BlockItemMixin) after a block was actually placed by a recorded player. */
    public static void recordPlace(ServerPlayerEntity p, BlockPos pos, BlockState state, Hand hand) {
        Active a = active(p); if (a == null) return;
        syncEquip(p, a);
        NbtCompound e = ev(a, "place");
        e.putInt("x", pos.getX()); e.putInt("y", pos.getY()); e.putInt("z", pos.getZ());
        e.putInt("hand", handId(hand));
        e.put("s", NbtHelper.fromBlockState(state));
        e.putString("i", Registries.ITEM.getId(state.getBlock().asItem()).toString());
        a.rec.addEvent(e);
    }

    public static void recordChat(ServerPlayerEntity p, String text) {
        Active a = active(p); if (a == null || text.isEmpty()) return;
        NbtCompound e = ev(a, "chat");
        e.putString("m", text);
        a.rec.addEvent(e);
    }

    /** Fired (via PlayerEntityMixin) whenever a recorded player drops an item stack. */
    public static void recordDrop(ServerPlayerEntity p, ItemStack stack, boolean throwRandomly, boolean retain) {
        Active a = active(p);
        if (a == null || !p.isAlive() || stack.isEmpty()) return; // death drops are not replayed
        syncEquip(p, a);
        NbtCompound e = ev(a, "drop");
        e.put("s", stack.writeNbt(new NbtCompound()));
        e.putBoolean("r", throwRandomly);
        e.putBoolean("o", retain);
        a.rec.addEvent(e);
    }

    public static void recordUseItem(ServerPlayerEntity p, Hand hand) {
        Active a = active(p); if (a == null) return;
        syncEquip(p, a);
        NbtCompound e = ev(a, "use_item");
        e.putInt("hand", handId(hand));
        a.rec.addEvent(e);
    }

    /** kind = "attack" or "use_entity". Entities are matched by type + position on replay (UUIDs differ per world). */
    public static void recordEntity(ServerPlayerEntity p, String kind, Hand hand, Entity target) {
        Active a = active(p); if (a == null) return;
        syncEquip(p, a);
        NbtCompound e = ev(a, kind);
        e.putInt("hand", handId(hand));
        e.putString("e", Registries.ENTITY_TYPE.getId(target.getType()).toString());
        e.putDouble("ex", target.getX()); e.putDouble("ey", target.getY()); e.putDouble("ez", target.getZ());
        a.rec.addEvent(e);
    }

    // ================= playback =================
    /** Spawns up to `count` ghosts, limited by maxConcurrent. Returns how many started. */
    public static int play(MinecraftServer s, Recording rec, int count) {
        if (rec.totalFrames == 0) return 0;
        int started = 0;
        while (started < count && replays.size() < maxConcurrent) {
            Recording.Frame f = frameAt(rec, 0);
            if (f == null) break;
            replays.add(new Replay(rec, spawnDummy(s, rec, f)));
            started++;
        }
        return started;
    }

    private static Recording.Frame frameAt(Recording rec, int tick) {
        try {
            return rec.loadBlock(tick / Recording.BLOCK).frames[tick % Recording.BLOCK];
        } catch (Exception e) {
            TickReplayMod.LOGGER.warn("Could not read recording {}", rec.name, e);
            return null;
        }
    }

    /** Loads the block that contains r.tick and skips events that already ran. */
    private static void loadBlock(Replay r) {
        int bi = r.tick / Recording.BLOCK;
        try {
            Recording.Block b = r.rec.loadBlock(bi);
            r.frames = b.frames;
            r.evs = b.events;
            r.block = bi;
            r.evPos = 0;
            while (r.evPos < r.evs.size() && r.evs.get(r.evPos).getInt("t") < r.tick) r.evPos++;
            r.header = b.headerEquip;
        } catch (Exception e) {
            TickReplayMod.LOGGER.warn("Could not read block {} of {}", bi, r.rec.name, e);
            r.frames = null;
        }
    }

    /** Starts a ghost in the middle of its run (used when re-entering a saved world). */
    public static boolean playFrom(MinecraftServer s, Recording rec, int tick) {
        if (tick >= rec.totalFrames || replays.size() >= maxConcurrent) return false;
        Recording.Frame f = frameAt(rec, tick);
        if (f == null) return false;
        ServerPlayerEntity d = spawnDummy(s, rec, f);
        Replay r = new Replay(rec, d);
        r.tick = tick;
        loadBlock(r);
        if (r.frames == null) { removeDummy(d); return false; }
        if (r.header != null) runEvent(d, r.header);            // equipment at the start of this block
        for (int j = 0; j < r.evPos; j++) {                      // equipment changes before `tick` in this block
            if ("equip".equals(r.evs.get(j).getString("k"))) runEvent(d, r.evs.get(j));
        }
        replays.add(r);
        return true;
    }

    public static int stopAll() {
        int n = replays.size();
        for (Replay r : new ArrayList<>(replays)) removeDummy(r.dummy);
        replays.clear();
        return n;
    }

    private static ServerPlayerEntity spawnDummy(MinecraftServer s, Recording rec, Recording.Frame f) {
        ServerWorld world = s.getWorld(RegistryKey.of(RegistryKeys.WORLD, new Identifier(rec.dimension)));
        if (world == null) world = s.getOverworld();

        String nm = rec.playerName.isEmpty() ? "rp_" + (counter++ % 100000) : rec.playerName;
        GameProfile profile = new GameProfile(UUID.randomUUID(), nm);
        GHOST_IDS.add(profile.getId());
        if (!rec.texValue.isEmpty()) {
            profile.getProperties().put("textures",
                    new Property("textures", rec.texValue, rec.texSig.isEmpty() ? null : rec.texSig));
        }
        ServerPlayerEntity dummy = new ServerPlayerEntity(s, world, profile);
        dummy.addCommandTag(GHOST_TAG); // before connect, so the JOIN hook can skip it
        s.getPlayerManager().onPlayerConnect(new FakeConnection(), dummy);
        dummy.teleport(world, f.x(), f.y(), f.z(), f.yaw(), f.pitch());
        dummy.setInvulnerable(true);
        dummy.setNoGravity(true);
        return dummy;
    }

    private static void removeDummy(ServerPlayerEntity d) {
        if (d.networkHandler == null || d.isRemoved()) return;
        MinecraftServer s = d.getServer();
        // Same steps as a normal logout, minus the "host left -> stop the server" check, which
        // matches by NAME and would fire for a ghost that shares the host's name.
        s.getPlayerManager().broadcast(
                Text.translatable("multiplayer.player.left", d.getDisplayName()).formatted(Formatting.YELLOW), false);
        d.onDisconnect();
        s.getPlayerManager().remove(d);
        GHOST_IDS.remove(d.getUuid());
    }

    private static void apply(ServerPlayerEntity d, Recording.Frame f) {
        d.refreshPositionAndAngles(f.x(), f.y(), f.z(), f.yaw(), f.pitch());
        d.setHeadYaw(f.headYaw());
        d.setBodyYaw(f.yaw());
        d.setVelocity(Vec3d.ZERO);
        d.fallDistance = 0;
        d.setSneaking(f.has(Recording.SNEAK));
        d.setSprinting(f.has(Recording.SPRINT));
        d.setOnGround(f.has(Recording.GROUND));
        d.getInventory().selectedSlot = f.slot();
        if (!f.has(Recording.USING) && d.isUsingItem()) d.stopUsingItem();
        if (f.has(Recording.SWING) && !d.handSwinging) d.swingHand(Hand.MAIN_HAND, true);
    }

    private static Entity find(ServerPlayerEntity d, NbtCompound e) {
        String type = e.getString("e");
        double x = e.getDouble("ex"), y = e.getDouble("ey"), z = e.getDouble("ez");
        Box box = new Box(x - 4, y - 4, z - 4, x + 4, y + 4, z + 4);
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity c : d.getServerWorld().getOtherEntities(d, box,
                en -> en.isAlive() && Registries.ENTITY_TYPE.getId(en.getType()).toString().equals(type))) {
            double dd = c.squaredDistanceTo(x, y, z);
            if (dd < bestD) { bestD = dd; best = c; }
        }
        return best;
    }

    /** Re-performs a recorded action through the normal server code. Skips it if the world no longer matches. */
    private static void runEvent(ServerPlayerEntity d, NbtCompound e) {
        ServerWorld w = d.getServerWorld();
        Hand hand = e.getInt("hand") == 0 ? Hand.MAIN_HAND : Hand.OFF_HAND;
        switch (e.getString("k")) {
            case "equip" -> {
                for (int i = 0; i < 6; i++) d.equipStack(SLOTS[i], ItemStack.fromNbt(e.getCompound(KEYS[i])));
            }
            case "break" -> {
                BlockPos pos = new BlockPos(e.getInt("x"), e.getInt("y"), e.getInt("z"));
                String id = Registries.BLOCK.getId(w.getBlockState(pos).getBlock()).toString();
                if (id.equals(e.getString("b"))) d.interactionManager.tryBreakBlock(pos);
            }
            case "use_block" -> {
                // Ghosts must never sleep (they'd count toward skipping the night / set spawn points).
                if (w.getBlockState(new BlockPos(e.getInt("x"), e.getInt("y"), e.getInt("z"))).getBlock() instanceof BedBlock) return;
                BlockHitResult hit = new BlockHitResult(
                        new Vec3d(e.getDouble("hx"), e.getDouble("hy"), e.getDouble("hz")),
                        Direction.byId(e.getInt("side")),
                        new BlockPos(e.getInt("x"), e.getInt("y"), e.getInt("z")), e.getBoolean("in"));
                // Block items are placed by the separate "place" event, so here only the clicked block reacts.
                Item recorded = Registries.ITEM.get(new Identifier(e.getString("i")));
                ItemStack used = recorded instanceof BlockItem ? ItemStack.EMPTY : d.getStackInHand(hand);
                d.interactionManager.interactBlock(d, w, used, hand, hit);
                if (d.currentScreenHandler != d.playerScreenHandler) d.closeHandledScreen();
            }
            case "place" -> {
                BlockPos pos = new BlockPos(e.getInt("x"), e.getInt("y"), e.getInt("z"));
                BlockState state = NbtHelper.toBlockState(Registries.BLOCK.getReadOnlyWrapper(), e.getCompound("s"));
                BlockState cur = w.getBlockState(pos);
                if (cur.isAir() || cur.isReplaceable()) {   // skip if the world drifted and something solid is there
                    w.setBlockState(pos, state, 11);
                    Item item = Registries.ITEM.get(new Identifier(e.getString("i")));
                    state.getBlock().onPlaced(w, pos, state, d, new ItemStack(item));
                    BlockSoundGroup sg = state.getSoundGroup();
                    w.playSound(null, pos, sg.getPlaceSound(), SoundCategory.BLOCKS, (sg.getVolume() + 1.0f) / 2.0f, sg.getPitch() * 0.8f);
                    d.swingHand(hand, true);
                    ItemStack held = d.getStackInHand(hand);   // inventory removal is best-effort only
                    if (held.isOf(item)) held.decrement(1);
                }
            }
            case "drop" -> {
                ItemStack st = ItemStack.fromNbt(e.getCompound("s"));
                if (!st.isEmpty()) d.dropItem(st, e.getBoolean("r"), e.getBoolean("o"));
            }
            case "chat" -> {
                String m = e.getString("m");
                if (!m.isEmpty()) {
                    d.getServer().getPlayerManager().broadcast(SignedMessage.ofUnsigned(m), d,
                            MessageType.params(MessageType.CHAT, d));
                }
            }
            case "use_item" -> d.interactionManager.interactItem(d, w, d.getStackInHand(hand), hand);
            case "attack" -> {
                Entity t = find(d, e);
                if (t != null) d.attack(t);
            }
            case "use_entity" -> {
                Entity t = find(d, e);
                if (t != null) d.interact(t, hand);
            }
            default -> {}
        }
    }

    /** Called once at the end of every server tick. */
    public static void tick(MinecraftServer server) {
        for (Map.Entry<UUID, Active> en : recording.entrySet()) {
            Active a = en.getValue();
            if (a.ended) continue;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(en.getKey());
            if (p == null) continue;
            syncEquip(p, a);
            a.rec.addFrame(Recording.Frame.capture(p));
        }

        Iterator<Replay> it = replays.iterator();
        while (it.hasNext()) {
            Replay r = it.next();
            ServerPlayerEntity d = r.dummy;
            if (d.isRemoved() || d.networkHandler == null) { GHOST_IDS.remove(d.getUuid()); it.remove(); continue; }
            if (r.tick >= r.rec.totalFrames) { removeDummy(d); it.remove(); continue; }
            try {
                if (r.block != r.tick / Recording.BLOCK) loadBlock(r);
                if (r.frames == null) { removeDummy(d); it.remove(); continue; } // block missing/unreadable
                while (r.evPos < r.evs.size() && r.evs.get(r.evPos).getInt("t") <= r.tick) runEvent(d, r.evs.get(r.evPos++));
                if (d.hasVehicle()) d.stopRiding(); // ghosts can't steer boats/horses; just follow the recorded path
                d.playerTick(); // fake players get no packets, so drive pickups/cooldowns/item use ourselves
                apply(d, r.frames[r.tick - r.block * Recording.BLOCK]);
            } catch (Exception ex) {
                TickReplayMod.LOGGER.warn("Replay step failed", ex);
            }
            r.tick++;
        }
    }

    public static void onStop() { recording.clear(); replays.clear(); cache.clear(); GHOST_IDS.clear(); }
}
