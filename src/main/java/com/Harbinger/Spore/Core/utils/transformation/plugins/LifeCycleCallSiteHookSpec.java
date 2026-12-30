package com.Harbinger.Spore.Core.utils.transformation.plugins;

import org.objectweb.asm.Type;

public record LifeCycleCallSiteHookSpec(String hookMethodName,
                                        String hookMethodDescriptor,
                                        Type declaredReturnType,
                                        boolean needsCheckCast,
                                        boolean resultFirstObjectHook,
                                        int entityArgumentIndex) {
    public LifeCycleCallSiteHookSpec(String hookMethodName, String hookMethodDescriptor) {
        this(hookMethodName, hookMethodDescriptor, null, false, false, -1);
    }

    public LifeCycleCallSiteHookSpec(String hookMethodName,
                                     String hookMethodDescriptor,
                                     Type declaredReturnType,
                                     boolean needsCheckCast) {
        this(hookMethodName, hookMethodDescriptor, declaredReturnType, needsCheckCast, false, -1);
    }

    public boolean isStaticCall() {
        return entityArgumentIndex >= 0;
    }
}
