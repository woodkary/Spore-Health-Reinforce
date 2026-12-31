package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.threads.PersistentThreadPool;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.TickEvent;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;

/** The worker owns the native session until publication. reset only invalidates a running job. */
final class HiddenCleaner implements IEntityCollectionCleaner {
    private static final long TICK_NANOS = 2_000_000L;
    private static final int COLLECTION_BUDGET = 16;
    private static final int REFERENCE_BUDGET = 512;
    private final IdentityHashMap<Entity, Integer> waiting = new IdentityHashMap<>();
    private final ArrayList<WeakReference<Object>> inputs = new ArrayList<>();
    private long generation;
    private CleanJob active;
    private boolean submitted;
    private boolean working;

    @Override
    public synchronized void requestClean(Collection<? extends Entity> entities, int mode) {
        if (mode == 0 || (mode & ~CLEAR_BOTH) != 0) throw new IllegalArgumentException("Invalid clean mode");
        if (entities.isEmpty()) return;
        Object input;
        try {
            input = StorageAccess.inputStorage(entities);
        } catch (IllegalStateException unavailable) {
            LogUtil.errorf("Cannot isolate input for collection cleanup: %s", unavailable.getCause());
            mode &= CLEAR_REFERENCES;
            if (mode == 0) return;
            input = entities;
        }
        for (Entity entity : entities) {
            if (entity == null) continue;
            int requested = SporeJudge.isRealPlayer(entity) ? mode & CLEAR_COLLECTIONS : mode;
            if (requested != 0) waiting.put(entity, waiting.getOrDefault(entity, 0) | requested);
        }
        if (waiting.isEmpty()) return;
        // FollowReferences can also see weak referents and the original caller's local variables.
        for (int i = inputs.size() - 1; i >= 0; i--) {
            Object prior = inputs.get(i).get();
            if (prior == input) return;
            if (prior == null) inputs.remove(i);
        }
        inputs.add(new WeakReference<>(input));
    }

    @Override
    public synchronized boolean isRunning() { return active != null; }

    @Override
    public synchronized boolean isPending() { return !waiting.isEmpty(); }

    @Override
    public synchronized void reset() {
        generation++;
        waiting.clear();
        inputs.clear();
        // A queued continuation can still own the environment. It will close it on the pool.
        if (!working && !submitted) active = null;
    }

    private synchronized void submit() {
        submitted = true;
        try {
            PersistentThreadPool.INSTANCE.execute(this);
        } catch (Throwable failure) {
            submitted = false;
            CleanJob failed = active;
            finish();
            failed.close();
            LogUtil.errorf("Entity collection scan submission failed: %s", failure);
        }
    }

    @Override
    public void run() {
        CleanJob job;
        boolean expired;
        synchronized (this) {
            if (!submitted || working) return;
            submitted = false;
            working = true;
            job = active;
            expired = job.generation != generation;
        }
        boolean more = false;
        Throwable error = null;
        try {
            if (!expired) {
                if (job.scan == null) {
                    IJVNTIPointer pointer = JVMTIPointerUtil.newInstance();
                    if (pointer == null || !pointer.canScanHeapReferences())
                        throw new IllegalStateException("JNI heap reference scanning unavailable");
                    long start = System.nanoTime();
                    job.scan = pointer.beginReferenceScan(job.targets, job.modes);
                    job.scanNanos = System.nanoTime() - start;
                    job.analysisStart = System.nanoTime();
                }
                job.slices++;
                if (job.scan.advance(8192)) {
                    ReferenceBatch batch = job.scan.read();
                    job.close();
                    IdentityHashMap<Object, Boolean> excluded = new IdentityHashMap<>();
                    synchronized (this) {
                        excluded.put(waiting, Boolean.TRUE);
                        for (WeakReference<Object> ref : inputs) {
                            Object input = ref.get();
                            if (input != null) excluded.put(input, Boolean.TRUE);
                        }
                    }
                    job.prepare(batch, excluded);
                } else {
                    more = true;
                }
            }
        } catch (Throwable failure) {
            error = failure;
        }
        synchronized (this) {
            expired = job.generation != generation;
            if (!expired && error == null) {
                working = false;
                if (more) submit();
                return;
            }
        }
        try {
            job.close();
        } finally {
            synchronized (this) {
                working = false;
                finish();
            }
        }
        if (error != null) LogUtil.errorf("Entity collection scan failed, no changes made: %s", error);
    }

    private void finish() {
        active = null;
        if (waiting.isEmpty()) inputs.clear();
    }

    private boolean excluded(Object storage) {
        if (storage == waiting) return true;
        for (WeakReference<Object> input : inputs) if (input.get() == storage) return true;
        return false;
    }

    @Override
    public synchronized void accept(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || working || submitted) return;
        if (event.getServer() == null || !event.getServer().isSameThread()) return;
        if (active == null) {
            if (waiting.isEmpty()) return;
            active = new CleanJob(generation, event.getServer(), waiting);
            waiting.clear();
            submit();
            return;
        }
        CleanJob job = active;
        if (job.server != event.getServer()) {
            reset();
            return;
        }
        // One store is the indivisible validation/clear unit. Never carry a validation across ticks.
        long start = System.nanoTime();
        try {
            int budget = COLLECTION_BUDGET;
            while (active == job && job.hasNext() && budget-- > 0) {
                ReferenceBatch.Candidate candidate = job.next();
                if (!excluded(candidate.storage)) job.clean(candidate);
                if (System.nanoTime() - start >= TICK_NANOS) break;
            }
        } catch (Throwable failure) {
            job.failCollections(failure);
        }
        if (active != job) return;
        long referenceStart = System.nanoTime();
        if (!job.hasNext() && job.hasReference() && referenceStart - start < TICK_NANOS) {
            try {
                int budget = REFERENCE_BUDGET;
                while (active == job && job.hasReference() && budget-- > 0) {
                    job.clearReference();
                    if (System.nanoTime() - start >= TICK_NANOS) break;
                }
            } catch (Throwable failure) {
                job.failReferences(failure);
            }
            job.recordReferences(System.nanoTime() - referenceStart);
        }
        if (active != job) return;
        job.recordTick(System.nanoTime() - start);
        if (!job.hasNext() && !job.hasReference()) {
            finish();
            job.report();
        }
    }
}
