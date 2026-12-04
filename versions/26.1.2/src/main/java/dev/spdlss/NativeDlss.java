package dev.spdlss;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/** JNI bridge to spdlss.dll (D3D11 NGX DLSS + WGL_NV_DX_interop2). GL-touching calls must be on the render thread. */
public final class NativeDlss {
    private NativeDlss() {}

    private static boolean loaded;
    private static String loadError;

    public static synchronized boolean load(Path dir) {
        if (loaded) return true;
        if (loadError != null) return false;
        try {
            byte[] dll;
            try (InputStream in = NativeDlss.class.getResourceAsStream("/natives/spdlss.dll")) {
                if (in == null) throw new IllegalStateException("natives/spdlss.dll missing from jar");
                dll = in.readAllBytes();
            }
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dll)).substring(0, 12);
            Files.createDirectories(dir);
            Path target = dir.resolve("spdlss-" + hash + ".dll");
            if (!Files.exists(target) || Files.size(target) != dll.length) {
                Path tmp = dir.resolve("spdlss-" + hash + ".tmp");
                Files.write(tmp, dll);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            // remove stale copies from older versions
            try (var s = Files.list(dir)) {
                s.filter(p -> p.getFileName().toString().startsWith("spdlss-") && !p.equals(target))
                 .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            } catch (Exception ignored) {}
            System.load(target.toAbsolutePath().toString());
            loaded = true;
            return true;
        } catch (Throwable t) {
            loadError = t.toString();
            SpDlss.LOG.error("SP-DLSS: failed to load native library", t);
            return false;
        }
    }

    /** Streamline (NVIDIA, MIT) and opendlssg (GPL-3.0) binaries shipped in the jar under /natives/fg/. */
    private static final String[] FG_FILES = {
            "sl.interposer.dll", "sl.common.dll", "sl.dlss_g.dll", "sl.reflex.dll", "sl.pcl.dll", "nvngx_dlssg.dll",
            "odg_spdlss.dll", "opendlssg.ini"};

    /** Extracts the frame-generation binaries into {@code dir} (only files whose size changed are rewritten). */
    public static synchronized boolean extractFrameGen(Path dir) {
        try {
            Files.createDirectories(dir);
            for (String name : FG_FILES) {
                byte[] data;
                try (InputStream in = NativeDlss.class.getResourceAsStream("/natives/fg/" + name)) {
                    if (in == null) { SpDlss.LOG.warn("SP-DLSS: natives/fg/{} missing from jar", name); return false; }
                    data = in.readAllBytes();
                }
                Path target = dir.resolve(name);
                if (Files.exists(target) && Files.size(target) == data.length) continue;
                if (name.endsWith(".ini") && Files.exists(target)) continue;   // keep user edits
                Path tmp = dir.resolve(name + ".tmp");
                Files.write(tmp, data);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Throwable t) {
            SpDlss.LOG.error("SP-DLSS: frame generation files could not be extracted", t);
            return false;
        }
    }

    public static boolean isLoaded() { return loaded; }
    public static String loadError() { return loadError; }

    /**
     * @param cacheDir     NGX data / staging directory
     * @param overrideDll  optional user-provided nvngx_dlss.dll (must be NVIDIA-signed), may be empty
     * @return 1 = DLSS available, 0 = not supported, negative = error (see info[3])
     */
    public static native int nativeInit(String cacheDir, String overrideDll);
    /** {gpu name, DLSS runtime version, runtime source, diagnostics} */
    public static native String[] nativeGetInfo();
    /** NGX log lines captured since the last call. */
    public static native String nativeDrainLog();
    /** @return GL texture names {color RGBA8, depth R32F, motion RG16F, output RGBA8, bias mask R8} or null on failure */
    public static native int[] nativeCreateSession(int rw, int rh, int ow, int oh, int quality, int preset, int createFlags);
    public static native void nativeReleaseSession();
    /** Pass the bias-current-color mask (texture 4 of the session) with the next evaluations. */
    public static native void nativeSetBiasMask(boolean on);
    /** @return CPU microseconds spent, or negative error code */
    public static native long nativeEvaluate(float jx, float jy, float mvScaleX, float mvScaleY, boolean reset, float frameTimeMs);
    /** High-resolution sleep (waitable timer + short spin). */
    public static native void nativePreciseSleep(long nanos);

    // DLSS 5 (user-supplied nvngx_dlssnr.dll, see NeuralRender)
    /** @return 1 = loaded, 0 = failed (see nativeNrInfo) */
    public static native int nativeNrLoad(String dllPath);
    /** stage: 0 off, 1 before DLSS SR, 2 after DLSS SR. */
    public static native void nativeNrConfigure(int stage, int passes, int style, int network, float intensity, float tone, float structure);
    /** GL ids of the work textures (color, depth, motion) sized w x h, or null. */
    public static native int[] nativeNrSlots(int w, int h);
    /** @return CPU microseconds, negative on failure */
    public static native long nativeNrEvaluate(float jx, float jy, float mvScaleX, float mvScaleY, boolean reset);
    /** [0] status, [1] runtime version, [2] CPU ms */
    public static native String[] nativeNrInfo();
    public static native void nativeShutdown();

    // ---- frame generation (fg.cpp) ----
    /** @return 1 = DLSS-G ready, 0 = not supported, negative = error (see nativeFgInfo) */
    public static native int nativeFgInit(String binDir, String odgDll);
    public static native String nativeFgInfo();
    /** @return GL textures {final RGBA8, hudless RGBA8, depth R32F, mvec RG16F} or null */
    public static native int[] nativeFgCreate(long hwnd, int w, int h, int rw, int rh);
    public static native void nativeFgDestroy();
    public static native void nativeFgFrameStart(int reflexMode);
    public static native void nativeFgMarker(int marker);
    /** @return 0 ok, negative on failure */
    public static native int nativeFgPresent(float[] constants, int flags, int mode, int frames);
    /** {frames presented per rendered frame, DLSS-G status flags, max generated frames} */
    public static native int[] nativeFgStats();
    public static native String nativeFgDrainLog();
    public static native void nativeFgShutdown();
}
