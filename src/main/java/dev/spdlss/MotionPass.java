package dev.spdlss;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;

/**
 * Full-screen pass that reads the low-res scene depth and writes
 *  - location 0: raw hardware depth (R32F) for DLSS
 *  - location 1: camera motion vectors (RG16F), prevUV - curUV in UV units (scaled to pixels by MV.Scale)
 *  - location 2: DLSS "bias current color" mask (R8): how much DLSS should trust this frame over its history
 *
 * Reflections (experimental): a flat water or glass surface shows a mirrored world behind it. That mirrored world is
 * static, so a reflected point moves on screen like a real point at distance (surface + reflected ray length) along
 * the view ray. The reflected ray length is found with a short screen-space march over the opaque depth (the same
 * information shader packs use for their screen-space reflections); a miss means sky, i.e. infinitely far.
 * Water mixes reflection with what is under it: the vector of the dominant layer is kept (Fresnel against the
 * absorption of the water column), and pixels where both are visible get a history bias instead.
 */
final class MotionPass {
    private static final String FS = """
            #version 330 core
            uniform sampler2D uDepth; // depth the camera motion is built from (opaque-only or full)
            uniform sampler2D uFull;  // depth with translucent blocks (water, glass)
            uniform sampler2D uOpq;   // depth without translucent blocks
            uniform mat4 uA; // inverse(jitteredProj * view): ndc -> camera-relative world
            uniform mat4 uB; // proj * view (unjittered, current)
            uniform mat4 uC; // prevProj * prevView * translate(camCur - camPrev)
            uniform vec2 uSize;
            uniform float uHandDist; // closer than this (blocks) = first-person hand: moves with the camera
            uniform bool uHandOnly;  // hand overlay: depth buffer holds only the hand; patch those pixels with zero motion
            uniform float uHandMax;  // Iris shader packs draw the hand into world depth, compressed below this value
            uniform bool uRefl;      // reflection motion vectors (needs uFull / uOpq)
            layout(location = 0) out float oDepth;
            layout(location = 1) out vec2 oMotion;
            layout(location = 2) out float oBias;

            vec3 wpos(vec2 uv, float d) {
                vec4 w = uA * vec4(vec3(uv, d) * 2.0 - 1.0, 1.0);
                return w.xyz / w.w;
            }
            vec3 fullAt(ivec2 q) {
                q = clamp(q, ivec2(0), ivec2(uSize) - 1);
                return wpos((vec2(q) + 0.5) / uSize, texelFetch(uFull, q, 0).r);
            }
            vec2 motionOf(vec4 w) {
                vec4 c = uB * w;
                vec4 q = uC * w;
                return (q.xy / q.w - c.xy / c.w) * 0.5;
            }
            bool bad(vec2 v) { return any(isnan(v)) || any(isinf(v)); }

            // distance along the reflected ray to the opaque scene, -1 = nothing on screen (sky / off screen)
            float marchReflection(vec3 s, vec3 r) {
                float t = 0.25, stepLen = 0.25, prevT = 0.0;
                for (int i = 0; i < 40; i++) {
                    vec3 p = s + r * t;
                    vec4 c = uB * vec4(p, 1.0);
                    if (c.w <= 0.0) return -1.0;
                    vec2 suv = c.xy / c.w * 0.5 + 0.5;
                    if (any(lessThan(suv, vec2(0.0))) || any(greaterThan(suv, vec2(1.0)))) return -1.0;
                    float sd = texelFetch(uOpq, ivec2(suv * uSize), 0).r;
                    if (sd < 1.0) {
                        float sceneDist = length(wpos(suv, sd));
                        float pDist = length(p);
                        if (pDist > sceneDist && pDist - sceneDist < max(0.6, stepLen * 2.0)) {
                            // refine between the last point in front and this one
                            float lo = prevT, hi = t;
                            for (int k = 0; k < 5; k++) {
                                float m = 0.5 * (lo + hi);
                                vec3 pm = s + r * m;
                                vec4 cm = uB * vec4(pm, 1.0);
                                vec2 um = cm.xy / cm.w * 0.5 + 0.5;
                                float dm = texelFetch(uOpq, ivec2(clamp(um, 0.0, 1.0) * uSize), 0).r;
                                if (length(pm) > length(wpos(um, dm))) hi = m; else lo = m;
                            }
                            return hi;
                        }
                    }
                    prevT = t;
                    stepLen *= 1.15;
                    t += stepLen;
                }
                return -1.0;
            }

            void main() {
                ivec2 px = ivec2(gl_FragCoord.xy);
                float d = texelFetch(uDepth, px, 0).r;
                oBias = 0.0;
                if (uHandOnly) {
                    if (d >= 1.0) discard;
                    oDepth = d;
                    oMotion = vec2(0.0);
                    return;
                }
                vec2 uv = gl_FragCoord.xy / uSize;
                vec4 w = uA * vec4(vec3(uv, d) * 2.0 - 1.0, 1.0);
                w /= w.w;
                vec2 mv = motionOf(w);
                if (bad(mv) || length(w.xyz) < uHandDist || d < uHandMax) mv = vec2(0.0);

                if (uRefl) {
                    float dF = texelFetch(uFull, px, 0).r, dO = texelFetch(uOpq, px, 0).r;
                    if (dF < dO && dF < 1.0 && dF >= uHandMax) {
                        vec3 s = wpos(uv, dF);
                        float lenS = length(s);
                        float thick = dO >= 1.0 ? 1000.0 : length(wpos(uv, dO)) - lenS;
                        // surface normal from neighbouring depth, the smoother side on each axis
                        vec3 l = fullAt(px - ivec2(1, 0)), rr = fullAt(px + ivec2(1, 0));
                        vec3 b = fullAt(px - ivec2(0, 1)), t = fullAt(px + ivec2(0, 1));
                        vec3 dx = length(rr - s) < length(s - l) ? rr - s : s - l;
                        vec3 dy = length(t - s) < length(s - b) ? t - s : s - b;
                        vec3 n = cross(dx, dy);
                        float nl = length(n);
                        if (thick > 0.05 && lenS > uHandDist && nl > 1e-8) {
                            n /= nl;
                            // block faces are axis-aligned: snap, reject anything slanted (noise, edges)
                            vec3 an = abs(n);
                            float mx = max(an.x, max(an.y, an.z));
                            if (mx > 0.85) {
                                n = mx == an.y ? vec3(0.0, sign(n.y), 0.0) : mx == an.x ? vec3(sign(n.x), 0.0, 0.0) : vec3(0.0, 0.0, sign(n.z));
                                vec3 v = s / lenS;
                                if (dot(n, v) > 0.0) n = -n;
                                float cosT = clamp(-dot(v, n), 0.0, 1.0);
                                float fres = 0.02 + 0.98 * pow(1.0 - cosT, 5.0);
                                float under = (1.0 - fres) * exp(-thick * 0.3);
                                float m = fres / max(fres + under, 1e-4);   // share of the reflection in this pixel
                                if (m > 0.5) {
                                    float hit = marchReflection(s, reflect(v, n));
                                    vec2 rmv = hit < 0.0 ? motionOf(vec4(v, 0.0)) : motionOf(vec4(v * (lenS + hit), 1.0));
                                    if (!bad(rmv)) mv = rmv;
                                }
                                // both layers visible: neither vector is right for the whole pixel
                                oBias = 0.6 * (1.0 - abs(2.0 * m - 1.0)) + (m > 0.5 ? 0.12 : 0.0);
                            }
                        }
                    }
                }
                oDepth = d;
                oMotion = mv;
            }
            """;

    private final GlStateSnapshot state = new GlStateSnapshot();
    private int program, vao, fbo;
    private int locDepth, locFull, locOpq, locA, locB, locC, locSize, locHand, locHandOnly, locHandMax, locRefl;
    /** Depth below this is the first-person hand (Iris), 0 = no such pixels. */
    float handMax;
    private int boundDepthTarget = -1, boundMvTarget = -1, boundBiasTarget = -1;

    void setTargets(int depthTex, int mvTex) {
        boundDepthTarget = -1;
        boundMvTarget = -1;
        boundBiasTarget = -1;
    }

    private void init() {
        program = GlStateSnapshot.program(GlStateSnapshot.FULLSCREEN_VS, FS, "motion pass");
        locDepth = GL33C.glGetUniformLocation(program, "uDepth");
        locFull = GL33C.glGetUniformLocation(program, "uFull");
        locOpq = GL33C.glGetUniformLocation(program, "uOpq");
        locA = GL33C.glGetUniformLocation(program, "uA");
        locB = GL33C.glGetUniformLocation(program, "uB");
        locC = GL33C.glGetUniformLocation(program, "uC");
        locSize = GL33C.glGetUniformLocation(program, "uSize");
        locHand = GL33C.glGetUniformLocation(program, "uHandDist");
        locHandMax = GL33C.glGetUniformLocation(program, "uHandMax");
        locHandOnly = GL33C.glGetUniformLocation(program, "uHandOnly");
        locRefl = GL33C.glGetUniformLocation(program, "uRefl");
        vao = GL33C.glGenVertexArrays();
        fbo = GL33C.glGenFramebuffers();
    }

    /**
     * @param fullDepth   depth with translucent blocks, 0 = reflections off
     * @param opaqueDepth depth without translucent blocks, 0 = reflections off
     */
    void run(int depthTex, int fullDepth, int opaqueDepth, int outDepth, int outMv, int outBias, int w, int h,
             Matrix4f a, Matrix4f b, Matrix4f c, float handDist) {
        draw(depthTex, fullDepth, opaqueDepth, outDepth, outMv, outBias, w, h, a, b, c, handDist, false);
    }

    void handOverlay(int depthTex, int outDepth, int outMv, int outBias, int w, int h) {
        draw(depthTex, 0, 0, outDepth, outMv, outBias, w, h, null, null, null, 0f, true);
    }

    private void draw(int depthTex, int fullDepth, int opaqueDepth, int outDepth, int outMv, int outBias, int w, int h,
                      Matrix4f a, Matrix4f b, Matrix4f c, float handDist, boolean handOnly) {
        if (program == 0) init();
        boolean refl = !handOnly && fullDepth != 0 && opaqueDepth != 0;
        state.save();
        try (MemoryStack st = MemoryStack.stackPush()) {
            GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
            if (boundDepthTarget != outDepth || boundMvTarget != outMv || boundBiasTarget != outBias) {
                GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, outDepth, 0);
                GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT1, GL33C.GL_TEXTURE_2D, outMv, 0);
                GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT2, GL33C.GL_TEXTURE_2D, outBias, 0);
                if (outBias != 0)
                    GL33C.glDrawBuffers(st.ints(GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_COLOR_ATTACHMENT1, GL33C.GL_COLOR_ATTACHMENT2));
                else
                    GL33C.glDrawBuffers(st.ints(GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_COLOR_ATTACHMENT1));
                int status = GL33C.glCheckFramebufferStatus(GL33C.GL_FRAMEBUFFER);
                if (status != GL33C.GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("SP-DLSS motion FBO incomplete: 0x" + Integer.toHexString(status));
                boundDepthTarget = outDepth;
                boundMvTarget = outMv;
                boundBiasTarget = outBias;
            }
            GlStateSnapshot.prepareFullscreen(w, h);
            GL33C.glUseProgram(program);
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, depthTex);
            GL33C.glUniform1i(locDepth, 0);
            GL33C.glUniform1i(locFull, 1);
            GL33C.glUniform1i(locOpq, 2);
            GL33C.glUniform1i(locRefl, refl ? 1 : 0);
            if (refl) {
                GL33C.glActiveTexture(GL33C.GL_TEXTURE1);
                savedTex1 = GL33C.glGetInteger(GL33C.GL_TEXTURE_BINDING_2D);
                savedSampler1 = GL33C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE2);
                savedTex2 = GL33C.glGetInteger(GL33C.GL_TEXTURE_BINDING_2D);
                savedSampler2 = GL33C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE1);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, fullDepth);
                GL33C.glBindSampler(1, 0);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE2);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, opaqueDepth);
                GL33C.glBindSampler(2, 0);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
            }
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
            if (refl) {
                // units 1 and 2 belong to Blaze3D's texture cache: leave them as they were
                GL33C.glActiveTexture(GL33C.GL_TEXTURE1);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, savedTex1);
                GL33C.glBindSampler(1, savedSampler1);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE2);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, savedTex2);
                GL33C.glBindSampler(2, savedSampler2);
                GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
            }
        } finally {
            state.restore();
        }
    }

    private int savedTex1, savedTex2, savedSampler1, savedSampler2;
}
