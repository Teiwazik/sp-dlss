package dev.spdlss;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;
import java.util.IdentityHashMap;

/**
 * Motion vectors for particles.
 *
 * The motion pass reconstructs motion from depth and the camera alone, which is right for the world but not for
 * particles that move by themselves: DLSS (and frame generation even more) then drags them along with the
 * background and leaves trails. Every billboard particle that is drawn reports its world position here
 * ({@code BillboardParticleMixin}); with the position it had in the previous frame, a small instanced pass draws a
 * camera-facing quad per particle into the motion vector target with that particle's own motion. Particles hidden
 * behind scene geometry (by the scene depth buffer) are skipped.
 */
public final class ParticleMotion {
    private ParticleMotion() {}

    private static final int MAX = 32768, STRIDE = 7;   // cur xyz, prev xyz, half size

    private static IdentityHashMap<Object, double[]> cur = new IdentityHashMap<>(), prev = new IdentityHashMap<>();
    private static FloatBuffer inst;
    private static int count;
    private static boolean recording;
    private static Thread renderThread;

    /** Particles drawn with their own motion last frame (settings screen / debug). */
    public static volatile int lastCount, lastSeen;
    private static int seen;
    private static boolean hookLogged;

    public static boolean recording() {
        return recording && Thread.currentThread() == renderThread;
    }

    /** GameRenderer.renderWorld HEAD. */
    public static void beginFrame(boolean active) {
        IdentityHashMap<Object, double[]> t = prev;
        prev = cur;
        cur = t;
        cur.clear();
        lastSeen = seen;
        seen = 0;
        count = 0;
        recording = active && Config.particleMotion;
        renderThread = Thread.currentThread();
        if (!recording) prev.clear();
    }

    public static void record(Object particle, double x, double y, double z, float halfSize) {
        if (seen++ == 0 && !hookLogged) { hookLogged = true; SpDlss.LOG.info("SP-DLSS: particle motion hook active"); }
        cur.put(particle, new double[]{x, y, z});
        double[] p = prev.get(particle);
        if (p == null || count >= MAX || halfSize <= 0f) return;
        if (inst == null) inst = MemoryUtil.memAllocFloat(MAX * STRIDE);
        // world positions stay doubles until the pass makes them camera-relative
        posCur[count * 3] = x; posCur[count * 3 + 1] = y; posCur[count * 3 + 2] = z;
        posPrev[count * 3] = p[0]; posPrev[count * 3 + 1] = p[1]; posPrev[count * 3 + 2] = p[2];
        sizes[count] = halfSize;
        count++;
    }

    private static final double[] posCur = new double[MAX * 3], posPrev = new double[MAX * 3];
    private static final float[] sizes = new float[MAX];

    // ------------------------------------------------------------------ GL pass
    private static final String VS = """
            #version 330 core
            layout(location = 0) in vec3 aCur;   // camera-relative (current camera)
            layout(location = 1) in vec3 aPrev;  // previous position, relative to the current camera
            layout(location = 2) in float aSize; // half size of the billboard, blocks
            uniform mat4 uB;   // proj * view, current, unjittered
            uniform mat4 uC;   // previous proj * view * translate(camCur - camPrev)
            uniform vec2 uProjScale;
            out vec2 vMotion;
            out float vDist;
            const vec2 corners[6] = vec2[](vec2(-1,-1), vec2(1,-1), vec2(1,1), vec2(-1,-1), vec2(1,1), vec2(-1,1));
            void main() {
                vec4 c = uB * vec4(aCur, 1.0);
                vec4 q = uC * vec4(aPrev, 1.0);
                if (c.w <= 0.05 || q.w <= 0.05) { gl_Position = vec4(2.0, 2.0, 2.0, 1.0); return; }
                vMotion = (q.xy / q.w - c.xy / c.w) * 0.5;
                vDist = c.w;
                vec2 corner = corners[gl_VertexID];
                gl_Position = vec4(c.xy + corner * aSize * 0.85 * uProjScale, c.z, c.w);
            }
            """;
    private static final String FS = """
            #version 330 core
            uniform sampler2D uDepth;   // scene depth, same resolution as the target
            uniform vec2 uLin;          // (m22, m32) of the projection: view distance = m32 / (ndcZ + m22)
            in vec2 vMotion;
            in float vDist;
            out vec2 oMotion;
            void main() {
                float d = texelFetch(uDepth, ivec2(gl_FragCoord.xy), 0).r;
                float sceneDist = uLin.y / ((d * 2.0 - 1.0) + uLin.x);
                // something solid is clearly in front of the particle: keep the scene's motion there
                if (d < 1.0 && sceneDist < vDist * 0.97 - 0.15) discard;
                if (any(isnan(vMotion)) || any(isinf(vMotion))) discard;
                oMotion = vMotion;
            }
            """;

    private static final GlStateSnapshot state = new GlStateSnapshot();
    private static int program, vao, vbo, fbo, boundTarget = -1, locB, locC, locScale, locDepth, locLin;
    private static boolean broken;

    /**
     * Draws particle motion over the camera motion vectors. Same matrices as the motion pass; relX/Y/Z is the
     * current camera position (instances are made relative to it).
     */
    static void draw(int depthTex, int mvTex, int w, int h, Matrix4f b, Matrix4f c, Matrix4f proj,
                     double relX, double relY, double relZ) {
        lastCount = count;
        if (broken || count == 0 || inst == null) return;
        try {
            if (program == 0) {
                program = GlStateSnapshot.program(VS, FS, "particle motion pass");
                locB = GL33C.glGetUniformLocation(program, "uB");
                locC = GL33C.glGetUniformLocation(program, "uC");
                locScale = GL33C.glGetUniformLocation(program, "uProjScale");
                locDepth = GL33C.glGetUniformLocation(program, "uDepth");
                locLin = GL33C.glGetUniformLocation(program, "uLin");
                fbo = GL33C.glGenFramebuffers();
                vbo = GL33C.glGenBuffers();
                vao = GL33C.glGenVertexArrays();
            }
            inst.clear();
            for (int i = 0; i < count; i++) {
                inst.put((float) (posCur[i * 3] - relX)).put((float) (posCur[i * 3 + 1] - relY)).put((float) (posCur[i * 3 + 2] - relZ));
                inst.put((float) (posPrev[i * 3] - relX)).put((float) (posPrev[i * 3 + 1] - relY)).put((float) (posPrev[i * 3 + 2] - relZ));
                inst.put(sizes[i]);
            }
            inst.flip();

            state.save();
            int prevArray = GL33C.glGetInteger(GL33C.GL_ARRAY_BUFFER_BINDING);
            try (MemoryStack st = MemoryStack.stackPush()) {
                GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
                {   // re-attached every time: a recreated texture can reuse the old GL name
                    GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, mvTex, 0);
                    GL33C.glDrawBuffer(GL33C.GL_COLOR_ATTACHMENT0);
                    boundTarget = mvTex;
                }
                GlStateSnapshot.prepareFullscreen(w, h);
                GL33C.glUseProgram(program);
                FloatBuffer m = st.mallocFloat(16);
                GL33C.glUniformMatrix4fv(locB, false, b.get(m));
                GL33C.glUniformMatrix4fv(locC, false, c.get(m));
                GL33C.glUniform2f(locScale, proj.m00(), proj.m11());
                GL33C.glUniform2f(locLin, proj.m22(), proj.m32());
                GL33C.glUniform1i(locDepth, 0);
                GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, depthTex);

                GL33C.glBindVertexArray(vao);
                GL33C.glBindBuffer(GL33C.GL_ARRAY_BUFFER, vbo);
                GL33C.glBufferData(GL33C.GL_ARRAY_BUFFER, inst, GL33C.GL_STREAM_DRAW);
                int stride = STRIDE * 4;
                GL33C.glEnableVertexAttribArray(0);
                GL33C.glVertexAttribPointer(0, 3, GL33C.GL_FLOAT, false, stride, 0L);
                GL33C.glVertexAttribDivisor(0, 1);
                GL33C.glEnableVertexAttribArray(1);
                GL33C.glVertexAttribPointer(1, 3, GL33C.GL_FLOAT, false, stride, 12L);
                GL33C.glVertexAttribDivisor(1, 1);
                GL33C.glEnableVertexAttribArray(2);
                GL33C.glVertexAttribPointer(2, 1, GL33C.GL_FLOAT, false, stride, 24L);
                GL33C.glVertexAttribDivisor(2, 1);
                GL33C.glDrawArraysInstanced(GL33C.GL_TRIANGLES, 0, 6, count);
            } finally {
                GL33C.glBindBuffer(GL33C.GL_ARRAY_BUFFER, prevArray);
                state.restore();
            }
        } catch (Throwable t) {
            broken = true;
            SpDlss.LOG.warn("SP-DLSS: particle motion vectors disabled", t);
        }
    }
}
