package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.threads.PersistentThreadPool;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.event.TickEvent;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;

/** The worker owns the native session until publication. reset only invalidates a running job. */
final class HiddenCleaner implements IEntityCollectionCleaner {
    private final IdentityHashMap<Entity, Boolean> waiting = new IdentityHashMap<>();
    private final ArrayList<WeakReference<Object>> inputs = new ArrayList<>();
    private long generation;
    private CleanJob active;
    private boolean submitted;
    private boolean working;

    @Override
    public synchronized void requestClean(Collection<? extends Entity> entities) {
        if (entities.isEmpty()) return;
        Object input;
        try {
            input = StorageAccess.inputStorage(entities);
        } catch (IllegalStateException unavailable) {
            LogUtil.errorf("Entity collection scan unavailable: %s", unavailable.getCause());
            return;
        }
        for (Entity entity : entities) {
            if (entity != null) waiting.put(entity, Boolean.TRUE);
        }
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
                    job.scan = pointer.beginReferenceScan(job.targets);
                    job.scanNanos = System.nanoTime() - start;
                    job.analysisStart = System.nanoTime();
                }
                job.slices++;
                if (job.scan.advance(8192)) {
                    ReferenceBatch batch = job.scan.read();
                    job.close();
                    synchronized (this) {
                        batch.candidates.remove(waiting);
                        for (WeakReference<Object> ref : inputs) batch.candidates.remove(ref.get());
                    }
                    job.prepare(batch);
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
            active = new CleanJob(generation, event.getServer(), waiting.keySet().toArray(new Entity[0]));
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
        int budget = 16;
        try {
            while (job.hasNext() && budget-- > 0 && active == job) {
                ReferenceBatch.Candidate candidate = job.next();
                if (!excluded(candidate.storage)) job.clean(candidate);
                if (System.nanoTime() - start >= 2_000_000L) break;
            }
            job.recordTick(System.nanoTime() - start);
            if (!job.hasNext()) {
                job.report();
                finish();
            }
        } catch (Throwable failure) {
            finish();
            LogUtil.errorf("Entity collection tick failed: %s", failure);
        }
    }
}
