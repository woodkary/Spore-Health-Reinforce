package com.Harbinger.Spore.Core.agents;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Strong references only for the storage roots and their direct holders, scoped to one job. */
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
    final long[] metrics = new long[6];

    public long followMicros() { return metrics[0]; }
    public long nativeBytes() { return metrics[1]; }
    public long taggedObjects() { return metrics[2]; }
    public long edges() { return metrics[3]; }
    public long duplicatePaths() { return metrics[4]; }
    public long followCalls() { return metrics[5]; }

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
