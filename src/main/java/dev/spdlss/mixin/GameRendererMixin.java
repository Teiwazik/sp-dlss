package dev.spdlss.mixin;

import dev.spdlss.SpDlss;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void spdlss$beginFrame(RenderTickCounter tickCounter, CallbackInfo ci) {
        SpDlss.beginFrame();
        dev.spdlss.FrameGen.renderStart();
    }

    /** World depth is complete right before vanilla clears it for the first-person hand. */
    @Inject(method = "renderWorld", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/CommandEncoder;clearDepthTexture(Lcom/mojang/blaze3d/textures/GpuTexture;D)V"), require = 0)
    private void spdlss$beforeHandClear(RenderTickCounter tickCounter, CallbackInfo ci) {
        SpDlss.beforeHandDepthClear();
    }

    /** Liquid-glass backdrops go under the GUI: here the main framebuffer is current and holds the finished world. */
    @Inject(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"), require = 0)
    private void spdlss$glass(RenderTickCounter tickCounter, boolean tick, CallbackInfo ci) {
        dev.spdlss.GlassFx.flush();
    }

    @Inject(method = "getBasicProjectionMatrix", at = @At("RETURN"), cancellable = true)
    private void spdlss$jitter(float fov, CallbackInfoReturnable<Matrix4f> cir) {
        Matrix4f m = cir.getReturnValue();
        Matrix4f j = SpDlss.jitterProjection(m);
        if (j != m) cir.setReturnValue(j);
    }
}
