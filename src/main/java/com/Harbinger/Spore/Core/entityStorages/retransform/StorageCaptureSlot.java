package com.Harbinger.Spore.Core.entityStorages.retransform;

import java.lang.ref.WeakReference;

/** One pending request per logical side, including while the game thread is stalled. */
public final class StorageCaptureSlot {
    private WeakReference<Object> root = new WeakReference<>(null);
    private long generation;
    private boolean pending;
    public synchronized long request(Object nextRoot) {
        if (root.get() != nextRoot) {
            root = new WeakReference<>(nextRoot);
            generation++;
            pending = false;
        }
        if (nextRoot == null || pending) return -1;
        pending = true;
        return generation;
    }
    public synchronized boolean accepts(Object candidate, long token) {
        return candidate != null && token == generation && root.get() == candidate && pending;
    }
    public synchronized void complete(long token) { if (token == generation) pending = false; }
    public synchronized void clear() { root.clear(); generation++; pending = false; }
}
