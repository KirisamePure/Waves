package dev.kirisame.waves.render;

import dev.kirisame.waves.WavesClient;
import dev.kirisame.waves.iris.IrisBridge;
import dev.kirisame.waves.iris.ShoreField;
import dev.kirisame.waves.math.RunupFlow;
import dev.kirisame.waves.math.RunupMath;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.SurfaceClip;
import dev.kirisame.waves.math.SwashSolver;
import dev.kirisame.waves.math.WaveMath;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.BufferAllocator;
import net.minecraft.client.util.SpriteIdentifier;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

/**
 * Swash on land: a quarter-block sheet fed by the ocean, foam that travels with it, water spilling off ledges
 * and the damp ground it leaves behind. The flow advances on client ticks and is interpolated when rendered,
 * while the shared ocean edge is evaluated at the exact render time.
 */
public final class RunupSurface {
    private static final int SUB = 4, N = SUB + 1, NODES = N * N;
    // Vertex attributes: position 0..2, then these.
    private static final int DEPTH = 3, NX = 4, NZ = 5, FOAM = 6, APRON = 7, U = 8, V = 9, WET = 10, LOW = 11, ATTRS = 12;
    private static final int TILE_FLOATS = NODES * ATTRS;
    private static final double RADIUS = 36;
    /** Beyond this, blocks without a waterline are drawn at half resolution. */
    private static final float COARSE_DISTANCE = 14;
    private static final int MAX_TILES = 1024, FOAM_LEVELS = 3;
    /** Block atlas sprites repeat every four blocks. */
    private static final int FOAM_PERIOD = 4;
    private static final RenderStateDataKey<Boolean> KEY = RenderStateDataKey.create(() -> "waves:continuous_shore");
    private static final SurfaceMask MASK = new SurfaceMask();

    private static final class Tile {
        final int x, z, color, light;
        final boolean sea, coast;
        final float ground;
        final int[] indices = new int[NODES];
        final float[] ocean = new float[NODES], shore = new float[NODES];
        Tile(int x, int z, boolean sea, boolean coast, float ground, int color, int light) {
            this.x = x; this.z = z; this.sea = sea; this.coast = coast; this.ground = ground; this.color = color; this.light = light;
        }
    }

    private static List<Tile> tiles = List.of();
    private static BufferAllocator allocator;
    private static boolean ready;
    private static int originX, originZ, wetTiles, lastDrawn, seaTiles, connectedNodes;
    private static long drawnQuads;
    private static double frameTime, frameAmplitude;

    // Node index over the scanned window; rebuilt without hashing or boxing.
    private static final int GRID = ShoreField.SIZE * SUB + 1;
    private static int[] nodeGrid = new int[GRID * GRID], previousGrid = new int[GRID * GRID];
    private static int previousOriginX, previousOriginZ;
    private static SwashSolver flow = new SwashSolver(0);
    private static float[] renderHeight = new float[0], renderFoam = new float[0];

    // Ocean mesh corners used by the sea nodes. Each node blends at most three of them.
    private static int[] cornerX = new int[0], cornerZ = new int[0], blendCorner = new int[0], seaNodes = new int[0];
    private static float[] cornerDistance = new float[0], blendWeight = new float[0];
    private static double[] cornerHeight = new double[0];

    // One frame is extracted and drawn at a time, so its storage is reused.
    private static float[] frameNodes = new float[0];
    private static int[] frameColor = new int[0], frameLight = new int[0];
    private static byte[] frameParts = new byte[0];
    private static int frameTiles;
    private static final int PART_WATER = 1, PART_FOAM = 2, PART_WET = 4, PART_SPILL = 8;
    private static final float[][] input = new float[3][ATTRS], work = new float[8][ATTRS];

    private RunupSurface() {}
    public static void reset() {
        tiles = List.of(); ready = false; flow = new SwashSolver(0); seaNodes = new int[0]; frameTiles = 0;
        wetTiles = seaTiles = lastDrawn = connectedNodes = 0; drawnQuads = 0;
    }
    /** Largest gap between the last rendered shoreline and the ocean mesh formula, evaluated on demand. */
    public static double boundaryError() {
        double error = 0; var sampler = sampler(frameTime, frameAmplitude);
        for (int i = 0; i < cornerX.length; i++) {
            int gx = (cornerX[i] - originX) * SUB, gz = (cornerZ[i] - originZ) * SUB;
            if (gx < 0 || gz < 0 || gx >= GRID || gz >= GRID) continue;
            int node = nodeGrid[gz * GRID + gx];
            if (node < 0 || !flow.sea[node]) continue;
            double exact = seaHeight(sampler, cornerX[i], cornerZ[i], ShoreField.surfaceDistance(cornerX[i], cornerZ[i]), frameTime, frameAmplitude);
            error = Math.max(error, Math.abs(exact - renderHeight[node]));
        }
        return error;
    }
    public static int connectedNodes() { return connectedNodes; }
    public static int candidateCount() { return tiles.size(); }
    public static int wetCount() { return wetTiles; }
    public static int seaCount() { return seaTiles; }
    public static long drawnQuads() { return drawnQuads; }
    public static int lastDrawnQuads() { return lastDrawn; }
    public static int textureId() { return MASK.id(); }
    public static double originRelativeX() { return originX - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().x; }
    public static double originRelativeZ() { return originZ - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().z; }
    public static double replacementEnabled() {
        var c = WavesClient.config;
        return ready && c.enabled && c.runupEnabled && WavesClient.amplitude() > 0
                && (!IrisBridge.shadersEnabled() || (IrisBridge.active() && IrisBridge.surfaceReplacementSupported())) ? 1 : 0;
    }

    public static void rebuild(MinecraftClient client, float[] top, boolean[] sea, int size, int ox, int oz) {
        var c = WavesClient.config;
        if (!c.runupEnabled) { reset(); return; }
        var paths = RunupMath.paths(top, sea, size, (float) (c.seaLevel - .111111), 8);
        boolean[] land = new boolean[top.length];
        float[] ocean = new float[top.length];
        for (int i = 0; i < top.length; i++) { land[i] = !sea[i]; ocean[i] = sea[i] ? 1 : 0; }
        float[] shore = ShoreMath.distances(land, size);
        byte[] mask = new byte[top.length];
        double px = client.player.getX(), pz = client.player.getZ();
        // Shader packs shade the ocean themselves, so their surf foam needs a wider band of sea tiles.
        double seaBand = IrisBridge.shadersEnabled() ? 3 : 1.5;
        var candidates = new ArrayList<Integer>();
        for (int i = 0; i < top.length; i++) {
            boolean nearWater = sea[i] && shore[i] <= 3;
            boolean dry = !sea[i] && Float.isFinite(top[i]) && paths.distance()[i] <= c.runupReach + 1;
            if (!nearWater && !dry) continue;
            if (distanceSquared(i, size, ox, oz, px, pz) > RADIUS * RADIUS) continue;
            mask[i] = (byte) 255;
            if (dry || shore[i] <= seaBand) candidates.add(i);
        }
        candidates.sort(Comparator.comparingDouble(i -> distanceSquared(i, size, ox, oz, px, pz)));
        var next = new ArrayList<Tile>();
        for (int i : candidates.subList(0, Math.min(MAX_TILES, candidates.size()))) {
            int x = ox + i % size, z = oz + i / size;
            float ground = Float.isFinite(top[i]) ? top[i] : (float) c.seaLevel - 10;
            BlockPos pos = BlockPos.ofFloored(x, Math.max(c.seaLevel, ground) + .1, z);
            Tile tile = new Tile(x, z, sea[i], sea[i] && shore[i] < 1.5, ground, BiomeColors.getWaterColor(client.world, pos),
                    WorldRenderer.getLightmapCoordinates(client.world, pos));
            for (int n = 0; n < NODES; n++) {
                double gx = (n % N) / (double) SUB, gz = (n / N) / (double) SUB;
                tile.ocean[n] = sample(ocean, size, i % size - .5 + gx, i / size - .5 + gz);
                tile.shore[n] = (float) ShoreField.surfaceDistance(x + gx, z + gz);
            }
            next.add(tile);
        }
        buildGraph(next, ox, oz);
        tiles = next; originX = ox; originZ = oz; seaTiles = 0;
        for (Tile tile : tiles) if (tile.sea) seaTiles++;
        MASK.upload(mask); ready = !tiles.isEmpty();
    }

    private static double distanceSquared(int i, int size, int ox, int oz, double px, double pz) {
        double dx = ox + i % size + .5 - px, dz = oz + i / size + .5 - pz;
        return dx * dx + dz * dz;
    }

    private static void buildGraph(List<Tile> next, int ox, int oz) {
        SwashSolver old = flow;
        int[] swap = previousGrid; previousGrid = nodeGrid; nodeGrid = swap;
        previousOriginX = originX; previousOriginZ = originZ;
        Arrays.fill(nodeGrid, -1);
        int count = 0;
        for (Tile tile : next) for (int n = 0; n < NODES; n++) {
            int cell = ((tile.z - oz) * SUB + n / N) * GRID + (tile.x - ox) * SUB + n % N;
            if (nodeGrid[cell] < 0) nodeGrid[cell] = count++;
            tile.indices[n] = nodeGrid[cell];
        }
        var graph = new SwashSolver(count);
        Arrays.fill(graph.ground, Float.POSITIVE_INFINITY);
        for (Tile tile : next) for (int index : tile.indices) {
            graph.ground[index] = Math.min(graph.ground[index], tile.ground);
            graph.sea[index] |= tile.sea;
        }
        float[] distance = new float[count];
        for (int i = 0; i < count; i++) distance[i] = graph.sea[i] ? 0 : 99;
        int limit = GRID * GRID;
        for (int cell = 0; cell < limit; cell++) {
            int i = nodeGrid[cell];
            if (i < 0) continue;
            relax(distance, i, cell, -1, .25f); relax(distance, i, cell, -GRID, .25f);
            relax(distance, i, cell, -GRID - 1, .35355f); relax(distance, i, cell, -GRID + 1, .35355f);
        }
        double reach = WavesClient.config.runupReach;
        var seas = new ArrayList<Integer>();
        for (int cell = limit - 1; cell >= 0; cell--) {
            int i = nodeGrid[cell];
            if (i < 0) continue;
            relax(distance, i, cell, 1, .25f); relax(distance, i, cell, GRID, .25f);
            relax(distance, i, cell, GRID + 1, .35355f); relax(distance, i, cell, GRID - 1, .35355f);
            int gx = cell % GRID, gz = cell / GRID, x = ox * SUB + gx, z = oz * SUB + gz;
            if (gx + 1 < GRID) graph.right[i] = nodeGrid[cell + 1];
            if (gz + 1 < GRID) graph.down[i] = nodeGrid[cell + GRID];
            // Uneven soaking breaks the reach limit into lobes instead of a line parallel to the blocks.
            double lobe = reach * (.7 + .35 * noise(x / 9.0, z / 9.0));
            graph.sink[i] = (float) (6 * smooth(.6 * lobe, lobe, distance[i]));
            if (graph.sea[i]) seas.add(i);
            int previousX = x - previousOriginX * SUB, previousZ = z - previousOriginZ * SUB;
            if (old.count > 0 && previousX >= 0 && previousZ >= 0 && previousX < GRID && previousZ < GRID) {
                int source = previousGrid[previousZ * GRID + previousX];
                if (source >= 0 && old.sea[source] == graph.sea[i] && old.ground[source] == graph.ground[i]) graph.copyState(i, old, source);
            }
        }
        flow = graph;
        renderHeight = new float[count]; renderFoam = new float[count];
        buildCorners(seas, next, ox, oz);
    }

    private static void relax(float[] distance, int i, int cell, int offset, float cost) {
        int x = cell % GRID, other = cell + offset;
        if (other < 0 || other >= GRID * GRID || Math.abs(other % GRID - x) > 1) return;
        int j = nodeGrid[other];
        if (j >= 0) distance[i] = Math.min(distance[i], distance[j] + cost);
    }

    private static void buildCorners(List<Integer> seas, List<Tile> next, int ox, int oz) {
        int span = ShoreField.SIZE + 2;
        int[] cornerGrid = new int[span * span]; Arrays.fill(cornerGrid, -1);
        seaNodes = new int[seas.size()]; blendCorner = new int[seas.size() * 3]; blendWeight = new float[seas.size() * 3];
        int[] xs = new int[flow.count], zs = new int[flow.count];
        for (Tile tile : next) for (int n = 0; n < NODES; n++) {
            xs[tile.indices[n]] = (tile.x - ox) * SUB + n % N; zs[tile.indices[n]] = (tile.z - oz) * SUB + n / N;
        }
        int[] foundX = new int[seas.size() * 3], foundZ = new int[seas.size() * 3];
        int corners = 0;
        for (int s = 0; s < seas.size(); s++) {
            int node = seaNodes[s] = seas.get(s), ix = xs[node] / SUB, iz = zs[node] / SUB;
            float fx = (xs[node] % SUB) / (float) SUB, fz = (zs[node] % SUB) / (float) SUB;
            // Weights of RunupFlow.triangle, dropping its always-zero fourth corner.
            boolean lower = fx + fz <= 1;
            int[] cx = lower ? new int[]{ix, ix + 1, ix} : new int[]{ix + 1, ix, ix + 1};
            int[] cz = lower ? new int[]{iz, iz, iz + 1} : new int[]{iz + 1, iz + 1, iz};
            float[] w = lower ? new float[]{1 - fx - fz, fx, fz} : new float[]{fx + fz - 1, 1 - fx, 1 - fz};
            for (int k = 0; k < 3; k++) {
                int cell = cz[k] * span + cx[k];
                if (w[k] == 0) { blendCorner[s * 3 + k] = k == 0 ? 0 : blendCorner[s * 3]; continue; }
                if (cornerGrid[cell] < 0) { foundX[corners] = ox + cx[k]; foundZ[corners] = oz + cz[k]; cornerGrid[cell] = corners++; }
                blendCorner[s * 3 + k] = cornerGrid[cell]; blendWeight[s * 3 + k] = w[k];
            }
        }
        cornerX = Arrays.copyOf(foundX, corners); cornerZ = Arrays.copyOf(foundZ, corners);
        cornerDistance = new float[corners]; cornerHeight = new double[corners];
        for (int i = 0; i < corners; i++) cornerDistance[i] = (float) ShoreField.surfaceDistance(cornerX[i], cornerZ[i]);
    }

    private static float sample(float[] grid, int size, double x, double z) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        double fx = x - ix, fz = z - iz;
        return (float) ((cell(grid, size, ix, iz) * (1 - fx) + cell(grid, size, ix + 1, iz) * fx) * (1 - fz)
                + (cell(grid, size, ix, iz + 1) * (1 - fx) + cell(grid, size, ix + 1, iz + 1) * fx) * fz);
    }
    private static float cell(float[] grid, int size, int x, int z) {
        return x < 0 || z < 0 || x >= size || z >= size ? 0 : grid[z * size + x];
    }
    private static double smooth(double a, double b, double v) {
        double t = Math.clamp((v - a) / (b - a), 0, 1); return t * t * (3 - 2 * t);
    }
    private static float smooth(float a, float b, float v) {
        float t = Math.clamp((v - a) / (b - a), 0f, 1f); return t * t * (3 - 2 * t);
    }
    private static double hash(double x, double z) {
        x -= Math.floor(x / 256) * 256; z -= Math.floor(z / 256) * 256;
        double h = Math.sin(x * 127.1 + z * 311.7) * 43758.5453;
        return h - Math.floor(h);
    }
    private static double noise(double x, double z) {
        double ix = Math.floor(x), iz = Math.floor(z), fx = x - ix, fz = z - iz;
        fx = fx * fx * (3 - 2 * fx); fz = fz * fz * (3 - 2 * fz);
        return (hash(ix, iz) * (1 - fx) + hash(ix + 1, iz) * fx) * (1 - fz)
                + (hash(ix, iz + 1) * (1 - fx) + hash(ix + 1, iz + 1) * fx) * fz;
    }

    private static double seaHeight(WaveMath.Sampler sampler, double x, double z, double d, double time, double amplitude) {
        var c = WavesClient.config;
        double h = sampler.height(x, z, 0);
        if (c.shorelineEnabled && amplitude > 0) {
            h = amplitude * ShoreMath.shoal(h / amplitude, d, c.shoreFade);
            double reflected = c.reflection * Math.exp(-d * .45) * smooth(0, .9, d);
            if (reflected > 1e-4) h += amplitude * .22 * reflected * Math.sin(d * 1.7 - time * c.speed * 1.9
                    + .7 * Math.sin(sampler.phase(2, x, z, 0) + sampler.phase(4, x, z, 0)));
        }
        return c.seaLevel - .112111 + h; // Sodium lowers fluid tops by 0.001 before encoding.
    }
    private static WaveMath.Sampler sampler(double time, double amplitude) {
        var c = WavesClient.config;
        return new WaveMath.Sampler(time, amplitude, c.wavelength, c.direction, c.speed, c.sharpness, c.irregularity);
    }
    public static double sampleOceanVertex(double x, double z) {
        double time = WavesClient.seconds(), amplitude = WavesClient.amplitude();
        return seaHeight(sampler(time, amplitude), x, z, ShoreField.surfaceDistance(x, z), time, amplitude);
    }
    private static void updateOcean(double time, double amplitude, float[] target) {
        var sampler = sampler(time, amplitude);
        for (int i = 0; i < cornerX.length; i++)
            cornerHeight[i] = seaHeight(sampler, cornerX[i], cornerZ[i], cornerDistance[i], time, amplitude);
        for (int s = 0, k = 0; s < seaNodes.length; s++, k += 3)
            target[seaNodes[s]] = (float) (cornerHeight[blendCorner[k]] * blendWeight[k]
                    + cornerHeight[blendCorner[k + 1]] * blendWeight[k + 1] + cornerHeight[blendCorner[k + 2]] * blendWeight[k + 2]);
    }

    /** Fixed-rate flow update: cost does not grow with the frame rate. */
    public static void tick() {
        if (replacementEnabled() < .5) {
            Arrays.fill(flow.depth, 0); Arrays.fill(flow.previousDepth, 0); Arrays.fill(flow.wet, 0);
            return;
        }
        updateOcean(WavesClient.tickSeconds(), WavesClient.amplitude(), flow.head);
        flow.beginTick();
        for (int i = 0; i < 2; i++) flow.step((float) SwashSolver.STEP, 1f / SUB, (float) WavesClient.config.runupRetreat);
    }

    static RenderLayer waterLayer() {
        // Block shader vertex alpha can encode ambient occlusion. A free water sheet needs
        // the entity shader transparency contract when a shader pack replaces vanilla programs.
        return IrisBridge.shadersEnabled()
                ? RenderLayer.getEntityTranslucent(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE)
                : RenderLayer.getTranslucentMovingBlock();
    }
    private static Sprite sprite(Identifier id) {
        return MinecraftClient.getInstance().getAtlasManager().getSprite(new SpriteIdentifier(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE, id));
    }
    static Sprite foamPattern() { return sprite(Identifier.of("waves", "block/foam_height")); }

    public static void initialize() {
        WorldRenderEvents.END_EXTRACTION.register(context -> {
            frameTiles = 0; wetTiles = 0; connectedNodes = 0;
            if (replacementEnabled() > .5) {
                var camera = context.camera().getPos(); var frustum = context.frustum();
                extract(camera.x, camera.y, camera.z, context.tickCounter().getTickProgress(false), frustum);
            }
            context.worldState().setData(KEY, frameTiles > 0);
        });
        WorldRenderEvents.END_MAIN.register(context -> {
            lastDrawn = 0;
            if (!Boolean.TRUE.equals(context.worldState().getData(KEY)) || frameTiles == 0) return;
            if (allocator == null) allocator = new BufferAllocator(1048576);
            var layer = waterLayer(); var matrix = context.matrices().peek();
            Sprite water = sprite(Identifier.ofVanilla("block/water_still")), damp = sprite(Identifier.ofVanilla("block/white_concrete"));
            net.caffeinemc.mods.sodium.client.render.texture.SpriteUtil.markSpriteActive(water);
            Sprite[] foam = new Sprite[FOAM_LEVELS];
            for (int i = 0; i < FOAM_LEVELS; i++) foam[i] = sprite(Identifier.of("waves", "block/foam_" + i));
            // Separate, already ordered batches: vanilla's per-quad centroid sort is slower and cannot tell
            // which of two coincident layers belongs on top.
            pass(layer, vertices -> drawDamp(vertices, matrix, damp));
            pass(layer, vertices -> drawWater(vertices, matrix, water));
            pass(layer, vertices -> drawFoam(vertices, matrix, foam));
            drawnQuads += lastDrawn;
        });
    }
    private static void pass(RenderLayer layer, java.util.function.Consumer<VertexConsumer> writer) {
        var builder = new BufferBuilder(allocator, layer.getDrawMode(), layer.getVertexFormat());
        writer.accept(builder);
        var built = builder.endNullable();
        if (built != null) layer.draw(built);
    }

    private static void extract(double cameraX, double cameraY, double cameraZ, float partial, net.minecraft.client.render.Frustum frustum) {
        var c = WavesClient.config;
        double amplitude = WavesClient.amplitude(), base = c.seaLevel - .111111;
        // The shared edge uses the same render time as the terrain uniforms: no tick-lagged shoreline endpoints.
        frameTime = WavesClient.seconds(); frameAmplitude = amplitude;
        updateOcean(frameTime, amplitude, renderHeight);
        for (int i = 0; i < flow.count; i++) {
            if (flow.sea[i]) continue;
            float depth = flow.previousDepth[i] + (flow.depth[i] - flow.previousDepth[i]) * partial;
            // A dry vertex sits slightly below ground, so the clipped waterline moves smoothly between nodes.
            renderHeight[i] = flow.ground[i] + (depth > .001f ? depth : -.03f);
            renderFoam[i] = flow.previousFoam[i] + (flow.foam[i] - flow.previousFoam[i]) * partial;
            if (depth > .001f) connectedNodes++;
        }
        if (frameColor.length < tiles.size()) {
            frameColor = new int[tiles.size()]; frameLight = new int[tiles.size()]; frameParts = new byte[tiles.size()];
            frameNodes = new float[tiles.size() * TILE_FLOATS];
        }
        boolean shaderPack = IrisBridge.shadersEnabled();
        float storm = (float) smooth(.2, 1.3, amplitude), strength = (float) c.foam;
        float[] height = new float[NODES], low = new float[NODES];
        for (Tile tile : tiles) {
            boolean wet = false;
            if (!tile.sea) {
                for (int index : tile.indices) if (!flow.sea[index] && renderHeight[index] > tile.ground + .001f) { wet = true; break; }
                if (wet) wetTiles++;
            }
            if (!frustum.isVisible(new Box(tile.x, Math.min(tile.ground, base - 2), tile.z, tile.x + 1, Math.max(tile.ground + 1.5, base + amplitude * 1.6), tile.z + 1))) continue;
            int start = frameTiles * TILE_FLOATS, parts = 0;
            for (int i = 0; i < NODES; i++) {
                int index = tile.indices[i];
                float y = renderHeight[index];
                low[i] = y;
                if (!tile.sea) {
                    // Water leaving a higher tile reaches the lip of the block, then falls to the lower surface.
                    if (y < tile.ground && (flow.sea[index] || flow.ground[index] < tile.ground - .01f)) {
                        int inner = tile.indices[inward(i)];
                        float layer = renderHeight[inner] - tile.ground;
                        if (!flow.sea[inner] && layer > .004f) { y = tile.ground + layer * .7f; parts |= PART_SPILL; }
                    }
                }
                height[i] = y;
            }
            for (int i = 0; i < NODES; i++) {
                int o = start + i * ATTRS, index = tile.indices[i];
                float apron = tile.sea ? (tile.coast ? 1 - smooth(.5f, 1f, tile.ocean[i]) : 0) : 1;
                float depth = tile.sea ? Math.max(0, height[i] - tile.ground) : height[i] - tile.ground;
                int left = i % N > 0 ? i - 1 : i, right = i % N < SUB ? i + 1 : i;
                int back = i / N > 0 ? i - N : i, front = i / N < SUB ? i + N : i;
                frameNodes[o] = (float) (tile.x + (i % N) / (double) SUB - cameraX);
                frameNodes[o + 1] = (float) (height[i] - cameraY);
                frameNodes[o + 2] = (float) (tile.z + (i / N) / (double) SUB - cameraZ);
                frameNodes[o + DEPTH] = depth;
                frameNodes[o + NX] = -(height[right] - height[left]) * SUB / (right - left);
                frameNodes[o + NZ] = -(height[front] - height[back]) * SUB / ((front - back) / N);
                frameNodes[o + APRON] = apron;
                frameNodes[o + U] = (i % N) / (float) SUB; frameNodes[o + V] = (i / N) / (float) SUB;
                frameNodes[o + LOW] = (float) (low[i] - cameraY);
                float foam;
                if (tile.sea || flow.sea[index]) {
                    float crest = (float) ((height[i] - base) / Math.max(.1, amplitude));
                    foam = surf(tile.shore[i], crest) * storm;
                    // The native ocean shader already draws this foam; the apron only repeats it where it covers the sea.
                    if (tile.sea && !shaderPack) foam *= apron;
                    else if (tile.sea) foam *= 1 - smooth(1.6f, 2.9f, tile.shore[i]);
                } else foam = renderFoam[index];
                frameNodes[o + FOAM] = foam * strength;
                int damp = flow.sea[index] || flow.ground[index] < tile.ground - .01f ? tile.indices[inward(i)] : index;
                frameNodes[o + WET] = tile.sea || flow.sea[damp] ? 0 : flow.wet[damp];
                if (depth > 0 && apron > .001f) parts |= PART_WATER;
                if (depth > 0 && frameNodes[o + FOAM] > .02f) parts |= PART_FOAM;
                if (frameNodes[o + WET] > .02f) parts |= PART_WET;
            }
            if ((parts & (PART_WATER | PART_FOAM | PART_WET)) == 0) continue;
            frameParts[frameTiles] = (byte) parts; frameColor[frameTiles] = tile.color; frameLight[frameTiles++] = tile.light;
        }
    }
    /** Closest interior node of a tile, or the node itself when it is not on the border. */
    private static int inward(int i) {
        return Math.clamp(i / N, 1, SUB - 1) * N + Math.clamp(i % N, 1, SUB - 1);
    }
    /** Foam cover of breaking water near land. Must match waves_surf in native_water.glsl. */
    private static float surf(float distance, float crest) {
        return (float) Math.exp(-distance * .55) * (.18f + .8f * smooth(-.15f, .6f, crest));
    }

    private static void drawDamp(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite) {
        float u = sprite.getFrameU(.5f), v = sprite.getFrameV(.5f);
        for (int t = 0; t < frameTiles; t++) {
            if ((frameParts[t] & PART_WET) == 0) continue;
            // Evenly soaked blocks need one quad.
            int step = SUB;
            for (int i = 0; i < NODES; i++) if (frameNodes[t * TILE_FLOATS + i * ATTRS + WET] < .97f || frameNodes[t * TILE_FLOATS + i * ATTRS + DEPTH] > .08f) { step = 1; break; }
            for (int z = 0; z < SUB; z += step) for (int x = 0; x < SUB; x += step) {
                int a = t * TILE_FLOATS + (z * N + x) * ATTRS;
                int[] corner = {a + step * N * ATTRS, a + step * (N + 1) * ATTRS, a + step * ATTRS, a};
                float total = 0;
                for (int o : corner) total += frameNodes[o + WET];
                if (total < .04f) continue;
                for (int o : corner) vertices.vertex(matrix, frameNodes[o], groundY(o) + .002f, frameNodes[o + 2])
                        .color(10, 12, 16, (int) (80 * frameNodes[o + WET] * (1 - smooth(.08f, .4f, frameNodes[o + DEPTH])))).texture(u, v).overlay(OverlayTexture.DEFAULT_UV)
                        .light(frameLight[t]).normal(matrix, 0, 1, 0);
                lastDrawn++;
            }
        }
    }
    private static float groundY(int o) { return frameNodes[o + 1] - frameNodes[o + DEPTH]; }

    private static void drawWater(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite) {
        for (int t = 0; t < frameTiles; t++) {
            if ((frameParts[t] & PART_WATER) == 0) continue;
            int color = frameColor[t], light = frameLight[t];
            surface(t, APRON, (p, repeat) -> { for (int i = 0; i < repeat; i++) emitWater(vertices, matrix, sprite, p, color, light); });
            if ((frameParts[t] & PART_SPILL) != 0) spill(t, vertices, matrix, sprite, color, light);
        }
    }

    private static void drawFoam(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite[] sprites) {
        double cameraX = MinecraftClient.getInstance().gameRenderer.getCamera().getPos().x;
        double cameraZ = MinecraftClient.getInstance().gameRenderer.getCamera().getPos().z;
        for (int t = 0; t < frameTiles; t++) {
            if ((frameParts[t] & PART_FOAM) == 0) continue;
            int light = frameLight[t];
            float tileU = Math.floorMod(Math.round(frameNodes[t * TILE_FLOATS] + cameraX), FOAM_PERIOD) / (float) FOAM_PERIOD;
            float tileV = Math.floorMod(Math.round(frameNodes[t * TILE_FLOATS + 2] + cameraZ), FOAM_PERIOD) / (float) FOAM_PERIOD;
            for (int level = 0; level < FOAM_LEVELS; level++) {
                Sprite sprite = sprites[level]; float threshold = .04f + .3f * level;
                foamLevel = threshold;
                surface(t, FOAM, (p, repeat) -> {
                    int alpha = (int) (235 * foamAlpha(p, threshold));
                    for (int i = 0; i < repeat; i++) vertices.vertex(matrix, p[0], p[1] + .006f, p[2]).color(226, 236, 242, alpha)
                            .texture(sprite.getFrameU(tileU + p[U] / FOAM_PERIOD), sprite.getFrameV(tileV + p[V] / FOAM_PERIOD))
                            .overlay(OverlayTexture.DEFAULT_UV).light(light).normal(matrix, 0, 1, 0);
                });
            }
        }
    }
    private static float foamLevel;
    private static float foamAlpha(float[] p, float threshold) {
        // A bright lip marks the waterline; deeper water shows more open lace.
        float lip = 1 - smooth(.02f, .2f, p[DEPTH]);
        return smooth(threshold, threshold + .3f, p[FOAM] * (.7f + .55f * lip * p[APRON]));
    }

    private interface Emitter { void vertex(float[] point, int repeat); }

    /** Walks the wet part of a tile. Full cells become one quad; cells on the waterline are clipped to it. */
    private static void surface(int t, int needed, Emitter emitter) {
        int base = t * TILE_FLOATS, step = 1;
        float distance = frameNodes[base] * frameNodes[base] + frameNodes[base + 2] * frameNodes[base + 2];
        if (distance > COARSE_DISTANCE * COARSE_DISTANCE) {
            step = 2;
            for (int i = 0; i < NODES; i++) if (frameNodes[base + i * ATTRS + DEPTH] < 0) { step = 1; break; }
        }
        for (int z = 0; z < SUB; z += step) for (int x = 0; x < SUB; x += step) {
            int a = base + (z * N + x) * ATTRS, b = a + step * ATTRS, d = a + step * N * ATTRS, e = d + step * ATTRS;
            float most = Math.max(Math.max(frameNodes[a + needed], frameNodes[b + needed]), Math.max(frameNodes[d + needed], frameNodes[e + needed]));
            if (most <= (needed == FOAM ? foamLevel / 1.25f : .001f)) continue;
            int inside = (frameNodes[a + DEPTH] >= 0 ? 1 : 0) + (frameNodes[b + DEPTH] >= 0 ? 1 : 0)
                    + (frameNodes[d + DEPTH] >= 0 ? 1 : 0) + (frameNodes[e + DEPTH] >= 0 ? 1 : 0);
            if (inside == 0) continue;
            if (inside == 4) {
                // Vertex order keeps the b-d diagonal of the ocean mesh.
                emitter.vertex(node(d, 0), 1); emitter.vertex(node(e, 0), 1); emitter.vertex(node(b, 0), 1); emitter.vertex(node(a, 0), 1);
                lastDrawn++;
                continue;
            }
            for (int triangle = 0; triangle < 2; triangle++) {
                node(triangle == 0 ? a : b, 0); node(d, 1); node(triangle == 0 ? b : e, 2);
                int count = SurfaceClip.clip(input, 3, DEPTH, work);
                if (count < 3) continue;
                emitter.vertex(work[0], 1); emitter.vertex(work[1], 1);
                emitter.vertex(work[2], count == 3 ? 2 : 1);
                if (count > 3) emitter.vertex(work[3], 1);
                lastDrawn++;
            }
        }
    }
    private static float[] node(int offset, int slot) {
        System.arraycopy(frameNodes, offset, input[slot], 0, ATTRS); return input[slot];
    }

    private static void emitWater(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite, float[] p, int color, int light) {
        float length = (float) Math.sqrt(1 + p[NX] * p[NX] + p[NZ] * p[NZ]);
        float nx = p[NX] / length, ny = 1 / length, nz = p[NZ] / length;
        float shade = .7f + .4f * Math.max(.3f, (nx * .3f + ny + nz * .4f) / 1.12f);
        float distance = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        float facing = distance > .01f ? Math.max(0, -(nx * p[0] + ny * p[1] + nz * p[2]) / distance) : 1;
        float fresnel = (1 - facing) * (1 - facing); fresnel *= fresnel;
        float reflection = fresnel * .3f;
        int r = Math.min(255, (int) ((((color >> 16) & 255) * (1 - reflection) + 190 * reflection) * shade));
        int g = Math.min(255, (int) ((((color >> 8) & 255) * (1 - reflection) + 210 * reflection) * shade));
        int b = Math.min(255, (int) (((color & 255) * (1 - reflection) + 240 * reflection) * shade));
        // A film is nearly clear and gains body with depth, instead of a uniform tinted plate.
        float body = .4f * smooth(0, .03f, p[DEPTH]) + .6f * smooth(.02f, .24f, p[DEPTH]);
        // A surge up to a block deep must match the sea it came from; the configured opacity is for the shallow sheet.
        float shallow = (float) WavesClient.config.runupOpacity;
        float opacity = Math.min(.97f, shallow + Math.max(0, .97f - shallow) * smooth(.12f, .7f, p[DEPTH]) + fresnel * .15f) * body * p[APRON];
        vertices.vertex(matrix, p[0], p[1] + .003f, p[2]).color(r, g, b, (int) (255 * opacity))
                .texture(sprite.getFrameU(p[U]), sprite.getFrameV(p[V])).overlay(OverlayTexture.DEFAULT_UV)
                .light(light).normal(matrix, nx, ny, nz);
    }

    /** Backwash falling from the lip of a block down to the water or ground below it. */
    private static void spill(int t, VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite, int color, int light) {
        for (int side = 0; side < 4; side++) for (int k = 0; k < SUB; k++) {
            // Ordered so the outward face is counter-clockwise.
            int from = side == 0 ? SUB - k : side == 1 ? k : side == 2 ? k * N : (SUB - k) * N + SUB;
            int to = side == 0 ? SUB - k - 1 : side == 1 ? k + 1 : side == 2 ? (k + 1) * N : (SUB - k - 1) * N + SUB;
            if (side == 1) { from += SUB * N; to += SUB * N; }
            int a = t * TILE_FLOATS + from * ATTRS, b = t * TILE_FLOATS + to * ATTRS;
            float dropA = frameNodes[a + 1] - frameNodes[a + LOW], dropB = frameNodes[b + 1] - frameNodes[b + LOW];
            if (dropA < .03f || dropB < .03f || frameNodes[a + DEPTH] <= 0 || frameNodes[b + DEPTH] <= 0) continue;
            float nx = side == 2 ? -1 : side == 3 ? 1 : 0, nz = side == 0 ? -1 : side == 1 ? 1 : 0;
            float alpha = .55f * (float) WavesClient.config.runupOpacity;
            spillVertex(vertices, matrix, sprite, a, 1, 0, nx, nz, color, light, alpha);
            spillVertex(vertices, matrix, sprite, a, LOW, Math.min(1, dropA), nx, nz, color, light, alpha);
            spillVertex(vertices, matrix, sprite, b, LOW, Math.min(1, dropB), nx, nz, color, light, alpha);
            spillVertex(vertices, matrix, sprite, b, 1, 0, nx, nz, color, light, alpha);
            lastDrawn++;
        }
    }
    private static void spillVertex(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite, int o, int y, float v,
                                    float nx, float nz, int color, int light, float alpha) {
        float across = nx != 0 ? frameNodes[o + V] : frameNodes[o + U];
        // Aerated falling water is paler than the pool it leaves.
        int r = (((color >> 16) & 255) + 235) / 2, g = (((color >> 8) & 255) + 240) / 2, b = ((color & 255) + 245) / 2;
        vertices.vertex(matrix, frameNodes[o] + nx * .006f, frameNodes[o + y], frameNodes[o + 2] + nz * .006f)
                .color(r, g, b, (int) (255 * alpha)).texture(sprite.getFrameU(across), sprite.getFrameV(v))
                .overlay(OverlayTexture.DEFAULT_UV).light(light).normal(matrix, nx, 0, nz);
    }
    public static void close() { MASK.close(); if (allocator != null) allocator.close(); allocator = null; reset(); }
}
