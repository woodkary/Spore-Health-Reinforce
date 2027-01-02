package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;

import java.util.Collection;

/** Lifecycle contract for the background client EntityRenderer scanner (hidden-class compatible). */
public interface IClientEntityRendererScanner {
    void markAlreadyTransformed(Collection<Class<?>> classes);

    void start(IJVNTIPointer backend, boolean useVmRedefine, IRendererRetransformDelegate delegate);

    void stop();

    boolean isRunning();

    int workerStarts();

    RendererClassStatus status(Class<?> type);
}
