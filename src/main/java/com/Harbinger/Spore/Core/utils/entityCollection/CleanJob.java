package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.LogUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;

import java.lang.reflect.Modifier;
import java.util.ConcurrentModificationException;
import java.util.IdentityHashMap;
import java.util.Iterator;

/** Owned by exactly one worker, then handed to the server through the cleaner monitor. */
final class CleanJob implements AutoCloseable {
    final long generation;
    final MinecraftServer server;
    Entity[] targets;
    JVMTIPointerUtil.ReferenceScan scan;
    long scanNanos, analysisStart;
    int slices;
    private long analysisNanos, tickNanos, maxTickNanos;
    private int ticks;
    private ReferenceBatch batch;
    private Iterator<ReferenceBatch.Candidate> queue;
    private final IdentityHashMap<Object, Boolean> identities = new IdentityHashMap<>();
    private final IdentityHashMap<Class<?>, StorageAccess> plans = new IdentityHashMap<>();
    private int protectedStores, changed, opaque, cleared, rebuilt, failed, replaced, unresolved;
    private int finalFields, aliases, stale;
    private String firstIssue;

    CleanJob(long generation, MinecraftServer server, Entity[] targets) {
        this.generation = generation;
        this.server = server;
        this.targets = targets;
    }

    @Override
    public void close() {
        if (scan != null) scan.close();
        scan = null;
    }

    void prepare(ReferenceBatch result) {
        batch = result;
        // Don't populate the identity index until FollowReferences has returned.
        for (Entity target : targets) identities.put(target, Boolean.TRUE);
        targets = null;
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
        analysisNanos = System.nanoTime() - analysisStart;
    }

    boolean hasNext() { return queue.hasNext(); }
    ReferenceBatch.Candidate next() { return queue.next(); }

    private void issue(Object storage, Throwable failure) {
        if (firstIssue == null) firstIssue = storage.getClass().getName() + " " + failure;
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
        LogUtil.logf("Entity collection cleanup targets=%d followCalls=%d followUs=%d scanUs=%d analysisUs=%d " +
                        "slices=%d ticks=%d tickUs=%d maxTickUs=%d nativeBytes=%d tags=%d edges=%d " +
                        "candidates=%d duplicatePaths=%d players=%d " +
                        "changedOrNotMember=%d opaque=%d cleared=%d rebuilt=%d replaced=%d unresolved=%d " +
                        "finalFields=%d aliases=%d staleOrUnknown=%d failed=%d detail=%s",
                identities.size(), batch.followCalls(), batch.followMicros(), scanNanos / 1000, analysisNanos / 1000,
                slices, ticks, tickNanos / 1000, maxTickNanos / 1000, batch.nativeBytes(), batch.taggedObjects(),
                batch.edges(), batch.candidates.size(),
                batch.duplicatePaths(), protectedStores, changed, opaque, cleared, rebuilt, replaced, unresolved,
                finalFields, aliases, stale, failed,
                firstIssue == null ? "none" : firstIssue);
    }
}
