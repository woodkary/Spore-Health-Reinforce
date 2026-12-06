package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;

/** Ordinary entry point; the implementation owns all state and has no initializer for itself. */
public final class EntityStorageHooks {
    public static final IEntityStorageHooks INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IEntityStorageHooks.class, EntityStorageHooksRuntime.class);

    private EntityStorageHooks() { }
}
