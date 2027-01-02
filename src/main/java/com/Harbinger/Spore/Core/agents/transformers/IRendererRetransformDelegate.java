package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;

/** Callback delegate implemented by SporeLivingEntityHealthTransformerBootstrap without lambdas. */
public interface IRendererRetransformDelegate extends IJVNTIPointer.VmRedefineCallback {
    boolean isEligibleRendererOrDispatcher(Class<?> clazz);

    void prepareDependenciesForRetransform(Class<?> clazz);
}
