package dev.spdlss.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.spdlss.FrameGen;
import dev.spdlss.LowLatency;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.3+: the OpenGL surface presents with SDL_GL_SwapWindow; input is polled in Minecraft.run. */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlSurface")
public class RenderSystemMixin {
    @Inject(method = "present", at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDLVideo;SDL_GL_SwapWindow(J)Z"), require = 0)
    private void spdlss$beforeSwap(CallbackInfo ci) {
        LowLatency.endFrame();
    }

    /** Frame generation presents through its own D3D12 swap chain instead. */
    @WrapOperation(method = "present", at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDLVideo;SDL_GL_SwapWindow(J)Z"), require = 0)
    private boolean spdlss$swap(long window, Operation<Boolean> original) {
        if (FrameGen.swap(window)) return true;
        return original.call(window);
    }
}
