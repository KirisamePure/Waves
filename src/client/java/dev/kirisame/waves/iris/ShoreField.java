package dev.kirisame.waves.iris;

import dev.kirisame.waves.WavesClient;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.WaveMath;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

/** Nearby client collision field. Eight rows per tick keep scans off the frame's critical path. */
public final class ShoreField {
    public static final int SIZE = 128;
    private static final int ROWS_PER_TICK = 8;
    private static final boolean[] solid = new boolean[SIZE * SIZE];
    private static final boolean[] water = new boolean[SIZE * SIZE];
    private static float[] distances;
    private static final float[] groundTop = new float[SIZE * SIZE];
    private static final boolean[] runupWater = new boolean[SIZE * SIZE];
    // Inputs of the last completed scan. An unchanged shoreline skips uploads and mesh rebuilds.
    private static final boolean[] lastSolid = new boolean[SIZE * SIZE], lastWater = new boolean[SIZE * SIZE], lastRunup = new boolean[SIZE * SIZE];
    private static final float[] lastTop = new float[SIZE * SIZE];
    private static long lastRebuild;
    private static int lastSettings;
    private static double centerX, centerZ;
    /** The window moves in steps, so walking along a shore does not invalidate it every scan. */
    private static final int WINDOW_STEP = 8;
    private static int originX, originZ, scanX, scanZ, row, scanY;
    private static int texture;
    private static boolean ready;
    private static long ticks, impactCount;
    private static int contactCursor;
    private static final List<Contact> contacts = new ArrayList<>();

    private ShoreField() {}

    public static void reset() {
        ready = false;
        row = 0;
        distances = null;
        contacts.clear();
        impactCount = 0;
        ticks = 0;
        dev.kirisame.waves.particle.SurfSound.reset();
        dev.kirisame.waves.particle.ShoreSpray.reset();
        dev.kirisame.waves.particle.StormWind.reset();
        dev.kirisame.waves.render.RunupSurface.reset();
    }

    public static void tick(MinecraftClient client) {
        if (client.world == null || client.player == null) return;
        ticks++;
        if (row == 0) {
            scanX = Math.floorDiv(client.player.getBlockX() + WINDOW_STEP / 2, WINDOW_STEP) * WINDOW_STEP - SIZE / 2;
            scanZ = Math.floorDiv(client.player.getBlockZ() + WINDOW_STEP / 2, WINDOW_STEP) * WINDOW_STEP - SIZE / 2;
            scanY = (int) Math.round(WavesClient.config.seaLevel);
            Arrays.fill(solid, false);
            Arrays.fill(water, false);
            Arrays.fill(groundTop, Float.POSITIVE_INFINITY);
            Arrays.fill(runupWater, false);
        }
        BlockPos.Mutable pos = new BlockPos.Mutable();
        int end = Math.min(SIZE, row + ROWS_PER_TICK);
        boolean runup = WavesClient.config.runupEnabled;
        for (int z = row; z < end; z++) {
            WorldChunk chunk = null; int chunkX = Integer.MIN_VALUE;
            for (int x = 0; x < SIZE; x++) {
                int wx = scanX + x, wz = scanZ + z;
                if (wx >> 4 != chunkX) {
                    chunkX = wx >> 4;
                    chunk = client.world.getChunkManager().getChunk(chunkX, wz >> 4, ChunkStatus.FULL, false) instanceof WorldChunk loaded ? loaded : null;
                }
                if (chunk == null) continue;
                scanColumn(client, chunk, pos, wx, wz, z * SIZE + x, runup);
            }
        }
        row = end;
        if (row == SIZE) {
            row = 0;
            finishScan(client);
        }
        emitImpacts(client);
    }

    private static void scanColumn(MinecraftClient client, WorldChunk chunk, BlockPos.Mutable pos, int x, int z, int index, boolean runup) {
        pos.set(x, scanY - 1, z);
        water[index] = chunk.getFluidState(pos).isIn(FluidTags.WATER);
        // Solids intersecting the surface, plus very shallow rocks, react.
        for (int y = scanY - 2; y <= scanY; y++) {
            var state = chunk.getBlockState(pos.setY(y));
            if (!state.isAir() && !state.getCollisionShape(client.world, pos).isEmpty()) { solid[index] = true; break; }
        }
        if (!runup) return;
        boolean covered = !isEmpty(client, chunk, pos.setY(scanY + 6));
        for (int y = scanY + 5; y >= scanY - 2; y--) {
            var state = chunk.getBlockState(pos.setY(y));
            if (state.isAir()) { covered = false; continue; }
            var shape = state.getCollisionShape(client.world, pos);
            if (shape.isEmpty()) { covered = false; continue; }
            if (covered) break;
            if (shape == VoxelShapes.fullCube()) groundTop[index] = y + 1;
            else {
                var boxes = shape.getBoundingBoxes();
                if (boxes.size() == 1) {
                    var box = boxes.getFirst();
                    if (box.minX <= .001 && box.minZ <= .001 && box.maxX >= .999 && box.maxZ >= .999) groundTop[index] = y + (float) box.maxY;
                }
            }
            break;
        }
        runupWater[index] = water[index] && (!solid[index] || groundTop[index] < scanY - .12f);
    }
    private static boolean isEmpty(MinecraftClient client, WorldChunk chunk, BlockPos pos) {
        var state = chunk.getBlockState(pos);
        return state.isAir() || state.getCollisionShape(client.world, pos).isEmpty();
    }

    private static void finishScan(MinecraftClient client) {
        var c = WavesClient.config;
        int settings = java.util.Objects.hash(c.runupEnabled, c.runupReach, c.seaLevel, dev.kirisame.waves.iris.IrisBridge.shadersEnabled());
        double dx = client.player.getX() - centerX, dz = client.player.getZ() - centerZ;
        boolean same = ready && originX == scanX && originZ == scanZ && settings == lastSettings
                && Arrays.equals(solid, lastSolid) && Arrays.equals(water, lastWater);
        boolean sameRunup = same && Arrays.equals(runupWater, lastRunup) && Arrays.equals(groundTop, lastTop);
        // Refresh occasionally for light and biome color, and when the player nears the edge of the detailed area.
        if (sameRunup && dx * dx + dz * dz < 16 && ticks - lastRebuild < 200) return;
        lastRebuild = ticks; lastSettings = settings; centerX = client.player.getX(); centerZ = client.player.getZ();
        System.arraycopy(solid, 0, lastSolid, 0, solid.length); System.arraycopy(water, 0, lastWater, 0, water.length);
        System.arraycopy(runupWater, 0, lastRunup, 0, runupWater.length); System.arraycopy(groundTop, 0, lastTop, 0, groundTop.length);
        if (!same) {
            distances = ShoreMath.distances(solid, SIZE);
            originX = scanX;
            originZ = scanZ;
            upload(distances);
            ready = true;
        }
        rebuildContacts(client);
        dev.kirisame.waves.render.RunupSurface.rebuild(client, groundTop, runupWater, SIZE, originX, originZ);
    }

    private static void rebuildContacts(MinecraftClient client) {
        // Keep recent contacts/cooldowns when the window did not move.
        var previous = new java.util.HashMap<Long, Long>();
        for (Contact contact : contacts) previous.put(contact.key(), contact.lastImpact);
        contacts.clear();
        for (int z = 1; z < SIZE - 1; z++) for (int x = 1; x < SIZE - 1; x++) {
            int i = z * SIZE + x;
            if (!water[i] || solid[i]) continue;
            double wx = originX + x + .5, wz = originZ + z + .5;
            double dx = wx - client.player.getX(), dz = wz - client.player.getZ();
            if (dx * dx + dz * dz > 28 * 28) continue;
            int nx = (solid[i - 1] ? 1 : 0) - (solid[i + 1] ? 1 : 0);
            int nz = (solid[i - SIZE] ? 1 : 0) - (solid[i + SIZE] ? 1 : 0);
            if (nx == 0 && nz == 0) continue;
            Contact contact = new Contact(wx, wz, nx, nz);
            contact.lastImpact = previous.getOrDefault(contact.key(), -100L);
            contacts.add(contact);
        }
        if (contactCursor >= contacts.size()) contactCursor = 0;
    }

    private static void emitImpacts(MinecraftClient client) {
        var c = WavesClient.config;
        double amplitude = WavesClient.amplitude();
        if (!c.shorelineEnabled || !c.splashes || c.speed == 0 || amplitude < .05 || contacts.isEmpty()) return;
        // A crest meets a stretch of coast at once, so most contacts are checked every tick.
        int budget = Math.min(64, contacts.size());
        double time = WavesClient.seconds();
        var now = incoming(time, amplitude); var earlier = incoming(time - .12, amplitude);
        int sprayBudget = 96;
        for (int i = 0; i < budget; i++) {
            Contact contact = contacts.get(contactCursor++ % contacts.size());
            if (ticks - contact.lastImpact < 24) continue;
            double height = now.height(contact.x, contact.z, 0);
            double before = earlier.height(contact.x, contact.z, 0);
            if (height < amplitude * .18 || height - before < amplitude * .035) continue;

            contact.lastImpact = ticks;
            impactCount++;
            double wind = Math.toRadians(c.direction);
            double energy = Math.max(.25, -(Math.cos(wind) * contact.nx + Math.sin(wind) * contact.nz));
            double y = c.seaLevel - .111111 + Math.max(0, height) * .2;
            // The normal points out of the rock: launch spray upwards and back towards open water.
            if (!c.splashes || c.splashDensity <= 0) continue;
            double normalLength = Math.hypot(contact.nx, contact.nz);
            double nx = contact.nx / normalLength, nz = contact.nz / normalLength;
            int count = Math.min(sprayBudget, Math.min(40, (int) ((10 + amplitude * energy * 16) * c.splashDensity)));
            sprayBudget -= count;
            for (int n = 0; n < count; n++) {
                // Most drops stay low and fan out; a few are thrown high, so a burst reads as one breaking crest.
                double lift = client.world.random.nextDouble(); lift *= lift;
                double spread = client.world.random.nextDouble() - .5;
                double x = contact.x - nz * spread * 1.6;
                double z = contact.z + nx * spread * 1.6;
                double launch = (.12 + Math.sqrt(amplitude) * .09) * c.splashHeight;
                double outward = (.10 + amplitude * .06) * (1.5 - lift) * (.5 + client.world.random.nextDouble() * .6);
                double vx = nx * outward - nz * spread * .32;
                double vz = nz * outward + nx * spread * .32;
                double vy = launch * (.5 + lift * .95);
                dev.kirisame.waves.particle.ShoreSpray.emit(client, x, y + .05, z, vx, vy, vz);
            }
        }
    }

    private static WaveMath.Sampler incoming(double time, double amplitude) {
        var c = WavesClient.config;
        return new WaveMath.Sampler(time, amplitude, c.wavelength, c.direction, c.speed, c.sharpness, c.irregularity);
    }

    public static double nearestContactDistance(MinecraftClient client) {
        if (!ready || client.player == null) return Double.POSITIVE_INFINITY;
        double nearest = Double.POSITIVE_INFINITY;
        for (Contact contact : contacts) {
            double dx = contact.x - client.player.getX(), dz = contact.z - client.player.getZ();
            double dy = WavesClient.config.seaLevel - client.player.getY();
            nearest = Math.min(nearest, Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        return nearest;
    }

    public static double enabled() { return ready && WavesClient.config.shorelineEnabled ? 1 : 0; }
    public static double originRelativeX() { return originX - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().x; }
    public static double originRelativeZ() { return originZ - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().z; }
    public static boolean ready() { return ready; }
    public static long impactCount() { return impactCount; }
    public static int contactCount() { return contacts.size(); }

    public static double surfaceDistance(double x, double z) {
        if (!ready || distances == null) return 12;
        double localX = x - originX, localZ = z - originZ;
        double edge = Math.min(Math.min(localX, localZ), Math.min(SIZE - localX, SIZE - localZ));
        if (edge <= 0) return 12;
        double gx = localX - .5, gz = localZ - .5;
        int ix = (int) Math.floor(gx), iz = (int) Math.floor(gz);
        double fx = gx - ix, fz = gz - iz;
        double value = (distanceCell(ix, iz) * (1 - fx) + distanceCell(ix + 1, iz) * fx) * (1 - fz)
                + (distanceCell(ix, iz + 1) * (1 - fx) + distanceCell(ix + 1, iz + 1) * fx) * fz;
        double blend = Math.clamp((edge - 1) / 7, 0, 1);
        blend = blend * blend * (3 - 2 * blend);
        return 12 * (1 - blend) + Math.max(0, value - .5) * blend;
    }
    private static double distanceCell(int x, int z) {
        return distances[Math.clamp(z, 0, SIZE - 1) * SIZE + Math.clamp(x, 0, SIZE - 1)];
    }

    public static double distanceAt(int x, int z) {
        int gx = x - originX, gz = z - originZ;
        if (!ready || gx < 0 || gz < 0 || gx >= SIZE || gz >= SIZE) return ShoreMath.MAX_DISTANCE;
        return distances[gz * SIZE + gx];
    }

    public static int textureId() {
        if (texture == 0) {
            float[] empty = new float[SIZE * SIZE];
            Arrays.fill(empty, ShoreMath.MAX_DISTANCE);
            upload(distances == null ? empty : distances);
        }
        return texture;
    }

    private static void upload(float[] data) {
        int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int unpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        var buffer = MemoryUtil.memAllocFloat(data.length);
        try {
            // Minecraft uploads atlases with non-default pixel-store state.
            // A tight client buffer must not inherit its stride or PBO binding.
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            buffer.put(data).flip();
            if (texture == 0) texture = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, SIZE, SIZE, 0, GL11.GL_RED, GL11.GL_FLOAT, buffer);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, alignment);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, rowLength);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, skipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, skipPixels);
            MemoryUtil.memFree(buffer);
        }
    }

    public static void close() {
        if (texture != 0) GL11.glDeleteTextures(texture);
        texture = 0;
        reset();
    }

    private static final class Contact {
        final double x, z;
        final int nx, nz;
        long lastImpact;
        Contact(double x, double z, int nx, int nz) { this.x = x; this.z = z; this.nx = nx; this.nz = nz; }
        long key() { return ((long) Math.floor(x) << 32) ^ ((long) Math.floor(z) & 0xffffffffL); }
    }
}
