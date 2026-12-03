package dev.spdlss.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import dev.spdlss.SpDlss;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class WorldRendererMixin {
    private final Matrix4f spdlss$view = new Matrix4f();

    /** viewRotation = camera rotation; the projection (incl. bobbing and our jitter) was recorded by GameRendererMixin. */
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void spdlss$capture(GraphicsResourceAllocator allocator, DeltaTracker tickCounter, boolean renderBlockOutline,
                                CameraRenderState camera, Matrix4fc viewRotation, GpuBufferSlice fog, Vector4f fogColor,
                                boolean renderSky, ChunkSectionsToRender chunks, CallbackInfo ci) {
        Vec3 p = camera.pos;
        spdlss$view.set(viewRotation);
        SpDlss.captureCamera(spdlss$view, SpDlss.lastWorldProjection, p.x, p.y, p.z);
    }

    /**
     * Main pass, right before translucent terrain (glass, water, ice): depth holds only opaque geometry. Motion is
     * built from this depth, so what is seen through glass moves with its own depth, not with the glass pane.
     */
    @Inject(method = "lambda$addMainPass$0", require = 0, at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiling/ProfilerFiller;push(Ljava/lang/String;)V", args = "ldc=translucentTerrain"))
    private void spdlss$beforeTranslucent(CallbackInfo ci) {
        SpDlss.beforeTranslucent();
    }
}
