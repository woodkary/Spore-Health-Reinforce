package com.Harbinger.Spore.Core.entityStorages.retransform;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** One pending request per logical side, including while the game thread is stalled. */
public final class StorageCaptureSlot {
    private WeakReference<Object> root = new WeakReference<>(null);
    private long generation;
    private boolean pending;
    private final Map<Class<?>, Boolean> captured = new WeakHashMap<>();
    public synchronized long request(Object nextRoot) {
        if (nextRoot == null || root.get() != nextRoot) {
            root = new WeakReference<>(nextRoot);
            generation++;
            pending = false;
            captured.clear();
        }
        if (nextRoot == null || pending) return -1;
        pending = true;
        return generation;
    }
    public synchronized boolean accepts(Object candidate, long token) {
        return candidate != null && token == generation && root.get() == candidate && pending;
    }
    public synchronized void complete(long token) { if (token == generation) pending = false; }
    public synchronized void publish(Object candidate, long token, Set<Class<?>> classes) {
        if (!accepts(candidate, token)) return;
        captured.clear();
        for (Class<?> type : classes) captured.put(type, Boolean.TRUE);
    }
    public synchronized List<Class<?>> drain() {
        List<Class<?>> classes = new ArrayList<>(captured.keySet());
        captured.clear();
        return classes;
    }
    public synchronized void clear() { root.clear(); generation++; pending = false; captured.clear(); }
}
