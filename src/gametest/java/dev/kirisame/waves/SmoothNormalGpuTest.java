package dev.kirisame.waves;

import dev.kirisame.waves.math.ShaderPatcher;
import dev.kirisame.waves.render.NativeWaves;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.*;

/** Renders a ridge of two quads with a pack-style derivative normal, before and after the fragment patch. */
final class SmoothNormalGpuTest {
    private static final int SIZE = 64;
    private static final String PACK = """
            #version 330 core
            in vec3 test_view; in vec3 test_other; out vec4 test_color; uniform float test_mode;
            void main() {
                vec3 p = test_mode > 1.5 ? test_other : test_mode > 0.5 ? test_view + vec3(1800.0, 60.0, -2000.0) : test_view;
                vec3 n = cross(dFdx(p), dFdy(p));
                test_color = vec4(n / max(length(n), 1e-20), 1.0);
            }
            """;
    /** Looking down -z at a roof with its ridge in the middle; vertex normals are those of the smooth hill. */
    private static final String VERTEX = """
            #version 330 core
            out vec3 test_view; out vec3 test_other; uniform float test_water;
            out vec3 waves_replacement_pos; out float waves_replacement_water; out vec3 waves_smooth_pos; out vec3 waves_smooth_view;
            out vec3 waves_smooth_normal; out vec3 waves_smooth_normal_view; out vec3 waves_film;
            void main() {
                int i = gl_VertexID; float x = float(i / 2) - 1.0, y = float(i % 2) * 2.0 - 1.0;
                test_view = vec3(x, y, -5.0 - 0.5 * abs(x)); test_other = vec3(x * 0.1, y * 0.3, x * 0.7 + y);
                vec3 n = normalize(vec3(x * 0.5, 0.0, 1.0));
                waves_replacement_pos = waves_smooth_pos = waves_smooth_view = test_view; waves_replacement_water = test_water;
                waves_smooth_normal = waves_smooth_normal_view = n; waves_film = vec3(1.0, 0.0, 0.0);
                gl_Position = vec4(x, y, 0.0, 1.0);
            }
            """;

    static void verify() {
        String patched = ShaderPatcher.patchFragment(PACK, NativeWaves.resource("surface_mask.glsl")).replace("varying ", "in ").replace("texture2D(", "texture(");
        double facets = step(VERTEX, PACK, 0, 1), view = step(VERTEX, patched, 0, 1), world = step(VERTEX, patched, 1, 1);
        double other = step(VERTEX, patched, 2, 1) - step(VERTEX, PACK, 2, 1), stone = step(VERTEX, patched, 0, 0);
        WavesClient.LOGGER.info("SMOOTH_NORMAL_GPU facets={} view={} world={} otherChange={} nonWater={}", facets, view, world, other, stone);
        if (facets < .7) throw new AssertionError("The control does not show the facets: " + facets);
        if (view > .05 || world > .05) throw new AssertionError("Water normals still jump between triangles: " + view + ", " + world);
        if (Math.abs(other) > 1e-4 || Math.abs(stone - facets) > 1e-4) throw new AssertionError("Unrelated derivatives changed");
        WavesClient.LOGGER.info("SMOOTH_NORMAL_GPU_PASS");
    }

    /** Largest change of the normal between neighbouring pixels of the middle row. */
    private static double step(String vertex, String fragment, float mode, float water) {
        int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM), previousArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING), previousRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), blend = GL11.glIsEnabled(GL11.GL_BLEND), cull = GL11.glIsEnabled(GL11.GL_CULL_FACE), scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] viewport = new int[4]; GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        int program = GL20.glCreateProgram(), array = GL30.glGenVertexArrays(), buffer = GL30.glGenFramebuffers(), texture = GL11.glGenTextures();
        int[] shaders = {compile(GL20.GL_VERTEX_SHADER, vertex), compile(GL20.GL_FRAGMENT_SHADER, fragment)};
        try {
            for (int shader : shaders) GL20.glAttachShader(program, shader);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0) throw new AssertionError(GL20.glGetProgramInfoLog(program));
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, SIZE, SIZE, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (java.nio.ByteBuffer) null);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, buffer);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture, 0);
            GL11.glViewport(0, 0, SIZE, SIZE);
            GL11.glDisable(GL11.GL_DEPTH_TEST); GL11.glDisable(GL11.GL_BLEND); GL11.glDisable(GL11.GL_CULL_FACE); GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL20.glUseProgram(program); GL30.glBindVertexArray(array);
            GL20.glUniform1f(GL20.glGetUniformLocation(program, "test_mode"), mode);
            GL20.glUniform1f(GL20.glGetUniformLocation(program, "test_water"), water);
            GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 6);
            var pixels = BufferUtils.createFloatBuffer(SIZE * 4);
            GL11.glReadPixels(0, SIZE / 2, SIZE, 1, GL11.GL_RGBA, GL11.GL_FLOAT, pixels);
            double most = 0;
            for (int i = 1; i < SIZE; i++) {
                double sum = 0;
                for (int k = 0; k < 3; k++) { double d = pixels.get(i * 4 + k) - pixels.get(i * 4 - 4 + k); sum += d * d; }
                if (pixels.get(i * 4 + 3) != 1) throw new AssertionError("Pixel " + i + " was not drawn");
                most = Math.max(most, Math.sqrt(sum));
            }
            return most;
        } finally {
            GL20.glUseProgram(previousProgram); GL30.glBindVertexArray(previousArray); GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousTexture);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw); GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousRead);
            GL11.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            if (depth) GL11.glEnable(GL11.GL_DEPTH_TEST);
            if (blend) GL11.glEnable(GL11.GL_BLEND);
            if (cull) GL11.glEnable(GL11.GL_CULL_FACE);
            if (scissor) GL11.glEnable(GL11.GL_SCISSOR_TEST);
            for (int shader : shaders) GL20.glDeleteShader(shader);
            GL20.glDeleteProgram(program); GL30.glDeleteVertexArrays(array); GL30.glDeleteFramebuffers(buffer); GL11.glDeleteTextures(texture);
        }
    }
    private static int compile(int type, String source) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source); GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) throw new AssertionError(GL20.glGetShaderInfoLog(shader) + "\n" + source);
        return shader;
    }
}
