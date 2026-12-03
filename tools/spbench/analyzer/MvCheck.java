import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;

/**
 * Motion-vector validation for SP-DLSS input dumps. Usage: java MvCheck.java <dump-dir>
 * For consecutive dumps (prev, cur): warp prev color with cur's motion vectors (prevUV = uv + mv) and compare with cur.
 * Reports mean abs luma error for: no compensation, MV compensation, and MV compensation with the vector negated
 * (a sign sanity check), plus vector statistics. Writes mv_vis.png (direction = hue, magnitude = brightness) and
 * err_*.png heat maps.
 */
public class MvCheck {
    record Dump(int w, int h, float[] lum, int[] rgb, float[] mv, float[] depth) {}

    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]);
        List<Path> colors = new ArrayList<>();
        try (var s = Files.list(dir)) { s.filter(p -> p.toString().endsWith(".color.rgba8")).sorted().forEach(colors::add); }
        List<Dump> dumps = new ArrayList<>();
        for (Path c : colors) dumps.add(load(c));
        StringBuilder js = new StringBuilder("{\"pairs\": [");
        for (int i = 1; i < dumps.size(); i++) {
            Dump p = dumps.get(i - 1), c = dumps.get(i);
            int w = c.w, h = c.h;
            double eNone = 0, eMv = 0, eNeg = 0; long n = 0;
            float[] errNone = new float[w * h], errMv = new float[w * h];
            double magSum = 0; float magMax = 0; long moving = 0;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int k = y * w + x;
                float mx = c.mv[2 * k] * w, my = c.mv[2 * k + 1] * h; // pixels
                float px = x + mx, py = y + my, nx = x - mx, ny = y - my;
                if (px < 1 || py < 1 || px > w - 2 || py > h - 2 || nx < 1 || ny < 1 || nx > w - 2 || ny > h - 2) continue;
                float cur = c.lum[k];
                float none = Math.abs(cur - p.lum[k]);
                float mv = Math.abs(cur - bilinear(p.lum, w, px, py));
                float neg = Math.abs(cur - bilinear(p.lum, w, nx, ny));
                eNone += none; eMv += mv; eNeg += neg; n++;
                errNone[k] = none; errMv[k] = mv;
                float mag = (float) Math.hypot(mx, my);
                magSum += mag; magMax = Math.max(magMax, mag);
                if (mag > 0.25f) moving++;
            }
            String line = String.format(Locale.ROOT,
                    "pair %d->%d %dx%d: mean|err| none %.3f  mv %.3f  negated-mv %.3f  | improvement %.1f%% | mean |mv| %.2f px, max %.2f px, moving %.1f%%",
                    i - 1, i, w, h, eNone / n, eMv / n, eNeg / n, 100 * (1 - eMv / eNone), magSum / n, magMax, 100.0 * moving / n);
            System.out.println(line);
            if (i > 1) js.append(",");
            js.append(String.format(Locale.ROOT,
                    "{\"pair\": \"%d-%d\", \"errNone\": %.4f, \"errMv\": %.4f, \"errNegMv\": %.4f, \"improvementPct\": %.2f, \"meanMvPx\": %.3f, \"maxMvPx\": %.3f}",
                    i - 1, i, eNone / n, eMv / n, eNeg / n, 100 * (1 - eMv / eNone), magSum / n, magMax));
            if (i == dumps.size() - 1) {
                heat(errNone, w, h, dir.resolve("err_none.png"));
                heat(errMv, w, h, dir.resolve("err_mv.png"));
                mvVis(c, dir.resolve("mv_vis.png"));
                colorPng(c, dir.resolve("color.png"));
            }
        }
        js.append("]}\n");
        Files.writeString(dir.resolve("mv_check.json"), js.toString());
    }

    static Dump load(Path colorFile) throws Exception {
        String name = colorFile.getFileName().toString();
        String base = name.substring(0, name.length() - ".color.rgba8".length());
        String[] wh = base.substring(base.indexOf('_') + 1).split("x");
        int w = Integer.parseInt(wh[0]), h = Integer.parseInt(wh[1]);
        byte[] c = Files.readAllBytes(colorFile);
        ByteBuffer mvb = ByteBuffer.wrap(Files.readAllBytes(colorFile.resolveSibling(base + ".mv.rg32f"))).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer db = ByteBuffer.wrap(Files.readAllBytes(colorFile.resolveSibling(base + ".depth.r32f"))).order(ByteOrder.LITTLE_ENDIAN);
        float[] lum = new float[w * h], mv = new float[w * h * 2], d = new float[w * h];
        int[] rgb = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            int r = c[4 * i] & 255, g = c[4 * i + 1] & 255, b = c[4 * i + 2] & 255;
            rgb[i] = (r << 16) | (g << 8) | b;
            lum[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            mv[2 * i] = mvb.getFloat(); mv[2 * i + 1] = mvb.getFloat();
            d[i] = db.getFloat();
        }
        return new Dump(w, h, lum, rgb, mv, d);
    }

    static float bilinear(float[] l, int w, float x, float y) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        float fx = x - x0, fy = y - y0;
        float a = l[y0 * w + x0], b = l[y0 * w + x0 + 1], c = l[(y0 + 1) * w + x0], d = l[(y0 + 1) * w + x0 + 1];
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy;
    }

    // GL rows are bottom-up: flip when writing images
    static void heat(float[] e, int w, int h, Path out) throws Exception {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int v = Math.min(255, (int) (e[y * w + x] * 4));
            im.setRGB(x, h - 1 - y, (v << 16) | ((v / 3) << 8));
        }
        ImageIO.write(im, "png", out.toFile());
    }

    static void mvVis(Dump c, Path out) throws Exception {
        BufferedImage im = new BufferedImage(c.w, c.h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < c.h; y++) for (int x = 0; x < c.w; x++) {
            int k = y * c.w + x;
            float mx = c.mv[2 * k] * c.w, my = c.mv[2 * k + 1] * c.h;
            float hue = (float) ((Math.atan2(my, mx) / (2 * Math.PI)) + 1) % 1f;
            float mag = (float) Math.min(1, Math.hypot(mx, my) / 12.0);
            im.setRGB(x, c.h - 1 - y, java.awt.Color.HSBtoRGB(hue, 0.85f, 0.15f + 0.85f * mag));
        }
        ImageIO.write(im, "png", out.toFile());
    }

    static void colorPng(Dump c, Path out) throws Exception {
        BufferedImage im = new BufferedImage(c.w, c.h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < c.h; y++) for (int x = 0; x < c.w; x++) im.setRGB(x, c.h - 1 - y, c.rgb[y * c.w + x]);
        ImageIO.write(im, "png", out.toFile());
    }
}
