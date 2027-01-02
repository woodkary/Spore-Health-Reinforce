package com.Harbinger.Spore.Core.utils.RenderKlasses.entityRenderDispatcher;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.geom.EntityModelSet;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.world.entity.Entity;

public final class SporeEntityRenderDispatcher2 extends EntityRenderDispatcher implements IEntityRenderDispatcher {
    public SporeEntityRenderDispatcher2(Minecraft p_234579_, TextureManager p_234580_, ItemRenderer p_234581_, BlockRenderDispatcher p_234582_, Font p_234583_, Options p_234584_, EntityModelSet p_234585_) {
        super(p_234579_, p_234580_, p_234581_, p_234582_, p_234583_, p_234584_, p_234585_);
    }

    @Override
    public <E extends Entity> void render(E p_114385_, double p_114386_, double p_114387_, double p_114388_, float p_114389_, float p_114390_, PoseStack p_114391_, MultiBufferSource p_114392_, int p_114393_) {
        PoseStack.Pose previousPose = capturePose(p_114391_);
        try {
            super.render(p_114385_, p_114386_, p_114387_, p_114388_, p_114389_, p_114390_, p_114391_, p_114392_, p_114393_);
        } catch (Throwable ignored) {
            Thread.interrupted();
            restorePoseStack(p_114391_, previousPose);
        }
    }

    @Override
    public <E extends Entity> boolean shouldRender(E p_114398_, Frustum p_114399_, double p_114400_, double p_114401_, double p_114402_) {
        try {
            return super.shouldRender(p_114398_, p_114399_, p_114400_, p_114401_, p_114402_);
        } catch (Throwable ignored) {
            Thread.interrupted();
        }
        return false;
    }

    @Override
    public void renderFlame(PoseStack p_114454_, MultiBufferSource p_114455_, Entity p_114456_) {
        PoseStack.Pose previousPose = capturePose(p_114454_);
        try {
            super.renderFlame(p_114454_, p_114455_, p_114456_);
        } catch (Throwable ignored) {
            Thread.interrupted();
            restorePoseStack(p_114454_, previousPose);
        }
    }

    @Override
    public boolean shouldRenderHitBoxes() {
        try {
            return super.shouldRenderHitBoxes();
        } catch (Throwable ignored) {
            Thread.interrupted();
        }
        return false;
    }

    private static PoseStack.Pose capturePose(PoseStack poseStack) {
        if (poseStack == null) {
            return null;
        }
        try {
            return poseStack.last();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void restorePoseStack(PoseStack poseStack, PoseStack.Pose previousPose) {
        if (poseStack == null || previousPose == null) {
            return;
        }
        try {
            for (int guard = 0; guard < 4096 && !poseStack.clear() && poseStack.last() != previousPose; guard++) {
                poseStack.popPose();
            }
        } catch (Throwable ignored) {
        }
    }
}
