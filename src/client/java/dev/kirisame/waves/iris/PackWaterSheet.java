package dev.kirisame.waves.iris;

import dev.kirisame.waves.render.RunupSurface;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ChunkShaderInterface;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.irisshaders.iris.pipeline.programs.SodiumShader;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.vertices.NormI8;
import net.irisshaders.iris.vertices.NormalHelper;
import net.irisshaders.iris.vertices.sodium.terrain.ChunkVertexExtension;
import org.joml.Vector2f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

/**
 * Draws the run-up sheet as part of the shader pack's own water pass: same program, framebuffer, blending and water
 * material ID as the sea next to it, so the pack cannot tell the two apart. Only loaded when Iris is installed.
 */
public final class PackWaterSheet {
    /** Terrain vertices are stored relative to 16-block sections, at most 8x4x8 of them for one draw offset. */
    private static final int SECTION = 16, HALF = 8 * SECTION, HALF_HEIGHT = 2 * SECTION;
    /** Attribute location Iris gives the packed normal and tangent. */
    private static final int NORMAL_INDEX = 10;
    private static final int[] TRIANGLES = {0, 1, 2, 2, 3, 0};

    /** Quads for one horizontal quarter around the camera. */
    private static final class Quarter {
        long memory; int capacity, bytes;
        long reserve(int size) {
            if (bytes + size > capacity) {
                capacity = Math.max(1 << 16, Math.max(capacity * 2, bytes + size));
                memory = MemoryUtil.nmemReallocChecked(memory, capacity);
            }
            return memory + bytes;
        }
    }
    private static final Quarter[] quarters = {new Quarter(), new Quarter(), new Quarter(), new Quarter()};
    private static final ChunkVertexEncoder.Vertex[] encoded = ChunkVertexEncoder.Vertex.uninitializedQuad();
    /** x, y, z, u, v, film, nx, ny, nz for each corner of the quad being collected. */
    private static final float[][] quad = new float[4][9];
    private static final Vector2f octahedral = new Vector2f(), tangent = new Vector2f();
    private static final Vector4f east = new Vector4f(1, 0, 0, 1);
    private static int corners, color, light, blockId, normalOffset, stride;
    private static byte renderType;
    private static float offsetY;
    private static boolean separateAo, singleLayer;
    private static ChunkVertexEncoder encoder;
    private static int vertexArray, vertexBuffer, indexBuffer, indexedQuads;

    private PackWaterSheet() {}

    /** Called at the end of every terrain pass, while its program is still bound. */
    public static void draw(TerrainRenderPass pass, ChunkShaderInterface shader, ChunkVertexType type) {
        if (!(shader instanceof SodiumShader) || ShadowRenderingState.areShadowsCurrentlyBeingRendered() || !RunupSurface.usePackWater()) return;
        if (pass == DefaultTerrainRenderPasses.CUTOUT) {
            if (singleLayer && draw(shader, type, -1, (byte) 0, RunupSurface::emitPackFoam)) RunupSurface.packFoamDrawn();
        } else if (pass.isTranslucent()) {
            // Such packs shade one translucent surface per pixel later on instead of blending layers here. Foam on top
            // of the water would replace it and come out as dark glass, so it goes with the opaque terrain.
            singleLayer = !GL11.glIsEnabled(GL11.GL_BLEND) || GL11.glGetInteger(GL14.GL_BLEND_DST_RGB) == GL11.GL_ZERO;
            if (draw(shader, type, (int) IrisBridge.waterId(), (byte) 1, RunupSurface::emitPackWater)) RunupSurface.packWaterDrawn();
        }
    }
    /** @param kind Iris render type: 1 marks fluids */
    private static boolean draw(ChunkShaderInterface shader, ChunkVertexType type, int id, byte kind, Runnable emitter) {
        int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM), marker = GL20.glGetUniformLocation(program, "waves_sheet");
        if (marker < 0) return false;
        var format = type.getVertexFormat();
        encoder = type.getEncoder(); stride = format.getStride(); blockId = id; renderType = kind;
        separateAo = WorldRenderingSettings.INSTANCE.shouldUseSeparateAo();
        normalOffset = -1;
        for (var binding : format.getShaderBindings()) if (binding.getIndex() == NORMAL_INDEX) normalOffset = binding.getPointer();
        for (Quarter quarter : quarters) quarter.bytes = 0;
        corners = 0;
        offsetY = RunupSurface.seaRelativeY() - HALF_HEIGHT;
        emitter.run();

        int previousArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING), previousBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int most = 0;
        for (Quarter quarter : quarters) most = Math.max(most, quarter.bytes / (stride * 4));
        if (most > 0) {
            if (vertexArray == 0) { vertexArray = GL30.glGenVertexArrays(); vertexBuffer = GL15.glGenBuffers(); indexBuffer = GL15.glGenBuffers(); }
            GL30.glBindVertexArray(vertexArray);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vertexBuffer);
            indices(most);
            for (int i = 0; i < 16; i++) GL20.glDisableVertexAttribArray(i);
            for (var binding : format.getShaderBindings()) {
                if (binding.isIntType()) GL30.glVertexAttribIPointer(binding.getIndex(), binding.getCount(), binding.getFormat(), binding.getStride(), binding.getPointer());
                else GL20.glVertexAttribPointer(binding.getIndex(), binding.getCount(), binding.getFormat(), binding.isNormalized(), binding.getStride(), binding.getPointer());
                GL20.glEnableVertexAttribArray(binding.getIndex());
            }
            GL20.glUniform1f(marker, 1);
            for (int i = 0; i < 4; i++) {
                if (quarters[i].bytes == 0) continue;
                GL15.nglBufferData(GL15.GL_ARRAY_BUFFER, quarters[i].bytes, quarters[i].memory, GL15.GL_STREAM_DRAW);
                shader.setRegionOffset((i & 1) == 0 ? -HALF : 0, offsetY, (i & 2) == 0 ? -HALF : 0);
                GL11.glDrawElements(GL11.GL_TRIANGLES, quarters[i].bytes / (stride * 4) * 6, GL11.GL_UNSIGNED_INT, 0);
            }
            GL20.glUniform1f(marker, 0);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, previousBuffer);
            GL30.glBindVertexArray(previousArray);
        }
        return true;
    }

    private static void indices(int quads) {
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
        if (quads <= indexedQuads) return;
        indexedQuads = Math.max(4096, quads * 2);
        var data = MemoryUtil.memAllocInt(indexedQuads * 6);
        for (int q = 0; q < indexedQuads; q++) for (int corner : TRIANGLES) data.put(q * 4 + corner);
        GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, data.flip(), GL15.GL_STATIC_DRAW);
        MemoryUtil.memFree(data);
    }

    public static void style(int rgb, int packedLight) {
        color = (rgb & 0xFF) << 16 | rgb & 0xFF00 | rgb >> 16 & 0xFF; light = packedLight;
    }
    /** One corner in camera-relative space; every fourth completes a counter-clockwise quad. */
    public static void vertex(float x, float y, float z, float u, float v, float film, float nx, float ny, float nz) {
        float[] p = quad[corners++];
        p[0] = x; p[1] = y; p[2] = z; p[3] = u; p[4] = v; p[5] = film; p[6] = nx; p[7] = ny; p[8] = nz;
        if (corners == 4) { corners = 0; flush(); }
    }
    private static void flush() {
        float centerX = (quad[0][0] + quad[2][0]) / 2, centerY = (quad[0][1] + quad[2][1]) / 2, centerZ = (quad[0][2] + quad[2][2]) / 2;
        int quarter = (centerX >= 0 ? 1 : 0) + (centerZ >= 0 ? 2 : 0);
        float originX = (quarter & 1) == 0 ? -HALF : 0, originZ = (quarter & 2) == 0 ? -HALF : 0;
        int sectionX = section(centerX - originX, 8), sectionY = section(centerY - offsetY, 4), sectionZ = section(centerZ - originZ, 8);
        for (int i = 0; i < 4; i++) {
            float[] p = quad[i]; var out = encoded[i];
            out.x = p[0] - originX - sectionX * SECTION; out.y = p[1] - offsetY - sectionY * SECTION; out.z = p[2] - originZ - sectionZ * SECTION;
            out.u = p[3]; out.v = p[4]; out.light = light;
            int film = Math.clamp(Math.round(p[5] * 255), 0, 255);
            out.color = color | film << 24; out.ao = separateAo ? film / 255f : 1;
        }
        int blockX = (int) Math.floor(centerX - originX) & 15, blockY = (int) Math.floor(centerY - offsetY) & 15, blockZ = (int) Math.floor(centerZ - originZ) & 15;
        for (var vertex : encoded) {
            var extension = (ChunkVertexExtension) vertex;
            extension.iris$setData((byte) 0, renderType, blockId, blockX, blockY, blockZ);
            extension.iris$ignoresMidBlock(false);
        }
        int bytes = stride * 4;
        long target = quarters[quarter].reserve(bytes);
        encoder.write(target, 0, encoded, sectionX << 5 | sectionZ << 2 | sectionY);
        quarters[quarter].bytes += bytes;
        if (normalOffset < 0) return;
        // Iris stores one face normal per quad; the sheet needs the smooth one at every corner.
        for (int i = 0; i < 4; i++) {
            float[] p = quad[i];
            NormalHelper.octahedronEncode(octahedral, p[6], p[7], p[8]);
            boolean alongX = Math.abs(p[6]) < .9f;
            NormalHelper.tangentEncode(tangent, alongX ? east.set(1, 0, 0, 1) : east.set(0, 0, 1, 1));
            MemoryUtil.memPutInt(target + (long) i * stride + normalOffset, NormI8.pack(octahedral.x, octahedral.y, tangent.x, tangent.y));
        }
    }
    private static int section(float position, int count) { return Math.clamp((int) Math.floor(position / SECTION), 0, count - 1); }

    public static void close() {
        for (Quarter quarter : quarters) { MemoryUtil.nmemFree(quarter.memory); quarter.memory = 0; quarter.capacity = quarter.bytes = 0; }
        if (vertexArray != 0) { GL30.glDeleteVertexArrays(vertexArray); GL15.glDeleteBuffers(vertexBuffer); GL15.glDeleteBuffers(indexBuffer); }
        vertexArray = vertexBuffer = indexBuffer = indexedQuads = 0;
    }
}
