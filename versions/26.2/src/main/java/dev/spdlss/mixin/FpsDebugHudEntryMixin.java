package dev.spdlss.mixin;

import dev.spdlss.FrameGen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Locale;
import net.minecraft.client.gui.components.debug.DebugEntryFps;

/**
 * F3: while DLSS-G inserts frames, the FPS line shows the frames that reach the screen, followed by the rendered
 * rate and the measured multiplier ("52 fps (DLSS-G 2.0x, rendered 26) T: ...").
 */
@Mixin(DebugEntryFps.class)
public class FpsDebugHudEntryMixin {
    @ModifyArg(method = "display", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/components/debug/DebugScreenDisplayer;addPriorityLine(Ljava/lang/String;)V"))
    private String spdlss$frameGenFps(String line) {
        if (!FrameGen.generating() || line == null) return line;
        int sp = line.indexOf(" fps");
        if (sp <= 0) return line;
        int rendered;
        try { rendered = Integer.parseInt(line.substring(0, sp)); } catch (NumberFormatException e) { return line; }
        return FrameGen.outputFps(rendered) + " fps"
                + String.format(Locale.ROOT, " (DLSS-G %.1fx, rendered %d)", FrameGen.multiplier(), rendered)
                + line.substring(sp + 4);
    }
}
