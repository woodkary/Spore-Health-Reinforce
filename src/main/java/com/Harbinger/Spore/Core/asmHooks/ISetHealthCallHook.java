package com.Harbinger.Spore.Core.asmHooks;

import net.minecraft.world.entity.LivingEntity;

public interface ISetHealthCallHook {
    void setHeealthCallSiteHook(LivingEntity entity, float targetHealth);
}
