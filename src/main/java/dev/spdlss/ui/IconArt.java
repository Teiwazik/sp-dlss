package dev.spdlss.ui;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/**
 * The SP-DLSS icon, drawn with Java2D so it is crisp at any size (Mod Menu icon, menu badge):
 * a dark glass tile with a green ring that is made of coarse pixels on the left and is smooth on the right,
 * i.e. "low-res jaggies in, clean image out".
 */
public final class IconArt {
    private IconArt() {}

    public static BufferedImage render(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        float S = size;

        // tile
        RoundRectangle2D tile = new RoundRectangle2D.Float(S * 0.02f, S * 0.02f, S * 0.96f, S * 0.96f, S * 0.44f, S * 0.44f);
        g.setPaint(new GradientPaint(0, 0, new Color(0x1C, 0x26, 0x1E), 0, S, new Color(0x06, 0x09, 0x07)));
        g.fill(tile);
        // green glow in the middle
        g.setClip(tile);
        g.setPaint(new RadialGradientPaint(S * 0.5f, S * 0.52f, S * 0.48f, new float[]{0f, 1f},
                new Color[]{new Color(0x76, 0xB9, 0x00, 70), new Color(0x76, 0xB9, 0x00, 0)}));
        g.fill(tile);

        float cx = S * 0.5f, cy = S * 0.5f, R = S * 0.27f, th = S * 0.105f;

        // left half: coarse pixels on the ring
        float cell = S * 0.075f;
        int n = (int) Math.ceil(S / cell) + 2;
        for (int iy = -n / 2; iy < n / 2; iy++) for (int ix = -n / 2; ix < n / 2; ix++) {
            float x0 = cx + ix * cell, y0 = cy + iy * cell - cell / 2, mx = x0 + cell / 2, my = y0 + cell / 2;
            if (mx > cx - cell * 0.25f) continue;
            float d = (float) Math.hypot(mx - cx, my - cy);
            if (Math.abs(d - R) > th * 0.62f) continue;
            float t = Math.max(0f, Math.min(1f, (my - (cy - R)) / (2 * R)));
            g.setColor(mixc(new Color(0x9E, 0xE2, 0x1E), new Color(0x3F, 0x6B, 0x00), t));
            float gap = Math.max(1f, S * 0.008f);
            g.fill(new RoundRectangle2D.Float(x0 + gap / 2, y0 + gap / 2, cell - gap, cell - gap, cell * 0.25f, cell * 0.25f));
        }

        // right half: smooth arc with a glow
        Arc2D arc = new Arc2D.Float(cx - R, cy - R, 2 * R, 2 * R, -90, 180, Arc2D.OPEN);
        for (int i = 3; i >= 1; i--) {
            g.setStroke(new BasicStroke(th + S * 0.03f * i, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(new Color(0x76, 0xB9, 0x00, 22));
            g.draw(arc);
        }
        g.setStroke(new BasicStroke(th, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setPaint(new GradientPaint(0, cy - R, new Color(0xB4, 0xF0, 0x3A), 0, cy + R, new Color(0x5E, 0x96, 0x00)));
        g.draw(arc);
        // specular highlight on the arc
        g.setStroke(new BasicStroke(th * 0.28f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(255, 255, 255, 120));
        g.draw(new Arc2D.Float(cx - R - th * 0.18f, cy - R - th * 0.18f, 2 * R + th * 0.36f, 2 * R + th * 0.36f, 20, 55, Arc2D.OPEN));

        // centre dot: the "lens"
        float dr = S * 0.075f;
        g.setPaint(new RadialGradientPaint(cx - dr * 0.3f, cy - dr * 0.3f, dr * 1.4f, new float[]{0f, 1f},
                new Color[]{new Color(0xE8, 0xFF, 0xB0), new Color(0x76, 0xB9, 0x00)}));
        g.fill(new Ellipse2D.Float(cx - dr, cy - dr, 2 * dr, 2 * dr));

        // glass sheen on the upper half of the tile
        g.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 46), 0, S * 0.5f, new Color(255, 255, 255, 0)));
        g.fill(new Ellipse2D.Float(-S * 0.25f, -S * 0.62f, S * 1.5f, S * 1.05f));
        g.setClip(null);

        // rim: bright on top, fading down
        g.setComposite(AlphaComposite.SrcOver);
        g.setStroke(new BasicStroke(Math.max(1f, S * 0.012f)));
        g.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 120), 0, S, new Color(255, 255, 255, 18)));
        g.draw(new RoundRectangle2D.Float(S * 0.02f + 0.5f, S * 0.02f + 0.5f, S * 0.96f - 1f, S * 0.96f - 1f, S * 0.44f, S * 0.44f));
        g.dispose();
        return img;
    }

    private static Color mixc(Color a, Color b, float t) {
        return new Color(Math.round(a.getRed() + (b.getRed() - a.getRed()) * t),
                Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
                Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * t));
    }

    /** Writes the icon PNG (build helper): IconArt <size> <out.png>. */
    public static void main(String[] args) throws Exception {
        javax.imageio.ImageIO.write(render(Integer.parseInt(args[0])), "png", new java.io.File(args[1]));
    }
}
