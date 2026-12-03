package dev.spdlss.mixin;

import dev.spdlss.ParticleMotion;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records where each visible billboard particle is drawn this frame (for particle motion vectors). */
@Mixin(SingleQuadParticle.class)
public abstract class BillboardParticleMixin {
    @Inject(method = "extract(Lnet/minecraft/client/renderer/state/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V",
            at = @At("HEAD"), require = 0)
    private void spdlss$record(QuadParticleRenderState submittable, Camera camera, float tickDelta, CallbackInfo ci) {
        if (!ParticleMotion.recording()) return;
        SingleQuadParticle self = (SingleQuadParticle) (Object) this;
        ParticleAccessor p = (ParticleAccessor) self;
        double x = p.spdlss$lastX() + (p.spdlss$x() - p.spdlss$lastX()) * tickDelta;
        double y = p.spdlss$lastY() + (p.spdlss$y() - p.spdlss$lastY()) * tickDelta;
        double z = p.spdlss$lastZ() + (p.spdlss$z() - p.spdlss$lastZ()) * tickDelta;
        ParticleMotion.record(self, x, y, z, self.getQuadSize(tickDelta));
    }
}
