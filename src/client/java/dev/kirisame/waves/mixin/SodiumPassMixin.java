package dev.kirisame.waves.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.gl.shader.ShaderConstants;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ChunkShaderOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Marks the one terrain program that can contain water, so the others compile without any Waves code. */
@Mixin(value = ShaderChunkRenderer.class, remap = false)
public abstract class SodiumPassMixin {
    @Inject(method = "createShaderConstants", at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/gl/shader/ShaderConstants$Builder;build()Lnet/caffeinemc/mods/sodium/client/gl/shader/ShaderConstants;"))
    private static void waves$waterPass(ChunkShaderOptions options, CallbackInfoReturnable<ShaderConstants> cir,
                                        @Local ShaderConstants.Builder constants) {
        if (options.pass().isTranslucent()) constants.add("WAVES_WATER_PASS");
    }
}
