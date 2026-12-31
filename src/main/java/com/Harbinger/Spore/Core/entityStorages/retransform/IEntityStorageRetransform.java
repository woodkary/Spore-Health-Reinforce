package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;

/** Stable public entry point; the implementation is an independently defined hidden class. */
public interface IEntityStorageRetransform extends SelfTransformer, Runnable {
    void installAndStart();
    void stop();
    void observe(Object storage);
    void capture(Object root, boolean client, long generation);
    boolean isRunning();
    boolean isInstalled();
    int workerStarts();
    StorageClassStatus status(Class<?> type);
    default boolean isUsingVmRedefine() { return false; }
}
