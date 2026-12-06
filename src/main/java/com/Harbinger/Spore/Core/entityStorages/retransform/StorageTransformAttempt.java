package com.Harbinger.Spore.Core.entityStorages.retransform;

import java.util.IdentityHashMap;
import java.util.Map;

/** Exists only for the duration of one synchronous JVMTI call. */
public final class StorageTransformAttempt {
    private final Class<?>[] targets;
    private final Map<Class<?>, Integer> confirmed = new IdentityHashMap<>();
    private final Map<Class<?>, String> failures = new IdentityHashMap<>();
    public StorageTransformAttempt(Class<?>[] targets) { this.targets = targets; }
    public Class<?> resolve(ClassLoader loader, String name) {
        if (name != null) name = name.replace("+0x", "/0x");
        Class<?> found = null;
        for (Class<?> target : targets) {
            if (target.getClassLoader() != loader) continue;
            String internal = target.getName().replace('.', '/');
            if (internal.equals(name)) return target;
            int suffix = internal.indexOf("/0x");
            if (name == null || suffix > 0 && internal.substring(0, suffix).equals(name)) {
                if (found != null) return null;
                found = target;
            }
        }
        return found;
    }
    public void confirmed(Class<?> target, int methods) { if (target != null) confirmed.put(target, methods); }
    public void failed(Class<?> target, Throwable error) {
        if (target != null) failures.put(target, error.getClass().getName() + ": " + error.getMessage());
    }
    public Integer methods(Class<?> target) { return confirmed.get(target); }
    public String failure(Class<?> target) { return failures.get(target); }
}
