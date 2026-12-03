package dev.spdlss.mixin;

import dev.spdlss.FrameGen;
import dev.spdlss.LowLatency;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The main loop polls input once per frame; the low-latency pacer sleeps right before that. */
@Mixin(Minecraft.class)
public class MinecraftLoopMixin {
    @Inject(method = "run", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V"), require = 0)
    private void spdlss$beforeInput(CallbackInfo ci) {
        FrameGen.frameStart();
        LowLatency.beginFrame();
    }
}
