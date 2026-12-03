package dev.spdlss.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.spdlss.FrameGen;
import dev.spdlss.LowLatency;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.1+: the frame is presented by GlDevice.presentFrame (glfwSwapBuffers); input is polled in Minecraft.run. */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice")
public class RenderSystemMixin {
    @Inject(method = "presentFrame", at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"), require = 0)
    private void spdlss$beforeSwap(CallbackInfo ci) {
        LowLatency.endFrame();
    }

    /** Frame generation presents through its own D3D12 swap chain instead. */
    @WrapOperation(method = "presentFrame", at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"), require = 0)
    private void spdlss$swap(long handle, Operation<Void> original) {
        if (!FrameGen.swap(handle)) original.call(handle);
    }
}
