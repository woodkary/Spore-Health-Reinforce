package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import java.util.function.Predicate;

public final class EntityStorageRemovalPredicate implements Predicate<Object> {
    @Override public boolean test(Object value) {
        return SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value);
    }
}
