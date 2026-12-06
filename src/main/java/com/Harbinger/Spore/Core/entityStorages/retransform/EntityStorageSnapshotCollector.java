package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.entityStorages.ISporeEntityGetter;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Game-thread-only graph capture. The result contains classes, never worlds/entities.
 * Object identity and class identity are deliberately separate: two instances of the
 * same class can contain completely different late-installed storage implementations.
 */
public final class EntityStorageSnapshotCollector {
    public enum Role { SERVER, CLIENT, SERVER_LEVEL, CLIENT_LEVEL, TICK_LIST, PERSISTENT, TRANSIENT,
        LOOKUP, SECTION_STORAGE, SECTION, MULTIMAP, GETTER, CHUNK_SOURCE, CHUNK_MAP, TRACKED, INDEX, CALLBACK }
    private record Node(Object value, Role role) { }
    private record Deferred(WeakReference<Object> value, Role role) { }
    private final int nodeBudget;
    private final int mapBudget;
    private final boolean adaptSections;
    private final ReferenceQueue<Object> staleMaps = new ReferenceQueue<>();
    private final Map<IdentityRef, Position> positions = new LinkedHashMap<>();
    private final ArrayDeque<Deferred> deferred = new ArrayDeque<>();
    private WeakReference<Object> lastRoot = new WeakReference<>(null);
    private WeakReference<Object> lastClientLevel = new WeakReference<>(null);

    public EntityStorageSnapshotCollector() { this(1024, 128, true); }
    public EntityStorageSnapshotCollector(int nodeBudget, int mapBudget, boolean adaptSections) {
        if (nodeBudget < 1 || mapBudget < 1) throw new IllegalArgumentException("Capture budgets must be positive");
        this.nodeBudget = nodeBudget;
        this.mapBudget = mapBudget;
        this.adaptSections = adaptSections;
    }

    public synchronized Set<Class<?>> capture(Object root, boolean client) {
        return capture(root, client ? Role.CLIENT : Role.SERVER);
    }

    public synchronized Set<Class<?>> capture(Object root, Role rootRole) {
        Object clientLevel = root != null && rootRole == Role.CLIENT ? read(root, "level", "f_91073_") : null;
        if (lastRoot.get() != root || rootRole == Role.CLIENT && lastClientLevel.get() != clientLevel) clear();
        lastRoot = new WeakReference<>(root);
        lastClientLevel = new WeakReference<>(clientLevel);
        Set<Class<?>> classes = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Node> queue = new ArrayDeque<>();
        int carry = Math.min(deferred.size(), Math.max(1, nodeBudget / 2));
        while (carry-- > 0) {
            Deferred next = deferred.removeFirst();
            enqueue(queue, next.value().get(), next.role());
        }
        enqueue(queue, root, rootRole);
        int remaining = nodeBudget;
        while (!queue.isEmpty() && remaining-- > 0) {
            Node node = queue.removeFirst();
            Object value = node.value();
            if (!seen.add(value)) continue;
            classes.add(value.getClass());
            switch (node.role()) {
                case SERVER -> mapValues(queue, read(value, "levels", "f_129762_"), Role.SERVER_LEVEL, classes);
                case CLIENT -> enqueue(queue, read(value, "level", "f_91073_"), Role.CLIENT_LEVEL);
                case SERVER_LEVEL -> {
                    enqueue(queue, read(value, "entityTickList", "f_143243_"), Role.TICK_LIST);
                    enqueue(queue, read(value, "entityManager", "f_143244_"), Role.PERSISTENT);
                    enqueue(queue, read(value, "chunkSource", "f_8547_"), Role.CHUNK_SOURCE);
                }
                case CLIENT_LEVEL -> {
                    enqueue(queue, read(value, "tickingEntities", "f_171630_"), Role.TICK_LIST);
                    enqueue(queue, read(value, "entityStorage", "f_171631_"), Role.TRANSIENT);
                }
                case TICK_LIST -> {
                    enqueue(queue, read(value, "active", "f_156903_"), Role.INDEX);
                    enqueue(queue, read(value, "passive", "f_156904_"), Role.INDEX);
                    enqueue(queue, read(value, "iterated", "f_156905_"), Role.INDEX);
                }
                case PERSISTENT -> {
                    enqueue(queue, read(value, "visibleEntityStorage", "f_157494_"), Role.LOOKUP);
                    enqueue(queue, read(value, "sectionStorage", "f_157495_"), Role.SECTION_STORAGE);
                    enqueue(queue, read(value, "entityGetter", "f_157496_"), Role.GETTER);
                    enqueue(queue, read(value, "callbacks", "f_157492_"), Role.CALLBACK);
                    enqueue(queue, read(value, "knownUuids", "f_157491_"), Role.INDEX);
                }
                case TRANSIENT -> {
                    enqueue(queue, read(value, "entityStorage", "f_157637_"), Role.LOOKUP);
                    enqueue(queue, read(value, "sectionStorage", "f_157638_"), Role.SECTION_STORAGE);
                    enqueue(queue, read(value, "entityGetter", "f_157640_"), Role.GETTER);
                    enqueue(queue, read(value, "callbacks", "f_157636_"), Role.CALLBACK);
                }
                case LOOKUP -> {
                    enqueue(queue, read(value, "byId", "f_156807_"), Role.INDEX);
                    enqueue(queue, read(value, "byUuid", "f_156808_"), Role.INDEX);
                }
                case SECTION_STORAGE -> mapValues(queue, read(value, "sections", "f_156852_"), Role.SECTION, classes);
                case SECTION -> {
                    if (adaptSections) EntityStorageHooks.INSTANCE.normalizeEntitySectionObject(value);
                    enqueue(queue, read(value, "storage", "f_156827_"), Role.MULTIMAP);
                }
                case GETTER -> {
                    if (value instanceof ISporeEntityGetter<?> wrapper) {
                        enqueue(queue, wrapper.sporeOwner(), Role.GETTER);
                        enqueue(queue, wrapper.sporeLookup(), Role.LOOKUP);
                        enqueue(queue, wrapper.sporeSections(), Role.SECTION_STORAGE);
                    } else {
                        enqueue(queue, read(value, "visibleEntities", "f_156940_"), Role.LOOKUP);
                        enqueue(queue, read(value, "sectionStorage", "f_156941_"), Role.SECTION_STORAGE);
                    }
                }
                case CHUNK_SOURCE -> enqueue(queue, read(value, "chunkMap", "f_8325_"), Role.CHUNK_MAP);
                case CHUNK_MAP -> mapValues(queue, read(value, "entityMap", "f_140150_"), Role.TRACKED, classes);
                case TRACKED -> enqueue(queue, read(value, "serverEntity", "f_140471_"), Role.CALLBACK);
                case CALLBACK -> {
                    // Known project callback wrappers may conceal a third-party callback.
                    String name = value.getClass().getName();
                    if (name.startsWith("com.Harbinger.Spore.Core.entityStorages.")) {
                        enqueue(queue, read(value, "owner"), Role.CALLBACK);
                    }
                }
                case MULTIMAP, INDEX -> { /* Roles are recorded, not globally rewritten as maps. */ }
            }
        }
        while (!queue.isEmpty() && deferred.size() < nodeBudget) {
            Node next = queue.removeFirst();
            deferred.addLast(new Deferred(new WeakReference<>(next.value()), next.role()));
        }
        return classes;
    }

    public synchronized void clear() {
        positions.clear(); deferred.clear(); lastRoot.clear(); lastClientLevel.clear();
        while (staleMaps.poll() != null) { }
    }

    public boolean hasClientWorld(Object client) { return client != null && read(client, "level", "f_91073_") != null; }

    private void enqueue(ArrayDeque<Node> queue, Object value, Role role) {
        if (value == null) return;
        if (queue.size() < nodeBudget) queue.addLast(new Node(value, role));
        else if (deferred.size() < nodeBudget) deferred.addLast(new Deferred(new WeakReference<>(value), role));
    }

    private void mapValues(ArrayDeque<Node> queue, Object value, Role role, Set<Class<?>> classes) {
        if (!(value instanceof Map<?, ?> map)) return;
        classes.add(value.getClass());
        Position position = position(map);
        // Vanilla and project maps use open-addressed fastutil storage. Inspect its raw
        // table in bounded slices, without invoking filtered values()/iterator() methods.
        Class<?> base = value.getClass();
        while (base != null && !base.getName().equals("it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap")
                && !base.getName().equals("it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap")) base = base.getSuperclass();
        Object raw = base == null ? null : readDeclared(base, value, "value");
        if (raw instanceof Object[] table) {
            if (position.offset >= table.length) position.offset = 0;
            int count = Math.min(mapBudget, table.length);
            for (int i = 0; i < count && table.length > 0 && queue.size() < nodeBudget; i++) {
                enqueue(queue, table[position.offset], role);
                position.offset = (position.offset + 1) % table.length;
            }
            return;
        }
        if (map instanceof java.util.HashMap<?, ?>) {
            // HashMap/LinkedHashMap iterators fail after any structural change. Walk
            // their raw buckets on the owner thread so a busy map keeps making
            // progress, including subclasses with filtered collection views.
            Object buckets = readDeclared(java.util.HashMap.class, map, "table");
            if (buckets instanceof Object[] table && table.length > 0) {
                if (position.table.get() != table) {
                    position.table = new WeakReference<>(table);
                    position.chain.clear();
                    position.offset %= table.length;
                }
                Object entry = position.chain.get();
                int work = 0, bucketsVisited = 0;
                while (work < mapBudget && queue.size() < nodeBudget) {
                    if (entry == null) {
                        if (bucketsVisited++ >= table.length) break;
                        entry = table[position.offset];
                        position.offset = (position.offset + 1) % table.length;
                        work++;
                        if (entry == null) continue;
                        if (work == mapBudget) break;
                    }
                    enqueue(queue, read(entry, "value"), role);
                    entry = read(entry, "next");
                    work++;
                }
                position.chain = new WeakReference<>(entry);
            }
            return;
        }
        // An arbitrary third-party Map is traversed only on its owning game thread.
        // Keep the continuation weak so neither it nor the cursor can retain a world.
        Iterator<?> iterator = position.iterator.get();
        try {
            if (iterator == null) {
                iterator = map.values().iterator();
                position.skipRemaining = position.offset;
            }
            int count = 0;
            // Recovery is work too. A collected/invalidated iterator must never
            // cause an unbounded prefix walk in one game-thread capture.
            while (count < mapBudget && position.skipRemaining > 0 && iterator.hasNext()) {
                iterator.next(); position.skipRemaining--; count++;
            }
            while (count < mapBudget && position.skipRemaining == 0 && queue.size() < nodeBudget && iterator.hasNext()) {
                enqueue(queue, iterator.next(), role);
                position.offset++; count++;
            }
            if (!iterator.hasNext()) { position.offset = 0; position.skipRemaining = 0; position.iterator.clear(); }
            else position.iterator = new WeakReference<>(iterator);
        } catch (java.util.ConcurrentModificationException changed) {
            // Retain the logical position. Continuously modified opaque maps may
            // still need a stable interval; known vanilla maps use raw slices above.
            position.iterator.clear();
        }
    }

    private Position position(Object map) {
        Object stale;
        while ((stale = staleMaps.poll()) != null) positions.remove(stale);
        IdentityRef key = new IdentityRef(map, staleMaps);
        Position result = positions.get(key);
        if (result == null) {
            // Do not evict live unfinished cursors: a large graph would repeatedly
            // restart each map at zero. Weak identity keys release unloaded worlds.
            result = new Position();
            positions.put(key, result);
        }
        return result;
    }

    private Object read(Object receiver, String... names) {
        ArrayDeque<Class<?>> hierarchy = new ArrayDeque<>();
        for (Class<?> type = receiver.getClass(); type != null; type = type.getSuperclass()) hierarchy.addFirst(type);
        // Prefer the actual base storage field over an unrelated shadow field in a mod subclass.
        for (Class<?> type : hierarchy) {
            for (String name : names) {
                try {
                    Field field = type.getDeclaredField(name);
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    if (field.trySetAccessible()) return field.get(receiver);
                    return ClassUtil.getFieldValue(field, receiver);
                } catch (NoSuchFieldException ignored) { }
                catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot read storage field " + name, failure); }
            }
        }
        return null;
    }

    private Object readDeclared(Class<?> owner, Object receiver, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            if (field.trySetAccessible()) return field.get(receiver);
            return ClassUtil.getFieldValue(field, receiver);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("Cannot inspect storage table", failure); }
    }

    private static final class Position {
        private int offset;
        private int skipRemaining;
        private WeakReference<Iterator<?>> iterator = new WeakReference<>(null);
        private WeakReference<Object> table = new WeakReference<>(null);
        private WeakReference<Object> chain = new WeakReference<>(null);
    }
    private static final class IdentityRef extends WeakReference<Object> {
        private final int hash;
        private IdentityRef(Object value, ReferenceQueue<Object> queue) { super(value, queue); hash = System.identityHashCode(value); }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return this == other || other instanceof IdentityRef ref && get() != null && get() == ref.get();
        }
    }
}
