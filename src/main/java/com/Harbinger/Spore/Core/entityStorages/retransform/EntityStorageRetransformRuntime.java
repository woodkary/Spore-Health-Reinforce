package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.HiddenRetransformCoordinator;
import com.Harbinger.Spore.Core.agents.transformers.storage.ISporeEntityStorageTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.StorageTransformResult;
import com.Harbinger.Spore.Core.agents.transformers.storage.StorageTransformers;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.threads.HiddenThreads;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.management.ManagementFactory;
import java.util.*;

/** Hidden aggregate transformer and explicit, restartable service. No static runtime state. */
public final class EntityStorageRetransformRuntime
        implements IEntityStorageRetransform, IJVNTIPointer.VmRedefineCallback {
    private static final String PROP_DISABLE_EETOP_MASK = "spore.entityStorage.disableEetopMask";
    private static final String PROP_SELECTOR_SCAN_INTERVAL_MS = "spore.entityStorage.selectorScanIntervalMs";
    private static final long DEFAULT_SELECTOR_SUBCLASS_SCAN_INTERVAL_MS = 5_000L;
    private static final String ENTITY_SELECTOR_NAME = "net.minecraft.commands.arguments.selector.EntitySelector";
    private static final String ENTITY_ARGUMENT_NAME = "net.minecraft.commands.arguments.EntityArgument";
    private static final String ENTITY_LIST_COMMAND_NAME = "net.minecraftforge.server.command.EntityCommand$EntityListCommand";
    private final IEntityStorageRuntimeEnvironment environment;
    private final EntityStorageTargets targets = new EntityStorageTargets();
    private final EntityStorageSnapshotCollector serverCollector = new EntityStorageSnapshotCollector();
    private final EntityStorageSnapshotCollector clientCollector = new EntityStorageSnapshotCollector();
    private final Map<Class<?>, StorageClassStatus> states = new WeakHashMap<>();
    private final Map<ClassLoader, Map<String, String>> unresolvedFailures = new WeakHashMap<>();
    private final ThreadLocal<StorageTransformAttempt> activeAttempt = new ThreadLocal<>();
    private volatile List<ISporeEntityStorageTransformer> transformers = List.of();
    private volatile IJVNTIPointer jvmti;
    private volatile boolean useVmRedefine;
    private volatile boolean registered, installed, running;
    private volatile boolean clientWorldActive;
    private volatile long activeWorkerTid;
    private int workerStarts;
    private long lastErrorLog;
    private long lastSelectorSubclassScanNanos;

    public EntityStorageRetransformRuntime() { this(new EntityStorageRuntimeEnvironment()); }
    public EntityStorageRetransformRuntime(IEntityStorageRuntimeEnvironment environment) {
        this.environment = Objects.requireNonNull(environment);
    }

    @Override public synchronized void installAndStart() {
        if (!installed) {
            try {
                environment.prepare();
                try {
                    com.Harbinger.Spore.Core.asmHooks.SporeIterableForEachGameBridge.installEntityFilter();
                } catch (Throwable ignored) {
                }
                if (transformers.isEmpty()) {
                    List<ISporeEntityStorageTransformer> created = environment.createTransformers();
                    if (created.isEmpty()) throw new IllegalStateException("No storage transformers");
                    for (ISporeEntityStorageTransformer transformer : created) {
                        if (!ClassUtil.isHiddenOrFallbackCopy(transformer.getClass())) throw new IllegalStateException("Storage transformer is not hidden: " + transformer.responsibility());
                    }
                    List<ISporeEntityStorageTransformer> prepared = List.copyOf(created);
                    prewarm(prepared);
                    transformers = prepared;
                }
                IJVNTIPointer backend = environment.backend();
                if (backend == null || !backend.hasExactClassReferences()) {
                    throw new IllegalStateException("Exact JNI class-reference retransformation is unavailable");
                }
                // Calibrate direct VM_RedefineClasses bridge (Tier B -> Tier A -> Point 1) on the
                // calling thread BEFORE launching the detached eetop=0 worker thread.
                int vmTier = backend.ensureVmRedefineBridge();
                if (vmTier > 0) {
                    if (vmTier == 1) {
                        backend.addCapabilities();
                    }
                    jvmti = backend;
                    useVmRedefine = true;
                    installed = true;
                } else {
                    if (!backend.isRetransformClassesSupported()) {
                        throw new IllegalStateException("Exact JNI class-reference retransformation is unavailable");
                    }
                    jvmti = backend;
                    if (!registered) {
                        backend.addTransformer(IEntityStorageRetransform.class, this);
                        registered = true;
                    } else backend.setEventNotificationMode();
                    if (!backend.isTransformerHookInstalled()) throw new IllegalStateException("ClassFileLoadHook installation failed");
                    useVmRedefine = false;
                    installed = true;
                }
                for (ClassLoader loader : anchorLoaders()) {
                    targets.loadAnchors(loader, environment.physicalClient());
                }
                sweepLoadedClasses();
                lastSelectorSubclassScanNanos = System.nanoTime();
            } catch (Throwable failure) {
                logFailure("Entity-storage installation/initial sweep failed", failure);
                if (!installed) return;
            }
        }
        if (running) return;
        running = true;
        try {
            // Detached daemon worker: never uses an external thread pool/executor and does not
            // store any Thread reference on this runtime.
            Thread created = HiddenThreads.newThread(this, "spore-entity-storage-retransform");
            created.setDaemon(true);
            created.setContextClassLoader(getClass().getClassLoader());
            activeWorkerTid = created.getId();
            created.start();
            workerStarts++;
        } catch (Throwable failure) {
            running = false;
            activeWorkerTid = 0L;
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
        HiddenRetransformCoordinator.Status.values();
    }

    @Override public byte[] transformClassByte(ClassLoader loader, String className, byte[] input) {
        if (input == null || input.length == 0 || className != null && SporeClassFilter.isOwnInternalName(className)) return null;
        String name = className == null ? new ClassReader(input).getClassName() : className;
        if (SporeClassFilter.isOwnInternalName(name)) return null;
        IJVNTIPointer backend = jvmti;
        Class<?> actual = backend == null ? null : backend.currentRetransformClass(loader, name);
        return applyTransformers(loader, name, input, actual);
    }

    @Override public byte[] transformForVmRedefine(Class<?> targetClass, byte[] input) {
        if (targetClass == null || input == null || input.length == 0) return null;
        ClassLoader loader = targetClass.getClassLoader();
        String name = targetClass.getName().replace('.', '/').replace("+0x", "/0x");
        if (SporeClassFilter.isOwnInternalName(name)) return null;
        return applyTransformers(loader, name, input, targetClass);
    }

    private byte[] applyTransformers(ClassLoader loader, String name, byte[] input, Class<?> actual) {
        StorageTransformAttempt attempt = activeAttempt.get();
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

    private Class<?>[] collectLoadedSnapshot() {
        Class<?>[] snapshot = null;
        try {
            snapshot = jvmti.getAllLoadedClasses();
        } catch (Throwable ignored) {
            // Under zero-JVMTI tiers (e.g. third-party JVMTI killers), GetLoadedClasses may be unavailable.
        }
        if (snapshot != null && snapshot.length > 0) {
            return snapshot;
        }
        Set<Class<?>> fallback = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader loader : anchorLoaders()) {
            fallback.addAll(targets.resolveAnchorClasses(loader, environment.physicalClient()));
        }
        return fallback.toArray(new Class<?>[0]);
    }

    private void sweepLoadedClasses() {
        Class<?>[] snapshot = collectLoadedSnapshot();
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
        sweepInitialExternalPage(snapshot);
    }

    private void sweepInitialExternalPage(Class<?>[] snapshot) {
        // Preserve the installation's single page; there is no runtime continuation.
        List<Class<?>> callers = new ArrayList<>(32);
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> type : snapshot) {
            if (callers.size() >= 32) break;
            if (targets.eligible(type) && seen.add(type) && due(type) && targets.group(type) < 0) callers.add(type);
        }
        // A class resource may predate ModLauncher/agent edits, or not exist for a generated
        // ordinary class. Only a completed callback plus native submission can establish no-match.
        submitByLoader(callers);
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
            // Initial callers are filtered by eligible(); runtime callers by the instance chain.
            if (type == null || !seen.add(type) || !due(type)) continue;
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
        try {
            submitted = useVmRedefine
                    ? HiddenRetransformCoordinator.INSTANCE.retransformViaVmRedefine(jvmti, this, requested)
                    : HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, requested);
        } finally {
            if (previous == null) activeAttempt.remove(); else activeAttempt.set(previous);
        }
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
                        methods, useVmRedefine ? "VM_RedefineClasses + restoration confirmed" : "callback + JNI + restoration confirmed");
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
        // Hook observations (including Class objects) do not establish an instance path.
        // Direct read-only scans independently rediscover every eligible runtime candidate.
    }

    @Override public void capture(Object root, boolean client, long generation) {
        // Retained for interface compatibility; worker now scans world fields directly read-only.
    }

    private boolean scanAndSubmitDirect() {
        List<Class<?>> candidates = new ArrayList<>();
        boolean active = false;
        Object server = null;
        try {
            server = environment.currentServer();
        } catch (Throwable failure) {
            logFailure("Direct server lookup failed", failure);
        }
        if (server != null) {
            active = true;
            try {
                candidates.addAll(serverCollector.capture(server, false));
            } catch (Throwable failure) {
                logFailure("Direct read-only server storage scan failed", failure);
            }
        }
        if (environment.physicalClient()) {
            Object client = null;
            try {
                client = environment.currentClient();
            } catch (Throwable failure) {
                logFailure("Direct client lookup failed", failure);
            }
            if (client != null) {
                try {
                    boolean hasWorld = clientCollector.hasClientWorld(client);
                    clientWorldActive = hasWorld;
                    if (hasWorld) active = true;
                    candidates.addAll(clientCollector.capture(client, true));
                } catch (Throwable failure) {
                    logFailure("Direct read-only client storage scan failed", failure);
                }
            } else {
                clientWorldActive = false;
            }
        }
        collectPendingCommandAnchors(candidates);
        collectPendingSelectorSubclasses(candidates);
        if (!candidates.isEmpty()) {
            resolveResidentFailures(candidates.toArray(new Class<?>[0]));
            submitByLoader(candidates);
        }
        return active;
    }

    private void collectPendingCommandAnchors(List<Class<?>> candidates) {
        List<ClassLoader> loaders = anchorLoaders();
        for (ClassLoader loader : loaders) {
            addIfPendingAnchor(candidates, loader, ENTITY_SELECTOR_NAME);
            addIfPendingAnchor(candidates, loader, ENTITY_ARGUMENT_NAME);
            addIfPendingAnchor(candidates, loader, ENTITY_LIST_COMMAND_NAME);
        }
    }

    private void collectPendingSelectorSubclasses(List<Class<?>> candidates) {
        long now = System.nanoTime();
        long intervalMs = Math.max(50L, Long.getLong(PROP_SELECTOR_SCAN_INTERVAL_MS, DEFAULT_SELECTOR_SUBCLASS_SCAN_INTERVAL_MS));
        if (lastSelectorSubclassScanNanos != 0L
                && now - lastSelectorSubclassScanNanos < intervalMs * 1_000_000L) {
            return;
        }
        lastSelectorSubclassScanNanos = now;
        IJVNTIPointer backend = jvmti;
        if (backend == null) {
            return;
        }
        Class<?> selectorBase = resolveLoadedAnchor(ENTITY_SELECTOR_NAME);
        Class<?> argumentBase = resolveLoadedAnchor(ENTITY_ARGUMENT_NAME);
        if (selectorBase == null && argumentBase == null) {
            return;
        }
        Class<?>[] loaded;
        try {
            loaded = backend.getAllLoadedClasses();
        } catch (Throwable ignored) {
            return;
        }
        if (loaded == null || loaded.length == 0) {
            return;
        }
        for (Class<?> cls : loaded) {
            if (cls == null) continue;
            boolean matches = (selectorBase != null && selectorBase.isAssignableFrom(cls))
                    || (argumentBase != null && argumentBase.isAssignableFrom(cls));
            if (matches && targets.eligible(cls) && due(cls)) {
                candidates.add(cls);
            }
        }
    }

    private Class<?> resolveLoadedAnchor(String name) {
        for (ClassLoader loader : anchorLoaders()) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return null;
    }

    private List<ClassLoader> anchorLoaders() {
        List<ClassLoader> loaders = new ArrayList<>(3);
        addDistinctLoader(loaders, getClass().getClassLoader());
        try {
            addDistinctLoader(loaders, Thread.currentThread().getContextClassLoader());
        } catch (Throwable ignored) {
        }
        try {
            addDistinctLoader(loaders, net.minecraft.server.MinecraftServer.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        return loaders;
    }

    private static void addDistinctLoader(List<ClassLoader> loaders, ClassLoader loader) {
        if (loader != null && !loaders.contains(loader)) {
            loaders.add(loader);
        }
    }

    private void addIfPendingAnchor(List<Class<?>> candidates, ClassLoader loader, String name) {
        try {
            Class<?> cls = Class.forName(name, false, loader);
            if (targets.eligible(cls) && due(cls)) {
                candidates.add(cls);
            }
        } catch (ClassNotFoundException | LinkageError ignored) {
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

    @Override public void run() {
        long tid = Thread.currentThread().getId();
        if (!running || activeWorkerTid != tid) return;
        maskCurrentThreadEetopIfSafe();
        long delay = 200L;
        try {
            while (running && activeWorkerTid == tid) {
                try {
                    boolean active = scanAndSubmitDirect();
                    delay = active ? 200L : 1000L;
                } catch (Throwable failure) {
                    logFailure("Entity-storage worker round failed", failure);
                    delay = Math.min(5000L, Math.max(500L, delay * 2L));
                }
                ClassReflectionUtil.removeCachedReflectionData(HiddenThreads.sporeThreadClass);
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

    @Override public synchronized void stop() {
        running = false;
        activeWorkerTid = 0L;
    }

    @Override public boolean isRunning() { return running; }
    @Override public boolean isInstalled() { return installed; }
    @Override public boolean isUsingVmRedefine() { return useVmRedefine; }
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
