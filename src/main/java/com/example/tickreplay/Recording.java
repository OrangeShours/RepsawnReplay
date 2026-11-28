package com.example.tickreplay;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * One run, stored on disk in blocks of BLOCK ticks (default 1 minute). Only the block currently being
 * written (or played back) is held in memory, so a run can be hours long at no memory cost.
 *
 * Folder layout:  meta.dat, b0.blk, b1.blk, ...  (and partial.blk while a run is paused mid-block)
 */
public class Recording {
    public static final int BLOCK = 1200;
    public static final int SNEAK = 1, SPRINT = 2, SWING = 4, GROUND = 8, USING = 16;

    public record Frame(double x, double y, double z, float yaw, float pitch, float headYaw, byte flags, byte slot) {
        public static Frame capture(ServerPlayerEntity p) {
            int f = 0;
            if (p.isSneaking()) f |= SNEAK;
            if (p.isSprinting()) f |= SPRINT;
            if (p.handSwinging) f |= SWING;
            if (p.isOnGround()) f |= GROUND;
            if (p.isUsingItem()) f |= USING;
            return new Frame(p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch(),
                    p.getHeadYaw(), (byte) f, (byte) p.getInventory().selectedSlot);
        }
        public boolean has(int flag) { return (flags & flag) != 0; }
    }

    /** One loaded block: frames for ticks [index*BLOCK, ...), the events in that range, and the equipment state at its start. */
    public static final class Block {
        public Frame[] frames;
        public List<NbtCompound> events;
        public NbtCompound headerEquip;
    }

    public String name = "";
    public String dimension = "minecraft:overworld";
    /** Who recorded this (ghosts copy the name and skin). Empty skin = default skin. */
    public String playerName = "", texValue = "", texSig = "";
    public Path dir;
    /** Total ticks recorded so far (also the index of the next frame). */
    public int totalFrames;

    private int blocks;                       // block files written so far
    private List<Frame> buf = new ArrayList<>();
    private List<NbtCompound> evBuf = new ArrayList<>();
    private NbtCompound headerEquip, lastEquip;
    private boolean finished;

    // ---------- writing ----------
    public static Recording create(Path dir, String name) {
        try { deleteTree(dir); } catch (IOException e) { TickReplayMod.LOGGER.warn("Could not clear {}", dir, e); }
        Recording r = new Recording();
        r.dir = dir;
        r.name = name;
        return r;
    }

    public void addFrame(Frame f) {
        buf.add(f);
        totalFrames++;
        if (buf.size() >= BLOCK) flush();
    }

    /** Events carry "t" = tick index (the frame about to be captured) and "k" = kind. */
    public void addEvent(NbtCompound e) {
        evBuf.add(e);
        if ("equip".equals(e.getString("k"))) lastEquip = e;
    }

    private void flush() {
        try {
            Files.createDirectories(dir);
            writeBlock(dir.resolve("b" + blocks + ".blk"), buf, evBuf, headerEquip);
        } catch (IOException ex) {
            TickReplayMod.LOGGER.error("Could not write recording block", ex);
        }
        blocks++;
        buf = new ArrayList<>();
        evBuf = new ArrayList<>();
        headerEquip = lastEquip;
    }

    /** Ends the run: writes the last partial block and the metadata. */
    public void finish() {
        if (finished) return;
        if (!buf.isEmpty()) flush();
        try { writeMeta(); } catch (IOException ex) { TickReplayMod.LOGGER.error("Could not write recording meta", ex); }
        finished = true;
    }

    /** Pauses an unfinished run (world closed) so it can be resumed later. */
    public void savePartial() throws IOException {
        Files.createDirectories(dir);
        writeBlock(dir.resolve("partial.blk"), buf, evBuf, headerEquip);
        writeMeta();
    }

    private void writeMeta() throws IOException {
        Files.createDirectories(dir);
        NbtCompound n = new NbtCompound();
        n.putString("name", name);
        n.putString("dim", dimension);
        n.putString("player", playerName);
        n.putString("tv", texValue);
        n.putString("ts", texSig);
        n.putInt("frames", totalFrames);
        n.putInt("blocks", blocks);
        NbtIo.writeCompressed(n, dir.resolve("meta.dat").toFile());
    }

    // ---------- reading ----------
    /** Opens a finished run (only metadata is loaded). */
    public static Recording open(Path dir) throws IOException {
        NbtCompound n = NbtIo.readCompressed(dir.resolve("meta.dat").toFile());
        Recording r = new Recording();
        r.dir = dir;
        r.name = n.getString("name");
        r.dimension = n.getString("dim");
        r.playerName = n.getString("player");
        r.texValue = n.getString("tv");
        r.texSig = n.getString("ts");
        r.totalFrames = n.getInt("frames");
        r.blocks = n.getInt("blocks");
        r.finished = true;
        return r;
    }

    /** Re-opens a paused run for recording again. */
    public static Recording resume(Path dir) throws IOException {
        Recording r = open(dir);
        r.finished = false;
        Path partial = dir.resolve("partial.blk");
        if (Files.exists(partial)) {
            Block b = readBlock(partial);
            r.buf = new ArrayList<>(Arrays.asList(b.frames));
            r.evBuf = new ArrayList<>(b.events);
            r.headerEquip = b.headerEquip;
            r.lastEquip = b.headerEquip;
            for (NbtCompound e : r.evBuf) if ("equip".equals(e.getString("k"))) r.lastEquip = e;
            Files.delete(partial);
        }
        return r;
    }

    public Block loadBlock(int index) throws IOException {
        return readBlock(dir.resolve("b" + index + ".blk"));
    }

    // ---------- block file format ----------
    private static void writeBlock(Path file, List<Frame> frames, List<NbtCompound> events, NbtCompound header) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(frames.size());
            for (Frame f : frames) {
                out.writeDouble(f.x()); out.writeDouble(f.y()); out.writeDouble(f.z());
                out.writeFloat(f.yaw()); out.writeFloat(f.pitch()); out.writeFloat(f.headYaw());
                out.writeByte(f.flags()); out.writeByte(f.slot());
            }
            out.writeInt(events.size());
            for (NbtCompound e : events) NbtIo.write(e, out);
            out.writeBoolean(header != null);
            if (header != null) NbtIo.write(header, out);
        }
    }

    private static Block readBlock(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            Block b = new Block();
            int n = in.readInt();
            b.frames = new Frame[n];
            for (int i = 0; i < n; i++) {
                b.frames[i] = new Frame(in.readDouble(), in.readDouble(), in.readDouble(),
                        in.readFloat(), in.readFloat(), in.readFloat(), in.readByte(), in.readByte());
            }
            int m = in.readInt();
            b.events = new ArrayList<>(m);
            for (int i = 0; i < m; i++) b.events.add(NbtIo.read(in));
            b.headerEquip = in.readBoolean() ? NbtIo.read(in) : null;
            return b;
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
