package dev.spdlss.mixin;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The GUI render state, so the SP-DLSS UI can add quads with per-vertex colours (smooth gradients on rounded ends). */
@Mixin(GuiGraphicsExtractor.class)
public interface DrawContextAccessor {
    @Accessor("guiRenderState") GuiRenderState spdlss$state();
}
