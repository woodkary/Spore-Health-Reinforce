package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.threads.HiddenThreads;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Detached eetop=0 client daemon worker that periodically scans
 * Minecraft.getInstance() -> EntityRenderDispatcher -> renderers (f_114362_) and playerRenderers (f_114363_),
 * skipping classes already confirmed by the initial startup retransform or prior rounds, and
 * bisection-retransforming newly discovered EntityRenderer / EntityRenderDispatcher classes via
 * VM_RedefineClasses (or JVMTI fallback).
 *
 * Single-class-file hidden-class compatible: no nested classes and no lambdas.
 */
public final class ClientEntityRendererRetransformWorker implements IClientEntityRendererScanner, Runnable {
    public static final String PROP_DISABLE_EETOP_MASK = "spore.entityRenderer.disableEetopMask";
    public static final String PROP_SCAN_ACTIVE_DELAY_MS = "spore.entityRenderer.scanActiveDelayMs";
    public static final String PROP_SCAN_IDLE_DELAY_MS = "spore.entityRenderer.scanIdleDelayMs";
    private static final int MAX_BATCH_SIZE = 32;
    private static final long DEFAULT_ACTIVE_DELAY_MS = 200L;
    private static final long DEFAULT_IDLE_DELAY_MS = 1000L;

    private final IRendererSnapshotSource snapshotSource;
    private final Map<Class<?>, RendererClassStatus> states = new WeakHashMap<>();
    private volatile IJVNTIPointer backend;
    private volatile boolean useVmRedefine;
    private volatile IRendererRetransformDelegate delegate;
    private volatile boolean running;
    private volatile long activeWorkerTid;
    private int workerStarts;
    private long lastErrorLog;

    public ClientEntityRendererRetransformWorker() {
        this(new ClientMinecraftRendererSnapshotSource());
    }

    public ClientEntityRendererRetransformWorker(IRendererSnapshotSource snapshotSource) {
        this.snapshotSource = Objects.requireNonNull(snapshotSource);
    }

    @Override
    public void markAlreadyTransformed(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        synchronized (states) {
            for (Class<?> type : classes) {
                if (type != null) {
                    states.put(type, new RendererClassStatus(
                            RendererClassStatus.State.TRANSFORMED,
                            1,
                            0L,
                            "confirmed during startup retransform"
                    ));
                }
            }
        }
    }

    @Override
    public synchronized void start(IJVNTIPointer jvmti,
                                   boolean vmRedefineEnabled,
                                   IRendererRetransformDelegate retransformDelegate) {
        if (jvmti == null || retransformDelegate == null) {
            return;
        }
        this.backend = jvmti;
        this.useVmRedefine = vmRedefineEnabled;
        this.delegate = retransformDelegate;
        if (running) {
            return;
        }
        running = true;
        try {
            Thread created = HiddenThreads.newThread(this, "spore-entity-renderer-retransform");
            created.setDaemon(true);
            created.setContextClassLoader(getClass().getClassLoader());
            activeWorkerTid = created.getId();
            created.start();
            workerStarts++;
        } catch (Throwable failure) {
            running = false;
            activeWorkerTid = 0L;
            logFailure("Cannot start client EntityRenderer retransform worker", failure);
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        activeWorkerTid = 0L;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized int workerStarts() {
        return workerStarts;
    }

    @Override
    public RendererClassStatus status(Class<?> type) {
        if (type == null) {
            return null;
        }
        synchronized (states) {
            return states.get(type);
        }
    }

    @Override
    public void run() {
        long tid = Thread.currentThread().getId();
        if (!running || activeWorkerTid != tid) {
            return;
        }
        maskCurrentThreadEetopIfSafe();
        long activeDelay = Math.max(20L, Long.getLong(PROP_SCAN_ACTIVE_DELAY_MS, DEFAULT_ACTIVE_DELAY_MS));
        long idleDelay = Math.max(activeDelay, Long.getLong(PROP_SCAN_IDLE_DELAY_MS, DEFAULT_IDLE_DELAY_MS));
        long delay = activeDelay;
        try {
            while (running && activeWorkerTid == tid) {
                try {
                    boolean active = scanOnce();
                    delay = active ? activeDelay : idleDelay;
                } catch (Throwable failure) {
                    logFailure("Client EntityRenderer scanner round failed", failure);
                    delay = Math.min(5000L, Math.max(500L, delay * 2L));
                } finally {
                    Thread.interrupted();
                }
                try {
                    ClassReflectionUtil.removeCachedReflectionData(HiddenThreads.sporeThreadClass);
                } catch (Throwable ignored) {
                }
                sleepUninterruptibly(delay, tid);
            }
        } finally {
            synchronized (this) {
                if (activeWorkerTid == tid) {
                    activeWorkerTid = 0L;
                    running = false;
                }
            }
        }
    }

    boolean scanOnce() {
        IJVNTIPointer currentBackend = this.backend;
        IRendererRetransformDelegate currentDelegate = this.delegate;
        if (currentBackend == null || currentDelegate == null) {
            return false;
        }
        IRendererSnapshotSource.Snapshot snapshot = snapshotSource.capture();
        if (snapshot == null || snapshot.classes() == null || snapshot.classes().isEmpty()) {
            return false;
        }
        List<Class<?>> pending = new ArrayList<>();
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> candidate : snapshot.classes()) {
            if (candidate == null || !seen.add(candidate)) {
                continue;
            }
            if (!due(candidate)) {
                continue;
            }
            if (!currentDelegate.isEligibleRendererOrDispatcher(candidate)) {
                continue;
            }
            pending.add(candidate);
        }
        if (pending.isEmpty()) {
            // Poll faster while renderers map is not yet populated; settle to idle delay once populated and steady.
            return !snapshot.populated();
        }
        submitByLoader(currentBackend, this.useVmRedefine, currentDelegate, pending);
        return true;
    }

    private void submitByLoader(IJVNTIPointer currentBackend,
                                boolean vmRedefineEnabled,
                                IRendererRetransformDelegate currentDelegate,
                                List<Class<?>> candidates) {
        Map<ClassLoader, List<Class<?>>> byLoader = new IdentityHashMap<>();
        List<Class<?>> bootstrapLoaderBatch = null;
        for (Class<?> type : candidates) {
            if (type == null || !due(type)) {
                continue;
            }
            if (ICommonBootStrap.usesHiddenCompatibility(type)) {
                submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, List.of(type));
                continue;
            }
            ClassLoader loader = type.getClassLoader();
            if (loader == null) {
                if (bootstrapLoaderBatch == null) {
                    bootstrapLoaderBatch = new ArrayList<>();
                }
                bootstrapLoaderBatch.add(type);
            } else {
                List<Class<?>> batch = byLoader.get(loader);
                if (batch == null) {
                    batch = new ArrayList<>();
                    byLoader.put(loader, batch);
                }
                batch.add(type);
            }
        }
        if (bootstrapLoaderBatch != null) {
            submitChunked(currentBackend, vmRedefineEnabled, currentDelegate, bootstrapLoaderBatch);
        }
        for (List<Class<?>> batch : byLoader.values()) {
            submitChunked(currentBackend, vmRedefineEnabled, currentDelegate, batch);
        }
    }

    private void submitChunked(IJVNTIPointer currentBackend,
                               boolean vmRedefineEnabled,
                               IRendererRetransformDelegate currentDelegate,
                               List<Class<?>> batch) {
        for (int start = 0; start < batch.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(batch.size(), start + MAX_BATCH_SIZE);
            submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, new ArrayList<>(batch.subList(start, end)));
        }
    }

    private void submitBisected(IJVNTIPointer currentBackend,
                                boolean vmRedefineEnabled,
                                IRendererRetransformDelegate currentDelegate,
                                List<Class<?>> batch) {
        if (batch.isEmpty()) {
            return;
        }
        List<Class<?>> prepared = new ArrayList<>(batch.size());
        for (Class<?> target : batch) {
            try {
                currentDelegate.prepareDependenciesForRetransform(target);
                prepared.add(target);
            } catch (Throwable failure) {
                remember(target, RendererClassStatus.State.RETRY, "dependency preparation failed: " + failure);
                logFailure("Cannot prepare client renderer class " + target.getName(), failure);
            }
        }
        if (prepared.isEmpty()) {
            return;
        }

        Class<?>[] requested = prepared.toArray(new Class<?>[0]);
        RetransformCallbackObserver.Observation observation = RetransformCallbackObserver.begin(prepared);
        HiddenRetransformCoordinator.Result result;
        try {
            result = submitToCoordinator(currentBackend, vmRedefineEnabled, currentDelegate, requested);
        } catch (Throwable failure) {
            RetransformCallbackObserver.end(observation);
            if (prepared.size() > 1) {
                int mid = prepared.size() / 2;
                submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, new ArrayList<>(prepared.subList(0, mid)));
                submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, new ArrayList<>(prepared.subList(mid, prepared.size())));
                return;
            }
            remember(prepared.get(0), RendererClassStatus.State.RETRY, failure.toString());
            logFailure("Client EntityRenderer retransform failed for " + prepared.get(0).getName(), failure);
            return;
        }
        RetransformCallbackObserver.end(observation);

        if (!result.successful()) {
            if (result.status() != HiddenRetransformCoordinator.Status.RESTORE_FAILED && prepared.size() > 1) {
                int mid = prepared.size() / 2;
                submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, new ArrayList<>(prepared.subList(0, mid)));
                submitBisected(currentBackend, vmRedefineEnabled, currentDelegate, new ArrayList<>(prepared.subList(mid, prepared.size())));
                return;
            }
            boolean unavailable = result.status() == HiddenRetransformCoordinator.Status.UNAVAILABLE
                    || result.status() == HiddenRetransformCoordinator.Status.UNMODIFIABLE;
            String detail = result.failure() != null ? result.failure().toString() : result.status().name();
            for (Class<?> target : prepared) {
                remember(target,
                        unavailable ? RendererClassStatus.State.UNAVAILABLE : RendererClassStatus.State.RETRY,
                        detail);
            }
            if (prepared.size() == 1) {
                logFailure("Client EntityRenderer retransform rejected " + prepared.get(0).getName() + " (" + result.status() + ")",
                        result.failure());
            }
            return;
        }

        String okDetail = vmRedefineEnabled
                ? "VM_RedefineClasses + confirmation ok"
                : "JVMTI CFLH + confirmation ok";
        for (Class<?> target : prepared) {
            if (observation.wasConfirmed(target)) {
                remember(target, RendererClassStatus.State.TRANSFORMED, okDetail);
            } else {
                remember(target, RendererClassStatus.State.RETRY, "NO_CALLBACK confirmation missed");
            }
        }
    }

    private HiddenRetransformCoordinator.Result submitToCoordinator(IJVNTIPointer currentBackend,
                                                                    boolean vmRedefineEnabled,
                                                                    IRendererRetransformDelegate currentDelegate,
                                                                    Class<?>[] requested) {
        if (vmRedefineEnabled) {
            HiddenRetransformCoordinator.Result res = HiddenRetransformCoordinator.INSTANCE
                    .retransformViaVmRedefine(currentBackend, currentDelegate, requested);
            if (res.status() == HiddenRetransformCoordinator.Status.UNAVAILABLE
                    && currentBackend.isRetransformClassesSupported()
                    && currentBackend.isTransformerHookInstalled()) {
                return HiddenRetransformCoordinator.INSTANCE.retransform(currentBackend, requested);
            }
            return res;
        }
        return HiddenRetransformCoordinator.INSTANCE.retransform(currentBackend, requested);
    }

    private boolean due(Class<?> type) {
        RendererClassStatus state = status(type);
        return state == null || (!state.complete() && System.nanoTime() >= state.retryAfterNanos());
    }

    private void remember(Class<?> type, RendererClassStatus.State state, String detail) {
        synchronized (states) {
            RendererClassStatus previous = states.get(type);
            int attempts = previous == null ? 1 : previous.attempts() + 1;
            long backoff;
            if (state == RendererClassStatus.State.TRANSFORMED) {
                backoff = 0L;
            } else if (state == RendererClassStatus.State.UNAVAILABLE) {
                backoff = 10_000_000_000L;
            } else {
                backoff = Math.min(30_000_000_000L, 250_000_000L << Math.min(attempts, 6));
            }
            long retryAt = backoff == 0L ? 0L : System.nanoTime() + backoff;
            states.put(type, new RendererClassStatus(state, attempts, retryAt, detail));
        }
    }

    private void maskCurrentThreadEetopIfSafe() {
        if (Boolean.getBoolean(PROP_DISABLE_EETOP_MASK) || isJdwpAttached()) {
            return;
        }
        try {
            JVMTIPointerUtil.clearCurrentThreadEetop();
        } catch (Throwable ignored) {
            // Non-HotSpot or restricted Unsafe; worker continues without eetop masking.
        }
    }

    private static boolean isJdwpAttached() {
        try {
            List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
            for (String arg : args) {
                if (arg != null && arg.toLowerCase(Locale.ROOT).contains("jdwp")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void sleepUninterruptibly(long totalMillis, long expectedTid) {
        long remaining = totalMillis;
        while (remaining > 0L && running && activeWorkerTid == expectedTid) {
            long slice = Math.min(remaining, 100L);
            long start = System.nanoTime();
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ignored) {
                // Explicit running/activeWorkerTid state controls shutdown; ignore interrupts.
            }
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
            remaining -= Math.max(1L, elapsedMillis);
        }
    }

    private void logFailure(String message, Throwable failure) {
        long now = System.nanoTime();
        if (now - lastErrorLog < 5_000_000_000L) {
            return;
        }
        lastErrorLog = now;
        try {
            LogUtil.errorf("%s%s", message, failure == null ? "" : ": " + failure);
        } catch (Throwable ignored) {
            // Diagnostics cannot kill the game/worker.
        }
    }
}
