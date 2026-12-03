import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Diagnostic: warp error for MV variants (axis flips, scales). Usage: java MvVariants.java <dump-dir> */
public class MvVariants {
    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]);
        int w = 1715, h = 965;
        float[] p = lum(dir.resolve("dump00_1715x965.color.rgba8"), w, h), c = lum(dir.resolve("dump01_1715x965.color.rgba8"), w, h);
        ByteBuffer mb = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("dump01_1715x965.mv.rg32f"))).order(ByteOrder.LITTLE_ENDIAN);
        float[] mv = new float[w * h * 2];
        for (int i = 0; i < mv.length; i++) mv[i] = mb.getFloat();
        if (a.length > 1) { p = blur(p, w, h, Integer.parseInt(a[1])); c = blur(c, w, h, Integer.parseInt(a[1])); }
        float[][] v = {{1,1},{0,0},{1,-1},{-1,1},{0.9f,0.9f},{1.1f,1.1f},{0.95f,0.95f},{1.05f,1.05f}};
        for (float ox = -0.5f; ox <= 0.51f; ox += 0.5f) for (float oy = -0.5f; oy <= 0.51f; oy += 0.5f) {
            double e = 0; long n = 0;
            for (int y = 20; y < h - 20; y++) for (int x = 20; x < w - 20; x++) {
                int k = y * w + x;
                float px = x + mv[2*k] * w + ox, py = y + mv[2*k+1] * h + oy;
                if (px < 1 || py < 1 || px > w - 2 || py > h - 2) continue;
                e += Math.abs(c[k] - bil(p, w, px, py)); n++;
            }
            System.out.printf(Locale.ROOT, "offset %5.2f %5.2f : %.3f%n", ox, oy, e / n);
        }
        for (float[] s : v) {
            double e = 0; long n = 0;
            for (int y = 20; y < h - 20; y++) for (int x = 20; x < w - 20; x++) {
                int k = y * w + x;
                float px = x + s[0] * mv[2*k] * w, py = y + s[1] * mv[2*k+1] * h;
                if (px < 1 || py < 1 || px > w - 2 || py > h - 2) continue;
                e += Math.abs(c[k] - bil(p, w, px, py)); n++;
            }
            System.out.printf(Locale.ROOT, "sx %5.2f sy %5.2f : %.3f%n", s[0], s[1], e / n);
        }
        // sample vectors along a row
        for (int x = 100; x < w; x += 400) { int k = (h / 2) * w + x; System.out.printf(Locale.ROOT, "mv@(%d,%d) = %.2f, %.2f px%n", x, h/2, mv[2*k]*w, mv[2*k+1]*h); }
        for (int y = 100; y < h; y += 300) { int k = y * w + w/2; System.out.printf(Locale.ROOT, "mv@(%d,%d) = %.2f, %.2f px%n", w/2, y, mv[2*k]*w, mv[2*k+1]*h); }
    }
    static float[] blur(float[] l, int w, int h, int r) {
        float[] t = new float[w*h], o = new float[w*h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0; for (int i = -r; i <= r; i++) { int xx = x + i; if (xx >= 0 && xx < w) { s += l[y*w+xx]; n++; } } t[y*w+x] = s / n; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0; for (int i = -r; i <= r; i++) { int yy = y + i; if (yy >= 0 && yy < h) { s += t[yy*w+x]; n++; } } o[y*w+x] = s / n; }
        return o;
    }
    static float[] lum(Path f, int w, int h) throws Exception {
        byte[] b = Files.readAllBytes(f); float[] l = new float[w*h];
        for (int i = 0; i < w*h; i++) l[i] = 0.2126f*(b[4*i]&255) + 0.7152f*(b[4*i+1]&255) + 0.0722f*(b[4*i+2]&255);
        return l;
    }
    static float bil(float[] l, int w, float x, float y) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y); float fx = x - x0, fy = y - y0;
        return (l[y0*w+x0]*(1-fx) + l[y0*w+x0+1]*fx)*(1-fy) + (l[(y0+1)*w+x0]*(1-fx) + l[(y0+1)*w+x0+1]*fx)*fy;
    }
}
