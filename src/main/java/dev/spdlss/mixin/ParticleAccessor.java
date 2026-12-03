package dev.spdlss.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Particle.class)
public interface ParticleAccessor {
    @Accessor("lastX") double spdlss$lastX();
    @Accessor("lastY") double spdlss$lastY();
    @Accessor("lastZ") double spdlss$lastZ();
    @Accessor("x") double spdlss$x();
    @Accessor("y") double spdlss$y();
    @Accessor("z") double spdlss$z();
}
