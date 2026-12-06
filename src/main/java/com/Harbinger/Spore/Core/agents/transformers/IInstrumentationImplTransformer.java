package com.Harbinger.Spore.Core.agents.transformers;

public interface IInstrumentationImplTransformer extends SelfTransformer {
    void inspectInstrumentationImpl();

    /** True only after a complete target callback and a successful JNI request. */
    default boolean isInstrumentationImplInstalled() {
        return false;
    }

    default void ensureInstrumentationImpl() {
        inspectInstrumentationImpl();
        if (!isInstrumentationImplInstalled()) {
            throw new IllegalStateException("InstrumentationImpl protection was not confirmed");
        }
    }
}
