package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.transformers.HiddenRetransformCoordinator;
import com.Harbinger.Spore.Core.agents.transformers.storage.ISporeEntityStorageTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.StorageTransformResult;
import com.Harbinger.Spore.Core.agents.transformers.storage.StorageTransformers;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.threads.SporeThread;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import java.lang.ref.WeakReference;
import java.util.*;

/** Hidden aggregate transformer and explicit, restartable service. No static runtime state. */
public final class EntityStorageRetransformRuntime implements IEntityStorageRetransform {
    private final IEntityStorageRuntimeEnvironment environment;
    private final EntityStorageTargets targets = new EntityStorageTargets();
    private final EntityStorageSnapshotCollector serverCollector = new EntityStorageSnapshotCollector();
    private final EntityStorageSnapshotCollector clientCollector = new EntityStorageSnapshotCollector();
    private final StorageCaptureSlot serverCapture = new StorageCaptureSlot();
    private final StorageCaptureSlot clientCapture = new StorageCaptureSlot();
    private final Map<Class<?>, StorageClassStatus> states = new WeakHashMap<>();
    private final Map<Class<?>, Boolean> observed = new WeakHashMap<>();
    private final Map<ClassLoader, Map<String, String>> unresolvedFailures = new WeakHashMap<>();
    private final ThreadLocal<StorageTransformAttempt> activeAttempt = new ThreadLocal<>();
    private final Object wakeup = new Object();
    private volatile List<ISporeEntityStorageTransformer> transformers = List.of();
    private volatile IJVNTIPointer jvmti;
    private volatile boolean registered, installed, running;
    private volatile boolean clientWorldActive;
    private volatile Thread worker;
    private int workerStarts;
    private WeakReference<Class<?>> externalSweepCursor = new WeakReference<>(null);
    private int externalScanRemaining;
    private long nextLoadedSweep, lastErrorLog;

    public EntityStorageRetransformRuntime() { this(new EntityStorageRuntimeEnvironment()); }
    public EntityStorageRetransformRuntime(IEntityStorageRuntimeEnvironment environment) {
        this.environment = Objects.requireNonNull(environment);
    }

    @Override public synchronized void installAndStart() {
        if (!getClass().isHidden()) {
            logFailure("Entity-storage factory returned a normal runtime; installation was not attempted", null);
            return;
        }
        if (!installed) {
            try {
                environment.prepare();
                if (transformers.isEmpty()) {
                    List<ISporeEntityStorageTransformer> created = environment.createTransformers();
                    if (created.isEmpty()) throw new IllegalStateException("No storage transformers");
                    for (ISporeEntityStorageTransformer transformer : created) {
                        if (!transformer.getClass().isHidden()) throw new IllegalStateException("Storage transformer is not hidden: " + transformer.responsibility());
                    }
                    List<ISporeEntityStorageTransformer> prepared = List.copyOf(created);
                    prewarm(prepared);
                    transformers = prepared;
                }
                IJVNTIPointer backend = environment.backend();
                if (backend == null || !backend.hasExactClassReferences() || !backend.isRetransformClassesSupported()) {
                    throw new IllegalStateException("Exact JNI class-reference retransformation is unavailable");
                }
                jvmti = backend;
                if (!registered) {
                    backend.addTransformer(IEntityStorageRetransform.class, this);
                    registered = true;
                } else backend.setEventNotificationMode();
                if (!backend.isTransformerHookInstalled()) throw new IllegalStateException("ClassFileLoadHook installation failed");
                installed = true;
                targets.loadAnchors(getClass().getClassLoader(), environment.physicalClient());
                ClassLoader context = Thread.currentThread().getContextClassLoader();
                if (context != getClass().getClassLoader()) targets.loadAnchors(context, environment.physicalClient());
                sweepLoadedClasses();
            } catch (Throwable failure) {
                logFailure("Entity-storage installation/initial sweep failed", failure);
                if (!installed) return;
            }
        }
        if (running || worker != null && worker.isAlive()) return;
        running = true;
        try {
            Thread created = new SporeThread(this, "spore-entity-storage-retransform");
            created.setDaemon(true);
            created.setContextClassLoader(getClass().getClassLoader());
            worker = created;
            created.start();
            workerStarts++;
        } catch (Throwable failure) {
            running = false;
            worker = null;
            logFailure("Cannot start entity-storage worker", failure);
        }
    }

    private void prewarm(List<ISporeEntityStorageTransformer> prepared) {
        new StorageTransformers().prewarm(getClass().getClassLoader(), prepared, environment.physicalClient());
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "sporewarmup/Storage", null, "java/lang/Object", null);
        writer.visitEnd();
        byte[] bytes = writer.toByteArray();
        for (ISporeEntityStorageTransformer transformer : prepared) transformer.transform(getClass().getClassLoader(), "sporewarmup/Storage", bytes, null);
        new StorageTransformAttempt(new Class<?>[0]);
        new StorageClassStatus(StorageClassStatus.State.NO_APPLICABLE_METHODS, 0, 0, 0, "prewarm");
    }

    @Override public byte[] transformClassByte(ClassLoader loader, String className, byte[] input) {
        if (input == null || input.length == 0 || className != null && SporeClassFilter.isOwnInternalName(className)) return null;
        String name = className == null ? new ClassReader(input).getClassName() : className;
        if (SporeClassFilter.isOwnInternalName(name)) return null;
        StorageTransformAttempt attempt = activeAttempt.get();
        IJVNTIPointer backend = jvmti;
        Class<?> actual = backend == null ? null : backend.currentRetransformClass(loader, name);
        if (actual == null && attempt != null) actual = attempt.resolve(loader, name);
        byte[] current = input;
        int confirmed = 0;
        boolean changed = false;
        try {
            // Visited only limits active sweeps. Every callback reapplies the patches.
            for (ISporeEntityStorageTransformer transformer : transformers) {
                StorageTransformResult result = transformer.transform(loader, name, current, actual);
                confirmed += result.patchedMethods() + result.confirmedMethods();
                if (result.bytes() != null) { current = result.bytes(); changed = true; }
            }
            if (attempt != null) attempt.confirmed(actual, confirmed);
            return changed ? current : null;
        } catch (Throwable failure) {
            if (attempt != null && actual != null) attempt.failed(actual, failure);
            else recordResidentFailure(loader, name, actual, failure);
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Entity-storage transform failed for " + name, failure);
        }
    }

    private void sweepLoadedClasses() {
        Class<?>[] snapshot = jvmti.getAllLoadedClasses();
        resolveResidentFailures(snapshot);
        List<List<Class<?>>> groups = new ArrayList<>();
        for (int i = 0; i < 5; i++) groups.add(new ArrayList<>());
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> type : snapshot) {
            if (!targets.eligible(type) || !seen.add(type) || !due(type)) continue;
            int group = targets.group(type);
            if (group >= 0) groups.get(group).add(type);
        }
        for (List<Class<?>> group : groups) submitByLoader(group);
        sweepExternalPage(snapshot);
    }

    private void sweepExternalPage(Class<?>[] snapshot) {
        if (snapshot.length == 0) {
            externalScanRemaining = 0;
            externalSweepCursor.clear();
            nextLoadedSweep = System.nanoTime() + 5_000_000_000L;
            return;
        }
        if (externalScanRemaining <= 0) externalScanRemaining = snapshot.length;
        Class<?> cursor = externalSweepCursor.get();
        int start = 0;
        if (cursor != null) for (int index = 0; index < snapshot.length; index++) if (snapshot[index] == cursor) {
            start = (index + 1) % snapshot.length;
            break;
        }
        List<Class<?>> callers = new ArrayList<>(32);
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int inspected = 0;
        int remaining = Math.min(externalScanRemaining, snapshot.length);
        while (inspected < remaining && callers.size() < 32) {
            Class<?> type = snapshot[(start + inspected++) % snapshot.length];
            externalSweepCursor = new WeakReference<>(type);
            if (targets.eligible(type) && seen.add(type) && due(type) && targets.group(type) < 0) callers.add(type);
        }
        externalScanRemaining -= inspected;
        // A class resource may predate ModLauncher/agent edits, or not exist for a generated
        // ordinary class. Only a completed callback plus native submission can establish no-match.
        submitByLoader(callers);
        nextLoadedSweep = System.nanoTime() + (externalScanRemaining > 0 ? 200_000_000L : 5_000_000_000L);
    }

    private void recordResidentFailure(ClassLoader loader, String name, Class<?> actual, Throwable failure) {
        String detail = "Resident callback failed: " + failure.getClass().getName() + ": " + failure.getMessage();
        if (actual != null) {
            remember(actual, StorageClassStatus.State.RETRY, 0, detail);
            return;
        }
        if (name == null) return;
        String internal = name.replace('.', '/').replace("+0x", "/0x");
        List<Class<?>> known = new ArrayList<>();
        synchronized (states) {
            for (Class<?> candidate : states.keySet())
                if (candidate.getClassLoader() == loader && callbackNameMatches(candidate, internal)) known.add(candidate);
        }
        for (Class<?> candidate : known) remember(candidate, StorageClassStatus.State.RETRY, 0, detail);
        if (!known.isEmpty() || loader == null) return;
        synchronized (unresolvedFailures) {
            Map<String, String> names = unresolvedFailures.get(loader);
            if (names == null) {
                if (unresolvedFailures.size() >= 64) return;
                names = new HashMap<>();
                unresolvedFailures.put(loader, names);
            }
            if (names.size() < 64 || names.containsKey(internal)) names.put(internal, detail);
        }
    }

    private boolean callbackNameMatches(Class<?> candidate, String callbackName) {
        String internal = candidate.getName().replace('.', '/').replace("+0x", "/0x");
        if (internal.equals(callbackName)) return true;
        int hiddenSuffix = internal.indexOf("/0x");
        // A name-only hidden callback cannot distinguish same-host copies; invalidate each
        // matching previous status, then let the active retry confirm the exact Class identity.
        return hiddenSuffix >= 0 && internal.substring(0, hiddenSuffix).equals(callbackName);
    }

    private void resolveResidentFailures(Class<?>[] snapshot) {
        synchronized (unresolvedFailures) {
            if (unresolvedFailures.isEmpty()) return;
            for (Class<?> candidate : snapshot) {
                Map<String, String> names = unresolvedFailures.get(candidate.getClassLoader());
                if (names == null) continue;
                Iterator<Map.Entry<String, String>> entries = names.entrySet().iterator();
                while (entries.hasNext()) {
                    Map.Entry<String, String> entry = entries.next();
                    if (callbackNameMatches(candidate, entry.getKey())) {
                        remember(candidate, StorageClassStatus.State.RETRY, 0, entry.getValue());
                        entries.remove();
                    }
                }
                if (names.isEmpty()) unresolvedFailures.remove(candidate.getClassLoader());
            }
        }
    }

    private void submitByLoader(List<Class<?>> candidates) {
        Map<ClassLoader, List<Class<?>>> loaders = new IdentityHashMap<>();
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> type : candidates) {
            if (!targets.eligible(type) || !seen.add(type) || !due(type)) continue;
            if (type.isHidden() || type.getName().contains("/0x")) submitBisected(List.of(type));
            else {
                List<Class<?>> batch = loaders.get(type.getClassLoader());
                if (batch == null) { batch = new ArrayList<>(); loaders.put(type.getClassLoader(), batch); }
                batch.add(type);
            }
        }
        for (List<Class<?>> batch : loaders.values()) {
            for (int start = 0; start < batch.size(); start += 32) submitBisected(new ArrayList<>(batch.subList(start, Math.min(batch.size(), start + 32))));
        }
    }

    private void submitBisected(List<Class<?>> batch) {
        if (batch.isEmpty()) return;
        Class<?>[] requested = batch.toArray(new Class<?>[0]);
        StorageTransformAttempt attempt = new StorageTransformAttempt(requested);
        StorageTransformAttempt previous = activeAttempt.get();
        HiddenRetransformCoordinator.Result submitted;
        activeAttempt.set(attempt);
        try { submitted = HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, requested); }
        finally { if (previous == null) activeAttempt.remove(); else activeAttempt.set(previous); }
        if (!submitted.successful() && submitted.status() != HiddenRetransformCoordinator.Status.RESTORE_FAILED && batch.size() > 1) {
            int middle = batch.size() / 2;
            submitBisected(new ArrayList<>(batch.subList(0, middle)));
            submitBisected(new ArrayList<>(batch.subList(middle, batch.size())));
            return;
        }
        for (Class<?> type : batch) {
            Integer methods = attempt.methods(type);
            String failure = attempt.failure(type);
            if (submitted.successful() && failure == null && methods != null) {
                remember(type, methods > 0 ? StorageClassStatus.State.TRANSFORMED : StorageClassStatus.State.NO_APPLICABLE_METHODS,
                        methods, "callback + JNI + restoration confirmed");
            } else {
                boolean unavailable = submitted.status() == HiddenRetransformCoordinator.Status.UNAVAILABLE
                        || submitted.status() == HiddenRetransformCoordinator.Status.UNMODIFIABLE;
                String detail = failure != null ? failure : submitted.failure() != null ? submitted.failure().toString()
                        : methods == null ? "No completed transformation callback" : submitted.status().name();
                remember(type, unavailable ? StorageClassStatus.State.UNAVAILABLE : StorageClassStatus.State.RETRY, 0, detail);
            }
        }
    }

    private void remember(Class<?> type, StorageClassStatus.State state, int methods, String detail) {
        synchronized (states) {
            StorageClassStatus previous = states.get(type);
            int attempts = previous == null ? 1 : previous.attempts() + 1;
            long backoff = state == StorageClassStatus.State.UNAVAILABLE ? 10_000_000_000L
                    : Math.min(30_000_000_000L, 250_000_000L << Math.min(attempts, 6));
            states.put(type, new StorageClassStatus(state, attempts, methods, System.nanoTime() + backoff, detail));
        }
    }
    private boolean due(Class<?> type) {
        StorageClassStatus state = status(type);
        return state == null || !state.complete() && System.nanoTime() >= state.retryAfterNanos();
    }
    @Override public void observe(Object storage) {
        if (storage == null || !installed) return;
        Class<?> type = storage instanceof Class<?> clazz ? clazz : storage.getClass();
        synchronized (observed) { if (observed.size() < 4096) observed.put(type, Boolean.TRUE); }
    }

    @Override public void capture(Object root, boolean client, long generation) {
        StorageCaptureSlot slot = client ? clientCapture : serverCapture;
        try {
            if (!running || !slot.accepts(root, generation)) return;
            Object current = client ? environment.currentClient() : environment.currentServer();
            if (current != root) return;
            EntityStorageSnapshotCollector collector = client ? clientCollector : serverCollector;
            if (client) clientWorldActive = collector.hasClientWorld(root);
            for (Class<?> type : collector.capture(root, client)) observe(type);
        } catch (Throwable failure) { logFailure("Game-thread entity-storage snapshot failed", failure); }
        finally { slot.complete(generation); }
    }

    private boolean requestCapture(boolean client) {
        Object root = client ? environment.currentClient() : environment.currentServer();
        StorageCaptureSlot slot = client ? clientCapture : serverCapture;
        long generation = slot.request(root);
        if (root == null) {
            if (client) clientWorldActive = false;
            (client ? clientCollector : serverCollector).clear();
            return false;
        }
        if (generation >= 0) {
            try { environment.execute(root, client, new StorageCaptureRequest(this, root, client, generation)); }
            catch (Throwable failure) { slot.complete(generation); throw failure; }
        }
        return true;
    }

    private void drainClasses() {
        List<Class<?>> classes;
        synchronized (observed) { classes = new ArrayList<>(observed.keySet()); observed.clear(); }
        List<Class<?>> candidates = new ArrayList<>();
        for (Class<?> type : classes) candidates.addAll(targets.externalHierarchy(type));
        synchronized (states) {
            for (Map.Entry<Class<?>, StorageClassStatus> entry : states.entrySet()) {
                if (candidates.size() >= 4096) break;
                if (!entry.getValue().complete() && System.nanoTime() >= entry.getValue().retryAfterNanos()) candidates.add(entry.getKey());
            }
        }
        submitByLoader(candidates);
    }

    @Override public void run() {
        if (Thread.currentThread() != worker) return;
        long delay = 200;
        try {
            while (running) {
                try {
                    boolean active = requestCapture(false);
                    if (environment.physicalClient()) active |= requestCapture(true) && clientWorldActive;
                    // Never wait on the game thread while coordinating retransformation.
                    drainClasses();
                    if (System.nanoTime() >= nextLoadedSweep) sweepLoadedClasses();
                    delay = active ? 200 : 1000;
                } catch (Throwable failure) {
                    logFailure("Entity-storage worker round failed", failure);
                    delay = Math.min(5000, Math.max(500, delay * 2));
                }
                synchronized (wakeup) {
                    if (running) try { wakeup.wait(delay); } catch (InterruptedException ignored) { /* Explicit state stops us. */ }
                }
            }
        } finally {
            synchronized (this) {
                if (worker == Thread.currentThread()) { worker = null; running = false; }
            }
        }
    }

    @Override public void stop() {
        running = false;
        serverCapture.clear();
        clientCapture.clear();
        serverCollector.clear();
        clientCollector.clear();
        synchronized (observed) { observed.clear(); }
        synchronized (wakeup) { wakeup.notifyAll(); }
    }
    @Override public boolean isRunning() { return running; }
    @Override public boolean isInstalled() { return installed; }
    @Override public synchronized int workerStarts() { return workerStarts; }
    @Override public StorageClassStatus status(Class<?> type) { synchronized (states) { return states.get(type); } }

    private void logFailure(String message, Throwable failure) {
        long now = System.nanoTime();
        if (now - lastErrorLog < 5_000_000_000L) return;
        lastErrorLog = now;
        try { LogUtil.errorf("%s%s", message, failure == null ? "" : ": " + failure); }
        catch (Throwable ignored) { /* Diagnostics cannot kill the game/worker. */ }
    }
}
