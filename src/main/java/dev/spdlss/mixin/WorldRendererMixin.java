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
}
