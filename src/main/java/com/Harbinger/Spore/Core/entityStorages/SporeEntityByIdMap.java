package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.Harbinger.Spore.Sentities.BaseEntities.IDieWithDiscardEntity;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.*;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityAccess;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.Comparator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Predicate;

public final class SporeEntityByIdMap<V extends EntityAccess> extends ProtectedEntityMapBase<V> implements ISporeEntityStorage {
    private static final Class<? extends Int2ObjectMap<? extends EntityAccess>> mapClass= (Class<? extends Int2ObjectMap<? extends EntityAccess>>) BytecodeUtil.resolveHiddenClassOrSelf(
            SporeEntityByIdMap.class
    );
    private static MethodHandle noArg= MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            mapClass,
            SporeEntityByIdMap.class
    );
    private static MethodHandle mapArg= MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            mapClass,
            SporeEntityByIdMap.class,
            Map.class
    );
    private static MethodHandle i2oMapArg= MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            mapClass,
            SporeEntityByIdMap.class,
            Int2ObjectMap.class
    );
    private transient ProtectedEntrySet<V> protectedEntries;
    private transient ObjectCollection<V> protectedValues;
    private transient it.unimi.dsi.fastutil.ints.IntSortedSet protectedKeys;
    public static <V extends EntityAccess> Int2ObjectMap<V> newInstance(Int2ObjectMap<V> m){
        if (m instanceof ISporeEntityStorage) return m;
        i2oMapArg= MethodHandleUtil.INSTANCE.ensureConstructor(
                i2oMapArg,
                mapClass,
                SporeEntityByIdMap.class,
                Int2ObjectMap.class
        );
        if(i2oMapArg!=null){
            try{
                return (Int2ObjectMap<V>) i2oMapArg.invoke(m);
            } catch (Throwable t) {
                LogUtil.errorf("failed to new SporeEntityByIdMap instance", t.getMessage());
            }
        }
        return new SporeEntityByIdMap<>(m);
    }

    public SporeEntityByIdMap() {}
    public static <V extends EntityAccess> Int2ObjectMap<V> newInstance(){
        noArg= MethodHandleUtil.INSTANCE.ensureConstructor(
                noArg,
                mapClass,
                SporeEntityByIdMap.class
        );
        if(noArg!=null){
            try{
                return (Int2ObjectMap<V>) noArg.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to new SporeEntityByIdMap instance", t.getMessage());
            }
        }
        return new SporeEntityByIdMap<>();
    }
    public static <V extends EntityAccess> Int2ObjectMap<V> newInstance(Map<? extends Integer, ? extends V> m){
        if (m instanceof ISporeEntityStorage && m instanceof Int2ObjectMap<?>) return (Int2ObjectMap<V>) m;
        mapArg= MethodHandleUtil.INSTANCE.ensureConstructor(
                mapArg,
                mapClass,
                SporeEntityByIdMap.class,
                Map.class
        );
        if(mapArg!=null){
            try{
                return (Int2ObjectMap<V>) mapArg.invoke(m);
            } catch (Throwable t) {
                LogUtil.errorf("failed to new SporeEntityByIdMap instance", t.getMessage());
            }
        }
        return new SporeEntityByIdMap<>(m);
    }

    public SporeEntityByIdMap(Map<? extends Integer, ? extends V> m) {
        super(m);
    }

    public SporeEntityByIdMap(Int2ObjectMap<V> m) {
        super(m);
    }
    @Override
    public ObjectCollection<V> values() {
        if (protectedValues == null) {
            protectedValues = new ProtectedValuesView<>(this);
        }
        return protectedValues;
    }
    @Override
    public V remove(int k) {
        V res=super.remove(k);
        if(res instanceof LivingEntity liv&&EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(liv)>0.0f&&liv instanceof IDieWithDiscardEntity special&&!special.isSpecialDefasd()&&StackTraceUtil.isCallFromOther()){
            //SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastth(liv,0.0f);
            DamageSource source = liv.lastDamageSource != null ? liv.lastDamageSource : liv.damageSources().cactus();
            special.specialDee(source);
            HeasdalthUtil.INSTANCE.genericDie(liv, source);
        }
        return res;
    }

    @Override
    public void putAll(Map<? extends Integer, ? extends V> m) {
        if (m instanceof ProtectedEntityMapBase protectedMap) {
            ObjectBidirectionalIterator<Entry<V>> it = protectedMap.superEntryIterator();
            while (it.hasNext()) {
                Int2ObjectMap.Entry<V> entry = it.next();
                int key1 = entry.getIntKey();
                V value1 = entry.getValue();
                if(!SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(key1)&&!SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value1)){
                    super.put(key1, value1);
                }
            }
            return;
        }
        for (Map.Entry<? extends Integer, ? extends V> entry : m.entrySet()) {
            int key1 = entry.getKey();
            V value1 = entry.getValue();
            if(!SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(key1)&&!SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value1)){
                super.put(key1, value1);
            }
        }
    }
    @Override
    public V put(int k, V t) {
        if(SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(k) || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(t)) {
            return t;
        }
        return super.put(k, t);
    }
    @Override
    public V get(int k) {
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(k)) return null;
        V value = super.get(k);
        return shouldExposeValue(value) ? value : null;
    }

    @Override
    public boolean containsKey(int k) {
        return !SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(k) && super.containsKey(k)
                && shouldExposeValue(super.get(k));
    }

    @Override
    public V getOrDefault(int k, V defaultValue) {
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(k)) return defaultValue;
        V value = super.getOrDefault(k, defaultValue);
        return shouldExposeValue(value) ? value : defaultValue;
    }

    @Override public int size() { return int2ObjectEntrySet().size(); }
    @Override public boolean isEmpty() { return !int2ObjectEntrySet().iterator().hasNext(); }
    @Override public void forEach(java.util.function.BiConsumer<? super Integer, ? super V> consumer) {
        java.util.Objects.requireNonNull(consumer);
        ObjectBidirectionalIterator<Entry<V>> iterator = int2ObjectEntrySet().iterator();
        while (iterator.hasNext()) {
            Entry<V> entry = iterator.next();
            consumer.accept(entry.getIntKey(), entry.getValue());
        }
    }

    @Override
    public boolean containsValue(Object v) {
        return !SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(v)&&super.containsValue(v);
    }

    @Override
    public FastSortedEntrySet<V> int2ObjectEntrySet() {
        if (protectedEntries == null) {
            protectedEntries = new ProtectedEntrySet<>(this);
        }
        return protectedEntries;
    }

    @Override public it.unimi.dsi.fastutil.ints.IntSortedSet keySet() {
        if (protectedKeys == null) protectedKeys = new ProtectedKeySet<>(this);
        return protectedKeys;
    }

    public static final class ProtectedKeySet<V> extends it.unimi.dsi.fastutil.ints.AbstractIntSortedSet {
        private final ProtectedEntityMapBase<V> owner;
        public ProtectedKeySet(ProtectedEntityMapBase<V> owner) { this.owner = owner; }
        @Override public it.unimi.dsi.fastutil.ints.IntBidirectionalIterator iterator() {
            return new ProtectedKeyIterator<>(owner.int2ObjectEntrySet().iterator());
        }
        @Override public it.unimi.dsi.fastutil.ints.IntBidirectionalIterator iterator(int from) {
            throw new UnsupportedOperationException();
        }
        @Override public int size() { return owner.size(); }
        @Override public boolean contains(int key) { return owner.containsKey(key); }
        @Override public boolean remove(int key) {
            boolean present = owner.rawContains(key);
            owner.rawRemove(key);
            return present;
        }
        @Override public void clear() { owner.clear(); }
        @Override public int firstInt() { return iterator().nextInt(); }
        @Override public int lastInt() {
            it.unimi.dsi.fastutil.ints.IntBidirectionalIterator iterator = iterator();
            int value = iterator.nextInt();
            while (iterator.hasNext()) value = iterator.nextInt();
            return value;
        }
        @Override public it.unimi.dsi.fastutil.ints.IntComparator comparator() { return null; }
        @Override public it.unimi.dsi.fastutil.ints.IntSortedSet subSet(int from, int to) { throw new UnsupportedOperationException(); }
        @Override public it.unimi.dsi.fastutil.ints.IntSortedSet headSet(int to) { throw new UnsupportedOperationException(); }
        @Override public it.unimi.dsi.fastutil.ints.IntSortedSet tailSet(int from) { throw new UnsupportedOperationException(); }
    }

    public static final class ProtectedKeyIterator<V> implements it.unimi.dsi.fastutil.ints.IntBidirectionalIterator {
        private final ObjectBidirectionalIterator<Entry<V>> entries;
        public ProtectedKeyIterator(ObjectBidirectionalIterator<Entry<V>> entries) { this.entries = entries; }
        @Override public boolean hasNext() { return entries.hasNext(); }
        @Override public int nextInt() { return entries.next().getIntKey(); }
        @Override public boolean hasPrevious() { return entries.hasPrevious(); }
        @Override public int previousInt() { return entries.previous().getIntKey(); }
        @Override public void remove() { entries.remove(); }
    }

    // ============================================================
    //                 ProtectedEntrySet
    // ============================================================
    private static final class ProtectedEntrySet<V>
            extends AbstractObjectSet<Entry<V>>
            implements FastSortedEntrySet<V> {
        private final ProtectedEntityMapBase<V> owner;

        private ProtectedEntrySet(ProtectedEntityMapBase<V> owner) {
            this.owner = owner;
        }

        @Override
        public ObjectBidirectionalIterator<Entry<V>> iterator(Entry<V> entry) {
            // LinkedOpenHashMap 不支持从指定 entry 开始的迭代
            throw new UnsupportedOperationException();
        }

        @Override
        public ObjectBidirectionalIterator<Entry<V>> iterator() {
            return ProtectedIterator.newInstance(owner, owner.superEntryIterator());
        }

        @Override
        public int size() {
            int count = 0;
            ObjectBidirectionalIterator<Entry<V>> it = owner.superEntryIterator();
            while (it.hasNext()) {
                Entry<V> e = it.next();
                if (!SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(e.getIntKey()) && owner.shouldExposeValue(e.getValue())) {
                    count++;
                }
            }
            return count;
        }

        @Nullable
        @Override
        public Comparator<? super Entry<V>> comparator() {
            // LinkedOpenHashMap 是插入顺序，不支持排序
            return null;
        }

        @Override
        public ObjectSortedSet<Entry<V>> subSet(Entry<V> from, Entry<V> to) {
            throw new UnsupportedOperationException("subSet not supported.");
        }

        @Override
        public ObjectSortedSet<Entry<V>> headSet(Entry<V> to) {
            throw new UnsupportedOperationException("headSet not supported.");
        }

        @Override
        public ObjectSortedSet<Entry<V>> tailSet(Entry<V> from) {
            throw new UnsupportedOperationException("tailSet not supported.");
        }

        @Override
        public Entry<V> first() {
            return iterator().next();
        }

        @Override
        public Entry<V> last() {
            ObjectBidirectionalIterator<Entry<V>> iterator = iterator();
            Entry<V> result = iterator.next();
            while (iterator.hasNext()) result = iterator.next();
            return result;
        }

        @Override
        public ObjectBidirectionalIterator<Entry<V>> fastIterator() {
            return iterator();
        }

        @Override
        public ObjectBidirectionalIterator<Entry<V>> fastIterator(Entry<V> entry) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean remove(Object o) {
            if (!(o instanceof Entry<?> e)) return false;
            int key = e.getIntKey();
            return owner.remove(key) != null;
        }

        @Override
        public boolean removeIf(Predicate<? super Entry<V>> filter) {
            boolean changed = false;
            ObjectIterator<Entry<V>> it = iterator();

            while (it.hasNext()) {
                Entry<V> entry = it.next();
                if (filter.test(entry)) {
                    it.remove();
                    changed = true;
                }
            }
            return changed;
        }
    }



    // ============================================================
    //                 ProtectedIterator
    // ============================================================
    private static final class ProtectedIterator<V> implements ObjectBidirectionalIterator<Entry<V>> {
        private static final Class<? extends ObjectBidirectionalIterator<?>> iteratorClass =
                (Class<? extends ObjectBidirectionalIterator<?>>) BytecodeUtil.resolveHiddenClassOrSelf(
                        ProtectedIterator.class,
                        ProtectedEntityMapBase.class,
                        ObjectBidirectionalIterator.class
                );
        private static MethodHandle constructor;
        static {
            try {
                constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                        null,
                        iteratorClass,
                        ProtectedIterator.class,
                        ProtectedEntityMapBase.class,
                        ObjectBidirectionalIterator.class
                );
            } catch (Throwable t) {
                constructor = null;
                LogUtil.errorf("failed to eager init hidden ProtectedIterator constructor, %s", t.getMessage());
            }
        }

        public static <V> ObjectBidirectionalIterator<Entry<V>> newInstance(
                ProtectedEntityMapBase<V> owner,
                ObjectBidirectionalIterator<Entry<V>> delegate
        ) {
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    constructor,
                    iteratorClass,
                    ProtectedIterator.class,
                    ProtectedEntityMapBase.class,
                    ObjectBidirectionalIterator.class
            );
            if (constructor != null) {
                try {
                    return (ObjectBidirectionalIterator<Entry<V>>) constructor.invoke(owner, delegate);
                } catch (Throwable t) {
                    LogUtil.errorf("failed to create hidden ProtectedIterator, %s", t.getMessage());
                }
            }
            return new ProtectedIterator<>(owner, delegate);
        }

        private final ProtectedEntityMapBase<V> owner;
        private final java.util.List<Integer> keys = new java.util.ArrayList<>();
        private int cursor;
        private int lastIndex = -1;

        ProtectedIterator(ProtectedEntityMapBase<V> owner, ObjectBidirectionalIterator<Entry<V>> delegate) {
            this.owner = owner;
            while (delegate.hasNext()) keys.add(delegate.next().getIntKey());
        }

        private boolean visible(int index) {
            int key = keys.get(index);
            return owner.rawContains(key) && !SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(key)
                    && owner.shouldExposeValue(owner.rawValue(key));
        }

        @Override public boolean hasNext() {
            for (int i = cursor; i < keys.size(); ++i) if (visible(i)) return true;
            return false;
        }

        @Override public Entry<V> next() {
            while (cursor < keys.size()) {
                int index = cursor++;
                if (visible(index)) {
                    lastIndex = index;
                    return new StorageEntry<>(owner, keys.get(index));
                }
            }
            throw new NoSuchElementException();
        }

        @Override public boolean hasPrevious() {
            for (int i = cursor - 1; i >= 0; --i) if (visible(i)) return true;
            return false;
        }

        @Override public Entry<V> previous() {
            while (cursor > 0) {
                int index = --cursor;
                if (visible(index)) {
                    lastIndex = index;
                    return new StorageEntry<>(owner, keys.get(index));
                }
            }
            throw new NoSuchElementException();
        }

        @Override public void remove() {
            if (lastIndex < 0) throw new IllegalStateException();
            owner.rawRemove(keys.remove(lastIndex).intValue());
            if (lastIndex < cursor) --cursor;
            lastIndex = -1;
        }
    }

    public static final class StorageEntry<V> implements Entry<V> {
        private final ProtectedEntityMapBase<V> owner;
        private final int key;
        StorageEntry(ProtectedEntityMapBase<V> owner, int key) { this.owner = owner; this.key = key; }
        @Override public int getIntKey() { return key; }
        @Override public V getValue() { return owner.get(key); }
        @Override public V setValue(V value) { return owner.put(key, value); }
        @Override public boolean equals(Object other) {
            return other instanceof Map.Entry<?, ?> entry && java.util.Objects.equals(entry.getKey(), key)
                    && java.util.Objects.equals(entry.getValue(), getValue());
        }
        @Override public int hashCode() { return Integer.hashCode(key) ^ java.util.Objects.hashCode(getValue()); }
    }
    private static final class ProtectedValuesView<V> extends AbstractObjectCollection<V> {
        private final ProtectedEntityMapBase<V> owner;

        private ProtectedValuesView(ProtectedEntityMapBase<V> owner) {
            this.owner = owner;
        }

        @Override
        public ObjectIterator<V> iterator() {
            return ProtectedValuesIterator.newInstance(owner.int2ObjectEntrySet().iterator());
        }

        @Override
        public int size() {
            int count = 0;
            ObjectIterator<V> it = iterator();
            while (it.hasNext()) {
                it.next();
                count++;
            }
            return count;
        }
    }
    private static final class ProtectedValuesIterator<V> implements ObjectIterator<V> {
        private static final Class<? extends ObjectIterator<?>> iteratorClass =
                (Class<? extends ObjectIterator<?>>) BytecodeUtil.resolveHiddenClassOrSelf(
                        ProtectedValuesIterator.class,
                        ObjectBidirectionalIterator.class
                );
        private static MethodHandle constructor;
        static {
            try {
                constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                        null,
                        iteratorClass,
                        ProtectedValuesIterator.class,
                        ObjectBidirectionalIterator.class
                );
            } catch (Throwable t) {
                constructor = null;
                LogUtil.errorf("failed to eager init hidden ProtectedValuesIterator constructor, %s", t.getMessage());
            }
        }

        public static <V> ObjectIterator<V> newInstance(ObjectBidirectionalIterator<Entry<V>> entryIt) {
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    constructor,
                    iteratorClass,
                    ProtectedValuesIterator.class,
                    ObjectBidirectionalIterator.class
            );
            if (constructor != null) {
                try {
                    return (ObjectIterator<V>) constructor.invoke(entryIt);
                } catch (Throwable t) {
                    LogUtil.errorf("failed to create hidden ProtectedValuesIterator, %s", t.getMessage());
                }
            }
            return new ProtectedValuesIterator<>(entryIt);
        }

        private final ObjectBidirectionalIterator<Entry<V>> entryIt;

        private ProtectedValuesIterator(ObjectBidirectionalIterator<Entry<V>> entryIt) {
            this.entryIt = entryIt;
        }

        @Override
        public boolean hasNext() {
            return entryIt.hasNext();
        }

        @Override
        public V next() {
            return entryIt.next().getValue();
        }

        @Override
        public void remove() {
            entryIt.remove();
        }
    }
}
