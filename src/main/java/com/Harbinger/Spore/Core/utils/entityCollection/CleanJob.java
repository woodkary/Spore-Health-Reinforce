package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.LogUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;

import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.IdentityHashMap;
import java.util.Iterator;

/** Owned by exactly one worker, then handed to the server through the cleaner monitor. */
final class CleanJob implements AutoCloseable {
    final long generation;
    final MinecraftServer server;
    Entity[] targets;
    byte[] modes;
    private final int targetCount;
    private EntityReferenceAccess references;
    private int position;
    private boolean collectionFailure, referenceFailure;
    private long referenceNanos;
    JVMTIPointerUtil.ReferenceScan scan;
    long scanNanos, analysisStart;
    int slices;
    private long analysisNanos, tickNanos, maxTickNanos;
    private int ticks;
    private ReferenceBatch batch;
    private Iterator<ReferenceBatch.Candidate> queue = Collections.emptyIterator();
    private final IdentityHashMap<Object, Boolean> identities = new IdentityHashMap<>();
    private final IdentityHashMap<Class<?>, StorageAccess> plans = new IdentityHashMap<>();
    private int protectedStores, changed, opaque, cleared, rebuilt, failed, replaced, unresolved;
    private int finalFields, aliases, stale;
    private String firstIssue;

    CleanJob(long generation, MinecraftServer server, Entity[] targets) {
        this.generation = generation;
        this.server = server;
        this.targets = targets;
        targetCount = targets.length;
    }

    CleanJob(long generation, MinecraftServer server, IdentityHashMap<Entity, Integer> waiting) {
        this(generation, server, waiting.keySet().toArray(new Entity[0]));
        modes = new byte[targetCount];
        for (int i = 0; i < targetCount; i++) modes[i] = waiting.get(targets[i]).byteValue();
    }

    private boolean enabled(int i, int bit) {
        return modes == null ? bit == IEntityCollectionCleaner.CLEAR_COLLECTIONS : (modes[i] & bit) != 0;
    }

    @Override
    public void close() {
        if (scan != null) scan.close();
        scan = null;
    }

    void prepare(ReferenceBatch result) {
        prepare(result, null);
    }

    void prepare(ReferenceBatch result, IdentityHashMap<Object, Boolean> excluded) {
        batch = result;
        // Don't populate the identity index until FollowReferences has returned.
        try {
            for (int i = 0; i < targetCount; i++) {
                if (enabled(i, IEntityCollectionCleaner.CLEAR_REFERENCES)) {
                    if (references == null) references = new EntityReferenceAccess();
                    references.targets.put(targets[i], Boolean.TRUE);
                }
            }
            referenceFailure = result.referencesIncomplete();
            if (references != null && !referenceFailure) references.prepare(result.entityReferences);
        } catch (Throwable failure) {
            failReferences(failure);
        }
        try {
            for (int i = 0; i < targetCount; i++) {
                if (enabled(i, IEntityCollectionCleaner.CLEAR_COLLECTIONS)) identities.put(targets[i], Boolean.TRUE);
            }
            if (result.collectionsIncomplete()) collectionFailure = true;
            else if (!identities.isEmpty()) {
                if (excluded != null) excludeInputs(result, excluded);
                prepareStores(result);
            }
        } catch (Throwable failure) {
            failCollections(failure);
        } finally {
            targets = null;
            modes = null;
            analysisNanos = System.nanoTime() - analysisStart;
        }
    }

    // A values() or subList input can be a direct view of the physical store.
    // Drop that store before validating its shared-storage siblings.
    private static void excludeInputs(ReferenceBatch result, IdentityHashMap<Object, Boolean> excluded) {
        Iterator<ReferenceBatch.Candidate> stores = result.candidates.values().iterator();
        while (stores.hasNext()) {
            ReferenceBatch.Candidate candidate = stores.next();
            if (excluded.containsKey(candidate.storage)) {
                stores.remove();
                continue;
            }
            for (ReferenceBatch.Location location : candidate.locations) {
                if (location.alias() && excluded.containsKey(location.owner())) {
                    stores.remove();
                    break;
                }
            }
        }
    }

    private void prepareStores(ReferenceBatch result) {
        for (Object storage : result.candidates.keySet()) {
            Class<?> type = storage.getClass();
            if (plans.containsKey(type)) continue;
            try {
                plans.put(type, new StorageAccess(type));
            } catch (Throwable unsupported) {
                plans.put(type, null);
                issue(storage, unsupported);
            }
        }
        queue = result.candidates.values().iterator();
    }

    void failCollections(Throwable failure) {
        collectionFailure = true;
        queue = Collections.emptyIterator();
        issue(batch, failure);
    }

    void failReferences(Throwable failure) {
        referenceFailure = true;
        issue(batch, failure);
    }

    boolean hasReference() {
        return !referenceFailure && references != null && position < batch.entityReferences.size();
    }

    void clearReference() {
        references.clear(batch.entityReferences, position++);
    }

    void recordReferences(long elapsed) { referenceNanos += elapsed; }

    boolean hasNext() { return queue.hasNext(); }
    ReferenceBatch.Candidate next() { return queue.next(); }

    private void issue(Object storage, Throwable failure) {
        if (firstIssue == null) firstIssue = storage.getClass().getName() + " " + failure.getClass().getName();
    }

    void clean(ReferenceBatch.Candidate candidate) {
        Object storage = candidate.storage;
        StorageAccess access = plans.get(storage.getClass());
        if (access == null) {
            opaque++;
            return;
        }
        try {
            synchronized (access.mutex(candidate)) {
                synchronized (access.innerLock(storage)) {
                    cleanLocked(candidate, access);
                }
            }
        } catch (ConcurrentModificationException concurrent) {
            changed++;
        } catch (Throwable failure) {
            failed++;
            issue(storage, failure);
        }
    }

    private boolean eligible(StorageAccess.Members members) {
        if (members.player) protectedStores++;
        else if (members.changed || !members.hit) changed++;
        else return true;
        return false;
    }

    private void cleanLocked(ReferenceBatch.Candidate candidate, StorageAccess access) throws Throwable {
        Object storage = candidate.storage;
        StorageAccess.Members before = access.inspect(storage, identities);
        if (!eligible(before)) return;
        for (ReferenceBatch.Candidate sibling : candidate.sharedStores()) {
            if (candidate == sibling) continue;
            StorageAccess other = plans.get(sibling.storage.getClass());
            if (other == null || !batch.candidates.containsKey(sibling.storage)) {
                opaque++;
                return;
            }
            StorageAccess.Members members = other.inspect(sibling.storage, identities);
            if (members.player) {
                protectedStores++;
                return;
            }
            if (members.changed) {
                changed++;
                return;
            }
        }
        boolean attempted;
        try {
            attempted = access.actualClear(candidate);
        } catch (ConcurrentModificationException concurrent) {
            throw concurrent;
        } catch (Throwable failure) {
            attempted = true;
            issue(storage, failure);
        }
        if (attempted) {
            before = access.inspect(storage, identities);
            if (before.count == 0 && !before.changed && !before.player) {
                cleared++;
                return;
            }
            if (!eligible(before)) return;
        }
        try {
            access.clear(storage, before);
        } catch (ConcurrentModificationException concurrent) {
            throw concurrent;
        } catch (Throwable failure) {
            issue(storage, failure);
        }
        StorageAccess.Members after = access.inspect(storage, identities);
        if (!after.changed && !after.player && after.count == 0) {
            cleared++;
            return;
        }
        if (!eligible(after) || before.snapshot != null) {
            failed++;
            return;
        }
        Object replacement = access.emptyLike(storage);
        StorageAccess.Members empty = access.inspect(replacement, identities);
        if (empty.changed || empty.player || empty.count != 0 || !eligible(access.inspect(storage, identities))) {
            failed++;
            return;
        }
        int written = 0;
        for (ReferenceBatch.Location location : candidate.locations) {
            try {
                if (location.alias()) aliases++;
                else if (location.field() != null && Modifier.isFinal(location.field().getModifiers())) finalFields++;
                else if (StorageAccess.replace(location, storage, replacement)) written++;
                else stale++;
            } catch (Throwable failure) {
                issue(storage, failure);
            }
        }
        replaced += written;
        unresolved += candidate.locations.size() - written;
        if (written > 0) rebuilt++;
        if (written == 0 || written != candidate.locations.size()) failed++;
    }

    void recordTick(long elapsed) {
        ticks++;
        tickNanos += elapsed;
        maxTickNanos = Math.max(maxTickNanos, elapsed);
    }

    void report() {
        EntityReferenceAccess r = references;
        LogUtil.logf("Entity collection cleanup targets=%d followCalls=%d followUs=%d scanUs=%d analysisUs=%d " +
                        "slices=%d ticks=%d tickUs=%d maxTickUs=%d nativeBytes=%d tags=%d edges=%d " +
                        "candidates=%d duplicatePaths=%d players=%d " +
                        "changedOrNotMember=%d opaque=%d cleared=%d rebuilt=%d replaced=%d unresolved=%d " +
                        "finalFields=%d aliases=%d staleOrUnknown=%d failed=%d collectionTargets=%d collectionsIncomplete=%b " +
                        "referenceTargets=%d referencesDiscovered=%d referenceOwners=%d " +
                        "instanceReferencesCleared=%d staticReferencesCleared=%d arrayReferencesCleared=%d " +
                        "referencesSkippedPlayer=%d referencesSkippedCollection=%d referencesSkippedFinal=%d " +
                        "referencesSkippedSpecial=%d referencesSkippedInternal=%d referencesSkippedIndex=%d " +
                        "referencesStale=%d referencesAlreadyNull=%d referencesFailed=%d referencesIncomplete=%b " +
                        "referenceTickUs=%d lookupUs=%d referencesSkippedSporeInstance=%d " +
                        "referencesSkippedSporeStatic=%d referencesSkippedSporeArray=%d " +
                        "referencesSkippedSporeAtomic=%d detail=%s",
                targetCount, batch.followCalls(), batch.followMicros(), scanNanos / 1000, analysisNanos / 1000,
                slices, ticks, tickNanos / 1000, maxTickNanos / 1000, batch.nativeBytes(), batch.taggedObjects(),
                batch.edges(), batch.candidates.size(),
                batch.duplicatePaths(), protectedStores, changed, opaque, cleared, rebuilt, replaced, unresolved,
                finalFields, aliases, stale, failed + (collectionFailure ? 1 : 0), identities.size(), collectionFailure,
                r == null ? 0 : r.targets.size(), batch.referencesDiscovered(), batch.referenceOwners(),
                r == null ? 0 : r.instances, r == null ? 0 : r.statics, r == null ? 0 : r.arrays,
                r == null ? 0 : r.players, batch.referencesSkippedCollection() + (r == null ? 0 : r.collections),
                r == null ? 0 : r.finals, r == null ? 0 : r.special,
                batch.referencesSkippedInternal(), batch.referencesSkippedIndex() + (r == null ? 0 : r.indexed),
                r == null ? 0 : r.stale, r == null ? 0 : r.alreadyNull,
                batch.referencesUnresolved() + (r == null ? 0 : r.failed) + (referenceFailure ? 1 : 0),
                referenceFailure, referenceNanos / 1000, batch.lookupMicros(),
                batch.referencesSkippedSporeInstance() + (r == null ? 0 : r.sporeInstances),
                batch.referencesSkippedSporeStatic() + (r == null ? 0 : r.sporeStatics),
                batch.referencesSkippedSporeArray(), batch.referencesSkippedSporeAtomic(),
                firstIssue == null ? "none" : firstIssue);
    }
}
