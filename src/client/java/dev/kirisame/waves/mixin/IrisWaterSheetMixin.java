package dev.kirisame.waves.mixin;

import dev.kirisame.waves.iris.PackWaterSheet;
import net.caffeinemc.mods.sodium.client.gl.shader.GlProgram;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ChunkShaderInterface;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds the run-up sheet to the pack's water pass, right after the sea and before its program is released. */
@Mixin(value = ShaderChunkRenderer.class, remap = false)
public abstract class IrisWaterSheetMixin {
    @Shadow @Final protected ChunkVertexType vertexType;
    @Shadow protected GlProgram<ChunkShaderInterface> activeProgram;

    @Inject(method = "end", at = @At("HEAD"))
    private void waves$sheet(TerrainRenderPass pass, CallbackInfo ci) {
        if (activeProgram != null) PackWaterSheet.draw(pass, activeProgram.getInterface(), vertexType);
    }
}
