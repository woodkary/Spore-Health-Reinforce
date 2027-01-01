package com.Harbinger.Spore.Core.agents.transformers.storage;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import java.util.ArrayList;
import java.util.List;
import java.io.InputStream;

/** Creation is explicit; constructors never install hooks or start a worker. */
public final class StorageTransformers {
    /** Resolve patch machinery and frame metadata while every class still has its original flags. */
    public void prewarm(ClassLoader loader, List<ISporeEntityStorageTransformer> transformers, boolean physicalClient) {
        for (ISporeEntityStorageTransformer transformer : transformers) {
            String resource = transformer.targetInternalName();
            if (resource.startsWith("net/minecraft/client/") && !physicalClient) continue;
            if (resource.isEmpty()) resource = "net/minecraft/world/level/Level";
            if (resource.equals(StorageRole.GETTER.target())) resource = "net/minecraft/world/level/entity/LevelEntityGetterAdapter";
            try (InputStream input = loader == null ? ClassLoader.getSystemResourceAsStream(resource + ".class")
                    : loader.getResourceAsStream(resource + ".class")) {
                if (input == null) {
                    if (resource.equals(StorageRole.ENTITY_LIST_COMMAND.target())) continue;
                    throw new IllegalStateException("Missing entity-storage prewarm classfile " + resource);
                }
                transformer.transform(loader, resource, input.readAllBytes(), null);
            } catch (java.io.IOException failure) {
                throw new IllegalStateException("Cannot prepare entity-storage transformer " + transformer.responsibility(), failure);
            }
        }
    }

    public boolean hasExternalGetterCalls(ClassLoader loader, byte[] bytes, Class<?> actualClass) {
        return new SporeEntityStorageExternalGetterTransformer().hasExternalGetterCalls(loader, bytes, actualClass);
    }

    public List<ISporeEntityStorageTransformer> createHidden() {
        List<ISporeEntityStorageTransformer> result = new ArrayList<>();
        for (Class<? extends ISporeEntityStorageTransformer> implementation : implementations()) {
            ISporeEntityStorageTransformer transformer = BytecodeUtil.createHiddenSingletonInstance(
                    ISporeEntityStorageTransformer.class, implementation);
            if (!ClassUtil.isHiddenOrFallbackCopy(transformer.getClass())) {
                throw new IllegalStateException("Entity-storage transformer is not hidden: " + implementation.getName());
            }
            result.add(transformer);
        }
        return List.copyOf(result);
    }

    public List<Class<? extends ISporeEntityStorageTransformer>> implementations() {
        return List.of(
                SporeEntityStorageClassInstanceMultiMapTransformer.class,
                SporeEntityStorageEntitySectionTransformer.class,
                SporeEntityStorageEntitySectionStorageTransformer.class,
                SporeEntityStorageEntityLookupTransformer.class,
                SporeEntityStorageLevelEntityGetterTransformer.class,
                SporeEntityStorageEntityTickListTransformer.class,
                SporeEntityStoragePersistentManagerTransformer.class,
                SporeEntityStorageTransientManagerTransformer.class,
                SporeEntityStorageChunkMapTransformer.class,
                SporeEntityStorageTrackedEntityTransformer.class,
                SporeEntityStorageLevelTransformer.class,
                SporeEntityStorageServerLevelTransformer.class,
                SporeEntityStorageClientLevelTransformer.class,
                SporeEntityStorageEntitySelectorTransformer.class,
                SporeEntityStorageEntityArgumentTransformer.class,
                SporeEntityStorageMessageArgumentPartTransformer.class,
                SporeEntityStorageScoreHolderSelectorResultTransformer.class,
                SporeEntityStorageGameProfileSelectorResultTransformer.class,
                SporeEntityStorageEntityDataSourceTransformer.class,
                SporeEntityStorageScoreContentsTransformer.class,
                SporeEntityStorageSelectorContentsTransformer.class,
                SporeEntityStorageEntityListCommandTransformer.class,
                SporeEntityStorageExternalGetterTransformer.class,
                SporeEntityStorageMinecraftServerTransformer.class,
                SporeEntityStorageMinecraftTransformer.class
        );
    }
}
