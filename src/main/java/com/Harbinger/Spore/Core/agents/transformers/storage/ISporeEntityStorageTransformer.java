package com.Harbinger.Spore.Core.agents.transformers.storage;

import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;

/** Stable contract also implemented by each independently defined hidden transformer. */
public interface ISporeEntityStorageTransformer extends SelfTransformer {
    StorageTransformResult transform(ClassLoader loader, String className, byte[] bytes, Class<?> actualClass);
    String targetInternalName();
    String responsibility();
}
