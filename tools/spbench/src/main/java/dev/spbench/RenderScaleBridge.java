package dev.spbench;

import java.util.LinkedHashMap;
import java.util.Map;

/** Reflection access to the RenderScale mod (dev.zelo.renderscale): real render-resolution scaling incl. Iris. */
final class RenderScaleBridge {
    private static final String RS = "dev.zelo.renderscale.RenderScale";
    private static Float savedScale, savedIris;
    private static Boolean savedFsr;

    static boolean present() {
        try { Class.forName(RS); return true; } catch (Throwable t) { return false; }
    }

    private static Object cfg() throws Exception { return Class.forName(RS).getMethod("getConfig").invoke(null); }

    static void apply(float scale, boolean fsr) {
        if (!present()) return;
        try {
            Object c = cfg();
            if (savedScale == null) {
                savedScale = c.getClass().getField("scale").getFloat(c);
                savedIris = c.getClass().getField("irisScale").getFloat(c);
                savedFsr = c.getClass().getField("fsr").getBoolean(c);
            }
            c.getClass().getField("scale").setFloat(c, scale);
            c.getClass().getField("irisScale").setFloat(c, scale);
            c.getClass().getField("fsr").setBoolean(c, fsr);
            Object inst = Class.forName(RS).getMethod("getInstance").invoke(null);
            inst.getClass().getMethod("onResolutionChanged").invoke(inst);
        } catch (Throwable t) {
            SPBench.log("renderscale apply failed: " + t);
        }
    }

    static void restore() {
        if (savedScale == null) return;
        try {
            Object c = cfg();
            c.getClass().getField("scale").setFloat(c, savedScale);
            c.getClass().getField("irisScale").setFloat(c, savedIris);
            c.getClass().getField("fsr").setBoolean(c, savedFsr);
            Object inst = Class.forName(RS).getMethod("getInstance").invoke(null);
            inst.getClass().getMethod("onResolutionChanged").invoke(inst);
        } catch (Throwable t) {
            SPBench.log("renderscale restore failed: " + t);
        }
    }

    static Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (!present()) return m;
        try {
            Object inst = Class.forName(RS).getMethod("getInstance").invoke(null);
            m.put("rsCurrentScale", inst.getClass().getMethod("getCurrentScaleFactor").invoke(inst));
            Object c = cfg();
            m.put("rsScale", c.getClass().getField("scale").get(c));
            m.put("rsFsr", c.getClass().getField("fsr").get(c));
        } catch (Throwable t) {
            m.put("rsError", t.toString());
        }
        return m;
    }
}
