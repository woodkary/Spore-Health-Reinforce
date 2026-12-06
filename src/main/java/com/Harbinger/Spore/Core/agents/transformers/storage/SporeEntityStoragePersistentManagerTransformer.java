package com.Harbinger.Spore.Core.agents.transformers.storage;

/** Independently instantiated hidden transformer for persistent manager. */
public final class SporeEntityStoragePersistentManagerTransformer extends AbstractSporeEntityStorageTransformer {
    public SporeEntityStoragePersistentManagerTransformer() { super(StorageRole.PERSISTENT_MANAGER); }
}
