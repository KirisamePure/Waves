package dev.kirisame.waves.render;

import dev.kirisame.waves.WavesClient;
import dev.kirisame.waves.iris.IrisBridge;
import dev.kirisame.waves.iris.PackWaterSheet;
import dev.kirisame.waves.iris.ShoreField;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.SurfaceClip;
import dev.kirisame.waves.math.WaveMath;
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.BufferAllocator;
import net.minecraft.client.util.SpriteIdentifier;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;

/**
 * Swash on land: a sheet fed by the ocean, foam that travels with it, water spilling off ledges
 * and the damp ground it leaves behind. The flow advances on client ticks and is interpolated when rendered,
 * while the shared ocean edge is evaluated at the exact render time.
 */
public final class RunupSurface {
    private static final int SUB = RunupMesh.SUB, N = RunupMesh.N, NODES = RunupMesh.NODES;
    // Vertex attributes: position 0..2, then these.
    private static final int DEPTH = 3, NX = 4, NZ = 5, FOAM = 6, APRON = 7, U = 8, V = 9, WET = 10, LOW = 11, ATTRS = 12;
    private static final int TILE_FLOATS = NODES * ATTRS;
    /** Beyond this, blocks without a waterline are drawn at half resolution. */
    private static final float COARSE_DISTANCE = 14;
    private static final int FOAM_LEVELS = 3;
    /** The mesh follows the player in steps, so the settled zone starts this far inside its edge. */
    private static final double SHEET_MARGIN = 10;
    /** Block atlas sprites repeat every four blocks. */
    private static final int FOAM_PERIOD = 4;
    private static final RenderStateDataKey<Boolean> KEY = RenderStateDataKey.create(() -> "waves:continuous_shore");
    private static final SurfaceMask MASK = new SurfaceMask();

    private static RunupMesh mesh;
    private static BufferAllocator allocator;
    private static int wetTiles, lastDrawn, connectedNodes;
    private static long drawnQuads;
    private static boolean packWater, packFoam;
    private static double frameTime, frameAmplitude, frameCameraX, frameCameraZ;
    private static float[] renderHeight = new float[0], renderFoam = new float[0];

    // One frame is extracted and drawn at a time, so its storage is reused.
    private static float[] frameNodes = new float[0];
    private static int[] frameColor = new int[0], frameLight = new int[0];
    private static byte[] frameParts = new byte[0], frameStep = new byte[0];
    private static int frameTiles;
    private static final int PART_WATER = 1, PART_FOAM = 2, PART_WET = 4, PART_SPILL = 8, PART_SEA = 16;
    private static final float[][] input = new float[3][ATTRS], work = new float[8][ATTRS];

    private RunupSurface() {}
    public static void reset() {
        mesh = null; frameTiles = 0;
        wetTiles = lastDrawn = connectedNodes = 0; drawnQuads = 0;
    }
    /** Shows a mesh built against {@link #mesh()}. Null removes the shoreline. */
    public static void accept(RunupMesh next) {
        if (next == null) { reset(); return; }
        if (mesh != null) next.inherit(mesh.flow);
        mesh = next;
        renderHeight = new float[next.flow.count]; renderFoam = new float[next.flow.land];
        MASK.upload(next.mask);
    }
    public static RunupMesh mesh() { return mesh; }
    /**
     * Horizontal distance from the camera at which waves have settled at low coasts, or -1 when run-up is off.
     * Independent of whether any coast is close enough for the sheet: far from all of them, every coast needs settling.
     */
    public static double sheetRadius() {
        if (!wanted()) return -1;
        // Nothing can be drawn on land yet, or at all with this shader pack.
        if (mesh == null || !drawable()) return 0;
        var camera = MinecraftClient.getInstance().gameRenderer.getCamera().getPos();
        double drift = Math.hypot(camera.x - mesh.centerX, camera.z - mesh.centerZ);
        return Math.max(0, mesh.radius - Math.max(SHEET_MARGIN, drift + 1));
    }
    /** Largest gap between the last rendered shoreline and the ocean mesh formula, evaluated on demand. */
    public static double boundaryError() {
        if (mesh == null) return 0;
        double error = 0; var ocean = new Ocean(frameTime, frameAmplitude, frameCameraX, frameCameraZ);
        for (int i = 0; i < mesh.cornerX.length; i++) {
            int x = mesh.cornerX[i], z = mesh.cornerZ[i], node = mesh.seaNode(x, z);
            if (node < 0) continue;
            double exact = ocean.height(x, z, ShoreField.surfaceDistance(x, z), ShoreField.lowDistance(x, z));
            error = Math.max(error, Math.abs(exact - renderHeight[node]));
        }
        return error;
    }
    public static int connectedNodes() { return connectedNodes; }
    public static int candidateCount() { return mesh == null ? 0 : mesh.tiles.length; }
    public static int wetCount() { return wetTiles; }
    public static int seaCount() { return mesh == null ? 0 : mesh.seaTiles; }
    public static long drawnQuads() { return drawnQuads; }
    public static int lastDrawnQuads() { return lastDrawn; }
    public static int textureId() { return MASK.id(); }
    public static double originRelativeX() { return (mesh == null ? 0 : mesh.originX) - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().x; }
    public static double originRelativeZ() { return (mesh == null ? 0 : mesh.originZ) - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().z; }
    public static double replacementEnabled() {
        return mesh != null && mesh.tiles.length > 0 && wanted() && drawable() ? 1 : 0;
    }
    private static boolean wanted() {
        var c = WavesClient.config;
        return c.enabled && c.runupEnabled && WavesClient.amplitude() > 0;
    }
    private static boolean drawable() {
        return !IrisBridge.shadersEnabled() || IrisBridge.active() && IrisBridge.surfaceReplacementSupported();
    }

    /** Whether the shader pack should shade the sheet with its own water this frame. */
    public static boolean usePackWater() {
        return WavesClient.config.runupPackWater && frameTiles > 0 && IrisBridge.active();
    }
    public static float seaRelativeY() { return (float) (WavesClient.config.seaLevel - MinecraftClient.getInstance().gameRenderer.getCamera().getPos().y); }
    public static void packWaterDrawn() { packWater = true; }
    public static void packFoamDrawn() { packFoam = true; }
    /** True when the last frame drew the sheet with the shader pack's water. */
    public static boolean packWater() { return packWater; }
    /** The sheet for the pack's water pass. The sea tiles next to land are left out: the sea already has that material. */
    public static void emitPackWater() {
        Sprite sprite = sprite(Identifier.ofVanilla("block/water_still"));
        net.caffeinemc.mods.sodium.client.render.texture.SpriteUtil.markSpriteActive(sprite);
        for (int t = 0; t < frameTiles; t++) {
            if ((frameParts[t] & (PART_WATER | PART_SEA)) != PART_WATER) continue;
            PackWaterSheet.style(frameColor[t], frameLight[t]);
            surface(t, APRON, (p, repeat) -> {
                float length = (float) Math.sqrt(1 + p[NX] * p[NX] + p[NZ] * p[NZ]);
                for (int i = 0; i < repeat; i++) PackWaterSheet.vertex(p[0], p[1] + .003f, p[2], sprite.getFrameU(p[U]), sprite.getFrameV(p[V]),
                        smooth(0, .05f, p[DEPTH]), p[NX] / length, 1 / length, p[NZ] / length);
            });
            if ((frameParts[t] & PART_SPILL) != 0) spill(t, (o, y, v, nx, nz) -> PackWaterSheet.vertex(frameNodes[o] + nx * .006f, frameNodes[o + y], frameNodes[o + 2] + nz * .006f,
                    sprite.getFrameU(nx != 0 ? frameNodes[o + V] : frameNodes[o + U]), sprite.getFrameV(v), 1, nx, 0, nz));
        }
    }

    private static double smooth(double a, double b, double v) {
        double t = Math.clamp((v - a) / (b - a), 0, 1); return t * t * (3 - 2 * t);
    }
    private static float smooth(float a, float b, float v) {
        float t = Math.clamp((v - a) / (b - a), 0f, 1f); return t * t * (3 - 2 * t);
    }
    /** Ocean mesh formula at one instant. Must match waves_displace in waves.glsl. */
    private static final class Ocean {
        private final WaveMath.Sampler sampler;
        private final double time, amplitude, cameraX, cameraZ, sheetRadius;
        Ocean(double time, double amplitude, double cameraX, double cameraZ) {
            var c = WavesClient.config;
            sampler = new WaveMath.Sampler(time, amplitude, c.wavelength, c.direction, c.speed, c.sharpness, c.irregularity);
            this.time = time; this.amplitude = amplitude; this.cameraX = cameraX; this.cameraZ = cameraZ; sheetRadius = sheetRadius();
        }
        double height(double x, double z, double d, double low) {
            var c = WavesClient.config;
            double h = sampler.height(x, z, 0);
            if (c.shorelineEnabled && amplitude > 0) {
                h = amplitude * ShoreMath.shoal(h / amplitude, d, c.shoreFade);
                double reflected = c.reflection * Math.exp(-d * .45) * smooth(0, .9, d);
                if (reflected > 1e-4) h += amplitude * .22 * reflected * Math.sin(d * 1.7 - time * c.speed * 1.9
                        + .7 * Math.sin(sampler.phase(2, x, z, 0) + sampler.phase(4, x, z, 0)));
            }
            if (h > 0) h = ShoreMath.settle(h, ShoreMath.settling(low, Math.hypot(x - cameraX, z - cameraZ), sheetRadius));
            return c.seaLevel - .112111 + h; // Sodium lowers fluid tops by 0.001 before encoding.
        }
    }
    private static Ocean ocean(double time) {
        var camera = MinecraftClient.getInstance().gameRenderer.getCamera().getPos();
        return new Ocean(time, WavesClient.amplitude(), camera.x, camera.z);
    }
    public static double sampleOceanVertex(double x, double z) {
        return ocean(WavesClient.seconds()).height(x, z, ShoreField.surfaceDistance(x, z), ShoreField.lowDistance(x, z));
    }

    /** Fixed-rate flow update: cost does not grow with the frame rate. */
    public static void tick() {
        if (mesh == null) return;
        if (replacementEnabled() < .5) { mesh.flow.clear(); return; }
        mesh.updateOcean(ocean(WavesClient.tickSeconds())::height, mesh.flow.head);
        var c = WavesClient.config;
        // Only the water on land is driven harder. The rendered sea, the mesh and its radius stay the same.
        mesh.flow.tick((float) c.runupRetreat, (float) (c.seaLevel - .112111), (float) (c.runupSurge * smooth(.2, 1.1, WavesClient.amplitude())));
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
            frameTiles = 0; wetTiles = 0; connectedNodes = lastDrawn = 0; packWater = packFoam = false;
            if (replacementEnabled() > .5) {
                var camera = context.camera().getPos(); var frustum = context.frustum();
                extract(camera.x, camera.y, camera.z, context.tickCounter().getTickProgress(false), frustum);
            }
            context.worldState().setData(KEY, frameTiles > 0);
        });
        WorldRenderEvents.END_MAIN.register(context -> {
            if (!Boolean.TRUE.equals(context.worldState().getData(KEY)) || frameTiles == 0) return;
            if (allocator == null) allocator = new BufferAllocator(1048576);
            var layer = waterLayer(); var matrix = context.matrices().peek();
            Sprite water = sprite(Identifier.ofVanilla("block/water_still")), damp = sprite(Identifier.ofVanilla("block/white_concrete"));
            net.caffeinemc.mods.sodium.client.render.texture.SpriteUtil.markSpriteActive(water);
            Sprite[] foam = foamSprites();
            // Separate, already ordered batches: vanilla's per-quad centroid sort is slower and cannot tell
            // which of two coincident layers belongs on top.
            pass(layer, vertices -> drawDamp(vertices, matrix, damp));
            if (!packWater) pass(layer, vertices -> drawWater(vertices, matrix, water));
            if (!packFoam) pass(layer, vertices -> drawFoam(vertices, matrix, foam));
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
        frameCameraX = cameraX; frameCameraZ = cameraZ;
        var tiles = mesh.tiles; var flow = mesh.flow;
        mesh.updateOcean(new Ocean(frameTime, amplitude, cameraX, cameraZ)::height, renderHeight);
        for (int i = 0; i < flow.land; i++) {
            float depth = flow.depth(i, partial);
            // A dry vertex sits slightly below ground, so the clipped waterline moves smoothly between nodes.
            renderHeight[i] = flow.ground[i] + (depth > .001f ? depth : -.03f);
            renderFoam[i] = flow.foam(i, partial);
            if (depth > .001f) connectedNodes++;
        }
        boolean shaderPack = IrisBridge.shadersEnabled();
        float storm = (float) smooth(.2, 1.3, amplitude), strength = (float) c.foam;
        float[] height = new float[NODES], low = new float[NODES];
        for (var tile : tiles) {
            int step = tile.step();
            boolean wet = false;
            if (!tile.sea) {
                for (int index : tile.indices) if (index >= 0 && !flow.isSea(index) && renderHeight[index] > tile.ground + .001f) { wet = true; break; }
                if (wet) wetTiles++;
            }
            if (!frustum.isVisible(new Box(tile.x, Math.min(tile.ground, base - 2), tile.z, tile.x + 1, Math.max(tile.ground + 1.5, base + amplitude * 1.6), tile.z + 1))) continue;
            // Dry inland blocks are most of the mesh.
            if (!tile.sea && !wet && !damp(tile)) continue;
            reserve();
            int start = frameTiles * TILE_FLOATS, parts = tile.sea ? PART_SEA : 0;
            for (int i = 0; i < NODES; i++) {
                int index = tile.indices[i];
                if (index < 0) continue;
                float y = renderHeight[index];
                low[i] = y;
                if (!tile.sea) {
                    // Water leaving a higher tile reaches the lip of the block, then falls to the lower surface.
                    if (y < tile.ground && (flow.isSea(index) || flow.ground[index] < tile.ground - .01f)) {
                        int inner = tile.indices[inward(i, step)];
                        float layer = renderHeight[inner] - tile.ground;
                        if (!flow.isSea(inner) && layer > .004f) { y = tile.ground + layer * .7f; parts |= PART_SPILL; }
                    }
                }
                height[i] = y;
            }
            for (int i = 0; i < NODES; i++) {
                int o = start + i * ATTRS, index = tile.indices[i];
                if (index < 0) continue;
                float apron = tile.sea ? (tile.coast ? 1 - smooth(.5f, 1f, tile.ocean[i]) : 0) : 1;
                float depth = tile.sea ? Math.max(0, height[i] - tile.ground) : height[i] - tile.ground;
                int left = i % N > 0 ? i - step : i, right = i % N < SUB ? i + step : i;
                int back = i / N > 0 ? i - N * step : i, front = i / N < SUB ? i + N * step : i;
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
                if (tile.sea || flow.isSea(index)) {
                    float crest = (float) ((height[i] - base) / Math.max(.1, amplitude));
                    foam = tile.surf[i] * (.18f + .8f * smooth(-.15f, .6f, crest)) * storm;
                    // The native ocean shader already draws this foam; the apron only repeats it where it covers the sea.
                    if (tile.sea && !shaderPack) foam *= apron;
                    else if (tile.sea) foam *= tile.band[i];
                } else foam = renderFoam[index];
                frameNodes[o + FOAM] = foam * strength;
                int damp = flow.isSea(index) || flow.ground[index] < tile.ground - .01f ? tile.indices[inward(i, step)] : index;
                frameNodes[o + WET] = tile.sea || flow.isSea(damp) ? 0 : flow.wet[damp];
                if (depth > 0 && apron > .001f) parts |= PART_WATER;
                if (depth > 0 && frameNodes[o + FOAM] > .02f) parts |= PART_FOAM;
                if (frameNodes[o + WET] > .02f) parts |= PART_WET;
            }
            if ((parts & (PART_WATER | PART_FOAM | PART_WET)) == 0) continue;
            frameParts[frameTiles] = (byte) parts; frameStep[frameTiles] = (byte) step; frameColor[frameTiles] = tile.color; frameLight[frameTiles++] = tile.light;
        }
    }
    private static boolean damp(RunupMesh.Tile tile) {
        for (int index : tile.indices) if (index >= 0 && index < mesh.flow.land && mesh.flow.wet[index] > .02f) return true;
        return false;
    }
    /** Room for one more tile. Frame storage grows with what is visible, not with the mesh. */
    private static void reserve() {
        if (frameTiles < frameColor.length) return;
        int size = Math.max(256, frameTiles * 2);
        frameColor = java.util.Arrays.copyOf(frameColor, size); frameLight = java.util.Arrays.copyOf(frameLight, size);
        frameParts = java.util.Arrays.copyOf(frameParts, size); frameStep = java.util.Arrays.copyOf(frameStep, size);
        frameNodes = java.util.Arrays.copyOf(frameNodes, size * TILE_FLOATS);
    }
    /** Closest interior node of a tile, or the node itself when it is not on the border. */
    private static int inward(int i, int step) {
        return Math.clamp(i / N, step, SUB - step) * N + Math.clamp(i % N, step, SUB - step);
    }

    private static void drawDamp(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite sprite) {
        float u = sprite.getFrameU(.5f), v = sprite.getFrameV(.5f);
        for (int t = 0; t < frameTiles; t++) {
            if ((frameParts[t] & PART_WET) == 0) continue;
            // Evenly soaked blocks need one quad.
            int step = SUB, fine = frameStep[t];
            for (int i = 0; i < NODES; i++) if (((i % N | i / N) & fine - 1) == 0 && (frameNodes[t * TILE_FLOATS + i * ATTRS + WET] < .97f || frameNodes[t * TILE_FLOATS + i * ATTRS + DEPTH] > .08f)) { step = fine; break; }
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
            if ((frameParts[t] & PART_SPILL) != 0) spill(t, (o, y, v, nx, nz) ->
                    spillVertex(vertices, matrix, sprite, o, y, v, nx, nz, color, light, .55f * (float) WavesClient.config.runupOpacity));
        }
    }

    private static void drawFoam(VertexConsumer vertices, MatrixStack.Entry matrix, Sprite[] sprites) {
        foam(sprites, (p, cover, u, v, light) -> vertices.vertex(matrix, p[0], p[1] + .006f, p[2]).color(226, 236, 242, (int) (235 * cover))
                .texture(u, v).overlay(OverlayTexture.DEFAULT_UV).light(light).normal(matrix, 0, 1, 0));
    }
    /** Foam for the pack's cutout terrain pass: solid flakes that thin out by losing pixels instead of fading. */
    public static void emitPackFoam() {
        foam(foamSprites(), (p, cover, u, v, light) -> {
            float length = (float) Math.sqrt(1 + p[NX] * p[NX] + p[NZ] * p[NZ]);
            float lift = .008f + .0002f * (float) Math.sqrt(p[0] * p[0] + p[2] * p[2]);
            PackWaterSheet.style(0xCED9DF, light);
            PackWaterSheet.vertex(p[0], p[1] + lift, p[2], u, v, cover, p[NX] / length, 1 / length, p[NZ] / length);
        });
    }
    private interface FoamEmitter { void vertex(float[] point, float cover, float u, float v, int light); }
    private static void foam(Sprite[] sprites, FoamEmitter emitter) {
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
                    float cover = foamAlpha(p, threshold);
                    float u = sprite.getFrameU(tileU + p[U] / FOAM_PERIOD), v = sprite.getFrameV(tileV + p[V] / FOAM_PERIOD);
                    for (int i = 0; i < repeat; i++) emitter.vertex(p, cover, u, v, light);
                });
            }
        }
    }
    private static Sprite[] foamSprites() {
        Sprite[] foam = new Sprite[FOAM_LEVELS];
        for (int i = 0; i < FOAM_LEVELS; i++) foam[i] = sprite(Identifier.of("waves", "block/foam_" + i));
        return foam;
    }
    private static float foamLevel;
    private static float foamAlpha(float[] p, float threshold) {
        // A bright lip marks the waterline; deeper water shows more open lace.
        float lip = 1 - smooth(.02f, .2f, p[DEPTH]);
        return smooth(threshold, threshold + .3f, p[FOAM] * (.7f + .55f * lip * p[APRON]));
    }

    private interface SpillEmitter { void vertex(int node, int height, float v, float nx, float nz); }
    private interface Emitter { void vertex(float[] point, int repeat); }

    /** Walks the wet part of a tile. Full cells become one quad; cells on the waterline are clipped to it. */
    private static void surface(int t, int needed, Emitter emitter) {
        int base = t * TILE_FLOATS, fine = frameStep[t], step = fine;
        float distance = frameNodes[base] * frameNodes[base] + frameNodes[base + 2] * frameNodes[base + 2];
        if (distance > COARSE_DISTANCE * COARSE_DISTANCE) {
            step = fine * 2;
            for (int i = 0; i < NODES; i++) if (((i % N | i / N) & fine - 1) == 0 && frameNodes[base + i * ATTRS + DEPTH] < 0) { step = fine; break; }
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
    private static void spill(int t, SpillEmitter emitter) {
        int step = frameStep[t];
        for (int side = 0; side < 4; side++) for (int k = 0; k < SUB; k += step) {
            // Ordered so the outward face is counter-clockwise.
            int from = side == 0 ? SUB - k : side == 1 ? k : side == 2 ? k * N : (SUB - k) * N + SUB;
            int to = side == 0 ? SUB - k - step : side == 1 ? k + step : side == 2 ? (k + step) * N : (SUB - k - step) * N + SUB;
            if (side == 1) { from += SUB * N; to += SUB * N; }
            int a = t * TILE_FLOATS + from * ATTRS, b = t * TILE_FLOATS + to * ATTRS;
            float dropA = frameNodes[a + 1] - frameNodes[a + LOW], dropB = frameNodes[b + 1] - frameNodes[b + LOW];
            if (dropA < .03f || dropB < .03f || frameNodes[a + DEPTH] <= 0 || frameNodes[b + DEPTH] <= 0) continue;
            float nx = side == 2 ? -1 : side == 3 ? 1 : 0, nz = side == 0 ? -1 : side == 1 ? 1 : 0;
            emitter.vertex(a, 1, 0, nx, nz);
            emitter.vertex(a, LOW, Math.min(1, dropA), nx, nz);
            emitter.vertex(b, LOW, Math.min(1, dropB), nx, nz);
            emitter.vertex(b, 1, 0, nx, nz);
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
    public static void close() {
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")) PackWaterSheet.close();
        MASK.close(); if (allocator != null) allocator.close(); allocator = null; reset();
    }
}
