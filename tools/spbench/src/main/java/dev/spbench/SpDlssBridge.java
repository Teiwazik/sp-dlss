package dev.spbench;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reflection access to SP-DLSS 2 (dev.spdlss.Config / SpDlss / LowLatency). */
final class SpDlssBridge {
    private static final String CFG = "dev.spdlss.Config", CORE = "dev.spdlss.SpDlss", LAT = "dev.spdlss.LowLatency";
    private static final String[] SETTINGS = {"enabled", "model", "preset", "jitter", "jitterSignX", "jitterSignY", "motionVectors", "sharpness", "reflex", "hud", "mipBias", "mipBiasOffset"};
    private static Map<String, Object> saved;

    static boolean present() {
        try { Class.forName(CFG); return true; } catch (Throwable t) { return false; }
    }

    private static Field f(String cls, String name) throws Exception { return Class.forName(cls).getField(name); }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object en(String type, String name) throws Exception {
        return Enum.valueOf((Class<Enum>) Class.forName(CFG + "$" + type), name);
    }

    static void backup() {
        if (saved != null || !present()) return;
        saved = new LinkedHashMap<>();
        try { for (String s : SETTINGS) saved.put(s, f(CFG, s).get(null)); } catch (Throwable t) { SPBench.log("spdlss backup failed: " + t); }
    }

    static void restore() {
        if (saved == null) return;
        try { for (var e : saved.entrySet()) f(CFG, e.getKey()).set(null, e.getValue()); } catch (Throwable t) { SPBench.log("spdlss restore failed: " + t); }
    }

    /**
     * opts tokens: e f j k l m auto (model+preset), rOff rOn rUltra (low-latency mode, applied even when DLSS is off),
     * nojit, nomv, flipx, flipy, s<sharpness>.
     */
    static void apply(boolean on, String[] opts) {
        if (!present()) return;
        backup();
        try {
            String reflex = null;
            for (String o : opts) if (o.startsWith("r") && o.length() > 1 && Character.isUpperCase(o.charAt(1))) reflex = o.substring(1).toUpperCase();
            f(CFG, "reflex").set(null, en("Reflex", reflex == null ? "OFF" : reflex));
            f(CFG, "hud").set(null, en("Hud", "OFF"));
            f(CFG, "enabled").setBoolean(null, on);
            if (!on) return;
            String model = "CNN"; int preset = 5; boolean jit = true, mv = true, mb = true; float sx = 1f, sy = 1f, sharp = 0f, mbo = 0f;
            for (String o : opts) {
                switch (o) {
                    case "e" -> { model = "CNN"; preset = 5; }
                    case "f" -> { model = "CNN"; preset = 6; }
                    case "j" -> { model = "TRANSFORMER"; preset = 10; }
                    case "k" -> { model = "TRANSFORMER"; preset = 11; }
                    case "l" -> { model = "TRANSFORMER2"; preset = 12; }
                    case "m" -> { model = "TRANSFORMER2"; preset = 13; }
                    case "auto", "default" -> { model = "AUTO"; preset = 0; }
                    case "nojit" -> jit = false;
                    case "nomv" -> mv = false;
                    case "mb0" -> mb = false;
                    case "flipx" -> sx = -1f;
                    case "flipy" -> sy = -1f;
                    default -> {
                        if (o.matches("s[0-9.]+")) sharp = Float.parseFloat(o.substring(1));
                        else if (o.matches("mbo-?[0-9.]+")) mbo = Float.parseFloat(o.substring(3));
                    }
                }
            }
            f(CFG, "model").set(null, en("Model", model));
            f(CFG, "preset").setInt(null, preset);
            f(CFG, "jitter").setBoolean(null, jit);
            f(CFG, "motionVectors").setBoolean(null, mv);
            f(CFG, "jitterSignX").setFloat(null, sx);
            f(CFG, "jitterSignY").setFloat(null, sy);
            f(CFG, "sharpness").setFloat(null, sharp);
            try { f(CFG, "mipBias").setBoolean(null, mb); f(CFG, "mipBiasOffset").setFloat(null, mbo); } catch (NoSuchFieldException ignored) {}
            Class.forName(CORE).getMethod("requestReset").invoke(null);
        } catch (Throwable t) {
            SPBench.log("spdlss apply failed: " + t);
        }
    }

    static void requestDump(java.nio.file.Path dir, int frames) {
        try { Class.forName(CORE).getMethod("requestDump", java.nio.file.Path.class, int.class).invoke(null, dir, frames); }
        catch (Throwable t) { SPBench.log("spdlss dump request failed: " + t); }
    }

    static void resetLatency() {
        try { Class.forName(LAT).getMethod("resetBench").invoke(null); } catch (Throwable ignored) {}
    }

    /** Mean latency (ms) since the last reset, or -1. */
    static double latencyMean() {
        try {
            double sum = f(LAT, "benchLatencySum").getDouble(null);
            long n = f(LAT, "benchLatencyCount").getLong(null);
            return n > 0 ? Math.round(sum / n * 100) / 100.0 : -1;
        } catch (Throwable t) { return -1; }
    }

    static Map<String, Object> latencySnapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            for (String s : new String[]{"latencyP95Ms", "gpuMs", "cpuMs", "sleepMs"})
                m.put(s, Math.round(f(LAT, s).getDouble(null) * 100) / 100.0);
        } catch (Throwable t) { m.put("error", t.toString()); }
        return m;
    }

    static Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (!present()) return m;
        try {
            for (String s : new String[]{"enabled", "model", "preset", "jitter", "motionVectors", "sharpness", "reflex"})
                m.put(s, String.valueOf(f(CFG, s).get(null)));
            for (String s : new String[]{"framesUpscaled", "totalEvalUs", "lastEvalUs", "failures", "status", "activePreset", "presetNote", "dlssVersion", "dlssSource"})
                m.put(s, f(CORE, s).get(null));
            Class<?> c = Class.forName(CORE);
            m.put("renderWidth", c.getMethod("renderWidth").invoke(null));
            m.put("renderHeight", c.getMethod("renderHeight").invoke(null));
            m.put("quality", c.getMethod("sessionQuality").invoke(null));
            m.put("sessionPreset", c.getMethod("sessionPreset").invoke(null));
        } catch (Throwable t) {
            m.put("error", t.toString());
        }
        return m;
    }
}
