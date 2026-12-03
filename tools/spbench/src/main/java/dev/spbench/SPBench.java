package dev.spbench;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.InactivityFpsLimit;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.resource.DataConfiguration;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.GameMode;
import net.minecraft.world.gen.GeneratorOptions;
import net.minecraft.world.gen.WorldPresets;
import net.minecraft.world.level.LevelInfo;
import net.minecraft.world.rule.GameRules;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SPBench — automated, deterministic upscaler benchmark.
 *
 * Trigger: create .minecraft/spbench/run.properties, start the game. SPBench creates/loads the
 * singleplayer world "spbench", fixes time/weather/camera, then for every configured PureScale mode:
 *   settle -> STATIC (frame-time stats + 2 still captures) -> PAN (fixed degrees PER FRAME, so every
 *   mode sees the identical camera path regardless of its fps; captures at fixed frame indices).
 * Results go to .minecraft/spbench/results/<stamp>/ (results.json + PNG captures), then the game quits.
 */
public final class SPBench implements ClientModInitializer {
    private enum Phase { IDLE, WAIT_TITLE, WAIT_JOIN, SETUP, WARMUP, SETTLE, STATIC, PAN, FINISH, DONE }

    private static final String WORLD = "spbench";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

    private static Phase phase = Phase.IDLE;
    private static Path root, outDir, framesDir;
    private static Properties props = new Properties();
    private static long phaseStart, titleSeen;
    private static int phaseFrame;
    private static long lastFrameNs;
    private static float yaw0 = 35f, pitch0 = 12f, camHeight = 12f, camYaw, camPitch;
    private static double moveForward, moveOffset, baseX, baseY, baseZ;
    private static boolean haveBase, placed;
    private static volatile String placeCmd;
    private static boolean camLocked;

    // per-mode sweep
    private static List<String[]> modes = new ArrayList<>();
    private static int modeIdx = -1;
    private static final List<Float> staticMs = new ArrayList<>(), panMs = new ArrayList<>();
    private static int taint;
    private static final List<Map<String, Object>> results = new ArrayList<>();
    private static final Map<String, Object> meta = new LinkedHashMap<>();
    private static final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SPBench-IO"); t.setDaemon(true); return t;
    });

    // saved client options
    private static boolean savedPause;
    private static InactivityFpsLimit savedInactivity;

    private static int warmupSec, settleSec, staticSec, panFrames;
    private static float degPerFrame;
    private static int[] panCaptures;
    private static final int[] STATIC_CAPTURES = {45, 105};

    @Override
    public void onInitializeClient() {
        MinecraftClient mc = MinecraftClient.getInstance();
        root = mc.runDirectory.toPath().resolve("spbench");
        Path trigger = root.resolve("run.properties");
        if (!Files.isRegularFile(trigger)) return;
        try (InputStream in = Files.newInputStream(trigger)) {
            props.load(in);
            Files.move(trigger, root.resolve("last-run.properties"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            outDir = root.resolve("results").resolve(stamp);
            framesDir = outDir.resolve("frames");
            Files.createDirectories(framesDir);
        } catch (IOException e) {
            return;
        }
        warmupSec = Integer.parseInt(props.getProperty("warmupSeconds", "30"));
        yaw0 = Float.parseFloat(props.getProperty("yaw", "35"));
        pitch0 = Float.parseFloat(props.getProperty("pitch", "12"));
        camHeight = Float.parseFloat(props.getProperty("camHeight", "12"));
        moveForward = Double.parseDouble(props.getProperty("moveForward", "0"));
        settleSec = Integer.parseInt(props.getProperty("settleSeconds", "4"));
        staticSec = Integer.parseInt(props.getProperty("staticSeconds", "8"));
        panFrames = Integer.parseInt(props.getProperty("panFrames", "360"));
        degPerFrame = Float.parseFloat(props.getProperty("degPerFrame", "1.0"));
        panCaptures = Arrays.stream(props.getProperty("panCaptures", "90,180,270,350").split(","))
                .mapToInt(s -> Integer.parseInt(s.trim())).toArray();
        for (String m : props.getProperty("modes",
                "OFF,XAIS2_ULTRA:QUALITY,DLSS:QUALITY,DLSS:BALANCED,DLSS:PERFORMANCE,DLAA:NATIVE_AA,OFF").split(",")) {
            String[] p = m.trim().split(":");
            modes.add(new String[]{p[0], p.length > 1 ? p[1] : null});
        }
        meta.put("startedAt", LocalDateTime.now().toString());
        meta.put("props", new TreeMap<>(props));
        log("SPBench armed, " + modes.size() + " modes, output " + outDir);
        phase = Phase.WAIT_TITLE;
        ClientTickEvents.END_CLIENT_TICK.register(SPBench::tick);
    }

    static void log(String s) {
        String line = "[" + LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_TIME) + "] " + s;
        System.out.println("[SPBench] " + s);
        if (outDir == null) return;
        try {
            Files.writeString(outDir.resolve("progress.log"), line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    private static void go(Phase p) {
        phase = p;
        phaseStart = System.nanoTime();
        phaseFrame = 0;
        log("phase -> " + p + (modeIdx >= 0 && modeIdx < modes.size() ? " [" + label(modes.get(modeIdx)) + "]" : ""));
    }

    private static double secs() { return (System.nanoTime() - phaseStart) / 1e9; }

    private static String label(String[] m) { return m[1] == null ? m[0] : m[0] + ":" + m[1]; }

    // ---------------------------------------------------------------- tick (world lifecycle)

    private static void tick(MinecraftClient mc) {
        try {
            switch (phase) {
                case WAIT_TITLE -> {
                    if (mc.world != null || mc.getOverlay() != null || mc.currentScreen == null) { titleSeen = 0; return; }
                    if (titleSeen == 0) { titleSeen = System.nanoTime(); return; }
                    if ((System.nanoTime() - titleSeen) / 1e9 < 4) return; // let title-screen mods settle
                    startWorld(mc);
                    go(Phase.WAIT_JOIN);
                }
                case WAIT_JOIN -> {
                    if (mc.world != null && mc.player != null && mc.getServer() != null) go(Phase.SETUP);
                    else if (secs() > 240) { log("world did not load in 240 s, aborting"); go(Phase.FINISH); }
                }
                case SETUP -> { setup(mc); go(Phase.WARMUP); }
                case FINISH -> finish(mc);
                default -> {
                    if (phase.ordinal() >= Phase.WARMUP.ordinal() && phase != Phase.DONE && mc.world != null
                            && mc.currentScreen != null && !uiShot && uiCloseAt == 0) {
                        log("closing screen " + mc.currentScreen.getClass().getName());
                        mc.setScreen(null);
                    }
                }
            }
        } catch (Throwable t) {
            log("tick error in " + phase + ": " + t);
            phase = Phase.FINISH;
        }
    }

    private static void startWorld(MinecraftClient mc) {
        long seed = Long.parseLong(props.getProperty("seed", "8675309"));
        meta.put("seed", seed);
        if (mc.getLevelStorage().levelExists(WORLD)) {
            log("loading existing world " + WORLD);
            mc.createIntegratedServerLoader().start(WORLD, () -> log("world load cancelled"));
        } else {
            log("creating world " + WORLD + " seed " + seed);
            DataConfiguration dc = DataConfiguration.SAFE_MODE;
            LevelInfo info = new LevelInfo(WORLD, GameMode.SPECTATOR, false, Difficulty.PEACEFUL, true,
                    new GameRules(dc.enabledFeatures()), dc);
            mc.createIntegratedServerLoader().createAndStart(WORLD, info, new GeneratorOptions(seed, true, false),
                    WorldPresets::createDemoOptions, mc.currentScreen);
        }
    }

    private static void setup(MinecraftClient mc) throws Exception {
        savedPause = mc.options.pauseOnLostFocus;
        savedInactivity = mc.options.getInactivityFpsLimit().getValue();
        mc.options.pauseOnLostFocus = false;
        mc.options.getInactivityFpsLimit().setValue(InactivityFpsLimit.MINIMIZED);
        mc.options.hudHidden = true;
        mc.options.setPerspective(Perspective.FIRST_PERSON);

        IntegratedServer server = mc.getServer();
        server.execute(() -> {
            GameRules gr = server.getOverworld().getGameRules();
            gr.setValue(GameRules.ADVANCE_TIME, false, server);
            gr.setValue(GameRules.ADVANCE_WEATHER, false, server);
            var cm = server.getCommandManager();
            var src = server.getCommandSource();
            var sp = server.getOverworld().getSpawnPoint().getPos();
            String place = "execute as @a at @s positioned over motion_blocking run tp @s ~ ~" + camHeight + " ~ " + yaw0 + " " + pitch0;
            String first = "tp @a " + (sp.getX() + 0.5) + " 200 " + (sp.getZ() + 0.5) + " " + yaw0 + " " + pitch0; // fixed XZ: world spawn
            placeCmd = place;
            for (String c : new String[]{"time set 6000", "weather clear 999999", "gamemode spectator @a", first}) {
                cm.parseAndExecute(src, c);
            }
        });
        meta.put("window", mc.getWindow().getFramebufferWidth() + "x" + mc.getWindow().getFramebufferHeight());
        meta.put("viewDistance", mc.options.getViewDistance().getValue());
        meta.put("maxFps", mc.options.getMaxFps().getValue());
        camYaw = yaw0; camPitch = pitch0; camLocked = true;
        GpuTimer.enabled = !"false".equals(props.getProperty("gpuTimers", "true"));
    }

    private static void finish(MinecraftClient mc) {
        phase = Phase.DONE;
        camLocked = false;
        RenderScaleBridge.restore();
        SpDlssBridge.restore();
        restoreEnvironment(mc);
        try {
            mc.options.pauseOnLostFocus = savedPause;
            if (savedInactivity != null) mc.options.getInactivityFpsLimit().setValue(savedInactivity);
            mc.options.hudHidden = false;
            mc.options.write();
        } catch (Throwable ignored) {}
        meta.put("finishedAt", LocalDateTime.now().toString());
        writeResults();
        log("done, stopping game");
        if (!"false".equals(props.getProperty("quitWhenDone", "true"))) {
            io.shutdown();
            try { io.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            mc.scheduleStop();
        }
    }

    private static void writeResults() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("meta", meta);
        all.put("modes", results);
        try {
            Files.writeString(outDir.resolve("results.json"), GSON.toJson(all), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log("cannot write results: " + e);
        }
    }

    // ---------------------------------------------------------------- per-frame (render thread)

    public static void preFrame() {
        if (!camLocked) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        // pin both current and previous rotation so interpolation yields exactly camYaw/camPitch
        p.setYaw(camYaw); p.lastYaw = camYaw;
        p.setPitch(camPitch); p.lastPitch = camPitch;
        p.setHeadYaw(camYaw); p.headYaw = camYaw; p.lastHeadYaw = camYaw;
        p.bodyYaw = camYaw; p.lastBodyYaw = camYaw;
        if (moveForward != 0) {
            if (!haveBase) { baseX = p.getX(); baseY = p.getY(); baseZ = p.getZ(); haveBase = true; }
            double r = Math.toRadians(yaw0);
            p.setPosition(baseX - Math.sin(r) * moveOffset, baseY, baseZ + Math.cos(r) * moveOffset);
            p.resetPosition();
            p.setVelocity(0, 0, 0);
        }
    }

    public static void postFrame() {
        if (phase.ordinal() < Phase.WARMUP.ordinal() || phase == Phase.FINISH || phase == Phase.DONE) return;
        long now = System.nanoTime();
        float ms = lastFrameNs == 0 ? 0 : (now - lastFrameNs) / 1e6f;
        lastFrameNs = now;
        GpuTimer.poll();
        boolean clean = taint == 0 && ms > 0;
        if (taint > 0) taint--;
        phaseFrame++;
        try {
            switch (phase) {
                case WARMUP -> {
                    if (!placed && secs() >= 4 && placeCmd != null) { // chunks at spawn are loaded now: drop to N blocks over the surface
                        placed = true;
                        var server = MinecraftClient.getInstance().getServer();
                        String c = placeCmd;
                        server.execute(() -> server.getCommandManager().parseAndExecute(server.getCommandSource(), c));
                        log("placed camera: " + c);
                    }
                    if (secs() >= warmupSec) nextMode();
                }
                case SETTLE -> {
                    if (uiShot) {
                        if (secs() >= 3 && phaseFrame > 60) {
                            capture(hudShot ? "hud" : "ui");
                            uiShot = false;
                            uiCloseAt = phaseFrame + 5;
                        }
                        return;
                    }
                    if (uiCloseAt > 0) {
                        if (phaseFrame >= uiCloseAt) {
                            uiCloseAt = 0;
                            if (hudShot) {
                                hudShot = false;
                                MinecraftClient.getInstance().options.hudHidden = true;
                                Class.forName("dev.spdlss.Config").getField("hud").set(null, Enum.valueOf((Class) Class.forName("dev.spdlss.Config$Hud"), "OFF"));
                            } else MinecraftClient.getInstance().setScreen(null);
                            nextMode();
                        }
                        return;
                    }
                    if (secs() >= settleSec && phaseFrame > 30) {
                        staticMs.clear(); panMs.clear();
                        spdBefore = SpDlssBridge.present() ? SpDlssBridge.snapshot() : null;
                        GpuTimer.reset();
                        SpDlssBridge.resetLatency();
                        go(Phase.STATIC);
                    }
                }
                case STATIC -> {
                    if (clean) staticMs.add(ms);
                    for (int i = 0; i < STATIC_CAPTURES.length; i++)
                        if (phaseFrame == STATIC_CAPTURES[i]) capture("static" + (char) ('A' + i));
                    if (secs() >= staticSec && phaseFrame > STATIC_CAPTURES[STATIC_CAPTURES.length - 1] + 5) {
                        latStatic = SpDlssBridge.latencyMean();
                        latSnapStatic = SpDlssBridge.latencySnapshot();
                        SpDlssBridge.resetLatency();
                        go(Phase.PAN);
                    }
                }
                case PAN -> {
                    if (clean) panMs.add(ms);
                    for (int c : panCaptures) if (phaseFrame == c) capture("pan" + String.format("%03d", c));
                    if (phaseFrame == 200 && label(modes.get(modeIdx)).contains("dump")) {
                        SpDlssBridge.requestDump(outDir.resolve("dumps").resolve(String.format("%02d", modeIdx)), 3);
                        taint = 8;
                    }
                    camYaw = yaw0 + phaseFrame * degPerFrame;   // applied next frame by preFrame
                    moveOffset = phaseFrame * moveForward;
                    if (phaseFrame >= panFrames) {
                        camYaw = yaw0;
                        moveOffset = 0;
                        recordMode();
                        nextMode();
                    }
                }
                default -> {}
            }
        } catch (Throwable t) {
            log("frame error in " + phase + ": " + t);
            go(Phase.FINISH);
        }
    }

    private static int extraSettle;
    private static boolean uiShot, hudShot;
    private static int uiCloseAt;
    private static double latStatic = -1;
    private static Map<String, Object> latSnapStatic;
    private static Map<String, Object> spdBefore;
    private static Boolean savedShaders;
    private static boolean savedFullscreen, windowChanged;

    private static void nextMode() throws Exception {
        modeIdx++;
        if (modeIdx >= modes.size()) { go(Phase.FINISH); return; }
        String[] m = modes.get(modeIdx);
        if (m[0].startsWith("@")) { // action entry: change environment, no measurement
            action(m[0].substring(1), m[1]);
            extraSettle = 10;
            nextMode();
            return;
        }
        if ("HUD".equals(m[0])) { // screenshot of the SP-DLSS overlay
            uiShot = true;
            hudShot = true;
            Class<?> cfg = Class.forName("dev.spdlss.Config");
            cfg.getField("hud").set(null, Enum.valueOf((Class) Class.forName("dev.spdlss.Config$Hud"), m[1] == null ? "FULL" : m[1]));
            MinecraftClient.getInstance().options.hudHidden = false;
            go(Phase.SETTLE);
            return;
        }
        if ("UI".equals(m[0])) { // screenshot of the SP-DLSS settings screen
            uiShot = true;
            MinecraftClient.getInstance().setScreen((net.minecraft.client.gui.screen.Screen)
                    Class.forName("dev.spdlss.ui.SpDlssScreen").getConstructor(net.minecraft.client.gui.screen.Screen.class).newInstance((Object) null));
            go(Phase.SETTLE);
            return;
        }
        if ("CUR".equals(m[0])) { // measure the user's current settings untouched
            camYaw = yaw0;
            go(Phase.SETTLE);
            phaseStart += (long) (extraSettle * 1e9);
            extraSettle = 0;
            return;
        }
        boolean spd = "SPD".equals(m[0]);
        boolean rs = "RS".equals(m[0]) || spd;
        if (rs) {
            String[] a = m[1].split("/");
            RenderScaleBridge.apply(Float.parseFloat(a[0]), !spd && a.length > 1 && "fsr".equals(a[1]));
            SpDlssBridge.apply(spd, Arrays.copyOfRange(a, 1, a.length));
        } else {
            RenderScaleBridge.apply(1.0f, false);
            SpDlssBridge.apply(false, m[1] == null ? new String[0] : m[1].split("/"));
        }
        camYaw = yaw0;
        go(Phase.SETTLE);
        phaseStart += (long) (extraSettle * 1e9); // settle longer after an environment change
        extraSettle = 0;
    }

    private static void action(String what, String arg) {
        MinecraftClient mc = MinecraftClient.getInstance();
        var w = mc.getWindow();
        log("action " + what + (arg == null ? "" : ":" + arg));
        switch (what) {
            case "WINDOW" -> {
                if (!windowChanged) { savedFullscreen = w.isFullscreen(); windowChanged = true; }
                String[] wh = arg.split("x");
                if (w.isFullscreen()) w.toggleFullscreen();
                w.setWindowedSize(Integer.parseInt(wh[0]), Integer.parseInt(wh[1]));
            }
            case "FULLSCREEN" -> { if (!w.isFullscreen()) w.toggleFullscreen(); }
            case "SHADERS" -> {
                try {
                    Object api = Class.forName("net.irisshaders.iris.api.v0.IrisApi").getMethod("getInstance").invoke(null);
                    Object cfg = api.getClass().getMethod("getConfig").invoke(api);
                    if (savedShaders == null) savedShaders = (Boolean) cfg.getClass().getMethod("areShadersEnabled").invoke(cfg);
                    cfg.getClass().getMethod("setShadersEnabledAndApply", boolean.class).invoke(cfg, "on".equals(arg));
                } catch (Throwable t) { log("iris toggle failed: " + t); }
            }
            case "SHADEROPT" -> setShaderOptions(arg);
            case "PACK" -> {
                try {
                    Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                    Object cfg = iris.getMethod("getIrisConfig").invoke(null);
                    if (savedPack == null) savedPack = ((java.util.Optional<?>) cfg.getClass().getMethod("getShaderPackName").invoke(cfg)).map(Object::toString).orElse("");
                    String name = arg;
                    try (var st = Files.list(mc.runDirectory.toPath().resolve("shaderpacks"))) {
                        name = st.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(arg) && n.endsWith(".zip")).findFirst().orElse(arg);
                    }
                    cfg.getClass().getMethod("setShaderPackName", String.class).invoke(cfg, name);
                    cfg.getClass().getMethod("save").invoke(cfg);
                    iris.getMethod("reload").invoke(null);
                    log("shader pack -> " + name);
                } catch (Throwable t) { log("pack switch failed: " + t); }
            }
            default -> log("unknown action " + what);
        }
        meta.put("action_" + modeIdx, what + (arg == null ? "" : ":" + arg));
    }

    private static java.nio.file.Path shaderOptFile;
    private static byte[] shaderOptOriginal;

    /** arg "KEY=V;KEY2=V2": edits the active shader pack's option file and reloads Iris. */
    private static void setShaderOptions(String arg) {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object cfg = iris.getMethod("getIrisConfig").invoke(null);
            Object name = ((java.util.Optional<?>) cfg.getClass().getMethod("getShaderPackName").invoke(cfg)).orElse(null);
            if (name == null) { log("no shader pack active"); return; }
            Path file = MinecraftClient.getInstance().runDirectory.toPath().resolve("shaderpacks").resolve(name + ".txt");
            if (shaderOptFile == null) {
                shaderOptFile = file;
                shaderOptOriginal = Files.exists(file) ? Files.readAllBytes(file) : null;
            }
            java.util.Properties p = new java.util.Properties();
            if (Files.exists(file)) try (var r = Files.newBufferedReader(file)) { p.load(r); }
            for (String kv : arg.split(";")) {
                String[] s = kv.split("=", 2);
                if (s.length == 2) p.setProperty(s[0].trim(), s[1].trim());
            }
            try (var w = Files.newBufferedWriter(file)) { p.store(w, null); }
            iris.getMethod("reload").invoke(null);
            log("shader options set: " + arg);
        } catch (Throwable t) { log("shader option change failed: " + t); }
    }

    private static void restoreShaderOptions() {
        if (shaderOptFile == null) return;
        try {
            if (shaderOptOriginal != null) Files.write(shaderOptFile, shaderOptOriginal); else Files.deleteIfExists(shaderOptFile);
            Class.forName("net.irisshaders.iris.Iris").getMethod("reload").invoke(null);
        } catch (Throwable t) { log("shader option restore failed: " + t); }
    }

    private static String savedPack;

    private static void restoreEnvironment(MinecraftClient mc) {
        restoreShaderOptions();
        if (savedPack != null) {
            try {
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                Object cfg = iris.getMethod("getIrisConfig").invoke(null);
                cfg.getClass().getMethod("setShaderPackName", String.class).invoke(cfg, savedPack);
                cfg.getClass().getMethod("save").invoke(cfg);
            } catch (Throwable t) { log("pack restore failed: " + t); }
        }
        try {
            if (savedShaders != null) {
                Object api = Class.forName("net.irisshaders.iris.api.v0.IrisApi").getMethod("getInstance").invoke(null);
                Object cfg = api.getClass().getMethod("getConfig").invoke(api);
                cfg.getClass().getMethod("setShadersEnabledAndApply", boolean.class).invoke(cfg, savedShaders);
            }
            if (windowChanged && savedFullscreen != mc.getWindow().isFullscreen()) mc.getWindow().toggleFullscreen();
        } catch (Throwable t) { log("restore env failed: " + t); }
    }

    private static void capture(String name) {
        MinecraftClient mc = MinecraftClient.getInstance();
        String file = String.format("%02d_%s_%s.png", modeIdx, label(modes.get(modeIdx)).replaceAll("[^A-Za-z0-9._-]", "-"), name);
        Path dst = framesDir.resolve(file);
        taint = 3; // readback + encode may hitch: exclude the next frames from timing
        ScreenshotRecorder.takeScreenshot(mc.getFramebuffer(), img -> io.submit(() -> {
            try { img.writeTo(dst); } catch (IOException e) { log("capture failed " + file + ": " + e); }
            finally { img.close(); }
        }));
    }

    private static void recordMode() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("index", modeIdx);
        r.put("mode", label(modes.get(modeIdx)));
        r.put("startedAt", LocalDateTime.now().toString());
        var win = MinecraftClient.getInstance().getWindow();
        r.put("framebuffer", win.getFramebufferWidth() + "x" + win.getFramebufferHeight());
        try {
            Object api = Class.forName("net.irisshaders.iris.api.v0.IrisApi").getMethod("getInstance").invoke(null);
            r.put("shaderPackInUse", api.getClass().getMethod("isShaderPackInUse").invoke(api));
        } catch (Throwable ignored) {}
        r.put("static", stats(staticMs));
        r.put("pan", stats(panMs));
        r.put("latencyStaticMs", latStatic);
        r.put("latencyPanMs", SpDlssBridge.latencyMean());
        r.put("latencyStatic", latSnapStatic);
        r.put("latencyPan", SpDlssBridge.latencySnapshot());
        r.put("renderscale", RenderScaleBridge.snapshot());
        if (SpDlssBridge.present()) {
            Map<String, Object> sd = SpDlssBridge.snapshot();
            r.put("spdlss", sd);
            if (spdBefore != null && sd.get("framesUpscaled") instanceof Long f1 && spdBefore.get("framesUpscaled") instanceof Long f0
                    && sd.get("totalEvalUs") instanceof Long u1 && spdBefore.get("totalEvalUs") instanceof Long u0) {
                r.put("spdlssFramesDuringTest", f1 - f0);
                if (f1 > f0) r.put("spdlssEvalCpuMsAvg", Math.round((u1 - u0) / (double) (f1 - f0)) / 1000.0);
            }
        }
        r.put("timings", GpuTimer.summary());
        results.add(r);
        log("recorded " + r.get("mode") + " static=" + ((Map<?, ?>) r.get("static")).get("avgFps")
                + " pan=" + ((Map<?, ?>) r.get("pan")).get("avgFps") + " lat=" + latStatic + "/" + r.get("latencyPanMs"));
        writeResults(); // partial results survive a crash/hang in a later mode
    }

    static Map<String, Object> stats(List<Float> ms) {
        Map<String, Object> s = new LinkedHashMap<>();
        int n = ms.size();
        s.put("frames", n);
        if (n < 10) return s;
        float[] a = new float[n];
        double sum = 0;
        for (int i = 0; i < n; i++) { a[i] = ms.get(i); sum += a[i]; }
        Arrays.sort(a);
        double mean = sum / n;
        double var = 0;
        for (float v : a) var += (v - mean) * (v - mean);
        s.put("avgFps", r1(1000 / mean));
        s.put("low1pctFps", r1(1000 / tailMean(a, 0.01)));
        s.put("low01pctFps", r1(1000 / tailMean(a, 0.001)));
        s.put("meanMs", r2(mean));
        s.put("p50Ms", r2(a[n / 2]));
        s.put("p95Ms", r2(a[(int) (n * 0.95)]));
        s.put("p99Ms", r2(a[Math.min(n - 1, (int) (n * 0.99))]));
        s.put("maxMs", r2(a[n - 1]));
        s.put("stddevMs", r2(Math.sqrt(var / n)));
        float med = a[n / 2];
        int stutters = 0;
        for (float v : a) if (v > 2 * med) stutters++;
        s.put("stutters2xMedian", stutters);
        return s;
    }

    private static double tailMean(float[] sorted, double frac) {
        int k = Math.max(1, (int) Math.round(sorted.length * frac));
        double t = 0;
        for (int i = sorted.length - k; i < sorted.length; i++) t += sorted[i];
        return t / k;
    }

    private static double r1(double v) { return Math.round(v * 10) / 10.0; }
    private static double r2(double v) { return Math.round(v * 100) / 100.0; }
}
