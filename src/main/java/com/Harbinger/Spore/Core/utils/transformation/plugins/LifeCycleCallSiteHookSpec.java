package com.Harbinger.Spore.Core.utils.transformation.plugins;

import org.objectweb.asm.Type;

public record LifeCycleCallSiteHookSpec(String hookMethodName,
                                        String hookMethodDescriptor,
                                        Type declaredReturnType,
                                        boolean needsCheckCast) {
    public LifeCycleCallSiteHookSpec(String hookMethodName, String hookMethodDescriptor) {
        this(hookMethodName, hookMethodDescriptor, null, false);
    }
}
