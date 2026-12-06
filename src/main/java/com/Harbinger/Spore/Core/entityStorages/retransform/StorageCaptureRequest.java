package com.Harbinger.Spore.Core.entityStorages.retransform;

import java.lang.ref.WeakReference;

/** A queued capture never keeps a departed world/server alive. */
public final class StorageCaptureRequest implements Runnable {
    private final IEntityStorageRetransform service;
    private final WeakReference<Object> root;
    private final boolean client;
    private final long generation;
    public StorageCaptureRequest(IEntityStorageRetransform service, Object root, boolean client, long generation) {
        this.service = service;
        this.root = new WeakReference<>(root);
        this.client = client;
        this.generation = generation;
    }
    @Override public void run() { service.capture(root.get(), client, generation); }
}
