package dev.kirisame.waves.math;

/** Interpolation shared by the ocean mesh and the shoreline sheet. */
public final class RunupFlow {
    private RunupFlow() {}

    /** Original ocean triangles use this diagonal; shoreline edges reduce to exact linear interpolation. */
    public static double triangle(double h00, double h10, double h01, double h11, double x, double z) {
        return x + z <= 1 ? h00 + x * (h10 - h00) + z * (h01 - h00)
                : h11 + (1 - x) * (h01 - h11) + (1 - z) * (h10 - h11);
    }
}
