package com.Harbinger.Spore.Core.agents.transformers;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class SuperClassCache {
    public static final int MAX_SUPER_NAME_CACHE_SIZE = Math.max(
            1024,
            Integer.getInteger("spore.transformer.superNameCacheLimit", 8192)
    );
    public static final ConcurrentMap<String, String> superNameCache = new ConcurrentHashMap<>();

    public static void cacheSuperName(String className, String superName) {
        if (className == null || superName == null) {
            return;
        }
        if (!superNameCache.containsKey(className)
                && superNameCache.size() >= MAX_SUPER_NAME_CACHE_SIZE) {
            synchronized (superNameCache) {
                if (superNameCache.size() >= MAX_SUPER_NAME_CACHE_SIZE) {
                    int removeCount = Math.max(1, MAX_SUPER_NAME_CACHE_SIZE / 4);
                    var iterator = superNameCache.keySet().iterator();
                    while (iterator.hasNext() && removeCount-- > 0) {
                        superNameCache.remove(iterator.next());
                    }
                }
            }
        }
        superNameCache.putIfAbsent(className, superName);
    }

    static {
        SporeNativeBridge.INSTANCE.load();
    }
}
