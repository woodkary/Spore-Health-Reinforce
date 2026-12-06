package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.transformers.storage.ISporeEntityStorageTransformer;
import java.util.List;

/** Scheduling boundary. Object graphs are read only inside the submitted game-thread task. */
public interface IEntityStorageRuntimeEnvironment {
    void prepare();
    List<ISporeEntityStorageTransformer> createTransformers();
    IJVNTIPointer backend();
    boolean physicalClient();
    Object currentServer();
    Object currentClient();
    void execute(Object root, boolean client, Runnable request);
}
