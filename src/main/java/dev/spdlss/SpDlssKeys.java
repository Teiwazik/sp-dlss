package dev.spdlss;

import dev.spdlss.ui.SpDlssScreen;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

/** F6: settings screen. F7: DLSS on/off. F8: cycle quality mode. */
final class SpDlssKeys {
    private static final Config.Quality[] CYCLE = {
            Config.Quality.DLAA, Config.Quality.QUALITY, Config.Quality.BALANCED, Config.Quality.PERFORMANCE, Config.Quality.ULTRA_PERFORMANCE};

    static void register() {
        KeyBinding.Category cat = KeyBinding.Category.create(Identifier.of("spdlss", "main"));
        KeyBinding menu = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.spdlss.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F6, cat));
        KeyBinding toggle = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.spdlss.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F7, cat));
        KeyBinding cycle = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.spdlss.cycle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F8, cat));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (menu.wasPressed()) {
                if (mc.currentScreen == null) mc.setScreen(new SpDlssScreen(null));
            }
            while (toggle.wasPressed()) {
                Config.enabled = !Config.enabled;
                SpDlss.settingsChanged(true);
                say(mc, Config.enabled
                        ? "DLSS: " + L.t("ВКЛ", "ON") + " — " + Config.quality.label()
                        : "DLSS: " + L.t("ВЫКЛ", "OFF") + " (" + Config.whenOff.label() + ")");
            }
            while (cycle.wasPressed()) {
                int i = 0;
                for (int k = 0; k < CYCLE.length; k++) if (CYCLE[k] == Config.quality) i = k;
                Config.quality = CYCLE[(i + 1) % CYCLE.length];
                SpDlss.settingsChanged(true);
                say(mc, "DLSS: " + Config.quality.label() + " (" + Math.round(Config.targetScale() * 100) + "%)"
                        + (Config.enabled ? "" : L.t(" — DLSS выключен (F7)", " — DLSS is off (F7)")));
            }
        });
    }

    private static void say(MinecraftClient mc, String s) {
        if (mc.inGameHud != null) mc.inGameHud.setOverlayMessage(Text.literal(s), false);
    }
}
