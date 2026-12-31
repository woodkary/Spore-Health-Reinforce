package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;

/** Named entry point. The hidden implementation has no singleton initializer of its own. */
public final class EntityCollectionCleaner {
    public static final IEntityCollectionCleaner INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IEntityCollectionCleaner.class, HiddenCleaner.class);

    static {
        if (!ClassUtil.isHiddenOrFallbackCopy(INSTANCE.getClass())) {
            throw new IllegalStateException("EntityCollectionCleaner requires a hidden implementation");
        }
    }

    private EntityCollectionCleaner() {}
}
