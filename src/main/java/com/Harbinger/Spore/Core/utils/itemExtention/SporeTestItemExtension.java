package com.Harbinger.Spore.Core.utils.itemExtention;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.UseAnim;

public final class SporeTestItemExtension implements SporeClientItemExtensions {
    public boolean applyForgeHandTransform(PoseStack poseStack, LocalPlayer player, HumanoidArm arm, ItemStack itemInHand, float partialTick, float equipProcess, float swingProcess) {
        if (player.isUsingItem() && itemInHand.getUseAnimation() == UseAnim.BLOCK) {
            int horizontal = arm == HumanoidArm.RIGHT ? 1 : -1;
            poseStack.translate((float)horizontal * 0.56F, -0.52F + equipProcess * -0.6F, -0.72F);
            poseStack.translate((float)horizontal * -0.14142136F, 0.08F, 0.14142136F);
            poseStack.mulPose(Axis.XP.rotationDegrees(-102.25F));
            poseStack.mulPose(Axis.YP.rotationDegrees((float)horizontal * 13.365F));
            poseStack.mulPose(Axis.ZP.rotationDegrees((float)horizontal * 78.05F));
            float f1 = (float)Math.sin(Math.sqrt((double)swingProcess) * Math.PI);
            poseStack.mulPose(Axis.YP.rotationDegrees((float)Math.sin((double)(swingProcess * swingProcess) * Math.PI) * -20.0F));
            poseStack.mulPose(Axis.ZP.rotationDegrees(f1 * -20.0F));
            poseStack.mulPose(Axis.XP.rotationDegrees(f1 * -80.0F));
            return true;
        }
        return false;
    }
}
