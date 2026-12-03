package dev.spdlss;

/** Reflection bridge to RenderScale (dev.zelo.renderscale), which renders the world at a reduced resolution. */
public final class RenderScaleBridge {
    private RenderScaleBridge() {}

    private static Boolean present;

    public static boolean present() {
        if (present == null) {
            try { Class.forName("dev.zelo.renderscale.RenderScale"); present = true; } catch (Throwable t) { present = false; }
        }
        return present;
    }

    public static float scale() {
        try {
            Object c = Class.forName("dev.zelo.renderscale.RenderScale").getMethod("getConfig").invoke(null);
            return c.getClass().getField("scale").getFloat(c);
        } catch (Throwable t) {
            return 1f;
        }
    }

    /** Sets RenderScale's world scale (and the Iris scale to "follow"); persists RenderScale's config. */
    public static boolean setScale(float s) {
        if (!present()) return false;
        try {
            Class<?> rs = Class.forName("dev.zelo.renderscale.RenderScale");
            Object c = rs.getMethod("getConfig").invoke(null);
            float cur = c.getClass().getField("scale").getFloat(c);
            float iris = c.getClass().getField("irisScale").getFloat(c);
            if (Math.abs(cur - s) < 1e-4f && iris < 0f) return true;
            c.getClass().getField("scale").setFloat(c, s);
            c.getClass().getField("irisScale").setFloat(c, -1f);
            Object inst = rs.getMethod("getInstance").invoke(null);
            if (inst != null) inst.getClass().getMethod("onResolutionChanged").invoke(inst);
            Object holder = rs.getField("CONFIG").get(null);
            holder.getClass().getMethod("save").invoke(holder);
            SpDlss.requestReset();
            return true;
        } catch (Throwable t) {
            SpDlss.LOG.warn("SP-DLSS: cannot change RenderScale scale", t);
            return false;
        }
    }

    /** Applies the scale implied by the current settings (DLSS mode, or native / FSR while DLSS is off). */
    public static void applyFromConfig() {
        if (Config.enabled) setScale(Config.targetScale());
        else if (Config.whenOff == Config.WhenOff.NATIVE) setScale(1f);
        else setScale(Config.targetScale() >= 0.99f ? 0.667f : Config.targetScale());
    }
}
