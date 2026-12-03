package dev.spdlss;

import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;

/** Saves and restores the GL state SP-DLSS passes touch, keeping Blaze3D's state caches truthful. */
final class GlStateSnapshot {
    private int drawFbo, readFbo, program, vao, active, tex0, sampler0;
    private final int[] viewport = new int[4];
    private final int[] colorMask = new int[4];
    private boolean depthTest, blend, scissor, cull, depthMask;



    void save() {
        drawFbo = GL33C.glGetInteger(GL33C.GL_DRAW_FRAMEBUFFER_BINDING);
        readFbo = GL33C.glGetInteger(GL33C.GL_READ_FRAMEBUFFER_BINDING);
        program = GL33C.glGetInteger(GL33C.GL_CURRENT_PROGRAM);
        vao = GL33C.glGetInteger(GL33C.GL_VERTEX_ARRAY_BINDING);
        active = GL33C.glGetInteger(GL33C.GL_ACTIVE_TEXTURE);
        GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
        tex0 = GL33C.glGetInteger(GL33C.GL_TEXTURE_BINDING_2D);
        sampler0 = GL33C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        try (MemoryStack st = MemoryStack.stackPush()) {
            IntBuffer b = st.mallocInt(4);
            GL33C.glGetIntegerv(GL33C.GL_VIEWPORT, b);
            b.get(viewport);
            b.clear();
            GL33C.glGetIntegerv(GL33C.GL_COLOR_WRITEMASK, b);
            b.get(colorMask);
        }
        depthTest = GL33C.glIsEnabled(GL33C.GL_DEPTH_TEST);
        blend = GL33C.glIsEnabled(GL33C.GL_BLEND);
        scissor = GL33C.glIsEnabled(GL33C.GL_SCISSOR_TEST);
        cull = GL33C.glIsEnabled(GL33C.GL_CULL_FACE);
        depthMask = GL33C.glGetBoolean(GL33C.GL_DEPTH_WRITEMASK);
    }

    /** Common fixed-function setup for a full-screen pass. */
    static void prepareFullscreen(int w, int h) {
        GL33C.glViewport(0, 0, w, h);
        GL33C.glDisable(GL33C.GL_DEPTH_TEST);
        GL33C.glDisable(GL33C.GL_BLEND);
        GL33C.glDisable(GL33C.GL_SCISSOR_TEST);
        GL33C.glDisable(GL33C.GL_CULL_FACE);
        GL33C.glColorMask(true, true, true, true);
        GL33C.glDepthMask(false);
        GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
        GL33C.glBindSampler(0, 0);
    }

    void restore() {
        GL33C.glBindVertexArray(vao);
        GL33C.glUseProgram(program);
        GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
        GL33C.glBindSampler(0, sampler0);
        GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, tex0);
        GL33C.glActiveTexture(active);
        GL33C.glBindFramebuffer(GL33C.GL_DRAW_FRAMEBUFFER, drawFbo);
        GL33C.glBindFramebuffer(GL33C.GL_READ_FRAMEBUFFER, readFbo);
        GL33C.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        cap(GL33C.GL_DEPTH_TEST, depthTest);
        cap(GL33C.GL_BLEND, blend);
        cap(GL33C.GL_SCISSOR_TEST, scissor);
        cap(GL33C.GL_CULL_FACE, cull);
        GL33C.glColorMask(colorMask[0] != 0, colorMask[1] != 0, colorMask[2] != 0, colorMask[3] != 0);
        GL33C.glDepthMask(depthMask);
    }

    private static void cap(int c, boolean on) {
        if (on) GL33C.glEnable(c); else GL33C.glDisable(c);
    }

    static int program(String vs, String fs, String what) {
        int v = shader(GL33C.GL_VERTEX_SHADER, vs, what), f = shader(GL33C.GL_FRAGMENT_SHADER, fs, what);
        int p = GL33C.glCreateProgram();
        GL33C.glAttachShader(p, v);
        GL33C.glAttachShader(p, f);
        GL33C.glLinkProgram(p);
        if (GL33C.glGetProgrami(p, GL33C.GL_LINK_STATUS) == 0)
            throw new IllegalStateException("SP-DLSS " + what + " link failed: " + GL33C.glGetProgramInfoLog(p));
        GL33C.glDeleteShader(v);
        GL33C.glDeleteShader(f);
        return p;
    }

    private static int shader(int type, String src, String what) {
        int s = GL33C.glCreateShader(type);
        GL33C.glShaderSource(s, src);
        GL33C.glCompileShader(s);
        if (GL33C.glGetShaderi(s, GL33C.GL_COMPILE_STATUS) == 0)
            throw new IllegalStateException("SP-DLSS " + what + " compile failed: " + GL33C.glGetShaderInfoLog(s));
        return s;
    }

    static final String FULLSCREEN_VS = """
            #version 330 core
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
}
