package com.Harbinger.Spore.Core.entityStorages.retransform;

/** The implementation is loaded by name only on a physical client. */
public interface IEntityStorageClientAccess {
    Object current();
    Object integratedServer();
    void execute(Object client, Runnable request);
}
