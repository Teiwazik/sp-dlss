package dev.spdlss;

import net.minecraft.client.MinecraftClient;

/** RU/EN switch: the language chosen in the SP-DLSS menu, or the game language (AUTO). */
public final class L {
    private L() {}

    public static boolean ru() {
        if (Config.language == Config.Lang.RU) return true;
        if (Config.language == Config.Lang.EN) return false;
        return gameRu();
    }

    /** Whether the game itself runs in Russian (or a close language). */
    public static boolean gameRu() {
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc == null || mc.getLanguageManager() == null) return true;
            String code = mc.getLanguageManager().getLanguage();
            return code == null || code.startsWith("ru") || code.startsWith("uk") || code.startsWith("be");
        } catch (Throwable t) {
            return true;
        }
    }

    public static String t(String ru, String en) { return ru() ? ru : en; }
}
