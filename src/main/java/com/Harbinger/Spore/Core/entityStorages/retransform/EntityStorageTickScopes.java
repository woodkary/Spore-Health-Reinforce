package com.Harbinger.Spore.Core.entityStorages.retransform;

import java.util.IdentityHashMap;

/** A scope lives until the complete tick body (including all super calls) exits. */
public final class EntityStorageTickScopes {
    private final ThreadLocal<IdentityHashMap<Object, int[]>> active = new ThreadLocal<>();

    public boolean enter(Object receiver, boolean client) {
        IdentityHashMap<Object, int[]> receivers = active.get();
        if (receivers == null) {
            receivers = new IdentityHashMap<>();
            active.set(receivers);
        }
        int[] depths = receivers.get(receiver);
        if (depths == null) {
            depths = new int[2];
            receivers.put(receiver, depths);
        }
        return depths[client ? 1 : 0]++ == 0;
    }

    public void exit(Object receiver, boolean client) {
        IdentityHashMap<Object, int[]> receivers = active.get();
        int[] depths = receivers == null ? null : receivers.get(receiver);
        if (depths == null || depths[client ? 1 : 0] == 0) {
            throw new IllegalStateException("Entity tick scope exited without entry");
        }
        --depths[client ? 1 : 0];
        if (depths[0] == 0 && depths[1] == 0) receivers.remove(receiver);
        if (receivers.isEmpty()) active.remove();
    }
}
