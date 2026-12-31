package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class SporeLivingEntityHealthTransformer implements SelfTransformer {
    private static final String ENTITY_INTERNAL = "net/minecraft/world/entity/Entity";
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/SporeEntityHeeaafastthManager";
    private static final String HOOK_INTERFACE = "com/Harbinger/Spore/Core/asmHooks/ISporeEntityHealth";
    private static final String SIMPLE_REMOVE_OWNER = "com/Harbinger/Spore/Core/utils/simpleRemoval/SimpleRemoveUtil";
    private static final String SIMPLE_REMOVE_INTERFACE = "com/Harbinger/Spore/Core/utils/simpleRemoval/ISimpleRemoval";
    private static final String CHECK_REMOVED_METHOD = "checkIsRemovedAndUpdate";
    private static final String CHECK_REMOVED_DESC = "(L" + ENTITY_INTERNAL + ";)Z";
    private static final int MAX_THIS_TRACE_STEPS = 128;
    private static final String OBJECT_HEALTH_DESC = LifeCycleCallSiteHookResolver.HEALTH_OBJECT_HOOK_DESC;
    private static final String INIT_METHOD = "initSporeEntity";
    private static final Class<?> TRANSFORM_CLASS =
            BytecodeUtil.resolveHiddenClassOrSelf(
                    SporeLivingEntityHealthTransformer.class
            );
    private static MethodHandle constructor;

    public static SelfTransformer newSelfTransformer() {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor, TRANSFORM_CLASS, SporeLivingEntityHealthTransformer.class
        );
        if (constructor != null) {
            try {
                return (SelfTransformer) constructor.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to init hidden SporeLivingEntityHealthTransformer, %s", t.getMessage());
                LogUtil.printStackTrace(t);
            }
        }
        return new SporeLivingEntityHealthTransformer();
    }

    public SporeLivingEntityHealthTransformer() {
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, ClassReader.EXPAND_FRAMES);
            if (classNode.name == null || classNode.superName == null) {
                return null;
            }
            String effectiveClassName = className == null ? classNode.name : className;
            SuperClassCache.cacheSuperName(classNode.name, classNode.superName);
            if (!isLivingEntityOrSubclass(classNode, loader)) {
                return null;
            }
            boolean modified = transformLivingEntity(classNode, loader);
            RetransformCallbackObserver.recordCallback(loader, effectiveClassName, modified);
            if (!effectiveClassName.equals(classNode.name)) {
                RetransformCallbackObserver.recordCallback(loader, classNode.name, modified);
            }
            if (modified) {
                return toBytes(loader, effectiveClassName, classfileBuffer, classNode);
            }
        } catch (Throwable t) {
            LogUtil.errorf("failed to transform %s, %s", className == null ? "<hidden-or-anonymous>" : className, t.getMessage());
            LogUtil.printStackTrace(t);
        }
        return null;
    }

    private boolean isLivingEntityOrSubclass(ClassNode classNode, ClassLoader loader) {
        return isSubClass(classNode, loader, LIVING_ENTITY_INTERNAL);
    }

    private boolean isSubClass(ClassNode classNode, ClassLoader loader, String targetInternalName) {
        String current = classNode.name;
        if (targetInternalName.equals(current)) {
            return true;
        }
        String superName = classNode.superName;
        Set<String> visited = new HashSet<>();
        while (superName != null && !"java/lang/Object".equals(superName) && visited.add(superName)) {
            if (targetInternalName.equals(superName)) {
                return true;
            }
            String cached = SuperClassCache.superNameCache.get(superName);
            if (cached != null) {
                superName = cached;
                continue;
            }
            ClassNode parent = tryLoadClassNodeFromLoader(loader, superName);
            if (parent == null) {
                return false;
            }
            if (parent.superName != null) {
                SuperClassCache.cacheSuperName(parent.name, parent.superName);
            }
            superName = parent.superName;
        }
        return false;
    }

    private ClassNode tryLoadClassNodeFromLoader(ClassLoader loader, String internalName) {
        String resource = internalName + ".class";
        InputStream input = null;
        try {
            if (loader != null) {
                input = loader.getResourceAsStream(resource);
            }
            if (input == null) {
                input = ClassLoader.getSystemResourceAsStream(resource);
            }
            if (input == null) {
                input = SporeLivingEntityHealthTransformer.class.getClassLoader().getResourceAsStream(resource);
            }
            if (input == null) {
                return null;
            }
            try (InputStream closeable = input) {
                ClassReader reader = new ClassReader(closeable);
                ClassNode node = new ClassNode();
                reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                return node;
            }
        } catch (IOException e) {
            return null;
        } catch (Throwable t) {
            LogUtil.errorf("failed to inspect parent class %s, %s", internalName, t.getMessage());
            return null;
        }
    }

    private boolean transformLivingEntity(ClassNode classNode, ClassLoader loader) {
        boolean modified = (classNode.name.startsWith("com/Harbinger/Spore/")||classNode.name.equals(LIVING_ENTITY_INTERNAL))
                &&patchConstructors(classNode);
        List<MethodNode> methods = classNode.methods;
        for (MethodNode method : methods) {
            if (!canPatch(method) || alreadyCallsHook(method)) {
                continue;
            }
            HookKind hookKind = resolveHookKind(classNode, method, loader);
            if (hookKind == HookKind.NONE) {
                continue;
            }
            boolean changed;
            if (hookKind == HookKind.HEALTH || hookKind == HookKind.MAX_HEALTH) {
                changed = patchFloatOrDoubleReturnMethod(classNode, method, hookKind, loader);
            } else if (hookKind == HookKind.HEALTH_OBJECT) {
                changed = patchObjectReturnMethod(method);
            } else {
                changed = patchBooleanReturnMethod(method, hookKind);
            }
            if (changed) {
                modified = true;
                LogUtil.logf("Transformed LivingEntity health method %s.%s%s",
                        classNode.name,
                        method.name,
                        method.desc);
            }
        }
        return modified;
    }

    private boolean patchConstructors(ClassNode classNode) {
        boolean modified = false;
        List<MethodNode> methods = classNode.methods;
        for (MethodNode method : methods) {
            if (!"<init>".equals(method.name) || method.instructions == null || constructorAlreadyCallsInit(method)) {
                continue;
            }
            boolean methodModified = false;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                AbstractInsnNode next = insn.getNext();
                if (insn.getOpcode() == Opcodes.RETURN) {
                    InsnList inject = new InsnList();
                    inject.add(new FieldInsnNode(
                            Opcodes.GETSTATIC,
                            HOOK_OWNER,
                            "INSTANCE",
                            "L" + HOOK_INTERFACE + ";"
                    ));
                    inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    inject.add(new MethodInsnNode(
                            Opcodes.INVOKEINTERFACE,
                            HOOK_INTERFACE,
                            INIT_METHOD,
                            "(L" + LIVING_ENTITY_INTERNAL + ";)V",
                            true
                    ));
                    method.instructions.insertBefore(insn, inject);
                    methodModified = true;
                }
                insn = next;
            }
            if (methodModified) {
                modified = true;
                LogUtil.logf("Transformed LivingEntity constructor %s.%s%s",
                        classNode.name,
                        method.name,
                        method.desc);
            }
        }
        return modified;
    }

    private boolean constructorAlreadyCallsInit(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode methodInsn
                    && HOOK_INTERFACE.equals(methodInsn.owner)
                    && INIT_METHOD.equals(methodInsn.name)) {
                return true;
            }
        }
        return false;
    }

    private boolean canPatch(MethodNode method) {
        if (method == null || method.instructions == null) {
            return false;
        }
        if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) {
            return false;
        }
        if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE
                | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
            return false;
        }
        return !method.name.contains("checkLivingFleshSize");
    }

    private boolean alreadyCallsHook(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode methodInsn && HOOK_INTERFACE.equals(methodInsn.owner)) {
                return true;
            }
            if (insn instanceof FieldInsnNode fieldInsn && HOOK_OWNER.equals(fieldInsn.owner)) {
                return true;
            }
        }
        return false;
    }

    private HookKind resolveHookKind(ClassNode classNode, MethodNode method, ClassLoader loader) {
        Type ret = Type.getReturnType(method.desc);
        int sort = ret.getSort();
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            if (nameLooksLikeMaxHealth(method.name)) {
                return HookKind.MAX_HEALTH;
            }
            if (nameLooksLikeHealth(method.name)) {
                return HookKind.HEALTH;
            }
        }
        if (sort == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(method.name)) {
                return HookKind.DEAD_OR_DYING;
            }
            if (nameLooksLikeIsAlive(method.name)) {
                return HookKind.ALIVE;
            }
        }
        if ((sort == Type.OBJECT || sort == Type.ARRAY)
                && !nameLooksLikeMaxHealth(method.name)
                && nameLooksLikeHealth(method.name)
                && LifeCycleCallSiteHookResolver.isCalleeWrappableReturnType(ret, classNode.name, loader)) {
            return HookKind.HEALTH_OBJECT;
        }
        return HookKind.NONE;
    }

    private boolean patchBooleanReturnMethod(MethodNode method, HookKind hookKind) {
        boolean modified = false;
        int tmpIndex = allocateTempLocal(method, Type.INT_TYPE);
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
            AbstractInsnNode next = insn.getNext();
            if (insn.getOpcode() == Opcodes.IRETURN) {
                InsnList inject = new InsnList();
                inject.add(new VarInsnNode(Opcodes.ISTORE, tmpIndex));
                inject.add(new FieldInsnNode(
                        Opcodes.GETSTATIC,
                        HOOK_OWNER,
                        "INSTANCE",
                        "L" + HOOK_INTERFACE + ";"
                ));
                inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                inject.add(new VarInsnNode(Opcodes.ILOAD, tmpIndex));
                inject.add(new MethodInsnNode(
                        Opcodes.INVOKEINTERFACE,
                        HOOK_INTERFACE,
                        hookKind == HookKind.DEAD_OR_DYING ? "isDeeadfOrDyaging" : "isAlliive",
                        "(L" + LIVING_ENTITY_INTERNAL + ";Z)Z",
                        true
                ));
                method.instructions.insertBefore(insn, inject);
                modified = true;
            }
            insn = next;
        }
        return modified;
    }

    private boolean patchFloatOrDoubleReturnMethod(ClassNode classNode,
                                                   MethodNode method,
                                                   HookKind hookKind,
                                                   ClassLoader loader) {
        Type ret = Type.getReturnType(method.desc);
        boolean isFloat = ret.getSort() == Type.FLOAT;
        if (hookKind == HookKind.HEALTH
                && hasUnconditionalSelfRecursion(classNode, method)
                && canDelegateToSuperHealth(classNode, method, loader)) {
            rewriteUnconditionalSelfRecursionToSuper(classNode, method, isFloat);
            LogUtil.logf("Downgraded unconditionally self-recursive LivingEntity health method %s.%s%s to super.%s%s",
                    classNode.name,
                    method.name,
                    method.desc,
                    method.name,
                    method.desc);
            return true;
        }
        int retLocal = allocateTempLocal(method, ret);
        int returnOpcode = isFloat ? Opcodes.FRETURN : Opcodes.DRETURN;
        int storeOpcode = isFloat ? Opcodes.FSTORE : Opcodes.DSTORE;
        int loadOpcode = isFloat ? Opcodes.FLOAD : Opcodes.DLOAD;
        String desc = isFloat
                ? "(L" + LIVING_ENTITY_INTERNAL + ";F)F"
                : "(L" + LIVING_ENTITY_INTERNAL + ";D)D";
        boolean modified = false;

        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
            AbstractInsnNode next = insn.getNext();
            if (insn.getOpcode() == returnOpcode) {
                InsnList inject = new InsnList();
                inject.add(new VarInsnNode(storeOpcode, retLocal));
                inject.add(new FieldInsnNode(
                        Opcodes.GETSTATIC,
                        HOOK_OWNER,
                        "INSTANCE",
                        "L" + HOOK_INTERFACE + ";"
                ));
                inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                inject.add(new VarInsnNode(loadOpcode, retLocal));
                inject.add(new MethodInsnNode(
                        Opcodes.INVOKEINTERFACE,
                        HOOK_INTERFACE,
                        hookKind == HookKind.MAX_HEALTH ? "getMaaxxHeaaltsh" : "getHeealth",
                        desc,
                        true
                ));
                method.instructions.insertBefore(insn, inject);
                modified = true;
            }
            insn = next;
        }
        if (modified && hookKind == HookKind.HEALTH && !alreadyCallsSimpleRemoveGuard(method)) {
            insertRemovedEntityHeadGuard(classNode, method, isFloat);
        }
        return modified;
    }

    private boolean alreadyCallsSimpleRemoveGuard(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode methodInsn
                    && SIMPLE_REMOVE_INTERFACE.equals(methodInsn.owner)
                    && CHECK_REMOVED_METHOD.equals(methodInsn.name)) {
                return true;
            }
            if (insn instanceof FieldInsnNode fieldInsn && SIMPLE_REMOVE_OWNER.equals(fieldInsn.owner)) {
                return true;
            }
        }
        return false;
    }

    private void insertRemovedEntityHeadGuard(ClassNode classNode, MethodNode method, boolean isFloat) {
        boolean hasLeadingFrame = hasFrameBeforeFirstRealInsn(method);
        LabelNode continueLabel = new LabelNode();
        InsnList guard = buildRemovedEntityHeadGuard(classNode, method, isFloat, continueLabel, !hasLeadingFrame);
        method.instructions.insert(guard);
    }

    private boolean hasFrameBeforeFirstRealInsn(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FrameNode) {
                return true;
            }
            if (insn instanceof LabelNode || insn instanceof LineNumberNode) {
                continue;
            }
            return false;
        }
        return false;
    }

    private InsnList buildRemovedEntityHeadGuard(ClassNode classNode,
                                                 MethodNode method,
                                                 boolean isFloat,
                                                 LabelNode continueLabel,
                                                 boolean emitContinueFrame) {
        InsnList guard = new InsnList();
        guard.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                SIMPLE_REMOVE_OWNER,
                "INSTANCE",
                "L" + SIMPLE_REMOVE_INTERFACE + ";"
        ));
        guard.add(new VarInsnNode(Opcodes.ALOAD, 0));
        guard.add(new MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                SIMPLE_REMOVE_INTERFACE,
                CHECK_REMOVED_METHOD,
                CHECK_REMOVED_DESC,
                true
        ));
        guard.add(new JumpInsnNode(Opcodes.IFEQ, continueLabel));
        guard.add(new InsnNode(isFloat ? Opcodes.FCONST_0 : Opcodes.DCONST_0));
        guard.add(new InsnNode(isFloat ? Opcodes.FRETURN : Opcodes.DRETURN));
        guard.add(continueLabel);
        if (emitContinueFrame && (classNode.version & 0xFFFF) >= Opcodes.V1_6) {
            List<Object> locals = createInitialFrameLocals(classNode.name, method);
            guard.add(new FrameNode(Opcodes.F_NEW, locals.size(), locals.toArray(), 0, null));
        }
        return guard;
    }

    private List<Object> createInitialFrameLocals(String classInternalName, MethodNode method) {
        List<Object> locals = new ArrayList<>();
        if ((method.access & Opcodes.ACC_STATIC) == 0) {
            locals.add(classInternalName);
        }
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            locals.add(toFrameType(arg));
        }
        return locals;
    }

    private Object toFrameType(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.INTEGER;
            case Type.FLOAT -> Opcodes.FLOAT;
            case Type.LONG -> Opcodes.LONG;
            case Type.DOUBLE -> Opcodes.DOUBLE;
            case Type.ARRAY -> type.getDescriptor();
            case Type.OBJECT -> type.getInternalName();
            default -> Opcodes.TOP;
        };
    }

    private void rewriteUnconditionalSelfRecursionToSuper(ClassNode classNode, MethodNode method, boolean isFloat) {
        method.instructions.clear();
        if (method.tryCatchBlocks != null) {
            method.tryCatchBlocks.clear();
        }
        if (method.localVariables != null) {
            method.localVariables.clear();
        }
        if (method.visibleLocalVariableAnnotations != null) {
            method.visibleLocalVariableAnnotations.clear();
        }
        if (method.invisibleLocalVariableAnnotations != null) {
            method.invisibleLocalVariableAnnotations.clear();
        }
        LabelNode continueLabel = new LabelNode();
        InsnList body = buildRemovedEntityHeadGuard(classNode, method, isFloat, continueLabel, true);
        body.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                HOOK_OWNER,
                "INSTANCE",
                "L" + HOOK_INTERFACE + ";"
        ));
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        int slot = 1;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            body.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
            slot += arg.getSize();
        }
        body.add(new MethodInsnNode(
                Opcodes.INVOKESPECIAL,
                classNode.superName,
                method.name,
                method.desc,
                false
        ));
        body.add(new MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                HOOK_INTERFACE,
                "getHeealth",
                isFloat ? "(L" + LIVING_ENTITY_INTERNAL + ";F)F" : "(L" + LIVING_ENTITY_INTERNAL + ";D)D",
                true
        ));
        body.add(new InsnNode(isFloat ? Opcodes.FRETURN : Opcodes.DRETURN));
        method.instructions.add(body);
        method.maxLocals = Math.max(method.maxLocals, minLocalsFromDesc(method));
    }

    private boolean canDelegateToSuperHealth(ClassNode classNode, MethodNode method, ClassLoader loader) {
        if (classNode == null || classNode.superName == null || LIVING_ENTITY_INTERNAL.equals(classNode.name)) {
            return false;
        }
        String cursor = classNode.superName;
        Set<String> visited = new HashSet<>();
        while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
            ClassNode parent = tryLoadClassNodeFromLoader(loader, cursor);
            if (parent == null) {
                return isStandardGetHealth(method);
            }
            if (parent.methods != null) {
                for (MethodNode parentMethod : parent.methods) {
                    if (parentMethod != null
                            && (parentMethod.access & Opcodes.ACC_STATIC) == 0
                            && method.name.equals(parentMethod.name)
                            && method.desc.equals(parentMethod.desc)) {
                        return isAccessibleSuperMethod(classNode.name, cursor, parentMethod.access);
                    }
                }
            }
            cursor = parent.superName;
        }
        return false;
    }

    private boolean isAccessibleSuperMethod(String subInternalName, String ownerInternalName, int access) {
        if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_PRIVATE)) != 0) {
            return false;
        }
        if ((access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) {
            return true;
        }
        return samePackage(subInternalName, ownerInternalName);
    }

    private boolean samePackage(String internalA, String internalB) {
        int slashA = internalA.lastIndexOf('/');
        int slashB = internalB.lastIndexOf('/');
        if (slashA != slashB) {
            return false;
        }
        return slashA < 0 || internalA.regionMatches(0, internalB, 0, slashA);
    }

    private boolean isStandardGetHealth(MethodNode method) {
        return "()F".equals(method.desc)
                && ("getHealth".equals(method.name) || "m_21223_".equals(method.name));
    }

    private boolean hasUnconditionalSelfRecursion(ClassNode classNode, MethodNode method) {
        if (method == null || method.instructions == null || method.instructions.size() == 0) {
            return false;
        }
        boolean hasCandidate = false;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCandidateSelfCall(classNode, method, insn)) {
                hasCandidate = true;
                break;
            }
        }
        if (!hasCandidate) {
            return false;
        }

        Frame<SourceValue>[] frames;
        try {
            Analyzer<SourceValue> analyzer = new Analyzer<>(new SourceInterpreter());
            frames = analyzer.analyze(classNode.name, method);
        } catch (Throwable ignored) {
            return false;
        }
        if (frames == null || frames.length == 0) {
            return false;
        }

        int count = method.instructions.size();
        AbstractInsnNode[] insnArray = new AbstractInsnNode[count];
        Map<AbstractInsnNode, Integer> indices = new IdentityHashMap<>(count * 2);
        int idx = 0;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            insnArray[idx] = insn;
            indices.put(insn, idx);
            idx++;
        }

        boolean[] selfCalls = new boolean[count];
        boolean anySelfCall = false;
        int argCount = Type.getArgumentTypes(method.desc).length;
        for (int i = 0; i < count; i++) {
            Frame<SourceValue> frame = frames[i];
            if (frame == null || !isCandidateSelfCall(classNode, method, insnArray[i])) {
                continue;
            }
            int receiverSlot = frame.getStackSize() - 1 - argCount;
            if (receiverSlot < 0) {
                continue;
            }
            SourceValue receiver = frame.getStack(receiverSlot);
            int[] budget = new int[]{MAX_THIS_TRACE_STEPS};
            if (isGuaranteedThis(receiver, frames, indices, new IdentityHashMap<>(), budget)) {
                selfCalls[i] = true;
                anySelfCall = true;
            }
        }
        if (!anySelfCall) {
            return false;
        }

        List<TryCatchBlockNode> tryCatches = method.tryCatchBlocks;
        int tryCatchCount = tryCatches == null ? 0 : tryCatches.size();
        int[] tcStart = new int[tryCatchCount];
        int[] tcEnd = new int[tryCatchCount];
        int[] tcHandler = new int[tryCatchCount];
        for (int t = 0; t < tryCatchCount; t++) {
            TryCatchBlockNode tcb = tryCatches.get(t);
            Integer s = tcb == null ? null : indices.get(tcb.start);
            Integer e = tcb == null ? null : indices.get(tcb.end);
            Integer h = tcb == null ? null : indices.get(tcb.handler);
            tcStart[t] = s == null ? -1 : s;
            tcEnd[t] = e == null ? -1 : e;
            tcHandler[t] = h == null ? -1 : h;
        }

        boolean[] visited = new boolean[count];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        visited[0] = true;
        queue.add(0);
        boolean hitSelfCall = false;

        while (!queue.isEmpty()) {
            int cur = queue.poll();
            if (selfCalls[cur]) {
                hitSelfCall = true;
                continue;
            }
            AbstractInsnNode insn = insnArray[cur];
            int opcode = insn.getOpcode();
            if (isNormalReturnOpcode(opcode)) {
                return false;
            }
            if (tryCatchCount > 0 && canInstructionThrow(insn)) {
                for (int t = 0; t < tryCatchCount; t++) {
                    if (tcStart[t] >= 0 && cur >= tcStart[t] && cur < tcEnd[t] && tcHandler[t] >= 0) {
                        enqueueUnvisited(tcHandler[t], visited, queue);
                    }
                }
            }
            if (insn instanceof JumpInsnNode jump) {
                Integer target = indices.get(jump.label);
                if (target != null) {
                    enqueueUnvisited(target, visited, queue);
                }
                if (opcode != Opcodes.GOTO && cur + 1 < count) {
                    enqueueUnvisited(cur + 1, visited, queue);
                }
            } else if (insn instanceof TableSwitchInsnNode ts) {
                enqueueLabel(ts.dflt, indices, visited, queue);
                if (ts.labels != null) {
                    for (LabelNode label : ts.labels) {
                        enqueueLabel(label, indices, visited, queue);
                    }
                }
            } else if (insn instanceof LookupSwitchInsnNode ls) {
                enqueueLabel(ls.dflt, indices, visited, queue);
                if (ls.labels != null) {
                    for (LabelNode label : ls.labels) {
                        enqueueLabel(label, indices, visited, queue);
                    }
                }
            } else if (opcode != Opcodes.ATHROW && opcode != Opcodes.RET && cur + 1 < count) {
                enqueueUnvisited(cur + 1, visited, queue);
            }
        }
        return hitSelfCall;
    }

    private void enqueueLabel(LabelNode label,
                              Map<AbstractInsnNode, Integer> indices,
                              boolean[] visited,
                              ArrayDeque<Integer> queue) {
        if (label == null) {
            return;
        }
        Integer target = indices.get(label);
        if (target != null) {
            enqueueUnvisited(target, visited, queue);
        }
    }

    private void enqueueUnvisited(int target, boolean[] visited, ArrayDeque<Integer> queue) {
        if (target >= 0 && target < visited.length && !visited[target]) {
            visited[target] = true;
            queue.add(target);
        }
    }

    private boolean isCandidateSelfCall(ClassNode classNode, MethodNode method, AbstractInsnNode insn) {
        if (!(insn instanceof MethodInsnNode call)) {
            return false;
        }
        if (!method.name.equals(call.name) || !method.desc.equals(call.desc)) {
            return false;
        }
        int op = call.getOpcode();
        if (op == Opcodes.INVOKEVIRTUAL || op == Opcodes.INVOKEINTERFACE) {
            return true;
        }
        return op == Opcodes.INVOKESPECIAL && classNode.name.equals(call.owner);
    }

    private boolean isGuaranteedThis(SourceValue value,
                                     Frame<SourceValue>[] frames,
                                     Map<AbstractInsnNode, Integer> indices,
                                     Map<AbstractInsnNode, Boolean> active,
                                     int[] budget) {
        if (value == null || value.insns == null || value.insns.isEmpty() || budget[0] <= 0) {
            return false;
        }
        for (AbstractInsnNode producer : value.insns) {
            if (--budget[0] < 0) {
                return false;
            }
            if (active.put(producer, Boolean.TRUE) != null) {
                return false;
            }
            try {
                if (!isProducerGuaranteedThis(producer, frames, indices, active, budget)) {
                    return false;
                }
            } finally {
                active.remove(producer);
            }
        }
        return true;
    }

    private boolean isProducerGuaranteedThis(AbstractInsnNode producer,
                                             Frame<SourceValue>[] frames,
                                             Map<AbstractInsnNode, Integer> indices,
                                             Map<AbstractInsnNode, Boolean> active,
                                             int[] budget) {
        Integer producerIdx = indices.get(producer);
        if (producerIdx == null) {
            return false;
        }
        Frame<SourceValue> frame = frames[producerIdx];
        if (frame == null) {
            return false;
        }
        int op = producer.getOpcode();
        if (producer instanceof VarInsnNode varInsn) {
            if (op == Opcodes.ALOAD) {
                SourceValue localVal = frame.getLocal(varInsn.var);
                if (localVal == null) {
                    return false;
                }
                if (localVal.insns == null || localVal.insns.isEmpty()) {
                    return varInsn.var == 0;
                }
                return isGuaranteedThis(localVal, frames, indices, active, budget);
            }
            if (op == Opcodes.ASTORE) {
                if (frame.getStackSize() < 1) {
                    return false;
                }
                return isGuaranteedThis(frame.getStack(frame.getStackSize() - 1), frames, indices, active, budget);
            }
            return false;
        }
        if (op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2 || op == Opcodes.CHECKCAST) {
            if (frame.getStackSize() < 1) {
                return false;
            }
            return isGuaranteedThis(frame.getStack(frame.getStackSize() - 1), frames, indices, active, budget);
        }
        return false;
    }

    private boolean isNormalReturnOpcode(int opcode) {
        return opcode == Opcodes.IRETURN
                || opcode == Opcodes.LRETURN
                || opcode == Opcodes.FRETURN
                || opcode == Opcodes.DRETURN
                || opcode == Opcodes.ARETURN
                || opcode == Opcodes.RETURN;
    }

    private boolean canInstructionThrow(AbstractInsnNode insn) {
        if (insn == null) {
            return false;
        }
        int op = insn.getOpcode();
        if (op < 0) {
            return false;
        }
        if (op <= Opcodes.SIPUSH) {
            return false;
        }
        if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
            return false;
        }
        if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) {
            return false;
        }
        if (op >= Opcodes.POP && op <= Opcodes.SWAP) {
            return false;
        }
        if (op >= Opcodes.IADD && op <= Opcodes.DREM) {
            return op == Opcodes.IDIV || op == Opcodes.LDIV || op == Opcodes.IREM || op == Opcodes.LREM;
        }
        if (op >= Opcodes.INEG && op <= Opcodes.RETURN) {
            return false;
        }
        if (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL) {
            return false;
        }
        return true;
    }

    private boolean patchObjectReturnMethod(MethodNode method) {
        Type ret = Type.getReturnType(method.desc);
        int retLocal = allocateTempLocal(method, ret);
        boolean needsCheckCast = !"java/lang/Object".equals(ret.getInternalName());
        boolean modified = false;

        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
            AbstractInsnNode next = insn.getNext();
            if (insn.getOpcode() == Opcodes.ARETURN) {
                InsnList inject = new InsnList();
                inject.add(new VarInsnNode(Opcodes.ASTORE, retLocal));
                inject.add(new FieldInsnNode(
                        Opcodes.GETSTATIC,
                        HOOK_OWNER,
                        "INSTANCE",
                        "L" + HOOK_INTERFACE + ";"
                ));
                inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                inject.add(new VarInsnNode(Opcodes.ALOAD, retLocal));
                inject.add(new LdcInsnNode(ret));
                inject.add(new MethodInsnNode(
                        Opcodes.INVOKEINTERFACE,
                        HOOK_INTERFACE,
                        "getHeealth",
                        OBJECT_HEALTH_DESC,
                        true
                ));
                if (needsCheckCast) {
                    inject.add(new TypeInsnNode(Opcodes.CHECKCAST, ret.getInternalName()));
                }
                method.instructions.insertBefore(insn, inject);
                modified = true;
            }
            insn = next;
        }
        return modified;
    }

    private int allocateTempLocal(MethodNode method, Type type) {
        int index = Math.max(method.maxLocals, minLocalsFromDesc(method));
        method.maxLocals = index + type.getSize();
        return index;
    }

    private int minLocalsFromDesc(MethodNode method) {
        int locals = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        Type[] args = Type.getArgumentTypes(method.desc);
        for (Type arg : args) {
            locals += arg.getSize();
        }
        return locals;
    }

    private boolean nameLooksLikeHealth(String name) {
        if ("haveDiexv".equals(name)) {
            return true;
        }
        String n = name.toLowerCase(Locale.ROOT);
        return (n.contains("heal") && !n.contains("max")) || "m_21223_".equals(name);
    }

    private boolean nameLooksLikeMaxHealth(String name) {
        if ("haveBigDiexv".equals(name)) {
            return true;
        }
        String n = name.toLowerCase(Locale.ROOT);
        return (n.contains("max") && n.contains("heal")) || "m_21233_".equals(name);
    }

    private boolean nameLooksLikeIsDeadOrDying(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("dead")
                || n.contains("die")&&!n.contains("hasdiexvdream")
                || n.contains("death")
                || n.contains("dying")
                || n.contains("away")
                || n.contains("died")
                || (n.contains("kill") && !n.contains("skill"))
                || n.contains("weak")
                || n.contains("oshimai") ||n.contains("jisatsu")
                || (n.contains("end") && !n.contains("render") && !n.contains("legend"))
                || "m_21224_".equals(name);
    }

    private boolean nameLooksLikeIsAlive(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("alive") || n.contains("living") || "m_6084_".equals(name);
    }

    private byte[] toBytes(ClassLoader loader, String className, byte[] inputBytes, ClassNode classNode) {
        ClassWriter writer = new SporeFrameClassWriter(loader, classNode, ClassWriter.COMPUTE_MAXS);
        classNode.accept(writer);
        byte[] transformed = writer.toByteArray();
        SporeTransformerDebugDump.rememberTransformed(
                getClass().getName(),
                className,
                classNode.name,
                inputBytes,
                transformed
        );
        return transformed;
    }

    private enum HookKind {
        NONE,
        HEALTH,
        HEALTH_OBJECT,
        MAX_HEALTH,
        DEAD_OR_DYING,
        ALIVE
    }
}
