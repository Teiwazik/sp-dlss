package dev.spdlss.ui;

import dev.spdlss.Config;
import dev.spdlss.GlassFx;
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
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;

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
    // lighter tint when the refracted backdrop (GlassFx) is under the panel
    static final int PANEL_TOP_REFR = 0x34141B16, PANEL_BOT_REFR = 0x66070A08;
    static final int RIM_TOP = 0x50FFFFFF, RIM_BOT = 0x0EFFFFFF;
    static final int GLASS_TOP = 0x1CFFFFFF, GLASS_BOT = 0x0CFFFFFF;
    static final int GLASS_HOVER = 0x16FFFFFF;
    static final int CARD_TOP = 0x10FFFFFF, CARD_BOT = 0x05FFFFFF;
    static final int LINE = 0x16FFFFFF;
    static final int WELL = 0x40000000;

    static Font tr() { return Minecraft.getInstance().font; }

    static void click() {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0f));
    }

    // ================================================================== drawing primitives

    static float scale() { return (float) Minecraft.getInstance().getWindow().getGuiScale(); }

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
    private static final java.util.Map<Integer, net.minecraft.resources.Identifier> DISCS = new java.util.HashMap<>(), RINGS = new java.util.HashMap<>();

    private static net.minecraft.resources.Identifier corner(int R, boolean ring) {
        var map = ring ? RINGS : DISCS;
        net.minecraft.resources.Identifier id = map.get(R);
        if (id != null) return id;
        int n = 2 * R;
        com.mojang.blaze3d.platform.NativeImage img = new com.mojang.blaze3d.platform.NativeImage(n, n, false);
        for (int py = 0; py < n; py++) for (int px = 0; px < n; px++) {
            int hits = 0;
            for (int sy = 0; sy < 4; sy++) for (int sx = 0; sx < 4; sx++) {
                float dx = px + (sx + 0.5f) / 4f - R, dy = py + (sy + 0.5f) / 4f - R;
                float d = (float) Math.sqrt(dx * dx + dy * dy);
                if (d <= R && (!ring || d > R - 1f)) hits++;
            }
            img.setPixel(px, py, (Math.round(hits * 255f / 16f) << 24) | 0xFFFFFF);
        }
        id = net.minecraft.resources.Identifier.fromNamespaceAndPath("spdlss", (ring ? "ui/ring_" : "ui/disc_") + R);
        String name = id.toString();
        Minecraft.getInstance().getTextureManager().register(id, new net.minecraft.client.renderer.texture.DynamicTexture(() -> name, img));
        map.put(R, id);
        return id;
    }

    private static net.minecraft.resources.Identifier iconTex;
    private static int iconPx;

    private static final java.util.Map<Integer, net.minecraft.resources.Identifier> CHEVRONS = new java.util.HashMap<>();

    /** A ‹ or › chevron (anti-aliased stroke) centred on cx, cy; size in GUI units; tinted with color. */
    static void chevron(GuiGraphicsExtractor c, float cx, float cy, float size, boolean left, int color) {
        float s = scale();
        int P = Math.max(5, Math.round(size * s));
        int key = P * 2 + (left ? 1 : 0);
        net.minecraft.resources.Identifier id = CHEVRONS.get(key);
        if (id == null) {
            java.awt.image.BufferedImage b = new java.awt.image.BufferedImage(P, P, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = b.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE);
            g.setColor(java.awt.Color.WHITE);
            g.setStroke(new java.awt.BasicStroke(Math.max(1.2f, P * 0.16f), java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
            float a = P * 0.34f, t = P * 0.18f, m = P / 2f;
            java.awt.geom.Path2D.Float p = new java.awt.geom.Path2D.Float();
            if (left) { p.moveTo(m + a / 2, t); p.lineTo(m - a / 2, m); p.lineTo(m + a / 2, P - t); }
            else { p.moveTo(m - a / 2, t); p.lineTo(m + a / 2, m); p.lineTo(m - a / 2, P - t); }
            g.draw(p);
            g.dispose();
            com.mojang.blaze3d.platform.NativeImage img = new com.mojang.blaze3d.platform.NativeImage(P, P, false);
            for (int py = 0; py < P; py++) for (int px = 0; px < P; px++) img.setPixel(px, py, b.getRGB(px, py));
            id = net.minecraft.resources.Identifier.fromNamespaceAndPath("spdlss", "ui/chevron_" + key);
            String name = id.toString();
            Minecraft.getInstance().getTextureManager().register(id, new net.minecraft.client.renderer.texture.DynamicTexture(() -> name, img));
            CHEVRONS.put(key, id);
        }
        int X = Math.round(cx * s - P / 2f), Y = Math.round(cy * s - P / 2f);
        var m = c.pose();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        c.blit(net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED, id, X, Y, 0, 0, P, P, P, P, P, P, ga(color));
        m.popMatrix();
    }

    /** The SP-DLSS icon, rendered by {@link IconArt} at the exact physical size (GUI units in). */
    static void icon(GuiGraphicsExtractor c, float x, float y, float size) {
        float s = scale();
        int X = Math.round(x * s), Y = Math.round(y * s), P = Math.max(8, Math.round(size * s));
        if (iconTex == null || iconPx != P) {
            java.awt.image.BufferedImage b = IconArt.render(P);
            com.mojang.blaze3d.platform.NativeImage img = new com.mojang.blaze3d.platform.NativeImage(P, P, false);
            for (int py = 0; py < P; py++) for (int px = 0; px < P; px++) img.setPixel(px, py, b.getRGB(px, py));
            net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.fromNamespaceAndPath("spdlss", "ui/icon");
            Minecraft.getInstance().getTextureManager().register(id, new net.minecraft.client.renderer.texture.DynamicTexture(() -> "spdlss:ui/icon", img));
            iconTex = id;
            iconPx = P;
        }
        var m = c.pose();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        c.blit(net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED, iconTex, X, Y, 0, 0, P, P, P, P, P, P, ga(0xFFFFFFFF));
        m.popMatrix();
    }

    /** Global opacity multiplier for everything the kit draws (open/close fades). */
    static float opacity = 1f;

    static int ga(int color) { return opacity >= 1f ? color : alpha(color, opacity); }

    /** A textured quad with a vertical colour gradient, in the current (physical-pixel) matrix space. */
    private static void gquad(GuiGraphicsExtractor c, net.minecraft.resources.Identifier tex, float X, float Y, float W, float H,
                              float u1, float v1, float u2, float v2, int top, int bottom) {
        var at = Minecraft.getInstance().getTextureManager().getTexture(tex);
        org.joml.Matrix3x2f pose = new org.joml.Matrix3x2f(c.pose());
        net.minecraft.client.gui.navigation.ScreenRectangle b = new net.minecraft.client.gui.navigation.ScreenRectangle(
                (int) Math.floor(X), (int) Math.floor(Y), (int) Math.ceil(W), (int) Math.ceil(H)).transformMaxBounds(pose);
        ((dev.spdlss.mixin.DrawContextAccessor) c).spdlss$state().addGuiElement(new GradQuad(
                net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED,
                net.minecraft.client.gui.render.TextureSetup.singleTexture(at.getTextureView(), at.getSampler()),
                pose, X, Y, X + W, Y + H, u1, v1, u2, v2, top, bottom, b));
    }

    /** Corner quadrant (qx, qy in 0/1) of a 2R corner texture, with the gradient running through it. */
    private static void corner(GuiGraphicsExtractor c, net.minecraft.resources.Identifier tex, int R, int x, int y, int qx, int qy, int top, int bottom) {
        gquad(c, tex, x, y, R, R, qx * 0.5f, qy * 0.5f, qx * 0.5f + 0.5f, qy * 0.5f + 0.5f, top, bottom);
    }

    /** Filled rounded rectangle with a vertical gradient (GUI units); continuous through the rounded ends. */
    static void rr(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, int top, int bottom) {
        float s = scale();
        int X = Math.round(x * s), Y = Math.round(y * s), W = Math.round((x + w) * s) - X, H = Math.round((y + h) * s) - Y;
        if (W <= 0 || H <= 0) return;
        top = ga(top); bottom = ga(bottom);
        if (((top | bottom) >>> 24) == 0) return;
        int R = Math.max(0, Math.min(Math.round(r * s), Math.min(W, H) / 2));
        var m = c.pose();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        if (R == 0) {
            c.fillGradient(X, Y, X + W, Y + H, top, bottom);
        } else {
            int a = mix(top, bottom, (float) R / H), b = mix(top, bottom, (float) (H - R) / H);
            net.minecraft.resources.Identifier d = corner(R, false);
            corner(c, d, R, X, Y, 0, 0, top, a);
            corner(c, d, R, X + W - R, Y, 1, 0, top, a);
            corner(c, d, R, X, Y + H - R, 0, 1, b, bottom);
            corner(c, d, R, X + W - R, Y + H - R, 1, 1, b, bottom);
            if (W > 2 * R) {
                c.fillGradient(X + R, Y, X + W - R, Y + R, top, a);
                c.fillGradient(X + R, Y + H - R, X + W - R, Y + H, b, bottom);
            }
            if (H > 2 * R) c.fillGradient(X, Y + R, X + W, Y + H - R, a, b);
        }
        m.popMatrix();
    }

    /** One-physical-pixel rounded outline with a vertical gradient (the glass rim). */
    static void ring(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, int top, int bottom) {
        float s = scale();
        int X = Math.round(x * s), Y = Math.round(y * s), W = Math.round((x + w) * s) - X, H = Math.round((y + h) * s) - Y;
        if (W <= 2 || H <= 2) return;
        top = ga(top); bottom = ga(bottom);
        int R = Math.max(0, Math.min(Math.round(r * s), Math.min(W, H) / 2));
        var m = c.pose();
        m.pushMatrix();
        m.scale(1f / s, 1f / s);
        int a = mix(top, bottom, (float) R / H), b = mix(top, bottom, (float) (H - R) / H);
        if (R > 0) {
            net.minecraft.resources.Identifier d = corner(R, true);
            corner(c, d, R, X, Y, 0, 0, top, a);
            corner(c, d, R, X + W - R, Y, 1, 0, top, a);
            corner(c, d, R, X, Y + H - R, 0, 1, b, bottom);
            corner(c, d, R, X + W - R, Y + H - R, 1, 1, b, bottom);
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
    static void glow(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, int color, float spread) {
        int layers = 3;
        for (int i = layers; i >= 1; i--) {
            float g = spread * i / layers;
            rr(c, x - g, y - g, w + 2 * g, h + 2 * g, r + g, alpha(color, 0.35f / layers), alpha(color, 0.35f / layers));
        }
    }

    /** Drop shadow below a panel. */
    static void shadow(GuiGraphicsExtractor c, float x, float y, float w, float h, float r) {
        for (int i = 4; i >= 1; i--) {
            float g = i * 1.6f;
            rr(c, x - g, y - g + 2.5f, w + 2 * g, h + 2 * g, r + g, 0x12000000, 0x16000000);
        }
    }

    // ================================================================== liquid glass (GlassFx lenses)

    /** Whether real refracting glass is drawn under the GUI (otherwise the flat GUI fallback is used). */
    static boolean liquid() { return GlassFx.enabled(); }

    /** Queues a refracting glass element for the rect in the current GUI transform (screen scale animation etc.). */
    static void lens(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, GlassFx.Glass g, boolean hud) {
        var m = c.pose();
        org.joml.Vector2f a = m.transformPosition(new org.joml.Vector2f(x, y));
        org.joml.Vector2f b = m.transformPosition(new org.joml.Vector2f(x + w, y + h));
        float k = Math.abs(m.m00());
        g.rect(Math.min(a.x, b.x), Math.min(a.y, b.y), Math.abs(b.x - a.x), Math.abs(b.y - a.y), r * k);
        g.opacity(g.opacity * opacity);
        if (hud) GlassFx.addHud(g); else GlassFx.add(g);
    }

    static void lens(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, GlassFx.Glass g) { lens(c, x, y, w, h, r, g, false); }

    /** Presets. */
    static GlassFx.Glass panelGlass() {
        return new GlassFx.Glass().level(GlassFx.LEVEL_PANEL).blur(2.4f).refract(12f, 16f).tint(0x0A120C, 0.32f)
                .dim(0.74f, 0.4f).spec(0.55f).shadow(0.45f);
    }
    static GlassFx.Glass hudGlass() {
        return new GlassFx.Glass().level(GlassFx.LEVEL_PANEL).blur(1.6f).refract(7f, 9f).tint(0x0A120C, 0.3f)
                .dim(0.7f, 0.45f).spec(0.5f).shadow(0.3f);
    }
    static GlassFx.Glass cardGlass() {
        return new GlassFx.Glass().level(GlassFx.LEVEL_CARD).refract(3f, 7f).tint(0xFFFFFF, 0.035f).dim(1f, 0f).spec(0.22f);
    }
    static GlassFx.Glass wellGlass() {
        return new GlassFx.Glass().level(GlassFx.LEVEL_CARD).refract(-2.5f, 6f).tint(0x000000, 0.18f).dim(0.82f, 0.2f).spec(0.18f);
    }
    static GlassFx.Glass controlGlass(int tintRgb, float tintAmt) {
        return new GlassFx.Glass().level(GlassFx.LEVEL_CONTROL).refract(4.5f, 7f).tint(tintRgb, tintAmt).dim(0.92f, 0.15f)
                .spec(0.5f).shadow(0.16f);
    }
    /** Liquid droplet: magnifies what is under it, bright rim, green or white body. */
    static GlassFx.Glass dropGlass(int tintRgb, float tintAmt) {
        return new GlassFx.Glass().level(GlassFx.LEVEL_DROP).refract(6f, 8f).zoom(1.12f).tint(tintRgb, tintAmt).dim(1f, 0f)
                .spec(0.95f).shadow(0.3f);
    }

    /** A glass surface: tinted body, top sheen and a rim that is bright on top and fades away downwards. */
    static void glass(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, int top, int bottom, float sheen) {
        if (liquid()) {
            float amt = Math.min(0.55f, ((top >>> 24) + (bottom >>> 24)) / 2f / 255f * 1.6f);
            lens(c, x, y, w, h, r, controlGlass(top & 0xFFFFFF, amt));
            return;
        }
        rr(c, x, y, w, h, r, top, bottom);
        if (sheen > 0f) rr(c, x, y, w, h, r, alpha(0x22FFFFFF, sheen), 0x00FFFFFF);
        ring(c, x, y, w, h, r, RIM_TOP, RIM_BOT);
    }

    /** Green "lit" glass (selected segment, switch track, primary button). */
    static void litGlass(GuiGraphicsExtractor c, float x, float y, float w, float h, float r, float glowAmt) {
        if (liquid()) {
            lens(c, x, y, w, h, r, dropGlass(0x7ED10A, 0.6f));
            if (glowAmt > 0f) glow(c, x, y, w, h, r, alpha(ACCENT, 0.45f), 2.5f * glowAmt);
            return;
        }
        if (glowAmt > 0f) glow(c, x, y, w, h, r, ACCENT, 2.5f * glowAmt);
        rr(c, x, y, w, h, r, ACCENT_HI, ACCENT_LO);
        rr(c, x, y, w, h, r, 0x48FFFFFF, 0x00FFFFFF);
        ring(c, x, y, w, h, r, 0x80FFFFFF, 0x18FFFFFF);
    }

    /** Horizontal line that fades out at both ends. */
    static void fadeLine(GuiGraphicsExtractor c, float x, float y, float w, int color) {
        int n = 24;
        for (int i = 0; i < n; i++) {
            float t = (i + 0.5f) / n;
            float a = (float) Math.sin(Math.PI * t);
            rr(c, x + w * i / n, y, w / n + 0.01f, 0.5f, 0f, alpha(color, a), alpha(color, a));
        }
    }

    /** Old square-ish fill, kept for tiny marks. */
    static void rect(GuiGraphicsExtractor c, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return;
        c.fill(x, y, x + w, y + h, color);
    }

    // ================================================================== text
    // The menu and overlay use Inter (assets/spdlss/font). Minecraft rasterises a TTF font once, at `oversample`
    // pixels per GUI unit, so there is one font definition per GUI scale (1..4): glyphs land 1:1 on screen pixels.
    // Captions use smaller font sizes instead of a scaled matrix, so they stay sharp too.

    private static final java.util.Map<String, Style> STYLES = new java.util.HashMap<>();

    private static Style style(String role) {
        int os = Math.max(1, Math.min(4, Math.round(scale())));
        return STYLES.computeIfAbsent(role + "_" + os,
                k -> Style.EMPTY.withFont(new FontDescription.Resource(Identifier.fromNamespaceAndPath("spdlss", k))));
    }

    private static String role(float scale) { return scale >= 0.72f ? "small" : "tiny"; }

    /** Text in the UI font (for tooltips and anything drawn through vanilla calls). */
    static MutableComponent lit(String s) {
        MutableComponent t = Component.literal(s);
        return Config.uiFont ? t.setStyle(style("ui")) : t;
    }

    private static Component styled(String s, String role) {
        return Config.uiFont ? Component.literal(s).setStyle(style(role)) : Component.literal(s);
    }

    static int width(String s) { return tr().width(styled(s, "ui")); }

    // Inter puts the baseline 7 GUI units below the y a line is drawn at, for every size (like the Minecraft font).
    // Capitals of the regular size span y+0.5 .. y+7, so their middle is 3.75 below y (3.5 with the Minecraft font).
    static float capMid() { return Config.uiFont ? 3.75f : 3.5f; }

    /** Snaps a GUI coordinate to the physical pixel grid: TTF glyphs are rasterised 1:1 and blur when offset. */
    static float snap(float v) { float s = scale(); return Math.round(v * s) / s; }

    private static void draw(GuiGraphicsExtractor c, Component t, float x, float y, int color) {
        if ((ga(color) >>> 24) < 4) return;   // nearly invisible (and alpha below 4 may be drawn opaque)
        var m = c.pose();
        m.pushMatrix();
        m.translate(snap(x), snap(y));
        c.text(tr(), t, 0, 0, ga(color), false);
        m.popMatrix();
    }

    static void text(GuiGraphicsExtractor c, String s, int x, int y, int color) { if ((ga(color) >>> 24) >= 4) c.text(tr(), styled(s, "ui"), x, y, ga(color), false); }

    static void textRight(GuiGraphicsExtractor c, String s, int right, int y, int color) { text(c, s, right - width(s), y, color); }

    static void textCentered(GuiGraphicsExtractor c, String s, int cx, int y, int color) { text(c, s, cx - width(s) / 2, y, color); }

    /** Text whose capitals are centred on midY (for labels inside controls and next to them). */
    static void textMid(GuiGraphicsExtractor c, String s, float x, float midY, int color) { draw(c, styled(s, "ui"), x, midY - capMid(), color); }

    static void textMidCentered(GuiGraphicsExtractor c, String s, float cx, float midY, int color) { textMid(c, s, cx - width(s) / 2f, midY, color); }

    static void textMidRight(GuiGraphicsExtractor c, String s, float right, float midY, int color) { textMid(c, s, right - width(s), midY, color); }

    /**
     * Caption text whose capitals start at y, like the Minecraft font scaled by `scale` did: a smaller font size with
     * the same baseline (y + 7 * scale), or the regular Minecraft font at a fractional scale.
     */
    static void small(GuiGraphicsExtractor c, String s, float x, float y, int color, float scale) {
        if (Config.uiFont) { draw(c, styled(s, role(scale)), x, y + 7f * scale - 7f, color); return; }
        var m = c.pose();
        m.pushMatrix();
        m.translate(x, y);
        m.scale(scale, scale);
        c.text(tr(), s, 0, 0, ga(color), false);
        m.popMatrix();
    }

    /** Caption whose capitals are centred on midY. */
    static void smallMid(GuiGraphicsExtractor c, String s, float x, float midY, int color, float scale) {
        small(c, s, x, midY - capHeight(scale) / 2f, color, scale);
    }

    /** Capital height of a caption drawn with {@link #small}. */
    static float capHeight(float scale) {
        if (!Config.uiFont) return 7f * scale;
        return switch (role(scale)) { case "small" -> 5.5f; default -> 4.75f; };
    }

    static int smallWidth(String s, float scale) {
        return Config.uiFont ? tr().width(styled(s, role(scale))) : Math.round(tr().width(s) * scale);
    }

    /** Large numerals: capitals from y to y + 14, like the Minecraft font at twice the size. */
    static void big(GuiGraphicsExtractor c, String s, float x, float y, int color) {
        if (Config.uiFont) { draw(c, styled(s, "big"), x, y + 7f, color); return; }
        var m = c.pose();
        m.pushMatrix();
        m.translate(x, y);
        m.scale(2f, 2f);
        c.text(tr(), s, 0, 0, ga(color), false);
        m.popMatrix();
    }

    static int bigWidth(String s) { return Config.uiFont ? tr().width(styled(s, "big")) : tr().width(s) * 2; }

    static String ellipsize(String s, int maxW) {
        if (width(s) <= maxW) return s;
        while (s.length() > 1 && width(s + "…") > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    static String ellipsizeSmall(String s, int maxW, float scale) {
        if (smallWidth(s, scale) <= maxW) return s;
        while (s.length() > 1 && smallWidth(s + "…", scale) > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    static float approach(float cur, float target, float dt, float speed) {
        float k = 1f - (float) Math.exp(-speed * dt);
        return cur + (target - cur) * k;
    }

    // ================================================================== motion
    /**
     * Damped spring (the model behind iOS animations): `response` is the period in seconds, `damping` the damping
     * fraction (1 = no overshoot, ~0.7 = a small, lively bounce). Integrated in small fixed steps, so it is stable
     * at any frame rate.
     */
    static final class Spring {
        float x = Float.NaN, v;
        float step(float target, float dt, float response, float damping) {
            if (Float.isNaN(x)) { x = target; v = 0; return x; }
            float w = (float) (2 * Math.PI / response), k = w * w, c = 2f * damping * w;
            int n = Math.max(1, (int) Math.ceil(dt / 0.004f));
            float h = dt / n;
            for (int i = 0; i < n; i++) {
                float a = -k * (x - target) - c * v;
                v += a * h;
                x += v * h;
            }
            if (Math.abs(x - target) < 1e-3f && Math.abs(v) < 1e-2f) { x = target; v = 0; }
            return x;
        }
        void snap(float target) { x = target; v = 0; }
    }

    // ================================================================== widgets
    public abstract static class W {
        int x, y, w, h;
        Supplier<List<Component>> tooltip;
        BooleanSupplier active = () -> true;
        float hoverAnim;
        /** Held down by the mouse (set by the screen) and its springy 0..1 animation. */
        boolean down;
        final Spring press = new Spring();
        float pressAnim;
        /** Whether the last release happened over the control (a release outside cancels a tap). */
        boolean upInside = true;

        W at(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; return this; }
        W tip(String... lines) {
            List<Component> l = new ArrayList<>();
            for (String s : lines) l.add(lit(s));
            tooltip = () -> l;
            return this;
        }
        W tip(Supplier<List<Component>> t) { tooltip = t; return this; }
        W activeWhen(BooleanSupplier b) { active = b; return this; }
        boolean over(double mx, double my) { return mx >= x && my >= y && mx < x + w && my < y + h; }
        void tick(double mx, double my, float dt) {
            hoverAnim = approach(hoverAnim, over(mx, my) && active.getAsBoolean() ? 1f : 0f, dt, 14f);
            pressAnim = Math.max(0f, press.step(down && active.getAsBoolean() ? 1f : 0f, dt, 0.28f, 0.82f));
        }
        abstract void render(GuiGraphicsExtractor c, int mx, int my, float dt);
        boolean mouseDown(double mx, double my) { return false; }
        void mouseDrag(double mx, double my) {}
        void mouseUp() {}
        boolean scroll(double mx, double my, double amount) { return false; }
    }

    /** iOS-style switch: the knob slides on a spring, stretches while pressed and the track lights up as it passes. */
    public static final class Toggle extends W {
        final BooleanSupplier get; final Consumer<Boolean> set;
        final Spring knob = new Spring();
        Toggle(BooleanSupplier get, Consumer<Boolean> set) { this.get = get; this.set = set; }
        @Override void render(GuiGraphicsExtractor c, int mx, int my, float dt) {
            boolean on = get.getAsBoolean(), act = active.getAsBoolean();
            float k = knob.step(on ? 1 : 0, dt, 0.34f, 0.72f);
            float t = Math.max(0f, Math.min(1f, k));
            float sw = 24, sh = 13f, sx = x + w - sw, sy = y + (h - sh) / 2f;
            float lit = act ? t : t * 0.35f;
            if (liquid()) {
                // track: clear glass that fills with green; knob: a white droplet that turns into a clear lens while held
                lens(c, sx, sy, sw, sh, sh / 2, controlGlass(lit > 0.5f ? 0x7ED10A : 0xFFFFFF, 0.06f + 0.04f * hoverAnim + 0.52f * lit)
                        .spec(0.45f + 0.3f * lit));
                float d = sh - 2.5f + 2f * pressAnim, stretch = 5f * pressAnim, kw = d + stretch;
                float travel = sw - 2.5f - (sh - 2.5f) - stretch;
                float kx = sx + 1.25f + k * travel, ky = sy + sh / 2f - d / 2f;
                lens(c, kx, ky, kw, d, d / 2, dropGlass(act ? 0xFFFFFF : 0xB8C0BA, 0.88f - 0.72f * pressAnim)
                        .zoom(1.05f + 0.2f * pressAnim).refract(4f + 3f * pressAnim, 6f).shadow(0.38f));
                return;
            }
            rr(c, sx, sy, sw, sh, sh / 2, mix(GLASS_TOP, GLASS_HOVER, hoverAnim), GLASS_BOT);
            if (lit > 0.01f) {
                if (act) glow(c, sx, sy, sw, sh, sh / 2, alpha(ACCENT, lit), 2.2f * lit);
                rr(c, sx, sy, sw, sh, sh / 2, alpha(ACCENT_HI, lit), alpha(ACCENT_LO, lit));
                rr(c, sx, sy, sw, sh, sh / 2, alpha(0x40FFFFFF, lit), 0x00FFFFFF);
            }
            ring(c, sx, sy, sw, sh, sh / 2, mix(RIM_TOP, 0x80FFFFFF, lit), RIM_BOT);
            // knob: stretches towards the free side while held, overshoots a little when it lands
            float d = sh - 3f, stretch = 4f * pressAnim, kw = d + stretch;
            float travel = sw - 3f - kw;
            float kx = sx + 1.5f + k * travel, ky = sy + 1.5f;
            rr(c, kx, ky + 0.8f, kw, d, d / 2, 0x40000000, 0x40000000);
            rr(c, kx, ky, kw, d, d / 2, act ? 0xFFFFFFFF : 0xFFA8B0AA, act ? 0xFFDCE2DD : 0xFF7F8781);
            ring(c, kx, ky, kw, d, d / 2, 0x00FFFFFF, 0x30000000);
        }
        @Override boolean mouseDown(double mx, double my) { return active.getAsBoolean(); }
        @Override void mouseUp() {
            if (!active.getAsBoolean() || !upInside) return;
            set.accept(!get.getAsBoolean());
            click();
        }
    }

    /** Glass capsule with a lit pill that flows between options (springs, stretches with its speed). */
    public static final class Segmented<T> extends W {
        final Supplier<T[]> options; final Function<T, String> label; final Supplier<T> get; final Consumer<T> set;
        Predicate<T> enabled = t -> true;
        Function<T, List<Component>> optionTip;
        final Spring pos = new Spring();
        int pressedIdx = -1;
        Segmented(Supplier<T[]> options, Function<T, String> label, Supplier<T> get, Consumer<T> set) {
            this.options = options; this.label = label; this.get = get; this.set = set;
        }
        Segmented<T> enabledWhen(Predicate<T> p) { enabled = p; return this; }
        Segmented<T> optionTips(Function<T, List<Component>> f) { optionTip = f; return this; }
        int indexOf(T[] opts, T v) { for (int i = 0; i < opts.length; i++) if (opts[i] == v || (opts[i] != null && opts[i].equals(v))) return i; return 0; }
        int hoveredIndex(double mx, double my) {
            T[] o = options.get();
            if (!over(mx, my) || o.length == 0) return -1;
            return Math.min(o.length - 1, (int) ((mx - x) * o.length / w));
        }
        @Override void render(GuiGraphicsExtractor c, int mx, int my, float dt) {
            T[] o = options.get();
            if (o.length == 0) return;
            boolean act = active.getAsBoolean();
            float r = h / 2f;
            glass(c, x, y, w, h, r, GLASS_TOP, GLASS_BOT, 0.6f);
            int sel = indexOf(o, get.get());
            if (pos.x > o.length - 1) pos.snap(sel);
            float p = pos.step(sel, dt, 0.36f, 0.78f);
            float segW = (float) w / o.length;
            int hi = hoveredIndex(mx, my);
            if (hi >= 0 && hi != sel && act && enabled.test(o[hi]))
                rr(c, x + hi * segW + 1, y + 1, segW - 2, h - 2, r - 1, alpha(GLASS_HOVER, 0.5f + 0.5f * hoverAnim), alpha(GLASS_HOVER, 0.5f + 0.5f * hoverAnim));
            // the pill grows with its speed, like a drop of liquid moving between the slots, and dips when pressed
            float speed = Math.min(1f, Math.abs(pos.v) / 8f);
            float pw = segW - 2 + segW * 0.35f * speed, ph = h - 2 - 1.2f * pressAnim * (pressedIdx == sel ? 1 : 0);
            float pcx = x + p * segW + segW / 2f, pcy = y + h / 2f;
            float px = Math.max(x + 1, Math.min(x + w - 1 - pw, pcx - pw / 2f));
            if (act) litGlass(c, px, pcy - ph / 2f, pw, ph, ph / 2f, 0.8f);
            else glass(c, px, pcy - ph / 2f, pw, ph, ph / 2f, 0x30FFFFFF, 0x18FFFFFF, 0.5f);
            for (int i = 0; i < o.length; i++) {
                String s = ellipsize(label.apply(o[i]), Math.round(segW) - 6);
                // label colour follows the pill: dark while the pill is under it, light otherwise
                float under = Math.max(0f, 1f - Math.abs(p - i) * 1.6f);
                int base = enabled.test(o[i]) && act ? TEXT : FAINT;
                int col = act ? mix(base, ON_ACCENT, under) : base;
                textMidCentered(c, s, x + i * segW + segW / 2f, y + h / 2f, col);
            }
        }
        @Override boolean mouseDown(double mx, double my) {
            if (!active.getAsBoolean()) return false;
            pressedIdx = hoveredIndex(mx, my);
            return pressedIdx >= 0;
        }
        @Override void mouseUp() {
            int i = pressedIdx;
            pressedIdx = -1;
            if (i < 0 || !active.getAsBoolean() || !upInside) return;
            T v = options.get()[i];
            if (!enabled.test(v)) return;
            if (!v.equals(get.get())) { set.accept(v); click(); }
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
        List<Component> hoverTip(double mx, double my) {
            int i = hoveredIndex(mx, my);
            if (i >= 0 && optionTip != null) return optionTip.apply(options.get()[i]);
            return tooltip != null ? tooltip.get() : null;
        }
    }

    /** ‹ value › cycler: the new value slides in from the side that was clicked. */
    public static final class Selector<T> extends W {
        final T[] options; final Function<T, String> label; final Supplier<T> get; final Consumer<T> set;
        final Spring slide = new Spring();
        String prev;
        int dir;
        final Spring nudgeL = new Spring(), nudgeR = new Spring();
        Selector(T[] options, Function<T, String> label, Supplier<T> get, Consumer<T> set) {
            this.options = options; this.label = label; this.get = get; this.set = set;
        }
        int idx() { T v = get.get(); for (int i = 0; i < options.length; i++) if (options[i] == v) return i; return 0; }
        @Override void render(GuiGraphicsExtractor c, int mx, int my, float dt) {
            boolean act = active.getAsBoolean();
            float r = h / 2f;
            glass(c, x, y, w, h, r, mix(GLASS_TOP, 0x2CFFFFFF, hoverAnim), GLASS_BOT, 0.6f);
            boolean leftHover = over(mx, my) && mx < x + w / 2, rightHover = over(mx, my) && mx >= x + w / 2;
            float mid = y + h / 2f;
            float nl = nudgeL.step(0, dt, 0.3f, 0.6f), nr = nudgeR.step(0, dt, 0.3f, 0.6f);
            chevron(c, x + 9 - nl, mid, 7, true, act && leftHover ? ACCENT_HI : act ? DIM : FAINT);
            chevron(c, x + w - 9 + nr, mid, 7, false, act && rightHover ? ACCENT_HI : act ? DIM : FAINT);
            float t = slide.step(0, dt, 0.32f, 0.86f);          // 1 -> 0 after a change
            String cur = ellipsize(label.apply(get.get()), w - 32);
            int col = act ? TEXT : FAINT;
            float shift = 10f;
            if (prev != null && t > 0.01f) {
                float old = opacity;
                opacity = old * Math.max(0f, t);
                textMidCentered(c, prev, x + w / 2f - dir * shift * (1f - t), mid, col);
                opacity = old * Math.max(0f, 1f - t);
                textMidCentered(c, cur, x + w / 2f + dir * shift * t, mid, col);
                opacity = old;
            } else textMidCentered(c, cur, x + w / 2f, mid, col);
        }
        void step(int d) {
            prev = ellipsize(label.apply(get.get()), w - 32);
            dir = d;
            slide.snap(1f);
            (d < 0 ? nudgeL : nudgeR).v = 30f;
            set.accept(options[Math.floorMod(idx() + d, options.length)]);
            click();
        }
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

    /** Slider: recessed track, lit fill that glides to new values, a knob that swells when grabbed. */
    public static final class Slider extends W {
        final double min, max, step; final DoubleSupplier get; final DoubleConsumer set; final DoubleFunction<String> fmt;
        boolean dragging;
        Runnable onRelease = () -> {};
        final Spring shown = new Spring();
        Slider(double min, double max, double step, DoubleSupplier get, DoubleConsumer set, DoubleFunction<String> fmt) {
            this.min = min; this.max = max; this.step = step; this.get = get; this.set = set; this.fmt = fmt;
        }
        Slider onRelease(Runnable r) { onRelease = r; return this; }
        int valueW() { return 32; }
        @Override void render(GuiGraphicsExtractor c, int mx, int my, float dt) {
            boolean act = active.getAsBoolean();
            float tw = w - valueW() - 8;
            float th = 4f, ty = y + h / 2f - th / 2f;
            double target = Math.max(0, Math.min(1, (get.getAsDouble() - min) / (max - min)));
            float t = dragging ? (float) target : shown.step((float) target, dt, 0.3f, 0.9f);
            if (dragging) shown.snap(t);
            float kd = 10f;
            float kx = x + t * (tw - kd);
            if (liquid()) {
                float lth = 5f, lty = y + h / 2f - lth / 2f;
                lens(c, x, lty, tw, lth, lth / 2, wellGlass().level(GlassFx.LEVEL_CONTROL).tint(0x000000, 0.3f));
                float fw = Math.max(lth, kx + kd / 2 - x);
                lens(c, x, lty, fw, lth, lth / 2, controlGlass(act ? 0x7ED10A : 0xFFFFFF, act ? 0.62f : 0.2f).shadow(0f).spec(0.6f));
                float grow = 1.5f * hoverAnim + 4f * pressAnim;
                float kcx = kx + kd / 2f, kcy = y + h / 2f, kr = (kd + grow) / 2f, kwid = 2 * kr + 4f;
                lens(c, kcx - kwid / 2f, kcy - kr, kwid, 2 * kr, kr, dropGlass(act ? 0xFFFFFF : 0xB8C0BA, 0.88f - 0.74f * pressAnim)
                        .zoom(1.05f + 0.25f * pressAnim).refract(4f + 3f * pressAnim, 6f).shadow(0.38f));
                String v = fmt.apply(get.getAsDouble());
                float vx = x + w - valueW();
                lens(c, vx, y + 1, valueW(), h - 2, (h - 2) / 2f, controlGlass(0xFFFFFF, 0.05f + 0.06f * pressAnim));
                textMidCentered(c, v, vx + valueW() / 2f, y + h / 2f, act ? TEXT : FAINT);
                return;
            }
            rr(c, x, ty, tw, th, th / 2, WELL, 0x30000000);
            ring(c, x, ty, tw, th, th / 2, 0x10FFFFFF, 0x22FFFFFF);
            float fw = Math.max(th, kx + kd / 2 - x);
            if (act) {
                glow(c, x, ty, fw, th, th / 2, ACCENT, 1.6f);
                rr(c, x, ty, fw, th, th / 2, ACCENT_HI, ACCENT_LO);
            } else rr(c, x, ty, fw, th, th / 2, 0x40FFFFFF, 0x30FFFFFF);
            float grow = 1.2f * hoverAnim + 2.2f * pressAnim;
            float kcx = kx + kd / 2f, kcy = y + h / 2f, kr = (kd + grow) / 2f;
            rr(c, kcx - kr, kcy - kr + 0.8f, 2 * kr, 2 * kr, kr, 0x50000000, 0x50000000);
            rr(c, kcx - kr, kcy - kr, 2 * kr, 2 * kr, kr, act ? 0xFFFFFFFF : 0xFF9AA19C, act ? 0xFFD6DDD8 : 0xFF6F7771);
            if (act) rr(c, kcx - 1.5f, kcy - 1.5f, 3f, 3f, 1.5f, ACCENT, ACCENT_LO);
            String v = fmt.apply(get.getAsDouble());
            float vx = x + w - valueW();
            glass(c, vx, y + 1, valueW(), h - 2, (h - 2) / 2f, mix(CARD_TOP, 0x20FFFFFF, pressAnim), CARD_BOT, 0.4f);
            textMidCentered(c, v, vx + valueW() / 2f, y + h / 2f, act ? TEXT : FAINT);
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

    /** Button that sinks a little while pressed and springs back; the action fires on release. */
    public static final class Button extends W {
        final Supplier<String> label; final Runnable action; final boolean primary;
        Button(Supplier<String> label, Runnable action, boolean primary) { this.label = label; this.action = action; this.primary = primary; }
        @Override void render(GuiGraphicsExtractor c, int mx, int my, float dt) {
            float sc = 1f - 0.05f * pressAnim;
            float bw = w * sc, bh = h * sc, bx = x + (w - bw) / 2f, by = y + (h - bh) / 2f;
            float r = bh / 2f;
            if (primary) litGlass(c, bx, by, bw, bh, r, 0.5f + 0.6f * hoverAnim - 0.3f * pressAnim);
            else glass(c, bx, by, bw, bh, r, mix(mix(GLASS_TOP, 0x30FFFFFF, hoverAnim), 0x14FFFFFF, pressAnim), GLASS_BOT, 0.7f);
            textMidCentered(c, label.get(), x + w / 2f, y + h / 2f, primary ? ON_ACCENT : TEXT);
        }
        boolean armed;
        @Override boolean mouseDown(double mx, double my) { armed = true; return true; }
        @Override void mouseUp() { if (armed && upInside) { click(); action.run(); } armed = false; }
    }
}
