package dev.spdlss.ui;

import dev.spdlss.Config;
import dev.spdlss.L;
import dev.spdlss.LowLatency;
import dev.spdlss.RenderScaleBridge;
import dev.spdlss.SpDlss;
import dev.spdlss.ui.Ui.Button;
import dev.spdlss.ui.Ui.Segmented;
import dev.spdlss.ui.Ui.Selector;
import dev.spdlss.ui.Ui.Slider;
import dev.spdlss.ui.Ui.Spring;
import dev.spdlss.ui.Ui.Toggle;
import dev.spdlss.ui.Ui.W;
import com.mojang.blaze3d.platform.InputConstants;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import static dev.spdlss.ui.Ui.*;

/** SP-DLSS settings: live-applied, world stays visible (no blur) so changes can be judged immediately. */
public final class SpDlssScreen extends Screen {
    private final Screen parent;
    private final List<W> widgets = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private W pressed;
    private long lastNanos;
    private final Spring open = new Spring();
    private boolean closing;
    private float sc = 1f;
    private final Spring latShown = new Spring();
    private W hoverW;
    private long hoverSince;

    private int px, py, pw, ph, colW, leftX, rightX, bodyY;
    private int cardX, cardY, cardW, cardH;

    private record Row(String label, int x, int y, W w, java.util.function.BooleanSupplier dim) {}

    public SpDlssScreen(Screen parent) {
        super(Component.literal("SP-DLSS"));
        this.parent = parent;
        open.snap(0f);
    }

    @Override
    protected void init() {
        widgets.clear();
        rows.clear();
        pw = Math.min(width - 12, 480);
        ph = Math.min(height - 12, 296);
        px = (width - pw) / 2;
        py = (height - ph) / 2;
        int pad = 12, inner = 8, gap = 10;
        colW = (pw - pad * 2 - gap - inner * 4) / 2;
        leftX = px + pad + inner;
        rightX = leftX + colW + inner * 2 + gap;
        bodyY = py + 46;
        int rowH = 18, ctrlH = 14;
        int labelW = Math.min(72, colW / 2 - 6);
        int cx = labelW + 4, cw = colW - cx;

        if (page == 1) buildNeuralPage(cx, cw, rowH, ctrlH);
        else {
        // ---------------------------------------------------------- left: image
        int y = bodyY + 16;
        add("DLSS", leftX, y, new Toggle(() -> Config.enabled, v -> { Config.enabled = v; SpDlss.settingsChanged(true); })
                .tip(L.t("Включить NVIDIA DLSS Super Resolution.", "Enable NVIDIA DLSS Super Resolution."),
                        L.t("F7 — быстрое переключение в игре.", "F7 toggles it in game."))
                .at(leftX + cx, y, cw, ctrlH), null);
        y += rowH;
        Config.Quality[] modes = {Config.Quality.DLAA, Config.Quality.ULTRA_QUALITY, Config.Quality.QUALITY, Config.Quality.BALANCED,
                Config.Quality.PERFORMANCE, Config.Quality.ULTRA_PERFORMANCE, Config.Quality.CUSTOM};
        add(L.t("Режим", "Mode"), leftX, y, new Selector<>(modes, q -> q == Config.Quality.CUSTOM ? q.label()
                : q.label() + " " + Math.round(q.scale * 100) + "%", () -> Config.quality,
                q -> { Config.quality = q; SpDlss.settingsChanged(true); })
                .tip(L.t("Во сколько раз меньше рисуется мир.", "How much smaller the world is rendered."),
                        L.t("DLAA — без апскейла, максимальное качество.", "DLAA — no upscaling, best quality."),
                        L.t("F8 — переключение в игре. Колесо мыши тоже работает.", "F8 cycles in game. Mouse wheel works too."))
                .activeWhen(() -> Config.enabled).at(leftX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Масштаб", "Scale"), leftX, y, new Slider(0.33, 1.0, 0.01, () -> Config.targetScale(),
                v -> { Config.quality = Config.Quality.CUSTOM; Config.customScale = (float) v; },
                v -> Math.round(v * 100) + "%").onRelease(() -> SpDlss.settingsChanged(true))
                .tip(L.t("Разрешение, в котором рисуется мир (доля от экрана).", "World render resolution (fraction of the screen)."),
                        L.t("Перетаскивание включает «Свой масштаб».", "Dragging switches to Custom."))
                .activeWhen(() -> Config.enabled).at(leftX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Модель", "Model"), leftX, y, new Segmented<>(() -> Config.Model.values(), Config.Model::label, () -> Config.model,
                m -> { Config.model = m; Config.preset = 0; SpDlss.settingsChanged(false); })
                .optionTips(m -> List.of(lit(m.fullName()), lit(m.description()).withColor(DIM)))
                .activeWhen(() -> Config.enabled).at(leftX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Пресет", "Preset"), leftX, y, new Segmented<>(SpDlssScreen::presetOptions,
                p -> p == 0 ? L.t("Авто", "Auto") : Config.presetLetter(p), () -> Config.model.has(Config.preset) ? Config.preset : 0,
                p -> { Config.preset = p; SpDlss.settingsChanged(false); })
                .optionTips(p -> List.of(lit(presetTitle(p)), lit(presetHint(p)).withColor(DIM)))
                .activeWhen(() -> Config.enabled && Config.model != Config.Model.AUTO).at(leftX + cx, y, cw, ctrlH),
                () -> !Config.enabled || Config.model == Config.Model.AUTO);
        y += rowH;
        add(L.t("Резкость", "Sharpness"), leftX, y, new Slider(0, 1, 0.05, () -> Config.sharpness,
                v -> Config.sharpness = (float) v, v -> Math.round(v * 100) + "%").onRelease(Config::save)
                .tip(L.t("Повышение резкости (AMD RCAS) после DLSS.", "Sharpening (AMD RCAS) after DLSS."),
                        L.t("0% — выключено. Рекомендуется 15–30%.", "0% = off. 15–30% recommended."))
                .activeWhen(() -> Config.enabled).at(leftX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Шейдер", "Shaders"), leftX, y, new Toggle(() -> Config.shaderTweaks, v -> { Config.shaderTweaks = v; Config.save(); })
                .tip(L.t("Авто-настройка шейдерпака под DLSS.", "Adapt the shader pack to DLSS."),
                        L.t("Пока DLSS включён, в шейдере выключаются TAA, FXAA,", "While DLSS is on, the pack's TAA, FXAA,"),
                        L.t("motion blur, резкость, зерно, аберрация и свой апскейл:", "motion blur, sharpening, grain, aberration and upscaler"),
                        L.t("они работают до DLSS и мылят картинку.", "are switched off: they run before DLSS and blur the image."),
                        L.t("Файл настроек шейдера не меняется. Выключили DLSS — всё", "The pack's option file is not changed; turn DLSS off"),
                        L.t("вернётся как было (пак перезагрузится).", "and everything comes back (the pack reloads)."))
                .activeWhen(() -> Config.enabled).at(leftX + cx, y, cw, ctrlH), () -> !Config.enabled);

        // ---------------------------------------------------------- right: latency & extras
        y = bodyY + 16;
        add("Reflex", rightX, y, new Segmented<>(() -> Config.Reflex.values(), Config.Reflex::label, () -> Config.reflex,
                r -> { Config.reflex = r; Config.save(); })
                .optionTips(r -> switch (r) {
                    case OFF -> List.of(lit(L.t("Выключено", "Off")), lit(L.t("Кадры копятся в очереди драйвера.", "Frames queue up in the driver.")).withColor(DIM));
                    case ON -> List.of(lit(L.t("Низкая задержка", "Low latency")),
                            lit(L.t("Игра начинает кадр «точно вовремя»: очередь пустая,", "Frames start just in time: empty queue,")).withColor(DIM),
                            lit(L.t("FPS почти не меняется. Рекомендуется.", "FPS almost unchanged. Recommended.")).withColor(DIM));
                    case ULTRA -> List.of(lit(L.t("Минимальная задержка", "Minimum latency")),
                            lit(L.t("Ждёт полного окончания прошлого кадра.", "Waits for the previous frame to finish.")).withColor(DIM),
                            lit(L.t("Может снизить FPS на 5–15%.", "May cost 5–15% FPS.")).withColor(DIM));
                })
                .at(rightX + cx, y, cw, ctrlH), null);
        y += rowH + 2;
        cardX = rightX; cardY = y; cardW = colW; cardH = 56;
        y += cardH + 6;
        add(L.t("Оверлей", "Overlay"), rightX, y, new Segmented<>(() -> Config.Hud.values(), Config.Hud::label, () -> Config.hud,
                h -> { Config.hud = h; Config.save(); })
                .tip(L.t("Счётчик FPS, задержки и режима DLSS на экране.", "On-screen FPS, latency and DLSS info."))
                .at(rightX + cx, y, cw, ctrlH), null);
        y += rowH;
        add(L.t("Угол", "Corner"), rightX, y, new Selector<>(Config.Corner.values(), Config.Corner::label, () -> Config.hudCorner,
                v -> { Config.hudCorner = v; Config.save(); })
                .tip(L.t("Где показывать оверлей.", "Where the overlay is shown."))
                .activeWhen(() -> Config.hud != Config.Hud.OFF).at(rightX + cx, y, cw, ctrlH), () -> Config.hud == Config.Hud.OFF);
        y += rowH;
        add(L.t("Без DLSS", "DLSS off"), rightX, y, new Segmented<>(() -> Config.WhenOff.values(), Config.WhenOff::label, () -> Config.whenOff,
                v -> { Config.whenOff = v; SpDlss.settingsChanged(true); })
                .tip(L.t("Что делать, когда DLSS выключен:", "What to do while DLSS is off:"),
                        L.t("Родное — полное разрешение, FSR — апскейл RenderScale.", "Native = full resolution, FSR = RenderScale upscaler."))
                .at(rightX + cx, y, cw, ctrlH), null);
        y += rowH;
        add(L.t("Джиттер", "Jitter"), rightX, y, new Toggle(() -> Config.jitter, v -> { Config.jitter = v; SpDlss.settingsChanged(false); })
                .tip(L.t("Субпиксельный сдвиг камеры — даёт DLSS детали.", "Sub-pixel camera jitter — gives DLSS detail."),
                        L.t("Сглаживание (TAA) шейдерпака должно быть выключено.", "Shader-pack TAA must be off."))
                .activeWhen(() -> Config.enabled).at(rightX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Векторы", "Motion"), rightX, y, new Segmented<>(() -> new Integer[]{0, 1, 2},
                v -> v == 0 ? L.t("Выкл", "Off") : v == 1 ? L.t("Вкл", "On") : L.t("+Отр β", "+Refl β"),
                () -> !Config.motionVectors ? 0 : Config.reflectionMotion ? 2 : 1,
                v -> { Config.motionVectors = v > 0; Config.reflectionMotion = v == 2; SpDlss.settingsChanged(false); })
                .optionTips(v -> switch (v) {
                    case 0 -> List.of(lit(L.t("Без векторов движения", "No motion vectors")),
                            lit(L.t("Картинка мылится при повороте.", "Motion gets blurry.")).withColor(DIM));
                    case 1 -> List.of(lit(L.t("Векторы движения камеры", "Camera motion vectors")),
                            lit(L.t("Строятся из глубины сцены.", "Built from the scene depth.")).withColor(DIM));
                    default -> List.of(lit(L.t("Векторы + отражения (эксперимент)", "Vectors + reflections (experimental)")),
                            lit(L.t("Отражения в ровной воде и стекле получают свои векторы,", "Reflections in flat water and glass get their own vectors,")).withColor(DIM),
                            lit(L.t("где отражение смешано с дном — DLSS меньше тянет старые кадры.", "where they mix with the bottom DLSS leans less on history.")).withColor(DIM),
                            lit(L.t("Меньше «плывущих» отражений, возможна лёгкая рябь.", "Less smearing of reflections, maybe slight shimmer.")).withColor(DIM));
                })
                .activeWhen(() -> Config.enabled).at(rightX + cx, y, cw, ctrlH), () -> !Config.enabled);
        y += rowH;
        add(L.t("Генерация", "Frame Gen"), rightX, y, new Segmented<>(() -> new Integer[]{0, 1, 2, 3},
                v -> v == 0 ? L.t("Выкл", "Off") : (v + 1) + "x",
                () -> Config.frameGen ? Math.min(3, Config.fgFrames) : 0,
                v -> {
                    Config.frameGen = v > 0;
                    if (v > 0) Config.fgFrames = v;
                    dev.spdlss.FrameGen.settingsChanged();
                    Config.save();
                })
                .optionTips(v -> v == 0
                        ? List.of(lit(L.t("Генерация кадров выключена", "Frame generation off")))
                        : List.of(lit("DLSS Frame Generation " + (v + 1) + "x"),
                        lit(L.t("Нейросеть NVIDIA дорисовывает " + v + (v == 1 ? " кадр" : " кадра") + " между настоящими.",
                                "NVIDIA's network inserts " + v + " frame" + (v == 1 ? "" : "s") + " between real ones.")).withColor(DIM),
                        lit(L.t("Нужен включённый DLSS. Задержка ввода немного растёт.", "Needs DLSS on. Adds a little input latency.")).withColor(DIM),
                        lit(L.t("RTX 30 — через opendlssg. 3x/4x — если GPU позволяет.", "RTX 30 via opendlssg. 3x/4x if the GPU allows it.")).withColor(DIM),
                        lit(L.t("Если не заработало — перезапустите игру.", "If it does not start, restart the game.")).withColor(DIM)))
                .activeWhen(() -> Config.enabled).at(rightX + cx, y, cw, ctrlH), () -> !Config.enabled);
        fgStatusY = y + rowH;
        }

        // ---------------------------------------------------------- footer
        int fy = py + ph - 26;
        widgets.add(new Button(() -> L.t("Готово", "Done"), this::onClose, true).at(px + pw - 12 - 80, fy, 80, 16));
        widgets.add(new Button(() -> L.t("По умолчанию", "Defaults"), () -> { Config.resetDefaults(); SpDlss.settingsChanged(true); }, false)
                .at(px + 12, fy, 92, 16));
        widgets.add(new Button(() -> page == 1 ? L.t("← Назад", "← Back") : "DLSS 5 β", () -> { page = 1 - page; rebuildWidgets(); }, false)
                .tip(L.t("Экспериментальный DLSS 5 (нейрорендеринг).", "Experimental DLSS 5 (neural rendering)."),
                        L.t("Нужен ваш собственный файл nvngx_dlssnr.dll.", "Needs your own nvngx_dlssnr.dll."))
                .at(px + 12 + 92 + 6, fy, 72, 16));

        // ---------------------------------------------------------- header: language
        widgets.add(new Segmented<>(() -> new Config.Lang[]{Config.Lang.RU, Config.Lang.EN}, l -> l == Config.Lang.RU ? "RU" : "EN",
                () -> L.ru() ? Config.Lang.RU : Config.Lang.EN,
                l -> {
                    // picking the game's own language goes back to "follow the game"
                    Config.language = (l == Config.Lang.RU) == L.gameRu() ? Config.Lang.AUTO : l;
                    Config.save();
                    rebuildWidgets();
                })
                .tip(L.t("Язык меню и оверлея.", "Menu and overlay language."),
                        L.t("Совпадает с языком игры — следует за ним.", "Matching the game language follows it."))
                .at(langX(), py + 13, LANG_W, 14));
    }

    // ================================================================== DLSS 5 page
    private int page;
    private int nrInfoY;

    private static boolean nrUsable() { return Config.enabled && dev.spdlss.NeuralRender.filePresent(); }
    private static boolean nrOn() { return nrUsable() && Config.nrEnabled; }

    private void buildNeuralPage(int cx, int cw, int rowH, int ctrlH) {
        int y = bodyY + 16;
        add("DLSS 5", leftX, y, new Toggle(() -> Config.nrEnabled, v -> { Config.nrEnabled = v; dev.spdlss.NeuralRender.retry(); Config.save(); })
                .tip(L.t("Нейрорендеринг NVIDIA DLSS 5 (эксперимент).", "NVIDIA DLSS 5 neural rendering (experimental)."),
                        L.t("Нейросеть перерисовывает свет и материалы кадра.", "A network redraws the lighting and materials of the frame."),
                        L.t("Файл nvngx_dlssnr.dll в мод не входит:", "nvngx_dlssnr.dll is not part of the mod:"),
                        L.t("положите свой в папку spdlss игры.", "put your own into the game's spdlss folder."),
                        L.t("Нужен включённый DLSS.", "Needs DLSS on."))
                .activeWhen(SpDlssScreen::nrUsable).at(leftX + cx, y, cw, ctrlH), () -> !nrUsable());
        y += rowH;
        add(L.t("Этап", "Stage"), leftX, y, new Segmented<>(() -> new Integer[]{1, 2},
                v -> v == 1 ? L.t("До DLSS", "Before") : L.t("После DLSS", "After"), () -> Config.nrStage,
                v -> { Config.nrStage = v; dev.spdlss.NeuralRender.retry(); Config.save(); })
                .optionTips(v -> v == 1
                        ? List.of(lit(L.t("До апскейла (быстрее)", "Before upscaling (faster)")),
                        lit(L.t("Мир → DLSS 5 → DLSS → интерфейс → генерация.", "World → DLSS 5 → DLSS → HUD → frame gen.")).withColor(DIM),
                        lit(L.t("Работает в разрешении рендера: пикселей меньше.", "Runs at render resolution: fewer pixels.")).withColor(DIM),
                        lit(L.t("DLSS потом сглаживает его мерцание.", "DLSS then smooths out its flicker.")).withColor(DIM))
                        : List.of(lit(L.t("После апскейла (как у NVIDIA)", "After upscaling (NVIDIA's order)")),
                        lit(L.t("Мир → DLSS → DLSS 5 → интерфейс → генерация.", "World → DLSS → DLSS 5 → HUD → frame gen.")).withColor(DIM),
                        lit(L.t("Лучшее качество, но в полном разрешении экрана —", "Best quality, but at full screen resolution —")).withColor(DIM),
                        lit(L.t("заметно дороже.", "noticeably more expensive.")).withColor(DIM)))
                .activeWhen(SpDlssScreen::nrOn).at(leftX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        add(L.t("Прогоны", "Passes"), leftX, y, new Segmented<>(() -> new Integer[]{1, 2, 3}, String::valueOf, () -> Config.nrPasses,
                v -> { Config.nrPasses = v; Config.save(); })
                .optionTips(v -> List.of(lit(v == 1 ? L.t("Один проход", "One pass") : L.t(v + " прохода подряд", v + " passes in a row")),
                        lit(v == 1 ? L.t("Обычный режим.", "The normal mode.")
                                : L.t("Каждый проход усиливает эффект. Цена растёт в " + v + " раза.",
                                "Each pass strengthens the effect. Costs " + v + "x.")).withColor(DIM)))
                .activeWhen(SpDlssScreen::nrOn).at(leftX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        add(L.t("Стиль", "Style"), leftX, y, new Segmented<>(() -> new Integer[]{0, 1, 2},
                v -> switch (v) { case 0 -> L.t("Обычн.", "Default"); case 1 -> L.t("Естеств.", "Natural"); default -> L.t("Кино", "Cinema"); },
                () -> Config.nrStyle, v -> { Config.nrStyle = v; Config.save(); })
                .optionTips(v -> List.of(lit(switch (v) {
                            case 0 -> L.t("Обычный", "Default");
                            case 1 -> L.t("Естественный", "Natural");
                            default -> L.t("Кинематографичный", "Cinematic");
                        }),
                        lit(L.t("Стиль нейросети. Все стоят одинаково.", "The network's look. All cost the same.")).withColor(DIM)))
                .activeWhen(SpDlssScreen::nrOn).at(leftX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        add(L.t("Сеть", "Network"), leftX, y, new Segmented<>(() -> new Integer[]{0, 1, 2},
                v -> switch (v) { case 0 -> L.t("Авто", "Auto"); case 1 -> L.t("Большая", "Large"); default -> L.t("Малая", "Small"); },
                () -> Config.nrNetwork, v -> { Config.nrNetwork = v; Config.save(); })
                .optionTips(v -> List.of(lit(switch (v) {
                            case 0 -> L.t("Выбор файла DLSS 5", "The runtime's choice");
                            case 1 -> L.t("Большая сеть: качество", "Large network: quality");
                            default -> L.t("Малая сеть: быстрее", "Small network: faster");
                        }),
                        lit(L.t("Смена пересоздаёт DLSS 5 (короткая заминка).", "Switching recreates DLSS 5 (a short hitch).")).withColor(DIM)))
                .activeWhen(SpDlssScreen::nrOn).at(leftX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        add(L.t("Сила", "Intensity"), leftX, y, new Slider(0, 1, 0.05, () -> Config.nrIntensity,
                v -> Config.nrIntensity = (float) v, v -> Math.round(v * 100) + "%").onRelease(Config::save)
                .tip(L.t("Насколько сильно DLSS 5 меняет картинку.", "How strongly DLSS 5 changes the image."),
                        L.t("0% — почти исходный кадр.", "0% = close to the original frame."))
                .activeWhen(SpDlssScreen::nrOn).at(leftX + cx, y, cw, ctrlH), () -> !nrOn());

        y = bodyY + 16;
        add(L.t("Тон", "Tone"), rightX, y, new Slider(0, 2, 0.05, () -> Config.nrTone,
                v -> Config.nrTone = (float) v, v -> Math.round(v * 100) + "%").onRelease(Config::save)
                .tip(L.t("Сила изменения освещения и цвета.", "How much lighting and colour change."), L.t("100% — по умолчанию.", "100% = default."))
                .activeWhen(SpDlssScreen::nrOn).at(rightX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        add(L.t("Структура", "Structure"), rightX, y, new Slider(0, 2, 0.05, () -> Config.nrStructure,
                v -> Config.nrStructure = (float) v, v -> Math.round(v * 100) + "%").onRelease(Config::save)
                .tip(L.t("Сила изменения деталей и материалов.", "How much detail and materials change."), L.t("100% — по умолчанию.", "100% = default."))
                .activeWhen(SpDlssScreen::nrOn).at(rightX + cx, y, cw, ctrlH), () -> !nrOn());
        y += rowH;
        widgets.add(new Button(() -> L.t("Быстрый режим (для генерации)", "Fast mode (for frame gen)"),
                () -> { dev.spdlss.NeuralRender.applyFastPreset(); Config.save(); rebuildWidgets(); }, false)
                .at(rightX, y, colW, ctrlH));
        nrInfoY = y + rowH + 4;
    }

    private void drawNeuralInfo(GuiGraphicsExtractor c) {
        int x = rightX, y = nrInfoY, w = colW;
        fadeLine(c, x, y, w, 0x40FFFFFF);
        y += 6;
        boolean file = dev.spdlss.NeuralRender.filePresent();
        String rt = dev.spdlss.NeuralRender.runtimeVersion;
        text(c, file ? L.t("Файл найден", "Runtime found") + (rt.isEmpty() || rt.equals("-") ? "" : "  ·  " + rt)
                : L.t("Файла нет", "No runtime file"), x, y, file ? ACCENT_HI : WARN);
        y += 12;
        float s = 0.75f;
        if (!file) {
            for (String line : new String[]{
                    L.t("Положите nvngx_dlssnr.dll в папку:", "Put nvngx_dlssnr.dll into:"),
                    ".minecraft/spdlss/",
                    L.t("Файл не входит в мод, его ищете сами.", "It is not part of the mod; get it yourself."),
                    L.t("Оригинал работает только на RTX 50.", "The original runs on RTX 50 only."),
                    L.t("RTX 20–40: нужна пропатченная версия.", "RTX 20–40: needs a patched build."),
                    L.t("Файл подхватится сам, перезапуск не нужен.", "Picked up automatically, no restart.")}) {
                small(c, ellipsizeSmall(line, w, s), x, y, line.startsWith(".") ? TEXT : DIM, s);
                y += 9;
            }
            return;
        }
        String st = dev.spdlss.NeuralRender.status;
        int col = FAINT;
        if (!Config.enabled) { st = L.t("Включите DLSS: DLSS 5 работает вместе с ним.", "Turn DLSS on: DLSS 5 runs with it."); col = WARN; }
        else if (!Config.nrEnabled) st = L.t("Выключен.", "Off.");
        else if (dev.spdlss.NeuralRender.activeLastFrame) {
            double g = dev.spdlss.NeuralRender.gpuMs, f = dev.spdlss.NeuralRender.frameMs;
            st = g > 0
                    ? String.format(Locale.ROOT, L.t("Работает: %.0f мс GPU, кадр %.0f мс (%.0f FPS)", "Active: %.0f ms GPU, frame %.0f ms (%.0f FPS)"),
                        g, f, f > 0 ? 1000.0 / f : 0)
                    : String.format(Locale.ROOT, L.t("Работает: %.2f мс CPU на кадр", "Active: %.2f ms CPU per frame"), dev.spdlss.NeuralRender.cpuMs);
            col = ACCENT;
        }
        else if (dev.spdlss.NeuralRender.loadFailed() || st.contains("failed") || st.contains("cannot")) col = BAD;
        else if (st.isEmpty()) st = L.t("Загрузится при следующем кадре…", "Loads on the next frame…");
        small(c, ellipsizeSmall(st, w, s), x, y, col, s);
        y += 9;
        if (dev.spdlss.NeuralRender.vramOverBudget()) {
            small(c, ellipsizeSmall(String.format(Locale.ROOT, L.t("Видеопамять переполнена: %d / %d МБ — всё медленнее в разы.", "VRAM over budget: %d / %d MB, everything slows down."),
                    dev.spdlss.NeuralRender.vramUsedMb, dev.spdlss.NeuralRender.vramBudgetMb), w, s), x, y, BAD, s);
            y += 9;
        }
        if (dev.spdlss.NeuralRender.tooSlowForFrameGen()) {
            small(c, ellipsizeSmall(L.t("Генерация простаивает: кадр дольше 100 мс.", "Frame gen idles: a frame takes over 100 ms."), w, s), x, y, WARN, s);
            y += 9;
            small(c, ellipsizeSmall(L.t("Нажмите «Быстрый режим» выше.", "Press \"Fast mode\" above."), w, s), x, y, WARN, s);
            y += 9;
        }
        y += 3;
        small(c, L.t("Порядок обработки кадра:", "Frame pipeline:"), x, y, DIM, s);
        y += 9;
        String fg = Config.frameGen ? L.t(" → генерация", " → frame gen") : "";
        String order = Config.nrStage == 1
                ? L.t("мир → DLSS 5 → DLSS → интерфейс", "world → DLSS 5 → DLSS → HUD") + fg
                : L.t("мир → DLSS → DLSS 5 → интерфейс", "world → DLSS → DLSS 5 → HUD") + fg;
        small(c, ellipsizeSmall(order, w, s), x, y, TEXT, s);
        y += 9;
        if (Config.frameGen) {
            small(c, ellipsizeSmall(L.t("Генерация получает уже обработанный кадр.", "Frame gen gets the processed frame."), w, s), x, y, FAINT, s);
            y += 9;
        }
        if (dev.spdlss.NeuralRender.loadFailed())
            small(c, ellipsizeSmall(L.t("Новая попытка загрузки — после перезапуска игры.", "Another load attempt after a game restart."), w, s), x, y, FAINT, s);
    }

    private static final int LANG_W = 52;

    private int langX() { return px + pw - 14 - LANG_W; }

    private void add(String label, int x, int y, W w, java.util.function.BooleanSupplier dim) {
        widgets.add(w);
        rows.add(new Row(label, x, y, w, dim == null ? () -> false : dim));
    }

    private static Integer[] presetOptions() {
        Config.Model m = Config.model;
        Integer[] o = new Integer[m.presets.length + 1];
        o[0] = 0;
        for (int i = 0; i < m.presets.length; i++) o[i + 1] = m.presets[i];
        return o;
    }

    private static String presetTitle(int p) {
        if (p == 0) return L.t("Рекомендуемый для модели", "Model default") + " (" + Config.presetLetter(Config.model.defaultPreset) + ")";
        return L.t("Пресет ", "Preset ") + Config.presetLetter(p);
    }

    private static String presetHint(int p) {
        if (p == 0) p = Config.model.defaultPreset;
        return switch (p) {
            case 5 -> L.t("CNN, качество/баланс/производительность", "CNN, quality/balanced/performance");
            case 6 -> L.t("CNN, ультра-производительность и DLAA", "CNN, ultra performance and DLAA");
            case 10 -> L.t("Transformer, вариант J (чуть резче, больше шума)", "Transformer, J (sharper, a bit noisier)");
            case 11 -> L.t("Transformer, основной (K)", "Transformer, main (K)");
            case 12 -> L.t("Transformer 2, для ультра-производительности (L)", "Transformer 2, for ultra performance (L)");
            case 13 -> L.t("Transformer 2, основной (M)", "Transformer 2, main (M)");
            default -> "";
        };
    }

    // ================================================================== rendering
    @Override
    public void extractBackground(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float delta) {
        // no blur: the world stays visible so quality changes can be seen live
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor c, int mouseX, int mouseY, float delta) {
        long now = System.nanoTime();
        float dt = lastNanos == 0 ? 0.016f : Math.min(0.1f, (now - lastNanos) / 1e9f);
        lastNanos = now;
        // open: springs up from 94% with a hint of overshoot; close: a quick, damped shrink and fade
        float t = open.step(closing ? 0f : 1f, dt, closing ? 0.24f : 0.42f, closing ? 1f : 0.78f);
        if (closing && t < 0.03f) { finishClose(); return; }
        float vis = Math.max(0f, Math.min(1f, t));
        sc = 0.94f + 0.06f * t;
        float cx = px + pw / 2f, cy = py + ph / 2f;
        double mxd = cx + (mouseX - cx) / sc, myd = cy + (mouseY - cy) / sc;
        int mx = (int) Math.floor(mxd), my = (int) Math.floor(myd);

        // soft shade, darker at the bottom; the world stays sharp behind the glass
        boolean refr = liquid();
        if (refr) dev.spdlss.GlassFx.dimBackdrop(0.38f * vis);
        else c.fillGradient(0, 0, width, height, alpha(0x28000000, vis), alpha(0x68000000, vis));
        Ui.opacity = vis;
        var m = c.pose();
        m.pushMatrix();
        m.translate(cx, cy);
        m.scale(sc, sc);
        m.translate(-cx, -cy);

        // main glass panel
        float R = 12f;
        int cardTop = bodyY - 4, cardBot = py + ph - 34;
        if (refr) {
            R = 16f;
            lens(c, px, py, pw, ph, R, panelGlass());
            for (int sx : new int[]{leftX, rightX}) lens(c, sx - 8, cardTop, colW + 16, cardBot - cardTop, 10f, cardGlass());
            drawHeader(c);
        } else {
            shadow(c, px, py, pw, ph, R);
            glass(c, px, py, pw, ph, R, PANEL_TOP, PANEL_BOT, 0f);
            rr(c, px + 0.5f, py + 0.5f, pw - 1f, 46f, R - 0.5f, 0x10FFFFFF, 0x00FFFFFF);
            fadeLine(c, px + pw * 0.2f, py, pw * 0.6f, ACCENT_HI);
            drawHeader(c);
            // section cards
            for (int sx : new int[]{leftX, rightX}) glass(c, sx - 8, cardTop, colW + 16, cardBot - cardTop, 8f, CARD_TOP, CARD_BOT, 0.5f);
        }
        if (page == 1) {
            sectionTitle(c, L.t("DLSS 5 · НЕЙРОРЕНДЕРИНГ β", "DLSS 5 · NEURAL RENDERING β"), leftX, bodyY + 2);
            sectionTitle(c, L.t("ТОН И СОСТОЯНИЕ", "TONE & STATUS"), rightX, bodyY + 2);
        } else {
            sectionTitle(c, L.t("ИЗОБРАЖЕНИЕ", "IMAGE"), leftX, bodyY + 2);
            sectionTitle(c, L.t("ЗАДЕРЖКА И ОТОБРАЖЕНИЕ", "LATENCY & DISPLAY"), rightX, bodyY + 2);
        }

        for (Row r : rows) textMid(c, r.label(), r.x(), r.y() + r.w().h / 2f, r.dim().getAsBoolean() ? FAINT : DIM);
        for (W w : widgets) { w.tick(mxd, myd, dt); w.render(c, mx, my, dt); }
        if (page == 1) drawNeuralInfo(c);
        else {
            drawImageInfo(c);
            drawLatencyCard(c, dt);
        }
        drawFooterInfo(c);
        m.popMatrix();
        Ui.opacity = 1f;

        // tooltip after a short hover (not while the panel is still moving)
        W h = null;
        for (W w : widgets) if (w.over(mxd, myd)) h = w;
        if (h != hoverW) { hoverW = h; hoverSince = now; }
        if (h != null && pressed == null && !closing && vis > 0.98f && now - hoverSince > 350_000_000L) {
            List<Component> tip = h instanceof Segmented<?> s ? s.hoverTip(mxd, myd) : h.tooltip != null ? h.tooltip.get() : null;
            if (tip != null && !tip.isEmpty()) c.setComponentTooltipForNextFrame(font, tip, mouseX, mouseY);
        }
    }

    private double toPanelX(double x) { float cx = px + pw / 2f; return cx + (x - cx) / sc; }
    private double toPanelY(double y) { float cy = py + ph / 2f; return cy + (y - cy) / sc; }

    private void sectionTitle(GuiGraphicsExtractor c, String s, int x, int y) {
        rr(c, x, y + 1.25f, 2f, 4.5f, 1f, ACCENT_HI, ACCENT_LO);
        small(c, s, x + 5, y + 1, mix(ACCENT_HI, TEXT, 0.35f), 0.75f);
    }

    private void drawHeader(GuiGraphicsExtractor c) {
        int hx = px + 14, hy = py + 11;
        // badge: the SP-DLSS icon with a soft green halo
        glow(c, hx + 2, hy, 18, 18, 6f, ACCENT, 2.5f);
        icon(c, hx, hy - 2, 22);
        int tx = hx + 29;
        text(c, "SP-DLSS", tx, hy, TEXT);
        small(c, "v" + SpDlss.VERSION, tx + width("SP-DLSS") + 5, hy + 1.5f, FAINT, 0.75f);
        String gpu = SpDlss.gpuName.equals("?") ? "NVIDIA" : SpDlss.gpuName;
        String ver = SpDlss.dlssVersion.equals("?") || SpDlss.dlssVersion.equals("-") ? "" : "  ·  DLSS " + SpDlss.dlssVersion + "  ·  " + sourceName(SpDlss.dlssSource);

        String state; int col;
        if (!Config.enabled) { state = L.t("выключен", "off"); col = DIM; }
        else if (SpDlss.isActive()) { state = L.t("DLSS работает", "DLSS active"); col = ACCENT_HI; }
        else if (SpDlss.initAttempted() && !SpDlss.isAvailable()) { state = L.t("недоступен", "unavailable"); col = BAD; }
        else { state = L.t("ожидание кадра", "waiting"); col = WARN; }
        int sw = width(state) + 20;
        int sx = langX() - 6 - sw, sy = hy + 1;      // centred on the icon, like the language switch
        glass(c, sx, sy, sw, 16, 8f, alpha(col, 0.16f), alpha(col, 0.06f), 0.5f);
        glow(c, sx + 7, sy + 6, 4, 4, 2f, col, 1.8f);
        rr(c, sx + 7, sy + 6, 4, 4, 2f, col, col);
        textMid(c, state, sx + 14, sy + 8, col);

        small(c, ellipsizeSmall(gpu + ver, sx - tx - 8, 0.75f), tx, hy + 12, DIM, 0.75f);
    }

    private static String sourceName(String s) {
        return switch (s) {
            case "NVIDIA driver (OTA)" -> L.t("из драйвера NVIDIA", "from NVIDIA driver");
            case "NVIDIA driver" -> L.t("драйвер NVIDIA", "NVIDIA driver");
            case "override" -> L.t("свой файл", "custom file");
            case "cache" -> L.t("кэш", "cache");
            default -> s;
        };
    }

    private void drawImageInfo(GuiGraphicsExtractor c) {
        int y = bodyY + 16 + 18 * 7 + 3;
        fadeLine(c, leftX, y, colW, 0x40FFFFFF);
        y += 6;
        String res;
        if (SpDlss.isActive()) {
            res = SpDlss.renderWidth() + "×" + SpDlss.renderHeight() + "  →  " + SpDlss.outputWidth() + "×" + SpDlss.outputHeight();
        } else {
            var win = minecraft.getWindow();
            int fw = win.getWidth(), fh = win.getHeight();
            float s = RenderScaleBridge.present() ? RenderScaleBridge.scale() : 1f;
            res = Math.round(fw * s) + "×" + Math.round(fh * s) + "  →  " + fw + "×" + fh;
        }
        text(c, res, leftX, y, TEXT);
        y += 12;
        int req = Config.effectivePreset();
        int act = SpDlss.activePreset;
        String model = Config.model.fullName();
        String p = L.t("пресет ", "preset ") + (act > 0 ? Config.presetLetter(act) : Config.presetLetter(req));
        small(c, ellipsizeSmall(model + "  ·  " + p, colW, 0.75f), leftX, y, DIM, 0.75f);
        y += 9;
        String note;
        int noteCol = FAINT;
        if (!SpDlss.presetNote.isEmpty()) { note = SpDlss.presetNote + L.t(" — DLSS выбрал ", " — DLSS chose ") + Config.presetLetter(act); noteCol = WARN; }
        else if (act > 0 && req > 0 && act != req) { note = L.t("драйвер заменил пресет на ", "driver overrides preset to ") + Config.presetLetter(act); noteCol = WARN; }
        else if (SpDlss.isActive()) note = String.format(Locale.ROOT, L.t("DLSS: %.2f мс CPU на кадр", "DLSS: %.2f ms CPU per frame"), SpDlss.evalMsAvg);
        else if (SpDlss.initAttempted() && !SpDlss.isAvailable()) { note = ellipsizeSmall(SpDlss.status, colW, 0.75f); noteCol = BAD; }
        else note = "";
        small(c, ellipsizeSmall(note, colW, 0.75f), leftX, y, noteCol, 0.75f);
        y += 9;
        String sh; int shCol = FAINT;
        if (dev.spdlss.ShaderTweaks.pending()) { sh = L.t("шейдер перезагружается…", "reloading shader pack…"); shCol = WARN; }
        else if (!dev.spdlss.ShaderTweaks.changed().isEmpty()) sh = L.t("в шейдере выкл.: ", "off in shader: ") + String.join(", ", dev.spdlss.ShaderTweaks.changed());
        else sh = "";
        small(c, ellipsizeSmall(sh, colW, 0.75f), leftX, y, shCol, 0.75f);
    }

    private void drawLatencyCard(GuiGraphicsExtractor c, float dt) {
        if (liquid()) lens(c, cardX, cardY, cardW, cardH, 9f, wellGlass().level(dev.spdlss.GlassFx.LEVEL_CONTROL));
        else {
            rr(c, cardX, cardY, cardW, cardH, 7f, WELL, 0x28000000);
            ring(c, cardX, cardY, cardW, cardH, 7f, 0x0CFFFFFF, 0x26FFFFFF);
        }
        boolean ok = LowLatency.isWorking();
        float shownMs = ok ? latShown.step((float) LowLatency.latencyMs, dt, 0.5f, 1f) : 0f;   // the number glides instead of jumping
        String big = ok ? String.format(Locale.ROOT, "%.1f", shownMs) : "—";
        big(c, big, cardX + 8, cardY + 7, ok ? latencyColor(LowLatency.latencyMs) : DIM);
        int bw = bigWidth(big);
        text(c, L.t("мс", "ms"), cardX + 11 + bw, cardY + 14, DIM);
        small(c, L.t("ввод → кадр готов", "input → frame ready"), cardX + 8, cardY + 28, DIM, 0.75f);
        fadeLine(c, cardX + 6, cardY + cardH - 15, cardW - 12, 0x30FFFFFF);
        String sub;
        if (!ok) sub = L.t("нет данных", "no data");
        else {
            sub = String.format(Locale.ROOT, L.t("p95 %.1f мс   %d FPS   GPU %.1f мс", "p95 %.1f ms   %d FPS   GPU %.1f ms"),
                    LowLatency.latencyP95Ms, minecraft.getFps(), LowLatency.gpuMs);
            if (LowLatency.sleepMs > 0.05) sub += String.format(Locale.ROOT, L.t("   ожидание %.1f", "   wait %.1f"), LowLatency.sleepMs);
        }
        small(c, ellipsizeSmall(sub, cardW - 16, 0.7f), cardX + 8, cardY + cardH - 10, FAINT, 0.7f);

        // graph (right part of the card)
        int gx = cardX + Math.max(cardW / 2, 78), gy = cardY + 13, gw = cardW - (gx - cardX) - 8, gh = cardH - 30;
        if (gw < 30) return;
        c.fill(gx, gy + gh, gx + gw, gy + gh + 1, ga(LINE));
        for (int k = 1; k < 4; k++) c.fill(gx, gy + gh * k / 4, gx + gw, gy + gh * k / 4 + 1, ga(0x08FFFFFF));
        float max = 10f;
        float[] lat = LowLatency.histLatency, fr = LowLatency.histFrame;
        int n = lat.length, pos = LowLatency.histPos;
        for (int i = 0; i < n; i++) max = Math.max(max, lat[i]);
        max = (float) Math.ceil(max / 10f) * 10f;
        int samples = Math.min(gw, n);
        for (int i = 0; i < samples; i++) {
            int idx = Math.floorMod(pos - samples + i, n);
            float l = lat[idx], f = fr[idx];
            int x = gx + gw - samples + i;
            if (f > 0) {
                int fh = Math.min(gh, Math.round(f / max * gh));
                c.fill(x, gy + gh - fh, x + 1, gy + gh - fh + 1, ga(0x804FA3FF));
            }
            if (l > 0) {
                int lh = Math.min(gh, Math.round(l / max * gh));
                c.fillGradient(x, gy + gh - lh, x + 1, gy + gh, ga(0x5076B900), ga(0x0476B900));
                c.fill(x, gy + gh - lh, x + 1, gy + gh - lh + 1, ga(ACCENT_HI));
            }
        }
        String scaleLabel = Math.round(max) + L.t(" мс", " ms");
        small(c, scaleLabel, gx + gw - smallWidth(scaleLabel, 0.6f), cardY + 4, FAINT, 0.6f);
    }

    private static int latencyColor(double ms) {
        if (ms < 25) return ACCENT;
        if (ms < 45) return WARN;
        return BAD;
    }

    private int fgStatusY;

    private void drawFrameGenStatus(GuiGraphicsExtractor c) {
        if (!Config.frameGen) return;
        String s; int col = FAINT;
        if (dev.spdlss.FrameGen.presenting()) {
            int n = dev.spdlss.FrameGen.presentedPerFrame;
            s = n > 1 ? String.format(Locale.ROOT, L.t("генерация работает: %dx", "frame gen active: %dx"), n)
                    : L.t("генерация: пауза (меню)", "frame gen: paused (menu)");
            col = n > 1 ? ACCENT : FAINT;
        } else if (dev.spdlss.FrameGen.initFailed()) { s = dev.spdlss.FrameGen.status; col = BAD; }
        else if (!SpDlss.isActive()) s = L.t("генерация ждёт DLSS", "frame gen waits for DLSS");
        else s = dev.spdlss.FrameGen.status;
        small(c, ellipsizeSmall(s, colW, 0.75f), rightX, fgStatusY, col, 0.75f);
    }

    private void drawFooterInfo(GuiGraphicsExtractor c) {
        if (page == 0) drawFrameGenStatus(c);
        String hint = L.t("F6 — меню · F7 — вкл/выкл · F8 — режим", "F6 menu · F7 on/off · F8 mode");
        float s = 0.75f;
        // centred in the gap between the left buttons and "Done"
        float left = px + 12 + 92 + 6 + 72, right = px + pw - 12 - 80;
        hint = ellipsizeSmall(hint, (int) (right - left) - 8, s);
        int w = smallWidth(hint, s);
        smallMid(c, hint, (left + right) / 2f - w / 2f, py + ph - 18, FAINT, s);
    }

    // ================================================================== input
    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        if (closing) return true;
        if (click.button() != InputConstants.MOUSE_BUTTON_LEFT) return super.mouseClicked(click, doubled);
        double x = toPanelX(click.x()), y = toPanelY(click.y());
        for (W w : widgets) {
            if (w.over(x, y) && w.mouseDown(x, y)) { pressed = w; w.down = true; return true; }
        }
        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent click, double dx, double dy) {
        if (pressed != null) {
            double x = toPanelX(click.x()), y = toPanelY(click.y());
            pressed.down = pressed.over(x, y) || pressed instanceof Slider;
            pressed.mouseDrag(x, y);
            return true;
        }
        return super.mouseDragged(click, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent click) {
        if (pressed != null) {
            W w = pressed;
            pressed = null;
            w.down = false;
            // like iOS: letting go outside the control cancels the tap
            w.upInside = w.over(toPanelX(click.x()), toPanelY(click.y()));
            w.mouseUp();
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double h, double v) {
        if (closing) return true;
        double x = toPanelX(mx), y = toPanelY(my);
        for (W w : widgets) if (w.over(x, y) && w.scroll(x, y, v)) return true;
        return super.mouseScrolled(mx, my, h, v);
    }

    @Override
    public boolean keyPressed(KeyEvent key) {
        if (key.key() == InputConstants.KEY_F6) { onClose(); return true; }
        return super.keyPressed(key);
    }

    @Override
    public boolean isPauseScreen() { return false; }

    /** Starts the closing animation; the screen is left once it has played. */
    @Override
    public void onClose() {
        if (closing) return;
        closing = true;
        pressed = null;
        Config.save();
    }

    private void finishClose() {
        Ui.opacity = 1f;
        minecraft.gui.setScreen(parent);
    }
}
