package com.Harbinger.Spore.Core.agents.transformers;

import java.util.ArrayList;
import java.util.List;

public interface ICommonBootStrap {
    void retransformMaybeHiddenClasses(Class<?>... classes);

    void retransformMaybeHiddenClassesInstOnly(Class<?>... classes);

    void retransformMaybeHiddenClassesJVMTIOnly(Class<?>... classes);

    void installAndRetransform();

    static boolean usesHiddenCompatibility(Class<?> type) {
        String name = type.getName();
        return type.isHidden() || name.contains("/0x") || name.contains("+0x");
    }

    // A second strategy in the same tick only applies to compatibility targets.
    static Class<?>[] remainingForSecondStrategy(Class<?>[] classes) {
        List<Class<?>> remaining = new ArrayList<>();
        for (Class<?> target : classes) {
            if (target != null && usesHiddenCompatibility(target)) {
                remaining.add(target);
            }
        }
        return remaining.toArray(new Class<?>[0]);
    }
}
