package dev.spdlss;

import com.mojang.blaze3d.platform.InputConstants;
import dev.spdlss.ui.SpDlssScreen;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/** F6: settings screen. F7: DLSS on/off. F8: cycle quality mode. */
final class SpDlssKeys {
    private static final Config.Quality[] CYCLE = {
            Config.Quality.DLAA, Config.Quality.QUALITY, Config.Quality.BALANCED, Config.Quality.PERFORMANCE, Config.Quality.ULTRA_PERFORMANCE};

    static void register() {
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("spdlss", "main"));
        KeyMapping menu = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.spdlss.menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F6, cat));
        KeyMapping toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.spdlss.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F7, cat));
        KeyMapping cycle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.spdlss.cycle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, cat));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (menu.consumeClick()) {
                if (mc.gui.screen() == null) mc.gui.setScreen(new SpDlssScreen(null));
            }
            while (toggle.consumeClick()) {
                Config.enabled = !Config.enabled;
                SpDlss.settingsChanged(true);
                say(mc, Config.enabled
                        ? "DLSS: " + L.t("ВКЛ", "ON") + " — " + Config.quality.label()
                        : "DLSS: " + L.t("ВЫКЛ", "OFF") + " (" + Config.whenOff.label() + ")");
            }
            while (cycle.consumeClick()) {
                int i = 0;
                for (int k = 0; k < CYCLE.length; k++) if (CYCLE[k] == Config.quality) i = k;
                Config.quality = CYCLE[(i + 1) % CYCLE.length];
                SpDlss.settingsChanged(true);
                say(mc, "DLSS: " + Config.quality.label() + " (" + Math.round(Config.targetScale() * 100) + "%)"
                        + (Config.enabled ? "" : L.t(" — DLSS выключен (F7)", " — DLSS is off (F7)")));
            }
        });
    }

    private static void say(Minecraft mc, String s) {
        if (mc.gui != null) mc.gui.hud.setOverlayMessage(Component.literal(s), false);
    }
}
