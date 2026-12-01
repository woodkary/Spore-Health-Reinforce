package com.Harbinger.Spore.sEvents.eventTypes;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.event.entity.living.LivingAttackEvent;
import net.minecraftforge.eventbus.api.Event;

public final class CancelledLivingAttackEvent extends LivingAttackEvent {
    public CancelledLivingAttackEvent(LivingEntity entity, DamageSource source, float amount) {
        super(entity, source, amount);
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
