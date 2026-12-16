package com.Harbinger.Spore.Core.agents;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** One job owns both result sets. Native tags are never used after delivery. */
public final class ReferenceBatch {
    public record Location(Object owner, Field field, int index) {
        public boolean alias() { return index == -2; }
    }

    public static final class Candidate {
        public final Object storage;
        public final List<Location> locations = new ArrayList<>();
        private List<Candidate> shared;

        Candidate(Object storage) {
            this.storage = storage;
        }

        public List<Candidate> sharedStores() { return shared == null ? List.of() : shared; }
    }

    // Union by size keeps multiple overlapping arrays in a single protection group.
    private void share(Object first, Object second) {
        Candidate a = candidates.get(first);
        Candidate b = candidates.get(second);
        if (a == null || b == null || a == b) return;
        if (a.shared == null) {
            a.shared = new ArrayList<>();
            a.shared.add(a);
        }
        if (b.shared == a.shared) return;
        if (b.shared == null) {
            b.shared = a.shared;
            b.shared.add(b);
            return;
        }
        List<Candidate> bigger = a.shared.size() >= b.shared.size() ? a.shared : b.shared;
        List<Candidate> smaller = bigger == a.shared ? b.shared : a.shared;
        for (Candidate member : smaller) member.shared = bigger;
        bigger.addAll(smaller);
    }

    public final IdentityHashMap<Object, Candidate> candidates = new IdentityHashMap<>();
    public final EntityReferences entityReferences = new EntityReferences();
    // Append only. Keep in sync with readReferenceBatch0 in reference_scan.c.
    final long[] metrics = new long[19];

    public ReferenceBatch() {}

    ReferenceBatch(boolean direct) {
        // Older DLLs write only the first 15 counters and cannot protect shared wrappers.
        if (direct) metrics[18] = -1;
    }

    // Columns avoid a record, boxed index and JNI handle per location. Sorted and
    // deduplicated by native owner identity and encoded slot before delivery.
    public static final class EntityReferences {
        private Object[] owners, expected;
        private Class<?>[] types;
        private Field[] fields;
        private int[] indices;
        private boolean[] hashKeys;
        private int size;

        public int size() { return size; }
        public Object owner(int i) { return owners[i]; }
        public Class<?> ownerType(int i) { return types[i]; }
        public Object expected(int i) { return expected[i]; }
        public Field field(int i) { return fields[i]; }
        public boolean hashKey(int i) { return hashKeys[i]; }
        public int index(int i) { return indices[i]; }

        void discard() {
            owners = expected = null;
            types = null;
            fields = null;
            indices = null;
            hashKeys = null;
            size = 0;
        }
    }

    // The key arrays share the same GetObjectsWithTags call. Restrict the
    // temporary index to discovered owners, never retain unrelated keys.
    private IdentityHashMap<Object, Boolean> indexedOwners;

    private void protectKeys(Object[] keys, int step) {
        if (indexedOwners == null) {
            indexedOwners = new IdentityHashMap<>();
            for (int i = 0; i < entityReferences.size; i++) {
                if (entityReferences.fields[i] != null)
                    indexedOwners.put(entityReferences.owners[i], Boolean.FALSE);
            }
        }
        for (int i = 0; i < keys.length; i += step) {
            Object key = keys[i];
            if (key != null && indexedOwners.containsKey(key)) indexedOwners.put(key, Boolean.TRUE);
        }
    }

    void finishReferences() {
        if (metrics[18] < 0) {
            metrics[18] = 0;
            metrics[7] = 1;
        }
        if (referencesIncomplete()) entityReferences.discard();
        else if (indexedOwners != null) {
            for (int i = 0; i < entityReferences.size; i++)
                entityReferences.hashKeys[i] |= indexedOwners.get(entityReferences.owners[i]) == Boolean.TRUE;
        }
        indexedOwners = null;
    }

    private void reserveReferences(int count) {
        EntityReferences refs = entityReferences;
        refs.owners = new Object[count];
        refs.expected = new Object[count];
        refs.types = new Class<?>[count];
        refs.fields = new Field[count];
        refs.indices = new int[count];
        refs.hashKeys = new boolean[count];
    }

    private void addReference(Object owner, Field field, int index, Object expected, boolean hashKey) {
        EntityReferences refs = entityReferences;
        int i = refs.size;
        refs.owners[i] = owner;
        refs.types[i] = owner.getClass();
        refs.fields[i] = field;
        refs.indices[i] = index;
        refs.expected[i] = expected;
        refs.hashKeys[i] = hashKey;
        refs.size++;
    }

    public long followMicros() { return metrics[0]; }
    public long nativeBytes() { return metrics[1]; }
    public long taggedObjects() { return metrics[2]; }
    public long edges() { return metrics[3]; }
    public long duplicatePaths() { return metrics[4]; }
    public long followCalls() { return metrics[5]; }

    public boolean collectionsIncomplete() { return metrics[6] != 0; }
    public boolean referencesIncomplete() { return metrics[7] != 0; }
    public long referencesDiscovered() { return metrics[8]; }
    public long referenceOwners() { return metrics[9]; }
    public long referencesSkippedCollection() { return metrics[10]; }
    public long referencesUnresolved() { return metrics[11]; }
    public long referencesSkippedIndex() { return metrics[12]; }
    public long referencesSkippedInternal() { return metrics[13]; }
    public long lookupMicros() { return metrics[14]; }
    public long referencesSkippedSporeInstance() { return metrics[15]; }
    public long referencesSkippedSporeStatic() { return metrics[16]; }
    public long referencesSkippedSporeArray() { return metrics[17]; }
    public long referencesSkippedSporeAtomic() { return metrics[18]; }

    // JNI delivers one registration before the locations. An unresolved location stays visible.
    private void add(Object storage, Object holder, Field field, int index) {
        Candidate candidate = candidates.get(storage);
        if (candidate == null) {
            candidate = new Candidate(storage);
            candidates.put(storage, candidate);
        }
        if (holder != null || index != -1) candidate.locations.add(new Location(holder, field, index));
    }
}
