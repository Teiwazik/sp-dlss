package dev.spdlss.mixin;

import dev.spdlss.SpDlss;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
    /** 26.1+: the frame state (camera with jitter, particles) is extracted before rendering, so the frame starts here. */
    @Inject(method = "extract", at = @At("HEAD"))
    private void spdlss$beginFrame(DeltaTracker tickCounter, boolean tick, CallbackInfo ci) {
        SpDlss.beginFrame();
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void spdlss$renderStart(DeltaTracker tickCounter, CallbackInfo ci) {
        dev.spdlss.FrameGen.renderStart();
    }

    /** World depth is complete right before vanilla clears it for the first-person hand. */
    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/CommandEncoder;clearDepthTexture(Lcom/mojang/blaze3d/textures/GpuTexture;D)V"), require = 0)
    private void spdlss$beforeHandClear(DeltaTracker tickCounter, CallbackInfo ci) {
        SpDlss.beforeHandDepthClear();
    }

    /** Liquid-glass backdrops go under the GUI: here the main framebuffer is current and holds the finished world. */
    @Inject(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"), require = 0)
    private void spdlss$glass(DeltaTracker tickCounter, boolean tick, CallbackInfo ci) {
        dev.spdlss.GlassFx.flush();
    }

    /** 26.1+: the world projection (camera projection with view bobbing) is uploaded here; remember it for motion. */
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"), require = 0)
    private Matrix4f spdlss$worldProjection(Matrix4f m) {
        SpDlss.lastWorldProjection.set(m);
        return m;
    }
}
