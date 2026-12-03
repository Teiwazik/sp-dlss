package dev.spdlss.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Particle.class)
public interface ParticleAccessor {
    @Accessor("xo") double spdlss$lastX();
    @Accessor("yo") double spdlss$lastY();
    @Accessor("zo") double spdlss$lastZ();
    @Accessor("x") double spdlss$x();
    @Accessor("y") double spdlss$y();
    @Accessor("z") double spdlss$z();
}
