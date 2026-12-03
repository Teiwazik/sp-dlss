package dev.spdlss;

import net.minecraft.client.MinecraftClient;

/** Tiny RU/EN switch based on the game language. */
public final class L {
    private L() {}

    public static boolean ru() {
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
