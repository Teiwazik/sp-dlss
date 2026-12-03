package dev.spdlss.mixin;

import com.mojang.renderpearl.backend.opengl.GlSampler;
import dev.spdlss.MipBias;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Track every GL sampler object so the upscaling LOD bias can be applied to it (see {@link MipBias}). */
@Mixin(GlSampler.class)
public abstract class GlSamplerMixin {
    @Inject(method = "<init>", at = @At("TAIL"), require = 0)
    private void spdlss$created(CallbackInfo ci) {
        MipBias.register(((GlSampler) (Object) this).getId());
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void spdlss$closed(CallbackInfo ci) {
        GlSampler self = (GlSampler) (Object) this;
        if (!self.isClosed()) MipBias.unregister(self.getId());
    }
}
