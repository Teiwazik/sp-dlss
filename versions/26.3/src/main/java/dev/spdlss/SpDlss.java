package dev.spdlss;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL43C;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SP-DLSS: replaces RenderScale's FSR/bilinear upscale with NVIDIA DLSS Super Resolution.
 *
 * Pipeline per frame (render thread):
 *  1. GameRenderer.renderWorld HEAD     -> beginFrame(): pick sub-pixel jitter for this frame
 *  2. getBasicProjectionMatrix RETURN    -> jitter is pre-multiplied into the world projection (Iris uses it too)
 *  3. WorldRenderer.render HEAD          -> capture view / projection matrices and camera position
 *  4. before the hand depth clear        -> reconstruct depth + camera motion vectors from the low-res depth
 *  5. RenderScale.blitAndBlendToTexture  -> onBlit(): copy low-res color, patch hand, run DLSS (D3D11 NGX through
 *                                           WGL_NV_DX_interop2), RCAS-sharpen into the full-res target
 */
public final class SpDlss implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("SP-DLSS");
    public static final String VERSION = FabricLoader.getInstance().getModContainer("spdlss")
            .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");

    // ---- stats ----
    public static volatile long framesUpscaled;
    public static volatile long totalEvalUs;
    public static volatile long lastEvalUs;
    public static volatile double evalMsAvg;
    public static volatile long failures;
    public static volatile String status = "not initialised";
    /** Preset DLSS reports it actually uses (from the NGX log), 0 = unknown. */
    public static volatile int activePreset;
    public static volatile String presetNote = "";
    public static volatile String gpuName = "?", dlssVersion = "?", dlssSource = "?";

    private static boolean initTried;
    private static boolean available;
    private static Path baseDir;

    // session
    private static int sRw, sRh, sOw, sOh, sQuality = -99, sPreset = -99, sFlags = -1;
    private static int[] tex; // color, depth, mv, output
    private static boolean needReset = true;
    private static final MotionPass pass = new MotionPass();
    private static final SharpenPass sharpen = new SharpenPass();
    private static int logFramesLeft;

    // per-frame camera state
    private static final Matrix4f curView = new Matrix4f(), curProjJit = new Matrix4f(), curProj = new Matrix4f();
    private static final Matrix4f prevView = new Matrix4f(), prevProj = new Matrix4f();
    private static double camX, camY, camZ, prevCamX, prevCamY, prevCamZ;
    private static boolean haveCur, havePrev;

    // jitter
    private static long frameCounter;
    private static long lastUpscaleFrame = -10;
    private static boolean frameJitterActive;
    private static float jitterPxX, jitterPxY;
    private static float appliedNdcX, appliedNdcY;
    private static long lastEvalNanos;

    @Override
    public void onInitializeClient() {
        baseDir = FabricLoader.getInstance().getGameDir().resolve("spdlss");
        Config.load();
        NativeDlss.load(baseDir.resolve("bin"));   // no GL/D3D work here; enables the precise timer early
        cleanupLegacy();
        try {
            SpDlssKeys.register();
            ClientLifecycleEvents.CLIENT_STARTED.register(mc -> RenderScaleBridge.applyFromConfig());
        if (FabricLoader.getInstance().isModLoaded("iris"))
            net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(ShaderTweaks::tick);
        } catch (Throwable t) {
            LOG.warn("SP-DLSS: Fabric API hooks unavailable", t);
        }
        LOG.info("SP-DLSS {} loaded (enabled={}, quality={}, model={}, preset={}, reflex={})",
                VERSION, Config.enabled, Config.quality, Config.model, Config.presetLetter(Config.effectivePreset()), Config.reflex);
    }

    /** v1 staged the DLSS runtime from another mod's folder; v2 always re-selects an NVIDIA-signed runtime. */
    private static void cleanupLegacy() {
        try { Files.deleteIfExists(baseDir.resolve("nvngx_dlss.dll.legacy")); } catch (Exception ignored) {}
    }

    public static void requestReset() { needReset = true; }

    /** {@code <game>/spdlss}: natives, NGX cache, and the user's own DLSS 5 runtime. */
    public static Path dataDir() {
        return baseDir != null ? baseDir : FabricLoader.getInstance().getGameDir().resolve("spdlss");
    }

    /** Called by the settings UI after anything changed. */
    public static void settingsChanged(boolean scaleChanged) {
        if (scaleChanged) RenderScaleBridge.applyFromConfig();
        needReset = true;
        Config.save();
    }

    // ------------------------------------------------------------------ frame hooks
    /** GameRenderer.renderWorld HEAD. */
    public static void beginFrame() {
        frameCounter++;
        boolean upscaledRecently = frameCounter - lastUpscaleFrame <= 2;
        frameJitterActive = Config.enabled && Config.jitter && available && upscaledRecently && sRw > 0;
        MipBias.update(Config.enabled && available && upscaledRecently && sRw > 0, sRw, sOw);
        ParticleMotion.beginFrame(Config.enabled && available && sRw > 0);
        if (frameJitterActive) {
            float ratio = (float) sOw / sRw;
            int phases = Math.max(8, Math.round(8f * ratio * ratio));
            int idx = (int) (frameCounter % phases) + 1;
            jitterPxX = halton(idx, 2) - 0.5f;
            jitterPxY = halton(idx, 3) - 0.5f;
            appliedNdcX = 2f * jitterPxX / sRw;
            appliedNdcY = 2f * jitterPxY / sRh;
        } else {
            jitterPxX = jitterPxY = 0f;
            appliedNdcX = appliedNdcY = 0f;
        }
    }

    /** GameRenderer.getBasicProjectionMatrix RETURN: clip-space translation = whole-image sub-pixel shift. */
    public static Matrix4f jitterProjection(Matrix4f proj) {
        if (!frameJitterActive) return proj;
        return new Matrix4f().translation(appliedNdcX, appliedNdcY, 0f).mul(proj);
    }

    /** WorldRenderer.render HEAD. */
    /** World projection of the current frame (26.1+: recorded where GameRenderer uploads it). */
    public static final Matrix4f lastWorldProjection = new Matrix4f();

    public static void captureCamera(Matrix4f view, Matrix4f projection, double x, double y, double z) {
        curView.set(view);
        curProjJit.set(projection);
        curProj.set(new Matrix4f().translation(-appliedNdcX, -appliedNdcY, 0f).mul(projection));
        camX = x; camY = y; camZ = z;
        haveCur = true;
    }

    // ------------------------------------------------------------------ main hook
    /** @return true when DLSS produced the output (RenderScale's own upscale must then be skipped). */
    public static boolean onBlit(RenderTarget in, RenderTarget out) {
        if (!Config.enabled || in == null || out == null) return false;
        if (!ensureInit()) return false;
        try {
            int rw = in.width, rh = in.height, ow = out.width, oh = out.height;
            if (rw <= 0 || rh <= 0 || ow <= 0 || oh <= 0 || rw > ow || rh > oh) return false;
            GpuTexture inColor = in.getColorTexture(), inDepth = in.getDepthTexture(), outColor = out.getColorTexture();
            if (!(inColor instanceof GlTexture ic) || !(inDepth instanceof GlTexture id) || !(outColor instanceof GlTexture oc)) return false;

            int quality = Config.forceQuality >= 0 ? Config.forceQuality : qualityFor((double) rw / ow);
            int flags = 1 << 1; // MVLowRes; motion vectors exclude jitter, LDR input
            if (!ensureSession(rw, rh, ow, oh, quality, Config.effectivePreset(), flags)) return false;
            if (logFramesLeft > 0) { logFramesLeft--; readNgxLog(); }

            GL43C.glCopyImageSubData(ic.glId(), GL43C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    tex[0], GL43C.GL_TEXTURE_2D, 0, 0, 0, 0, rw, rh, 1);
            boolean reset;
            if (motionFrame == frameCounter) {
                reset = motionReset;
                pass.handOverlay(id.glId(), tex[1], tex[2], biasTex(), rw, rh);
            } else {
                reflectionFrame = -1;
                reset = runMotion(id.glId(), 0, 0, rw, rh, (float) Config.handDistance);
            }
            if (dumpFramesLeft > 0) { dumpInputs(rw, rh); dumpRaw("rawdepth", id.glId(), rw, rh, true); if (motionFrame == frameCounter && opaqueFrame == frameCounter) dumpRaw("opaquedepth", opaqueDepthTex, rw, rh, true); maskDumpLeft = 1; }

            long now = System.nanoTime();
            float dtMs = lastEvalNanos == 0 ? 16.6f : Math.min(250f, (now - lastEvalNanos) / 1e6f);
            lastEvalNanos = now;
            if (biasNative) {
                try { NativeDlss.nativeSetBiasMask(reflectionFrame == frameCounter); }
                catch (UnsatisfiedLinkError e) { biasNative = false; LOG.warn("SP-DLSS: native bias mask unavailable, reflections without it"); }
            }
            // DLSS 5, cheap variant: on the jittered render-resolution frame, DLSS SR then upscales its result
            NeuralRender.configure();
            boolean nrDone = false;
            if (NeuralRender.wanted(NeuralRender.STAGE_BEFORE))
                nrDone = NeuralRender.run(tex[0], tex[1], tex[2], rw, rh, rw, rh,
                        jitterPxX * Config.jitterSignX, jitterPxY * Config.jitterSignY, reset);
            long us = NativeDlss.nativeEvaluate(jitterPxX * Config.jitterSignX, jitterPxY * Config.jitterSignY,
                    (float) rw, (float) rh, reset, dtMs);
            if (us < 0) {
                failures++;
                status = "evaluate failed (" + us + "): " + info()[3];
                if (failures > 30) { LOG.error("SP-DLSS: too many evaluate failures, disabling. {}", status); Config.enabled = false; }
                return false;
            }
            // DLSS 5 in NVIDIA's order: on the upscaled frame, before the HUD and before frame generation
            if (NeuralRender.wanted(NeuralRender.STAGE_AFTER))
                nrDone = NeuralRender.run(tex[3], tex[1], tex[2], ow, oh, rw, rh, 0f, 0f, reset);
            if (!nrDone) NeuralRender.activeLastFrame = false;
            float sharp = Config.sharpness;
            if (sharp > 0.001f) {
                sharpen.run(tex[3], oc.glId(), ow, oh, sharp);
            } else {
                GL43C.glCopyImageSubData(tex[3], GL43C.GL_TEXTURE_2D, 0, 0, 0, 0,
                        oc.glId(), GL43C.GL_TEXTURE_2D, 0, 0, 0, 0, ow, oh, 1);
            }

            // hand-only depth is there when depth/motion were captured before vanilla's hand depth clear
            // (Iris: the hand is already in the world depth, compressed; vanilla: the hand-only depth after the clear)
            if (FrameGen.presenting()) {
                boolean early = motionFrame == frameCounter;
                if (early && pass.handMax > 0f) FrameGen.handDepth(tex[1], IRIS_HAND_MAX);
                else FrameGen.handDepth(early ? id.glId() : 0, 0.99999f);
            }
            if (FrameGen.presenting())
                FrameGen.afterUpscale(oc.glId(), tex[1], tex[2], ow, oh, rw, rh, curProj, curView, prevProj, prevView,
                        camX, camY, camZ, prevCamX, prevCamY, prevCamZ,
                        jitterPxX * Config.jitterSignX, jitterPxY * Config.jitterSignY, reset || !havePrev);

            lastEvalUs = us;
            totalEvalUs += us;
            evalMsAvg = framesUpscaled == 0 ? us / 1000.0 : evalMsAvg + (us / 1000.0 - evalMsAvg) * 0.05;
            framesUpscaled++;
            lastUpscaleFrame = frameCounter;
            needReset = false;
            prevView.set(curView);
            prevProj.set(curProj);
            prevCamX = camX; prevCamY = camY; prevCamZ = camZ;
            havePrev = haveCur;
            return true;
        } catch (Throwable t) {
            failures++;
            status = "error: " + t;
            LOG.error("SP-DLSS frame failed", t);
            if (failures > 30) Config.enabled = false;
            return false;
        }
    }

    private static long motionFrame = -1;
    private static boolean earlyLogged;
    private static boolean motionReset;

    /** Iris draws the first-person hand into the world depth, scaled by MC_HAND_DEPTH (0.125): window depth 0.5..0.5625. */
    static final float IRIS_HAND_MAX = 0.5626f;
    private static Object irisApi;
    private static java.lang.reflect.Method irisInUse;
    private static boolean irisChecked;

    /** True while an Iris shader pack renders the world. */
    static boolean irisShaders() {
        if (!irisChecked) {
            irisChecked = true;
            try {
                Class<?> c = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                irisApi = c.getMethod("getInstance").invoke(null);
                irisInUse = c.getMethod("isShaderPackInUse");
            } catch (Throwable t) { irisApi = null; }
        }
        if (irisApi == null) return false;
        try { return (Boolean) irisInUse.invoke(irisApi); } catch (Throwable t) { return false; }
    }

    private static int biasTex() { return tex != null && tex.length > 4 ? tex[4] : 0; }

    /** Frame whose motion pass produced reflection vectors and a bias mask. */
    private static long reflectionFrame = -1;
    private static boolean biasNative = true;

    private static boolean runMotion(int depthTex, int fullDepth, int opaqueDepth, int rw, int rh, float handDist) {
        pass.handMax = irisShaders() ? IRIS_HAND_MAX : 0f;
        boolean reset = needReset || !havePrev || !haveCur || frameCounter - lastUpscaleFrame > 2;
        if (havePrev && haveCur) {
            double dx = camX - prevCamX, dy = camY - prevCamY, dz = camZ - prevCamZ;
            double rd = Config.resetDistance;
            if (dx * dx + dy * dy + dz * dz > rd * rd) reset = true;
        }
        Matrix4f a = new Matrix4f(curProjJit).mul(curView).invert();
        Matrix4f b = new Matrix4f(curProj).mul(curView);
        Matrix4f c = (!reset && Config.motionVectors)
                ? new Matrix4f(prevProj).mul(prevView).translate((float) (camX - prevCamX), (float) (camY - prevCamY), (float) (camZ - prevCamZ))
                : new Matrix4f(b);
        boolean refl = !reset && Config.motionVectors && fullDepth != 0 && opaqueDepth != 0 && biasTex() != 0;
        pass.run(depthTex, refl ? fullDepth : 0, refl ? opaqueDepth : 0, tex[1], tex[2], biasTex(), rw, rh, a, b, c, handDist);
        if (refl) reflectionFrame = frameCounter;
        if (!reset && Config.motionVectors) ParticleMotion.draw(depthTex, tex[2], rw, rh, b, c, curProj, camX, camY, camZ);
        return reset;
    }

    // opaque-only depth (copied right before translucent terrain)
    private static int opaqueDepthTex, opaqueW, opaqueH, opaqueFormat;
    private static long opaqueFrame = -1;
    private static boolean opaqueLogged, opaqueBroken;

    /** Main pass, before translucent terrain: keep a copy of the opaque-only depth for motion vectors. */
    public static void beforeTranslucent() {
        if (!Config.enabled || !available || tex == null || !haveCur || !(Config.opaqueDepthMotion || Config.reflectionMotion) || opaqueBroken) return;
        try {
            RenderTarget fb = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainRenderTarget();
            if (fb == null || fb.width != sRw || fb.height != sRh) return;
            if (!(fb.getDepthTexture() instanceof GlTexture d)) return;
            int prevTex = GL43C.glGetInteger(GL43C.GL_TEXTURE_BINDING_2D);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, d.glId());
            int fmt = GL43C.glGetTexLevelParameteri(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_TEXTURE_INTERNAL_FORMAT);
            if (opaqueDepthTex == 0 || opaqueW != sRw || opaqueH != sRh || opaqueFormat != fmt) {
                if (opaqueDepthTex != 0) GL43C.glDeleteTextures(opaqueDepthTex);
                opaqueDepthTex = GL43C.glGenTextures();
                GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, opaqueDepthTex);
                GL43C.glTexStorage2D(GL43C.GL_TEXTURE_2D, 1, fmt, sRw, sRh);
                GL43C.glTexParameteri(GL43C.GL_TEXTURE_2D, GL43C.GL_TEXTURE_MIN_FILTER, GL43C.GL_NEAREST);
                GL43C.glTexParameteri(GL43C.GL_TEXTURE_2D, GL43C.GL_TEXTURE_MAG_FILTER, GL43C.GL_NEAREST);
                opaqueW = sRw; opaqueH = sRh; opaqueFormat = fmt;
            }
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, prevTex);
            GL43C.glCopyImageSubData(d.glId(), GL43C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    opaqueDepthTex, GL43C.GL_TEXTURE_2D, 0, 0, 0, 0, sRw, sRh, 1);
            opaqueFrame = frameCounter;
            if (!opaqueLogged) { opaqueLogged = true; LOG.info("SP-DLSS: motion vectors use opaque-only depth (format 0x{})", Integer.toHexString(fmt)); }
        } catch (Throwable t) {
            opaqueBroken = true;
            LOG.warn("SP-DLSS: opaque depth copy failed, using full depth", t);
        }
    }

    /** Right before vanilla clears depth for the first-person hand: world depth is complete. */
    public static void beforeHandDepthClear() {
        if (!Config.enabled || !available || tex == null || !haveCur) return;
        try {
            RenderTarget fb = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainRenderTarget();
            if (fb == null || fb.width != sRw || fb.height != sRh) return;
            if (!(fb.getDepthTexture() instanceof GlTexture d)) return;
            boolean haveOpaque = opaqueFrame == frameCounter;
            int depth = haveOpaque && Config.opaqueDepthMotion ? opaqueDepthTex : d.glId();
            boolean refl = haveOpaque && Config.reflectionMotion;
            reflectionFrame = -1;
            motionReset = runMotion(depth, refl ? d.glId() : 0, refl ? opaqueDepthTex : 0, sRw, sRh, 0f);
            motionFrame = frameCounter;
            if (!earlyLogged) { earlyLogged = true; LOG.info("SP-DLSS: depth/motion captured before hand depth clear"); }
        } catch (Throwable t) {
            LOG.warn("SP-DLSS: early motion pass failed", t);
        }
    }

    // ------------------------------------------------------------------ helpers
    static int qualityFor(double ratio) {
        if (ratio >= 0.99) return 5;   // DLAA
        if (ratio >= 0.66) return 2;   // MaxQuality
        if (ratio >= 0.57) return 1;   // Balanced
        if (ratio >= 0.49) return 0;   // MaxPerf
        return 3;                      // UltraPerformance
    }

    private static boolean ensureInit() {
        if (initTried) return available;
        initTried = true;
        try {
            if (!NativeDlss.load(baseDir.resolve("bin"))) { status = "native load failed: " + NativeDlss.loadError(); return false; }
            Path cache = baseDir.resolve("ngx");
            Files.createDirectories(cache);
            // Streamline + opendlssg must come before NGX (DLSS-SR) so NGX sees the GPU through opendlssg's hook
            if (Config.frameGen) FrameGen.ensureInit();
            String over = Config.dlssDll == null ? "" : Config.dlssDll.trim();
            if (!over.isEmpty()) over = FabricLoader.getInstance().getGameDir().resolve(over).toAbsolutePath().toString();
            int r = NativeDlss.nativeInit(cache.toAbsolutePath().toString(), over);
            String[] i = info();
            gpuName = i[0]; dlssVersion = i[1]; dlssSource = i[2]; status = i[3];
            available = r == 1;
            readNgxLog();
            LOG.info("SP-DLSS init={} : {}", r, status);
        } catch (Throwable t) {
            status = "init error: " + t;
            LOG.error("SP-DLSS init failed", t);
            available = false;
        }
        return available;
    }

    private static boolean ensureSession(int rw, int rh, int ow, int oh, int quality, int pre, int flags) {
        if (tex != null && rw == sRw && rh == sRh && ow == sOw && oh == sOh && quality == sQuality && pre == sPreset && flags == sFlags) return true;
        readNgxLog(); // drop stale lines
        activePreset = 0;
        presetNote = "";
        int[] t = NativeDlss.nativeCreateSession(rw, rh, ow, oh, quality, pre, flags);
        NeuralRender.sessionChanged();
        status = info()[3];
        if (t == null || t.length < 4) {
            failures++;
            tex = null;
            sRw = 0;
            LOG.error("SP-DLSS: session create failed: {}", status);
            if (failures > 5) Config.enabled = false;
            return false;
        }
        tex = t;
        sRw = rw; sRh = rh; sOw = ow; sOh = oh; sQuality = quality; sPreset = pre; sFlags = flags;
        pass.setTargets(tex[1], tex[2]);
        needReset = true;
        logFramesLeft = 10;
        readNgxLog();
        LOG.info("SP-DLSS: {}", status);
        return true;
    }

    private static final Pattern USING = Pattern.compile("Using (?:App hint|DRS Overridden|Default Overriden) Preset (?:Preset_)?([A-Z])\\b");
    private static final Pattern FALLBACK = Pattern.compile("App hint Preset (?:Preset_)?([A-Z]) is not available, using title default Preset (?:Preset_)?([A-Z])");
    private static final Pattern RENDER = Pattern.compile("Render Preset: (?:Preset_)?([A-Z])\\b");

    /** Parses the NGX log for the render preset DLSS actually selected. */
    private static void readNgxLog() {
        if (!NativeDlss.isLoaded()) return;
        String s;
        try { s = NativeDlss.nativeDrainLog(); } catch (Throwable t) { return; }
        if (s == null || s.isEmpty()) return;
        String slot = switch (sQuality) {
            case 5 -> "(DLAA)"; case 1 -> "(Balanced)"; case 0 -> "(Perf)"; case 3 -> "(UltraPerf)"; case 4 -> "(UltraQuality)"; default -> "(Quality)";
        };
        for (String line : s.split("\n")) {
            if (line.isBlank() || line.contains("RayReconstruction")) continue;
            if (line.contains("rror") || line.contains("arning")) { LOG.debug("[NGX] {}", line.trim()); continue; }
            if (!line.contains("Preset") || !line.contains(slot)) continue;
            LOG.info("[NGX] {}", line.substring(Math.max(0, line.indexOf("Info:"))).trim());
            Matcher m = FALLBACK.matcher(line);
            if (m.find()) {
                activePreset = m.group(2).charAt(0) - 'A' + 1;
                presetNote = L.t("пресет " + m.group(1) + " недоступен", "preset " + m.group(1) + " unavailable");
                continue;
            }
            m = USING.matcher(line);
            if (m.find()) { activePreset = m.group(1).charAt(0) - 'A' + 1; continue; }
            m = RENDER.matcher(line);
            if (m.find()) activePreset = m.group(1).charAt(0) - 'A' + 1;
        }
    }

    public static String[] info() {
        try { return NativeDlss.isLoaded() ? NativeDlss.nativeGetInfo() : new String[]{"?", "?", "?", status}; }
        catch (Throwable t) { return new String[]{"?", "?", "?", status}; }
    }

    private static float halton(int index, int base) {
        float f = 1f, r = 0f;
        while (index > 0) {
            f /= base;
            r += f * (index % base);
            index /= base;
        }
        return r;
    }

    // ------------------------------------------------------------------ debug dump (motion-vector validation)
    private static volatile int dumpFramesLeft;
    private static volatile Path dumpDir;
    private static int dumpSeq;

    public static void requestDump(Path dir, int frames) {
        dumpDir = dir;
        dumpSeq = 0;
        dumpFramesLeft = frames;
    }

    static volatile int maskDumpLeft;

    /** Diagnostic: raw GL texture to a file (depth as r32f, else r8). */
    public static void dumpRaw(String name, int glTex, int w, int h, boolean depth) {
        if (glTex == 0 || dumpDir == null) return;
        java.nio.ByteBuffer b = org.lwjgl.system.MemoryUtil.memAlloc(w * h * 4);
        try {
            int prevPack = GL43C.glGetInteger(GL43C.GL_PACK_ALIGNMENT);
            int prevBuf = GL43C.glGetInteger(GL43C.GL_PIXEL_PACK_BUFFER_BINDING);
            int prevTex = GL43C.glGetInteger(GL43C.GL_TEXTURE_BINDING_2D);
            GL43C.glBindBuffer(GL43C.GL_PIXEL_PACK_BUFFER, 0);
            GL43C.glPixelStorei(GL43C.GL_PACK_ALIGNMENT, 1);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, glTex);
            if (depth) GL43C.glGetTexImage(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_DEPTH_COMPONENT, GL43C.GL_FLOAT, b);
            else GL43C.glGetTexImage(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_RED, GL43C.GL_UNSIGNED_BYTE, b);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, prevTex);
            GL43C.glPixelStorei(GL43C.GL_PACK_ALIGNMENT, prevPack);
            GL43C.glBindBuffer(GL43C.GL_PIXEL_PACK_BUFFER, prevBuf);
            byte[] arr = new byte[depth ? w * h * 4 : w * h];
            b.get(arr);
            Files.createDirectories(dumpDir);
            Files.write(dumpDir.resolve(String.format("dump%02d_%dx%d.%s.%s", dumpSeq - 1, w, h, name, depth ? "r32f" : "r8")), arr);
        } catch (Throwable t) {
            LOG.warn("SP-DLSS raw dump failed", t);
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(b);
        }
    }

    private static void dumpInputs(int w, int h) {
        java.nio.ByteBuffer color = org.lwjgl.system.MemoryUtil.memAlloc(w * h * 4);
        java.nio.ByteBuffer mv = org.lwjgl.system.MemoryUtil.memAlloc(w * h * 8);
        java.nio.ByteBuffer depth = org.lwjgl.system.MemoryUtil.memAlloc(w * h * 4);
        try {
            int prevPack = GL43C.glGetInteger(GL43C.GL_PACK_ALIGNMENT);
            int prevBuf = GL43C.glGetInteger(GL43C.GL_PIXEL_PACK_BUFFER_BINDING);
            int prevTex = GL43C.glGetInteger(GL43C.GL_TEXTURE_BINDING_2D);
            GL43C.glBindBuffer(GL43C.GL_PIXEL_PACK_BUFFER, 0);
            GL43C.glPixelStorei(GL43C.GL_PACK_ALIGNMENT, 1);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, tex[0]);
            GL43C.glGetTexImage(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_RGBA, GL43C.GL_UNSIGNED_BYTE, color);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, tex[2]);
            GL43C.glGetTexImage(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_RG, GL43C.GL_FLOAT, mv);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, tex[1]);
            GL43C.glGetTexImage(GL43C.GL_TEXTURE_2D, 0, GL43C.GL_RED, GL43C.GL_FLOAT, depth);
            GL43C.glBindTexture(GL43C.GL_TEXTURE_2D, prevTex);
            GL43C.glPixelStorei(GL43C.GL_PACK_ALIGNMENT, prevPack);
            GL43C.glBindBuffer(GL43C.GL_PIXEL_PACK_BUFFER, prevBuf);
            Path dir = dumpDir;
            Files.createDirectories(dir);
            String base = String.format("dump%02d_%dx%d", dumpSeq++, w, h);
            for (Object[] e : new Object[][]{{"color.rgba8", color}, {"mv.rg32f", mv}, {"depth.r32f", depth}}) {
                java.nio.ByteBuffer bb = (java.nio.ByteBuffer) e[1];
                byte[] arr = new byte[bb.remaining()];
                bb.get(arr);
                Files.write(dir.resolve(base + "." + e[0]), arr);
            }
        } catch (Throwable t) {
            LOG.warn("SP-DLSS dump failed", t);
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(color);
            org.lwjgl.system.MemoryUtil.memFree(mv);
            org.lwjgl.system.MemoryUtil.memFree(depth);
            dumpFramesLeft--;
        }
    }

    public static boolean isAvailable() { return available; }
    public static boolean initAttempted() { return initTried; }
    /** True when DLSS produced the last frame. */
    public static boolean isActive() { return Config.enabled && available && frameCounter - lastUpscaleFrame <= 2; }
    public static int renderWidth() { return sRw; }
    public static int renderHeight() { return sRh; }
    public static int outputWidth() { return sOw; }
    public static int outputHeight() { return sOh; }
    public static int sessionQuality() { return sQuality; }
    public static int sessionPreset() { return sPreset; }
}
