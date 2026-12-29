package dev.kirisame.waves.math;

/**
 * Distances to the coast over a square window: to rocks that reflect waves, and to low ground a crest could overtop.
 * Immutable, so it is built in the background and shared by the renderer, the GPU texture and the shoreline mesh.
 */
public final class CoastField {
    /** Window width in blocks. Must match waves_field_size in the shaders. */
    public static final int SIZE = 512;
    public final int originX, originZ;
    private final float[] solid, low;

    public CoastField(int originX, int originZ, boolean[] solidCells, boolean[] lowCells) {
        this.originX = originX; this.originZ = originZ;
        solid = ShoreMath.distances(solidCells, SIZE); low = ShoreMath.distances(lowCells, SIZE);
    }

    public double solidDistance(double x, double z) { return sample(solid, x, z); }
    public double lowDistance(double x, double z) { return sample(low, x, z); }

    public double solidCell(int x, int z) {
        int gx = x - originX, gz = z - originZ;
        return gx < 0 || gz < 0 || gx >= SIZE || gz >= SIZE ? ShoreMath.MAX_DISTANCE : solid[gz * SIZE + gx];
    }

    /** Interleaved 16-bit normalized texels: solid, low. */
    public short[] texels() {
        short[] data = new short[solid.length * 2];
        for (int i = 0; i < solid.length; i++) {
            data[i * 2] = (short) Math.round(solid[i] / ShoreMath.MAX_DISTANCE * 65535);
            data[i * 2 + 1] = (short) Math.round(low[i] / ShoreMath.MAX_DISTANCE * 65535);
        }
        return data;
    }

    private double sample(float[] cells, double x, double z) {
        double localX = x - originX, localZ = z - originZ;
        double edge = Math.min(Math.min(localX, localZ), Math.min(SIZE - localX, SIZE - localZ));
        if (edge <= 0) return ShoreMath.MAX_DISTANCE;
        double gx = localX - .5, gz = localZ - .5;
        int ix = (int) Math.floor(gx), iz = (int) Math.floor(gz);
        double fx = gx - ix, fz = gz - iz;
        double value = (cell(cells, ix, iz) * (1 - fx) + cell(cells, ix + 1, iz) * fx) * (1 - fz)
                + (cell(cells, ix, iz + 1) * (1 - fx) + cell(cells, ix + 1, iz + 1) * fx) * fz;
        double blend = Math.clamp((edge - 1) / 7, 0, 1);
        blend = blend * blend * (3 - 2 * blend);
        return ShoreMath.MAX_DISTANCE * (1 - blend) + Math.max(0, value - .5) * blend;
    }
    private static float cell(float[] cells, int x, int z) {
        return cells[Math.clamp(z, 0, SIZE - 1) * SIZE + Math.clamp(x, 0, SIZE - 1)];
    }
}
