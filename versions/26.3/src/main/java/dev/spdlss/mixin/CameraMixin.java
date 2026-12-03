package dev.spdlss.mixin;

import dev.spdlss.SpDlss;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.1+: the world projection is written into the camera render state every frame; DLSS jitter goes on it. */
@Mixin(Camera.class)
public class CameraMixin {
    @Inject(method = "extractRenderState", at = @At("RETURN"))
    private void spdlss$jitter(CameraRenderState state, net.minecraft.client.DeltaTracker deltaTracker, CallbackInfo ci) {
        Matrix4f m = state.projectionMatrix;
        if (m == null) return;
        Matrix4f j = SpDlss.jitterProjection(m);
        if (j != m) m.set(j);
    }
}
