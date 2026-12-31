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

public final class SporeLivingEntityHealthTransformerBootstrap implements ICommonBootStrap  {
    private static final String ENTITY_RENDERER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderer";
    private static final String ENTITY_DISPATCHER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderDispatcher";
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
    private Map<Class<?>, SelfTransformer> entityTransformers;
    private SelfTransformer rendererTransformer;
    private SelfTransformer dispatcherTransformer;
    private volatile boolean jvmtiTransInstalled;
    private volatile boolean entityTransformersInstalled;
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
                if (ICommonBootStrap.usesHiddenCompatibility(target) || jvmti.isModifiableClass(target)) {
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
            return;
        }
        try {
            ClassLoader originalContextLoader = Thread.currentThread().getContextClassLoader();
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (!isJvmtiReady(jvmti)) {
                return;
            }
            Class<?>[] loaded = jvmti.getAllLoadedClasses();
            if (loaded == null || loaded.length == 0) {
                return;
            }
            List<Class<?>> targets = new ArrayList<>();
            Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            boolean prepared = true;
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
                    logRetransformError(failure, "Cannot prepare %s for JVMTI retransform: %s",
                            target.getName(), failure.getMessage());
                }
            }
            int transformed = retransformBisected(jvmti, List.copyOf(targets), null, originalContextLoader);
            loadedLivingEntitiesRetransformed = prepared && transformed > 0 && transformed == targets.size();
            LogUtil.logf("Retransformed %d/%d loaded LivingEntity and renderer classes via JVMTI.", transformed, targets.size());
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot scan loaded classes via JVMTI: %s", failure.getMessage());
        }
    }

    private boolean isJvmtiReady(IJVNTIPointer jvmtiUtil) {
        if (jvmtiUtil == null) {
            return false;
        }
        try {
            return jvmtiUtil.hasExactClassReferences() && jvmtiUtil.isRetransformClassesSupported()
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
            return jvmtiUtil.hasExactClassReferences() && jvmtiUtil.isRetransformClassesSupported()
                    && installEntityTransformers(jvmtiUtil)
                    && jvmtiUtil.isTransformerHookInstalled();
        } catch (Throwable t) {
            LogUtil.errorf("JVMTI entity transformer hook is unavailable: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private boolean installTransformers(IJVNTIPointer jvmti) {
        if (jvmtiTransInstalled && jvmti.isTransformerHookInstalled()) {
            return true;
        }
        if (!installEntityTransformers(jvmti)) {
            return false;
        }
        if (rendererTransformer == null) {
            rendererTransformer = SporeEntityRendererTransformer.newSelfTransformer();
        }
        jvmti.addTransformer(SporeEntityRendererTransformer.class, rendererTransformer);
        if (FMLEnvironment.dist == Dist.CLIENT) {
            try {
                if (SporeEntityRenderDispatcherTransformer.isHookAvailable()) {
                    if (dispatcherTransformer == null) {
                        dispatcherTransformer = SporeEntityRenderDispatcherTransformer.newSelfTransformer();
                    }
                    jvmti.addTransformer(SporeEntityRenderDispatcherTransformer.class, dispatcherTransformer);
                }
            } catch (Throwable failure) {
                LogUtil.errorf("Cannot install the client dispatcher transformer: %s", failure.getMessage());
            }
        }
        jvmtiTransInstalled = jvmti.isTransformerHookInstalled();
        return jvmtiTransInstalled;
    }

    private boolean installEntityTransformers(IJVNTIPointer jvmti) {
        if (!entityTransformersInstalled || !jvmti.isTransformerHookInstalled()) {
            if (entityTransformers == null) {
                Map<Class<?>, SelfTransformer> transforms = new LinkedHashMap<>();
                transforms.put(SporeLivingEntityHealthTransformer.class, SporeLivingEntityHealthTransformer.newSelfTransformer());
                transforms.put(SporeLivingEntityDeathTimeTransformer.class, SporeLivingEntityDeathTimeTransformer.newSelfTransformer());
                transforms.put(SporeLivingEntityEffectApplicationTransformer.class, SporeLivingEntityEffectApplicationTransformer.newSelfTransformer());
                entityTransformers = transforms;
            }
            for (var entry : entityTransformers.entrySet()) {
                jvmti.addTransformer(entry.getKey(), entry.getValue());
            }
            entityTransformersInstalled = jvmti.isTransformerHookInstalled();
        }
        return entityTransformersInstalled;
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
            try {
                LogUtil.errorf("JVMTI retransform observed NO_CALLBACK for %d class(es); re-asserting CFLH and retrying once.",
                        unconfirmed.size());
            } catch (Throwable ignored) {
            }
            try {
                jvmti.reassertClassFileLoadHook();
            } catch (Throwable ignored) {
            }
            retryObservation = RetransformCallbackObserver.begin(unconfirmed);
            try {
                retryCompleted = retransformWithContextLoader(jvmti, unconfirmed, originalContextLoader);
            } catch (Throwable retryFailure) {
                logRetransformError(retryFailure, "CFLH self-heal retransform retry failed: %s",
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
        HiddenRetransformCoordinator.Result result = HiddenRetransformCoordinator.INSTANCE
                .retransform(jvmti, targets.toArray(new Class<?>[0]));
        if (result.status() == HiddenRetransformCoordinator.Status.RESTORE_FAILED) {
            logRetransformError(result.failure(), "Cannot restore state after JVMTI batch: %s", result.failure());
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
        return jvmtiUtil.isModifiableClass(clazz);
    }
    private boolean isLivingEntityOrExternalEntityRenderer(Class<?> clazz) {
        if (LivingEntity.class.isAssignableFrom(clazz)) {
            return true;
        }
        for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
            if (FMLEnvironment.dist == Dist.CLIENT && ENTITY_DISPATCHER_CLASS_NAME.equals(current.getName())) {
                return true;
            }
            if (ENTITY_RENDERER_CLASS_NAME.equals(current.getName())
                    && !SporeClassFilter.isOwnInternalName(clazz.getName().replace('.', '/'))) {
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
