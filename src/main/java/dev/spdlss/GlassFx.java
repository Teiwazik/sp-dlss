package dev.spdlss;

import com.mojang.blaze3d.textures.GpuTexture;
import dev.spdlss.ui.HudOverlay;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.GlTexture;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;

import java.util.ArrayList;
import java.util.Comparator;

/**
 * "Liquid glass" for the SP-DLSS menu and overlay, drawn as a direct GL pass right before the GUI renderer runs
 * (the GUI then puts text and icons on top).
 *
 * Every glass element is a rounded rectangle that acts as a lens over what is behind it:
 * - the rim is curved: near the edge the backdrop is sampled further inwards along the normal, so the edge bends
 *   and magnifies the scene; lens elements (selection droplets, knobs) also magnify their whole area;
 * - light chromatic split on the curved rim; optional frost from a blurred mip;
 * - adaptive darkening: bright backdrops are dimmed more, so text on the glass stays readable;
 * - a tint (NVIDIA green for selected or active parts);
 * - specular highlights on the rim from a light at the top left, with a weaker one on the opposite side;
 * - a soft drop shadow outside the shape.
 *
 * Elements come in levels (backdrop dimming, panel, cards, controls, droplets). Each level is drawn from a fresh
 * capture of the frame, so a droplet refracts the control under it, which refracts the panel, which refracts the
 * world. HUD mods such as Gnetum composite the HUD during the GUI pass, so only here is the main framebuffer current
 * and holding the finished world image.
 */
public final class GlassFx {
    private GlassFx() {}

    private static final String VS = """
            #version 330 core
            uniform vec4 uRect;   // x, y (GL, bottom-up), w, h in pixels
            uniform vec2 uScreen;
            uniform float uPad;
            void main() {
                vec2 v = vec2(gl_VertexID & 1, (gl_VertexID >> 1) & 1);
                vec2 p = uRect.xy - uPad + v * (uRect.zw + 2.0 * uPad);
                gl_Position = vec4(p / uScreen * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static final String FS = """
            #version 330 core
            uniform sampler2D uScene;
            uniform vec2 uScreen;
            uniform vec4 uRect;
            uniform float uRadius;
            uniform float uScale;    // physical pixels per GUI unit
            uniform float uBlur;     // frost: mip level (0 = clear glass)
            uniform float uRefract;  // rim displacement, GUI units
            uniform float uBand;     // width of the curved rim, GUI units
            uniform float uZoom;     // magnification of the whole element (1 = none)
            uniform vec4 uTint;      // rgb + amount
            uniform float uDim;      // brightness kept from the backdrop
            uniform float uAdapt;    // extra darkening of bright backdrops
            uniform float uSpec;     // specular rim strength
            uniform float uShadow;   // drop shadow strength
            uniform float uOpacity;
            out vec4 oColor;

            float sdRound(vec2 p, vec2 b, float r) {
                vec2 q = abs(p) - b + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            vec3 sampleScene(vec2 px) {
                vec2 uv = clamp(px / uScreen, vec2(0.5) / uScreen, 1.0 - vec2(0.5) / uScreen);
                if (uBlur <= 0.01) return textureLod(uScene, uv, 0.0).rgb;
                // ring of taps on a blurred mip: smooth frost without a separable blur
                float r = exp2(uBlur) * 0.9;
                vec3 c = textureLod(uScene, uv, uBlur).rgb * 2.0;
                for (int i = 0; i < 6; i++) {
                    float a = 6.2831853 * (float(i) + 0.5) / 6.0;
                    c += textureLod(uScene, clamp((px + vec2(cos(a), sin(a)) * r) / uScreen, 0.0, 1.0), uBlur).rgb;
                }
                return c / 8.0;
            }

            void main() {
                vec2 p = gl_FragCoord.xy;
                vec2 hb = uRect.zw * 0.5;
                vec2 centre = uRect.xy + hb;
                vec2 lp = p - centre;
                float r = min(uRadius, min(hb.x, hb.y));
                float d = sdRound(lp, hb, r);
                vec3 under = texelFetch(uScene, ivec2(p), 0).rgb;

                // drop shadow (outside the shape): soft, a little below
                if (d > 0.5) {
                    if (uShadow <= 0.0) discard;
                    float sd = sdRound(lp + vec2(0.0, 2.5 * uScale), hb, r);
                    float sh = uShadow * exp(-max(sd, 0.0) / (5.0 * uScale)) * smoothstep(0.0, 2.0 * uScale, d);
                    oColor = vec4(0.0, 0.0, 0.0, sh * uOpacity);
                    return;
                }
                float cov = clamp(0.5 - d, 0.0, 1.0);

                const float e = 0.75;
                vec2 g = vec2(sdRound(lp + vec2(e, 0.0), hb, r) - sdRound(lp - vec2(e, 0.0), hb, r),
                              sdRound(lp + vec2(0.0, e), hb, r) - sdRound(lp - vec2(0.0, e), hb, r));
                vec2 n = dot(g, g) > 1e-6 ? normalize(g) : vec2(0.0);

                // curved rim: a quarter-circle profile, steep at the very edge
                float band = max(1.0, min(uBand * uScale, min(hb.x, hb.y)));
                float t = clamp(-d / band, 0.0, 1.0);             // 0 on the edge, 1 where the glass is flat
                float k = 1.0 - t;
                float slope = k / sqrt(max(1.0 - k * k, 0.02));   // derivative of the circular profile
                float bend = clamp(slope * 0.35, 0.0, 1.6);

                vec2 sp = centre + lp / uZoom - n * bend * uRefract * uScale;
                float ca = bend * 1.2 * uScale;
                vec3 col = vec3(sampleScene(sp + n * ca).r, sampleScene(sp).g, sampleScene(sp - n * ca).b);

                // adaptive darkening keeps text readable over snow, sky and lights
                float lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
                col *= uDim * (1.0 - uAdapt * smoothstep(0.3, 0.95, lum));
                col = mix(col, uTint.rgb, uTint.a);

                // light: specular rim from the top left, weaker on the opposite side, and a faint inner glow
                vec2 L = normalize(vec2(-0.55, 0.85));
                float rim = exp(-(-d) / (1.1 * uScale));
                float spec = rim * (pow(max(dot(n, L), 0.0), 1.6) + 0.45 * pow(max(dot(n, -L), 0.0), 2.0) + 0.12);
                col += uSpec * (0.55 * spec + 0.05 * bend);
                // a broad, very soft highlight across the upper part of the glass
                col += uSpec * 0.035 * smoothstep(-hb.y, hb.y, lp.y);

                oColor = vec4(col, cov * uOpacity);
            }
            """;

    /** One glass element. Coordinates in GUI units (y down). */
    public static final class Glass {
        public float x, y, w, h, r;
        public int level;
        public float blur, refract = 6f, band = 10f, zoom = 1f;
        public int tint;
        public float tintAmt, dim = 1f, adapt, spec = 0.5f, shadow, opacity = 1f;

        public Glass rect(float x, float y, float w, float h, float r) { this.x = x; this.y = y; this.w = w; this.h = h; this.r = r; return this; }
        public Glass level(int l) { level = l; return this; }
        public Glass blur(float b) { blur = b; return this; }
        public Glass refract(float amount, float band) { refract = amount; this.band = band; return this; }
        public Glass zoom(float z) { zoom = z; return this; }
        public Glass tint(int rgb, float amt) { tint = rgb; tintAmt = amt; return this; }
        public Glass dim(float d, float adapt) { dim = d; this.adapt = adapt; return this; }
        public Glass spec(float s) { spec = s; return this; }
        public Glass shadow(float s) { shadow = s; return this; }
        public Glass opacity(float o) { opacity = o; return this; }
    }

    public static final int LEVEL_DIM = -1, LEVEL_PANEL = 0, LEVEL_CARD = 1, LEVEL_CONTROL = 2, LEVEL_DROP = 3;

    private static int program, vao, fbo, capTex, capW, capH, boundTarget = -1;
    private static int locScene, locScreen, locRect, locRadius, locScale, locPad, locBlur, locRefract, locBand, locZoom,
            locTint, locDim, locAdapt, locSpec, locShadow, locOpacity;
    private static boolean broken;
    private static final GlStateSnapshot state = new GlStateSnapshot();

    private static final ArrayList<Glass> screenGlass = new ArrayList<>();
    private static final ArrayList<Glass> hudGlass = new ArrayList<>();
    private static long hudStamp;

    /** Off switch (config) and failure latch. */
    public static boolean enabled() { return Config.glassRefraction && !broken; }

    /** Queues a glass element of the current screen for this frame. */
    public static void add(Glass g) {
        if (enabled() && g.opacity > 0.004f && g.w > 0 && g.h > 0) screenGlass.add(g);
    }

    /** Darkens the whole frame behind a modal panel (amount 0..1). */
    public static void dimBackdrop(float amount) {
        if (amount <= 0.003f) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        add(new Glass().rect(-4, -4, mc.getWindow().getScaledWidth() + 8, mc.getWindow().getScaledHeight() + 8, 0)
                .level(LEVEL_DIM).refract(0, 1).spec(0).dim(1f - amount, 0f));
    }

    /** Starts a new set of HUD glass. The HUD may be redrawn less often than every frame, so it persists. */
    public static void beginHud() { hudGlass.clear(); hudStamp = System.nanoTime(); }

    public static void addHud(Glass g) {
        if (enabled() && g.opacity > 0.004f) hudGlass.add(g);
    }

    /** GameRenderer.render, right before GuiRenderer.render. */
    public static void flush() {
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean hud = !hudGlass.isEmpty() && System.nanoTime() - hudStamp < 300_000_000L && HudOverlay.visible(mc);
        if (screenGlass.isEmpty() && !hud) return;
        ArrayList<Glass> all = new ArrayList<>(screenGlass);
        if (hud) all.addAll(hudGlass);
        try {
            if (!enabled()) return;
            Framebuffer fb = mc.getFramebuffer();
            if (fb == null) return;
            GpuTexture ct = fb.getColorAttachment();
            if (!(ct instanceof GlTexture color)) return;
            int W = fb.textureWidth, H = fb.textureHeight;
            float s = (float) mc.getWindow().getScaleFactor();
            float sx = (float) W / Math.max(1, mc.getWindow().getFramebufferWidth());
            float sy = (float) H / Math.max(1, mc.getWindow().getFramebufferHeight());
            all.sort(Comparator.comparingInt(g -> g.level));

            int bSrcRgb = GL33C.glGetInteger(GL33C.GL_BLEND_SRC_RGB), bDstRgb = GL33C.glGetInteger(GL33C.GL_BLEND_DST_RGB),
                    bSrcA = GL33C.glGetInteger(GL33C.GL_BLEND_SRC_ALPHA), bDstA = GL33C.glGetInteger(GL33C.GL_BLEND_DST_ALPHA),
                    bEqRgb = GL33C.glGetInteger(GL33C.GL_BLEND_EQUATION_RGB), bEqA = GL33C.glGetInteger(GL33C.GL_BLEND_EQUATION_ALPHA);
            state.save();
            try {
                if (program == 0) init();
                GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
                {   // re-attached every time: after a resize (e.g. a hi-res screenshot) Minecraft recreates the
                    // color texture and the new one can reuse the old GL name, while the FBO still holds the deleted one
                    GL33C.glFramebufferTexture2D(GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, color.getGlId(), 0);
                    GL33C.glDrawBuffer(GL33C.GL_COLOR_ATTACHMENT0);
                    int st = GL33C.glCheckFramebufferStatus(GL33C.GL_FRAMEBUFFER);
                    if (st != GL33C.GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("glass FBO incomplete 0x" + Integer.toHexString(st));
                    boundTarget = color.getGlId();
                }
                GlStateSnapshot.prepareFullscreen(W, H);
                // blended, so overlapping elements of one level (and their shadows) do not erase each other
                GL33C.glEnable(GL33C.GL_BLEND);
                GL33C.glBlendEquation(GL33C.GL_FUNC_ADD);
                GL33C.glBlendFuncSeparate(GL33C.GL_SRC_ALPHA, GL33C.GL_ONE_MINUS_SRC_ALPHA, GL33C.GL_ZERO, GL33C.GL_ONE);
                GL33C.glUseProgram(program);
                GL33C.glUniform1i(locScene, 0);
                GL33C.glUniform2f(locScreen, W, H);
                GL33C.glUniform1f(locScale, s * sx);
                GL33C.glBindVertexArray(vao);
                int level = Integer.MIN_VALUE;
                for (Glass g : all) {
                    if (g.level != level) {
                        // each level refracts everything drawn so far
                        level = g.level;
                        capture(color.getGlId(), W, H);
                        GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo);
                        GL33C.glActiveTexture(GL33C.GL_TEXTURE0);
                        GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, capTex);
                    }
                    draw(g, s, sx, sy, H);
                }
            } finally {
                GL33C.glBlendFuncSeparate(bSrcRgb, bDstRgb, bSrcA, bDstA);
                GL33C.glBlendEquationSeparate(bEqRgb, bEqA);
                state.restore();
            }
        } catch (Throwable t) {
            broken = true;
            SpDlss.LOG.warn("SP-DLSS: glass refraction disabled", t);
        } finally {
            screenGlass.clear();
        }
    }

    private static void draw(Glass g, float s, float sx, float sy, int H) {
        float px = g.x * s * sx, pw = g.w * s * sx, ph = g.h * s * sy;
        float py = H - (g.y + g.h) * s * sy;
        GL33C.glUniform4f(locRect, px, py, pw, ph);
        GL33C.glUniform1f(locRadius, Math.min(g.r * s * sx, Math.min(pw, ph) / 2f));
        GL33C.glUniform1f(locPad, g.shadow > 0 ? 14f * s * sx : 2f);
        GL33C.glUniform1f(locBlur, g.blur);
        GL33C.glUniform1f(locRefract, g.refract);
        GL33C.glUniform1f(locBand, g.band);
        GL33C.glUniform1f(locZoom, Math.max(0.5f, g.zoom));
        GL33C.glUniform4f(locTint, ((g.tint >> 16) & 255) / 255f, ((g.tint >> 8) & 255) / 255f, (g.tint & 255) / 255f, g.tintAmt);
        GL33C.glUniform1f(locDim, g.dim);
        GL33C.glUniform1f(locAdapt, g.adapt);
        GL33C.glUniform1f(locSpec, g.spec);
        GL33C.glUniform1f(locShadow, g.shadow);
        GL33C.glUniform1f(locOpacity, g.opacity);
        GL33C.glDrawArrays(GL33C.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static void init() {
        program = GlStateSnapshot.program(VS, FS, "glass pass");
        locScene = GL33C.glGetUniformLocation(program, "uScene");
        locScreen = GL33C.glGetUniformLocation(program, "uScreen");
        locRect = GL33C.glGetUniformLocation(program, "uRect");
        locRadius = GL33C.glGetUniformLocation(program, "uRadius");
        locScale = GL33C.glGetUniformLocation(program, "uScale");
        locPad = GL33C.glGetUniformLocation(program, "uPad");
        locBlur = GL33C.glGetUniformLocation(program, "uBlur");
        locRefract = GL33C.glGetUniformLocation(program, "uRefract");
        locBand = GL33C.glGetUniformLocation(program, "uBand");
        locZoom = GL33C.glGetUniformLocation(program, "uZoom");
        locTint = GL33C.glGetUniformLocation(program, "uTint");
        locDim = GL33C.glGetUniformLocation(program, "uDim");
        locAdapt = GL33C.glGetUniformLocation(program, "uAdapt");
        locSpec = GL33C.glGetUniformLocation(program, "uSpec");
        locShadow = GL33C.glGetUniformLocation(program, "uShadow");
        locOpacity = GL33C.glGetUniformLocation(program, "uOpacity");
        vao = GL33C.glGenVertexArrays();
        fbo = GL33C.glGenFramebuffers();
    }

    /** Copies the current frame into a mipmapped texture (the frost comes from its mip chain). */
    private static void capture(int src, int W, int H) {
        if (capTex == 0 || capW != W || capH != H) {
            if (capTex != 0) GL33C.glDeleteTextures(capTex);
            capTex = GL33C.glGenTextures();
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, capTex);
            int levels = 1 + (int) Math.floor(Math.log(Math.max(W, H)) / Math.log(2));
            GL43C.glTexStorage2D(GL33C.GL_TEXTURE_2D, levels, GL33C.GL_RGBA8, W, H);
            GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MIN_FILTER, GL33C.GL_LINEAR_MIPMAP_LINEAR);
            GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MAG_FILTER, GL33C.GL_LINEAR);
            GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_WRAP_S, GL33C.GL_CLAMP_TO_EDGE);
            GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_WRAP_T, GL33C.GL_CLAMP_TO_EDGE);
            capW = W; capH = H;
        }
        GL43C.glCopyImageSubData(src, GL33C.GL_TEXTURE_2D, 0, 0, 0, 0, capTex, GL33C.GL_TEXTURE_2D, 0, 0, 0, 0, W, H, 1);
        GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, capTex);
        GL33C.glGenerateMipmap(GL33C.GL_TEXTURE_2D);
    }
}
