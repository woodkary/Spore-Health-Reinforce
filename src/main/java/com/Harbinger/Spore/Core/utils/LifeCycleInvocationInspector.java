package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.EntitySource;
import com.Harbinger.Spore.Core.agents.transformers.ICommonBootStrap;
import com.Harbinger.Spore.Core.agents.transformers.HiddenRetransformCoordinator;
import com.Harbinger.Spore.Core.agents.transformers.LifeCycleMethodCategory;
import com.Harbinger.Spore.Core.agents.transformers.LifeCycleMethodTarget;
import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeDiscoveredLifeCycleMethodRegistry;
import com.Harbinger.Spore.Core.agents.transformers.SporeDiscoveredLifeCycleMethodTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityHealthTransformerBootstrap;
import com.Harbinger.Spore.Core.agents.transformers.SporeTransformerDebugDump;
import com.Harbinger.Spore.Core.asmHooks.HiddenDefineHook;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import net.minecraft.world.entity.LivingEntity;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.Function;

public final class LifeCycleInvocationInspector
        implements ILifeCycleInvocationInspect, Function<Object, Set<LifeCycleMethod>> {
    private static final String HEALTH_WRAPPER_SUFFIX = "SporeHealthLifecycleWrapper";
    private static final String DEATH_WRAPPER_SUFFIX = "SporeDeathLifecycleWrapper";
    private static final LifeCycleMethod EXACT_ALIVE_METHOD = new LifeCycleMethod("m_6084_", "()Z");
    private static final LifeCycleMethod EXACT_DEAD_OR_DYING_METHOD = new LifeCycleMethod("m_21224_", "()Z");
    private static final boolean DISABLE_UNSAFE_HIDDEN_RETRANSFORM =
            Boolean.getBoolean("spore.transformer.disableUnsafeHiddenRetransform");
    private static final String[] RETRANSFORM_HOOK_DEPENDENCIES = {
            "com.Harbinger.Spore.Core.asmHooks.IEntityHealth",
            "com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager",
            "net.minecraft.world.entity.LivingEntity",
            "net.minecraft.world.entity.Entity"
    };

    public static final ILifeCycleInvocationInspect INSTANCE;

    private final Map<InvocationKey, InvocationEvidence> observedInvocations = new LinkedHashMap<>();
    private final Map<LifeCycleInspectionKey, Set<LifeCycleMethod>> inspectedLifeCycleMethods = new HashMap<>();
    private final Set<String> pendingOwners = new LinkedHashSet<>();
    private boolean jvmtiTransformerInstalled;
    private SelfTransformer jvmtiTransformer;
    private static final ThreadLocal<LiveBytecodeCaptureSlot> ACTIVE_LIVE_CAPTURE = new ThreadLocal<>();
    private static final SelfTransformer LIVE_CAPTURE_TRANSFORMER = new LiveBytecodeCaptureProbe();
    private static final String LAMBDA_METAFACTORY_OWNER = "java/lang/invoke/LambdaMetafactory";
    private static final int MAX_LAMBDA_INSPECTION_DEPTH = 2;

    public LifeCycleInvocationInspector() {
    }

    @Override
    public synchronized void inspectAndCacheLifeCycleInvocations(Class<?> livingEntityClass) {
        try {
            inspectAndCacheLifeCycleInvocationsInternal(livingEntityClass);
        } catch (Throwable t) {
            LogUtil.errorf("failed to cache lifecycle invocations for %s, %s",
                    livingEntityClass == null ? "null" : livingEntityClass.getName(),
                    t.getMessage());
            LogUtil.printStackTrace(t);
        }
    }

    private void inspectAndCacheLifeCycleInvocationsInternal(Class<?> livingEntityClass) {
        Class<?> rawClass = getRawOriginalClass(livingEntityClass);
        if (rawClass == null || !LivingEntity.class.isAssignableFrom(rawClass)) {
            return;
        }
        for (Class<?> current = rawClass;
             current != null && LivingEntity.class.isAssignableFrom(current);
             current = current.getSuperclass()) {
            inspectDeclaredLifeCycleMethods(rawClass, current);
        }
    }

    private void inspectDeclaredLifeCycleMethods(Class<?> rootEntityClass, Class<?> declaringLifeCycleClass) {
        ClassNode classNode = readClassNode(declaringLifeCycleClass);
        if (classNode == null) {
            return;
        }
        Set<LifeCycleMethod> inspected = inspectedLifeCycleMethods.computeIfAbsent(
                new LifeCycleInspectionKey(rootEntityClass, declaringLifeCycleClass),
                this
        );
        for (MethodNode method : classNode.methods) {
            if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                    || "<init>".equals(method.name)
                    || "<clinit>".equals(method.name)
                    || method.instructions == null
                    || method.instructions.size() == 0) {
                continue;
            }
            LifeCycleMethod lifeCycleMethod = new LifeCycleMethod(method.name, method.desc);
            LifeCycleKind kind = classify(lifeCycleMethod);
            if (kind != null && inspected.add(lifeCycleMethod)) {
                inspectInvocationsWithClassNode(rootEntityClass, classNode, classNode.name, method, lifeCycleMethod);
            }
        }
    }

    @Override
    public synchronized void inspectAndRetransformInvocations() {
        try {
            inspectAndRetransformInvocationsInternal();
        } catch (Throwable t) {
            LogUtil.errorf("failed to inspect shared lifecycle invocations, %s", t.getMessage());
            LogUtil.printStackTrace(t);
        }
    }

    private void inspectAndRetransformInvocationsInternal() {
        registerFrequentMethods();
        if (!pendingOwners.isEmpty() || !SporeDiscoveredLifeCycleMethodRegistry.owners().isEmpty()) {
            inspectAndRetransformRegisteredOwners();
        }
    }

    private void registerFrequentMethods() {
        for (DiscoveredMethod method : frequentMethods()) {
            if (isOwnSporeClass(method.owner())) {
                continue;
            }
            if (SporeDiscoveredLifeCycleMethodRegistry.register(
                    method.owner(),
                    method.name(),
                    method.desc(),
                    method.target())) {
                String normalizedOwner = SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(method.owner());
                pendingOwners.add(normalizedOwner);
                invalidateBootstrapCacheForOwner(normalizedOwner);
                LogUtil.logf("Discovered shared lifecycle method %s.%s%s using %s/%s",
                        method.owner(),
                        method.name(),
                        method.desc(),
                        method.target().entitySource(),
                        method.target().category());
            }
        }
    }

    private void invalidateBootstrapCacheForOwner(String normalizedOwner) {
        if (normalizedOwner == null || normalizedOwner.isEmpty()) {
            return;
        }
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null) {
                return;
            }
            Class<?>[] loaded = jvmti.getAllLoadedClasses();
            if (loaded == null || loaded.length == 0) {
                return;
            }
            List<Class<?>> matching = new ArrayList<>();
            for (Class<?> clazz : loaded) {
                if (clazz != null && LivingEntity.class.isAssignableFrom(clazz)
                        && normalizedOwner.equals(SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(clazz.getName()))) {
                    matching.add(clazz);
                }
            }
            if (!matching.isEmpty()) {
                SporeLivingEntityHealthTransformerBootstrap.INSTANCE
                        .invalidateRetransformedCache(matching.toArray(new Class<?>[0]));
            }
        } catch (Throwable ignored) {
        }
    }

    private Set<DiscoveredMethod> frequentMethods() {
        Set<DiscoveredMethod> result = new LinkedHashSet<>();
        for (Map.Entry<InvocationKey, InvocationEvidence> entry : observedInvocations.entrySet()) {
            InvocationEvidence evidence = entry.getValue();
            InvocationKey key = entry.getKey();
            Type returnType;
            try {
                returnType = Type.getReturnType(key.desc());
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            if (returnType.getSort() == Type.BOOLEAN) {
                addFrequentBooleanMethod(result, key, evidence);
            } else if (isHealthReturnType(returnType)) {
                addFrequentHealthMethod(result, key, evidence);
            }
        }
        return result;
    }

    private void addFrequentHealthMethod(Set<DiscoveredMethod> result,
                                         InvocationKey key,
                                         InvocationEvidence evidence) {
        if (key.entitySource() == EntitySource.INSTANCE_THIS) {
            if (evidence.healthInstanceLifeCycleKinds.size() >= 2) {
                result.add(new DiscoveredMethod(
                        key.owner(),
                        key.name(),
                        key.desc(),
                        LifeCycleMethodTarget.instanceThis(LifeCycleMethodCategory.HEALTH)
                ));
            }
            return;
        }
        Set<Integer> frequentArgumentIndexes = new TreeSet<>();
        LifeCycleMethodCategory directCategory = null;
        for (Map.Entry<Integer, EnumSet<LifeCycleMethodCategory>> argumentEvidence
                : evidence.directStaticCategoriesByArgument.entrySet()) {
            for (LifeCycleMethodCategory category : argumentEvidence.getValue()) {
                if (directCategory != null && directCategory != category) {
                    invalidateConflictingStaticCategories(key);
                    return;
                }
                directCategory = category;
                frequentArgumentIndexes.add(argumentEvidence.getKey());
            }
        }
        if (directCategory != null && directCategory != LifeCycleMethodCategory.HEALTH) {
            invalidateConflictingStaticCategories(key);
            return;
        }
        for (Map.Entry<Integer, EnumSet<LifeCycleKind>> argumentEvidence
                : evidence.healthLifeCycleKindsByArgument.entrySet()) {
            if (argumentEvidence.getValue().size() >= 2) {
                frequentArgumentIndexes.add(argumentEvidence.getKey());
            }
        }
        if (!frequentArgumentIndexes.isEmpty()) {
            result.add(new DiscoveredMethod(
                    key.owner(),
                    key.name(),
                    key.desc(),
                    LifeCycleMethodTarget.staticArguments(
                            LifeCycleMethodCategory.HEALTH,
                            toIntArray(frequentArgumentIndexes)
                    )
            ));
        }
    }

    private void addFrequentBooleanMethod(Set<DiscoveredMethod> result,
                                          InvocationKey key,
                                          InvocationEvidence evidence) {
        if (key.entitySource() == EntitySource.INSTANCE_THIS) {
            LifeCycleMethodCategory category = booleanCategory(evidence.instanceBooleanPolarities);
            if (category != null) {
                result.add(new DiscoveredMethod(
                        key.owner(),
                        key.name(),
                        key.desc(),
                        LifeCycleMethodTarget.instanceThis(category)
                ));
            }
            return;
        }

        LifeCycleMethodCategory commonCategory = null;
        Set<Integer> entityArgumentIndexes = new TreeSet<>();
        for (Map.Entry<Integer, EnumSet<LifeCycleMethodCategory>> argumentEvidence
                : evidence.directStaticCategoriesByArgument.entrySet()) {
            for (LifeCycleMethodCategory category : argumentEvidence.getValue()) {
                if (commonCategory != null && commonCategory != category) {
                    invalidateConflictingStaticCategories(key);
                    return;
                }
                commonCategory = category;
                entityArgumentIndexes.add(argumentEvidence.getKey());
            }
        }
        for (Map.Entry<Integer, EnumMap<BooleanLifeCycleMethod, BooleanPolarity>> argumentEvidence
                : evidence.booleanPolaritiesByArgument.entrySet()) {
            LifeCycleMethodCategory category = booleanCategory(argumentEvidence.getValue());
            if (category == null) {
                continue;
            }
            if (commonCategory != null && commonCategory != category) {
                invalidateConflictingStaticCategories(key);
                return;
            }
            commonCategory = category;
            entityArgumentIndexes.add(argumentEvidence.getKey());
        }
        if (commonCategory != null && !entityArgumentIndexes.isEmpty()) {
            result.add(new DiscoveredMethod(
                    key.owner(),
                    key.name(),
                    key.desc(),
                    LifeCycleMethodTarget.staticArguments(commonCategory, toIntArray(entityArgumentIndexes))
            ));
        }
    }

    private void invalidateConflictingStaticCategories(InvocationKey key) {
        LogUtil.logf("Skip lifecycle method %s.%s%s: entity arguments imply conflicting categories",
                key.owner(), key.name(), key.desc());
        if (SporeDiscoveredLifeCycleMethodRegistry.invalidate(
                key.owner(),
                key.name(),
                key.desc(),
                "entity arguments imply conflicting lifecycle categories"
        )) {
            pendingOwners.add(SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(key.owner()));
        }
    }

    private LifeCycleMethodCategory booleanCategory(
            EnumMap<BooleanLifeCycleMethod, BooleanPolarity> polarities) {
        BooleanPolarity alive = polarities.get(BooleanLifeCycleMethod.ALIVE);
        BooleanPolarity deadOrDying = polarities.get(BooleanLifeCycleMethod.DEAD_OR_DYING);
        if (alive == BooleanPolarity.DIRECT && deadOrDying == BooleanPolarity.NEGATED) {
            return LifeCycleMethodCategory.ALIVE;
        }
        if (alive == BooleanPolarity.NEGATED && deadOrDying == BooleanPolarity.DIRECT) {
            return LifeCycleMethodCategory.DEAD_OR_DYING;
        }
        return null;
    }

    private int[] toIntArray(Set<Integer> indexes) {
        int[] result = new int[indexes.size()];
        int targetIndex = 0;
        for (int index : indexes) {
            result[targetIndex++] = index;
        }
        return result;
    }

    private ClassNode readClassNode(Class<?> entityClass) {
        Class<?> rawSourceClass = getRawOriginalClass(entityClass);
        if (rawSourceClass == null) {
            return null;
        }
        ClassNode rawNode = readClassNodeBytes(rawSourceClass, false);
        if (rawNode != null) {
            return rawNode;
        }
        Class<?> resourceClass = ClassLoaderUtil.INSTANCE.tryAvoidHiddenClass(rawSourceClass);
        if (resourceClass == null || resourceClass == rawSourceClass) {
            LogUtil.errorf("failed to inspect lifecycle bytecode for %s", rawSourceClass.getName());
            return null;
        }
        ClassNode resourceNode = readClassNodeBytes(resourceClass, true);
        if (resourceNode == null) {
            LogUtil.errorf("failed to inspect lifecycle bytecode for %s", rawSourceClass.getName());
        }
        return resourceNode;
    }

    private ClassNode readClassNodeBytes(Class<?> sourceClass, boolean logFailure) {
        byte[] bytes = null;
        Throwable lastFailure = null;
        try {
            bytes = HiddenDefineHook.getObservedHiddenClassBytes(sourceClass);
        } catch (Throwable ignored) {
        }
        boolean triedLiveCapture = false;
        if ((bytes == null || bytes.length == 0) && sourceClass.isHidden()) {
            triedLiveCapture = true;
            bytes = captureLiveClassBytes(sourceClass);
        }
        if (bytes == null || bytes.length == 0) {
            try {
                // JAR-first (bypasses tampered FileSystemProvider) with resource-stream fallback.
                bytes = BytecodeUtil.loadClassBytes(sourceClass);
            } catch (Throwable firstFailure) {
                lastFailure = firstFailure;
                try {
                    bytes = BytecodeUtil.loadClassBytesResourceStreamFirst(sourceClass);
                } catch (Throwable secondFailure) {
                    lastFailure = secondFailure;
                }
            }
        }
        if ((bytes == null || bytes.length == 0) && !triedLiveCapture) {
            bytes = captureLiveClassBytes(sourceClass);
        }
        if (bytes == null || bytes.length == 0) {
            if (logFailure && lastFailure != null) {
                LogUtil.errorf("failed to inspect lifecycle bytecode for %s, %s",
                        sourceClass.getName(),
                        lastFailure.getMessage());
            }
            return null;
        }
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, ClassReader.EXPAND_FRAMES);
            return classNode;
        } catch (Throwable t) {
            if (logFailure) {
                LogUtil.errorf("failed to parse lifecycle bytecode for %s, %s",
                        sourceClass.getName(),
                        t.getMessage());
            }
            return null;
        }
    }

    private byte[] captureLiveClassBytes(Class<?> sourceClass) {
        if (sourceClass == null || sourceClass.isArray() || sourceClass.isPrimitive()) {
            return null;
        }
        if (ACTIVE_LIVE_CAPTURE.get() != null) {
            return null;
        }
        IJVNTIPointer jvmti;
        try {
            jvmti = JVMTIPointerUtil.newInstance();
        } catch (Throwable ignored) {
            return null;
        }
        if (jvmti == null || !jvmti.hasExactClassReferences() || !jvmti.isRetransformClassesSupported()) {
            return null;
        }
        try {
            jvmti.addTransformer(LiveBytecodeCaptureProbe.class, LIVE_CAPTURE_TRANSFORMER);
            if (!jvmti.isTransformerHookInstalled()) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
        String normalizedTarget = SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(sourceClass.getName());
        LiveBytecodeCaptureSlot slot = new LiveBytecodeCaptureSlot(sourceClass.getClassLoader(), normalizedTarget);
        ACTIVE_LIVE_CAPTURE.set(slot);
        try {
            HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, sourceClass);
            if (slot.captured != null && slot.captured.length > 0 && sourceClass.isHidden()) {
                HiddenDefineHook.recordObservedHiddenClassBytes(sourceClass, slot.captured);
            }
            return slot.captured;
        } catch (Throwable ignored) {
            return slot.captured;
        } finally {
            ACTIVE_LIVE_CAPTURE.remove();
        }
    }

    private LifeCycleKind classify(LifeCycleMethod method) {
        Type returnType;
        try {
            returnType = Type.getReturnType(method.desc());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        if (returnType.getSort() == Type.FLOAT || returnType.getSort() == Type.DOUBLE) {
            if (nameLooksLikeMaxHealth(method.name())) {
                return LifeCycleKind.MAX_HEALTH;
            }
            if (nameLooksLikeHealth(method.name())) {
                return LifeCycleKind.HEALTH;
            }
            return null;
        }
        if ((returnType.getSort() == Type.OBJECT || returnType.getSort() == Type.ARRAY)
                && !nameLooksLikeMaxHealth(method.name())
                && nameLooksLikeHealth(method.name())
                && isWrappableObjectHealthReturn(returnType)) {
            return LifeCycleKind.HEALTH;
        }
        if (returnType.getSort() == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(method.name())) {
                return LifeCycleKind.DEAD_OR_DYING;
            }
            if (nameLooksLikeIsAlive(method.name())) {
                return LifeCycleKind.ALIVE;
            }
        }
        return null;
    }

    private Class<?> getRawOriginalClass(Class<?> wrapperClass) {
        Class<?> current = wrapperClass;
        while (current != null && (current.getName().contains(HEALTH_WRAPPER_SUFFIX)
                || current.getName().contains(DEATH_WRAPPER_SUFFIX))) {
            Class<?> parent = current.getSuperclass();
            if (parent == null) {
                break;
            }
            current = parent;
        }
        return current;
    }

    private boolean nameLooksLikeHealth(String name) {
        if ("haveDiexv".equals(name)) {
            return true;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return (normalized.contains("heal") && !normalized.contains("max"))
                || "m_21223_".equals(name);
    }

    private boolean nameLooksLikeMaxHealth(String name) {
        if ("haveBigDiexv".equals(name)) {
            return true;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return (normalized.contains("max") && normalized.contains("heal"))
                || "m_21233_".equals(name);
    }

    private boolean nameLooksLikeIsDeadOrDying(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.contains("dead")
                || normalized.contains("die")&&!normalized.contains("hasdiexvdream")
                || normalized.contains("death")
                || normalized.contains("dying")
                || normalized.contains("away")
                || normalized.contains("died")
                || (normalized.contains("kill") && !normalized.contains("skill"))
                || normalized.contains("weak")
                || normalized.contains("oshimai") ||normalized.contains("jisatsu")
                || (normalized.contains("end")
                && !normalized.contains("render")
                && !normalized.contains("legend"))
                || "m_21224_".equals(name);
    }

    private boolean nameLooksLikeIsAlive(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.contains("alive")
                || normalized.contains("living")
                || "m_6084_".equals(name);
    }

    private LifeCycleMethodCategory directStaticCategory(LifeCycleKind lifeCycleKind,
                                                         String targetName,
                                                         Type returnType) {
        int returnSort = returnType.getSort();
        if ((returnSort == Type.FLOAT || returnSort == Type.DOUBLE)
                && (lifeCycleKind == LifeCycleKind.HEALTH || lifeCycleKind == LifeCycleKind.MAX_HEALTH)
                && (nameLooksLikeHealth(targetName) || nameLooksLikeMaxHealth(targetName))) {
            return LifeCycleMethodCategory.HEALTH;
        }
        if ((returnSort == Type.OBJECT || returnSort == Type.ARRAY)
                && (lifeCycleKind == LifeCycleKind.HEALTH || lifeCycleKind == LifeCycleKind.MAX_HEALTH)
                && !nameLooksLikeMaxHealth(targetName)
                && nameLooksLikeHealth(targetName)
                && isWrappableObjectHealthReturn(returnType)) {
            return LifeCycleMethodCategory.HEALTH;
        }
        if (returnSort != Type.BOOLEAN) {
            return null;
        }
        if (lifeCycleKind == LifeCycleKind.ALIVE && nameLooksLikeIsAlive(targetName)) {
            return LifeCycleMethodCategory.ALIVE;
        }
        if (lifeCycleKind == LifeCycleKind.DEAD_OR_DYING && nameLooksLikeIsDeadOrDying(targetName)) {
            return LifeCycleMethodCategory.DEAD_OR_DYING;
        }
        return null;
    }

    private void inspectInvocations(Class<?> rootEntityClass,
                                    String className,
                                    MethodNode method,
                                    LifeCycleMethod lifeCycleMethod) {
        inspectInvocationsWithClassNode(rootEntityClass, null, className, method, lifeCycleMethod);
    }

    private void inspectInvocationsWithClassNode(Class<?> rootEntityClass,
                                                 ClassNode declaringClassNode,
                                                 String className,
                                                 MethodNode method,
                                                 LifeCycleMethod lifeCycleMethod) {
        LifeCycleKind lifeCycleKind = classify(lifeCycleMethod);
        if (lifeCycleKind == null) {
            return;
        }
        BooleanLifeCycleMethod booleanLifeCycleMethod = exactBooleanLifeCycleMethod(lifeCycleMethod);
        inspectInvocationsInternal(
                rootEntityClass,
                declaringClassNode,
                className,
                method,
                lifeCycleKind,
                booleanLifeCycleMethod,
                null,
                Collections.newSetFromMap(new IdentityHashMap<>()),
                0
        );
    }

    private void inspectInvocationsInternal(Class<?> rootEntityClass,
                                            ClassNode declaringClassNode,
                                            String className,
                                            MethodNode method,
                                            LifeCycleKind lifeCycleKind,
                                            BooleanLifeCycleMethod booleanLifeCycleMethod,
                                            BitSet explicitThisParameterSlots,
                                            Set<MethodNode> visitedMethods,
                                            int depth) {
        if (method == null || method.instructions == null || !visitedMethods.add(method)) {
            return;
        }
        Frame<BasicValue>[] frames;
        try {
            ThisTrackingInterpreter interpreter = explicitThisParameterSlots == null
                    ? new ThisTrackingInterpreter()
                    : new ThisTrackingInterpreter(explicitThisParameterSlots);
            Analyzer<BasicValue> analyzer = new Analyzer<>(interpreter);
            frames = analyzer.analyze(className, method);
        } catch (AnalyzerException | RuntimeException e) {
            LogUtil.errorf("failed to analyze lifecycle method %s.%s%s, %s",
                    className,
                    method.name,
                    method.desc,
                    e.getMessage());
            return;
        }

        int instructionIndex = 0;
        for (AbstractInsnNode instruction = method.instructions.getFirst();
             instruction != null;
             instruction = instruction.getNext(), instructionIndex++) {
            Frame<BasicValue> frame = instructionIndex < frames.length ? frames[instructionIndex] : null;
            if (instruction instanceof InvokeDynamicInsnNode indy) {
                inspectInvokeDynamicInvocation(
                        rootEntityClass,
                        declaringClassNode,
                        className,
                        method,
                        indy,
                        frame,
                        lifeCycleKind,
                        booleanLifeCycleMethod,
                        visitedMethods,
                        depth
                );
                continue;
            }
            if (!(instruction instanceof MethodInsnNode call)) {
                continue;
            }
            boolean staticCall = call.getOpcode() == Opcodes.INVOKESTATIC;
            boolean instanceCall = call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    || call.getOpcode() == Opcodes.INVOKEINTERFACE;
            if (!staticCall && !instanceCall) {
                continue;
            }
            Type returnType;
            Type[] argumentTypes;
            try {
                returnType = Type.getReturnType(call.desc);
                argumentTypes = Type.getArgumentTypes(call.desc);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            boolean booleanReturn = returnType.getSort() == Type.BOOLEAN;
            LifeCycleMethodCategory directStaticCategory = staticCall
                    ? directStaticCategory(lifeCycleKind, call.name, returnType)
                    : null;
            if (!booleanReturn && directStaticCategory == null && !isStrictFrequencyHealthReturnType(returnType)) {
                continue;
            }
            if (booleanReturn
                    && booleanLifeCycleMethod == null
                    && directStaticCategory == null) {
                continue;
            }
            InvocationStackLayout stackLayout = invocationStackLayout(frame, argumentTypes, instanceCall);
            if (stackLayout == null) {
                continue;
            }

            BooleanPolarity polarity = booleanReturn && directStaticCategory == null
                    ? BooleanPolarityAnalyzer.analyze(method, call, frame)
                    : null;
            if (staticCall) {
                inspectStaticInvocation(
                        call,
                        argumentTypes,
                        frame,
                        stackLayout,
                        lifeCycleKind,
                        directStaticCategory,
                        booleanLifeCycleMethod,
                        polarity,
                        booleanReturn
                );
            } else {
                inspectInstanceInvocation(
                        rootEntityClass,
                        call,
                        frame,
                        stackLayout,
                        lifeCycleKind,
                        booleanLifeCycleMethod,
                        polarity,
                        booleanReturn
                );
            }
        }
    }

    private void inspectInvokeDynamicInvocation(Class<?> rootEntityClass,
                                                ClassNode declaringClassNode,
                                                String className,
                                                MethodNode enclosingMethod,
                                                InvokeDynamicInsnNode indy,
                                                Frame<BasicValue> frame,
                                                LifeCycleKind lifeCycleKind,
                                                BooleanLifeCycleMethod booleanLifeCycleMethod,
                                                Set<MethodNode> visitedMethods,
                                                int depth) {
        if (indy == null || indy.bsm == null || indy.bsmArgs == null || indy.bsmArgs.length == 0 || frame == null) {
            return;
        }
        Type[] callSiteArgs;
        Type callSiteReturn;
        try {
            callSiteArgs = Type.getArgumentTypes(indy.desc);
            callSiteReturn = Type.getReturnType(indy.desc);
        } catch (IllegalArgumentException ignored) {
            return;
        }
        InvocationStackLayout callSiteLayout = invocationStackLayout(frame, callSiteArgs, false);
        if (callSiteLayout == null) {
            return;
        }

        if (LAMBDA_METAFACTORY_OWNER.equals(indy.bsm.getOwner())) {
            if (indy.bsmArgs.length < 2 || !(indy.bsmArgs[1] instanceof Handle implHandle)) {
                return;
            }
            inspectLambdaMetafactoryHandle(
                    rootEntityClass,
                    declaringClassNode,
                    className,
                    implHandle,
                    callSiteArgs,
                    frame,
                    callSiteLayout,
                    lifeCycleKind,
                    visitedMethods,
                    depth
            );
            return;
        }

        // Custom invokedynamic call-site (e.g. obfuscated static/virtual dispatch):
        // inspect any Handle target inside bsmArgs matching the call-site stack arguments.
        boolean callSiteBoolean = callSiteReturn.getSort() == Type.BOOLEAN;
        BooleanPolarity cachedPolarity = null;
        boolean polarityComputed = false;
        for (Object arg : indy.bsmArgs) {
            if (!(arg instanceof Handle handle)) {
                continue;
            }
            int tag = handle.getTag();
            boolean isStaticHandle = tag == Opcodes.H_INVOKESTATIC;
            boolean isInstanceHandle = tag == Opcodes.H_INVOKEVIRTUAL
                    || tag == Opcodes.H_INVOKEINTERFACE
                    || tag == Opcodes.H_INVOKESPECIAL;
            if (!isStaticHandle && !isInstanceHandle) {
                continue;
            }
            Type handleReturn;
            Type[] handleArgs;
            try {
                handleReturn = Type.getReturnType(handle.getDesc());
                handleArgs = Type.getArgumentTypes(handle.getDesc());
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            boolean booleanReturn = handleReturn.getSort() == Type.BOOLEAN;
            LifeCycleMethodCategory directStaticCategory = isStaticHandle
                    ? directStaticCategory(lifeCycleKind, handle.getName(), handleReturn)
                    : null;
            if (!booleanReturn && directStaticCategory == null && !isStrictFrequencyHealthReturnType(handleReturn)) {
                continue;
            }
            if (booleanReturn && booleanLifeCycleMethod == null && directStaticCategory == null) {
                continue;
            }

            BooleanPolarity polarity = null;
            if (booleanReturn && directStaticCategory == null) {
                if (!callSiteBoolean) {
                    continue;
                }
                if (!polarityComputed) {
                    cachedPolarity = BooleanPolarityAnalyzer.analyze(enclosingMethod, indy, frame);
                    polarityComputed = true;
                }
                polarity = cachedPolarity;
            }

            if (isStaticHandle) {
                if (handleArgs.length != callSiteArgs.length) {
                    continue;
                }
                MethodInsnNode syntheticCall = new MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        handle.getOwner(),
                        handle.getName(),
                        handle.getDesc(),
                        handle.isInterface()
                );
                inspectStaticInvocation(
                        syntheticCall,
                        handleArgs,
                        frame,
                        callSiteLayout,
                        lifeCycleKind,
                        directStaticCategory,
                        booleanLifeCycleMethod,
                        polarity,
                        booleanReturn
                );
            } else {
                if (callSiteArgs.length != handleArgs.length + 1) {
                    continue;
                }
                int[] shiftedArgIndexes = Arrays.copyOfRange(
                        callSiteLayout.argumentStackIndexes(),
                        1,
                        callSiteLayout.argumentStackIndexes().length
                );
                InvocationStackLayout instanceLayout = new InvocationStackLayout(
                        callSiteLayout.argumentStackIndexes()[0],
                        shiftedArgIndexes
                );
                int opcode = tag == Opcodes.H_INVOKEINTERFACE ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL;
                MethodInsnNode syntheticCall = new MethodInsnNode(
                        opcode,
                        handle.getOwner(),
                        handle.getName(),
                        handle.getDesc(),
                        handle.isInterface()
                );
                inspectInstanceInvocation(
                        rootEntityClass,
                        syntheticCall,
                        frame,
                        instanceLayout,
                        lifeCycleKind,
                        booleanLifeCycleMethod,
                        polarity,
                        booleanReturn
                );
            }
        }
    }

    private void inspectLambdaMetafactoryHandle(Class<?> rootEntityClass,
                                                ClassNode declaringClassNode,
                                                String className,
                                                Handle implHandle,
                                                Type[] capturedArgs,
                                                Frame<BasicValue> frame,
                                                InvocationStackLayout callSiteLayout,
                                                LifeCycleKind lifeCycleKind,
                                                Set<MethodNode> visitedMethods,
                                                int depth) {
        int tag = implHandle.getTag();
        boolean isStaticHandle = tag == Opcodes.H_INVOKESTATIC;
        boolean isInstanceHandle = tag == Opcodes.H_INVOKEVIRTUAL
                || tag == Opcodes.H_INVOKEINTERFACE
                || tag == Opcodes.H_INVOKESPECIAL;
        if (!isStaticHandle && !isInstanceHandle) {
            return;
        }

        // If the lambda body is a synthetic method inside the same declaring class capturing `this`,
        // follow it (depth-bounded) to inspect calls inside the lambda body.
        if (declaringClassNode != null
                && depth < MAX_LAMBDA_INSPECTION_DEPTH
                && declaringClassNode.name.equals(implHandle.getOwner())) {
            MethodNode lambdaMethod = findDeclaredMethod(declaringClassNode, implHandle.getName(), implHandle.getDesc());
            if (lambdaMethod != null && (lambdaMethod.access & Opcodes.ACC_SYNTHETIC) != 0) {
                BitSet thisSlots = computeCapturedThisParameterSlots(lambdaMethod, isStaticHandle, capturedArgs, frame, callSiteLayout);
                if (!thisSlots.isEmpty()) {
                    inspectInvocationsInternal(
                            rootEntityClass,
                            declaringClassNode,
                            className,
                            lambdaMethod,
                            lifeCycleKind,
                            null,
                            thisSlots,
                            visitedMethods,
                            depth + 1
                    );
                }
                return;
            }
        }

        Type implReturn;
        Type[] implArgs;
        try {
            implReturn = Type.getReturnType(implHandle.getDesc());
            implArgs = Type.getArgumentTypes(implHandle.getDesc());
        } catch (IllegalArgumentException ignored) {
            return;
        }
        boolean booleanReturn = implReturn.getSort() == Type.BOOLEAN;
        if (isStaticHandle) {
            LifeCycleMethodCategory directStaticCategory = directStaticCategory(lifeCycleKind, implHandle.getName(), implReturn);
            if (booleanReturn && directStaticCategory == null) {
                return;
            }
            if (!booleanReturn && directStaticCategory == null && !isStrictFrequencyHealthReturnType(implReturn)) {
                return;
            }
            int limit = Math.min(capturedArgs.length, implArgs.length);
            if (limit <= 0) {
                return;
            }
            MethodInsnNode syntheticCall = new MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    implHandle.getOwner(),
                    implHandle.getName(),
                    implHandle.getDesc(),
                    implHandle.isInterface()
            );
            int[] boundStackIndexes = Arrays.copyOf(callSiteLayout.argumentStackIndexes(), limit);
            Type[] boundArgTypes = Arrays.copyOf(implArgs, limit);
            inspectStaticInvocation(
                    syntheticCall,
                    boundArgTypes,
                    frame,
                    new InvocationStackLayout(-1, boundStackIndexes),
                    lifeCycleKind,
                    directStaticCategory,
                    null,
                    null,
                    booleanReturn
            );
        } else if (!booleanReturn && isStrictFrequencyHealthReturnType(implReturn) && capturedArgs.length >= 1) {
            int[] boundArgIndexes = Arrays.copyOfRange(
                    callSiteLayout.argumentStackIndexes(),
                    1,
                    callSiteLayout.argumentStackIndexes().length
            );
            InvocationStackLayout instanceLayout = new InvocationStackLayout(
                    callSiteLayout.argumentStackIndexes()[0],
                    boundArgIndexes
            );
            int opcode = tag == Opcodes.H_INVOKEINTERFACE ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL;
            MethodInsnNode syntheticCall = new MethodInsnNode(
                    opcode,
                    implHandle.getOwner(),
                    implHandle.getName(),
                    implHandle.getDesc(),
                    implHandle.isInterface()
            );
            inspectInstanceInvocation(
                    rootEntityClass,
                    syntheticCall,
                    frame,
                    instanceLayout,
                    lifeCycleKind,
                    null,
                    null,
                    false
            );
        }
    }

    private MethodNode findDeclaredMethod(ClassNode classNode, String name, String desc) {
        if (classNode == null || classNode.methods == null) {
            return null;
        }
        for (MethodNode candidate : classNode.methods) {
            if (name.equals(candidate.name) && desc.equals(candidate.desc)) {
                return candidate;
            }
        }
        return null;
    }

    private BitSet computeCapturedThisParameterSlots(MethodNode lambdaMethod,
                                                     boolean isStaticHandle,
                                                     Type[] capturedArgs,
                                                     Frame<BasicValue> frame,
                                                     InvocationStackLayout callSiteLayout) {
        BitSet slots = new BitSet();
        int[] stackIndexes = callSiteLayout.argumentStackIndexes();
        if (!isStaticHandle) {
            if (capturedArgs.length > 0 && ThisTrackingInterpreter.isThis(frame.getStack(stackIndexes[0]))) {
                slots.set(0);
            }
            return slots;
        }
        Type[] lambdaParams = Type.getArgumentTypes(lambdaMethod.desc);
        int localSlot = 0;
        int limit = Math.min(capturedArgs.length, lambdaParams.length);
        for (int i = 0; i < limit; i++) {
            if (ThisTrackingInterpreter.isThis(frame.getStack(stackIndexes[i]))) {
                slots.set(localSlot);
            }
            localSlot += lambdaParams[i].getSize();
        }
        return slots;
    }

    private void inspectStaticInvocation(MethodInsnNode call,
                                         Type[] argumentTypes,
                                         Frame<BasicValue> frame,
                                         InvocationStackLayout stackLayout,
                                         LifeCycleKind lifeCycleKind,
                                         LifeCycleMethodCategory directStaticCategory,
                                         BooleanLifeCycleMethod booleanLifeCycleMethod,
                                         BooleanPolarity polarity,
                                         boolean booleanReturn) {
        if (argumentTypes.length == 0) {
            return;
        }
        InvocationKey key = new InvocationKey(
                SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(call.owner),
                call.name,
                call.desc,
                EntitySource.STATIC_ARGUMENTS
        );
        for (int argumentIndex = 0; argumentIndex < argumentTypes.length; argumentIndex++) {
            if (!isReferenceType(argumentTypes[argumentIndex])
                    || !ThisTrackingInterpreter.isThis(
                    frame.getStack(stackLayout.argumentStackIndexes()[argumentIndex]))) {
                continue;
            }
            InvocationEvidence evidence = observedInvocations.get(key);
            if (evidence == null) {
                evidence = new InvocationEvidence();
                observedInvocations.put(key, evidence);
            }
            if (directStaticCategory != null) {
                EnumSet<LifeCycleMethodCategory> categories =
                        evidence.directStaticCategoriesByArgument.get(argumentIndex);
                if (categories == null) {
                    categories = EnumSet.noneOf(LifeCycleMethodCategory.class);
                    evidence.directStaticCategoriesByArgument.put(argumentIndex, categories);
                }
                categories.add(directStaticCategory);
            }
            if (booleanReturn) {
                if (directStaticCategory != null || booleanLifeCycleMethod == null) {
                    continue;
                }
                EnumMap<BooleanLifeCycleMethod, BooleanPolarity> polarities =
                        evidence.booleanPolaritiesByArgument.get(argumentIndex);
                if (polarities == null) {
                    polarities = new EnumMap<>(BooleanLifeCycleMethod.class);
                    evidence.booleanPolaritiesByArgument.put(argumentIndex, polarities);
                }
                mergeBooleanPolarity(key, polarities, booleanLifeCycleMethod, polarity);
            } else {
                EnumSet<LifeCycleKind> kinds = evidence.healthLifeCycleKindsByArgument.get(argumentIndex);
                if (kinds == null) {
                    kinds = EnumSet.noneOf(LifeCycleKind.class);
                    evidence.healthLifeCycleKindsByArgument.put(argumentIndex, kinds);
                }
                kinds.add(lifeCycleKind);
            }
        }
    }

    private void inspectInstanceInvocation(Class<?> rootEntityClass,
                                           MethodInsnNode call,
                                           Frame<BasicValue> frame,
                                           InvocationStackLayout stackLayout,
                                           LifeCycleKind lifeCycleKind,
                                           BooleanLifeCycleMethod booleanLifeCycleMethod,
                                           BooleanPolarity polarity,
                                           boolean booleanReturn) {
        if (stackLayout.receiverStackIndex() < 0
                || !ThisTrackingInterpreter.isThis(frame.getStack(stackLayout.receiverStackIndex()))) {
            return;
        }
        if (booleanReturn) {
            if (nameLooksLikeIsAlive(call.name) || nameLooksLikeIsDeadOrDying(call.name)) {
                return;
            }
        } else if (nameLooksLikeHealth(call.name) || nameLooksLikeMaxHealth(call.name)) {
            return;
        }
        ResolvedInstanceMethod implementation = resolveInstanceImplementation(
                rootEntityClass,
                call.name,
                call.desc
        );
        if (implementation == null) {
            LogUtil.logf("Could not resolve concrete lifecycle invocation %s.%s%s from root %s",
                    call.owner,
                    call.name,
                    call.desc,
                    rootEntityClass == null ? "null" : rootEntityClass.getName());
            return;
        }
        InvocationKey key = new InvocationKey(
                implementation.owner(),
                call.name,
                call.desc,
                EntitySource.INSTANCE_THIS
        );
        InvocationEvidence evidence = observedInvocations.get(key);
        if (evidence == null) {
            evidence = new InvocationEvidence();
            observedInvocations.put(key, evidence);
        }
        if (booleanReturn) {
            if (booleanLifeCycleMethod == null) {
                return;
            }
            mergeBooleanPolarity(key, evidence.instanceBooleanPolarities, booleanLifeCycleMethod, polarity);
        } else {
            evidence.healthInstanceLifeCycleKinds.add(lifeCycleKind);
        }
    }

    private void mergeBooleanPolarity(InvocationKey key,
                                      EnumMap<BooleanLifeCycleMethod, BooleanPolarity> polarities,
                                      BooleanLifeCycleMethod lifeCycleMethod,
                                      BooleanPolarity polarity) {
        BooleanPolarity observed = polarity == null ? BooleanPolarity.UNKNOWN : polarity;
        BooleanPolarity existing = polarities.get(lifeCycleMethod);
        if (existing == null) {
            polarities.put(lifeCycleMethod, observed);
        } else if (existing != observed) {
            polarities.put(lifeCycleMethod, BooleanPolarity.UNKNOWN);
            if (SporeDiscoveredLifeCycleMethodRegistry.invalidate(
                    key.owner(),
                    key.name(),
                    key.desc(),
                    "mixed boolean polarity evidence"
            )) {
                pendingOwners.add(SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(key.owner()));
            }
        }
    }

    private BooleanLifeCycleMethod exactBooleanLifeCycleMethod(LifeCycleMethod method) {
        if (EXACT_ALIVE_METHOD.equals(method)) {
            return BooleanLifeCycleMethod.ALIVE;
        }
        if (EXACT_DEAD_OR_DYING_METHOD.equals(method)) {
            return BooleanLifeCycleMethod.DEAD_OR_DYING;
        }
        return null;
    }

    private InvocationStackLayout invocationStackLayout(Frame<BasicValue> frame,
                                                        Type[] argumentTypes,
                                                        boolean hasReceiver) {
        if (frame == null || frame.getStackSize() < argumentTypes.length + (hasReceiver ? 1 : 0)) {
            return null;
        }
        int[] argumentStackIndexes = new int[argumentTypes.length];
        int stackIndex = frame.getStackSize() - 1;
        for (int argumentIndex = argumentTypes.length - 1; argumentIndex >= 0; argumentIndex--) {
            BasicValue value = frame.getStack(stackIndex);
            if (value == null || value.getSize() != argumentTypes[argumentIndex].getSize()) {
                return null;
            }
            argumentStackIndexes[argumentIndex] = stackIndex--;
        }
        int receiverStackIndex = hasReceiver ? stackIndex : -1;
        if (hasReceiver && receiverStackIndex < 0) {
            return null;
        }
        return new InvocationStackLayout(receiverStackIndex, argumentStackIndexes);
    }

    private boolean isReferenceType(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }

    private boolean isHealthReturnType(Type returnType) {
        int sort = returnType.getSort();
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            return true;
        }
        return (sort == Type.OBJECT || sort == Type.ARRAY) && isWrappableObjectHealthReturn(returnType);
    }

    private boolean isStrictFrequencyHealthReturnType(Type returnType) {
        int sort = returnType.getSort();
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            return true;
        }
        return (sort == Type.OBJECT || sort == Type.ARRAY)
                && LifeCycleCallSiteHookResolver.isStrictlyWrappableReturnType(returnType, null, null);
    }

    private boolean isWrappableObjectHealthReturn(Type returnType) {
        return LifeCycleCallSiteHookResolver.isCalleeWrappableReturnType(returnType, null, null);
    }

    private ResolvedInstanceMethod resolveInstanceImplementation(Class<?> rootEntityClass,
                                                                 String name,
                                                                 String desc) {
        ResolvedInstanceMethod runtimeImplementation = resolveRuntimeInstanceImplementation(
                rootEntityClass,
                name,
                desc
        );
        return runtimeImplementation != null
                ? runtimeImplementation
                : resolveBytecodeInstanceImplementation(rootEntityClass, name, desc);
    }

    private ResolvedInstanceMethod resolveRuntimeInstanceImplementation(Class<?> rootEntityClass,
                                                                        String name,
                                                                        String desc) {
        for (Class<?> current = rootEntityClass; current != null; ) {
            Class<?> parent = null;
            try {
                parent = current.getSuperclass();
            } catch (Throwable ignored) {
            }

            Method[] methods = null;
            try {
                methods = ClassReflectionUtil.getDeclaredMethods(current);
            } catch (Throwable ignored) {
            }
            if (methods != null) {
                for (Method method : methods) {
                    if (method == null) {
                        continue;
                    }
                    try {
                        int modifiers = method.getModifiers();
                        if (!method.getName().equals(name)
                                || !Type.getMethodDescriptor(method).equals(desc)
                                || Modifier.isStatic(modifiers)
                                || Modifier.isAbstract(modifiers)
                                || Modifier.isNative(modifiers)
                                || method.isBridge()
                                || method.isSynthetic()) {
                            continue;
                        }
                        return new ResolvedInstanceMethod(
                                SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(
                                        method.getDeclaringClass().getName()
                                )
                        );
                    } catch (Throwable ignored) {
                    }
                }
            }
            current = parent;
        }
        return null;
    }

    private ResolvedInstanceMethod resolveBytecodeInstanceImplementation(Class<?> rootEntityClass,
                                                                         String name,
                                                                         String desc) {
        for (Class<?> current = rootEntityClass; current != null; current = current.getSuperclass()) {
            ClassNode classNode = readClassNode(current);
            if (classNode == null) {
                continue;
            }
            for (MethodNode candidate : classNode.methods) {
                if (!name.equals(candidate.name)
                        || !desc.equals(candidate.desc)
                        || (candidate.access & (Opcodes.ACC_STATIC
                        | Opcodes.ACC_ABSTRACT
                        | Opcodes.ACC_NATIVE)) != 0
                        || "<init>".equals(candidate.name)
                        || "<clinit>".equals(candidate.name)
                        || candidate.instructions == null
                        || candidate.instructions.size() == 0) {
                    continue;
                }
                return new ResolvedInstanceMethod(
                        SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(classNode.name)
                );
            }
        }
        return null;
    }

    private void inspectAndRetransformRegisteredOwners() {
        IJVNTIPointer jvmti;
        ClassLoader originalContextLoader;
        try {
            originalContextLoader = Thread.currentThread().getContextClassLoader();
            jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.hasExactClassReferences() || !installJvmtiTransformer(jvmti)
                    || !jvmti.isRetransformClassesSupported()
                    || !jvmti.isTransformerHookInstalled()) {
                return;
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot prepare JVMTI for discovered lifecycle methods: %s", failure.getMessage());
            return;
        }
        if (pendingOwners.isEmpty()) {
            return;
        }

        Class<?>[] loaded = safeLoadedClasses(jvmti);
        if (loaded == null) {
            return;
        }
        List<Class<?>> matching = matchingLoadedClasses(loaded);
        Set<Class<?>> transformed = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> target : matching) {
            if (ICommonBootStrap.usesHiddenCompatibility(target)) {
                prepareCompatibilityOwner(jvmti, target, targets);
            } else {
                prepareOrdinaryOwner(jvmti, target, targets);
            }
        }
        retransformBisected(jvmti, List.copyOf(targets), transformed, originalContextLoader);
        // Include preparation failures and every loader copy when completing an owner.
        clearCompletedOwners(matching, transformed);
    }

    // The caller has already checked the backend and deduplicated loaded Class identities.
    private void prepareCompatibilityOwner(IJVNTIPointer jvmti, Class<?> target,
                                            List<Class<?>> targets) {
        try {
            if (isHiddenLikeClass(target) && DISABLE_UNSAFE_HIDDEN_RETRANSFORM) {
                LogUtil.logf("Skip hidden-like discovered lifecycle class %s during post-definition retransform.",
                        target.getName());
                return;
            }
            prepareRetransformDependencies(target);
            // Modifiability is checked in the shared single-class compatibility window.
            targets.add(target);
        } catch (Throwable failure) {
            logRetransformError(failure, "Cannot prepare discovered lifecycle class %s for JVMTI retransform: %s",
                    target.getName(), failure.getMessage());
        }
    }

    private void prepareOrdinaryOwner(IJVNTIPointer jvmti, Class<?> target, List<Class<?>> targets) {
        try {
            if (jvmti.isModifiableClass(target)) {
                prepareRetransformDependencies(target);
                targets.add(target);
            }
        } catch (Throwable failure) {
            logRetransformError(failure, "Cannot prepare discovered lifecycle class %s for JVMTI retransform: %s",
                    target.getName(), failure.getMessage());
        }
    }

    private void logRetransformFailure(Class<?> target, Throwable failure) {
        logRetransformError(failure, "Skipped discovered lifecycle class %s during JVMTI retransform: %s",
                target.getName(), failure.getMessage());
        try {
            SporeTransformerDebugDump.dumpFailedTransform("jvmti-discovered-lifecycle", target, failure);
        } catch (Throwable ignored) {
            // Diagnostics must not prevent the remaining branches from running.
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

    private boolean installJvmtiTransformer(IJVNTIPointer jvmti) {
        if (jvmtiTransformerInstalled && jvmti.isTransformerHookInstalled()) {
            return true;
        }
        if (jvmtiTransformer == null) {
            jvmtiTransformer = SporeDiscoveredLifeCycleMethodTransformer.newSelfTransformer();
        }
        jvmti.addTransformer(SporeDiscoveredLifeCycleMethodTransformer.class, jvmtiTransformer);
        jvmtiTransformerInstalled = jvmti.isTransformerHookInstalled();
        return jvmtiTransformerInstalled;
    }

    private Class<?>[] safeLoadedClasses(IJVNTIPointer jvmti) {
        if (jvmti == null) {
            LogUtil.error("Cannot enumerate loaded classes for lifecycle rules because JVMTI is unavailable.");
            return null;
        }
        try {
            return jvmti.getAllLoadedClasses();
        } catch (RuntimeException | LinkageError failure) {
            LogUtil.errorf("Failed to enumerate loaded classes for lifecycle rules: %s", failure);
            return null;
        }
    }

    private List<Class<?>> matchingLoadedClasses(Class<?>[] loadedClasses) {
        List<Class<?>> result = new ArrayList<>();
        if (loadedClasses == null) {
            return result;
        }
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> loadedClass : loadedClasses) {
            if (loadedClass == null || loadedClass.isArray() || loadedClass.isPrimitive()) {
                continue;
            }
            String owner = SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(loadedClass.getName());
            if (pendingOwners.contains(owner)
                    && !isOwnSporeClass(loadedClass.getName())
                    && seen.add(loadedClass)) {
                result.add(loadedClass);
            }
        }
        return result;
    }

    private int retransformBisected(IJVNTIPointer jvmti, List<Class<?>> targets,
                                    Set<Class<?>> transformed, ClassLoader originalContextLoader) {
        if (targets.isEmpty()) {
            return 0;
        }
        boolean completed;
        try {
            completed = retransformWithContextLoader(jvmti, targets, originalContextLoader);
        } catch (Throwable failure) {
            if (targets.size() == 1) {
                logRetransformFailure(targets.get(0), failure);
                return 0;
            }
            try {
                LogUtil.errorf("JVMTI retransform failed for %d discovered lifecycle classes; splitting: %s",
                        targets.size(), failure.getMessage());
            } catch (Throwable ignored) {
            }
            int middle = targets.size() / 2;
            return retransformBisected(jvmti, targets.subList(0, middle), transformed, originalContextLoader)
                    + retransformBisected(jvmti, targets.subList(middle, targets.size()), transformed, originalContextLoader);
        }
        if (!completed) {
            return 0;
        }
        // Callback execution alone is not success; only a normally returned request is.
        transformed.addAll(targets);
        return targets.size();
    }

    private boolean retransformWithContextLoader(IJVNTIPointer jvmti, List<Class<?>> targets,
                                                  ClassLoader originalContextLoader) {
        HiddenRetransformCoordinator.Result result = HiddenRetransformCoordinator.INSTANCE
                .retransform(jvmti, targets.toArray(new Class<?>[0]));
        if (result.status() == HiddenRetransformCoordinator.Status.RESTORE_FAILED) {
            logRetransformError(result.failure(), "Cannot restore state after discovered lifecycle batch: %s",
                    result.failure());
            return false;
        }
        if (!result.successful()) {
            if (result.failure() instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            if (result.failure() instanceof Error error) throw error;
            throw new IllegalStateException("Coordinated lifecycle retransformation did not complete: "
                    + result.status(), result.failure());
        }
        return true;
    }

    private void clearCompletedOwners(List<Class<?>> matchingClasses, Set<Class<?>> transformed) {
        Map<String, Boolean> completedByOwner = new HashMap<>();
        for (Class<?> matchingClass : matchingClasses) {
            String owner = SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(matchingClass.getName());
            boolean completed = transformed.contains(matchingClass);
            Boolean previous = completedByOwner.get(owner);
            completedByOwner.put(owner, previous == null ? completed : previous && completed);
        }
        for (Map.Entry<String, Boolean> entry : completedByOwner.entrySet()) {
            if (Boolean.TRUE.equals(entry.getValue())) {
                pendingOwners.remove(entry.getKey());
            }
        }
    }

    private void prepareRetransformDependencies(Class<?> target) {
        ClassLoader loader = target == null ? null : target.getClassLoader();
        for (String dependency : RETRANSFORM_HOOK_DEPENDENCIES) {
            try {
                Class.forName(dependency, false, loader);
            } catch (Throwable ignored) {
                try {
                    Class.forName(dependency, false, LifeCycleInvocationInspector.class.getClassLoader());
                } catch (Throwable ignoredAgain) {
                }
            }
        }
    }

    private boolean isHiddenLikeClass(Class<?> clazz) {
        String name = clazz == null ? null : clazz.getName();
        return name != null && (name.contains("/0x") || name.contains("+0x"));
    }

    private boolean isOwnSporeClass(String name) {
        return name != null && SporeClassFilter.isOwnInternalName(name.replace('.', '/'));
    }

    @Override
    public Set<LifeCycleMethod> apply(Object ignored) {
        return new HashSet<>();
    }

    private enum LifeCycleKind {
        HEALTH,
        MAX_HEALTH,
        DEAD_OR_DYING,
        ALIVE
    }

    private enum BooleanLifeCycleMethod {
        ALIVE,
        DEAD_OR_DYING
    }

    private record InvocationKey(String owner,
                                 String name,
                                 String desc,
                                 EntitySource entitySource) {
    }

    private record DiscoveredMethod(String owner,
                                    String name,
                                    String desc,
                                    LifeCycleMethodTarget target) {
    }

    private static final class InvocationEvidence {
        private final Map<Integer, EnumSet<LifeCycleKind>> healthLifeCycleKindsByArgument = new HashMap<>();
        private final EnumSet<LifeCycleKind> healthInstanceLifeCycleKinds = EnumSet.noneOf(LifeCycleKind.class);
        private final Map<Integer, EnumSet<LifeCycleMethodCategory>> directStaticCategoriesByArgument =
                new HashMap<>();
        private final Map<Integer, EnumMap<BooleanLifeCycleMethod, BooleanPolarity>>
                booleanPolaritiesByArgument = new HashMap<>();
        private final EnumMap<BooleanLifeCycleMethod, BooleanPolarity> instanceBooleanPolarities =
                new EnumMap<>(BooleanLifeCycleMethod.class);
    }

    private record LifeCycleInspectionKey(Class<?> rootEntityClass, Class<?> declaringLifeCycleClass) {
    }

    private record InvocationStackLayout(int receiverStackIndex, int[] argumentStackIndexes) {
    }

    private record ResolvedInstanceMethod(String owner) {
    }

    private static final class ThisTrackingValue extends BasicValue {
        private final boolean thisValue;

        private ThisTrackingValue(Type type, boolean thisValue) {
            super(type);
            this.thisValue = thisValue;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ThisTrackingValue value
                    && thisValue == value.thisValue
                    && super.equals(other);
        }

        @Override
        public int hashCode() {
            return 31 * super.hashCode() + Boolean.hashCode(thisValue);
        }
    }

    private static final class ThisTrackingInterpreter extends BasicInterpreter {
        private final BitSet explicitThisParameterSlots;

        private ThisTrackingInterpreter() {
            this(null);
        }

        private ThisTrackingInterpreter(BitSet explicitThisParameterSlots) {
            super(Opcodes.ASM9);
            this.explicitThisParameterSlots = explicitThisParameterSlots;
        }

        @Override
        public BasicValue newParameterValue(boolean isInstanceMethod, int local, Type type) {
            if (explicitThisParameterSlots != null) {
                if (local >= 0 && explicitThisParameterSlots.get(local)) {
                    return new ThisTrackingValue(type, true);
                }
                return super.newParameterValue(isInstanceMethod, local, type);
            }
            if (isInstanceMethod && local == 0) {
                return new ThisTrackingValue(type, true);
            }
            return super.newParameterValue(isInstanceMethod, local, type);
        }

        @Override
        public BasicValue unaryOperation(AbstractInsnNode instruction, BasicValue value)
                throws AnalyzerException {
            BasicValue result = super.unaryOperation(instruction, value);
            if (instruction.getOpcode() == Opcodes.CHECKCAST && isThis(value) && result != null) {
                return new ThisTrackingValue(result.getType(), true);
            }
            return result;
        }

        @Override
        public BasicValue merge(BasicValue first, BasicValue second) {
            BasicValue merged = super.merge(first, second);
            if (isThis(first) && isThis(second) && merged != null) {
                return new ThisTrackingValue(merged.getType(), true);
            }
            return merged;
        }

        private static boolean isThis(BasicValue value) {
            return value instanceof ThisTrackingValue tracked && tracked.thisValue;
        }
    }

    private static final class LiveBytecodeCaptureSlot {
        private final ClassLoader targetLoader;
        private final String normalizedTargetOwner;
        private byte[] captured;

        private LiveBytecodeCaptureSlot(ClassLoader targetLoader, String normalizedTargetOwner) {
            this.targetLoader = targetLoader;
            this.normalizedTargetOwner = normalizedTargetOwner;
        }
    }

    private static final class LiveBytecodeCaptureProbe implements SelfTransformer {
        @Override
        public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
            LiveBytecodeCaptureSlot slot = ACTIVE_LIVE_CAPTURE.get();
            if (slot == null || classfileBuffer == null || classfileBuffer.length == 0) {
                return null;
            }
            if (slot.captured != null) {
                return null;
            }
            if (slot.targetLoader != loader) {
                return null;
            }
            if (className != null && slot.normalizedTargetOwner != null) {
                String normalized = SporeDiscoveredLifeCycleMethodRegistry.normalizeOwner(className);
                if (!slot.normalizedTargetOwner.equals(normalized)) {
                    return null;
                }
            }
            slot.captured = classfileBuffer.clone();
            return null;
        }
    }

    private record KlassAndAccessFlags(long klass, int accessFlags) {
    }

    static {
        Class<? extends ILifeCycleInvocationInspect>[] managerClass = new Class[1];
        INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
                managerClass,
                ILifeCycleInvocationInspect.class,
                LifeCycleInvocationInspector.class,
                new Class<?>[0]
        );
        if (managerClass[0] != null) {
            ClassReflectionUtil.removeCachedReflectionData(managerClass[0]);
        }
        ClassReflectionUtil.removeCachedReflectionData(LifeCycleInvocationInspector.class);
    }
}
