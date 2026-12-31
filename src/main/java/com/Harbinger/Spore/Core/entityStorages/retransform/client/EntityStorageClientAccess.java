package com.Harbinger.Spore.Core.entityStorages.retransform.client;

import com.Harbinger.Spore.Core.entityStorages.retransform.IEntityStorageClientAccess;
import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageFields;
import net.minecraft.client.Minecraft;

/** No storage getter or tick is called from the worker. */
public final class EntityStorageClientAccess implements IEntityStorageClientAccess {
    private final EntityStorageFields fields = new EntityStorageFields();
    @Override public Object current() { return Minecraft.getInstance(); }
    @Override public Object integratedServer() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            return minecraft == null ? null : fields.read(Minecraft.class, minecraft, "singleplayerServer", "f_91007_");
        } catch (Throwable ignored) {
            return null;
        }
    }
    @Override public void execute(Object client, Runnable request) { ((Minecraft) client).execute(request); }
}
