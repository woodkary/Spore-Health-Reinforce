package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Sentities.BaseEntities.IDieWithDiscardEntity;
import com.Harbinger.Spore.Sentities.Matriarch.Matriarch;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityInLevelCallback;

import java.lang.invoke.MethodHandle;

public final class MatriarchEntityInLevelCallback implements EntityInLevelCallback,IMatriarchEntityInLevelCallback {
    private static final Class<? extends EntityInLevelCallback> callbackClass=(Class<? extends EntityInLevelCallback>) BytecodeUtil.resolveHiddenClassOrSelf(
            MatriarchEntityInLevelCallback.class,
            Matriarch.class,
            EntityInLevelCallback.class
    );
    private static MethodHandle constructor= MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            callbackClass,
            MatriarchEntityInLevelCallback.class,
            Matriarch.class,
            EntityInLevelCallback.class
    );
    static EntityInLevelCallback newInstance(Matriarch matriarch, EntityInLevelCallback owner){
        constructor= MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor,
                callbackClass,
                MatriarchEntityInLevelCallback.class,
                Matriarch.class,
                EntityInLevelCallback.class
        );
        if(constructor!=null){
            try{
                return (EntityInLevelCallback) constructor.invoke(matriarch,owner);
            } catch (Throwable e) {
                LogUtil.errorf("failed to new MatriarchEntityInLevelCallback. %s",e.getMessage());
            }
        }
        return new MatriarchEntityInLevelCallback(matriarch,owner);
    }
    private final Matriarch matriarch;
    private final EntityInLevelCallback owner;

    public MatriarchEntityInLevelCallback(Matriarch matriarch, EntityInLevelCallback owner) {
        this.matriarch=matriarch;
        this.owner = owner;
    }

    @Override
    public void onMove() {
        owner.onMove();
    }

    @Override
    public void onRemove(Entity.RemovalReason removalReason) {
        if(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(matriarch) > 0.0f&&
                !matriarch.isSpecialDefasd()&&
                StackTraceUtil.isCallFromOther()){
            matriarch.removalReason=null;
            return;
        }
        owner.onRemove(removalReason);
    }
}
