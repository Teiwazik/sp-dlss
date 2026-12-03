package dev.spdlss.ui;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;

/**
 * A textured GUI quad whose colour runs from {@code top} to {@code bottom}. Vanilla textured quads carry one colour,
 * so rounded ends drawn from corner textures could only be flat per corner, which left visible steps in gradients.
 */
record GradQuad(RenderPipeline pipeline, TextureSetup textureSetup, Matrix3x2f pose,
                float x1, float y1, float x2, float y2, float u1, float v1, float u2, float v2,
                int top, int bottom, ScreenRectangle bounds) implements GuiElementRenderState {

    @Override
    public void buildVertices(VertexConsumer vc) {
        vc.addVertexWith2DPose(pose, x1, y1).setUv(u1, v1).setColor(top);
        vc.addVertexWith2DPose(pose, x1, y2).setUv(u1, v2).setColor(bottom);
        vc.addVertexWith2DPose(pose, x2, y2).setUv(u2, v2).setColor(bottom);
        vc.addVertexWith2DPose(pose, x2, y1).setUv(u2, v1).setColor(top);
    }

    @Override
    public ScreenRectangle scissorArea() { return null; }
}
