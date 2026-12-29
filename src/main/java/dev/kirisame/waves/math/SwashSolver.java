package dev.kirisame.waves.math;

import java.util.Arrays;

/**
 * Thin-layer swash on the shoreline graph: water enters land only from ocean nodes, gains and loses momentum,
 * runs around rocks, drains back and soaks away. Volume-limited fluxes keep every depth finite and non-negative.
 *
 * <p>Nodes are ordered fine land, coarse land, ocean. Fine land steps twice per tick; coarse land, with twice the
 * spacing, once. All state is in flat arrays, so a tick allocates nothing.
 */
public final class SwashSolver {
    public static final double TICK = .05;
    private static final float GRAVITY = 9.81f, FILM = .002f;
    public final int count, fine, land;
    public final float[] ground, depth, previousDepth, wet;
    /** Ocean surface at sea nodes. Read-only for the solver: run-up never moves the original ocean edge. */
    public final float[] head;
    /** Fraction of the layer lost per second, on top of the configured drain. Grows towards the reach limit. */
    public final float[] sink;
    /** Horizontal area represented by a node. */
    public final float[] area;
    // Foam is stored as covered depth, so it moves and mixes with the water without extra passes.
    private final float[] foam, previousFoam, outflow;

    private int edges, fineEdges;
    private int[] from = new int[64], to = new int[64];
    private float[] length = new float[64], bed, velocity, flux;

    public SwashSolver(int fine, int coarse, int sea) {
        this.fine = fine; land = fine + coarse; count = land + sea;
        ground = new float[count]; head = new float[count];
        depth = new float[land]; previousDepth = new float[land]; wet = new float[land];
        sink = new float[land]; area = new float[land];
        foam = new float[land]; previousFoam = new float[land]; outflow = new float[land];
        Arrays.fill(area, .0625f);
    }

    public boolean isSea(int node) { return node >= land; }

    /** Connects neighbors. Add every fine edge before the first coarse one, then call {@link #seal()}. */
    public void connect(int a, int b, float spacing, boolean coarse) {
        if (isSea(a) && isSea(b)) return;
        if (!coarse && fineEdges != edges) throw new IllegalStateException("Fine edges must come first");
        if (edges == from.length) {
            from = Arrays.copyOf(from, edges * 2); to = Arrays.copyOf(to, edges * 2); length = Arrays.copyOf(length, edges * 2);
        }
        from[edges] = a; to[edges] = b; length[edges++] = spacing;
        if (!coarse) fineEdges = edges;
    }
    public void seal() {
        bed = new float[edges]; velocity = new float[edges]; flux = new float[edges];
        for (int e = 0; e < edges; e++) {
            int a = from[e], b = to[e];
            // Water falls over a ledge from the ledge's own height, not from the far lower surface.
            bed[e] = isSea(a) ? ground[b] : isSea(b) ? ground[a] : Math.max(ground[a], ground[b]);
        }
    }

    public void copyState(int to, SwashSolver other, int source) {
        depth[to] = other.depth[source]; previousDepth[to] = other.previousDepth[source];
        foam[to] = other.foam[source]; previousFoam[to] = other.previousFoam[source]; wet[to] = other.wet[source];
    }
    public void clear() {
        Arrays.fill(depth, 0); Arrays.fill(previousDepth, 0); Arrays.fill(foam, 0); Arrays.fill(previousFoam, 0); Arrays.fill(wet, 0);
        if (velocity != null) Arrays.fill(velocity, 0);
    }

    public float depth(int i, float partial) { return previousDepth[i] + (depth[i] - previousDepth[i]) * partial; }
    /** Covered fraction, 0..1. */
    public float foam(int i, float partial) {
        float d = depth(i, partial);
        return d <= FILM ? 0 : Math.min(1, (previousFoam[i] + (foam[i] - previousFoam[i]) * partial) / d);
    }

    /** @param retreat backwash time in seconds; larger values keep the sheet on land for longer */
    public void tick(float retreat) {
        System.arraycopy(depth, 0, previousDepth, 0, land);
        System.arraycopy(foam, 0, previousFoam, 0, land);
        float half = (float) TICK / 2;
        advance(0, fineEdges, 0, fine, half, retreat);
        advance(0, fineEdges, 0, fine, half, retreat);
        if (edges > fineEdges) advance(fineEdges, edges, fine, land, (float) TICK, retreat);
    }

    private void advance(int firstEdge, int lastEdge, int first, int last, float dt, float retreat) {
        Arrays.fill(outflow, 0);
        for (int e = firstEdge; e < lastEdge; e++) {
            int a = from[e], b = to[e];
            float layerA = Math.max(0, surface(a) - bed[e]), layerB = Math.max(0, surface(b) - bed[e]);
            float layer = Math.max(layerA, layerB), spacing = length[e];
            flux[e] = 0;
            if (layer <= FILM) { velocity[e] = 0; continue; }
            float u = velocity[e] + GRAVITY * (layerA - layerB) / spacing * dt;
            u /= 1 + dt * (.5f + .025f * Math.abs(u) / Math.max(.02f, layer));
            float limit = .45f * spacing / dt;
            u = Math.clamp(u, -limit, limit);
            float upstream = u > 0 ? layerA : layerB;
            if (upstream <= 0) { velocity[e] = 0; continue; }
            velocity[e] = u;
            float volume = u * upstream * dt * spacing;
            flux[e] = volume;
            int source = volume > 0 ? a : b;
            if (source < land) outflow[source] += Math.abs(volume);
        }
        // No node gives away more water than it holds. The ocean is an unlimited reservoir.
        for (int i = 0; i < land; i++) {
            float held = depth[i] * area[i];
            outflow[i] = outflow[i] <= held ? 1 : held / outflow[i];
        }
        for (int e = firstEdge; e < lastEdge; e++) {
            float volume = flux[e];
            if (volume == 0) continue;
            int source = volume > 0 ? from[e] : to[e], target = volume > 0 ? to[e] : from[e];
            volume = Math.abs(volume);
            // Breaking ocean water arrives aerated; water already on land carries its own foam along.
            float cover = .75f;
            if (source < land) {
                volume *= outflow[source];
                cover = depth[source] > 1e-5f ? Math.min(1, foam[source] / depth[source]) : 0;
                float lost = volume / area[source];
                depth[source] = Math.max(0, depth[source] - lost); foam[source] = Math.max(0, foam[source] - lost * cover);
            }
            if (target < land) { depth[target] += volume / area[target]; foam[target] += volume / area[target] * cover; }
        }
        float drain = .28f / Math.max(.05f, retreat), foamDecay = (float) Math.exp(-dt / 2.4), dry = dt / 9;
        for (int i = first; i < last; i++) {
            float d = depth[i];
            float cover = d > 1e-5f ? Math.min(1, foam[i] / d) * foamDecay : 0;
            d = d / (1 + dt * (drain + sink[i])) - .006f * dt;
            if (!(d > FILM)) { d = 0; cover = 0; }
            else if (previousDepth[i] <= FILM) cover = Math.max(cover, .8f); // Churned leading edge.
            depth[i] = d; foam[i] = cover * d;
            wet[i] = d > .01f ? 1 : Math.max(0, wet[i] - dry);
        }
    }

    private float surface(int i) { return i >= land ? head[i] : ground[i] + depth[i]; }
}
