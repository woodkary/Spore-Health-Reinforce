package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import net.minecraft.world.level.entity.EntityAccess;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

abstract class ProtectedUUIDHashMapBase<V extends EntityAccess> extends HashMap<UUID, V> {
    protected boolean shouldExposeValue(V value) {
        return !com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks.INSTANCE.shouldFilterConsumed(value);
    }

    public ProtectedUUIDHashMapBase() {
    }

    public ProtectedUUIDHashMapBase(Map<? extends UUID, ? extends V> m) {
        super(m);
    }

    protected V rawValue(UUID key) { return super.get(key); }
    protected boolean rawContains(UUID key) { return super.containsKey(key); }
    protected V rawRemove(UUID key) { return super.remove(key); }
}
