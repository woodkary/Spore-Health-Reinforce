package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.util.*;

public final class SporeLivingEntityHealthTransformerBootstrap implements ICommonBootStrap, IRendererRetransformDelegate {
    public static final String PROP_DISABLE_RENDERER_WORKER = "spore.entityRenderer.disableWorker";
    private static final String ENTITY_RENDERER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderer";
    private static final String ENTITY_DISPATCHER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderDispatcher";
    private static final String[] CLIENT_RENDERER_CORE_ANCHORS = {
            "net.minecraft.client.renderer.entity.EntityRenderer",
            "net.minecraft.client.renderer.entity.LivingEntityRenderer",
            "net.minecraft.client.renderer.entity.MobRenderer",
            "net.minecraft.client.renderer.entity.HumanoidMobRenderer",
            "net.minecraft.client.renderer.entity.EntityRenderDispatcher",
            "net.minecraft.client.renderer.entity.player.PlayerRenderer"
    };
    private static final int VM_REDEFINE_MAX_BATCH_SIZE = 32;
    private static final boolean DISABLE_UNSAFE_HIDDEN_RETRANSFORM =
            Boolean.getBoolean("spore.transformer.disableUnsafeHiddenRetransform");
    private static final String[] RETRANSFORM_HOOK_DEPENDENCIES = {
            "com.Harbinger.Spore.Core.asmHooks.ISporeEntityHealth",
            "com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager",
            "com.Harbinger.Spore.Core.asmHooks.IEntityHealth",
            "com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager",
            "com.Harbinger.Spore.Core.asmHooks.LifeCycleCallSiteLambdaAdapter",
            "com.Harbinger.Spore.Core.asmHooks.IDeathTimeManager",
            "com.Harbinger.Spore.Core.asmHooks.CustomDeathTimeManager",
            "com.Harbinger.Spore.Sentities.BaseEntities.CustomDeathTimeEntity",
            "com.Harbinger.Spore.Core.utils.effects.IEffectManager",
            "com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil",
            "com.Harbinger.Spore.Core.utils.simpleRemoval.ISimpleRemoval",
            "com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil",
            "net.minecraft.world.entity.LivingEntity",
            "net.minecraft.world.entity.Entity",
            "net.minecraft.world.effect.MobEffect",
            "net.minecraft.world.effect.MobEffectInstance"
    };
    public static final ICommonBootStrap INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            ICommonBootStrap.class,
            SporeLivingEntityHealthTransformerBootstrap.class
    );
    private volatile Map<Class<?>, SelfTransformer> entityTransformers;
    private volatile SelfTransformer rendererTransformer;
    private volatile SelfTransformer dispatcherTransformer;
    private volatile boolean jvmtiTransInstalled;
    private volatile boolean entityTransformersInstalled;
    private volatile boolean useVmRedefine;
    private volatile int activeVmRedefineTier;
    private volatile boolean loadedLivingEntitiesRetransformed;
    private final Set<Class<?>> runtimeRetransformedClasses =
            Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public synchronized void retransformMaybeHiddenClasses(Class<?>... classes) {
        retransformMaybeHiddenClasses(false, classes);
    }

    @Override
    public synchronized void retransformMaybeHiddenClasses(boolean force, Class<?>... classes) {
        List<Class<?>> pending = collectMaybeHiddenRetransformTargets(classes, force);
        if (pending.isEmpty()) {
            return;
        }
        IJVNTIPointer jvmti;
        ClassLoader originalContextLoader;
        try {
            originalContextLoader = Thread.currentThread().getContextClassLoader();
            jvmti = JVMTIPointerUtil.newInstance();
            if (!isEntityHookReady(jvmti)) {
                return;
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot prepare JVMTI for LivingEntity retransformation: %s", failure.getMessage());
            return;
        }
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> target : pending) {
            try {
                // Resolve dependencies before entering the shared, single-class hidden window.
                prepareRetransformDependencies(target);
                if (ICommonBootStrap.usesHiddenCompatibility(target)
                        || (useVmRedefine && activeVmRedefineTier >= 2)
                        || jvmti.isModifiableClass(target)) {
                    targets.add(target);
                }
            } catch (Throwable failure) {
                logRetransformError(failure, "Cannot prepare %s for JVMTI retransform: %s",
                        target.getName(), failure.getMessage());
            }
        }
        retransformBisected(jvmti, List.copyOf(targets), runtimeRetransformedClasses, originalContextLoader);
    }

    @Override
    public synchronized void invalidateRetransformedCache(Class<?>... classes) {
        if (classes == null || classes.length == 0) {
            return;
        }
        for (Class<?> target : classes) {
            if (target != null) {
                runtimeRetransformedClasses.remove(target);
            }
        }
    }

    // The bootstrap monitor protects the weak success cache through preparation and submission.
    private List<Class<?>> collectMaybeHiddenRetransformTargets(Class<?>[] classes, boolean force) {
        if (classes == null || classes.length == 0) {
            return Collections.emptyList();
        }
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> target : classes) {
            if (target == null || !seen.add(target) || (!force && runtimeRetransformedClasses.contains(target))
                    || target.isArray() || target.isPrimitive() || target.isInterface()
                    || !LivingEntity.class.isAssignableFrom(target)) {
                continue;
            }
            if (ICommonBootStrap.usesHiddenCompatibility(target) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
                LogUtil.logf(
                        "Skip hidden-like LivingEntity class %s during post-definition retransform; it must be transformed when defined.",
                        target.getName());
                continue;
            }
            targets.add(target);
        }
        return targets;
    }

    private void prepareRetransformDependencies(Class<?> clazz) {
        if (clazz == null) {
            return;
        }
        ClassLoader loader = clazz.getClassLoader();
        for (String dependency : RETRANSFORM_HOOK_DEPENDENCIES) {
            resolveDependencyForRetransform(loader, dependency);
        }
    }

    private void resolveDependencyForRetransform(ClassLoader loader, String className) {
        try {
            Class.forName(className, false, loader);
        } catch (Throwable ignored) {
            try {
                Class.forName(className, false, SporeLivingEntityHealthTransformerBootstrap.class.getClassLoader());
            } catch (Throwable ignoredAgain) {
            }
        }
    }

    @Override
    public synchronized void installAndRetransform() {
        if (loadedLivingEntitiesRetransformed) {
            if (FMLEnvironment.dist == Dist.CLIENT
                    && !Boolean.getBoolean(PROP_DISABLE_RENDERER_WORKER)
                    && !ClientEntityRendererScannerHolder.INSTANCE.isRunning()) {
                ensureClientRendererScannerStarted(JVMTIPointerUtil.newInstance(), null);
            }
            return;
        }
        try {
            ClassLoader originalContextLoader = Thread.currentThread().getContextClassLoader();
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (!isJvmtiReady(jvmti)) {
                return;
            }
            List<Class<?>> targets = new ArrayList<>();
            Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            boolean prepared = true;

            Class<?>[] loaded = getAllLoadedClassesSafely(jvmti, useVmRedefine);
            if (loaded != null && loaded.length > 0) {
                for (Class<?> target : loaded.clone()) {
                    if (!seen.add(target)) {
                        continue;
                    }
                    try {
                        if (shouldRetransform(jvmti, target)) {
                            prepareRetransformDependencies(target);
                            targets.add(target);
                        }
                    } catch (Throwable failure) {
                        prepared = false;
                        logRetransformError(failure, "Cannot prepare %s for retransform: %s",
                                target.getName(), failure.getMessage());
                    }
                }
            }

            if (useVmRedefine) {
                prepared &= collectExplicitCoreAnchors(jvmti, seen, targets);
            }

            if (targets.isEmpty()) {
                if (useVmRedefine) {
                    ensureClientRendererScannerStarted(jvmti, null);
                }
                return;
            }

            Set<Class<?>> succeeded = Collections.newSetFromMap(new IdentityHashMap<>());
            int transformed = useVmRedefine
                    ? retransformStartupVmRedefine(jvmti, targets, succeeded, originalContextLoader)
                    : retransformBisected(jvmti, List.copyOf(targets), succeeded, originalContextLoader);
            loadedLivingEntitiesRetransformed = prepared && transformed > 0 && transformed == targets.size();
            String channel = useVmRedefine
                    ? "VM_RedefineClasses(tier=" + activeVmRedefineTier + ")"
                    : "JVMTI";
            LogUtil.logf("Retransformed %d/%d loaded LivingEntity and renderer classes via %s.",
                    transformed, targets.size(), channel);
            ensureClientRendererScannerStarted(jvmti, succeeded);
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot scan loaded classes for retransform: %s", failure.getMessage());
        }
    }

    private Class<?>[] getAllLoadedClassesSafely(IJVNTIPointer jvmti, boolean tolerateFailure) {
        try {
            return jvmti.getAllLoadedClasses();
        } catch (Throwable failure) {
            if (!tolerateFailure) {
                throw failure;
            }
            LogUtil.errorf("getAllLoadedClasses failed under VM_RedefineClasses mode; falling back to core anchors: %s",
                    failure.getMessage());
            return null;
        }
    }

    private boolean collectExplicitCoreAnchors(IJVNTIPointer jvmti, Set<Class<?>> seen, List<Class<?>> targets) {
        boolean allPrepared = true;
        if (seen.add(LivingEntity.class)) {
            try {
                if (shouldRetransform(jvmti, LivingEntity.class)) {
                    prepareRetransformDependencies(LivingEntity.class);
                    targets.add(LivingEntity.class);
                }
            } catch (Throwable failure) {
                allPrepared = false;
                logRetransformError(failure, "Cannot prepare core anchor %s for retransform: %s",
                        LivingEntity.class.getName(), failure.getMessage());
            }
        }
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return allPrepared;
        }
        ClassLoader primary = LivingEntity.class.getClassLoader();
        ClassLoader fallback = SporeLivingEntityHealthTransformerBootstrap.class.getClassLoader();
        for (String name : CLIENT_RENDERER_CORE_ANCHORS) {
            Class<?> anchor = resolveAnchorClass(name, primary, fallback);
            if (anchor == null || !seen.add(anchor)) {
                continue;
            }
            try {
                if (shouldRetransform(jvmti, anchor)) {
                    prepareRetransformDependencies(anchor);
                    targets.add(anchor);
                }
            } catch (Throwable failure) {
                allPrepared = false;
                logRetransformError(failure, "Cannot prepare client renderer anchor %s for retransform: %s",
                        anchor.getName(), failure.getMessage());
            }
        }
        return allPrepared;
    }

    private static Class<?> resolveAnchorClass(String binaryName, ClassLoader primary, ClassLoader fallback) {
        if (primary != null) {
            try {
                return Class.forName(binaryName, false, primary);
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        if (fallback != null && fallback != primary) {
            try {
                return Class.forName(binaryName, false, fallback);
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return null;
    }

    private int retransformStartupVmRedefine(IJVNTIPointer jvmti,
                                             List<Class<?>> targets,
                                             Set<Class<?>> succeeded,
                                             ClassLoader originalContextLoader) {
        Map<ClassLoader, List<Class<?>>> byLoader = new IdentityHashMap<>();
        List<Class<?>> bootstrapBatch = null;
        int total = 0;
        for (Class<?> target : targets) {
            if (ICommonBootStrap.usesHiddenCompatibility(target)) {
                total += retransformBisected(jvmti, List.of(target), succeeded, originalContextLoader);
                continue;
            }
            ClassLoader loader = target.getClassLoader();
            if (loader == null) {
                if (bootstrapBatch == null) {
                    bootstrapBatch = new ArrayList<>();
                }
                bootstrapBatch.add(target);
            } else {
                List<Class<?>> list = byLoader.get(loader);
                if (list == null) {
                    list = new ArrayList<>();
                    byLoader.put(loader, list);
                }
                list.add(target);
            }
        }
        if (bootstrapBatch != null) {
            total += retransformChunked(jvmti, bootstrapBatch, succeeded, originalContextLoader);
        }
        for (List<Class<?>> list : byLoader.values()) {
            total += retransformChunked(jvmti, list, succeeded, originalContextLoader);
        }
        return total;
    }

    private int retransformChunked(IJVNTIPointer jvmti,
                                   List<Class<?>> targets,
                                   Set<Class<?>> succeeded,
                                   ClassLoader originalContextLoader) {
        int total = 0;
        for (int start = 0; start < targets.size(); start += VM_REDEFINE_MAX_BATCH_SIZE) {
            int end = Math.min(targets.size(), start + VM_REDEFINE_MAX_BATCH_SIZE);
            total += retransformBisected(jvmti, List.copyOf(targets.subList(start, end)), succeeded, originalContextLoader);
        }
        return total;
    }

    private void ensureClientRendererScannerStarted(IJVNTIPointer jvmti, Set<Class<?>> confirmedStartup) {
        if (FMLEnvironment.dist != Dist.CLIENT || Boolean.getBoolean(PROP_DISABLE_RENDERER_WORKER)) {
            return;
        }
        try {
            IClientEntityRendererScanner scanner = ClientEntityRendererScannerHolder.INSTANCE;
            if (scanner == null) {
                return;
            }
            if (confirmedStartup != null && !confirmedStartup.isEmpty()) {
                List<Class<?>> confirmedRenderers = new ArrayList<>();
                for (Class<?> clazz : confirmedStartup) {
                    if (isExternalEntityRendererOrDispatcher(clazz)) {
                        confirmedRenderers.add(clazz);
                    }
                }
                if (!confirmedRenderers.isEmpty()) {
                    scanner.markAlreadyTransformed(confirmedRenderers);
                }
            }
            if (jvmti != null) {
                scanner.start(jvmti, useVmRedefine, this);
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot initialize client EntityRenderer background scanner: %s", failure.getMessage());
        }
    }

    private boolean isJvmtiReady(IJVNTIPointer jvmtiUtil) {
        if (jvmtiUtil == null) {
            return false;
        }
        try {
            if (!jvmtiUtil.hasExactClassReferences()) {
                return false;
            }
            ensureLocalTransformersCreated(true);
            int vmTier = tryEnableVmRedefine(jvmtiUtil);
            if (vmTier > 0) {
                tryBestEffortJvmtiInstall(jvmtiUtil, true);
                return true;
            }
            return jvmtiUtil.isRetransformClassesSupported()
                    && installTransformers(jvmtiUtil)
                    && jvmtiUtil.isTransformerHookInstalled();
        } catch (Throwable t) {
            LogUtil.errorf("JVMTI transformer backend is unavailable: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private boolean isEntityHookReady(IJVNTIPointer jvmtiUtil) {
        if (jvmtiUtil == null) {
            return false;
        }
        try {
            if (!jvmtiUtil.hasExactClassReferences()) {
                return false;
            }
            ensureLocalTransformersCreated(false);
            int vmTier = tryEnableVmRedefine(jvmtiUtil);
            if (vmTier > 0) {
                tryBestEffortJvmtiInstall(jvmtiUtil, false);
                return true;
            }
            return jvmtiUtil.isRetransformClassesSupported()
                    && installEntityTransformers(jvmtiUtil)
                    && jvmtiUtil.isTransformerHookInstalled();
        } catch (Throwable t) {
            LogUtil.errorf("JVMTI entity transformer hook is unavailable: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private int tryEnableVmRedefine(IJVNTIPointer jvmti) {
        try {
            int tier = jvmti.ensureVmRedefineBridge();
            if (tier > 0) {
                if (tier == 1) {
                    try {
                        jvmti.addCapabilities();
                    } catch (Throwable ignored) {
                    }
                }
                activeVmRedefineTier = tier;
                useVmRedefine = true;
                return tier;
            }
        } catch (Throwable failure) {
            LogUtil.errorf("VM_RedefineClasses bridge probe failed; falling back to JVMTI CFLH: %s", failure.getMessage());
        }
        activeVmRedefineTier = 0;
        useVmRedefine = false;
        return 0;
    }

    private void tryBestEffortJvmtiInstall(IJVNTIPointer jvmti, boolean includeClientRenderers) {
        try {
            if (jvmti.isRetransformClassesSupported()) {
                if (includeClientRenderers) {
                    installTransformers(jvmti);
                } else {
                    installEntityTransformers(jvmti);
                }
            }
        } catch (Throwable ignored) {
            // Direct VM_RedefineClasses does not depend on JVMTI ClassFileLoadHook.
        }
    }

    private void ensureLocalTransformersCreated(boolean includeClientRenderers) {
        if (entityTransformers == null) {
            Map<Class<?>, SelfTransformer> transforms = new LinkedHashMap<>();
            transforms.put(SporeLivingEntityHealthTransformer.class, SporeLivingEntityHealthTransformer.newSelfTransformer());
            transforms.put(SporeLivingEntityDeathTimeTransformer.class, SporeLivingEntityDeathTimeTransformer.newSelfTransformer());
            transforms.put(SporeLivingEntityEffectApplicationTransformer.class, SporeLivingEntityEffectApplicationTransformer.newSelfTransformer());
            entityTransformers = transforms;
        }
        if (includeClientRenderers) {
            if (rendererTransformer == null) {
                rendererTransformer = SporeEntityRendererTransformer.newSelfTransformer();
            }
            if (FMLEnvironment.dist == Dist.CLIENT && dispatcherTransformer == null) {
                try {
                    if (SporeEntityRenderDispatcherTransformer.isHookAvailable()) {
                        dispatcherTransformer = SporeEntityRenderDispatcherTransformer.newSelfTransformer();
                    }
                } catch (Throwable failure) {
                    LogUtil.errorf("Cannot initialize the client dispatcher transformer: %s", failure.getMessage());
                }
            }
        }
    }

    private boolean installTransformers(IJVNTIPointer jvmti) {
        if (jvmtiTransInstalled && jvmti.isTransformerHookInstalled()) {
            return true;
        }
        if (!installEntityTransformers(jvmti)) {
            return false;
        }
        ensureLocalTransformersCreated(true);
        jvmti.addTransformer(SporeEntityRendererTransformer.class, rendererTransformer);
        if (FMLEnvironment.dist == Dist.CLIENT && dispatcherTransformer != null) {
            jvmti.addTransformer(SporeEntityRenderDispatcherTransformer.class, dispatcherTransformer);
        }
        jvmtiTransInstalled = jvmti.isTransformerHookInstalled();
        return jvmtiTransInstalled;
    }

    private boolean installEntityTransformers(IJVNTIPointer jvmti) {
        if (!entityTransformersInstalled || !jvmti.isTransformerHookInstalled()) {
            ensureLocalTransformersCreated(false);
            for (var entry : entityTransformers.entrySet()) {
                jvmti.addTransformer(entry.getKey(), entry.getValue());
            }
            entityTransformersInstalled = jvmti.isTransformerHookInstalled();
        }
        return entityTransformersInstalled;
    }

    @Override
    public byte[] transformForVmRedefine(Class<?> targetClass, byte[] classfileBuffer) {
        if (targetClass == null || classfileBuffer == null || classfileBuffer.length == 0) {
            return null;
        }
        cacheSuperChain(targetClass);
        ClassLoader loader = targetClass.getClassLoader();
        String internalName = normalizeTransformInternalName(targetClass);
        byte[] working = classfileBuffer;
        boolean modified = false;
        Map<Class<?>, SelfTransformer> entities = entityTransformers;
        if (entities != null) {
            for (SelfTransformer transformer : entities.values()) {
                if (transformer == null) {
                    continue;
                }
                byte[] next = transformer.transformClassByte(loader, internalName, working);
                if (next != null && next.length > 0) {
                    working = next;
                    modified = true;
                }
            }
        }
        SelfTransformer renderer = rendererTransformer;
        if (renderer != null) {
            byte[] next = renderer.transformClassByte(loader, internalName, working);
            if (next != null && next.length > 0) {
                working = next;
                modified = true;
            }
        }
        SelfTransformer dispatcher = dispatcherTransformer;
        if (dispatcher != null) {
            byte[] next = dispatcher.transformClassByte(loader, internalName, working);
            if (next != null && next.length > 0) {
                working = next;
                modified = true;
            }
        }
        RetransformCallbackObserver.recordConfirmedClass(targetClass);
        return modified ? working : null;
    }

    @Override
    public boolean isEligibleRendererOrDispatcher(Class<?> clazz) {
        if (clazz == null
                || clazz.getName().contains(ClassUtil.FALLBACK_HIDDEN_SUFFIX_MARKER)
                || clazz.isArray()
                || clazz.isPrimitive()
                || clazz.isInterface()) {
            return false;
        }
        if (isHiddenLikeClass(clazz) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
            return false;
        }
        return isExternalEntityRendererOrDispatcher(clazz);
    }

    @Override
    public void prepareDependenciesForRetransform(Class<?> clazz) {
        prepareRetransformDependencies(clazz);
    }

    private static void cacheSuperChain(Class<?> type) {
        try {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                Class<?> sup = current.getSuperclass();
                if (sup == null) {
                    break;
                }
                SuperClassCache.cacheSuperName(
                        normalizeTransformInternalName(current),
                        normalizeTransformInternalName(sup)
                );
            }
        } catch (Throwable ignored) {
        }
    }

    private static String normalizeTransformInternalName(Class<?> targetClass) {
        String internal = targetClass.getName().replace('.', '/');
        int slashHex = internal.indexOf("/0x");
        if (slashHex > 0) {
            return internal.substring(0, slashHex);
        }
        int plusHex = internal.indexOf("+0x");
        if (plusHex > 0) {
            return internal.substring(0, plusHex);
        }
        return internal;
    }

    private int retransformBisected(IJVNTIPointer jvmti, List<Class<?>> targets,
                                    Set<Class<?>> succeeded, ClassLoader originalContextLoader) {
        if (targets.isEmpty()) {
            return 0;
        }
        boolean completed;
        RetransformCallbackObserver.Observation observation = RetransformCallbackObserver.begin(targets);
        try {
            completed = retransformWithContextLoader(jvmti, targets, originalContextLoader);
        } catch (Throwable failure) {
            RetransformCallbackObserver.end(observation);
            if (targets.size() == 1) {
                Class<?> target = targets.get(0);
                logRetransformError(failure, "Skipped LivingEntity class %s during retransform: %s",
                        target.getName(), failure.getMessage());
                try {
                    SporeTransformerDebugDump.dumpFailedTransform("jvmti", target, failure);
                } catch (Throwable ignored) {
                    // Diagnostics must not prevent the remaining branches from running.
                }
                return 0;
            }
            try {
                LogUtil.errorf("JVMTI retransform failed for %d LivingEntity/renderer classes; splitting: %s",
                        targets.size(), failure.getMessage());
            } catch (Throwable ignored) {
            }
            int middle = targets.size() / 2;
            return retransformBisected(jvmti, targets.subList(0, middle), succeeded, originalContextLoader)
                    + retransformBisected(jvmti, targets.subList(middle, targets.size()), succeeded, originalContextLoader);
        }
        RetransformCallbackObserver.end(observation);
        if (!completed) {
            return 0;
        }
        // Verify that ClassFileLoadHook actually fired instead of returning silently with zero callbacks.
        List<Class<?>> unconfirmed = null;
        for (Class<?> target : targets) {
            if (!observation.wasConfirmed(target)) {
                if (unconfirmed == null) {
                    unconfirmed = new ArrayList<>();
                }
                unconfirmed.add(target);
            }
        }
        RetransformCallbackObserver.Observation retryObservation = null;
        boolean retryCompleted = false;
        if (unconfirmed != null && !unconfirmed.isEmpty()) {
            if (!useVmRedefine) {
                try {
                    LogUtil.errorf("JVMTI retransform observed NO_CALLBACK for %d class(es); re-asserting CFLH and retrying once.",
                            unconfirmed.size());
                } catch (Throwable ignored) {
                }
                try {
                    jvmti.reassertClassFileLoadHook();
                } catch (Throwable ignored) {
                }
            } else {
                try {
                    LogUtil.errorf("VM_RedefineClasses observed NO_CALLBACK for %d class(es); retrying once.",
                            unconfirmed.size());
                } catch (Throwable ignored) {
                }
            }
            retryObservation = RetransformCallbackObserver.begin(unconfirmed);
            try {
                retryCompleted = retransformWithContextLoader(jvmti, unconfirmed, originalContextLoader);
            } catch (Throwable retryFailure) {
                logRetransformError(retryFailure, "Retransform self-heal retry failed: %s",
                        retryFailure.getMessage());
            } finally {
                RetransformCallbackObserver.end(retryObservation);
            }
        }
        int confirmedCount = 0;
        for (Class<?> target : targets) {
            boolean confirmed = observation.wasConfirmed(target)
                    || (retryCompleted && retryObservation != null && retryObservation.wasConfirmed(target));
            if (confirmed) {
                confirmedCount++;
                if (succeeded != null) {
                    succeeded.add(target);
                }
            }
        }
        return confirmedCount;
    }

    private boolean retransformWithContextLoader(IJVNTIPointer jvmti, List<Class<?>> targets,
                                                  ClassLoader originalContextLoader) {
        Class<?>[] targetArray = targets.toArray(new Class<?>[0]);
        HiddenRetransformCoordinator.Result result;
        if (useVmRedefine) {
            result = HiddenRetransformCoordinator.INSTANCE.retransformViaVmRedefine(jvmti, this, targetArray);
            if (result.status() == HiddenRetransformCoordinator.Status.UNAVAILABLE
                    && jvmti.isRetransformClassesSupported()
                    && jvmti.isTransformerHookInstalled()) {
                result = HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, targetArray);
            }
        } else {
            result = HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, targetArray);
        }
        if (result.status() == HiddenRetransformCoordinator.Status.RESTORE_FAILED) {
            logRetransformError(result.failure(), "Cannot restore state after retransform batch: %s", result.failure());
            return false;
        }
        if (!result.successful()) {
            if (result.failure() instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            if (result.failure() instanceof Error error) throw error;
            throw new IllegalStateException("Coordinated retransformation did not complete: " + result.status(),
                    result.failure());
        }
        return true;
    }

    private void logRetransformError(Throwable failure, String format, Object... arguments) {
        try {
            LogUtil.errorf(format, arguments);
            LogUtil.printStackTrace(failure);
        } catch (Throwable ignored) {
            // A logging failure must not change request success or interrupt cleanup.
        }
    }

    private boolean shouldRetransform(IJVNTIPointer jvmtiUtil, Class<?> clazz) {
        if (clazz == null
                || jvmtiUtil == null
                || ClassUtil.isHiddenOrFallbackCopy(clazz)
                || clazz.getName().contains(ClassUtil.FALLBACK_HIDDEN_SUFFIX_MARKER)
                || clazz.isArray()
                || clazz.isPrimitive()
                || clazz.isInterface()) {
            return false;
        }
        if (isHiddenLikeClass(clazz) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
            return false;
        }
        if (!isLivingEntityOrExternalEntityRenderer(clazz)) {
            return false;
        }
        if (useVmRedefine && activeVmRedefineTier >= 2) {
            return true;
        }
        return jvmtiUtil.isModifiableClass(clazz);
    }

    private boolean isLivingEntityOrExternalEntityRenderer(Class<?> clazz) {
        if (LivingEntity.class.isAssignableFrom(clazz)) {
            return true;
        }
        return isExternalEntityRendererOrDispatcher(clazz);
    }

    private boolean isExternalEntityRendererOrDispatcher(Class<?> clazz) {
        if (clazz == null || SporeClassFilter.isOwnInternalName(clazz.getName().replace('.', '/'))) {
            return false;
        }
        for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
            if (FMLEnvironment.dist == Dist.CLIENT && ENTITY_DISPATCHER_CLASS_NAME.equals(current.getName())) {
                return true;
            }
            if (ENTITY_RENDERER_CLASS_NAME.equals(current.getName())) {
                return true;
            }
        }
        return false;
    }


    private boolean isHiddenLikeClass(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        String name = clazz.getName();
        return name != null
                && (name.contains("/0x")
                || name.contains("+0x")
                || name.contains(ClassUtil.FALLBACK_HIDDEN_SUFFIX_MARKER));
    }

    public record KlassAndAccessFlags(long klass,int accessFlags){
    }
}
