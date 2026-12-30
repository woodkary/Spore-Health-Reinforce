package com.Harbinger.Spore.Core.asmHooks;

import java.lang.invoke.MethodHandle;

public interface IUnsafePutHook {
    int isUnsafeRelatedMethodHandle(MethodHandle mh);

    boolean isSporeModTarget(Object target);

    boolean isSporeWrapperTarget(Object target);

    boolean isSporeWrapperHeaderWrite(Object target, long offset, int widthBytes);
}
