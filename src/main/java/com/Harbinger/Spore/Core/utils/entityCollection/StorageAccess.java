package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeCollection;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeMap;
import net.minecraft.world.entity.player.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Per-batch unbound handles. Only physical stores have a clear path. */
final class StorageAccess {
    private static final MethodHandles.Lookup LOOKUP = ClassUtil.getLookup();
    private static final VarHandle ELEMENT = MethodHandles.arrayElementVarHandle(Object[].class);
    private static final Class<?>[] STORES = {
            LinkedHashMap.class, HashMap.class, TreeMap.class, IdentityHashMap.class, EnumMap.class,
            WeakHashMap.class, Hashtable.class, ConcurrentHashMap.class,
            ArrayList.class, LinkedList.class, CopyOnWriteArrayList.class, ArrayDeque.class,
            Vector.class, PriorityQueue.class
    };

    private final Class<?> base;
    private final MethodHandle size;
    private final MethodHandle read;
    private final MethodHandle clear;
    private final MethodHandle conditionalRemove;
    private final MethodHandle flatArray;
    private final boolean map;
    private final boolean fastutil;

    private static MethodHandle special(Class<?> type, String name, Class<?> result, Class<?>... args)
            throws ReflectiveOperationException {
        // Use the declaring implementation as special caller, even for a multi-level subclass.
        return LOOKUP.findSpecial(type, name, MethodType.methodType(result, args), type);
    }

    private static Class<?> storeType(Class<?> type) {
        for (Class<?> known : STORES) if (known.isAssignableFrom(type)) return known;
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getPackageName().startsWith("it.unimi.dsi.fastutil.") &&
                    c.getEnclosingClass() == null && !Modifier.isAbstract(c.getModifiers())) return c;
        }
        return null;
    }

    StorageAccess(Class<?> type) throws ReflectiveOperationException {
        Class<?> store = storeType(type);
        map = Map.class.isAssignableFrom(type);
        fastutil = store != null && store.getPackageName().startsWith("it.unimi.dsi.fastutil.");
        if (store == null) {
            // A custom flat collection is usable only if its entire reference storage can
            // be checked independently against the iterator. Opaque wrappers fail closed.
            if (map || !AbstractCollection.class.isAssignableFrom(type))
                throw new UnsupportedOperationException("opaque container");
            Field array = null;
            for (Class<?> c = type; c != AbstractCollection.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    if (array != null || !Object[].class.isAssignableFrom(f.getType()))
                        throw new UnsupportedOperationException("unverifiable backing");
                    array = f;
                }
            }
            if (array == null) throw new UnsupportedOperationException("unknown storage");
            flatArray = LOOKUP.unreflectGetter(array);
            store = type;
        } else flatArray = null;
        base = store;
        size = special(store, "size", int.class);
        Class<?> clearType = flatArray == null ? store :
                AbstractList.class.isAssignableFrom(store) ? AbstractList.class : AbstractCollection.class;
        clear = special(clearType, "clear", void.class);
        conditionalRemove = store == ConcurrentHashMap.class ?
                special(store, "computeIfPresent", Object.class, Object.class, BiFunction.class) : null;
        if (fastutil && map) {
            // Use the concrete type-specific entry set. Map.entrySet() bridges can call
            // a filtered override, e.g. in the protected entity-by-id map.
            Method entries = null;
            for (Method m : store.getDeclaredMethods()) {
                if (!m.isBridge() && m.getParameterCount() == 0 && m.getName().endsWith("EntrySet")
                        && Set.class.isAssignableFrom(m.getReturnType())) {
                    entries = m;
                    break;
                }
            }
            if (entries == null) throw new UnsupportedOperationException("unknown fastutil entry set");
            read = special(store, entries.getName(), entries.getReturnType());
        } else if (map) read = special(store, "forEach", void.class, BiConsumer.class);
        else if (fastutil || flatArray != null) read = special(store, "iterator", Iterator.class);
        else read = special(store, "toArray", Object[].class);
    }

    private static Object field(Object instance, Class<?> declaring, String name) throws Throwable {
        return LOOKUP.unreflectGetter(declaring.getDeclaredField(name)).invoke(instance);
    }

    static Object inputStorage(Object source) {
        try {
            Class<?> wrapper = Class.forName("java.util.Collections$UnmodifiableCollection");
            while (wrapper.isInstance(source)) source = field(source, wrapper, "c");
            if (source instanceof HashSet<?>) return field(source, HashSet.class, "map");
            if (source instanceof TreeSet<?>) return field(source, TreeSet.class, "m");
            return source;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot isolate input collection", failure);
        }
    }

    Object mutex(ReferenceBatch.Candidate candidate) throws Throwable {
        Object storage = candidate.storage;
        Object mutex = null;
        for (ReferenceBatch.Location location : candidate.locations) {
            if (!location.alias() || location.owner() == null) continue;
            for (Class<?> c = location.owner().getClass(); c != null; c = c.getSuperclass()) {
                if (c.getName().equals("java.util.Collections$SynchronizedCollection") ||
                        c.getName().equals("java.util.Collections$SynchronizedMap")) {
                    Object lock = field(location.owner(), c, "mutex");
                    if (mutex != null && lock != mutex) throw new IllegalStateException("conflicting view locks");
                    mutex = lock;
                }
            }
        }
        return mutex == null ? storage : mutex;
    }

    Object innerLock(Object storage) throws Throwable {
        return base == CopyOnWriteArrayList.class ? field(storage, base, "lock") : storage;
    }

    static final class Members implements BiConsumer<Object, Object>, BiFunction<Object, Object, Object> {
        final IdentityHashMap<Object, Boolean> targets;
        final IdentityHashMap<Object, Object> snapshot;
        int count;
        boolean hit, player, changed, removed;

        Members(IdentityHashMap<Object, Boolean> targets, boolean concurrent) {
            this.targets = targets;
            snapshot = concurrent ? new IdentityHashMap<>() : null;
        }

        void check(Object value) {
            if (SporeJudge.isRealPlayer(value)) player = true;
            if (targets.containsKey(value)) hit = true;
        }

        @Override
        public void accept(Object key, Object value) {
            check(key);
            check(value);
            if (snapshot != null) snapshot.put(key, value);
            count++;
        }

        @Override
        public Object apply(Object key, Object value) {
            if (value != snapshot.get(key) || SporeJudge.isRealPlayer(key) || SporeJudge.isRealPlayer(value)) {
                changed = true;
                return value;
            }
            removed = true;
            return null;
        }
    }

    Members inspect(Object storage, IdentityHashMap<Object, Boolean> targets) throws Throwable {
        int expected = (int) size.invoke(storage);
        Members result = new Members(targets, base == ConcurrentHashMap.class);
        if (map && !fastutil) {
            read.invoke(storage, result);
        } else if (map) {
            for (Object item : (Set<?>) read.invoke(storage)) {
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) item;
                result.accept(entry.getKey(), entry.getValue());
            }
        } else if (fastutil || flatArray != null) {
            Iterator<?> iterator = (Iterator<?>) read.invoke(storage);
            IdentityHashMap<Object, Boolean> visible = flatArray == null ? null : new IdentityHashMap<>();
            while (iterator.hasNext()) {
                if (++result.count > expected) throw new ConcurrentModificationException();
                Object item = iterator.next();
                result.check(item);
                if (visible != null) visible.put(item, Boolean.TRUE);
            }
            if (flatArray != null) {
                Object[] raw = (Object[]) flatArray.invoke(storage);
                for (Object item : raw) {
                    if (SporeJudge.isRealPlayer(item)) result.player = true;
                    if (item != null && !visible.containsKey(item)) result.changed = true;
                }
            }
        } else {
            Object[] values = (Object[]) read.invoke(storage);
            for (Object item : values) result.check(item);
            result.count = values.length;
        }
        if (expected != result.count || expected != (int) size.invoke(storage)) result.changed = true;
        return result;
    }

    private Object actualReceiver(ReferenceBatch.Candidate candidate) throws Throwable {
        Object storage = candidate.storage;
        if (storage instanceof ISporeMap || storage instanceof ISporeCollection) return storage;
        if (storage.getClass() != base) return null;
        for (ReferenceBatch.Location location : candidate.locations) {
            Object alias = location.owner();
            if (location.alias() && (alias instanceof ISporeMap || alias instanceof ISporeCollection)) {
                try {
                    if (field(alias, alias.getClass(), "owner") == storage) return alias;
                } catch (NoSuchFieldException unrelated) {
                    // Not one of the direct Spore delegates. Its view cannot be used for mutation.
                }
            }
        }
        return null;
    }

    boolean actualClear(ReferenceBatch.Candidate candidate) throws Throwable {
        if (base == ConcurrentHashMap.class) return false;
        Object receiver = actualReceiver(candidate);
        if (receiver instanceof ISporeMap<?, ?> proxy) proxy.actualClear();
        else if (receiver instanceof ISporeCollection<?> proxy) proxy.actualClear();
        else return false;
        return true;
    }

    void clear(Object storage, Members checked) throws Throwable {
        if (conditionalRemove != null) {
            // A synchronized(map) block alone does not exclude writers. Never clear a newly
            // inserted key/value that was not in the complete, player-free snapshot.
            Members now = inspect(storage, checked.targets);
            if (now.changed || now.player || !now.snapshot.equals(checked.snapshot))
                throw new ConcurrentModificationException();
            for (Object key : checked.snapshot.keySet()) {
                checked.removed = false;
                conditionalRemove.invoke(storage, key, checked);
                if (checked.changed || !checked.removed) throw new ConcurrentModificationException();
            }
            return;
        }
        clear.invoke(storage);
    }

    Object emptyLike(Object old) throws Throwable {
        Class<?> type = old.getClass();
        if (type == Arrays.asList().getClass()) {
            Object[] array = (Object[]) flatArray.invoke(old);
            return LOOKUP.findConstructor(type, MethodType.methodType(void.class, Object[].class))
                    .invoke(Arrays.copyOf(array, 0));
        }
        Comparator<?> comparator = old instanceof SortedMap<?, ?> sorted ? sorted.comparator() :
                old instanceof SortedSet<?> set ? set.comparator() :
                old instanceof PriorityQueue<?> queue ? queue.comparator() : null;
        Object replacement = comparator == null
                ? LOOKUP.findConstructor(type, MethodType.methodType(void.class)).invoke()
                : LOOKUP.findConstructor(type, MethodType.methodType(void.class, Comparator.class)).invoke(comparator);
        if (fastutil && map) {
            Method getter = base.getMethod("defaultReturnValue");
            Method setter = base.getMethod("defaultReturnValue", getter.getReturnType());
            LOOKUP.unreflect(setter).invoke(replacement, LOOKUP.unreflect(getter).invoke(old));
        }
        return replacement;
    }

    static boolean replace(ReferenceBatch.Location location, Object original, Object replacement) throws Throwable {
        Object owner = location.owner();
        if (owner == null || location.alias()) return false;
        if (location.index() >= 0)
            return ELEMENT.compareAndSet((Object[]) owner, location.index(), original, replacement);
        Field field = location.field();
        if (field == null || Modifier.isFinal(field.getModifiers()) || !field.getType().isInstance(replacement))
            return false;
        VarHandle handle = LOOKUP.unreflectVarHandle(field);
        if (Modifier.isStatic(field.getModifiers()))
            return owner == field.getDeclaringClass() && handle.compareAndSet(original, replacement);
        return handle.compareAndSet(owner, original, replacement);
    }
}
