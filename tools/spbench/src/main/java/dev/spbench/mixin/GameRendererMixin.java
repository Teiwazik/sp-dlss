package dev.spbench.mixin;

import dev.spbench.SPBench;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
    @Inject(method = "render(Lnet/minecraft/client/render/RenderTickCounter;Z)V", at = @At("HEAD"))
    private void spbench$pre(RenderTickCounter counter, boolean tick, CallbackInfo ci) {
        SPBench.preFrame();
        dev.spbench.GpuTimer.begin("frame_render");
    }

    @Inject(method = "render(Lnet/minecraft/client/render/RenderTickCounter;Z)V", at = @At("TAIL"))
    private void spbench$post(RenderTickCounter counter, boolean tick, CallbackInfo ci) {
        dev.spbench.GpuTimer.end("frame_render");
        SPBench.postFrame();
    }
}
