package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.HeasdalthUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import net.minecraft.world.entity.LivingEntity;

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
