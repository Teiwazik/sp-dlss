package dev.spdlss.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.spdlss.SpDlss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Replaces RenderScale's FSR / bilinear upscale of the low-res world with DLSS. */
@Pseudo
@Mixin(targets = "dev.zelo.renderscale.RenderScale", remap = false)
public class RenderScaleBlitMixin {
    @Inject(method = "blitAndBlendToTexture", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void spdlss$upscale(RenderTarget input, RenderTarget output, FilterMode filter, CallbackInfo ci) {
        if (SpDlss.onBlit(input, output)) ci.cancel();
    }
}
