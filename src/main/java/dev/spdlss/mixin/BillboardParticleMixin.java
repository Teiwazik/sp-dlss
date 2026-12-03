package dev.spdlss.mixin;

import dev.spdlss.ParticleMotion;
import net.minecraft.client.particle.BillboardParticle;
import net.minecraft.client.particle.BillboardParticleSubmittable;
import net.minecraft.client.render.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records where each visible billboard particle is drawn this frame (for particle motion vectors). */
@Mixin(BillboardParticle.class)
public abstract class BillboardParticleMixin {
    @Inject(method = "render(Lnet/minecraft/client/particle/BillboardParticleSubmittable;Lnet/minecraft/client/render/Camera;F)V",
            at = @At("HEAD"), require = 0)
    private void spdlss$record(BillboardParticleSubmittable submittable, Camera camera, float tickDelta, CallbackInfo ci) {
        if (!ParticleMotion.recording()) return;
        BillboardParticle self = (BillboardParticle) (Object) this;
        ParticleAccessor p = (ParticleAccessor) self;
        double x = p.spdlss$lastX() + (p.spdlss$x() - p.spdlss$lastX()) * tickDelta;
        double y = p.spdlss$lastY() + (p.spdlss$y() - p.spdlss$lastY()) * tickDelta;
        double z = p.spdlss$lastZ() + (p.spdlss$z() - p.spdlss$lastZ()) * tickDelta;
        ParticleMotion.record(self, x, y, z, self.getSize(tickDelta));
    }
}
