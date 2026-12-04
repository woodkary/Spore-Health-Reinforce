package com.Harbinger.Spore.Core.agents;

import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;

public interface IJVNTIPointer {
    IJVNTIPointer addTransformer(SelfTransformer transformer);

    /** Uses the built-in's named class as its key across factory retries. */
    default IJVNTIPointer addTransformer(Class<?> registrationKey, SelfTransformer transformer) {
        return addTransformer(transformer);
    }

    Class<?>[] getAllLoadedClasses();
    boolean isModifiableClass(Class<?> clazz);
    boolean isRetransformClassesSupported();
    boolean isTransformerHookInstalled();
    IJVNTIPointer retransformClasses(Class<?>[] classes);

    IJVNTIPointer allocate();

    IJVNTIPointer deallocate();

    IJVNTIPointer addCapabilities();

    IJVNTIPointer setEventCallbacks();

    IJVNTIPointer setEventNotificationMode();
}
