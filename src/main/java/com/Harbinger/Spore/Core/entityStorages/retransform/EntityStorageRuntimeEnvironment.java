package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.storage.ISporeEntityStorageTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.StorageTransformers;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.server.ServerLifecycleHooks;
import java.util.List;

public final class EntityStorageRuntimeEnvironment implements IEntityStorageRuntimeEnvironment {
    private IEntityStorageClientAccess clientAccess;
    @Override public void prepare() {
        if (!ClassUtil.isHiddenOrFallbackCopy(EntityStorageHooks.INSTANCE.getClass())) {
            throw new IllegalStateException("Entity-storage Hooks factory did not create a hidden instance");
        }
        EntityStorageHooks.INSTANCE.prewarm();
        if (physicalClient() && clientAccess == null) {
            try {
                Class<?> helper = Class.forName(
                        "com.Harbinger.Spore.Core.entityStorages.retransform.client.EntityStorageClientAccess",
                        true, getClass().getClassLoader());
                clientAccess = (IEntityStorageClientAccess) helper.getConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot initialize client storage discovery", e);
            }
        }
    }
    @Override public List<ISporeEntityStorageTransformer> createTransformers() {
        return new StorageTransformers().createHidden();
    }
    @Override public IJVNTIPointer backend() { return JVMTIPointerUtil.newInstance(); }
    @Override public boolean physicalClient() { return FMLEnvironment.dist == Dist.CLIENT; }
    @Override public Object currentClient() { return clientAccess == null ? null : clientAccess.current(); }
    @Override public Object currentServer() {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) return server;
        return clientAccess == null ? null : clientAccess.integratedServer();
    }
    @Override public void execute(Object root, boolean client, Runnable request) {
        if (client) clientAccess.execute(root, request);
        else ((MinecraftServer) root).execute(request);
    }
}
