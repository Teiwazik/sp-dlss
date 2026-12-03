import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * SPBench image analyzer. Usage: java Analyze.java <results-dir>
 * Reference = frames of the first "OFF" mode (index 00). Noise floor = the second OFF run vs the first.
 * Per capture: PSNR (luma), SSIM (8x8 windows, luma), sharpness ratio (mean |gradient| vs reference),
 * and for static A/B pairs: temporal flicker (mean abs luma diff between the two still frames).
 * Writes image_metrics.json next to results.json.
 */
public class Analyze {
    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]);
        Path frames = dir.resolve("frames");
        Pattern p = Pattern.compile("(\\d\\d)_(.+)_(static[AB]|pan\\d{3})\\.png");
        Map<Integer, String> modeName = new TreeMap<>();
        Map<Integer, Map<String, File>> byMode = new TreeMap<>();
        for (File f : Objects.requireNonNull(frames.toFile().listFiles())) {
            Matcher m = p.matcher(f.getName());
            if (!m.matches()) continue;
            int idx = Integer.parseInt(m.group(1));
            modeName.put(idx, m.group(2));
            byMode.computeIfAbsent(idx, k -> new TreeMap<>()).put(m.group(3), f);
        }
        int ref = a.length > 1 ? Integer.parseInt(a[1]) : modeName.entrySet().stream().filter(e -> e.getValue().equals("OFF")).map(Map.Entry::getKey)
                .findFirst().orElseThrow(() -> new IllegalStateException("no OFF reference"));
        Map<String, float[]> refLuma = new HashMap<>();
        int W = 0, H = 0;
        for (var e : byMode.get(ref).entrySet()) {
            BufferedImage im = ImageIO.read(e.getValue());
            W = im.getWidth(); H = im.getHeight();
            refLuma.put(e.getKey(), luma(im, W, H));
        }
        StringBuilder js = new StringBuilder("{\n  \"reference\": \"" + ref + "_" + modeName.get(ref) + "\",\n  \"size\": \"" + W + "x" + H + "\",\n  \"modes\": [\n");
        boolean firstMode = true;
        for (var me : byMode.entrySet()) {
            int idx = me.getKey();
            Map<String, float[]> lum = new TreeMap<>();
            for (var e : me.getValue().entrySet()) {
                BufferedImage im = ImageIO.read(e.getValue());
                if (im.getWidth() != W || im.getHeight() != H) im = scale(im, W, H);
                lum.put(e.getKey(), luma(im, W, H));
            }
            if (!firstMode) js.append(",\n");
            firstMode = false;
            js.append("    {\"index\": ").append(idx).append(", \"mode\": \"").append(modeName.get(idx)).append("\", \"captures\": {");
            double sPsnr = 0, sSsim = 0, sSharp = 0, pPsnr = 0, pSsim = 0, pSharp = 0;
            int ns = 0, np = 0;
            boolean first = true;
            for (var e : lum.entrySet()) {
                float[] r = refLuma.get(e.getKey());
                if (r == null) continue;
                double psnr = psnr(e.getValue(), r), ssim = ssim(e.getValue(), r, W, H);
                double sharp = gradMean(e.getValue(), W, H) / Math.max(1e-9, gradMean(r, W, H));
                if (!first) js.append(", ");
                first = false;
                js.append(String.format(Locale.ROOT, "\"%s\": {\"psnr\": %.2f, \"ssim\": %.4f, \"sharpness\": %.3f}", e.getKey(), psnr, ssim, sharp));
                if (e.getKey().startsWith("static")) { sPsnr += psnr; sSsim += ssim; sSharp += sharp; ns++; }
                else { pPsnr += psnr; pSsim += ssim; pSharp += sharp; np++; }
            }
            js.append("}");
            if (ns > 0) js.append(String.format(Locale.ROOT, ", \"staticPsnr\": %.2f, \"staticSsim\": %.4f, \"staticSharpness\": %.3f", sPsnr / ns, sSsim / ns, sSharp / ns));
            if (np > 0) js.append(String.format(Locale.ROOT, ", \"motionPsnr\": %.2f, \"motionSsim\": %.4f, \"motionSharpness\": %.3f", pPsnr / np, pSsim / np, pSharp / np));
            if (lum.containsKey("staticA") && lum.containsKey("staticB"))
                js.append(String.format(Locale.ROOT, ", \"flicker\": %.3f", mad(lum.get("staticA"), lum.get("staticB"))));
            js.append("}");
            System.out.printf(Locale.ROOT, "%02d %-24s static PSNR %.2f SSIM %.4f sharp %.3f | motion PSNR %.2f SSIM %.4f sharp %.3f | flicker %.3f%n",
                    idx, modeName.get(idx), ns > 0 ? sPsnr / ns : 0, ns > 0 ? sSsim / ns : 0, ns > 0 ? sSharp / ns : 0,
                    np > 0 ? pPsnr / np : 0, np > 0 ? pSsim / np : 0, np > 0 ? pSharp / np : 0,
                    lum.containsKey("staticA") && lum.containsKey("staticB") ? mad(lum.get("staticA"), lum.get("staticB")) : -1.0);
        }
        js.append("\n  ]\n}\n");
        Files.writeString(dir.resolve("image_metrics.json"), js.toString());
    }

    static BufferedImage scale(BufferedImage im, int w, int h) {
        BufferedImage o = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = o.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(im, 0, 0, w, h, null);
        g.dispose();
        return o;
    }

    static float[] luma(BufferedImage im, int w, int h) {
        int[] px = im.getRGB(0, 0, w, h, null, 0, w);
        float[] l = new float[w * h];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            l[i] = 0.2126f * ((c >> 16) & 255) + 0.7152f * ((c >> 8) & 255) + 0.0722f * (c & 255);
        }
        return l;
    }

    static double psnr(float[] a, float[] b) {
        double mse = 0;
        for (int i = 0; i < a.length; i++) { double d = a[i] - b[i]; mse += d * d; }
        mse /= a.length;
        return mse == 0 ? 99 : 10 * Math.log10(255.0 * 255.0 / mse);
    }

    static double mad(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += Math.abs(a[i] - b[i]);
        return s / a.length;
    }

    static double ssim(float[] a, float[] b, int w, int h) {
        final double c1 = Math.pow(0.01 * 255, 2), c2 = Math.pow(0.03 * 255, 2);
        double tot = 0; int n = 0;
        for (int y = 0; y + 8 <= h; y += 4)
            for (int x = 0; x + 8 <= w; x += 4) {
                double ma = 0, mb = 0;
                for (int j = 0; j < 8; j++) for (int i = 0; i < 8; i++) { int k = (y + j) * w + x + i; ma += a[k]; mb += b[k]; }
                ma /= 64; mb /= 64;
                double va = 0, vb = 0, cov = 0;
                for (int j = 0; j < 8; j++) for (int i = 0; i < 8; i++) {
                    int k = (y + j) * w + x + i; double da = a[k] - ma, db = b[k] - mb;
                    va += da * da; vb += db * db; cov += da * db;
                }
                va /= 63; vb /= 63; cov /= 63;
                tot += ((2 * ma * mb + c1) * (2 * cov + c2)) / ((ma * ma + mb * mb + c1) * (va + vb + c2));
                n++;
            }
        return tot / n;
    }

    static double gradMean(float[] l, int w, int h) {
        double s = 0;
        for (int y = 1; y < h - 1; y++) for (int x = 1; x < w - 1; x++) {
            int k = y * w + x;
            s += Math.abs(l[k + 1] - l[k - 1]) + Math.abs(l[k + w] - l[k - w]);
        }
        return s / ((double) (w - 2) * (h - 2));
    }
}
