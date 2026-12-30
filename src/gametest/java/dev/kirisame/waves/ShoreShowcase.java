package dev.kirisame.waves;

import dev.kirisame.waves.config.WavesConfig;
import dev.kirisame.waves.iris.ShoreField;
import dev.kirisame.waves.render.RunupSurface;
import java.util.Arrays;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.gui.screen.world.WorldCreator;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.biome.BiomeKeys;
import net.minecraft.world.gen.WorldPresets;

/**
 * Repeatable thunderstorm coast for before/after comparison (WAVES_SHOWCASE=1, or iris for the shader fixture). Times the Waves listeners from
 * outside through event phases, so the same file measures any revision. Test Mod only.
 */
final class ShoreShowcase {
    private static final Identifier BEFORE = Identifier.of("waves-test", "before"), AFTER = Identifier.of("waves-test", "after");
    private static final class Timer {
        final String name; final long[] samples = new long[4096]; int count; long start;
        Timer(String name) { this.name = name; }
        void begin() { start = System.nanoTime(); }
        void end() { if (count < samples.length) samples[count++] = System.nanoTime() - start; }
        void report() {
            if (count == 0) return;
            long[] sorted = Arrays.copyOf(samples, count); Arrays.sort(sorted);
            WavesClient.LOGGER.info(String.format("SHOWCASE_PERF %s n=%d mean=%.3fms median=%.3fms p95=%.3fms max=%.3fms", name, count,
                    Arrays.stream(sorted).average().orElse(0) / 1e6, sorted[count / 2] / 1e6, sorted[count * 95 / 100] / 1e6, sorted[count - 1] / 1e6));
        }
    }
    private static final Timer EXTRACT = new Timer("extract"), DRAW = new Timer("draw"), TICK = new Timer("tick");
    private static void clear() { EXTRACT.count = DRAW.count = TICK.count = 0; }
    private static void report(ClientGameTestContext context, String phase) {
        context.runOnClient(client -> { WavesClient.LOGGER.info("SHOWCASE_PHASE {}", phase); EXTRACT.report(); DRAW.report(); TICK.report(); clear(); });
    }

    private static void around(Event<?> event) {
        event.addPhaseOrdering(BEFORE, Event.DEFAULT_PHASE);
        event.addPhaseOrdering(Event.DEFAULT_PHASE, AFTER);
    }

    private static double bump(double x, double z) {
        return Math.sin(x * .31 + 1.3 * Math.sin(z * .17)) + .7 * Math.sin(z * .43 + x * .19) + .5 * Math.sin(x * .83 - z * .71);
    }

    /** WAVES_COAST=ledge: all land one block higher, straight out of the water. */
    private static final boolean LEDGE = "ledge".equals(System.getenv("WAVES_COAST"));
    /** Top solid block: shelving bed, ragged shoreline, low terraces and a few boulders. */
    private static int top(int x, int z) {
        double s = x + 3.2 * Math.sin(z * .16) + 1.1 * bump(x, z);
        if (s > 14) return 56;
        if (s > 9) return 59;
        if (s > 4) return 60;
        if (s > 0) return 61;
        if (LEDGE) return 63;
        if (s > -8) return bump(x * 2.1, z * 1.7) > 1.75 ? 63 : 62;
        return bump(x * 1.3, z * 1.1) > 1.2 ? 64 : 63;
    }

    private static void ticks(long value) {
        try { var field = WavesClient.class.getDeclaredField("ticks"); field.setAccessible(true); field.setLong(null, value); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    static void run(ClientGameTestContext context) {
        context.runOnClient(client -> {
            WavesClient.config = new WavesConfig();
            WavesClient.config.transitionSeconds = .25;
            if (System.getenv("WAVES_SURGE") != null) WavesClient.config.runupSurge = Double.parseDouble(System.getenv("WAVES_SURGE"));
            client.options.pauseOnLostFocus = false; client.options.hudHidden = true;
            client.options.getViewDistance().setValue(10);
            if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")) IrisTestSupport.disable();
            around(WorldRenderEvents.END_EXTRACTION); around(WorldRenderEvents.END_MAIN); around(ClientTickEvents.END_CLIENT_TICK);
            WorldRenderEvents.END_EXTRACTION.register(BEFORE, c -> EXTRACT.begin());
            WorldRenderEvents.END_EXTRACTION.register(AFTER, c -> EXTRACT.end());
            WorldRenderEvents.END_MAIN.register(BEFORE, c -> DRAW.begin());
            WorldRenderEvents.END_MAIN.register(AFTER, c -> DRAW.end());
            ClientTickEvents.END_CLIENT_TICK.register(BEFORE, c -> TICK.begin());
            ClientTickEvents.END_CLIENT_TICK.register(AFTER, c -> TICK.end());
        });
        try (var world = context.worldBuilder().adjustSettings(creator -> creator.setWorldType(new WorldCreator.WorldType(
                creator.getGeneratorOptionsHolder().getCombinedRegistryManager().getOrThrow(RegistryKeys.WORLD_PRESET)
                        .getOrThrow(WorldPresets.DEFAULT)))).create()) {
            var server = world.getServer();
            BlockPos o = server.computeOnServer(s -> s.getOverworld().locateBiome(e -> e.matchesKey(BiomeKeys.DEEP_OCEAN),
                    new BlockPos(2048, 63, -2048), 6400, 64, 64).getFirst());
            server.runCommand("gamemode spectator @a");
            server.runCommand("tp @a " + (o.getX() - 6) + " 67 " + (o.getZ() + 2) + " -50 24");
            server.runCommand("time set noon"); server.runCommand("gamerule doDaylightCycle false");
            server.runCommand("weather thunder 6000");
            context.waitFor(client -> client.world.getBlockState(new BlockPos(o.getX() + 40, 62, o.getZ())).isOf(Blocks.WATER), 1200);
            server.runOnServer(s -> {
                var w = s.getOverworld(); var pos = new BlockPos.Mutable();
                for (int x = -44; x < 24; x++) for (int z = -112; z < 112; z++) {
                    int top = top(x, z);
                    for (int y = 55; y <= 66; y++) {
                        BlockState state = y <= top ? (y >= 63 ? Blocks.STONE : Blocks.GRAVEL).getDefaultState()
                                : y <= 62 ? Blocks.WATER.getDefaultState() : Blocks.AIR.getDefaultState();
                        w.setBlockState(pos.set(o.getX() + x, y, o.getZ() + z), y < 60 && y <= top ? Blocks.STONE.getDefaultState() : state,
                                Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                    }
                }
            });
            context.waitFor(client -> client.world.getThunderGradient(1) > .99 && WavesClient.amplitude() > 1.55, 1800);
            // Reloading the renderer while the edited chunks are still being meshed can leave stale sections behind.
            context.waitTicks(40);
            if ("iris".equals(System.getenv("WAVES_SHOWCASE"))) {
                // WAVES_PACK=<zip> shows a third-party pack instead of the fixture. Such packs are never bundled.
                String pack = System.getenv("WAVES_PACK");
                context.runOnClient(client -> {
                    if (pack == null) IrisTestSupport.enableFixture(); else IrisTestSupport.enableExternal(java.nio.file.Path.of(pack));
                });
                context.waitTicks(20);
            }
            if ("clear".equals(System.getenv("WAVES_WEATHER"))) { server.runCommand("weather clear"); server.runCommand("time set 3000"); context.waitTicks(120); }
            context.takeScreenshot("showcase-warmup");
            // Third-party packs take most of a second per software-rendered frame.
            boolean slow = System.getenv("WAVES_PACK") != null;
            context.waitTicks(slow ? 5 : 40);
            context.waitFor(client -> ShoreField.ready() && RunupSurface.candidateCount() > 0, 400);
            // Position, yaw, pitch, field of view. Views 2 to 4 look at distant coasts, 5 from a tower with no coast
            // inside the detailed area at all, 6 and 7 along the open sea and the waterline. WAVES_VIEWS=5,6 runs only those.
            double[][] views = {{-6, 67, 2, -50, 24, 70}, {8, 66, 6, 75, 16, 70}, {-24, 75, -72, -17, 10, 32}, {-20, 69, -62, -14, 3, 30}, {-34, 67.5, -60, -24, 2, 30},
                    {-118, 112, 0, -90, 24, 30}, {3, 66.5, 30, 172, 12, 70}, {-1, 64.8, 10, -150, 14, 70}};
            context.waitTicks(slow ? 5 : 60);
            context.runOnClient(client -> clear());
            String only = System.getenv("WAVES_VIEWS"), height = System.getenv("WAVES_AMPLITUDE");
            int frames = System.getenv("WAVES_FRAMES") == null ? 32 : Integer.parseInt(System.getenv("WAVES_FRAMES"));
            for (int v = 0; v < views.length; v++) {
                if (only != null && !Arrays.asList(only.split(",")).contains("" + v)) continue;
                double[] p = views[v];
                server.runCommand(String.format("tp @a %.1f %.1f %.1f %.1f %.1f", o.getX() + p[0], p[1], o.getZ() + p[2], p[3], p[4]));
                int view = v;
                // The last views use the highest seas, seen over low ground: any open cut at the coast shows here.
                context.runOnClient(client -> { client.options.getFov().setValue((int) p[5]); WavesClient.config.amplitude = height != null ? Double.parseDouble(height) : view >= 4 ? .7 : .32; });
                context.waitTicks(slow ? 40 : 100);
                context.runOnClient(client -> { ticks(4000); clear(); });
                // Frames follow ticks one by one: the wet front has history and must be animated, not jumped to.
                for (int f = 0; f < frames; f++) {
                    context.waitTick();
                    context.takeScreenshot("showcase-v" + v + "-f" + (f < 10 ? "0" : "") + f);
                }
                report(context, "view" + v);
                context.runOnClient(client -> WavesClient.LOGGER.info("SHOWCASE_VIEW {} candidates={}", view, RunupSurface.candidateCount()));
            }
            if (only != null) return;
            context.runOnClient(client -> WavesClient.config.amplitude = .32);
            // Walking along the coast keeps moving the detailed area.
            context.runOnClient(client -> { client.options.getFov().setValue(70); client.player.setPosition(o.getX() - 4, 66, o.getZ() - 60); });
            context.waitTicks(60);
            context.runOnClient(client -> clear());
            for (int i = 0; i < 240; i++) {
                int step = i;
                context.runOnClient(client -> client.player.setPosition(o.getX() - 4, 66, o.getZ() - 60 + step * .4));
                context.waitTick();
                if (i % 8 == 0) context.takeScreenshot("walk");
            }
            report(context, "walk");
            context.runOnClient(client -> {
                WavesClient.LOGGER.info("SHOWCASE_DONE candidates={} wet={} quads={}", RunupSurface.candidateCount(), RunupSurface.wetCount(), RunupSurface.lastDrawnQuads());
            });
        }
    }
}
