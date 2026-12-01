package com.Harbinger.Spore.sEvents;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.eventbus.api.Event;

public final class CancelledEvents {
    private CancelledEvents() {
    }
    public static final Class<? extends Event> LIVING_ATTACK_EVENT= (Class<? extends Event>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.sEvents.eventTypes.CancelledLivingAttackEvent",
            LivingEntity.class, DamageSource.class,float.class
    );
    public static final Class<? extends Event> LIVING_DEATH_EVENT= (Class<? extends Event>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.sEvents.eventTypes.CancelledLivingDeathEvent",
            LivingEntity.class, DamageSource.class
    );
    public static final Class<? extends Event> SCREEN_OPENING_EVENT=(Class<? extends Event>) BytecodeUtil.resolveHiddenClassByName(
    "com.Harbinger.Spore.sEvents.eventTypes.CancelledOpeningScreenEvent",
            Screen.class,Screen.class
    );
}
