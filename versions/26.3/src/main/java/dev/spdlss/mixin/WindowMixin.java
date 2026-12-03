package dev.spdlss.mixin;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The frame-generation presenter's child window belongs to the render thread. It must be gone before the game
 * window is destroyed: with mods that move GLFW to another thread (Ixeris), destroying the parent would wait for the
 * render thread, which is itself waiting for the window to close.
 */
@Mixin(Window.class)
public class WindowMixin {
    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void spdlss$releasePresenter(CallbackInfo ci) {
        dev.spdlss.FrameGen.destroy();
    }
}
