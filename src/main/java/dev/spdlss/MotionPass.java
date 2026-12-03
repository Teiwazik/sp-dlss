package dev.spdlss;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;

/**
 * Full-screen pass that reads the low-res scene depth and writes
 *  - location 0: raw hardware depth (R32F) for DLSS
 *  - location 1: camera motion vectors (RG16F), prevUV - curUV in UV units (scaled to pixels by MV.Scale)
 */
final class MotionPass {
    private static final String FS = """
            #version 330 core
            uniform sampler2D uDepth;
            uniform mat4 uA; // inverse(jitteredProj * view): ndc -> camera-relative world
            uniform mat4 uB; // proj * view (unjittered, current)
            uniform mat4 uC; // prevProj * prevView * translate(camCur - camPrev)
            uniform vec2 uSize;
            uniform float uHandDist; // closer than this (blocks) = first-person hand: moves with the camera
            uniform bool uHandOnly;  // hand overlay: depth buffer holds only the hand; patch those pixels with zero motion
            uniform float uHandMax;  // Iris shader packs draw the hand into world depth, compressed below this value
            layout(location = 0) out float oDepth;
            layout(location = 1) out vec2 oMotion;
            void main() {
                ivec2 px = ivec2(gl_FragCoord.xy);
                float d = texelFetch(uDepth, px, 0).r;
                if (uHandOnly) {
                    if (d >= 1.0) discard;
                    oDepth = d;
                    oMotion = vec2(0.0);
                    return;
                }
                vec2 uv = gl_FragCoord.xy / uSize;
                vec4 w = uA * vec4(vec3(uv, d) * 2.0 - 1.0, 1.0);
                w /= w.w;
                vec4 c = uB * w;
                vec4 q = uC * w;
                vec2 mv = (q.xy / q.w - c.xy / c.w) * 0.5;
                if (any(isnan(mv)) || any(isinf(mv)) || length(w.xyz) < uHandDist || d < uHandMax) mv = vec2(0.0);
                oDepth = d;
                oMotion = mv;
            }
            """;

    private final GlStateSnapshot state = new GlStateSnapshot();
    private int program, vao, fbo;
    private int locDepth, locA, locB, locC, locSize, locHand, locHandOnly, locHandMax;
    /** Depth below this is the first-person hand (Iris), 0 = no such pixels. */
    float handMax;
    private int boundDepthTarget = -1, boundMvTarget = -1;

    void setTargets(int depthTex, int mvTex) {
        boundDepthTarget = -1;
        boundMvTarget = -1;
    }

    private void init() {
        program = GlStateSnapshot.program(GlStateSnapshot.FULLSCREEN_VS, FS, "motion pass");
        locDepth = GL33C.glGetUniformLocation(program, "uDepth");
        locA = GL33C.glGetUniformLocation(program, "uA");
        locB = GL33C.glGetUniformLocation(program, "uB");
        locC = GL33C.glGetUniformLocation(program, "uC");
        locSize = GL33C.glGetUniformLocation(program, "uSize");
        locHand = GL33C.glGetUniformLocation(program, "uHandDist");
        locHandMax = GL33C.glGetUniformLocation(program, "uHandMax");
        locHandOnly = GL33C.glGetUniformLocation(program, "uHandOnly");
        vao = GL33C.glGenVertexArrays();
        fbo = GL33C.glGenFramebuffers();
    }

    void run(int depthTex, int outDepth, int outMv, int w, int h, Matrix4f a, Matrix4f b, Matrix4f c, float handDist) {
        draw(depthTex, outDepth, outMv, w, h, a, b, c, handDist, false);
    }

    void handOverlay(int depthTex, int outDepth, int outMv, int w, int h) {
        draw(depthTex, outDepth, outMv, w, h, null, null, null, 0f, true);
    }

    private void draw(int depthTex, int outDepth, int outMv, int w, int h, Matrix4f a, Matrix4f b, Matrix4f c, float handDist, boolean handOnly) {
        if (program == 0) init();
        state.save();
        try (MemoryStack st = MemoryStack.stackPush()) {
            GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
            if (boundDepthTarget != outDepth || boundMvTarget != outMv) {
                GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, outDepth, 0);
                GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT1, GL33C.GL_TEXTURE_2D, outMv, 0);
                GL33C.glDrawBuffers(st.ints(GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_COLOR_ATTACHMENT1));
                int status = GL33C.glCheckFramebufferStatus(GL33C.GL_FRAMEBUFFER);
                if (status != GL33C.GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("SP-DLSS motion FBO incomplete: 0x" + Integer.toHexString(status));
                boundDepthTarget = outDepth;
                boundMvTarget = outMv;
            }
            GlStateSnapshot.prepareFullscreen(w, h);
            GL33C.glUseProgram(program);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, depthTex);
            GL33C.glUniform1i(locDepth, 0);
            GL33C.glUniform1i(locHandOnly, handOnly ? 1 : 0);
            if (!handOnly) {
                FloatBuffer fb = st.mallocFloat(16);
                GL33C.glUniformMatrix4fv(locA, false, a.get(fb));
                GL33C.glUniformMatrix4fv(locB, false, b.get(fb));
                GL33C.glUniformMatrix4fv(locC, false, c.get(fb));
            }
            GL33C.glUniform2f(locSize, w, h);
            GL33C.glUniform1f(locHand, handDist);
            GL33C.glUniform1f(locHandMax, handMax);
            GL33C.glBindVertexArray(vao);
            GL33C.glDrawArrays(GL33C.GL_TRIANGLES, 0, 3);
        } finally {
            state.restore();
        }
    }
}
