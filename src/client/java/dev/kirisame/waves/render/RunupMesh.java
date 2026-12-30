package dev.kirisame.waves.render;

import dev.kirisame.waves.math.CoastField;
import dev.kirisame.waves.math.RunupMath;
import dev.kirisame.waves.math.ShoreMath;
import dev.kirisame.waves.math.SwashSolver;
import java.util.Arrays;

/**
 * Shoreline blocks around the camera, their flow graph and the ocean mesh corners feeding it. Built on a background
 * thread from immutable chunk scans; only {@link #flow} changes afterwards, on the client thread.
 *
 * <p>Close blocks have quarter-block nodes, blocks beyond {@link #FINE_RADIUS} half-block ones.
 */
public final class RunupMesh {
    /** Window width in blocks. Must match surface_mask.glsl. */
    public static final int SIZE = 160;
    static final int SUB = 4, N = SUB + 1, NODES = N * N, GRID = SIZE * SUB + 1;
    static final double RADIUS = 64, FINE_RADIUS = 30;
    private static final int MAX_TILES = 4096;

    /** Column inputs over the window, copied from chunk scans. Unknown columns are neither sea nor ground. */
    public record Terrain(int originX, int originZ, double centerX, double centerZ, boolean[] sea, float[] top, int[] color, int[] light) {}
    public record Settings(double seaLevel, double reach, boolean shaderPack) {}

    static final class Tile {
        final int x, z, color, light;
        final boolean sea, coast, coarse;
        final float ground;
        /** Node index per quarter-block position; -1 between the nodes of a coarse block. */
        final int[] indices = new int[NODES];
        final float[] ocean = new float[NODES], surf = new float[NODES], band = new float[NODES];
        Tile(int x, int z, boolean sea, boolean coast, boolean coarse, float ground, int color, int light) {
            this.x = x; this.z = z; this.sea = sea; this.coast = coast; this.coarse = coarse; this.ground = ground; this.color = color; this.light = light;
        }
        int step() { return coarse ? 2 : 1; }
    }

    final int originX, originZ, seaTiles;
    final double centerX, centerZ, radius;
    final Tile[] tiles;
    final byte[] mask = new byte[SIZE * SIZE];
    final SwashSolver flow;
    private final int[] nodeGrid = new int[GRID * GRID];
    /** For each land node, the node of the previous mesh whose water it continues, or -1. */
    private final int[] inherited;

    // Each sea node blends at most three ocean mesh corners.
    final int[] cornerX, cornerZ;
    final float[] cornerSolid, cornerLow;
    private final double[] cornerHeight;
    private final int[] blendCorner;
    private final float[] blendWeight;

    public RunupMesh(Terrain terrain, Settings settings, CoastField field, RunupMesh previous) {
        originX = terrain.originX; originZ = terrain.originZ; centerX = terrain.centerX; centerZ = terrain.centerZ;
        boolean[] sea = terrain.sea; float[] top = terrain.top;
        var paths = RunupMath.paths(top, sea, SIZE, (float) (settings.seaLevel - .111111), 8);
        boolean[] land = new boolean[sea.length]; float[] ocean = new float[sea.length];
        for (int i = 0; i < sea.length; i++) { land[i] = !sea[i]; ocean[i] = sea[i] ? 1 : 0; }
        float[] shore = ShoreMath.distances(land, SIZE), inland = ShoreMath.distances(sea, SIZE);
        // Shader packs shade the ocean themselves, so their surf foam needs a wider band of sea tiles.
        double seaBand = settings.shaderPack ? 3 : 1.5;
        long[] order = new long[sea.length]; int found = 0;
        for (int i = 0; i < sea.length; i++) {
            boolean nearWater = sea[i] && shore[i] <= 3;
            boolean dry = !sea[i] && Float.isFinite(top[i]) && paths.distance()[i] <= settings.reach + 1;
            if (!nearWater && !dry) continue;
            double d = distanceSquared(i);
            if (d > RADIUS * RADIUS) continue;
            mask[i] = (byte) 255;
            // Sort by distance without boxing: the distance fills the high bits, the cell the low ones.
            if (dry || shore[i] <= seaBand) order[found++] = (long) (d * 64) << 32 | i;
        }
        Arrays.sort(order, 0, found);
        int kept = Math.min(MAX_TILES, found), seas = 0;
        radius = kept < found ? Math.sqrt(distanceSquared((int) order[kept])) : RADIUS;
        tiles = new Tile[kept];
        for (int k = 0; k < kept; k++) {
            int i = (int) order[k], x = originX + i % SIZE, z = originZ + i / SIZE;
            float ground = Float.isFinite(top[i]) ? top[i] : (float) settings.seaLevel - 10;
            boolean coarse = distanceSquared(i) > FINE_RADIUS * FINE_RADIUS;
            Tile tile = tiles[k] = new Tile(x, z, sea[i], sea[i] && shore[i] < 1.5, coarse, ground, terrain.color[i], terrain.light[i]);
            if (tile.sea) seas++;
            for (int n = 0; n < NODES; n++) {
                double gx = (n % N) / (double) SUB, gz = (n / N) / (double) SUB;
                tile.ocean[n] = (float) sample(ocean, i % SIZE - .5 + gx, i / SIZE - .5 + gz, 0);
                float d = (float) field.solidDistance(x + gx, z + gz);
                tile.surf[n] = (float) Math.exp(-d * .55); tile.band[n] = 1 - smooth(1.6f, 2.9f, d);
            }
        }
        seaTiles = seas;

        // Classify nodes, then number them fine land, coarse land, ocean.
        byte[] kind = new byte[GRID * GRID];
        float[] ground = new float[GRID * GRID];
        for (Tile tile : tiles) for (int n = 0; n < NODES; n++) {
            if (between(tile, n)) continue;
            int cell = cell(tile, n);
            ground[cell] = kind[cell] == 0 ? tile.ground : Math.min(ground[cell], tile.ground);
            kind[cell] |= (byte) ((tile.sea ? 4 : 0) | (tile.coarse ? 2 : 1));
        }
        int fine = 0, coarse = 0, ocean4 = 0;
        for (byte k : kind) if ((k & 4) != 0) ocean4++; else if ((k & 1) != 0) fine++; else if (k != 0) coarse++;
        flow = new SwashSolver(fine, coarse, ocean4);
        inherited = new int[flow.land];
        int nextFine = 0, nextCoarse = fine, nextSea = flow.land;
        int[] seaCells = new int[ocean4];
        for (int cell = 0; cell < kind.length; cell++) {
            byte k = kind[cell];
            if (k == 0) { nodeGrid[cell] = -1; continue; }
            int node = nodeGrid[cell] = (k & 4) != 0 ? nextSea++ : (k & 1) != 0 ? nextFine++ : nextCoarse++;
            flow.ground[node] = ground[cell];
            if ((k & 4) != 0) { seaCells[node - flow.land] = cell; continue; }
            int gx = cell % GRID, gz = cell / GRID;
            // Nodes shared by both resolutions stand for a mix of cell sizes.
            flow.area[node] = (k & 3) == 3 ? .15f : (k & 2) != 0 ? .25f : .0625f;
            double distance = Math.max(0, sample(inland, gx / (double) SUB - .5, gz / (double) SUB - .5, ShoreMath.MAX_DISTANCE) - .5);
            // Uneven soaking breaks the reach limit into lobes instead of a line parallel to the blocks.
            double lobe = settings.reach * (.7 + .35 * noise((originX * SUB + gx) / 9.0, (originZ * SUB + gz) / 9.0));
            flow.sink[node] = 6 * smooth((float) (.6 * lobe), (float) lobe, (float) distance);
            // The mesh ends one block past the reach, so even storm water must be gone by then.
            flow.surgeSink[node] = 6 * smooth((float) (.8 * lobe), (float) Math.min(1.2 * lobe, settings.reach + .6), (float) distance);
            inherited[node] = previous == null ? -1 : previous.landNode(originX * SUB + gx, originZ * SUB + gz, ground[cell]);
        }
        for (Tile tile : tiles) for (int n = 0; n < NODES; n++) tile.indices[n] = between(tile, n) ? -1 : nodeGrid[cell(tile, n)];
        for (int pass = 1; pass <= 2; pass++) for (int cell = 0; cell < kind.length; cell++) {
            if (kind[cell] == 0) continue;
            int gx = cell % GRID, gz = cell / GRID;
            connect(cell, 1, gx, pass); connect(cell, GRID, gz, pass);
        }
        flow.seal();

        int span = SIZE + 2, corners = 0;
        int[] cornerGrid = new int[span * span]; Arrays.fill(cornerGrid, -1);
        blendCorner = new int[ocean4 * 3]; blendWeight = new float[ocean4 * 3];
        int[] foundX = new int[ocean4 * 3], foundZ = new int[ocean4 * 3];
        for (int s = 0; s < ocean4; s++) {
            int gx = seaCells[s] % GRID, gz = seaCells[s] / GRID, ix = gx / SUB, iz = gz / SUB;
            float fx = (gx % SUB) / (float) SUB, fz = (gz % SUB) / (float) SUB;
            // Weights of RunupFlow.triangle, dropping its always-zero fourth corner.
            boolean lower = fx + fz <= 1;
            for (int k = 0; k < 3; k++) {
                int cx = ix + (lower ? (k == 1 ? 1 : 0) : (k == 1 ? 0 : 1)), cz = iz + (lower ? (k == 2 ? 1 : 0) : (k == 2 ? 0 : 1));
                float weight = lower ? (k == 0 ? 1 - fx - fz : k == 1 ? fx : fz) : (k == 0 ? fx + fz - 1 : k == 1 ? 1 - fx : 1 - fz);
                if (weight == 0) continue;
                int at = cz * span + cx;
                if (cornerGrid[at] < 0) { foundX[corners] = originX + cx; foundZ[corners] = originZ + cz; cornerGrid[at] = corners++; }
                blendCorner[s * 3 + k] = cornerGrid[at]; blendWeight[s * 3 + k] = weight;
            }
        }
        cornerX = Arrays.copyOf(foundX, corners); cornerZ = Arrays.copyOf(foundZ, corners);
        cornerSolid = new float[corners]; cornerLow = new float[corners]; cornerHeight = new double[corners];
        for (int i = 0; i < corners; i++) {
            cornerSolid[i] = (float) field.solidDistance(cornerX[i], cornerZ[i]); cornerLow[i] = (float) field.lowDistance(cornerX[i], cornerZ[i]);
        }
    }

    public SwashSolver flow() { return flow; }
    public double radius() { return radius; }

    public interface OceanHeight { double at(int x, int z, float solidDistance, float lowDistance); }

    /** Writes the ocean surface at every sea node. */
    public void updateOcean(OceanHeight height, float[] target) {
        for (int i = 0; i < cornerX.length; i++) cornerHeight[i] = height.at(cornerX[i], cornerZ[i], cornerSolid[i], cornerLow[i]);
        for (int node = flow.land, k = 0; node < flow.count; node++, k += 3)
            target[node] = (float) (cornerHeight[blendCorner[k]] * blendWeight[k]
                    + cornerHeight[blendCorner[k + 1]] * blendWeight[k + 1] + cornerHeight[blendCorner[k + 2]] * blendWeight[k + 2]);
    }

    /** Continues the water of the mesh this one was built against. Client thread. */
    public void inherit(SwashSolver previous) {
        for (int i = 0; i < inherited.length; i++) if (inherited[i] >= 0) flow.copyState(i, previous, inherited[i]);
    }

    /** Sea node at a whole block corner, or -1. */
    int seaNode(int x, int z) {
        int gx = (x - originX) * SUB, gz = (z - originZ) * SUB;
        if (gx < 0 || gz < 0 || gx >= GRID || gz >= GRID) return -1;
        int node = nodeGrid[gz * GRID + gx];
        return node >= flow.land ? node : -1;
    }

    /** Land node at a quarter-block position with the given ground, or -1. */
    public int landNode(int x, int z, float ground) {
        int gx = x - originX * SUB, gz = z - originZ * SUB;
        // A block that just became fine takes over the closest coarse node.
        for (int dz = 0; dz >= -1; dz--) for (int dx = 0; dx >= -1; dx--) {
            int px = gx + dx, pz = gz + dz;
            if (px < 0 || pz < 0 || px >= GRID || pz >= GRID) continue;
            int node = nodeGrid[pz * GRID + px];
            if (node >= 0 && node < flow.land && flow.ground[node] == ground) return node;
        }
        return -1;
    }
    private double distanceSquared(int i) {
        double dx = originX + i % SIZE + .5 - centerX, dz = originZ + i / SIZE + .5 - centerZ;
        return dx * dx + dz * dz;
    }
    private int cell(Tile tile, int n) {
        return ((tile.z - originZ) * SUB + n / N) * GRID + (tile.x - originX) * SUB + n % N;
    }
    private static boolean between(Tile tile, int n) { return tile.coarse && ((n % N & 1) != 0 || (n / N & 1) != 0); }
    private void connect(int cell, int offset, int along, int pass) {
        if (along + pass >= GRID) return;
        boolean adjacent = nodeGrid[cell + offset] >= 0;
        if (pass == 1 && adjacent) flow.connect(nodeGrid[cell], nodeGrid[cell + offset], .25f, false);
        else if (pass == 2 && !adjacent && (along & 1) == 0 && nodeGrid[cell + 2 * offset] >= 0)
            flow.connect(nodeGrid[cell], nodeGrid[cell + 2 * offset], .5f, true);
    }

    private static double sample(float[] grid, double x, double z, float outside) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        double fx = x - ix, fz = z - iz;
        return (at(grid, ix, iz, outside) * (1 - fx) + at(grid, ix + 1, iz, outside) * fx) * (1 - fz)
                + (at(grid, ix, iz + 1, outside) * (1 - fx) + at(grid, ix + 1, iz + 1, outside) * fx) * fz;
    }
    private static float at(float[] grid, int x, int z, float outside) {
        return x < 0 || z < 0 || x >= SIZE || z >= SIZE ? outside : grid[z * SIZE + x];
    }
    static float smooth(float a, float b, float v) {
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
}
