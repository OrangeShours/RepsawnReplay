package com.example.tickreplay;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;

/** Per-tick player state (frames) plus world-interaction events, both indexed by tick. */
public class Recording {
    public static final int VERSION = 3;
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

    public String name = "";
    public String dimension = "minecraft:overworld";
    /** Who recorded this (the ghost copies the name and skin). Empty skin = default skin. */
    public String playerName = "", texValue = "", texSig = "";
    public final List<Frame> frames = new ArrayList<>();
    /** Each event has "t" (tick index) and "k" (kind), plus kind-specific fields. */
    public final List<NbtCompound> events = new ArrayList<>();

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(VERSION);
            out.writeUTF(dimension);
            out.writeUTF(playerName); out.writeUTF(texValue); out.writeUTF(texSig);
            out.writeInt(frames.size());
            for (Frame f : frames) {
                out.writeDouble(f.x()); out.writeDouble(f.y()); out.writeDouble(f.z());
                out.writeFloat(f.yaw()); out.writeFloat(f.pitch()); out.writeFloat(f.headYaw());
                out.writeByte(f.flags()); out.writeByte(f.slot());
            }
            out.writeInt(events.size());
            for (NbtCompound e : events) NbtIo.write(e, out);
        }
    }

    public static Recording load(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int version = in.readInt();
            if (version != VERSION) throw new IOException("Unsupported recording version " + version);
            Recording r = new Recording();
            r.dimension = in.readUTF();
            r.playerName = in.readUTF(); r.texValue = in.readUTF(); r.texSig = in.readUTF();
            int n = in.readInt();
            for (int i = 0; i < n; i++) {
                r.frames.add(new Frame(in.readDouble(), in.readDouble(), in.readDouble(),
                        in.readFloat(), in.readFloat(), in.readFloat(), in.readByte(), in.readByte()));
            }
            int m = in.readInt();
            for (int i = 0; i < m; i++) r.events.add(NbtIo.read(in));
            return r;
        }
    }
}
