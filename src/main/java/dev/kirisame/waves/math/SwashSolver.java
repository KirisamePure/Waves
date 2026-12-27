package dev.kirisame.waves.math;

import java.util.Arrays;

/**
 * Thin-layer swash on the shoreline graph: water enters land only from ocean nodes, gains and loses momentum,
 * runs around rocks, drains back and soaks away. Volume-limited fluxes keep every depth finite and non-negative.
 * All state is in flat arrays, so a step allocates nothing.
 */
public final class SwashSolver {
    public static final double STEP = .025;
    private static final float GRAVITY = 9.81f, FILM = .002f;
    public final int count;
    /** Neighbor towards +x / +z, or -1. */
    public final int[] right, down;
    public final float[] ground, depth, previousDepth, foam, previousFoam, wet;
    /** Ocean surface at sea nodes. Read-only for the solver: run-up never moves the original ocean edge. */
    public final float[] head;
    /** Fraction of the layer lost per second, on top of the configured drain. Grows towards the reach limit. */
    public final float[] sink;
    public final boolean[] sea;
    public final float[] velocityX, velocityZ;
    private final float[] fluxX, fluxZ, outflow, foamMass;

    public SwashSolver(int count) {
        this.count = count;
        right = new int[count]; down = new int[count];
        Arrays.fill(right, -1); Arrays.fill(down, -1);
        ground = new float[count]; depth = new float[count]; previousDepth = new float[count];
        foam = new float[count]; previousFoam = new float[count]; wet = new float[count];
        head = new float[count]; sink = new float[count]; sea = new boolean[count];
        velocityX = new float[count]; velocityZ = new float[count];
        fluxX = new float[count]; fluxZ = new float[count]; outflow = new float[count]; foamMass = new float[count];
    }

    public void copyState(int to, SwashSolver from, int source) {
        depth[to] = from.depth[source]; previousDepth[to] = from.previousDepth[source];
        foam[to] = from.foam[source]; previousFoam[to] = from.previousFoam[source]; wet[to] = from.wet[source];
        velocityX[to] = from.velocityX[source]; velocityZ[to] = from.velocityZ[source];
    }

    /** Keep the state before a tick, for rendering between ticks. */
    public void beginTick() {
        System.arraycopy(depth, 0, previousDepth, 0, count);
        System.arraycopy(foam, 0, previousFoam, 0, count);
    }

    /** @param retreat backwash time in seconds; larger values keep the sheet on land for longer */
    public void step(float dt, float spacing, float retreat) {
        Arrays.fill(outflow, 0);
        flux(right, velocityX, fluxX, dt, spacing);
        flux(down, velocityZ, fluxZ, dt, spacing);
        for (int i = 0; i < count; i++) {
            foamMass[i] = foam[i] * depth[i];
            // No node gives away more water than it holds. The ocean is an unlimited reservoir.
            outflow[i] = sea[i] || outflow[i] <= depth[i] ? 1 : depth[i] / outflow[i];
        }
        transfer(right, fluxX);
        transfer(down, fluxZ);
        float drain = .28f / Math.max(.05f, retreat), foamDecay = (float) Math.exp(-dt / 2.4), dry = dt / 9;
        for (int i = 0; i < count; i++) {
            if (sea[i]) { depth[i] = 0; foam[i] = 0; continue; }
            float before = previousDepth[i], d = depth[i];
            float concentration = d > 1e-5f ? Math.min(1, foamMass[i] / d) * foamDecay : 0;
            d = d / (1 + dt * (drain + sink[i])) - .006f * dt;
            if (!(d > FILM)) { d = 0; concentration = 0; }
            else if (before <= FILM) concentration = Math.max(concentration, .8f); // Churned leading edge.
            depth[i] = d; foam[i] = concentration;
            wet[i] = d > .01f ? 1 : Math.max(0, wet[i] - dry);
        }
    }

    private float surface(int i) { return sea[i] ? head[i] : ground[i] + depth[i]; }

    private void flux(int[] next, float[] velocity, float[] flux, float dt, float spacing) {
        float limit = .45f * spacing / dt;
        for (int i = 0; i < count; i++) {
            int j = next[i];
            flux[i] = 0;
            if (j < 0 || (sea[i] && sea[j])) { velocity[i] = 0; continue; }
            // Water falls over a ledge from the ledge's own height, not from the far lower surface.
            float bed = sea[i] ? ground[j] : sea[j] ? ground[i] : Math.max(ground[i], ground[j]);
            float a = Math.max(0, surface(i) - bed), b = Math.max(0, surface(j) - bed);
            float layer = Math.max(a, b);
            if (layer <= FILM) { velocity[i] = 0; continue; }
            float u = velocity[i] + GRAVITY * (a - b) / spacing * dt;
            u /= 1 + dt * (.5f + .025f * Math.abs(u) / Math.max(.02f, layer));
            u = Math.clamp(u, -limit, limit);
            float upstream = u > 0 ? a : b;
            if (upstream <= 0) { velocity[i] = 0; continue; }
            velocity[i] = u;
            float volume = u * upstream * dt / spacing;
            flux[i] = volume;
            if (volume > 0) outflow[i] += volume; else outflow[j] -= volume;
        }
    }

    private void transfer(int[] next, float[] flux) {
        for (int i = 0; i < count; i++) {
            float volume = flux[i];
            if (volume == 0) continue;
            int from = volume > 0 ? i : next[i], to = volume > 0 ? next[i] : i;
            volume = Math.abs(volume) * outflow[from];
            // Breaking ocean water arrives aerated; water already on land carries its own foam along.
            float mass = volume * (sea[from] ? .75f : foam[from]);
            if (!sea[from]) { depth[from] = Math.max(0, depth[from] - volume); foamMass[from] = Math.max(0, foamMass[from] - mass); }
            if (!sea[to]) { depth[to] += volume; foamMass[to] += mass; }
        }
    }
}
