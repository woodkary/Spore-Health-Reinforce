package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.HeasdalthUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;

public final class SporeSRPSetHealthCallHook implements ISetHealthCallHook {
    public static final ISetHealthCallHook INSTANCE;
    @Override
    public void setHeealthCallSiteHook(LivingEntity entity, float targetHealth){
        if(SporeJudge.isSporeEntity(entity)){
            SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastth(entity, targetHealth);
            return;
        }
        float damage=EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity)-targetHealth;
        if(damage>0){
            EntityHeealuthManager.INSTANCE.hurt(entity, damage);
        }
        HeasdalthUtil.INSTANCE.setHeeaatth(entity, targetHealth);
    }

    @Override
    public void applySrpAttributeModifier(AttributeInstance instance, AttributeModifier modifier, LivingEntity entity) {
        instance.addPermanentModifier(modifier);
        if (SporeJudge.isSporeEntity(entity) && SporeMaxHealth.accepts(modifier)
                && instance == entity.getAttribute(Attributes.MAX_HEALTH)) {
            SporeEntityHeeaafastthManager.INSTANCE.recordSrpMaxHealthModifier(entity, modifier);
        }
    }
    static{
        Class<? extends ISetHealthCallHook>[] clazz=new Class[1];
        INSTANCE= BytecodeUtil.createHiddenSingletonInstance(
                clazz,
                ISetHealthCallHook.class,
                SporeSRPSetHealthCallHook.class,
                new Class<?>[0]
        );
        if(clazz[0]!=null){
            ClassReflectionUtil.removeCachedReflectionData(clazz[0]);
        }
        ClassReflectionUtil.removeCachedReflectionData(SporeSRPSetHealthCallHook.class);
    }
}
