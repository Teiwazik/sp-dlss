package dev.spdlss;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.opengl.GL33C;

import java.nio.file.Path;

/**
 * DLSS Frame Generation (DLSS-G via NVIDIA Streamline).
 *
 * While it is on, the frame is not presented with glfwSwapBuffers: GL copies the final frame, the HUD-less frame
 * (DLSS output before the HUD is drawn), depth and motion vectors into textures shared with a D3D12 device, and
 * fg.cpp presents through a Streamline swap chain in a child window that covers the game window. DLSS-G then
 * inserts generated frames. Images are flipped vertically on the way (GL is bottom-up, D3D top-down).
 *
 * Hooks: {@link #frameStart()} before input is read, {@link #renderStart()} at GameRenderer.renderWorld HEAD,
 * {@link #afterUpscale} right after DLSS wrote the upscaled frame, {@link #swap(long)} instead of glfwSwapBuffers.
 */
public final class FrameGen {
    private FrameGen() {}

    // PCL markers (sl_pcl.h)
    private static final int SIMULATION_END = 1, RENDER_SUBMIT_START = 2;

    private static boolean initTried, ready, broken;
    public static volatile String status = "off";
    private static int[] tex;                 // final, hudless, depth, mvec (shared with D3D12)
    private static int cw, ch, crw, crh;
    private static boolean presenting, haveFrame, frameStarted;
    private static final float[] consts = new float[84];
    private static int readFbo, drawFbo;
    private static int failures;

    // stats (HUD / settings screen)
    public static volatile int presentedPerFrame, statusFlags, maxGenerated;
    private static long lastStatsNanos, statsTicks;

    /** Measured frames on screen per rendered frame (1 = no generation), smoothed over ~1 s. */
    private static volatile float multiplier = 1f;

    public static boolean presenting() { return presenting; }

    /** True while DLSS-G actually inserts frames. */
    public static boolean generating() { return presenting && multiplier > 1.05f; }

    /** Frames on screen per rendered frame right now (1 when not generating). */
    public static float multiplier() { return generating() ? multiplier : 1f; }

    /** Displayed FPS for a rendered FPS: rendered × measured multiplier while generating. */
    public static int outputFps(int renderedFps) { return Math.round(renderedFps * multiplier()); }
    public static boolean isReady() { return ready; }
    public static boolean initFailed() { return initTried && !ready; }

    /** Frame generation wanted right now (DLSS must be upscaling: depth and motion vectors come from it). */
    private static boolean desired() {
        return Config.enabled && Config.frameGen && !broken && SpDlss.isActive() && NativeDlss.isLoaded();
    }

    /**
     * Loads opendlssg (RTX 30) and Streamline. Called before DLSS-SR initialises NGX when frame generation is enabled
     * at start-up, so the GPU architecture NGX sees already comes through opendlssg's hook.
     */
    public static boolean ensureInit() {
        if (initTried) return ready;
        initTried = true;
        try {
            if (!NativeDlss.isLoaded()) { status = "native library not loaded"; return false; }
            Path dir = FabricLoader.getInstance().getGameDir().resolve("spdlss").resolve("bin").resolve("fg");
            if (!NativeDlss.extractFrameGen(dir)) { status = "frame generation files missing"; return false; }
            String odg = Config.fgUnlock ? dir.resolve("odg_spdlss.dll").toAbsolutePath().toString() : "";
            int r = NativeDlss.nativeFgInit(dir.toAbsolutePath().toString(), odg);
            status = NativeDlss.nativeFgInfo();
            ready = r == 1;
            SpDlss.LOG.info("SP-DLSS frame generation init={} : {}", r, status);
        } catch (Throwable t) {
            status = "init error: " + t;
            SpDlss.LOG.error("SP-DLSS: frame generation init failed", t);
        }
        return ready;
    }

    /** Before input is read: Reflex sleep and a new Streamline frame token. */
    public static void frameStart() {
        frameStarted = false;
        if (!presenting) return;
        try {
            NativeDlss.nativeFgFrameStart(Config.reflex == Config.Reflex.ULTRA ? 2 : 1);
            frameStarted = true;
        } catch (Throwable t) { fail(t); }
    }

    /** GameRenderer.renderWorld HEAD. */
    public static void renderStart() {
        if (!presenting || !frameStarted) return;
        NativeDlss.nativeFgMarker(SIMULATION_END);
        NativeDlss.nativeFgMarker(RENDER_SUBMIT_START);
    }

    /**
     * Right after DLSS wrote the upscaled frame (no HUD yet). Copies HUD-less color, depth and motion vectors and
     * stores the frame's camera constants.
     */
    public static void afterUpscale(int outTex, int depthTex, int mvTex, int ow, int oh, int rw, int rh,
                                    Matrix4f proj, Matrix4f view, Matrix4f prevProj, Matrix4f prevView,
                                    double cx, double cy, double cz, double px, double py, double pz,
                                    float jitterX, float jitterY, boolean reset) {
        if (!presenting || tex == null || ow != cw || oh != ch || rw != crw || rh != crh) return;
        try {
            GlStateSnapshot s = snapshot();
            s.save();
            try {
                blitFlipped(outTex, tex[1], ow, oh);
                blitFlipped(depthTex, tex[2], rw, rh);
                blitFlipped(mvTex, tex[3], rw, rh);
            } finally {
                s.restore();
            }
            buildConstants(proj, view, prevProj, prevView, cx, cy, cz, px, py, pz, jitterX, jitterY, rw, rh);
            haveFrame = true;
            resetFlag = reset;
        } catch (Throwable t) { fail(t); }
    }

    private static boolean resetFlag;
    private static int handDepthTex;
    private static final UiMaskPass uiMask = new UiMaskPass();

    /** Render-resolution depth texture holding only the first-person hand this frame (0 = not available). */
    public static void handDepth(int tex, float max) { handDepthTex = tex; handDepthMax = max; }
    private static float handDepthMax = 0.99999f;

    /** Replaces glfwSwapBuffers. @return true when the frame was presented here (GL must not swap). */
    public static boolean swap(long window) {
        try {
            boolean want = desired() && ensureInit();
            Minecraft mc = Minecraft.getInstance();
            RenderTarget fb = mc.gameRenderer.mainRenderTarget();
            int w = fb != null ? fb.width : 0, h = fb != null ? fb.height : 0;
            int rw = SpDlss.renderWidth(), rh = SpDlss.renderHeight();
            if (want && (w <= 0 || h <= 0 || rw <= 0 || rh <= 0)) want = false;

            if (!want) {
                if (presenting) destroy();
                return false;
            }
            // The framebuffer differs from the window only while something renders off-screen for a moment
            // (hi-res screenshot mods: 4K for one shot, then back). Those frames go out through GL; the presenter
            // is kept as it is instead of being torn down and rebuilt twice.
            int ww = mc.getWindow().getWidth(), wh = mc.getWindow().getHeight();
            if (ww > 0 && wh > 0 && (w != ww || h != wh)) {
                haveFrame = false;
                return false;
            }
            if (!presenting || w != cw || h != ch || rw != crw || rh != crh) {
                if (!create(window, w, h, rw, rh)) return false;
                return false;   // this frame still goes out through GL; the next one through DLSS-G
            }

            GpuTexture color = fb.getColorTexture();
            if (!(color instanceof GlTexture gc)) return false;
            GlStateSnapshot s = snapshot();
            s.save();
            try {
                blitFlipped(gc.glId(), tex[0], w, h);
                if (!haveFrame) blitFlipped(gc.glId(), tex[1], w, h);
            } finally {
                s.restore();
            }
            boolean ui = Config.fgStableHud && tex.length > 4;
            if (ui) uiMask.run(tex[0], tex[1], haveFrame ? handDepthTex : 0, handDepthMax, tex[4], w, h);
            if (ui && SpDlss.maskDumpLeft > 0) { SpDlss.maskDumpLeft = 0; SpDlss.dumpRaw("uimask", tex[4], w, h, false); }
            handDepthTex = 0;
            boolean inGame = mc.level != null && mc.gui.screen() == null && haveFrame;
            int flags = (resetFlag || !haveFrame ? 1 : 0) | (mc.options.enableVsync().get() ? 2 : 0) | (ui ? 4 : 0);
            int frames = Config.fgFrames;
            if (maxGenerated > 0) frames = Math.min(frames, maxGenerated);
            int r = NativeDlss.nativeFgPresent(consts, flags, inGame ? 1 : 0, frames);
            haveFrame = false;
            if (r < 0) {
                status = NativeDlss.nativeFgInfo();
                // a failed Present (e.g. E_ABORT after a resize) usually clears with a fresh swap chain:
                // rebuild the presenter next frame, give up only when rebuilding keeps failing
                SpDlss.LOG.warn("SP-DLSS: frame generation present failed ({}), rebuilding the presenter", status);
                if (++failures > 10) { SpDlss.LOG.error("SP-DLSS: frame generation keeps failing, disabling: {}", status); broken = true; }
                destroy();
                return false;   // not shown by DLSS-G: let GL present this one
            }
            failures = 0;
            long now = System.nanoTime();
            if (now - lastStatsNanos > 250_000_000L) {
                lastStatsNanos = now;
                int[] st = NativeDlss.nativeFgStats();
                presentedPerFrame = st[0]; statusFlags = st[1]; maxGenerated = st[2];
                float m = st.length > 3 && st[3] > 0 ? st[3] / 100f : Math.max(1, st[0]);
                multiplier = multiplier <= 1.001f && m > 1.05f ? m : multiplier + (m - multiplier) * 0.35f;
                avgAcc += st.length > 3 ? st[3] : st[0] * 100L; focusAcc += st.length > 4 ? st[4] : 100; accN++;
                if (++statsTicks % 20 == 1) {
                    SpDlss.LOG.info("SP-DLSS frame gen: {} frames presented per rendered frame (avg {}), status 0x{}, max generated {}, mode {}, game window in front {}%, particles with own motion {}/{}",
                            st[0], String.format(java.util.Locale.ROOT, "%.2f", avgAcc / 100.0 / Math.max(1, accN)),
                            Integer.toHexString(st[1]), st[2], inGame ? "on" : "off (menu)", focusAcc / Math.max(1, accN), ParticleMotion.lastCount, ParticleMotion.lastSeen);
                    avgAcc = 0; focusAcc = 0; accN = 0;
                }
                String log = NativeDlss.nativeFgDrainLog();
                if (log != null && !log.isBlank()) SpDlss.LOG.warn("[Streamline] {}", log.trim());
            }
            return true;
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }

    private static boolean create(long window, int w, int h, int rw, int rh) {
        if (presenting) destroy();
        long hwnd = SDLProperties.SDL_GetPointerProperty(SDLVideo.SDL_GetWindowProperties(window), SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
        int[] t = hwnd == 0 ? null : NativeDlss.nativeFgCreate(hwnd, w, h, rw, rh);
        status = NativeDlss.nativeFgInfo();
        if (t == null || t.length < 4) {
            SpDlss.LOG.error("SP-DLSS: frame generation presenter failed: {}", status);
            if (++failures > 3) broken = true;
            return false;
        }
        tex = t;
        cw = w; ch = h; crw = rw; crh = rh;
        presenting = true;
        haveFrame = false;
        maxGenerated = 0;
        SpDlss.LOG.info("SP-DLSS: {}", status);
        return true;
    }

    private static long avgAcc, focusAcc, accN;

    public static void destroy() {
        if (!presenting) return;
        presenting = false;
        tex = null;
        haveFrame = false;
        try { NativeDlss.nativeFgDestroy(); } catch (Throwable t) { SpDlss.LOG.warn("SP-DLSS: presenter release failed", t); }
        presentedPerFrame = 0;
        multiplier = 1f;
        uiMask.reset();
        if (!broken) status = ready ? L.t("готов", "ready") : status;
    }

    /** Called when the user changes the setting. */
    public static void settingsChanged() {
        broken = false;
        failures = 0;
    }

    // ------------------------------------------------------------------ helpers
    private static GlStateSnapshot snap;

    private static GlStateSnapshot snapshot() {
        if (snap == null) snap = new GlStateSnapshot();
        if (readFbo == 0) { readFbo = GL33C.glGenFramebuffers(); drawFbo = GL33C.glGenFramebuffers(); }
        return snap;
    }

    /** Copies src into dst, upside down (same size). */
    private static void blitFlipped(int src, int dst, int w, int h) {
        GL33C.glBindFramebuffer(GL33C.GL_READ_FRAMEBUFFER, readFbo);
        GL33C.glFramebufferTexture2D(GL33C.GL_READ_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, src, 0);
        GL33C.glBindFramebuffer(GL33C.GL_DRAW_FRAMEBUFFER, drawFbo);
        GL33C.glFramebufferTexture2D(GL33C.GL_DRAW_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, dst, 0);
        GL33C.glReadBuffer(GL33C.GL_COLOR_ATTACHMENT0);
        GL33C.glDrawBuffer(GL33C.GL_COLOR_ATTACHMENT0);
        GL33C.glDisable(GL33C.GL_SCISSOR_TEST);
        GL33C.glColorMask(true, true, true, true);
        GL33C.glBlitFramebuffer(0, 0, w, h, 0, h, w, 0, GL33C.GL_COLOR_BUFFER_BIT, GL33C.GL_NEAREST);
    }

    /**
     * Streamline constants (row-major, row vectors == JOML's column-major storage of column-vector matrices).
     * GL clip z is [-1,1] while the depth buffer holds [0,1]; Z rescales clip z to [0,1] so depth matches clip z,
     * as Streamline expects. Motion vectors are UV deltas (prev - cur) with GL's y up: scale (1, -1).
     */
    private static void buildConstants(Matrix4f proj, Matrix4f view, Matrix4f prevProj, Matrix4f prevView,
                                       double cx, double cy, double cz, double px, double py, double pz,
                                       float jx, float jy, int rw, int rh) {
        Matrix4f z = new Matrix4f().translation(0f, 0f, 0.5f).scale(1f, 1f, 0.5f);   // z' = 0.5 z + 0.5 w
        Matrix4f zi = new Matrix4f(z).invert();
        Matrix4f viewToClip = new Matrix4f(z).mul(proj);
        Matrix4f clipToView = new Matrix4f(viewToClip).invert();
        Matrix4f cur = new Matrix4f(proj).mul(view);
        Matrix4f prev = new Matrix4f(prevProj).mul(prevView).translate((float) (cx - px), (float) (cy - py), (float) (cz - pz));
        Matrix4f c2p = new Matrix4f(z).mul(prev).mul(new Matrix4f(cur).invert()).mul(zi);
        Matrix4f p2c = new Matrix4f(c2p).invert();
        viewToClip.get(consts, 0);
        clipToView.get(consts, 16);
        c2p.get(consts, 32);
        p2c.get(consts, 48);
        consts[64] = jx; consts[65] = -jy;
        consts[66] = 1f; consts[67] = -1f;
        consts[68] = (float) cx; consts[69] = (float) cy; consts[70] = (float) cz;
        // rows of the view rotation are the camera axes in world space
        consts[71] = view.m01(); consts[72] = view.m11(); consts[73] = view.m21();   // up
        consts[74] = view.m00(); consts[75] = view.m10(); consts[76] = view.m20();   // right
        consts[77] = -view.m02(); consts[78] = -view.m12(); consts[79] = -view.m22(); // forward (-z)
        float m22 = proj.m22(), m32 = proj.m32();
        consts[80] = m32 / (m22 - 1f);                       // near
        consts[81] = m32 / (m22 + 1f);                       // far
        consts[82] = (float) (2.0 * Math.atan(1.0 / proj.m11()));
        consts[83] = proj.m11() / proj.m00();
    }

    private static void fail(Throwable t) {
        SpDlss.LOG.error("SP-DLSS: frame generation error, disabling", t);
        status = "error: " + t;
        broken = true;
        try { destroy(); } catch (Throwable ignored) {}
    }
}
