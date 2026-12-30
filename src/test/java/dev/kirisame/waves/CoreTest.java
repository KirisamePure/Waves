package dev.kirisame.waves;

import dev.kirisame.waves.config.ConfigStore;
import dev.kirisame.waves.config.WavesConfig;
import dev.kirisame.waves.math.ShaderPatcher;
import dev.kirisame.waves.math.WaveMath;
import dev.kirisame.waves.render.RunupMesh;
import dev.kirisame.waves.math.CoastField;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.SwashSolver;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.LoggerFactory;

/** Deterministic, non-graphical checks. The render path is separately exercised in Minecraft. */
public final class CoreTest {
    private static int checks;

    private static void check(boolean condition, String name) {
        checks++;
        if (!condition) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }

    private static boolean close(double a, double b) { return Math.abs(a - b) < 1e-8; }

    /** Node 0 of the bed is the ocean, which the solver stores last; bed index i > 0 is land node i - 1. */
    private static SwashSolver channel(float[] bed, boolean coarse) {
        int land = bed.length - 1;
        var flow = new SwashSolver(coarse ? 0 : land, coarse ? land : 0, 1);
        System.arraycopy(bed, 1, flow.ground, 0, land); flow.ground[land] = bed[0];
        for (int i = 0; i < land; i++) flow.connect(i == 0 ? land : i - 1, i, coarse ? .5f : .25f, coarse);
        if (coarse) java.util.Arrays.fill(flow.area, .25f);
        flow.seal();
        return flow;
    }
    private static void run(SwashSolver flow, float tide, double seconds) {
        flow.head[flow.land] = tide;
        for (int i = 0; i < seconds * 20; i++) flow.tick(.7f);
    }
    private static final int S = RunupMesh.SIZE;
    /** Straight coast at x = 10: sea to the west, a beach half a block above it to the east. */
    private static RunupMesh.Terrain beach(int originX, double playerX, double playerZ) {
        boolean[] sea = new boolean[S * S]; float[] top = new float[S * S];
        for (int i = 0; i < sea.length; i++) { sea[i] = originX + i % S < 10; top[i] = sea[i] ? Float.POSITIVE_INFINITY : 63; }
        return new RunupMesh.Terrain(originX, -S / 2, playerX, playerZ, sea, top, new int[S * S], new int[S * S]);
    }

    public static void main(String[] args) throws Exception {
        check(close(WaveMath.weatherMultiplier(0, 0, 1.6, 5), 1), "clear-weather baseline");
        check(close(WaveMath.weatherMultiplier(1, 0, 1.6, 5), 1.6), "rain target");
        check(close(WaveMath.weatherMultiplier(1, 1, 1.6, 5), 5), "full thunder target");
        check(close(WaveMath.weatherMultiplier(2, 2, 1.6, 5), 5), "weather input bounds");
        double transition = 1;
        boolean monotonic = true;
        for (int i = 0; i < 200; i++) {
            double next = WaveMath.approach(transition, 5, .05, 8);
            monotonic &= next > transition && next < 5;
            transition = next;
        }
        check(monotonic, "200 storm smoothing steps are bounded and monotonic");
        check(close(WaveMath.approach(1, 5, 1, 8), WaveMath.approach(WaveMath.approach(1, 5, .5, 8), 5, .5, 8)), "frame-rate independent smoothing");
        double h = WaveMath.height(15, 27, 3, .32, 24, 35, 1, .65);
        check(close(WaveMath.height(15, 27, 3, 1.6, 24, 35, 1, .65), h * 5), "storm amplitude is five times calm");
        check(close(WaveMath.height(15, 27, 3, 0, 24, 35, 1, .65), 0), "zero amplitude is flat");
        check(close(WaveMath.height(15, 27, 0, .32, 24, 35, 0, .65), WaveMath.height(15, 27, 300, .32, 24, 35, 0, .65)), "zero speed freezes waves");
        double cameraX = 29_999_900, cameraZ = -29_999_900;
        double localX = 3.7, localZ = -17.2;
        for (int i = 0; i < WaveMath.COMPONENTS; i++) {
            double angle = WaveMath.angle(i, 35, .75);
            double k = WaveMath.waveNumber(i, 24);
            double cameraPhase = WaveMath.phase(i, cameraX, cameraZ, 123, 24, 35, 1);
            double localPhase = k * (Math.cos(angle) * localX + Math.sin(angle) * localZ) + cameraPhase;
            double worldPhase = WaveMath.phase(i, cameraX + localX, cameraZ + localZ, 123, 24, 35, 1);
            check(Math.abs(Math.sin(localPhase) - Math.sin(worldPhase)) < 1e-7, "camera-relative world-border continuity " + i);
        }
        double[] phases = new double[WaveMath.COMPONENTS];
        double[] shifted = new double[WaveMath.COMPONENTS];
        for (int i = 0; i < phases.length; i++) { phases[i] = .3 + i * 1.13; shifted[i] = phases[i] + i * WaveMath.TAU; }
        check(close(WaveMath.normalizedHeight(phases, .65, .75), WaveMath.normalizedHeight(shifted, .65, .75)), "warping remains continuous across camera phase wrapping");
        check(Math.abs(WaveMath.height(15, 27, 3, 1, 24, 35, 1, .65, 0) - WaveMath.height(15, 27, 3, 1, 24, 35, 1, .65, 1)) > .01, "irregularity changes the wave shape");
        check(Math.abs(WaveMath.height(15, 27, 3, 1, 24, 35, 1, .65) - WaveMath.height(15 + 24, 27, 3, 1, 24, 35, 1, .65)) > .01, "surface does not repeat at a single dominant wavelength");
        boolean[] reef = new boolean[9 * 9]; reef[4 * 9 + 4] = true;
        float[] shore = ShoreMath.distances(reef, 9);
        check(shore[40] == 0 && shore[41] == 1 && shore[42] == 2, "reef distance follows real obstacle cells");
        check(Math.abs(shore[50] - Math.sqrt(2)) < 1e-6, "diagonal shore distance");
        check(ShoreMath.distances(new boolean[81], 9)[40] == ShoreMath.MAX_DISTANCE, "open ocean has no false shoreline");
        check(close(ShoreMath.attenuation(0, 3), .72) && close(ShoreMath.attenuation(3, 3), 1), "shore keeps moving at the solid boundary and recovers offshore");
        check(ShoreMath.attenuation(1, 3) < ShoreMath.attenuation(2, 3), "shore damping is monotonic");

        check(WaveMath.windStrength(0, 0, .35, 1) == 0, "clear weather has no storm wind");
        check(close(WaveMath.windStrength(1, 0, .35, 1), .35), "rain wind uses configured strength");
        check(close(WaveMath.windStrength(1, 1, .35, 1), 1), "thunder wind reaches storm strength");
        float[] land = new float[25]; java.util.Arrays.fill(land, Float.POSITIVE_INFINITY);
        boolean[] ocean = new boolean[25]; ocean[0] = true;
        land[1] = 63; land[2] = 62; land[3] = 66; land[4] = 62; land[24] = 62;
        var runup = dev.kirisame.waves.math.RunupMath.paths(land, ocean, 5, 62.889f, 8);
        check(runup.distance()[1] == 1 && runup.distance()[2] == 2, "run-up connects land to sea");
        check(runup.barrier()[2] == 63 && runup.barrier()[4] == 66, "run-up remembers intervening high ground");
        check(!Float.isFinite(runup.distance()[24]), "isolated land does not flood");
        check(dev.kirisame.waves.math.RunupMath.coverage(62.9, 62, 63, 2, 4) == 0, "water cannot cross a higher barrier");
        check(dev.kirisame.waves.math.RunupMath.coverage(63.2, 63, 63, 1, 4) > 0, "crest higher than shore wets the surface");
        check(dev.kirisame.waves.math.RunupMath.coverage(64, 63, 63, 4, 4) == 0, "run-up respects configured reach");

        var sampler = new WaveMath.Sampler(123, 1.6, 24, 35, 1, .65, .75);
        check(Math.abs(sampler.height(29_999_900, -29_999_900, .3)
                - WaveMath.height(29_999_900, -29_999_900, 122.7, 1.6, 24, 35, 1, .65, .75)) < 1e-7,
                "batched shore sampler matches original waves at world border");

        String library = Files.readString(Path.of("src/main/resources/assets/waves/shaders/waves.glsl"));
        String simple = "#version 120\n#extension GL_ARB_draw_buffers : enable\n// gl_Vertex main()\nvoid main() { gl_Position = ftransform(); }\n";
        String patched = ShaderPatcher.patch(simple, library);
        check(patched.contains("void waves_original_main()"), "rename main definition");
        check(patched.contains("attribute vec4 mc_Entity;"), "supply missing water attribute");
        check(patched.contains("gl_ModelViewProjectionMatrix * waves_vertex"), "ftransform uses displaced vertex");
        check(patched.indexOf("#extension") < patched.indexOf("uniform float"), "preserve GLSL extension ordering");
        check(patched.contains("// gl_Vertex main()"), "leave comments untouched");
        check(ShaderPatcher.patch(patched, library).equals(patched), "patch is idempotent");
        check(ShaderPatcher.patch(null, library) == null, "missing optional shader is preserved");
        String core = "#version 330 core\nin vec3 position;\nvoid main(){gl_Position=vec4(position,1);}";
        check(ShaderPatcher.patch(core, library).equals(core), "unsupported custom inputs remain unchanged");
        for (String type : new String[]{"float", "vec2", "vec3", "vec4"}) {
            String source = "#version 120\nattribute " + type + " mc_Entity;\nvoid main(void) {gl_Position = gl_ModelViewProjectionMatrix * gl_Vertex;}";
            String output = ShaderPatcher.patch(source, library);
            check(output.contains("attribute " + type + " mc_Entity;"), "keep existing entity attribute " + type);
            check(output.contains(type.equals("float") ? "gl_Normal, mc_Entity, waves_normal" : "gl_Normal, mc_Entity.x, waves_normal"), "water ID type " + type);
        }

        String fragment = ShaderPatcher.patchFragment("#version 120\nvoid main(){gl_FragData[0]=vec4(1);}",
                Files.readString(Path.of("src/main/resources/assets/waves/shaders/surface_mask.glsl")));
        check(fragment.contains("waves_cell_covered(waves_replacement_pos.xz)") && fragment.contains("discard;"), "Iris fragment masks shore side walls while preserving surface tops");
        check(ShaderPatcher.patchFragment(fragment, "ignored").equals(fragment), "surface fragment patch is idempotent");
        check(!fragment.contains("waves_smooth_derivative"), "packs without derivatives get no extra code");
        String faceted = ShaderPatcher.patchFragment("#version 330 compatibility\nflat in vec3 normal; flat in int id; flat in vec3 light;\n// dFdx(a)\n"
                + "void main(){ vec3 n = cross(dFdx(viewPos), dFdyFine (viewPos)); }", "");
        check(faceted.contains("cross(waves_dFdx(viewPos), waves_dFdyFine (viewPos))") && faceted.contains("// dFdx(a)"), "position derivatives go through the smooth surface");
        check(faceted.contains("vec3 waves_dFdx(vec3 p)") && faceted.contains("vec3 waves_dFdyFine(vec3 p)") && !faceted.contains("waves_dFdy("), "only the derivatives in use are wrapped");
        check(!faceted.contains("flat in vec3 normal") && faceted.contains("flat in int id") && faceted.contains("flat in vec3 light"), "only normal frames stop being flat");
        String tinted = "#version 330 compatibility\nflat out mat3 tbn;\nout vec4 tint;\nvoid main(){ tint = gl_Color; tbn[2] = gl_Normal; gl_Position = ftransform(); }";
        check(ShaderPatcher.patch(tinted, library).contains("tint = waves_color") && !ShaderPatcher.patch(tinted, library).contains("flat out mat3"), "sheet film is kept out of the pack's occlusion");
        check(ShaderPatcher.patch(tinted, library, false).contains("flat out mat3 tbn"), "extra shader stages keep their interface");
        float[][] input = {{0, 1}, {1, -1}, {0, -1}}, clipped = new float[8][2];
        int polygon = dev.kirisame.waves.math.SurfaceClip.clip(input, 3, 1, clipped);
        check(polygon == 3, "shore triangles are clipped at depth zero");
        boolean fractional = false, nonnegative = true;
        for (int i = 0; i < polygon; i++) { fractional |= clipped[i][0] == .5f; nonnegative &= clipped[i][1] >= 0; }
        check(fractional && nonnegative, "wet contour uses fractional intersections instead of whole-block rectangles");
        float[][] dry = {{0, -1}, {1, -1}, {0, -2}};
        check(dev.kirisame.waves.math.SurfaceClip.clip(dry, 3, 1, clipped) == 0, "dry triangles emit no hidden lifted water plate");

        check(close(dev.kirisame.waves.math.RunupFlow.triangle(1, 3, 5, 7, 0, .25), 2)
                && close(dev.kirisame.waves.math.RunupFlow.triangle(1, 3, 5, 7, 1, .25), 4),
                "both original ocean edges interpolate exactly at fractional shore vertices");
        check(ShoreMath.shoal(-1, 0, 3) > -.45 && ShoreMath.shoal(1, 0, 3) > .7, "shallow troughs stay above the bed while crests keep their height");
        check(close(ShoreMath.shoal(-.8, 9, 3), -.8) && close(ShoreMath.shoal(.8, 9, 3), .8), "open water shape is unchanged");

        // Distant coasts: a settled crest stays under ground that starts 0.111 above still water.
        boolean sealed = true, ordered = true;
        for (double rise = .02; rise < 6; rise += .02) {
            double settled = ShoreMath.settle(rise, ShoreMath.settling(0, 80, 54));
            sealed &= settled < .11 && settled > 0; ordered &= settled <= rise && settled >= ShoreMath.settle(rise - .02, 1);
        }
        check(sealed && ordered, "crests at a distant low coast never rise above its edge");
        check(close(ShoreMath.settle(2, ShoreMath.settling(0, 30, 54)), 2), "waves inside the shoreline sheet keep their height");
        check(close(ShoreMath.settle(2, ShoreMath.settling(9, 80, 54)), 2) && close(ShoreMath.settle(-2, 1), -2), "distant open water and troughs are unchanged");
        check(ShoreMath.settling(0, 80, -1) == 0, "settling is off without a shoreline sheet");

        int fieldSize = CoastField.SIZE;
        boolean[] rock = new boolean[fieldSize * fieldSize], low = new boolean[fieldSize * fieldSize];
        rock[100 * fieldSize + 200] = true; low[300 * fieldSize + 50] = true;
        var coast = new CoastField(-1000, 500, rock, low);
        check(coast.solidCell(-800, 600) == 0 && coast.solidCell(-797, 600) == 3 && coast.solidCell(5000, 0) == ShoreMath.MAX_DISTANCE, "coast field is addressed in world blocks");
        check(coast.lowDistance(-949.5, 800.5) == 0 && coast.lowDistance(-799.5, 600.5) == ShoreMath.MAX_DISTANCE - .5, "low ground is separate from rocks");
        short[] texels = coast.texels();
        check(texels[(100 * fieldSize + 200) * 2] == 0 && (texels[(100 * fieldSize + 200) * 2 + 1] & 65535) == 65535, "coast texels interleave rock and low-ground distance");

        // sea | low bank | high bank | low basin | low basin
        float[] bed = {-10, 1, 2, 0, 0};
        for (boolean coarse : new boolean[]{false, true}) {
            String label = coarse ? " (coarse)" : "";
            var blocked = channel(bed, coarse); run(blocked, 1.5f, 4);
            check(blocked.depth[0] > .3 && blocked.depth[1] == 0 && blocked.depth[2] == 0, "dry inland basin cannot create water below a blocking crest" + label);
            var over = channel(bed, coarse); run(over, 2.5f, .05);
            check(over.depth[0] > 0 && over.depth[3] == 0, "an overtopping front travels inland instead of appearing everywhere at once" + label);
            run(over, 2.5f, 4);
            check(over.depth[1] > 0 && over.depth[3] > 0, "overtopping feeds a connected run-up from the ocean" + label);
            check(over.head[over.land] == 2.5f, "run-up never moves the original ocean boundary" + label);
            run(over, .5f, 25); // Even the two-block-deep basin soaks away.
            check(over.depth[0] == 0 && over.depth[1] == 0 && over.depth[2] == 0 && over.depth[3] == 0, "a receding ocean drains the bank and leaves no inland pool" + label);
            check(over.wet[0] < 1 && over.wet[0] >= 0, "drained ground dries gradually" + label);
        }
        float[] flat = new float[40]; flat[0] = -10;
        var limited = channel(flat, false);
        for (int i = 0; i < 39; i++) limited.sink[i] = i > 11 ? 7 : 0;
        run(limited, .8f, 6);
        check(limited.depth[3] > limited.depth[11] && limited.depth[38] < .02, "run-up thins out towards the configured reach");

        var random = new java.util.Random(4); boolean bounded = true;
        // Half fine, half coarse rough ground between two ocean strips.
        var rough = new SwashSolver(200, 200, 40);
        for (int i = 0; i < 400; i++) { rough.ground[i] = random.nextInt(3) * .5f; if (i >= 200) rough.area[i] = .25f; }
        for (int part = 0; part < 2; part++) for (int i = part * 200; i < part * 200 + 200; i++) {
            float spacing = part == 0 ? .25f : .5f;
            if (i % 20 < 19) rough.connect(i, i + 1, spacing, part == 1);
            if (i + 20 < (part == 0 ? 220 : 400)) rough.connect(i, i + 20, spacing, part == 1);
            if (i < 20) rough.connect(400 + i, i, spacing, false);
            if (i >= 380) rough.connect(40 + i, i, spacing, true);
        }
        rough.seal();
        for (int tick = 0; tick < 2000; tick++) {
            for (int i = 0; i < 40; i++) rough.head[400 + i] = (float) (1.6 * Math.sin(tick * .1 + i * .3));
            rough.tick(.7f);
            for (int i = 0; i < 400; i++) bounded &= rough.depth[i] >= 0 && rough.depth[i] < 3 && rough.foam(i, 1) >= 0 && rough.foam(i, 1) <= 1;
        }
        check(bounded, "100 seconds of storm swash across both resolutions stay finite, non-negative and bounded");

        // A crest .8 above still water in front of a ledge one block above it, then a trough.
        float[] ledgeBed = {60, 64, 64, 64, 64, 64, 64, 64, 64};
        var calmLedge = channel(ledgeBed, false); var stormLedge = channel(ledgeBed, false);
        for (int i = 0; i < 20; i++) { calmLedge.head[calmLedge.land] = stormLedge.head[stormLedge.land] = 63.69f; calmLedge.tick(.7f, 62.89f, 0); stormLedge.tick(.7f, 62.89f, 1); }
        check(calmLedge.depth[0] == 0 && stormLedge.depth[0] > .05 && stormLedge.depth[0] < .6, "storm crests throw a thin layer onto a one-block ledge, calm ones do not");
        for (int i = 0; i < 400; i++) { stormLedge.head[stormLedge.land] = 62.5f; stormLedge.tick(.7f, 62.89f, 1); }
        check(stormLedge.depth[0] == 0 && stormLedge.depth[7] == 0, "water thrown onto a ledge drains away again");
        var plain = channel(ledgeBed, false); plain.head[plain.land] = 64.4f; var zero = channel(ledgeBed, false); zero.head[zero.land] = 64.4f;
        for (int i = 0; i < 30; i++) { plain.tick(.7f); zero.tick(.7f, 62.89f, 0); }
        check(java.util.Arrays.equals(plain.depth, zero.depth), "no surge leaves the calm flow unchanged");
        boolean surgeBounded = true;
        for (int tick = 0; tick < 2000; tick++) {
            for (int i = 0; i < 40; i++) rough.head[400 + i] = (float) (1.6 * Math.sin(tick * .1 + i * .3));
            rough.tick(.7f, 0, 2);
            for (int i = 0; i < 400; i++) surgeBounded &= rough.depth[i] >= 0 && rough.depth[i] < 5;
        }
        check(surgeBounded, "the strongest surge stays finite, non-negative and bounded");

        var settings = new RunupMesh.Settings(63, 5, false);
        boolean[] beachRock = new boolean[fieldSize * fieldSize];
        for (int i = 0; i < beachRock.length; i++) beachRock[i] = i % fieldSize - 256 >= 10;
        var beachField = new CoastField(-256, -256, beachRock, beachRock);
        var mesh = new RunupMesh(beach(-S / 2, 0, 0), settings, beachField, null);
        check(mesh.radius() == 64 && mesh.flow().fine > 0 && mesh.flow().land > mesh.flow().fine, "the whole radius is covered with fine and coarse ground");
        for (int i = 0; i < 80; i++) { mesh.updateOcean((x, z, d, l) -> 63.6, mesh.flow().head); mesh.flow().tick(.7f); }
        int finePlace = mesh.landNode(10 * 4 + 2, 0, 63), coarsePlace = mesh.landNode(10 * 4 + 2, 50 * 4, 63);
        check(mesh.flow().depth[finePlace] > .1 && mesh.flow().depth[coarsePlace] > .1, "the sea runs up at both resolutions");
        check(Math.abs(mesh.flow().depth[finePlace] - mesh.flow().depth[coarsePlace]) < .08, "both resolutions reach a similar depth");
        // Walking 30 blocks along the coast turns coarse ground fine and the other way round.
        var moved = new RunupMesh(beach(-S / 2 + 8, 0, 30), settings, beachField, mesh);
        moved.inherit(mesh.flow());
        int samePlace = moved.landNode(10 * 4 + 2, 0, 63), refined = moved.landNode(10 * 4 + 2, 50 * 4, 63);
        check(moved.flow().depth[samePlace] == mesh.flow().depth[finePlace] && moved.flow().depth[refined] == mesh.flow().depth[coarsePlace]
                && refined < moved.flow().fine, "a rebuilt mesh continues the water of the previous one");

        WavesConfig config = new WavesConfig();
        config.amplitude = Double.NaN; config.speed = -1; config.wavelength = 0;
        config.rainMultiplier = 4; config.thunderMultiplier = 2;
        config.runupReach = 100; config.runupSurge = 9; config.windRain = .8; config.windThunder = .2; config.splashHeight = Double.NaN; config.splashSize = 8; config.soundVolume = 2; config.sounds = false;
        config.sanitize();
        check(close(config.amplitude, .32) && config.speed == 0 && config.wavelength == 8, "sanitize nonfinite and out-of-range settings");
        check(config.thunderMultiplier == 4, "storm is never weaker than rain");
        check(config.runupReach == 8 && config.runupSurge == 2 && config.windThunder == .8, "run-up reach and weather wind settings are bounded");
        check(config.splashHeight == 1 && config.splashSize == 3 && config.soundVolume == 1, "sanitize spray size, launch height and surf volume");
        Path directory = Files.createTempDirectory("waves-config-test-");
        Path file = directory.resolve("waves.json");
        ConfigStore store = new ConfigStore(file, LoggerFactory.getLogger("waves-test"));
        check(store.save(config), "save config atomically");
        check(store.load().thunderMultiplier == 4, "config round-trip");
        check(!store.load().sounds && store.load().soundVolume == 1 && store.load().splashHeight == 1 && store.load().splashSize == 3,
                "spray and sound settings survive config round-trip");
        Files.writeString(file, "{not valid json");
        check(store.load().thunderMultiplier == 5, "malformed config recovers defaults");
        check(Files.readString(file).equals("{not valid json"), "malformed original is preserved");
        try (var paths = Files.list(directory)) { check(paths.anyMatch(p -> p.getFileName().toString().startsWith("waves.json.invalid-")), "malformed config backup exists"); }
        System.out.println("Waves core checks passed: " + checks);
    }
}
