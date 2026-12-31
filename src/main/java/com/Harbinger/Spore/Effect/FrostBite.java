package com.Harbinger.Spore.Effect;

import com.Harbinger.Spore.Core.Seffects;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.attack.SporeAttackUtil;
import com.Harbinger.Spore.Sentities.ColdWeakness;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

public final class FrostBite extends MobEffect {
    public FrostBite() {
        super(MobEffectCategory.BENEFICIAL, 8991416);
    }
    private final TagKey<EntityType<?>> coldWeaknessTag = EntityTypeTags.FREEZE_HURTS_EXTRA_TYPES;
    public void applyEffectTick(LivingEntity entity, int intense) {
        if (entity.getType().is(coldWeaknessTag)){
            int level = 0;
            double modifier = 0.1;
            if (entity instanceof ColdWeakness coldWeakness){
                level = coldWeakness.getEndurance().getLevel();
                modifier = coldWeakness.getEndurance().getHealthModifier();
            }
            if (intense >= level){
                if (this == Seffects.FROSTBITE.get() && !entity.level().isClientSide ) {
                    float damage = (float) (entity.getMaxHealth() * modifier + intense);
                    DamageSource freeze = entity.damageSources().freeze();
                    entity.hurt(freeze, damage);
                    if(!SporeJudge.isSporeEntity(entity)&&!SporeJudge.isRealPlayer(entity)) {
                        SporeAttackUtil.INSTANCE.attack(entity,freeze,damage);
                    }
                    entity.setTicksFrozen(entity.getTicksFrozen()+100);
                }
            }
        }
    }

    public boolean isDurationEffectTick(int duration, int intensity) {
        if (this == Seffects.FROSTBITE.get()) {
            return duration % 80 == 0;
        }
        return false;
    }
}