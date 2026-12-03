package dev.spdlss.mixin;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.render.state.GuiRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The GUI render state, so the SP-DLSS UI can add quads with per-vertex colours (smooth gradients on rounded ends). */
@Mixin(DrawContext.class)
public interface DrawContextAccessor {
    @Accessor("state") GuiRenderState spdlss$state();
}
