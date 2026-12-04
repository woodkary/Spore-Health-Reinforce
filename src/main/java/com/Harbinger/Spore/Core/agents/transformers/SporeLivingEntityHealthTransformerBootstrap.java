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
import sun.misc.Unsafe;

import java.util.*;

public final class SporeLivingEntityHealthTransformerBootstrap implements ICommonBootStrap  {
    private static final String ENTITY_RENDERER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderer";
    private static final String ENTITY_DISPATCHER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderDispatcher";
    private static final long CLASS_KLASS_OFFSET = 16L;
    private static final long KLASS_ACCESS_FLAGS_OFFSET = 164L;
    private static final int JVM_ACC_IS_HIDDEN_CLASS = 0x04000000;
    private static final int JVM_ACC_IS_BEING_REDEFINED=0x00100000;
    private static final boolean DISABLE_UNSAFE_HIDDEN_RETRANSFORM =
            Boolean.getBoolean("spore.transformer.disableUnsafeHiddenRetransform");
    private static final String[] RETRANSFORM_HOOK_DEPENDENCIES = {
            "com.Harbinger.Spore.Core.asmHooks.ISporeEntityHealth",
            "com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager",
            "com.Harbinger.Spore.Core.asmHooks.IDeathTimeManager",
            "com.Harbinger.Spore.Core.asmHooks.CustomDeathTimeManager",
            "com.Harbinger.Spore.Core.utils.effects.IEffectManager",
            "com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil",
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
        List<Class<?>> pending = collectMaybeHiddenRetransformTargets(classes);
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
        Map<Class<?>, KlassAndAccessFlags> hiddenFlags = new LinkedHashMap<>();
        List<Class<?>> targets = new ArrayList<>();
        try {
            for (Class<?> target : pending) {
                try {
                    if (target.isHidden()) {
                        KlassAndAccessFlags flags = modifyClassesAccessFlags(target);
                        if (flags == null) {
                            continue;
                        }
                        hiddenFlags.put(target, flags);
                    }
                    if (jvmti.isModifiableClass(target)) {
                        prepareRetransformDependencies(target);
                        targets.add(target);
                    }
                } catch (Throwable failure) {
                    logRetransformError(failure, "Cannot prepare %s for JVMTI retransform: %s",
                            target.getName(), failure.getMessage());
                }
            }
            retransformBisected(jvmti, List.copyOf(targets), runtimeRetransformedClasses, originalContextLoader);
        } finally {
            // Keep every prepared hidden class compatible throughout the entire recursion.
            for (var entry : hiddenFlags.entrySet()) {
                try {
                    resetToHidden(entry.getKey(), entry.getValue());
                } catch (Throwable restoreFailure) {
                    logRetransformError(restoreFailure, "Failed to restore hidden class flags for %s: %s",
                            entry.getKey().getName(), restoreFailure.getMessage());
                }
            }
        }
    }

    // The bootstrap monitor protects the weak success cache through preparation and submission.
    private List<Class<?>> collectMaybeHiddenRetransformTargets(Class<?>[] classes) {
        if (classes == null || classes.length == 0) {
            return Collections.emptyList();
        }
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> target : classes) {
            if (target == null || !seen.add(target) || runtimeRetransformedClasses.contains(target)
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

    private KlassAndAccessFlags modifyClassesAccessFlags(Class<?> clazz){
        if(clazz == null || !clazz.isHidden()){
            return null;
        }
        Unsafe uns= ClassUtil.getUnsafe();
        if (uns == null) {
            LogUtil.error("Unsafe is unavailable, skip hidden class retransform.");
            return null;
        }
        long klass=uns.getLong(clazz, CLASS_KLASS_OFFSET);
        if (klass == 0L) {
            return null;
        }
        int accessFlags=uns.getInt(klass + KLASS_ACCESS_FLAGS_OFFSET);
        if ((accessFlags & JVM_ACC_IS_HIDDEN_CLASS) == 0) {
            LogUtil.errorf("Hidden class %s does not expose expected hidden access flag, skip unsafe retransform.", clazz.getName());
            return null;
        }
        KlassAndAccessFlags original = new KlassAndAccessFlags(klass, accessFlags);
        uns.putInt(klass + KLASS_ACCESS_FLAGS_OFFSET, accessFlags & ~JVM_ACC_IS_HIDDEN_CLASS & ~JVM_ACC_IS_BEING_REDEFINED);
        return original;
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

    private void resetToHidden(Class<?> clazz, KlassAndAccessFlags klassAndAccessFlags){
        if(klassAndAccessFlags==null){
            return;
        }
        Unsafe uns= ClassUtil.getUnsafe();
        if (uns == null) {
            LogUtil.errorf("Unsafe is unavailable, cannot restore hidden class flag for %s.", clazz == null ? "null" : clazz.getName());
            return;
        }
        uns.putInt(klassAndAccessFlags.klass() + KLASS_ACCESS_FLAGS_OFFSET, klassAndAccessFlags.accessFlags());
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
            return jvmtiUtil.isRetransformClassesSupported()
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
        try {
            completed = retransformWithContextLoader(jvmti, targets, originalContextLoader);
        } catch (Throwable failure) {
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
        if (!completed) {
            return 0;
        }
        // Only submission failures above trigger splitting. Success bookkeeping is independent.
        if (succeeded != null) {
            succeeded.addAll(targets);
        }
        return targets.size();
    }

    private boolean retransformWithContextLoader(IJVNTIPointer jvmti, List<Class<?>> targets,
                                                  ClassLoader originalContextLoader) {
        Thread thread = Thread.currentThread();
        try {
            try {
                ClassLoader targetLoader = targets.get(0).getClassLoader();
                for (Class<?> target : targets) {
                    if (target.getClassLoader() != targetLoader) {
                        targetLoader = originalContextLoader;
                        break;
                    }
                }
                // A common null defining loader is valid; mixed batches use the caller's loader.
                if (thread.getContextClassLoader() != targetLoader) {
                    thread.setContextClassLoader(targetLoader);
                }
            } catch (Throwable failure) {
                logRetransformError(failure, "Cannot prepare context loader for JVMTI batch: %s", failure.getMessage());
                return false;
            }
            jvmti.retransformClasses(targets.toArray(new Class<?>[0]));
            return true;
        } finally {
            // This finishes before a failed batch recurses, even if a previous restore failed.
            try {
                if (thread.getContextClassLoader() != originalContextLoader) {
                    thread.setContextClassLoader(originalContextLoader);
                }
            } catch (Throwable restoreFailure) {
                logRetransformError(restoreFailure, "Failed to restore ContextClassLoader after JVMTI retransform: %s",
                        restoreFailure.getMessage());
            }
        }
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
                || clazz.isHidden()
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
        return name != null && (name.contains("/0x") || name.contains("+0x"));
    }

    public record KlassAndAccessFlags(long klass,int accessFlags){
    }
}
