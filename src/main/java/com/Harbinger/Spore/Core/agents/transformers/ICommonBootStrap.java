package com.Harbinger.Spore.Core.agents.transformers;

public interface ICommonBootStrap {
    void retransformMaybeHiddenClasses(Class<?>... classes);

    default void retransformMaybeHiddenClasses(boolean force, Class<?>... classes) {
        retransformMaybeHiddenClasses(classes);
    }

    default void invalidateRetransformedCache(Class<?>... classes) {
    }

    void installAndRetransform();

    static boolean usesHiddenCompatibility(Class<?> type) {
        String name = type.getName();
        return type.isHidden() || name.contains("/0x") || name.contains("+0x");
    }
}
