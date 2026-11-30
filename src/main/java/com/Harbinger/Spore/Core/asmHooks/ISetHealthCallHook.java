package com.Harbinger.Spore.Core.asmHooks;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;

public interface ISetHealthCallHook {
    void setHeealthCallSiteHook(LivingEntity entity, float targetHealth);
    void applySrpAttributeModifier(AttributeInstance instance, AttributeModifier modifier, LivingEntity entity);
}
