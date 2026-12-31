package com.Harbinger.Spore.Effect;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.Seffects;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.attack.SporeAttackUtil;
import com.Harbinger.Spore.Damage.SdamageTypes;
import com.Harbinger.Spore.ExtremelySusThings.Utilities;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

public final class Mycelium extends MobEffect {
    public Mycelium() {
        super(MobEffectCategory.HARMFUL, 9643043);
    }

    public void applyEffectTick(LivingEntity entity, int intense) {
        if (Utilities.TARGET_SELECTOR.Test(entity) && !SConfig.SERVER.mycelium.get().contains(entity.getEncodeId())){
            if (this == Seffects.MYCELIUM.get()) {
                Player realPlayer = SporeJudge.asRealPlayer(entity);
                if (!entity.level().isClientSide && realPlayer != null && realPlayer.getFoodData().getFoodLevel() > 0 && intense < 1){
                    realPlayer.causeFoodExhaustion(1.0F);
                }else {
                    DamageSource source = SdamageTypes.mycelium_overtake(entity);
                    if (realPlayer != null || !EntityHeealuthManager.INSTANCE.rawIsAlliive(entity)) {
                        entity.hurt(source, 1.0F);
                    } else {
                        SporeAttackUtil.INSTANCE.attack(entity, entity, source, 1.0f);
                    }
                }
            }
        }
    }


    public boolean isDurationEffectTick(int duration, int intensity) {
        if (this == Seffects.MYCELIUM.get()) {
            int i = 80 >> intensity;
            if (i > 0) {
                return duration % i == 0;
            } else {
                return true;
            }
        }
        return false;
    }
}
