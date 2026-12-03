package dev.spdlss;

import org.lwjgl.opengl.GL33C;

import java.util.Arrays;

/**
 * Texture LOD bias for upscaling.
 *
 * The world is rendered at a fraction of the output resolution, so the GPU picks mip levels for the *render*
 * resolution: distant textures (leaves, grass, ores) come out one mip level blurrier than at native resolution and
 * DLSS cannot recover detail that was never sampled. Standard fix (DLSS programming guide): bias texture LOD by
 * log2(renderWidth / outputWidth), e.g. -0.58 at 67%.
 *
 * Minecraft 1.21.11 samples every texture through GL sampler objects created by {@code GlSampler} (Sodium and Iris
 * terrain included), and a sampler's parameters override the texture's, so the bias is set on those samplers.
 */
public final class MipBias {
    private MipBias() {}

    private static int[] ids = new int[64];
    private static int count;
    private static float current;

    /** GlSampler constructor (render thread). */
    public static void register(int samplerId) {
        if (count == ids.length) ids = Arrays.copyOf(ids, count * 2);
        ids[count++] = samplerId;
        if (current != 0f) GL33C.glSamplerParameterf(samplerId, GL33C.GL_TEXTURE_LOD_BIAS, current);
    }

    /** GlSampler.close. */
    public static void unregister(int samplerId) {
        for (int i = 0; i < count; i++) {
            if (ids[i] == samplerId) { ids[i] = ids[--count]; return; }
        }
    }

    /** Render thread, once per frame. */
    public static void update(boolean upscaling, int renderWidth, int outputWidth) {
        float target = 0f;
        if (upscaling && Config.mipBias && renderWidth > 0 && outputWidth > renderWidth) {
            target = (float) (Math.log((double) renderWidth / outputWidth) / Math.log(2.0)) + Config.mipBiasOffset;
            target = Math.max(-3f, Math.min(0f, target));
            target = Math.round(target * 100f) / 100f;
        }
        if (target == current) return;
        current = target;
        for (int i = 0; i < count; i++) GL33C.glSamplerParameterf(ids[i], GL33C.GL_TEXTURE_LOD_BIAS, target);
    }

    public static float current() { return current; }
    public static int samplers() { return count; }
}
