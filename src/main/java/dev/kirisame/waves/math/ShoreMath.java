package dev.kirisame.waves.math;

import java.util.Arrays;

/** Bounded chamfer distance transform. Unknown/unloaded cells are never obstacles. */
public final class ShoreMath {
    public static final float MAX_DISTANCE = 12;
    private static final float DIAGONAL = (float) Math.sqrt(2);
    private ShoreMath() {}

    public static float[] distances(boolean[] solid, int size) {
        if (solid.length != size * size || size < 1) throw new IllegalArgumentException("Invalid shore grid");
        float[] result = new float[solid.length];
        Arrays.fill(result, MAX_DISTANCE);
        for (int i = 0; i < solid.length; i++) if (solid[i]) result[i] = 0;
        for (int z = 0; z < size; z++) for (int x = 0; x < size; x++) {
            int i = z * size + x;
            if (x > 0) result[i] = Math.min(result[i], result[i - 1] + 1);
            if (z > 0) {
                result[i] = Math.min(result[i], result[i - size] + 1);
                if (x > 0) result[i] = Math.min(result[i], result[i - size - 1] + DIAGONAL);
                if (x + 1 < size) result[i] = Math.min(result[i], result[i - size + 1] + DIAGONAL);
            }
        }
        for (int z = size - 1; z >= 0; z--) for (int x = size - 1; x >= 0; x--) {
            int i = z * size + x;
            if (x + 1 < size) result[i] = Math.min(result[i], result[i + 1] + 1);
            if (z + 1 < size) {
                result[i] = Math.min(result[i], result[i + size] + 1);
                if (x > 0) result[i] = Math.min(result[i], result[i + size - 1] + DIAGONAL);
                if (x + 1 < size) result[i] = Math.min(result[i], result[i + size + 1] + DIAGONAL);
            }
        }
        return result;
    }

    public static double attenuation(double distance, double fadeDistance) {
        double t = Math.clamp(distance / Math.max(.5, fadeDistance * .35), 0, 1);
        return .72 + .28 * t * t * (3 - 2 * t);
    }

    /** Troughs flatten over a wider band than crests, as in shoaling water: the sea no longer drops below its own bed. */
    public static double troughAttenuation(double distance, double fadeDistance) {
        double t = Math.clamp(distance / Math.max(.5, fadeDistance), 0, 1);
        return .38 + .62 * t * t * (3 - 2 * t);
    }

    /** Smooth crest/trough blend of an amplitude-normalized height. Must match waves_displace in waves.glsl. */
    public static double shoal(double normalized, double distance, double fadeDistance) {
        double crest = attenuation(distance, fadeDistance), trough = troughAttenuation(distance, fadeDistance);
        return .5 * (crest + trough) * normalized + .5 * (crest - trough) * Math.sqrt(normalized * normalized + .0225);
    }

    /** Blocks over which the outer part of the shoreline sheet hands over to settled waves. */
    public static final double SHEET_FADE = 12;
    private static final double SETTLED = .085;

    /** How strongly a crest must settle: 1 at low ground outside the shoreline sheet, 0 offshore or inside it. */
    public static double settling(double lowDistance, double viewDistance, double sheetRadius) {
        if (sheetRadius < 0) return 0;
        return smooth((viewDistance - sheetRadius + SHEET_FADE) / SHEET_FADE) * (1 - smooth((lowDistance - .6) / 7.4));
    }

    /**
     * Without a sheet on land to continue it, a crest above the ground would end in an open cut at the block edge.
     * Settle it just below the lowest possible ground, 0.111 above still water. Must match waves_displace in waves.glsl.
     */
    public static double settle(double rise, double settling) {
        return rise <= 0 || settling <= 0 ? rise : rise + (SETTLED * (1 - Math.exp(-rise / SETTLED)) - rise) * settling;
    }
    private static double smooth(double t) { t = Math.clamp(t, 0, 1); return t * t * (3 - 2 * t); }
}
