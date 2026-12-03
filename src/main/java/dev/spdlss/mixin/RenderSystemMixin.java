package dev.spdlss.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.spdlss.FrameGen;
import dev.spdlss.LowLatency;
import net.minecraft.client.util.Window;
import net.minecraft.client.util.tracy.TracyFrameCapturer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * flipFrame = pollEvents; ...; glfwSwapBuffers; ...; pollEvents.
 * The post-swap pollEvents is where mouse/keyboard input for the next frame is read, so the low-latency pacer
 * sleeps right before it.
 */
@Mixin(RenderSystem.class)
public class RenderSystemMixin {
    @Inject(method = "flipFrame", at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V", remap = false), require = 0)
    private static void spdlss$beforeSwap(Window window, TracyFrameCapturer capturer, CallbackInfo ci) {
        LowLatency.endFrame();
    }

    @Inject(method = "flipFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents()V", ordinal = 1), require = 0)
    private static void spdlss$beforeInput(Window window, TracyFrameCapturer capturer, CallbackInfo ci) {
        FrameGen.frameStart();
        LowLatency.beginFrame();
    }

    /** Frame generation presents through its own D3D12 swap chain instead. */
    @WrapOperation(method = "flipFrame", at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V", remap = false), require = 0)
    private static void spdlss$swap(long handle, Operation<Void> original) {
        if (!FrameGen.swap(handle)) original.call(handle);
    }
}
