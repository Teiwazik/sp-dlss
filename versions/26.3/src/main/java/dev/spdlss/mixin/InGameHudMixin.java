package dev.spdlss.mixin;

import dev.spdlss.ui.HudOverlay;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Hud.class)
public class InGameHudMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void spdlss$hud(GuiGraphicsExtractor ctx, DeltaTracker tickCounter, CallbackInfo ci) {
        HudOverlay.render(ctx);
    }
}
