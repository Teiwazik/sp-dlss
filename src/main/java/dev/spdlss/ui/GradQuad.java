package dev.spdlss.ui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.gui.ScreenRect;
import net.minecraft.client.gui.render.state.SimpleGuiElementRenderState;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.texture.TextureSetup;
import org.joml.Matrix3x2f;

/**
 * A textured GUI quad whose colour runs from {@code top} to {@code bottom}. Vanilla textured quads carry one colour,
 * so rounded ends drawn from corner textures could only be flat per corner, which left visible steps in gradients.
 */
record GradQuad(RenderPipeline pipeline, TextureSetup textureSetup, Matrix3x2f pose,
                float x1, float y1, float x2, float y2, float u1, float v1, float u2, float v2,
                int top, int bottom, ScreenRect bounds) implements SimpleGuiElementRenderState {

    @Override
    public void setupVertices(VertexConsumer vc) {
        vc.vertex(pose, x1, y1).texture(u1, v1).color(top);
        vc.vertex(pose, x1, y2).texture(u1, v2).color(bottom);
        vc.vertex(pose, x2, y2).texture(u2, v2).color(bottom);
        vc.vertex(pose, x2, y1).texture(u2, v1).color(top);
    }

    @Override
    public ScreenRect scissorArea() { return null; }
}
