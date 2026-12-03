package dev.spdlss.ui;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Small self-drawn widget kit for the SP-DLSS screens (flat, dark, NVIDIA-green accent). */
public final class Ui {
    private Ui() {}

    // palette
    public static final int BG = 0xF0101317;
    public static final int PANEL = 0xFF161A1F;
    public static final int CARD = 0xFF1C2127;
    public static final int CTRL = 0xFF252B33;
    public static final int CTRL_HOVER = 0xFF2F3740;
    public static final int LINE = 0xFF2A3038;
    public static final int TEXT = 0xFFE9ECEF;
    public static final int DIM = 0xFF8D96A0;
    public static final int FAINT = 0xFF5C6570;
    public static final int ACCENT = 0xFF76B900;
    public static final int ACCENT_DARK = 0xFF4E7A00;
    public static final int WARN = 0xFFF2B33D;
    public static final int BAD = 0xFFE5534B;
    public static final int BLUE = 0xFF4FA3FF;

    static TextRenderer tr() { return MinecraftClient.getInstance().textRenderer; }

    static void click() {
        MinecraftClient.getInstance().getSoundManager().play(PositionedSoundInstance.ui(SoundEvents.UI_BUTTON_CLICK, 1.0f));
    }

    /** Filled rectangle with 1px-cut corners (reads as slightly rounded at GUI scale). */
    static void rect(DrawContext c, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return;
        c.fill(x + 1, y, x + w - 1, y + h, color);
        c.fill(x, y + 1, x + 1, y + h - 1, color);
        c.fill(x + w - 1, y + 1, x + w, y + h - 1, color);
    }

    static void text(DrawContext c, String s, int x, int y, int color) { c.drawText(tr(), s, x, y, color, false); }

    static void textRight(DrawContext c, String s, int right, int y, int color) { c.drawText(tr(), s, right - tr().getWidth(s), y, color, false); }

    static void textCentered(DrawContext c, String s, int cx, int y, int color) { c.drawText(tr(), s, cx - tr().getWidth(s) / 2, y, color, false); }

    /** Text drawn at a fractional scale (for captions). */
    static void small(DrawContext c, String s, int x, int y, int color, float scale) {
        var m = c.getMatrices();
        m.pushMatrix();
        m.translate(x, y);
        m.scale(scale, scale);
        c.drawText(tr(), s, 0, 0, color, false);
        m.popMatrix();
    }

    static int smallWidth(String s, float scale) { return Math.round(tr().getWidth(s) * scale); }

    static String ellipsize(String s, int maxW) {
        if (tr().getWidth(s) <= maxW) return s;
        while (s.length() > 1 && tr().getWidth(s + "…") > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    static float approach(float cur, float target, float dt, float speed) {
        float k = 1f - (float) Math.exp(-speed * dt);
        return cur + (target - cur) * k;
    }

    static int mix(int a, int b, float t) {
        t = Math.max(0, Math.min(1, t));
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return (Math.round(aa + (ba - aa) * t) << 24) | (Math.round(ar + (br - ar) * t) << 16)
                | (Math.round(ag + (bg - ag) * t) << 8) | Math.round(ab + (bb - ab) * t);
    }

    // ================================================================== widgets
    public abstract static class W {
        int x, y, w, h;
        Supplier<List<Text>> tooltip;
        BooleanSupplier active = () -> true;
        float hoverAnim;

        W at(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; return this; }
        W tip(String... lines) {
            List<Text> l = new ArrayList<>();
            for (String s : lines) l.add(Text.literal(s));
            tooltip = () -> l;
            return this;
        }
        W tip(Supplier<List<Text>> t) { tooltip = t; return this; }
        W activeWhen(BooleanSupplier b) { active = b; return this; }
        boolean over(double mx, double my) { return mx >= x && my >= y && mx < x + w && my < y + h; }
        void tick(double mx, double my, float dt) { hoverAnim = approach(hoverAnim, over(mx, my) && active.getAsBoolean() ? 1f : 0f, dt, 18f); }
        abstract void render(DrawContext c, int mx, int my, float dt);
        boolean mouseDown(double mx, double my) { return false; }
        void mouseDrag(double mx, double my) {}
        void mouseUp() {}
        boolean scroll(double mx, double my, double amount) { return false; }
    }

    /** iOS-like switch. */
    public static final class Toggle extends W {
        final BooleanSupplier get; final Consumer<Boolean> set;
        float knob = -1;
        Toggle(BooleanSupplier get, Consumer<Boolean> set) { this.get = get; this.set = set; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            boolean on = get.getAsBoolean();
            if (knob < 0) knob = on ? 1 : 0;
            knob = approach(knob, on ? 1 : 0, dt, 16f);
            int sw = 24, sh = 12, sx = x + w - sw, sy = y + (h - sh) / 2;
            int track = mix(mix(CTRL, CTRL_HOVER, hoverAnim), ACCENT, knob);
            if (!active.getAsBoolean()) track = mix(track, PANEL, 0.6f);
            rect(c, sx, sy, sw, sh, track);
            int kx = sx + 2 + Math.round(knob * (sw - 12));
            rect(c, kx, sy + 2, 8, sh - 4, active.getAsBoolean() ? 0xFFF4F6F8 : 0xFF8D96A0);
        }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            set.accept(!get.getAsBoolean());
            click();
            return true;
        }
    }

    /** Segmented control with a sliding highlight. */
    public static final class Segmented<T> extends W {
        final Supplier<T[]> options; final Function<T, String> label; final Supplier<T> get; final Consumer<T> set;
        Predicate<T> enabled = t -> true;
        Function<T, List<Text>> optionTip;
        float pos = -1;
        Segmented(Supplier<T[]> options, Function<T, String> label, Supplier<T> get, Consumer<T> set) {
            this.options = options; this.label = label; this.get = get; this.set = set;
        }
        Segmented<T> enabledWhen(Predicate<T> p) { enabled = p; return this; }
        Segmented<T> optionTips(Function<T, List<Text>> f) { optionTip = f; return this; }
        int indexOf(T[] opts, T v) { for (int i = 0; i < opts.length; i++) if (opts[i] == v || (opts[i] != null && opts[i].equals(v))) return i; return 0; }
        int hoveredIndex(double mx, double my) {
            T[] o = options.get();
            if (!over(mx, my) || o.length == 0) return -1;
            return Math.min(o.length - 1, (int) ((mx - x) * o.length / w));
        }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            T[] o = options.get();
            if (o.length == 0) return;
            boolean act = active.getAsBoolean();
            rect(c, x, y, w, h, CTRL);
            int sel = indexOf(o, get.get());
            if (pos < 0 || pos > o.length - 1) pos = sel;
            pos = approach(pos, sel, dt, 20f);
            float segW = (float) w / o.length;
            int hi = hoveredIndex(mx, my);
            if (hi >= 0 && hi != sel && act && enabled.test(o[hi])) rect(c, Math.round(x + hi * segW) + 1, y + 1, Math.round(segW) - 2, h - 2, CTRL_HOVER);
            rect(c, Math.round(x + pos * segW) + 1, y + 1, Math.round(segW) - 2, h - 2, act ? ACCENT : FAINT);
            for (int i = 0; i < o.length; i++) {
                String s = ellipsize(label.apply(o[i]), Math.round(segW) - 4);
                int col = i == sel ? (act ? 0xFF0B0E11 : TEXT) : enabled.test(o[i]) && act ? TEXT : FAINT;
                int cx = Math.round(x + i * segW + segW / 2f);
                textCentered(c, s, cx, y + (h - 8) / 2, col);
            }
        }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            int i = hoveredIndex(mx, my);
            if (i < 0) return false;
            T v = options.get()[i];
            if (!enabled.test(v)) return true;
            if (!v.equals(get.get())) { set.accept(v); click(); }
            return true;
        }
        @Override boolean scroll(double mx, double my, double amount) {
            if (!active.getAsBoolean()) return false;
            T[] o = options.get();
            int i = indexOf(o, get.get());
            for (int step = 0; step < o.length; step++) {
                i = Math.floorMod(i + (amount > 0 ? -1 : 1), o.length);
                if (enabled.test(o[i])) { set.accept(o[i]); return true; }
            }
            return true;
        }
        List<Text> hoverTip(double mx, double my) {
            int i = hoveredIndex(mx, my);
            if (i >= 0 && optionTip != null) return optionTip.apply(options.get()[i]);
            return tooltip != null ? tooltip.get() : null;
        }
    }

    /** ◀ value ▶ cycler. */
    public static final class Selector<T> extends W {
        final T[] options; final Function<T, String> label; final Supplier<T> get; final Consumer<T> set;
        Selector(T[] options, Function<T, String> label, Supplier<T> get, Consumer<T> set) {
            this.options = options; this.label = label; this.get = get; this.set = set;
        }
        int idx() { T v = get.get(); for (int i = 0; i < options.length; i++) if (options[i] == v) return i; return 0; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            rect(c, x, y, w, h, mix(CTRL, CTRL_HOVER, hoverAnim));
            boolean act = active.getAsBoolean();
            boolean leftHover = over(mx, my) && mx < x + 14, rightHover = over(mx, my) && mx >= x + w - 14;
            text(c, "‹", x + 5, y + (h - 8) / 2, leftHover ? ACCENT : DIM);
            textRight(c, "›", x + w - 5, y + (h - 8) / 2, rightHover ? ACCENT : DIM);
            textCentered(c, ellipsize(label.apply(get.get()), w - 28), x + w / 2, y + (h - 8) / 2, act ? TEXT : FAINT);
        }
        void step(int d) { set.accept(options[Math.floorMod(idx() + d, options.length)]); click(); }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            step(mx < x + w / 2.0 ? -1 : 1);
            return true;
        }
        @Override boolean scroll(double mx, double my, double amount) {
            if (!active.getAsBoolean()) return false;
            step(amount > 0 ? -1 : 1);
            return true;
        }
    }

    /** Horizontal slider with value bubble. */
    public static final class Slider extends W {
        final double min, max, step; final DoubleSupplier get; final DoubleConsumer set; final DoubleFunction<String> fmt;
        boolean dragging;
        Runnable onRelease = () -> {};
        Slider(double min, double max, double step, DoubleSupplier get, DoubleConsumer set, DoubleFunction<String> fmt) {
            this.min = min; this.max = max; this.step = step; this.get = get; this.set = set; this.fmt = fmt;
        }
        Slider onRelease(Runnable r) { onRelease = r; return this; }
        int valueW() { return 30; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            boolean act = active.getAsBoolean();
            int tw = w - valueW() - 4;
            int ty = y + h / 2 - 1;
            double t = (get.getAsDouble() - min) / (max - min);
            t = Math.max(0, Math.min(1, t));
            rect(c, x, ty, tw, 3, CTRL);
            c.fill(x, ty, x + (int) Math.round(t * tw), ty + 3, act ? ACCENT : FAINT);
            int kx = x + (int) Math.round(t * (tw - 6));
            rect(c, kx, y + h / 2 - 5, 6, 10, act ? mix(0xFFDDE2E7, 0xFFFFFFFF, hoverAnim) : DIM);
            String v = fmt.apply(get.getAsDouble());
            rect(c, x + w - valueW(), y + 1, valueW(), h - 2, CARD);
            textCentered(c, v, x + w - valueW() / 2, y + (h - 8) / 2, act ? TEXT : FAINT);
        }
        void setFrom(double mx) {
            int tw = w - valueW() - 4;
            double t = Math.max(0, Math.min(1, (mx - x - 3) / (tw - 6)));
            double v = min + t * (max - min);
            v = Math.round(v / step) * step;
            set.accept(Math.max(min, Math.min(max, v)));
        }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            if (mx > x + w - valueW() - 4) return true;
            dragging = true;
            setFrom(mx);
            return true;
        }
        @Override void mouseDrag(double mx, double my) { if (dragging) setFrom(mx); }
        @Override void mouseUp() { if (dragging) { dragging = false; onRelease.run(); } }
        @Override boolean scroll(double mx, double my, double amount) {
            if (!active.getAsBoolean()) return false;
            set.accept(Math.max(min, Math.min(max, get.getAsDouble() + (amount > 0 ? step : -step))));
            onRelease.run();
            return true;
        }
    }

    public static final class Button extends W {
        final Supplier<String> label; final Runnable action; final boolean primary;
        Button(Supplier<String> label, Runnable action, boolean primary) { this.label = label; this.action = action; this.primary = primary; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            int bg = primary ? mix(ACCENT_DARK, ACCENT, 0.55f + 0.45f * hoverAnim) : mix(CTRL, CTRL_HOVER, hoverAnim);
            rect(c, x, y, w, h, bg);
            textCentered(c, label.get(), x + w / 2, y + (h - 8) / 2, primary ? 0xFF0B0E11 : TEXT);
        }
        @Override boolean mouseDown(double mx, double my) { click(); action.run(); return true; }
    }
}
