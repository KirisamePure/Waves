package dev.kirisame.waves.iris;

import dev.kirisame.waves.WavesClient;
import dev.kirisame.waves.math.CoastField;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.WaveMath;
import dev.kirisame.waves.render.RunupMesh;
import dev.kirisame.waves.render.RunupSurface;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Util;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

/**
 * Coastline around the player. Chunks are scanned once when they load and re-read in rotation, a few per tick;
 * distances, the shoreline mesh and spray contacts are then built off the client thread and swapped in together.
 */
public final class ShoreField {
    public static final int SIZE = CoastField.SIZE;
    private static final int CHUNKS = SIZE / 16;
    /** Chunks within this range feed the shoreline sheet, so they also carry tint and light. */
    private static final int NEAR = 5;
    /** The mesh is rebuilt after the player has moved this far, the distance window after RECENTER. */
    private static final double MESH_STEP = 8;
    private static final int RECENTER = 24, REBUILD_TICKS = 10, APPEARANCE_TICKS = 40;
    private static final long SCAN_NANOS = 500_000;
    private static final double CONTACT_RADIUS = 28;

    private static final Long2ObjectOpenHashMap<ShoreChunk> chunks = new Long2ObjectOpenHashMap<>();
    /** Chunk offsets of the window, closest first. The first NEAR_COUNT cover the shoreline sheet. */
    private static final int[][] OFFSETS = new int[CHUNKS * CHUNKS][];
    private static final int NEAR_COUNT = (2 * NEAR + 1) * (2 * NEAR + 1), INNER_COUNT = 9;
    static {
        int n = 0;
        for (int z = -CHUNKS / 2; z < CHUNKS / 2; z++) for (int x = -CHUNKS / 2; x < CHUNKS / 2; x++) OFFSETS[n++] = new int[]{x, z};
        Arrays.sort(OFFSETS, java.util.Comparator.<int[]>comparingInt(o -> Math.max(Math.abs(o[0]), Math.abs(o[1])))
                .thenComparingInt(o -> o[0] * o[0] + o[1] * o[1]));
    }

    private static CoastField field;
    private static CompletableFuture<Result> pending;
    private static boolean fieldDirty, meshDirty, appearanceDirty, failed;
    private static long lastBuild;
    private static int scanLevel, meshSettings, playerChunkX, playerChunkZ, loadCursor, innerCursor, nearCursor, farCursor;
    private static int texture;
    private static double centerX, centerZ;
    private static long ticks, impactCount;
    private static int contactCursor;
    private static final List<Contact> contacts = new ArrayList<>();

    private ShoreField() {}

    public static void reset() {
        // A build still running belongs to the old world; dropping the reference discards its result.
        pending = null;
        field = null;
        chunks.clear();
        fieldDirty = meshDirty = appearanceDirty = false;
        loadCursor = innerCursor = nearCursor = farCursor = 0;
        lastBuild = -REBUILD_TICKS;
        contacts.clear();
        impactCount = 0;
        ticks = 0;
        dev.kirisame.waves.particle.SurfSound.reset();
        dev.kirisame.waves.particle.ShoreSpray.reset();
        dev.kirisame.waves.particle.StormWind.reset();
        RunupSurface.reset();
    }

    public static void tick(MinecraftClient client) {
        if (client.world == null || client.player == null) return;
        ticks++;
        scan(client.world, client.player.getBlockX() >> 4, client.player.getBlockZ() >> 4);
        if (pending != null && pending.isDone()) {
            var done = pending; pending = null;
            try { apply(done.join()); }
            catch (java.util.concurrent.CompletionException e) {
                if (!failed) WavesClient.LOGGER.error("Could not build the shoreline", e.getCause());
                failed = true;
            }
        }
        if (pending == null) schedule(client);
        emitImpacts(client);
    }

    private static void scan(ClientWorld world, int chunkX, int chunkZ) {
        int sea = (int) Math.round(WavesClient.config.seaLevel);
        if (sea != scanLevel) { scanLevel = sea; chunks.clear(); fieldDirty = meshDirty = true; loadCursor = 0; }
        if (chunkX != playerChunkX || chunkZ != playerChunkZ) {
            playerChunkX = chunkX; playerChunkZ = chunkZ; loadCursor = 0;
            chunks.values().removeIf(c -> Math.max(Math.abs(c.source.getPos().x - chunkX), Math.abs(c.source.getPos().z - chunkZ)) > CHUNKS / 2 + 3);
        }
        // New chunks first, closest to farthest, within a time budget.
        long deadline = System.nanoTime() + SCAN_NANOS;
        for (int i = 0; i < 128; i++) {
            visit(world, loadCursor, false);
            loadCursor = (loadCursor + 1) % OFFSETS.length;
            if (System.nanoTime() > deadline) break;
        }
        // Then look for changed blocks: next to the player within half a second, elsewhere at leisure.
        visit(world, innerCursor++ % INNER_COUNT, true);
        for (int i = 0; i < 2; i++) visit(world, INNER_COUNT + nearCursor++ % (NEAR_COUNT - INNER_COUNT), true);
        visit(world, NEAR_COUNT + farCursor++ % (OFFSETS.length - NEAR_COUNT), true);
    }

    private static void visit(ClientWorld world, int offset, boolean refresh) {
        int x = playerChunkX + OFFSETS[offset][0], z = playerChunkZ + OFFSETS[offset][1];
        long key = ChunkPos.toLong(x, z);
        var old = chunks.get(key);
        boolean detailed = offset < NEAR_COUNT;
        if (!(world.getChunkManager().getChunk(x, z, ChunkStatus.FULL, false) instanceof WorldChunk chunk)) {
            if (old != null) { chunks.remove(key); fieldDirty |= old.coastal; meshDirty |= detailed; }
            return;
        }
        if (!refresh && old != null && old.source == chunk && (!detailed || old.color != null)) return;
        var next = ShoreChunk.scan(world, chunk, scanLevel, detailed);
        chunks.put(key, next);
        if (old == null || !old.sameShape(next)) {
            fieldDirty |= next.coastal || old != null && old.coastal;
            meshDirty |= detailed;
        } else if (detailed && !old.sameAppearance(next)) appearanceDirty = true;
    }

    private record Column(double x, double z, int nx, int nz) {}
    private record Result(CoastField field, short[] texels, RunupMesh mesh, List<Column> contacts) {}

    private static void schedule(MinecraftClient client) {
        var c = WavesClient.config;
        if (ticks - lastBuild < REBUILD_TICKS) return;
        double px = client.player.getX(), pz = client.player.getZ();
        int settings = java.util.Objects.hash(c.runupEnabled, c.runupReach, c.seaLevel, IrisBridge.shadersEnabled());
        if (settings != meshSettings) { meshSettings = settings; meshDirty = true; }
        boolean moved = Math.hypot(px - centerX, pz - centerZ) > MESH_STEP;
        boolean recenter = field == null || Math.max(Math.abs(px - field.originX - SIZE / 2), Math.abs(pz - field.originZ - SIZE / 2)) > RECENTER;
        if (!recenter && !fieldDirty && !meshDirty && !moved && !(appearanceDirty && ticks - lastBuild >= APPEARANCE_TICKS)) return;
        boolean newField = recenter || fieldDirty;
        int originX = !recenter ? field.originX : (Math.floorDiv((int) Math.floor(px) + 8, 16) - CHUNKS / 2) * 16;
        int originZ = !recenter ? field.originZ : (Math.floorDiv((int) Math.floor(pz) + 8, 16) - CHUNKS / 2) * 16;
        fieldDirty = meshDirty = appearanceDirty = false;
        lastBuild = ticks; centerX = px; centerZ = pz;
        // Scans are immutable, so the snapshot is only a grid of references.
        var window = new ShoreChunk[CHUNKS * CHUNKS];
        for (int i = 0; i < window.length; i++) window[i] = chunks.get(ChunkPos.toLong((originX >> 4) + i % CHUNKS, (originZ >> 4) + i / CHUNKS));
        var current = field; var previous = RunupSurface.mesh();
        var meshInput = c.runupEnabled ? new RunupMesh.Settings(c.seaLevel, c.runupReach, IrisBridge.shadersEnabled()) : null;
        pending = CompletableFuture.supplyAsync(() -> build(window, originX, originZ, px, pz, newField ? null : current, meshInput, previous), Util.getMainWorkerExecutor());
    }

    /** Background thread. Touches only its arguments. */
    private static Result build(ShoreChunk[] window, int originX, int originZ, double px, double pz, CoastField current,
                                RunupMesh.Settings settings, RunupMesh previous) {
        short[] texels = null;
        if (current == null) {
            boolean[] solid = new boolean[SIZE * SIZE], low = new boolean[SIZE * SIZE];
            for (int c = 0; c < window.length; c++) {
                if (window[c] == null || !window[c].coastal) continue;
                int start = c / CHUNKS * 16 * SIZE + c % CHUNKS * 16;
                for (int i = 0; i < 256; i++) {
                    int flags = window[c].flags[i], at = start + (i >> 4) * SIZE + (i & 15);
                    solid[at] = (flags & ShoreChunk.SOLID) != 0; low[at] = (flags & ShoreChunk.LOW) != 0;
                }
            }
            current = new CoastField(originX, originZ, solid, low);
            texels = current.texels();
        }
        RunupMesh mesh = null;
        if (settings != null) {
            int size = RunupMesh.SIZE, x0 = Math.floorDiv((int) Math.floor(px) + 4, 8) * 8 - size / 2, z0 = Math.floorDiv((int) Math.floor(pz) + 4, 8) * 8 - size / 2;
            boolean[] sea = new boolean[size * size];
            float[] top = new float[size * size];
            int[] color = new int[size * size], light = new int[size * size];
            Arrays.fill(top, Float.POSITIVE_INFINITY);
            for (int i = 0; i < sea.length; i++) {
                int x = x0 + i % size, z = z0 + i / size;
                var chunk = chunkAt(window, originX, originZ, x, z);
                if (chunk == null || chunk.color == null) continue;
                int at = (z & 15) << 4 | x & 15;
                sea[i] = (chunk.flags[at] & ShoreChunk.SEA) != 0; top[i] = chunk.top[at];
                color[i] = chunk.color[at]; light[i] = chunk.light[at];
            }
            mesh = new RunupMesh(new RunupMesh.Terrain(x0, z0, px, pz, sea, top, color, light), settings, current, previous);
        }
        return new Result(current, texels, mesh, findContacts(window, originX, originZ, px, pz));
    }

    private static List<Column> findContacts(ShoreChunk[] window, int originX, int originZ, double px, double pz) {
        var found = new ArrayList<Column>();
        int r = (int) CONTACT_RADIUS;
        for (int z = (int) Math.floor(pz) - r; z <= pz + r; z++) for (int x = (int) Math.floor(px) - r; x <= px + r; x++) {
            var chunk = chunkAt(window, originX, originZ, x, z);
            if (chunk == null) continue;
            int flags = chunk.flags[(z & 15) << 4 | x & 15];
            if ((flags & ShoreChunk.WATER) == 0 || (flags & ShoreChunk.SOLID) != 0) continue;
            double wx = x + .5, wz = z + .5, dx = wx - px, dz = wz - pz;
            if (dx * dx + dz * dz > CONTACT_RADIUS * CONTACT_RADIUS) continue;
            int nx = solidAt(window, originX, originZ, x - 1, z) - solidAt(window, originX, originZ, x + 1, z);
            int nz = solidAt(window, originX, originZ, x, z - 1) - solidAt(window, originX, originZ, x, z + 1);
            if (nx != 0 || nz != 0) found.add(new Column(wx, wz, nx, nz));
        }
        return found;
    }
    private static ShoreChunk chunkAt(ShoreChunk[] window, int originX, int originZ, int x, int z) {
        int cx = x - originX >> 4, cz = z - originZ >> 4;
        return cx < 0 || cz < 0 || cx >= CHUNKS || cz >= CHUNKS ? null : window[cz * CHUNKS + cx];
    }
    private static int solidAt(ShoreChunk[] window, int originX, int originZ, int x, int z) {
        var chunk = chunkAt(window, originX, originZ, x, z);
        return chunk != null && (chunk.flags[(z & 15) << 4 | x & 15] & ShoreChunk.SOLID) != 0 ? 1 : 0;
    }

    private static void apply(Result result) {
        field = result.field;
        if (result.texels != null) upload(result.texels);
        RunupSurface.accept(result.mesh);
        // Keep the cooldowns of contacts that are still there.
        var previous = new java.util.HashMap<Long, Long>();
        for (Contact contact : contacts) previous.put(contact.key(), contact.lastImpact);
        contacts.clear();
        for (Column column : result.contacts) {
            Contact contact = new Contact(column.x, column.z, column.nx, column.nz);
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
        if (field == null || client.player == null) return Double.POSITIVE_INFINITY;
        double nearest = Double.POSITIVE_INFINITY;
        for (Contact contact : contacts) {
            double dx = contact.x - client.player.getX(), dz = contact.z - client.player.getZ();
            double dy = WavesClient.config.seaLevel - client.player.getY();
            nearest = Math.min(nearest, Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        return nearest;
    }

    public static double enabled() { return field != null && WavesClient.config.shorelineEnabled ? 1 : 0; }
    public static double originRelativeX() { return (field == null ? 0 : field.originX) - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().x; }
    public static double originRelativeZ() { return (field == null ? 0 : field.originZ) - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().z; }
    public static boolean ready() { return field != null; }
    public static long impactCount() { return impactCount; }
    public static int contactCount() { return contacts.size(); }

    /** Blocks to the nearest rock at the surface, as the shaders see it. */
    public static double surfaceDistance(double x, double z) { return field == null ? ShoreMath.MAX_DISTANCE : field.solidDistance(x, z); }
    /** Blocks to the nearest ground a crest could overtop. */
    public static double lowDistance(double x, double z) { return field == null ? ShoreMath.MAX_DISTANCE : field.lowDistance(x, z); }
    public static double distanceAt(int x, int z) { return field == null ? ShoreMath.MAX_DISTANCE : field.solidCell(x, z); }

    public static int textureId() {
        if (texture == 0) {
            short[] empty = new short[SIZE * SIZE * 2];
            Arrays.fill(empty, (short) 65535);
            upload(field == null ? empty : field.texels());
        }
        return texture;
    }

    private static void upload(short[] data) {
        int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int unpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        var buffer = MemoryUtil.memAllocShort(data.length);
        try {
            // Minecraft uploads atlases with non-default pixel-store state.
            // A tight client buffer must not inherit its stride or PBO binding.
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            buffer.put(data).flip();
            boolean create = texture == 0;
            if (create) texture = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            if (create) GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RG16, SIZE, SIZE, 0, GL30.GL_RG, GL11.GL_UNSIGNED_SHORT, buffer);
            else GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SIZE, SIZE, GL30.GL_RG, GL11.GL_UNSIGNED_SHORT, buffer);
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
