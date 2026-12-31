package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Sentities.BaseEntities.CustomDeathTimeEntity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.entity.living.LivingEvent;

import java.util.function.Consumer;

public interface IDeathTimeManager extends Consumer<LivingEvent.LivingTickEvent> {
    int UNINITIALIZED = -1;
    int REMOVAL_TICK = 20;

    static boolean protects(LivingEntity entity) {
        return entity != null && !SporeJudge.isRealPlayer(entity) && SporeJudge.isSporeEntity(entity);
    }

    /** A positive time selects the custom death render for this dispatch. */
    int getDeathTimeForRender(LivingEntity entity);

    int deathTimeGetFieldHook(LivingEntity entity, int initialDeathTime);

    /** Only used when a replaced LivingEntity has no supported tickDeath method at all. */
    default int deathTimeFallbackFieldHook(LivingEntity entity, int initialDeathTime) {
        if (protects(entity) && !(entity instanceof CustomDeathTimeEntity)
                && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0F) {
            return initialDeathTime;
        }
        return deathTimeGetFieldHook(entity, initialDeathTime);
    }

    int deathTimeRenderFieldHook(LivingEntity entity, int initialDeathTime);

    /** Authoritative death progress for protected Spore entities, even when upright rendering hides deathTime. */
    default int effectiveSporeDeathTimeForRender(LivingEntity entity) {
        return deathTimeRenderFieldHook(entity, entity != null ? entity.deathTime : 0);
    }

    /** Whether a protected Spore entity is dead/dying for client render feedback (such as upright red tint). */
    default boolean isSporeDyingForRender(LivingEntity entity) {
        return protects(entity) && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0F;
    }

    int deathTimeIncrementHook(LivingEntity entity, int vanillaNextDeathTime);

    /** The persisted tick of a confirmed death, including zero, or UNINITIALIZED. */
    int storedSporeDeathTime(LivingEntity entity);

    void applySporeDeathTime(LivingEntity entity, int ticks);

    /** Returns whether the health write ended an initialized death. */
    boolean onPositiveHealthWrite(LivingEntity entity);

    void enterSpecialRender(LivingEntity entity);

    void exitSpecialRender(LivingEntity entity);
}
