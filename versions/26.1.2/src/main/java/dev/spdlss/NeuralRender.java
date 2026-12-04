package dev.spdlss;

import org.lwjgl.opengl.GL33C;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * DLSS 5 (NVIDIA DLSS Neural Rendering), experimental.
 *
 * SP-DLSS does not ship the runtime: the user puts nvngx_dlssnr.dll into {@code <game>/spdlss/}. Without the file
 * nothing here runs. The native side (spdlss.cpp) loads it directly and evaluates NGX feature 18.
 *
 * Pipeline, per frame (render thread, inside the DLSS blit):
 * <pre>
 *   stage BEFORE: world -> DLSS 5 (render res) -> DLSS SR -> sharpen -> HUD -> frame generation
 *   stage AFTER:  world -> DLSS SR -> DLSS 5 (output res) -> sharpen -> HUD -> frame generation   (NVIDIA's order)
 * </pre>
 * Frame generation always gets the processed image, so generated frames carry the DLSS 5 look; the HUD is drawn
 * afterwards and never goes through the network. Color, depth and motion are copied upside down into the work
 * textures (GL is bottom-up, D3D top-down) so the network sees the scene the right way up; motion y flips with it.
 */
public final class NeuralRender {
    private NeuralRender() {}

    public static final int STAGE_BEFORE = 1, STAGE_AFTER = 2;

    private static boolean loadTried, loaded, linked = true;
    private static long lastFileCheck;
    private static boolean filePresent;
    private static int[] slots;
    private static int slotW, slotH;
    private static int readFbo, drawFbo;
    private static long lastInfoNanos;
    private static int failures;
    private static boolean wasActive;

    /** Status for the menu (native diagnostics). */
    public static volatile String status = "";
    public static volatile String runtimeVersion = "";
    /** Smoothed CPU time of the DLSS 5 call, ms. */
    public static volatile double cpuMs;
    /** Smoothed GPU time of the DLSS 5 work, ms (0 = unknown). */
    public static volatile double gpuMs;
    /** Smoothed time between DLSS 5 frames, ms. */
    public static volatile double frameMs;
    /** Video memory in use / budget of the process, MB (0 = unknown). */
    public static volatile long vramUsedMb, vramBudgetMb;
    private static long lastRunNanos;
    /** True when DLSS 5 processed the last upscaled frame. */
    public static volatile boolean activeLastFrame;

    public static Path file() { return SpDlss.dataDir().resolve("nvngx_dlssnr.dll"); }

    /** Whether the user supplied the runtime (checked at most once a second). */
    public static boolean filePresent() {
        long now = System.nanoTime();
        if (now - lastFileCheck > 1_000_000_000L) {
            lastFileCheck = now;
            try { filePresent = Files.isRegularFile(file()); } catch (Exception e) { filePresent = false; }
        }
        return filePresent;
    }

    public static boolean loaded() { return loaded; }
    public static boolean loadFailed() { return loadTried && !loaded; }

    /** Pushes the settings to the native side; call once per upscaled frame before either stage. */
    static void configure() {
        boolean want = Config.nrEnabled && ensureLoaded();
        if (!linked) return;
        if (!want && !wasActive) return;
        wasActive = want;
        try {
            NativeDlss.nativeNrConfigure(want ? Config.nrStage : 0, Config.nrPasses, Config.nrStyle, Config.nrNetwork,
                    Config.nrIntensity, Config.nrTone, Config.nrStructure);
        } catch (UnsatisfiedLinkError e) { linkFailed(e); }
        if (!want) activeLastFrame = false;
    }

    /** True when DLSS 5 should run at this stage in the current frame. */
    static boolean wanted(int stage) {
        return linked && loaded && Config.nrEnabled && Config.nrStage == stage && failures < 30;
    }

    private static boolean ensureLoaded() {
        if (!linked) return false;
        if (loaded) return true;
        if (loadTried || !filePresent()) {
            if (!loadTried) status = "";
            return false;
        }
        loadTried = true;
        try {
            SpDlss.LOG.info("SP-DLSS: loading DLSS 5 runtime {}", file());
            loaded = NativeDlss.nativeNrLoad(file().toAbsolutePath().toString()) == 1;
            refreshInfo(true);
            if (loaded) SpDlss.LOG.info("SP-DLSS: {}", status);
            else SpDlss.LOG.warn("SP-DLSS: {}", status);
        } catch (UnsatisfiedLinkError e) { linkFailed(e); }
        return loaded;
    }

    private static void linkFailed(UnsatisfiedLinkError e) {
        linked = false;
        loaded = false;
        status = "DLSS 5: native library is too old";
        SpDlss.LOG.warn("SP-DLSS: DLSS 5 natives unavailable", e);
    }

    private static void refreshInfo(boolean force) {
        long now = System.nanoTime();
        if (!force && now - lastInfoNanos < 250_000_000L) return;
        lastInfoNanos = now;
        try {
            String[] i = NativeDlss.nativeNrInfo();
            status = i[0];
            runtimeVersion = i[1];
            if (i.length > 4) {
                try { gpuMs = Double.parseDouble(i[3]); } catch (NumberFormatException ignored) {}
                String[] v = i[4].split("/");
                if (v.length == 2) try { vramUsedMb = Long.parseLong(v[0]); vramBudgetMb = Long.parseLong(v[1]); } catch (NumberFormatException ignored) {}
            }
        } catch (UnsatisfiedLinkError e) { linkFailed(e); }
    }

    /**
     * Runs DLSS 5 in place on {@code color} (w x h, GL orientation). Depth and motion (render size dw x dh, motion as
     * UV deltas) are resampled to w x h. Jitter is in pixels of the color image (0 after upscaling).
     *
     * @return false if it did not run (the image is then left untouched)
     */
    static boolean run(int color, int depth, int motion, int w, int h, int dw, int dh, float jx, float jy, boolean reset) {
        try {
            if (slots == null || slotW != w || slotH != h) {
                slots = NativeDlss.nativeNrSlots(w, h);
                slotW = w; slotH = h;
                if (slots == null) { refreshInfo(true); failures++; return false; }
            }
            GlStateSnapshot s = snap();
            s.save();
            try {
                blit(color, w, h, slots[0], w, h);
                blit(depth, dw, dh, slots[1], w, h);
                blit(motion, dw, dh, slots[2], w, h);
            } finally { s.restore(); }

            // image flipped to D3D orientation: motion y and jitter y change sign
            long us = NativeDlss.nativeNrEvaluate(jx, -jy, w, -h, reset);
            refreshInfo(us < 0);
            if (us < 0) {
                failures++;
                activeLastFrame = false;
                if (failures == 30) SpDlss.LOG.error("SP-DLSS: DLSS 5 failed 30 times in a row, skipping it. {}", status);
                return false;
            }
            failures = 0;
            s.save();
            try { blit(slots[0], w, h, color, w, h); } finally { s.restore(); }
            cpuMs = cpuMs == 0 ? us / 1000.0 : cpuMs + (us / 1000.0 - cpuMs) * 0.05;
            long now = System.nanoTime();
            if (lastRunNanos != 0 && now - lastRunNanos < 2_000_000_000L) {
                double f = (now - lastRunNanos) / 1e6;
                frameMs = frameMs == 0 ? f : frameMs + (f - frameMs) * 0.1;
            }
            lastRunNanos = now;
            activeLastFrame = true;
            return true;
        } catch (UnsatisfiedLinkError e) {
            linkFailed(e);
            return false;
        }
    }

    /** Session gone or settings reset: work textures are re-requested next time. */
    static void sessionChanged() {
        slots = null;
        failures = 0;
    }

    /**
     * Frame generation (Streamline DLSS-G) drops its frame pacing and generates nothing when a real frame takes over
     * 100 ms, so DLSS 5 must leave the game above ~10 fps for it to work.
     */
    public static boolean tooSlowForFrameGen() {
        return activeLastFrame && Config.frameGen && frameMs > 95.0;
    }

    /** VRAM over the budget: the GPU then pages to system memory and everything gets many times slower. */
    public static boolean vramOverBudget() {
        return vramBudgetMb > 0 && vramUsedMb > vramBudgetMb;
    }

    /** The cheapest DLSS 5 setup that keeps its look: render resolution, small network, one pass. */
    public static void applyFastPreset() {
        Config.nrStage = STAGE_BEFORE;
        Config.nrNetwork = 2;
        Config.nrPasses = 1;
        frameMs = 0;
        lastRunNanos = 0;
        retry();
    }

    /** Settings changed in the menu: give a failing DLSS 5 another chance. */
    public static void retry() { failures = 0; }

    private static GlStateSnapshot snapshot;

    private static GlStateSnapshot snap() {
        if (snapshot == null) snapshot = new GlStateSnapshot();
        if (readFbo == 0) { readFbo = GL33C.glGenFramebuffers(); drawFbo = GL33C.glGenFramebuffers(); }
        return snapshot;
    }

    /** Copies src (sw x sh) into dst (dw x dh), upside down, nearest filtering. */
    private static void blit(int src, int sw, int sh, int dst, int dw, int dh) {
        GL33C.glBindFramebuffer(GL33C.GL_READ_FRAMEBUFFER, readFbo);
        GL33C.glFramebufferTexture2D(GL33C.GL_READ_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, src, 0);
        GL33C.glBindFramebuffer(GL33C.GL_DRAW_FRAMEBUFFER, drawFbo);
        GL33C.glFramebufferTexture2D(GL33C.GL_DRAW_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, dst, 0);
        GL33C.glReadBuffer(GL33C.GL_COLOR_ATTACHMENT0);
        GL33C.glDrawBuffer(GL33C.GL_COLOR_ATTACHMENT0);
        GL33C.glDisable(GL33C.GL_SCISSOR_TEST);
        GL33C.glColorMask(true, true, true, true);
        GL33C.glBlitFramebuffer(0, 0, sw, sh, 0, dh, dw, 0, GL33C.GL_COLOR_BUFFER_BIT, GL33C.GL_NEAREST);
    }
}
