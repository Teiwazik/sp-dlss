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

/**
 * Self-drawn widget kit for the SP-DLSS screens: dark "liquid glass" (tinted translucent panels, a bright rim that
 * fades downwards, a soft sheen on top) with the NVIDIA-green accent. Shapes are drawn in physical pixels with
 * anti-aliased rounded corners, so they stay smooth at any GUI scale.
 */
public final class Ui {
    private Ui() {}

    // palette
    public static final int TEXT = 0xFFEEF2EE;
    public static final int DIM = 0xFF9AA59C;
    public static final int FAINT = 0xFF5F6A62;
    public static final int ACCENT = 0xFF76B900;
    public static final int ACCENT_HI = 0xFF9EE21E;
    public static final int ACCENT_LO = 0xFF4C7F00;
    public static final int ON_ACCENT = 0xFF08120A;
    public static final int WARN = 0xFFF2B33D;
    public static final int BAD = 0xFFE5534B;
    public static final int BLUE = 0xFF4FA3FF;

    // glass
    static final int PANEL_TOP = 0xD0141B16, PANEL_BOT = 0xE0070A08;
    static final int RIM_TOP = 0x50FFFFFF, RIM_BOT = 0x0EFFFFFF;
    static final int GLASS_TOP = 0x1CFFFFFF, GLASS_BOT = 0x0CFFFFFF;
    static final int GLASS_HOVER = 0x16FFFFFF;
    static final int CARD_TOP = 0x10FFFFFF, CARD_BOT = 0x05FFFFFF;
    static final int LINE = 0x16FFFFFF;
    static final int WELL = 0x40000000;

    static TextRenderer tr() { return MinecraftClient.getInstance().textRenderer; }

    static void click() {
        MinecraftClient.getInstance().getSoundManager().play(PositionedSoundInstance.ui(SoundEvents.UI_BUTTON_CLICK, 1.0f));
    }

    // ================================================================== drawing primitives

    static float scale() { return (float) MinecraftClient.getInstance().getWindow().getScaleFactor(); }

    static int alpha(int col, float a) {
        int al = Math.round((col >>> 24) * Math.max(0f, Math.min(1f, a)));
        return (al << 24) | (col & 0xFFFFFF);
    }

    static int mix(int a, int b, float t) {
        t = Math.max(0, Math.min(1, t));
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return (Math.round(aa + (ba - aa) * t) << 24) | (Math.round(ar + (br - ar) * t) << 16)
                | (Math.round(ag + (bg - ag) * t) << 8) | Math.round(ab + (bb - ab) * t);
    }

    // Corner textures: a white disc / one-pixel ring of radius R (physical px), anti-aliased by 4x4 supersampling,
    // drawn 1:1 in physical pixels. Each shape then costs ~8 quads instead of one quad per pixel row, which keeps the
    // GUI vertex buffer small (with per-row quads the renderer started dropping text drawn later in the frame).
    private static final java.util.Map<Integer, net.minecraft.util.Identifier> DISCS = new java.util.HashMap<>(), RINGS = new java.util.HashMap<>();

    private static net.minecraft.util.Identifier corner(int R, boolean ring) {
        var map = ring ? RINGS : DISCS;
        net.minecraft.util.Identifier id = map.get(R);
        if (id != null) return id;
        int n = 2 * R;
        net.minecraft.client.texture.NativeImage img = new net.minecraft.client.texture.NativeImage(n, n, false);
        for (int py = 0; py < n; py++) for (int px = 0; px < n; px++) {
            int hits = 0;
            for (int sy = 0; sy < 4; sy++) for (int sx = 0; sx < 4; sx++) {
                float dx = px + (sx + 0.5f) / 4f - R, dy = py + (sy + 0.5f) / 4f - R;
                float d = (float) Math.sqrt(dx * dx + dy * dy);
                if (d <= R && (!ring || d > R - 1f)) hits++;
            }
            img.setColorArgb(px, py, (Math.round(hits * 255f / 16f) << 24) | 0xFFFFFF);
        }
        id = net.minecraft.util.Identifier.of("spdlss", (ring ? "ui/ring_" : "ui/disc_") + R);
        String name = id.toString();
        MinecraftClient.getInstance().getTextureManager().registerTexture(id, new net.minecraft.client.texture.NativeImageBackedTexture(() -> name, img));
        map.put(R, id);
        return id;
    }

    private static void quadrant(DrawContext c, net.minecraft.util.Identifier tex, int R, int x, int y, int qx, int qy, int color) {
        c.drawTexture(net.minecraft.client.gl.RenderPipelines.GUI_TEXTURED, tex, x, y, qx * R, qy * R, R, R, R, R, 2 * R, 2 * R, color);
    }

    /** Filled rounded rectangle with a vertical gradient (GUI units). */
    static void rr(DrawContext c, float x, float y, float w, float h, float r, int top, int bottom) {
        float s = scale();
        int X = Math.round(x * s), Y = Math.round(y * s), W = Math.round((x + w) * s) - X, H = Math.round((y + h) * s) - Y;
        if (W <= 0 || H <= 0) return;
        int R = Math.max(0, Math.min(Math.round(r * s), Math.min(W, H) / 2));
        var m = c.getMatrices();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        if (R == 0) {
            c.fillGradient(X, Y, X + W, Y + H, top, bottom);
        } else {
            int cTop = mix(top, bottom, R * 0.5f / H), cBot = mix(top, bottom, 1f - R * 0.5f / H);
            int a = mix(top, bottom, (float) R / H), b = mix(top, bottom, (float) (H - R) / H);
            net.minecraft.util.Identifier d = corner(R, false);
            quadrant(c, d, R, X, Y, 0, 0, cTop);
            quadrant(c, d, R, X + W - R, Y, 1, 0, cTop);
            quadrant(c, d, R, X, Y + H - R, 0, 1, cBot);
            quadrant(c, d, R, X + W - R, Y + H - R, 1, 1, cBot);
            if (W > 2 * R) {
                c.fillGradient(X + R, Y, X + W - R, Y + R, top, a);
                c.fillGradient(X + R, Y + H - R, X + W - R, Y + H, b, bottom);
            }
            if (H > 2 * R) c.fillGradient(X, Y + R, X + W, Y + H - R, a, b);
        }
        m.popMatrix();
    }

    /** One-physical-pixel rounded outline with a vertical gradient (the glass rim). */
    static void ring(DrawContext c, float x, float y, float w, float h, float r, int top, int bottom) {
        float s = scale();
        int X = Math.round(x * s), Y = Math.round(y * s), W = Math.round((x + w) * s) - X, H = Math.round((y + h) * s) - Y;
        if (W <= 2 || H <= 2) return;
        int R = Math.max(0, Math.min(Math.round(r * s), Math.min(W, H) / 2));
        var m = c.getMatrices();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        int cTop = mix(top, bottom, R * 0.5f / H), cBot = mix(top, bottom, 1f - R * 0.5f / H);
        int a = mix(top, bottom, (float) R / H), b = mix(top, bottom, (float) (H - R) / H);
        if (R > 0) {
            net.minecraft.util.Identifier d = corner(R, true);
            quadrant(c, d, R, X, Y, 0, 0, cTop);
            quadrant(c, d, R, X + W - R, Y, 1, 0, cTop);
            quadrant(c, d, R, X, Y + H - R, 0, 1, cBot);
            quadrant(c, d, R, X + W - R, Y + H - R, 1, 1, cBot);
        }
        if (W > 2 * R) {
            c.fill(X + R, Y, X + W - R, Y + 1, top);
            c.fill(X + R, Y + H - 1, X + W - R, Y + H, bottom);
        }
        if (H > 2 * R) {
            c.fillGradient(X, Y + R, X + 1, Y + H - R, a, b);
            c.fillGradient(X + W - 1, Y + R, X + W, Y + H - R, a, b);
        }
        m.popMatrix();
    }

    /** Soft halo around a shape (a few widening translucent layers). */
    static void glow(DrawContext c, float x, float y, float w, float h, float r, int color, float spread) {
        int layers = 3;
        for (int i = layers; i >= 1; i--) {
            float g = spread * i / layers;
            rr(c, x - g, y - g, w + 2 * g, h + 2 * g, r + g, alpha(color, 0.35f / layers), alpha(color, 0.35f / layers));
        }
    }

    /** Drop shadow below a panel. */
    static void shadow(DrawContext c, float x, float y, float w, float h, float r) {
        for (int i = 4; i >= 1; i--) {
            float g = i * 1.6f;
            rr(c, x - g, y - g + 2.5f, w + 2 * g, h + 2 * g, r + g, 0x12000000, 0x16000000);
        }
    }

    /** A glass surface: tinted body, top sheen and a rim that is bright on top and fades away downwards. */
    static void glass(DrawContext c, float x, float y, float w, float h, float r, int top, int bottom, float sheen) {
        rr(c, x, y, w, h, r, top, bottom);
        if (sheen > 0f) rr(c, x + 0.5f, y + 0.5f, w - 1f, Math.max(2f, h * 0.48f), Math.max(0f, r - 0.5f),
                alpha(0x22FFFFFF, sheen), 0x00FFFFFF);
        ring(c, x, y, w, h, r, RIM_TOP, RIM_BOT);
    }

    /** Green "lit" glass (selected segment, switch track, primary button). */
    static void litGlass(DrawContext c, float x, float y, float w, float h, float r, float glowAmt) {
        if (glowAmt > 0f) glow(c, x, y, w, h, r, ACCENT, 2.5f * glowAmt);
        rr(c, x, y, w, h, r, ACCENT_HI, ACCENT_LO);
        rr(c, x + 0.5f, y + 0.5f, w - 1f, Math.max(1.5f, h * 0.5f), Math.max(0f, r - 0.5f), 0x55FFFFFF, 0x08FFFFFF);
        ring(c, x, y, w, h, r, 0x80FFFFFF, 0x18FFFFFF);
    }

    /** Horizontal line that fades out at both ends. */
    static void fadeLine(DrawContext c, float x, float y, float w, int color) {
        int n = 24;
        for (int i = 0; i < n; i++) {
            float t = (i + 0.5f) / n;
            float a = (float) Math.sin(Math.PI * t);
            rr(c, x + w * i / n, y, w / n + 0.01f, 0.5f, 0f, alpha(color, a), alpha(color, a));
        }
    }

    /** Old square-ish fill, kept for tiny marks. */
    static void rect(DrawContext c, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return;
        c.fill(x, y, x + w, y + h, color);
    }

    static void text(DrawContext c, String s, int x, int y, int color) { c.drawText(tr(), s, x, y, color, false); }

    static void textRight(DrawContext c, String s, int right, int y, int color) { c.drawText(tr(), s, right - tr().getWidth(s), y, color, false); }

    static void textCentered(DrawContext c, String s, int cx, int y, int color) { c.drawText(tr(), s, cx - tr().getWidth(s) / 2, y, color, false); }

    /** Text drawn at a fractional scale (for captions). */
    static void small(DrawContext c, String s, float x, float y, int color, float scale) {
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

    /** Glass capsule switch with a lit-green track when on. */
    public static final class Toggle extends W {
        final BooleanSupplier get; final Consumer<Boolean> set;
        float knob = -1;
        Toggle(BooleanSupplier get, Consumer<Boolean> set) { this.get = get; this.set = set; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            boolean on = get.getAsBoolean(), act = active.getAsBoolean();
            if (knob < 0) knob = on ? 1 : 0;
            knob = approach(knob, on ? 1 : 0, dt, 16f);
            float sw = 24, sh = 12.5f, sx = x + w - sw, sy = y + (h - sh) / 2f;
            float lit = act ? knob : knob * 0.35f;
            rr(c, sx, sy, sw, sh, sh / 2, mix(GLASS_TOP, GLASS_HOVER, hoverAnim), GLASS_BOT);
            if (lit > 0.01f) {
                if (act) glow(c, sx, sy, sw, sh, sh / 2, alpha(ACCENT, lit), 2.2f * lit);
                rr(c, sx, sy, sw, sh, sh / 2, alpha(ACCENT_HI, lit), alpha(ACCENT_LO, lit));
                rr(c, sx + 0.5f, sy + 0.5f, sw - 1, sh * 0.5f, sh / 2 - 0.5f, alpha(0x50FFFFFF, lit), 0x00FFFFFF);
            }
            ring(c, sx, sy, sw, sh, sh / 2, mix(RIM_TOP, 0x80FFFFFF, lit), RIM_BOT);
            float d = sh - 3f, kx = sx + 1.5f + knob * (sw - d - 3f), ky = sy + 1.5f;
            rr(c, kx, ky + 0.7f, d, d, d / 2, 0x50000000, 0x50000000);
            rr(c, kx, ky, d, d, d / 2, act ? 0xFFFFFFFF : 0xFFA8B0AA, act ? 0xFFD3DAD4 : 0xFF7F8781);
        }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            set.accept(!get.getAsBoolean());
            click();
            return true;
        }
    }

    /** Glass capsule with a sliding lit pill. */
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
            float r = h / 2f;
            glass(c, x, y, w, h, r, GLASS_TOP, GLASS_BOT, 0.6f);
            int sel = indexOf(o, get.get());
            if (pos < 0 || pos > o.length - 1) pos = sel;
            pos = approach(pos, sel, dt, 20f);
            float segW = (float) w / o.length;
            int hi = hoveredIndex(mx, my);
            if (hi >= 0 && hi != sel && act && enabled.test(o[hi])) rr(c, x + hi * segW + 1, y + 1, segW - 2, h - 2, r - 1, GLASS_HOVER, GLASS_HOVER);
            if (act) litGlass(c, x + pos * segW + 1, y + 1, segW - 2, h - 2, r - 1, 0.8f);
            else glass(c, x + pos * segW + 1, y + 1, segW - 2, h - 2, r - 1, 0x30FFFFFF, 0x18FFFFFF, 0.5f);
            for (int i = 0; i < o.length; i++) {
                String s = ellipsize(label.apply(o[i]), Math.round(segW) - 6);
                int col = i == sel ? (act ? ON_ACCENT : TEXT) : enabled.test(o[i]) && act ? TEXT : FAINT;
                int cx = Math.round(x + i * segW + segW / 2f);
                textCentered(c, s, cx, y + (h - 8) / 2 + 1, col);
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

    /** ‹ value › cycler in a glass capsule. */
    public static final class Selector<T> extends W {
        final T[] options; final Function<T, String> label; final Supplier<T> get; final Consumer<T> set;
        Selector(T[] options, Function<T, String> label, Supplier<T> get, Consumer<T> set) {
            this.options = options; this.label = label; this.get = get; this.set = set;
        }
        int idx() { T v = get.get(); for (int i = 0; i < options.length; i++) if (options[i] == v) return i; return 0; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            boolean act = active.getAsBoolean();
            float r = h / 2f;
            glass(c, x, y, w, h, r, mix(GLASS_TOP, 0x2CFFFFFF, hoverAnim), GLASS_BOT, 0.6f);
            boolean leftHover = over(mx, my) && mx < x + w / 2, rightHover = over(mx, my) && mx >= x + w / 2;
            int ty = y + (h - 8) / 2 + 1;
            text(c, "‹", x + 6, ty, act && leftHover ? ACCENT_HI : DIM);
            textRight(c, "›", x + w - 6, ty, act && rightHover ? ACCENT_HI : DIM);
            textCentered(c, ellipsize(label.apply(get.get()), w - 28), x + w / 2, ty, act ? TEXT : FAINT);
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

    /** Slider: recessed track, lit fill, glass knob and a value capsule. */
    public static final class Slider extends W {
        final double min, max, step; final DoubleSupplier get; final DoubleConsumer set; final DoubleFunction<String> fmt;
        boolean dragging;
        Runnable onRelease = () -> {};
        Slider(double min, double max, double step, DoubleSupplier get, DoubleConsumer set, DoubleFunction<String> fmt) {
            this.min = min; this.max = max; this.step = step; this.get = get; this.set = set; this.fmt = fmt;
        }
        Slider onRelease(Runnable r) { onRelease = r; return this; }
        int valueW() { return 32; }
        @Override void render(DrawContext c, int mx, int my, float dt) {
            boolean act = active.getAsBoolean();
            float tw = w - valueW() - 8;
            float th = 4f, ty = y + h / 2f - th / 2f;
            double t = (get.getAsDouble() - min) / (max - min);
            t = Math.max(0, Math.min(1, t));
            float kd = 10f;
            float kx = x + (float) t * (tw - kd);
            rr(c, x, ty, tw, th, th / 2, WELL, 0x30000000);
            ring(c, x, ty, tw, th, th / 2, 0x10FFFFFF, 0x22FFFFFF);
            float fw = Math.max(th, kx + kd / 2 - x);
            if (act) {
                glow(c, x, ty, fw, th, th / 2, ACCENT, 1.6f);
                rr(c, x, ty, fw, th, th / 2, ACCENT_HI, ACCENT_LO);
            } else rr(c, x, ty, fw, th, th / 2, 0x40FFFFFF, 0x30FFFFFF);
            float ky = y + h / 2f - kd / 2f;
            float grow = (dragging ? 1f : hoverAnim) * 1f;
            rr(c, kx - grow / 2, ky + 0.8f - grow / 2, kd + grow, kd + grow, (kd + grow) / 2, 0x55000000, 0x55000000);
            rr(c, kx - grow / 2, ky - grow / 2, kd + grow, kd + grow, (kd + grow) / 2, act ? 0xFFFFFFFF : 0xFF9AA19C, act ? 0xFFD0D8D2 : 0xFF6F7771);
            if (act) rr(c, kx + kd / 2 - 1.5f, ky + kd / 2 - 1.5f, 3f, 3f, 1.5f, ACCENT, ACCENT_LO);
            String v = fmt.apply(get.getAsDouble());
            float vx = x + w - valueW();
            glass(c, vx, y + 1, valueW(), h - 2, (h - 2) / 2f, CARD_TOP, CARD_BOT, 0.4f);
            textCentered(c, v, Math.round(vx + valueW() / 2f), y + (h - 8) / 2 + 1, act ? TEXT : FAINT);
        }
        void setFrom(double mx) {
            int tw = w - valueW() - 8;
            double t = Math.max(0, Math.min(1, (mx - x - 5) / (tw - 10)));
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
            float r = h / 2f;
            if (primary) litGlass(c, x, y, w, h, r, 0.6f + 0.6f * hoverAnim);
            else glass(c, x, y, w, h, r, mix(GLASS_TOP, 0x30FFFFFF, hoverAnim), GLASS_BOT, 0.7f);
            textCentered(c, label.get(), x + w / 2, y + (h - 8) / 2 + 1, primary ? ON_ACCENT : TEXT);
        }
        @Override boolean mouseDown(double mx, double my) { click(); action.run(); return true; }
    }
}
