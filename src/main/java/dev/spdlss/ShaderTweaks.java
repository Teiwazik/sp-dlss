package dev.spdlss;

import net.minecraft.client.MinecraftClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Turns off shader-pack effects that fight DLSS while DLSS is on: the pack's own TAA/FXAA and jitter (they blur the
 * frame before DLSS and add a second jitter), motion blur, sharpening, film grain, chromatic aberration and the pack's
 * own upscalers. All of these run at render resolution, before DLSS.
 *
 * How: Iris builds a pack's option values from the user's option file in {@code ShaderPackOptions}; a mixin passes
 * that map through {@link #override}, which adds "off" values for the options the pack really has. Nothing is written
 * to the pack's option file ({@link #filterSaved} puts the user's own values back before Iris saves), so turning DLSS
 * off and reloading brings every effect back exactly as the user set it.
 */
public final class ShaderTweaks {
    private ShaderTweaks() {}

    /** Option names whose boolean form means "effect on" (set to false), or whose 0/1 string form is set to 0. */
    private static final Set<String> GENERIC = Set.of(
            "TAA", "TAA_ENABLED", "TEMPORAL_AA", "TEMPORAL_ANTIALIASING", "ANTIALIASING_TAA", "FXAA", "SMAA",
            "TAAU", "TAA_UPSCALING", "FSR", "FSR2", "FSR_UPSCALING",
            "MOTION_BLUR", "MOTIONBLUR", "MOTION_BLUR_ENABLED",
            "FILM_GRAIN", "FILMGRAIN", "CHROMATIC_ABERRATION", "CHROMATIC",
            "CONTRAST_ADAPTATIVE_SHARPENING", "CONTRAST_ADAPTIVE_SHARPENING", "CAS", "SHARPEN", "SHARPENING", "IMAGE_SHARPENING");

    /** Known multi-value options (Complementary, Iteration, Noble, Chocapic edits): name -> value meaning "off". */
    private static final Map<String, String> KNOWN = Map.ofEntries(
            Map.entry("TAA_DEFINE", "0"),          // Complementary: -1 auto(on), 0 off, 1 on
            Map.entry("TAA_JITTER", "0"),          // Complementary
            Map.entry("FXAA_DEFINE", "-1"),        // Complementary
            Map.entry("MOTION_BLUR_EFFECT", "-1"), // Complementary
            Map.entry("CHROMA_ABERRATION", "0"),   // Complementary
            Map.entry("IMAGE_SHARPENING", "0"),    // Complementary
            Map.entry("CAS_SHARPNESS", "0"),       // Iteration
            Map.entry("SHARPENING", "0.0"),        // Chocapic edits
            Map.entry("SHARPEN", "0"),             // Noble
            Map.entry("FILM_GRAIN", "0"),          // Noble
            Map.entry("TAA", "0"));                // Noble

    // state of the last pack load
    private static volatile boolean appliedAtLoad;
    private static volatile boolean packHasMatches;
    private static volatile List<String> changedLabels = List.of();
    private static final Map<String, String> userValues = new HashMap<>(); // overridden key -> user's value (null = unset)
    private static long lastReloadTick = -1000, stableSince;
    private static boolean lastDesired;
    private static long ticks;

    /** Whether effects should be off right now. */
    public static boolean desired() {
        return Config.enabled && Config.shaderTweaks && NativeDlss.isLoaded() && !(SpDlss.initAttempted() && !SpDlss.isAvailable());
    }

    /**
     * Called by Iris (ShaderPackOptions constructor) with the pack's options and the user's values.
     *
     * @param booleans     boolean option -> default value
     * @param strings      string option -> [default, allowed values...]
     */
    public static Map<String, String> override(Map<String, Boolean> booleans, Map<String, List<String>> strings, Map<String, String> user) {
        Map<String, String> off = new LinkedHashMap<>();
        Set<String> labels = new LinkedHashSet<>();
        for (var e : booleans.entrySet()) {
            String name = e.getKey();
            if (!GENERIC.contains(name.toUpperCase(Locale.ROOT))) continue;
            String cur = user.get(name);
            boolean on = cur == null ? e.getValue() : Boolean.parseBoolean(cur.trim());
            off.put(name, "false");
            if (on) labels.add(label(name));
        }
        for (var e : strings.entrySet()) {
            String name = e.getKey();
            List<String> v = e.getValue();
            if (v.isEmpty()) continue;
            String want = KNOWN.get(name);
            if (want == null && GENERIC.contains(name.toUpperCase(Locale.ROOT))) want = "0";
            if (want == null || !v.subList(1, v.size()).contains(want)) continue;
            String cur = user.getOrDefault(name, v.get(0)).trim();
            off.put(name, want);
            if (!cur.equals(want)) labels.add(label(name));
        }
        packHasMatches = !labels.isEmpty();
        boolean apply = desired();
        appliedAtLoad = apply;
        synchronized (userValues) {
            userValues.clear();
            if (!apply || off.isEmpty()) {
                changedLabels = List.of();
                return user;
            }
            Map<String, String> out = new HashMap<>(user);
            for (var e : off.entrySet()) {
                userValues.put(e.getKey(), user.get(e.getKey()));
                out.put(e.getKey(), e.getValue());
            }
            changedLabels = List.copyOf(labels);
            if (!labels.isEmpty()) SpDlss.LOG.info("SP-DLSS: shader pack options overridden while DLSS is on: {}", off);
            return out;
        }
    }

    /** Before Iris writes the pack's option file: restore the user's own values for every key we overrode. */
    public static Properties filterSaved(Properties p) {
        synchronized (userValues) {
            for (var e : userValues.entrySet()) {
                if (e.getValue() == null) p.remove(e.getKey()); else p.setProperty(e.getKey(), e.getValue());
            }
        }
        return p;
    }

    /** Client tick: reload the shader pack when DLSS was switched on/off and the pack has something to change. */
    public static void tick(MinecraftClient mc) {
        ticks++;
        boolean want = desired();
        if (want != lastDesired) { lastDesired = want; stableSince = ticks; }
        if (!packHasMatches || want == appliedAtLoad) return;
        if (ticks - stableSince < 10 || ticks - lastReloadTick < 40 || mc.world == null) return;
        lastReloadTick = ticks;
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            if (!(Boolean) iris.getMethod("isPackInUseQuick").invoke(null)) return;
            SpDlss.LOG.info("SP-DLSS: reloading shader pack ({} shader effects)", want ? "disabling" : "restoring");
            iris.getMethod("reload").invoke(null);
        } catch (Throwable t) {
            SpDlss.LOG.warn("SP-DLSS: shader pack reload failed", t);
            packHasMatches = false;
        }
    }

    /** Effects currently switched off in the shader pack (empty when none). */
    public static List<String> changed() { return appliedAtLoad ? changedLabels : List.of(); }

    public static boolean pending() { return packHasMatches && desired() != appliedAtLoad; }

    private static String label(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (n.contains("UPSCAL") || n.startsWith("FSR") || n.equals("TAAU")) return L.t("апскейл шейдера", "shader upscaler");
        if (n.contains("TAA") || n.contains("TEMPORAL")) return "TAA";
        if (n.contains("FXAA") || n.contains("SMAA")) return "FXAA";
        if (n.contains("MOTION")) return "motion blur";
        if (n.contains("GRAIN")) return L.t("зерно", "film grain");
        if (n.contains("CHROMA")) return L.t("аберрация", "aberration");
        if (n.contains("SHARP") || n.contains("CAS")) return L.t("резкость шейдера", "shader sharpening");
        return name;
    }

    /** Helper for the mixin: builds the string-option description list. */
    public static List<String> describe(String def, List<String> allowed) {
        List<String> l = new ArrayList<>(allowed.size() + 1);
        l.add(def);
        l.addAll(allowed);
        return l;
    }
}
