package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.server.level.ChunkMap;

import java.util.Map;

abstract class ProtectedTrackedEntityMapBase extends Int2ObjectOpenHashMap<ChunkMap.TrackedEntity> {
    public ProtectedTrackedEntityMapBase() {
    }

    public ProtectedTrackedEntityMapBase(Map<? extends Integer, ? extends ChunkMap.TrackedEntity> m) {
        super();
        for (Map.Entry<? extends Integer, ? extends ChunkMap.TrackedEntity> entry : m.entrySet()) {
            super.put(entry.getKey().intValue(), entry.getValue());
        }
    }

    public ProtectedTrackedEntityMapBase(Int2ObjectMap<ChunkMap.TrackedEntity> m) {
        super();
        for (Int2ObjectMap.Entry<ChunkMap.TrackedEntity> entry : m.int2ObjectEntrySet()) {
            super.put(entry.getIntKey(), entry.getValue());
        }
    }

    protected boolean shouldExposeValue(ChunkMap.TrackedEntity value) {
        return value != null && !SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value);
    }

    protected ObjectIterator<Entry<ChunkMap.TrackedEntity>> superEntryIterator() {
        return super.int2ObjectEntrySet().iterator();
    }

    protected ChunkMap.TrackedEntity rawValue(int key) { return super.get(key); }
    protected boolean rawContains(int key) { return super.containsKey(key); }
    protected ChunkMap.TrackedEntity rawRemove(int key) { return super.remove(key); }
}
