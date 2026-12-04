package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IInstrumentations;
import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.InstrumentationUtil;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import sun.misc.Unsafe;

import java.lang.instrument.ClassFileTransformer;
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
    private volatile boolean hiddenRetransformInstalled;
    private volatile boolean entityTransformersInstalled;
    private volatile boolean loadedLivingEntitiesRetransformed;
    private final Set<Class<?>> runtimeRetransformedClasses =
            Collections.newSetFromMap(new WeakHashMap<>());

    private IJVNTIPointer ensureJVMTIUtil(IJVNTIPointer jvmtiUtil){
        if(jvmtiUtil == null){
            return JVMTIPointerUtil.newInstance();
        }
        return jvmtiUtil;
    }
    @Override
    public synchronized void retransformMaybeHiddenClasses(Class<?>... classes){
        Set<Class<?>> pending = submitOrdinaryTargets(classes);
        if (pending.isEmpty()) {
            return;
        }
        Set<Class<?>> succeeded = new HashSet<>();
        Map<Class<?>,KlassAndAccessFlags> hiddenAddresses=new HashMap<>();
        try {
            IInstrumentations instrumentation = InstrumentationUtil.getInstance();
            boolean instrumentationReady = instrumentation != null
                    && instrumentation.isRetransformClassesSupported()
                    && installTransformersForHiddenRetransform(instrumentation);
            IJVNTIPointer jvmUtil = null;
            boolean jvmtiReady = false;
            if (!instrumentationReady) {
                jvmUtil = ensureJVMTIUtil(null);
                jvmtiReady = isEntityHookReady(jvmUtil);
            }
            if (!instrumentationReady && !jvmtiReady) {
                LogUtil.error("No usable transformer backend for hidden LivingEntity classes.");
                return;
            }
            List<Class<?>> targets=collectMaybeHiddenRetransformTargets(
                    pending.toArray(new Class<?>[0]),
                    hiddenAddresses,
                    instrumentation,
                    jvmUtil,
                    instrumentationReady,
                    jvmtiReady
            );
            if (targets.isEmpty()) {
                return;
            }
            if (instrumentationReady) {
                retransformBisected(instrumentation, targets, succeeded);
                List<Class<?>> toRetransform = new ArrayList<>();
                for (Class<?> target : targets) {
                    if (!succeeded.contains(target)) {
                        toRetransform.add(target);
                    }
                }
                if (toRetransform.isEmpty()) {
                    return;
                }
                jvmUtil = ensureJVMTIUtil(jvmUtil);
                if (isEntityHookReady(jvmUtil)) {
                    retransformBisected(jvmUtil, toRetransform, succeeded);
                }
                return;
            }
            retransformBisected(jvmUtil, targets, succeeded);
        }finally {
            try {
                for (Map.Entry<Class<?>, KlassAndAccessFlags> entry : hiddenAddresses.entrySet()) {
                    resetToHidden(entry.getKey(), entry.getValue());
                }
            } finally {
                runtimeRetransformedClasses.addAll(succeeded);
            }
        }
    }
    @Override
    public synchronized void retransformMaybeHiddenClassesInstOnly(Class<?>... classes) {
        Set<Class<?>> pending = submitOrdinaryTargets(classes);
        if (pending.isEmpty()) {
            return;
        }
        Set<Class<?>> succeeded = new HashSet<>();
        Map<Class<?>,KlassAndAccessFlags> hiddenAddresses=new HashMap<>();
        try {
            IInstrumentations instrumentation = InstrumentationUtil.getInstance();
            boolean instrumentationReady = instrumentation != null
                    && instrumentation.isRetransformClassesSupported()
                    && installTransformersForHiddenRetransform(instrumentation);
            if (!instrumentationReady) {
                LogUtil.error("Instrumentation backend is unavailable for maybe-hidden LivingEntity classes.");
                return;
            }
            List<Class<?>> targets=collectMaybeHiddenRetransformTargets(
                    pending.toArray(new Class<?>[0]),
                    hiddenAddresses,
                    instrumentation,
                    null,
                    true,
                    false
            );
            if (!targets.isEmpty()) {
                retransformBisected(instrumentation, targets, succeeded);
            }
        } finally {
            try {
                for (Map.Entry<Class<?>, KlassAndAccessFlags> entry : hiddenAddresses.entrySet()) {
                    resetToHidden(entry.getKey(), entry.getValue());
                }
            } finally {
                runtimeRetransformedClasses.addAll(succeeded);
            }
        }
    }

    @Override
    public synchronized void retransformMaybeHiddenClassesJVMTIOnly(Class<?>... classes) {
        Set<Class<?>> pending = submitOrdinaryTargets(classes);
        if (pending.isEmpty()) {
            return;
        }
        Set<Class<?>> succeeded = new HashSet<>();
        Map<Class<?>,KlassAndAccessFlags> hiddenAddresses=new HashMap<>();
        try {
            IJVNTIPointer jvmUtil = ensureJVMTIUtil(null);
            if (!isEntityHookReady(jvmUtil)) {
                LogUtil.error("JVMTI backend is unavailable for maybe-hidden LivingEntity classes.");
                return;
            }
            List<Class<?>> targets=collectMaybeHiddenRetransformTargets(
                    pending.toArray(new Class<?>[0]),
                    hiddenAddresses,
                    null,
                    jvmUtil,
                    false,
                    true
            );
            if (!targets.isEmpty()) {
                retransformBisected(jvmUtil, targets, succeeded);
            }
        } finally {
            try {
                for (Map.Entry<Class<?>, KlassAndAccessFlags> entry : hiddenAddresses.entrySet()) {
                    resetToHidden(entry.getKey(), entry.getValue());
                }
            } finally {
                runtimeRetransformedClasses.addAll(succeeded);
            }
        }
    }

    // All callers hold the bootstrap monitor, including during the cache check and native submission.
    // Return the remaining inputs for the existing hidden-class compatibility paths.
    private Set<Class<?>> submitOrdinaryTargets(Class<?>[] classes) {
        if (classes == null || classes.length == 0) {
            return Collections.emptySet();
        }
        Set<Class<?>> ordinary = new LinkedHashSet<>();
        Set<Class<?>> hidden = new LinkedHashSet<>();
        for (Class<?> target : classes) {
            if (target == null || runtimeRetransformedClasses.contains(target)) {
                continue;
            }
            if (ICommonBootStrap.usesHiddenCompatibility(target)) {
                hidden.add(target);
            } else if (LivingEntity.class.isAssignableFrom(target)) {
                ordinary.add(target);
            }
        }
        if (ordinary.isEmpty()) {
            return hidden;
        }

        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (isEntityHookReady(jvmti)) {
                List<Class<?>> targets = new ArrayList<>(ordinary.size());
                for (Class<?> target : ordinary) {
                    try {
                        if (jvmti.isModifiableClass(target)) {
                            prepareRetransformDependencies(target);
                            targets.add(target);
                        }
                    } catch (Throwable failure) {
                        LogUtil.errorf("Cannot prepare %s for JVMTI retransform: %s", target.getName(), failure.getMessage());
                    }
                }
                retransformBisected(jvmti, targets, runtimeRetransformedClasses);
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot prepare JVMTI for LivingEntity retransformation: %s", failure.getMessage());
        }
        return hidden;
    }

    private List<Class<?>> collectMaybeHiddenRetransformTargets(Class<?>[] classes,
                                                               Map<Class<?>,KlassAndAccessFlags> hiddenAddresses,
                                                               IInstrumentations instrumentation,
                                                               IJVNTIPointer jvmtiUtil,
                                                               boolean useInstrumentation,
                                                               boolean useJvmti) {
        List<Class<?>> targets=new ArrayList<>();
        for (Class<?> clazz : classes) {
            if (clazz == null) {
                continue;
            }
            if (isHiddenLikeClass(clazz) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
                LogUtil.logf(
                        "Skip hidden-like LivingEntity class %s during post-definition retransform; it must be transformed when defined.",
                        clazz.getName()
                );
                continue;
            }
            boolean isHidden=clazz.isHidden();
            KlassAndAccessFlags flags=null;
            if (isHidden) {
                flags=modifyClassesAccessFlags(clazz);
                if (flags == null) {
                    continue;
                }
                hiddenAddresses.put(clazz, flags);
            }
            prepareRetransformDependencies(clazz);
            boolean shouldRetransform = false;
            if (useInstrumentation) {
                shouldRetransform = shouldRetransformHiddenCandidate(instrumentation, clazz);
            }
            if (!shouldRetransform && useJvmti) {
                shouldRetransform = shouldRetransformHiddenCandidate(jvmtiUtil, clazz);
            }
            if (shouldRetransform) {
                targets.add(clazz);
            } else if (isHidden) {
                resetToHidden(clazz, flags);
                hiddenAddresses.remove(clazz);
            }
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
        uns.putInt(klass + KLASS_ACCESS_FLAGS_OFFSET, accessFlags & ~JVM_ACC_IS_HIDDEN_CLASS & ~JVM_ACC_IS_BEING_REDEFINED);
        return new KlassAndAccessFlags(klass, accessFlags);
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
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (!isJvmtiReady(jvmti)) {
                return;
            }
            Class<?>[] loaded = jvmti.getAllLoadedClasses();
            if (loaded == null || loaded.length == 0) {
                return;
            }
            List<Class<?>> targets = new ArrayList<>();
            boolean prepared = true;
            for (Class<?> target : new LinkedHashSet<>(Arrays.asList(loaded))) {
                try {
                    if (shouldRetransform(jvmti, target)) {
                        prepareRetransformDependencies(target);
                        targets.add(target);
                    }
                } catch (Throwable failure) {
                    prepared = false;
                    LogUtil.errorf("Cannot prepare %s for JVMTI retransform: %s", target.getName(), failure.getMessage());
                }
            }
            int transformed = retransformBisected(jvmti, targets, null);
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

    private boolean installTransformersForHiddenRetransform(IInstrumentations instrumentation) {
        if (instrumentation == null) {
            return false;
        }
        if (hiddenRetransformInstalled) {
            return true;
        }
        ClassFileTransformer healthTransformer = SporeLivingEntityHealthTransformer.newInstance();
        ClassFileTransformer deathTimeTransformer = SporeLivingEntityDeathTimeTransformer.newInstance();
        ClassFileTransformer effectApplicationTransformer = SporeLivingEntityEffectApplicationTransformer.newInstance();
        instrumentation.addTransformer(healthTransformer);
        instrumentation.addTransformer(deathTimeTransformer);
        instrumentation.addTransformer(effectApplicationTransformer);
        hiddenRetransformInstalled = true;
        return true;
    }
    private int retransformBisected(IJVNTIPointer jvmtiUtil, List<Class<?>> targets,
                                   Collection<Class<?>> succeeded) {
        if (targets.isEmpty()) {
            return 0;
        }
        try {
            ClassLoader originalContextLoader = Thread.currentThread().getContextClassLoader();
            ClassLoader targetLoader = commonTargetClassLoader(targets);
            try {
                if (targetLoader != null && targetLoader != originalContextLoader) {
                    Thread.currentThread().setContextClassLoader(targetLoader);
                }
                Class<?>[] submitted = targets.toArray(new Class<?>[0]);
                jvmtiUtil.retransformClasses(submitted);
                if (succeeded != null) {
                    succeeded.addAll(Arrays.asList(submitted));
                }
                return submitted.length;
            } finally {
                if (targetLoader != null && targetLoader != originalContextLoader) {
                    try {
                        Thread.currentThread().setContextClassLoader(originalContextLoader);
                    } catch (Throwable restoreFailure) {
                        LogUtil.errorf("Failed to restore ContextClassLoader after JVMTI retransform: %s",
                                restoreFailure.getMessage());
                        LogUtil.printStackTrace(restoreFailure);
                    }
                }
            }
        } catch (Throwable t) {
            if (targets.size() == 1) {
                Class<?> target = targets.get(0);
                LogUtil.errorf("Skipped LivingEntity class %s during retransform: %s",
                        target.getName(),
                        t.getMessage());
                LogUtil.printStackTrace(t);
                SporeTransformerDebugDump.dumpFailedTransform("jvmti", target, t);
                return 0;
            }
            LogUtil.errorf("Failed to retransform batch of %d loaded LivingEntity classes, split and retry: %s",
                    targets.size(),
                    t.getMessage());
            LogUtil.printStackTrace(t);
            int middle = targets.size() / 2;
            return retransformBisected(jvmtiUtil, targets.subList(0, middle), succeeded)
                    + retransformBisected(jvmtiUtil, targets.subList(middle, targets.size()), succeeded);
        }
    }
    private int retransformBisected(IInstrumentations instrumentation, List<Class<?>> targets,Collection<Class<?>> visited) {
        if (targets.isEmpty()) {
            return 0;
        }
        try {
            ClassLoader originalContextLoader = Thread.currentThread().getContextClassLoader();
            ClassLoader targetLoader = commonTargetClassLoader(targets);
            try {
                if (targetLoader != null && targetLoader != originalContextLoader) {
                    Thread.currentThread().setContextClassLoader(targetLoader);
                }
                Class<?>[] submitted = targets.toArray(new Class<?>[0]);
                instrumentation.retransformClasses(submitted);
                visited.addAll(Arrays.asList(submitted));
                return submitted.length;
            } finally {
                if (targetLoader != null && targetLoader != originalContextLoader) {
                    try {
                        Thread.currentThread().setContextClassLoader(originalContextLoader);
                    } catch (Throwable restoreFailure) {
                        LogUtil.errorf("Failed to restore ContextClassLoader after Instrumentation retransform: %s",
                                restoreFailure.getMessage());
                        LogUtil.printStackTrace(restoreFailure);
                    }
                }
            }
        } catch (Throwable t) {
            if (targets.size() == 1) {
                Class<?> target = targets.get(0);
                LogUtil.errorf("Skipped LivingEntity class %s during retransform: %s",
                        target.getName(),
                        t.getMessage());
                LogUtil.printStackTrace(t);
                SporeTransformerDebugDump.dumpFailedTransform("instrumentation", target, t);
                return 0;
            }
            LogUtil.errorf("Failed to retransform batch of %d loaded LivingEntity classes, split and retry: %s",
                    targets.size(),
                    t.getMessage());
            LogUtil.printStackTrace(t);
            int middle = targets.size() / 2;
            return retransformBisected(instrumentation, targets.subList(0, middle), visited)
                    + retransformBisected(instrumentation, targets.subList(middle, targets.size()), visited);
        }
    }

    private ClassLoader commonTargetClassLoader(List<Class<?>> targets) {
        ClassLoader result = null;
        boolean initialized = false;
        for (Class<?> target : targets) {
            if (target == null) {
                continue;
            }
            ClassLoader loader = target.getClassLoader();
            if (!initialized) {
                result = loader;
                initialized = true;
                continue;
            }
            if (result != loader) {
                return null;
            }
        }
        return result;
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


    private boolean shouldRetransformHiddenCandidate(IInstrumentations instrumentation, Class<?> clazz) {
        if (clazz == null
                || instrumentation == null
                || clazz.isArray()
                || clazz.isPrimitive()
                || clazz.isInterface()) {
            return false;
        }
        if (isHiddenLikeClass(clazz) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
            return false;
        }
        if (!LivingEntity.class.isAssignableFrom(clazz)) {
            return false;
        }
        try {
            return instrumentation.isModifiableClass(clazz);
        } catch (Throwable t) {
            LogUtil.errorf("Hidden LivingEntity class %s is not safely modifiable: %s", clazz.getName(), t.getMessage());
            return false;
        }
    }
    private boolean shouldRetransformHiddenCandidate(IJVNTIPointer jvmtiUtil, Class<?> clazz) {
        if (clazz == null
                || jvmtiUtil == null
                || clazz.isArray()
                || clazz.isPrimitive()
                || clazz.isInterface()) {
            return false;
        }
        if (isHiddenLikeClass(clazz) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
            return false;
        }
        if (!LivingEntity.class.isAssignableFrom(clazz)) {
            return false;
        }
        try {
            return jvmtiUtil.isModifiableClass(clazz);
        } catch (Throwable t) {
            LogUtil.errorf("Hidden LivingEntity class %s is not safely modifiable: %s", clazz.getName(), t.getMessage());
            return false;
        }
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
