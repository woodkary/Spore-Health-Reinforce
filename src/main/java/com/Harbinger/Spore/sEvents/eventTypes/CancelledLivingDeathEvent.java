package com.Harbinger.Spore.sEvents.eventTypes;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.event.entity.living.LivingDeathEvent;

public final class CancelledLivingDeathEvent extends LivingDeathEvent {
    public CancelledLivingDeathEvent(LivingEntity entity, DamageSource source) {
        super(entity, source);
    }
    @Override
    public boolean isCanceled() {
        return true;
    }

    @Override
    public void setCanceled(boolean cancel) {
        super.setCanceled(true);
    }
}
