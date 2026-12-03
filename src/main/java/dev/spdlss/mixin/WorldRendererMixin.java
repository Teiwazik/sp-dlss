package dev.spdlss.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import dev.spdlss.SpDlss;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.memory.ObjectAllocator;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldRenderer.class)
public class WorldRendererMixin {
    /** args: positionMatrix = camera rotation (view), projectionMatrix = world projection incl. bobbing (and our jitter). */
    @Inject(method = "render", at = @At("HEAD"))
    private void spdlss$capture(ObjectAllocator allocator, RenderTickCounter tickCounter, boolean renderBlockOutline,
                                Camera camera, Matrix4f positionMatrix, Matrix4f projectionMatrix, Matrix4f cullProjection,
                                GpuBufferSlice fog, Vector4f fogColor, boolean renderSky, CallbackInfo ci) {
        Vec3d p = camera.getCameraPos();
        SpDlss.captureCamera(positionMatrix, projectionMatrix, p.x, p.y, p.z);
    }

    /**
     * Main pass, right before translucent terrain (glass, water, ice): depth holds only opaque geometry. Motion is
     * built from this depth, so what is seen through glass moves with its own depth, not with the glass pane.
     * Bound to the profiler section name, which survives other mods replacing the terrain draw itself.
     */
    @Inject(method = "method_62214", require = 0, at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiler/Profiler;push(Ljava/lang/String;)V", args = "ldc=translucent"))
    private void spdlss$beforeTranslucent(CallbackInfo ci) {
        SpDlss.beforeTranslucent();
    }
}
