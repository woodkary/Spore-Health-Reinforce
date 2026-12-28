package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.HeasdalthUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.StackTraceUtil;
import com.Harbinger.Spore.Sentities.BaseEntities.IDieWithDiscardEntity;
import com.Harbinger.Spore.Sentities.Matriarch.Matriarch;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

import java.lang.invoke.MethodHandle;

public final class MatriarchServerEntityCallback<T extends EntityAccess> extends PersistentEntitySectionManager<T>.Callback implements IMatriarchEntityInLevelCallback {
    public static final Class<? extends EntityInLevelCallback> callbackClass= (Class<? extends EntityInLevelCallback>) BytecodeUtil.resolveHiddenClassOrSelf(
            MatriarchServerEntityCallback.class,
            PersistentEntitySectionManager.class,
            EntityAccess.class,
            long.class,
            EntitySection.class
    );
    static MethodHandle constructor= MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            callbackClass,
            MatriarchServerEntityCallback.class,
            PersistentEntitySectionManager.class,
            EntityAccess.class,
            long.class,
            EntitySection.class
    );
    public MatriarchServerEntityCallback(PersistentEntitySectionManager<T> manager, T p_157614_, long p_157615_, EntitySection p_157616_) {
        manager.super(p_157614_, p_157615_, p_157616_);
    }
    @Override
    public void onMove() {
        super.onMove();
    }

    @Override
    public void onRemove(Entity.RemovalReason removalReason) {
        if(entity instanceof Matriarch matriarch&&
                SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(matriarch) > 0.0f&&
                !matriarch.isSpecialDefasd()&&
                StackTraceUtil.isCallFromOther()){
            matriarch.removalReason=null;
            return;
        }
        super.onRemove(removalReason);
    }
}
