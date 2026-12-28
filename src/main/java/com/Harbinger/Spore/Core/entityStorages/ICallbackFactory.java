package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Sentities.Matriarch.Matriarch;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityInLevelCallback;

public interface ICallbackFactory {
    EntityInLevelCallback newInstance(Matriarch matriarch, EntityInLevelCallback callback);
}
