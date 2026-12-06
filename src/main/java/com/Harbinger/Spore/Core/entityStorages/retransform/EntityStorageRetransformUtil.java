package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;

/** This initializer is never copied into the hidden implementation. */
public final class EntityStorageRetransformUtil {
    public static final IEntityStorageRetransform INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IEntityStorageRetransform.class, EntityStorageRetransformRuntime.class);
    private EntityStorageRetransformUtil() { }
}
