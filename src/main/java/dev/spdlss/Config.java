package dev.spdlss;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** All user settings. Fields are public static volatile so tools (SPBench) can flip them via reflection. */
public final class Config {
    private Config() {}

    // ------------------------------------------------------------------ enums
    public enum Quality {
        DLAA(1.0f, 5, "DLAA", "DLAA"),
        ULTRA_QUALITY(0.77f, 2, "Ультра-качество", "Ultra Quality"),
        QUALITY(0.667f, 2, "Качество", "Quality"),
        BALANCED(0.58f, 1, "Баланс", "Balanced"),
        PERFORMANCE(0.5f, 0, "Производительность", "Performance"),
        ULTRA_PERFORMANCE(0.333f, 3, "Ультра-производ.", "Ultra Performance"),
        CUSTOM(-1f, -1, "Свой масштаб", "Custom");

        public final float scale;
        public final int ngx;
        private final String ru, en;
        Quality(float scale, int ngx, String ru, String en) { this.scale = scale; this.ngx = ngx; this.ru = ru; this.en = en; }
        public String label() { return L.t(ru, en); }
    }

    /** DLSS network family. Preset numbers follow NVSDK_NGX_DLSS_Hint_Render_Preset (A=1 ... M=13). */
    public enum Model {
        AUTO(new int[0], 0, "Авто", "Auto", "DLSS сам выбирает сеть для режима", "DLSS picks the network for the mode"),
        CNN(new int[]{5, 6}, 5, "CNN", "CNN", "DLSS 3 · сверточная сеть · самая быстрая", "DLSS 3 · convolutional · fastest"),
        TRANSFORMER(new int[]{10, 11}, 11, "TF", "TF", "DLSS 4 · Transformer · четче в движении", "DLSS 4 · Transformer · sharper in motion"),
        TRANSFORMER2(new int[]{12, 13}, 13, "TF 2", "TF 2", "DLSS 4.5 · Transformer 2 · лучшее качество, тяжелее", "DLSS 4.5 · Transformer 2 · best quality, heaviest");

        public final int[] presets;
        public final int defaultPreset;
        private final String ru, en, dru, den;
        Model(int[] presets, int def, String ru, String en, String dru, String den) {
            this.presets = presets; this.defaultPreset = def; this.ru = ru; this.en = en; this.dru = dru; this.den = den;
        }
        public String label() { return L.t(ru, en); }
        public String description() { return L.t(dru, den); }
        public String fullName() {
            return switch (this) {
                case AUTO -> L.t("Авто", "Auto");
                case CNN -> "CNN (DLSS 3)";
                case TRANSFORMER -> "Transformer (DLSS 4)";
                case TRANSFORMER2 -> "Transformer 2 (DLSS 4.5)";
            };
        }
        public boolean has(int preset) { for (int p : presets) if (p == preset) return true; return false; }
    }

    public enum Reflex {
        OFF("Выкл", "Off"), ON("Вкл", "On"), ULTRA("Ультра", "Ultra");
        private final String ru, en;
        Reflex(String ru, String en) { this.ru = ru; this.en = en; }
        public String label() { return L.t(ru, en); }
    }

    public enum Hud {
        OFF("Выкл", "Off"), COMPACT("Мини", "Mini"), FULL("Полный", "Full");
        private final String ru, en;
        Hud(String ru, String en) { this.ru = ru; this.en = en; }
        public String label() { return L.t(ru, en); }
    }

    public enum Corner {
        TOP_LEFT("слева сверху", "top left"), TOP_RIGHT("справа сверху", "top right"),
        BOTTOM_LEFT("слева снизу", "bottom left"), BOTTOM_RIGHT("справа снизу", "bottom right");
        private final String ru, en;
        Corner(String ru, String en) { this.ru = ru; this.en = en; }
        public String label() { return L.t(ru, en); }
    }

    public enum WhenOff {
        NATIVE("Родное", "Native"), FSR("FSR", "FSR");
        private final String ru, en;
        WhenOff(String ru, String en) { this.ru = ru; this.en = en; }
        public String label() { return L.t(ru, en); }
    }

    // ------------------------------------------------------------------ settings
    public static volatile boolean enabled = true;
    public static volatile Quality quality = Quality.QUALITY;
    public static volatile float customScale = 0.667f;
    public static volatile Model model = Model.CNN;
    /** 0 = model default, otherwise a preset of the selected model. */
    public static volatile int preset = 0;
    public static volatile float sharpness = 0.2f;
    public static volatile Reflex reflex = Reflex.ON;
    public static volatile Hud hud = Hud.OFF;
    public static volatile Corner hudCorner = Corner.BOTTOM_RIGHT;
    public static volatile WhenOff whenOff = WhenOff.NATIVE;
    public static volatile boolean jitter = true;
    public static volatile boolean motionVectors = true;
    /** Switch off shader-pack TAA, motion blur, sharpening etc. while DLSS is on. */
    public static volatile boolean shaderTweaks = true;
    /** DLSS Frame Generation (Streamline DLSS-G through a D3D12 presenter). */
    public static volatile boolean frameGen = false;
    /** Generated frames per rendered frame (1 = 2x). */
    public static volatile int fgFrames = 1;
    /** RTX 30: load opendlssg (odg_spdlss.dll) so NVIDIA's DLSS-G runtime runs on Ampere. */
    public static volatile boolean fgUnlock = true;
    /** Frame generation: HUD and first-person hand are not warped (taken from the newest real frame). */
    public static volatile boolean fgStableHud = true;
    /** Particles get their own motion vectors (less ghosting with DLSS and frame generation). */
    public static volatile boolean particleMotion = true;
    /** Liquid-glass refraction behind the SP-DLSS menu and overlay. */
    public static volatile boolean glassRefraction = true;
    /** Menu and overlay language: AUTO follows the game language. */
    public enum Lang { AUTO, RU, EN }
    public static volatile Lang language = Lang.AUTO;
    /** Smooth Inter font in the menu and overlay (false = the Minecraft font). */
    public static volatile boolean uiFont = true;
    /** Motion vectors from depth without translucent blocks: what is behind glass/water moves correctly. */
    public static volatile boolean opaqueDepthMotion = true;
    /** Experimental: motion vectors for reflections on flat water/glass, plus a DLSS history bias where layers mix. */
    public static volatile boolean reflectionMotion = false;
    // DLSS 5 (experimental, needs the user's nvngx_dlssnr.dll in <game>/spdlss/)
    public static volatile boolean nrEnabled = false;
    /** 1 = before DLSS SR (render resolution, cheaper), 2 = after DLSS SR (output resolution, NVIDIA's order). */
    public static volatile int nrStage = 2;
    /** Chained network passes, 1..3. */
    public static volatile int nrPasses = 1;
    /** DLSSNR.Style: 0 default, 1 natural, 2 cinematic. */
    public static volatile int nrStyle = 0;
    /** DLSSNR.Hint.Render.Preset: 0 runtime's choice, 1 quality (large network), 2 fast (small network). */
    public static volatile int nrNetwork = 0;
    public static volatile float nrIntensity = 0.8f, nrTone = 1f, nrStructure = 1f;
    // advanced (file only)
    public static volatile double resetDistance = 8.0;
    public static volatile double handDistance = 0.5;
    public static volatile float jitterSignX = 1f, jitterSignY = 1f;
    /** -1 = from scale ratio, otherwise forced NGX PerfQuality value. */
    public static volatile int forceQuality = -1;
    /** Optional path to a user-supplied nvngx_dlss.dll (must be NVIDIA-signed). */
    public static volatile String dlssDll = "";
    /** Negative texture LOD bias while upscaling, log2(render/output) + mipBiasOffset. */
    public static volatile boolean mipBias = true;
    public static volatile float mipBiasOffset = 0f;

    public static float targetScale() {
        return quality == Quality.CUSTOM ? Math.max(0.33f, Math.min(1f, customScale)) : quality.scale;
    }

    /** NGX preset number that will be requested. */
    public static int effectivePreset() {
        Model m = model;
        if (m == Model.AUTO) return 0;
        int p = preset;
        return m.has(p) ? p : m.defaultPreset;
    }

    public static String presetLetter(int p) {
        return p <= 0 ? L.t("авто", "auto") : String.valueOf((char) ('A' + p - 1));
    }

    // ------------------------------------------------------------------ persistence
    private static Path path() { return FabricLoader.getInstance().getConfigDir().resolve("spdlss.properties"); }

    public static void load() {
        Path p = path();
        Properties pr = new Properties();
        boolean exists = Files.exists(p);
        if (exists) {
            try (Reader r = Files.newBufferedReader(p)) { pr.load(r); } catch (IOException e) { SpDlss.LOG.warn("config read failed", e); }
        }
        enabled = bool(pr, "enabled", enabled);
        quality = en(pr, "quality", Quality.class, quality);
        customScale = flt(pr, "customScale", customScale);
        sharpness = flt(pr, "sharpness", sharpness);
        reflex = en(pr, "reflex", Reflex.class, reflex);
        hud = en(pr, "hud", Hud.class, hud);
        hudCorner = en(pr, "hudCorner", Corner.class, hudCorner);
        whenOff = en(pr, "whenOff", WhenOff.class, whenOff);
        jitter = bool(pr, "jitter", jitter);
        motionVectors = bool(pr, "motionVectors", motionVectors);
        shaderTweaks = bool(pr, "shaderTweaks", shaderTweaks);
        frameGen = bool(pr, "frameGen", frameGen);
        fgFrames = Math.max(1, Math.min(5, (int) dbl(pr, "fgFrames", fgFrames)));
        fgUnlock = bool(pr, "fgUnlock", fgUnlock);
        fgStableHud = bool(pr, "fgStableHud", fgStableHud);
        particleMotion = bool(pr, "particleMotion", particleMotion);
        glassRefraction = bool(pr, "glassRefraction", glassRefraction);
        language = en(pr, "language", Lang.class, language);
        uiFont = bool(pr, "uiFont", uiFont);
        opaqueDepthMotion = bool(pr, "opaqueDepthMotion", opaqueDepthMotion);
        reflectionMotion = bool(pr, "reflectionMotion", reflectionMotion);
        nrEnabled = bool(pr, "nrEnabled", nrEnabled);
        nrStage = (int) dbl(pr, "nrStage", nrStage) == 1 ? 1 : 2;
        nrPasses = Math.max(1, Math.min(3, (int) dbl(pr, "nrPasses", nrPasses)));
        nrStyle = Math.max(0, Math.min(2, (int) dbl(pr, "nrStyle", nrStyle)));
        nrNetwork = Math.max(0, Math.min(2, (int) dbl(pr, "nrNetwork", nrNetwork)));
        nrIntensity = Math.max(0f, Math.min(1f, flt(pr, "nrIntensity", nrIntensity)));
        nrTone = Math.max(0f, Math.min(2f, flt(pr, "nrTone", nrTone)));
        nrStructure = Math.max(0f, Math.min(2f, flt(pr, "nrStructure", nrStructure)));
        resetDistance = dbl(pr, "resetDistance", resetDistance);
        handDistance = dbl(pr, "handDistance", handDistance);
        jitterSignX = flt(pr, "jitterSignX", jitterSignX);
        jitterSignY = flt(pr, "jitterSignY", jitterSignY);
        forceQuality = (int) dbl(pr, "forceQuality", forceQuality);
        dlssDll = pr.getProperty("dlssDll", dlssDll).trim();
        mipBias = bool(pr, "mipBias", mipBias);
        mipBiasOffset = flt(pr, "mipBiasOffset", mipBiasOffset);
        if (pr.containsKey("model")) {
            model = en(pr, "model", Model.class, model);
            preset = (int) dbl(pr, "preset", preset);
        } else if (pr.containsKey("preset")) {          // migrate v1 (raw NGX preset number)
            int old = (int) dbl(pr, "preset", 5);
            model = old == 0 ? Model.AUTO : old >= 12 ? Model.TRANSFORMER2 : old >= 10 ? Model.TRANSFORMER : Model.CNN;
            preset = model.has(old) ? old : 0;
        }
        if (!pr.containsKey("quality") && exists) quality = Quality.QUALITY;
        save();
    }

    public static void save() {
        Properties pr = new Properties();
        pr.setProperty("enabled", String.valueOf(enabled));
        pr.setProperty("quality", quality.name());
        pr.setProperty("customScale", String.valueOf(customScale));
        pr.setProperty("model", model.name());
        pr.setProperty("preset", String.valueOf(preset));
        pr.setProperty("sharpness", String.valueOf(sharpness));
        pr.setProperty("reflex", reflex.name());
        pr.setProperty("hud", hud.name());
        pr.setProperty("hudCorner", hudCorner.name());
        pr.setProperty("whenOff", whenOff.name());
        pr.setProperty("jitter", String.valueOf(jitter));
        pr.setProperty("motionVectors", String.valueOf(motionVectors));
        pr.setProperty("shaderTweaks", String.valueOf(shaderTweaks));
        pr.setProperty("frameGen", String.valueOf(frameGen));
        pr.setProperty("fgFrames", String.valueOf(fgFrames));
        pr.setProperty("fgUnlock", String.valueOf(fgUnlock));
        pr.setProperty("fgStableHud", String.valueOf(fgStableHud));
        pr.setProperty("particleMotion", String.valueOf(particleMotion));
        pr.setProperty("glassRefraction", String.valueOf(glassRefraction));
        pr.setProperty("language", language.name());
        pr.setProperty("uiFont", String.valueOf(uiFont));
        pr.setProperty("opaqueDepthMotion", String.valueOf(opaqueDepthMotion));
        pr.setProperty("reflectionMotion", String.valueOf(reflectionMotion));
        pr.setProperty("nrEnabled", String.valueOf(nrEnabled));
        pr.setProperty("nrStage", String.valueOf(nrStage));
        pr.setProperty("nrPasses", String.valueOf(nrPasses));
        pr.setProperty("nrStyle", String.valueOf(nrStyle));
        pr.setProperty("nrNetwork", String.valueOf(nrNetwork));
        pr.setProperty("nrIntensity", String.valueOf(nrIntensity));
        pr.setProperty("nrTone", String.valueOf(nrTone));
        pr.setProperty("nrStructure", String.valueOf(nrStructure));
        pr.setProperty("resetDistance", String.valueOf(resetDistance));
        pr.setProperty("handDistance", String.valueOf(handDistance));
        pr.setProperty("jitterSignX", String.valueOf(jitterSignX));
        pr.setProperty("jitterSignY", String.valueOf(jitterSignY));
        pr.setProperty("forceQuality", String.valueOf(forceQuality));
        pr.setProperty("dlssDll", dlssDll);
        pr.setProperty("mipBias", String.valueOf(mipBias));
        pr.setProperty("mipBiasOffset", String.valueOf(mipBiasOffset));
        try (Writer w = Files.newBufferedWriter(path())) {
            pr.store(w, "SP-DLSS 2. Edit in game: F6 (or Mod Menu).\n"
                    + "quality: DLAA ULTRA_QUALITY QUALITY BALANCED PERFORMANCE ULTRA_PERFORMANCE CUSTOM (customScale 0.33..1)\n"
                    + "model: AUTO CNN TRANSFORMER TRANSFORMER2; preset: 0 = model default, 5=E 6=F 10=J 11=K 12=L 13=M\n"
                    + "reflex: OFF ON ULTRA; hud: OFF COMPACT FULL; whenOff: NATIVE FSR\n"
                    + "frameGen: DLSS Frame Generation (needs DLSS on); fgFrames: generated frames per frame (1 = 2x); fgUnlock: opendlssg on RTX 30; fgStableHud: HUD and hand are not warped by frame generation; particleMotion: motion vectors for particles; opaqueDepthMotion: motion from depth without glass/water\n"
                    + "mipBias: sharper distant textures while upscaling (LOD bias log2(render/output) + mipBiasOffset)\n"
                    + "language: AUTO RU EN; uiFont: Inter font in the menu (false = Minecraft font); glassRefraction: liquid-glass backdrop\n"
                    + "dlssDll: optional path to an NVIDIA-signed nvngx_dlss.dll (default: newest from the NVIDIA driver)");
        } catch (IOException e) { SpDlss.LOG.warn("config write failed", e); }
    }

    public static void resetDefaults() {
        enabled = true; quality = Quality.QUALITY; customScale = 0.667f; model = Model.CNN; preset = 0;
        sharpness = 0.2f; reflex = Reflex.ON; hud = Hud.OFF; hudCorner = Corner.BOTTOM_RIGHT; whenOff = WhenOff.NATIVE; jitter = true; motionVectors = true; shaderTweaks = true;
        frameGen = false; fgFrames = 1; fgUnlock = true; fgStableHud = true; particleMotion = true; opaqueDepthMotion = true; reflectionMotion = false;
        nrEnabled = false; nrStage = 2; nrPasses = 1; nrStyle = 0; nrNetwork = 0; nrIntensity = 0.8f; nrTone = 1f; nrStructure = 1f;
    }

    private static boolean bool(Properties p, String k, boolean d) { String v = p.getProperty(k); return v == null ? d : Boolean.parseBoolean(v.trim()); }
    private static float flt(Properties p, String k, float d) { try { return Float.parseFloat(p.getProperty(k, "").trim()); } catch (Exception e) { return d; } }
    private static double dbl(Properties p, String k, double d) { try { return Double.parseDouble(p.getProperty(k, "").trim()); } catch (Exception e) { return d; } }
    private static <E extends Enum<E>> E en(Properties p, String k, Class<E> c, E d) {
        try { return Enum.valueOf(c, p.getProperty(k, "").trim().toUpperCase(Locale.ROOT)); } catch (Exception e) { return d; }
    }
}
