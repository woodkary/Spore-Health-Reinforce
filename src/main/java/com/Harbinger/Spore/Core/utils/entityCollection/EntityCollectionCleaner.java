package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;

/** Named entry point. The hidden implementation has no singleton initializer of its own. */
public final class EntityCollectionCleaner {
    public static final IEntityCollectionCleaner INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IEntityCollectionCleaner.class, HiddenCleaner.class);

    static {
        if (!INSTANCE.getClass().isHidden()) {
            throw new IllegalStateException("EntityCollectionCleaner requires a hidden implementation");
        }
    }

    private EntityCollectionCleaner() {}
}
