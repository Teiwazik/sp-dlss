package dev.spdlss.ui;

import dev.spdlss.Config;
import dev.spdlss.L;
import dev.spdlss.LowLatency;
import dev.spdlss.SpDlss;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.spdlss.ui.Ui.*;

import dev.spdlss.ui.Ui.Spring;

/** Optional on-screen readout (top-left). */
public final class HudOverlay {
    private HudOverlay() {}

    // size and fade animations: the capsule glides to new widths instead of snapping, and fades in when shown
    private static final Spring aw = new Spring(), ah = new Spring(), appear = new Spring();
    private static long lastNanos;
    private static Config.Hud lastMode;

    /** Animated size for this frame; starts a fade-in after the overlay was hidden or switched. */
    private static float[] animate(Config.Hud mode, int w, int h) {
        long now = System.nanoTime();
        float dt = lastNanos == 0 ? 0.016f : Math.min(0.1f, (now - lastNanos) / 1e9f);
        if (lastNanos == 0 || now - lastNanos > 300_000_000L || mode != lastMode) { appear.snap(0f); aw.snap(w); ah.snap(h); }
        lastNanos = now;
        lastMode = mode;
        float a = Math.max(0f, Math.min(1f, appear.step(1f, dt, 0.4f, 1f)));
        return new float[]{aw.step(w, dt, 0.32f, 0.9f), ah.step(h, dt, 0.32f, 0.9f), a};
    }

    public static void render(DrawContext c) {
        Config.Hud mode = Config.hud;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (!visible(mc)) return;
        dev.spdlss.GlassFx.beginHud();

        boolean active = SpDlss.isActive();
        int fps = mc.getCurrentFps();
        String dlss = active ? "DLSS " + Config.presetLetter(SpDlss.activePreset > 0 ? SpDlss.activePreset : Config.effectivePreset())
                + " " + Math.round(100.0 * SpDlss.renderWidth() / Math.max(1, SpDlss.outputWidth())) + "%"
                : Config.enabled ? "DLSS …" : L.t("DLSS выкл", "DLSS off");
        String lat = LowLatency.isWorking() ? String.format(Locale.ROOT, "%.1f %s", LowLatency.latencyMs, L.t("мс", "ms")) : "—";

        boolean gen = dev.spdlss.FrameGen.generating();
        int outFps = dev.spdlss.FrameGen.outputFps(fps);
        float mult = dev.spdlss.FrameGen.multiplier();

        if (mode == Config.Hud.COMPACT) {
            String s = gen
                    ? dlss + "  " + outFps + " FPS  " + String.format(Locale.ROOT, "(DLSS-G %.1fx, %s %d)", mult, L.t("рендер", "rendered"), fps) + "  " + lat
                    : dlss + "  " + fps + " FPS  " + lat;
            float[] an = animate(mode, width(s) + 18, 15);
            float w = an[0], h = an[1];
            int[] o = origin(mc, Math.round(w), Math.round(h));
            boolean refr = dev.spdlss.GlassFx.enabled();
            if (refr) lens(c, o[0], o[1], w, h, h / 2f, hudGlass().opacity(an[2]), true);
            Ui.opacity = an[2];
            if (!refr) glass(c, o[0], o[1], w, h, h / 2f, 0xB0121814, 0xC8070A08, 0.6f);
            dot(c, o[0] + 6, o[1] + h / 2f - 1.75f, active);
            textMid(c, s, o[0] + 12, o[1] + h / 2f, TEXT);
            Ui.opacity = 1f;
            return;
        }

        List<String[]> lines = new ArrayList<>();
        lines.add(new String[]{"SP-DLSS", active ? L.t("работает", "active") : Config.enabled ? L.t("ожидание", "waiting") : L.t("выкл", "off")});
        if (active) {
            lines.add(new String[]{L.t("Разрешение", "Resolution"), SpDlss.renderWidth() + "×" + SpDlss.renderHeight() + " → " + SpDlss.outputWidth() + "×" + SpDlss.outputHeight()});
            lines.add(new String[]{L.t("Модель", "Model"), Config.model.fullName() + " · " + Config.presetLetter(SpDlss.activePreset > 0 ? SpDlss.activePreset : Config.effectivePreset())});
            lines.add(new String[]{"Mip bias", dev.spdlss.MipBias.current() == 0f ? "0" : String.format(Locale.ROOT, "%.2f", dev.spdlss.MipBias.current())});
            lines.add(new String[]{"DLSS CPU", String.format(Locale.ROOT, "%.2f %s", SpDlss.evalMsAvg, L.t("мс", "ms"))});
        }
        if (gen) {
            lines.add(new String[]{"FPS", outFps + "  " + L.t("(рендер ", "(rendered ") + fps + String.format(Locale.ROOT, ", %.1f %s)", LowLatency.frameMs, L.t("мс", "ms"))});
            lines.add(new String[]{L.t("Генерация", "Frame Gen"), String.format(Locale.ROOT, "DLSS-G %.1fx  +%d FPS", mult, Math.max(0, outFps - fps))});
        } else {
            lines.add(new String[]{"FPS", fps + String.format(Locale.ROOT, "  (%.1f %s)", LowLatency.frameMs, L.t("мс", "ms"))});
            if (dev.spdlss.FrameGen.presenting())
                lines.add(new String[]{L.t("Генерация", "Frame Gen"), L.t("DLSS-G пауза (меню или окно не активно)", "DLSS-G paused (menu or window not focused)")});
        }
        lines.add(new String[]{L.t("Задержка", "Latency"), lat + (LowLatency.isWorking() ? String.format(Locale.ROOT, "  p95 %.1f", LowLatency.latencyP95Ms) : "")});
        lines.add(new String[]{"GPU / CPU", String.format(Locale.ROOT, "%.1f / %.1f %s", LowLatency.gpuMs, LowLatency.cpuMs, L.t("мс", "ms"))});
        lines.add(new String[]{"Reflex", Config.reflex.label() + (LowLatency.sleepMs > 0.05 ? String.format(Locale.ROOT, "  (%s %.1f)", L.t("ожид.", "wait"), LowLatency.sleepMs) : "")});

        int lw = 0, vw = 0;
        for (String[] l : lines) { lw = Math.max(lw, width(l[0])); vw = Math.max(vw, width(l[1])); }
        float[] an = animate(mode, lw + vw + 24, lines.size() * 10 + 13);
        float w = an[0], h = an[1];
        int[] o = origin(mc, Math.round(w), Math.round(h));
        boolean refr = dev.spdlss.GlassFx.enabled();
        if (refr) lens(c, o[0], o[1], w, h, 9f, hudGlass().opacity(an[2]), true);
        Ui.opacity = an[2];
        if (!refr) glass(c, o[0], o[1], w, h, 7f, 0xB0121814, 0xC8070A08, 0.5f);
        int y = o[1] + 5;
        for (int i = 0; i < lines.size(); i++) {
            String[] l = lines.get(i);
            if (i == 0) {
                dot(c, o[0] + 7, y + capMid() - 1.75f, active);
                text(c, l[0], o[0] + 13, y, TEXT);
                textRight(c, l[1], Math.round(o[0] + w - 8), y, active ? ACCENT_HI : DIM);
                fadeLine(c, o[0] + 6, y + 11, w - 12, 0x30FFFFFF);
                y += 13;
                continue;
            }
            text(c, l[0], o[0] + 8, y, DIM);
            text(c, l[1], o[0] + 14 + lw, y, TEXT);
            y += 10;
        }
        Ui.opacity = 1f;
    }

    /** Whether the overlay is shown at all (also gates its refracted backdrop, which outlives the HUD pass). */
    public static boolean visible(MinecraftClient mc) {
        if (Config.hud == Config.Hud.OFF || mc.options.hudHidden || mc.currentScreen instanceof SpDlssScreen) return false;
        return mc.getDebugHud() == null || !mc.getDebugHud().shouldShowDebugHud();
    }

    /** Status dot: lit green with a halo when DLSS works. */
    private static void dot(DrawContext c, float x, float y, boolean on) {
        if (on) glow(c, x, y, 3.5f, 3.5f, 1.75f, ACCENT, 1.6f);
        rr(c, x, y, 3.5f, 3.5f, 1.75f, on ? ACCENT_HI : FAINT, on ? ACCENT : FAINT);
    }

    private static int[] origin(MinecraftClient mc, int w, int h) {
        int sw = mc.getWindow().getScaledWidth(), sh = mc.getWindow().getScaledHeight();
        return switch (Config.hudCorner) {
            case TOP_LEFT -> new int[]{3, 3};
            case TOP_RIGHT -> new int[]{sw - w - 3, 3};
            case BOTTOM_LEFT -> new int[]{3, sh - h - 3};
            case BOTTOM_RIGHT -> new int[]{sw - w - 3, sh - h - 3};
        };
    }
}
