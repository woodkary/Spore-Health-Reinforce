package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectBidirectionalIterator;

import java.util.Map;

abstract class ProtectedEntityMapBase<V> extends Int2ObjectLinkedOpenHashMap<V> implements ISporeEntityIndex {
    public ProtectedEntityMapBase(Map<? extends Integer, ? extends V> m) {
        super();
        // Adaptation retains raw entries so the cleanup path can still remove their callbacks.
        for (Map.Entry<? extends Integer, ? extends V> entry : m.entrySet()) super.put(entry.getKey().intValue(), entry.getValue());
    }

    public ProtectedEntityMapBase() {
        super();
    }

    public ProtectedEntityMapBase(Int2ObjectMap<V> m, float f) {
        super(m.size(), f);
        for (Int2ObjectMap.Entry<V> entry : m.int2ObjectEntrySet()) super.put(entry.getIntKey(), entry.getValue());
    }

    protected boolean shouldExposeValue(V value) {
        return !com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks.INSTANCE.shouldFilterConsumed(value);
    }

    protected ObjectBidirectionalIterator<Entry<V>> superEntryIterator() {
        return super.int2ObjectEntrySet().iterator();
    }

    protected V rawValue(int key) { return super.get(key); }
    @Override public V sporeRawGet(int key) { return super.get(key); }
    protected boolean rawContains(int key) { return super.containsKey(key); }
    protected V rawRemove(int key) { return super.remove(key); }
}
