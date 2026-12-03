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
    /** @return GL texture names {color RGBA8, depth R32F, motion RG16F, output RGBA8} or null on failure */
    public static native int[] nativeCreateSession(int rw, int rh, int ow, int oh, int quality, int preset, int createFlags);
    public static native void nativeReleaseSession();
    /** @return CPU microseconds spent, or negative error code */
    public static native long nativeEvaluate(float jx, float jy, float mvScaleX, float mvScaleY, boolean reset, float frameTimeMs);
    /** High-resolution sleep (waitable timer + short spin). */
    public static native void nativePreciseSleep(long nanos);
    public static native void nativeShutdown();
}
