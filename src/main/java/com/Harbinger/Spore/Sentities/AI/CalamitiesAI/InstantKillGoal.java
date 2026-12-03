package com.Harbinger.Spore.Sentities.AI.CalamitiesAI;

import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.Ssounds;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Sentities.BaseEntities.Calamity;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;

public class InstantKillGoal extends Goal {
    private final Calamity calamity;
    private int abilityCooldown=600;

    public InstantKillGoal(Calamity calamity) {
        this.calamity = calamity;
    }

    @Override
    public void tick() {
        if(--abilityCooldown<=0) {
            abilityCooldown=600;
            this.calamity.setStun(60);
            this.calamity.setInstantKillRemain(60);
            this.calamity.playSound(Ssounds.SPORE_BURST.get());
            slowNearbyTargets();
        }
    }
    private void slowNearbyTargets(){
        for (LivingEntity living : this.calamity.level().getEntitiesOfClass(
                LivingEntity.class,
                this.calamity.getBoundingBox().inflate(16.0),
                liv -> EntityHeealuthManager.INSTANCE.rawIsAlliive(liv) &&
                        (SRPJudge.isSRPEntity(liv)||Math.max(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(liv),liv.getMaxHealth())>=10000.0f))) {
            living.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN,60,10),null);
        }
    }

    @Override
    public boolean canUse() {
        if(!EntityHeealuthManager.INSTANCE.rawIsAlliive(this.calamity)){
            return false;
        }
        LivingEntity target = this.calamity.getTarget();
        if(target == null){
            return false;
        }
        return (SRPJudge.isSRPLikeEntity(target)||Math.max(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(target),target.getMaxHealth())>=10000.0f)&&
        this.calamity.distanceToSqr(target)<200.0D;
    }

    @Override
    public void stop() {
        abilityCooldown=Math.min(abilityCooldown+100,600);
    }
}
