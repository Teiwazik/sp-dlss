package dev.spdlss;

import org.lwjgl.opengl.GL33C;

/**
 * Robust Contrast-Adaptive Sharpening (algorithm from AMD FidelityFX FSR 1 RCAS, MIT) applied to the DLSS output
 * while writing it into the game's full-resolution target. DLSS 3+/4 has no built-in sharpening.
 */
final class SharpenPass {
    private static final String FS = """
            #version 330 core
            uniform sampler2D uSrc;
            uniform float uSharp; // exp2(-stops): 1.0 = strongest
            out vec4 oColor;
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                ivec2 mx = textureSize(uSrc, 0) - 1;
                vec3 b = texelFetch(uSrc, clamp(p + ivec2(0, 1), ivec2(0), mx), 0).rgb;
                vec3 d = texelFetch(uSrc, clamp(p - ivec2(1, 0), ivec2(0), mx), 0).rgb;
                vec3 e = texelFetch(uSrc, p, 0).rgb;
                vec3 f = texelFetch(uSrc, clamp(p + ivec2(1, 0), ivec2(0), mx), 0).rgb;
                vec3 h = texelFetch(uSrc, clamp(p - ivec2(0, 1), ivec2(0), mx), 0).rgb;
                vec3 mn4 = min(min(b, d), min(f, h));
                vec3 mx4 = max(max(b, d), max(f, h));
                vec3 hitMin = mn4 / (4.0 * mx4 + 1e-5);
                vec3 hitMax = (1.0 - mx4) / (4.0 * mn4 - 4.0 - 1e-5);
                vec3 lobeRGB = max(-hitMin, hitMax);
                float lobe = max(-0.1875, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0)) * uSharp;
                vec3 c = (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);
                oColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
            """;

    private final GlStateSnapshot state = new GlStateSnapshot();
    private int program, vao, fbo, locSrc, locSharp;

    /** @param amount 0..1 user sharpness; mapped to RCAS stops (1 -> 0 stops, 0.5 -> 1 stop, ...) */
    void run(int srcTex, int dstTex, int w, int h, float amount) {
        if (program == 0) {
            program = GlStateSnapshot.program(GlStateSnapshot.FULLSCREEN_VS, FS, "sharpen pass");
            locSrc = GL33C.glGetUniformLocation(program, "uSrc");
            locSharp = GL33C.glGetUniformLocation(program, "uSharp");
            vao = GL33C.glGenVertexArrays();
            fbo = GL33C.glGenFramebuffers();
        }
        float stops = (1f - Math.max(0.01f, Math.min(1f, amount))) * 2f;
        state.save();
        try {
            GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, dstTex, 0);
            GL33C.glDrawBuffer(GL33C.GL_COLOR_ATTACHMENT0);
            GlStateSnapshot.prepareFullscreen(w, h);
            GL33C.glUseProgram(program);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, srcTex);
            GL33C.glUniform1i(locSrc, 0);
            GL33C.glUniform1f(locSharp, (float) Math.pow(2.0, -stops));
            GL33C.glBindVertexArray(vao);
            GL33C.glDrawArrays(GL33C.GL_TRIANGLES, 0, 3);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, 0, 0);
        } finally {
            state.restore();
        }
    }
}
