package dev.spdlss;

import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;

/**
 * Frame generation UI mask (DLSS-G kBufferTypeUIAlpha, full resolution, D3D orientation). Pixels with alpha 1 are
 * not warped: DLSS-G shows them as they are in the newest real frame.
 *  - HUD: wherever the final image differs from the HUD-less image;
 *  - first-person hand: it has no real motion vectors (it moves with the camera, walking bob and its own animation),
 *    so warping it smears it and the world around its edges. The hand-only depth buffer (vanilla clears depth
 *    before drawing the hand) gives its pixels, dilated by two render pixels. The hand of the previous frame is
 *    masked too: DLSS-G blends the previous and the newest frame, so where the hand was a frame ago it would
 *    otherwise leave a ghost (most visible while walking).
 */
final class UiMaskPass {
    private static final String FS = """
            #version 330 core
            uniform sampler2D uFinal;
            uniform sampler2D uHudless;
            uniform sampler2D uHand;     // render-resolution hand-only depth, GL orientation (bottom-up)
            uniform sampler2D uPrevHand; // previous frame's hand mask (output resolution, D3D orientation)
            uniform bool uUseHand;
            uniform float uHandMax;      // depth below this is the hand (hand-only buffer: < 1; Iris: compressed hand depth)
            uniform bool uUsePrev;
            uniform vec2 uOut;           // output size
            layout(location = 0) out vec4 oMask;
            layout(location = 1) out vec4 oHand;
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                float hand = 0.0;
                if (uUseHand) {
                    // D3D row y is GL row (H-1-y)
                    vec2 uv = vec2(gl_FragCoord.x / uOut.x, 1.0 - gl_FragCoord.y / uOut.y);
                    ivec2 hs = textureSize(uHand, 0);
                    ivec2 q = ivec2(uv * vec2(hs));
                    for (int y = -2; y <= 2 && hand < 1.0; y++)
                        for (int x = -2; x <= 2; x++) {
                            float z = texelFetch(uHand, clamp(q + ivec2(x, y), ivec2(0), hs - 1), 0).r;
                            if (z < uHandMax) { hand = 1.0; break; }
                        }
                }
                float a = hand;
                if (uUsePrev) a = max(a, texelFetch(uPrevHand, p, 0).r);
                if (a < 1.0) {
                    vec3 d = abs(texelFetch(uFinal, p, 0).rgb - texelFetch(uHudless, p, 0).rgb);
                    if (max(d.r, max(d.g, d.b)) > (3.0 / 255.0)) a = 1.0;
                }
                oMask = vec4(a, 0.0, 0.0, 1.0);
                oHand = vec4(hand, 0.0, 0.0, 1.0);
            }
            """;

    private final GlStateSnapshot state = new GlStateSnapshot();
    private int program, vao, fbo, locFinal, locHudless, locHand, locPrev, locUseHand, locUsePrev, locOut, locHandMax;
    private final int[] handMask = new int[2];   // ping-pong: this frame's hand mask / previous frame's
    private int maskW, maskH, cur;
    private boolean prevValid;

    void run(int finalTex, int hudlessTex, int handDepthTex, float handMax, int dstTex, int w, int h) {
        if (program == 0) {
            program = GlStateSnapshot.program(GlStateSnapshot.FULLSCREEN_VS, FS, "frame generation UI mask");
            locFinal = GL33C.glGetUniformLocation(program, "uFinal");
            locHudless = GL33C.glGetUniformLocation(program, "uHudless");
            locHand = GL33C.glGetUniformLocation(program, "uHand");
            locPrev = GL33C.glGetUniformLocation(program, "uPrevHand");
            locUseHand = GL33C.glGetUniformLocation(program, "uUseHand");
            locHandMax = GL33C.glGetUniformLocation(program, "uHandMax");
            locUsePrev = GL33C.glGetUniformLocation(program, "uUsePrev");
            locOut = GL33C.glGetUniformLocation(program, "uOut");
            vao = GL33C.glGenVertexArrays();
            fbo = GL33C.glGenFramebuffers();
        }
        state.save();
        // GlStateSnapshot covers texture unit 0; units 1-3 are restored here (the game caches bindings per unit)
        int[] prevTex = new int[4], prevSmp = new int[4];
        for (int u = 1; u <= 3; u++) {
            GL33C.glActiveTexture(GL33C.GL_TEXTURE0 + u);
            prevTex[u] = GL33C.glGetInteger(GL33C.GL_TEXTURE_BINDING_2D);
            prevSmp[u] = GL33C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            GL33C.glBindSampler(u, 0);
        }
        GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
        try (MemoryStack st = MemoryStack.stackPush()) {
            if (handMask[0] == 0 || maskW != w || maskH != h) {
                if (handMask[0] != 0) GL33C.glDeleteTextures(handMask);
                GL33C.glGenTextures(handMask);
                for (int t : handMask) {
                    GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, t);
                    GL33C.glTexImage2D(GL33C.GL_TEXTURE_2D, 0, GL33C.GL_R8, w, h, 0, GL33C.GL_RED, GL33C.GL_UNSIGNED_BYTE, 0L);
                    GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MIN_FILTER, GL33C.GL_NEAREST);
                    GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MAG_FILTER, GL33C.GL_NEAREST);
                }
                maskW = w; maskH = h;
                prevValid = false;
            }
            int write = handMask[cur], read = handMask[1 - cur];

            GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, dstTex, 0);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT1, GL33C.GL_TEXTURE_2D, write, 0);
            GL33C.glDrawBuffers(st.ints(GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_COLOR_ATTACHMENT1));
            GlStateSnapshot.prepareFullscreen(w, h);
            GL33C.glUseProgram(program);
            GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, finalTex);
            GL33C.glActiveTexture(GL33C.GL_TEXTURE1);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, hudlessTex);
            GL33C.glActiveTexture(GL33C.GL_TEXTURE2);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, handDepthTex);
            GL33C.glActiveTexture(GL33C.GL_TEXTURE3);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, read);
            GL33C.glUniform1i(locFinal, 0);
            GL33C.glUniform1i(locHudless, 1);
            GL33C.glUniform1i(locHand, 2);
            GL33C.glUniform1i(locPrev, 3);
            GL33C.glUniform1i(locUseHand, handDepthTex != 0 ? 1 : 0);
            GL33C.glUniform1f(locHandMax, handMax);
            GL33C.glUniform1i(locUsePrev, prevValid ? 1 : 0);
            GL33C.glUniform2f(locOut, w, h);
            GL33C.glBindVertexArray(vao);
            GL33C.glDrawArrays(GL33C.GL_TRIANGLES, 0, 3);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, 0, 0);
            GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT1, GL33C.GL_TEXTURE_2D, 0, 0);
            cur = 1 - cur;
            prevValid = true;
        } finally {
            for (int u = 3; u >= 1; u--) {
                GL33C.glActiveTexture(GL33C.GL_TEXTURE0 + u);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, prevTex[u]);
                GL33C.glBindSampler(u, prevSmp[u]);
            }
            GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
            state.restore();
        }
    }

    /** Forget the previous hand (presenter recreated, camera cut). */
    void reset() { prevValid = false; }
}
