package dev.kirisame.waves.iris;

import java.util.Arrays;
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.chunk.WorldChunk;

/** Immutable coastline data of one chunk. Read on the client thread once, then shared with the background builder. */
final class ShoreChunk {
    static final byte SOLID = 1, WATER = 2, SEA = 4, LOW = 8;
    /** Identity only: a reloaded chunk is a different object and needs a new scan. */
    final WorldChunk source;
    final byte[] flags = new byte[256];
    final float[] top = new float[256];
    /** Water tint and light, only for chunks close enough for the shoreline sheet. */
    final int[] color, light;
    /** False when the chunk is plain open sea, which cannot change any distance. */
    final boolean coastal;

    private ShoreChunk(ClientWorld world, WorldChunk source, int sea, boolean detailed) {
        this.source = source;
        color = detailed ? new int[256] : null; light = detailed ? new int[256] : null;
        Arrays.fill(top, Float.POSITIVE_INFINITY);
        var pos = new BlockPos.Mutable();
        int startX = source.getPos().getStartX(), startZ = source.getPos().getStartZ(), any = 0;
        for (int i = 0; i < 256; i++) {
            scanColumn(world, pos, startX + (i & 15), startZ + (i >> 4), sea, i);
            any |= flags[i] & (SOLID | LOW);
            if (!detailed) continue;
            pos.set(startX + (i & 15), (int) Math.floor((Float.isFinite(top[i]) ? Math.max(sea, top[i]) : sea) + .1), startZ + (i >> 4));
            color[i] = BiomeColors.getWaterColor(world, pos);
            light[i] = WorldRenderer.getLightmapCoordinates(world, pos);
        }
        coastal = any != 0;
    }
    static ShoreChunk scan(ClientWorld world, WorldChunk source, int sea, boolean detailed) {
        return new ShoreChunk(world, source, sea, detailed);
    }

    boolean sameShape(ShoreChunk other) { return Arrays.equals(flags, other.flags) && Arrays.equals(top, other.top); }
    boolean sameAppearance(ShoreChunk other) { return Arrays.equals(color, other.color) && Arrays.equals(light, other.light); }

    private void scanColumn(ClientWorld world, BlockPos.Mutable pos, int x, int z, int sea, int index) {
        pos.set(x, sea - 1, z);
        int result = source.getFluidState(pos).isIn(FluidTags.WATER) ? WATER : 0;
        // Solids intersecting the surface, plus very shallow rocks, react.
        for (int y = sea - 2; y <= sea; y++) if (!passable(world, pos.setY(y))) { result |= SOLID; break; }
        boolean covered = !passable(world, pos.setY(sea + 6));
        for (int y = sea + 5; y >= sea - 2; y--) {
            var state = source.getBlockState(pos.setY(y));
            if (state.isAir()) { covered = false; continue; }
            var shape = state.getCollisionShape(world, pos);
            if (shape.isEmpty()) { covered = false; continue; }
            if (covered) break;
            if (shape == VoxelShapes.fullCube()) top[index] = y + 1;
            else {
                var boxes = shape.getBoundingBoxes();
                if (boxes.size() == 1) {
                    var box = boxes.getFirst();
                    if (box.minX <= .001 && box.minZ <= .001 && box.maxX >= .999 && box.maxZ >= .999) top[index] = y + (float) box.maxY;
                }
            }
            break;
        }
        if ((result & WATER) != 0 && ((result & SOLID) == 0 || top[index] < sea - .12f)) result |= SEA;
        else {
            // Three solid blocks above the water stop any ordinary crest. Everything lower would show its cut edge.
            for (int y = sea; y <= sea + 2; y++) if (passable(world, pos.setY(y))) { result |= LOW; break; }
        }
        flags[index] = (byte) result;
    }
    private boolean passable(ClientWorld world, BlockPos pos) {
        var state = source.getBlockState(pos);
        return state.isAir() || state.getCollisionShape(world, pos).isEmpty();
    }
}
