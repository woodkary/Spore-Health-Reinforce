package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SporeEntityRendererTransformer implements SelfTransformer {
    private static final String ENTITY_RENDERER_INTERNAL = "net/minecraft/client/renderer/entity/EntityRenderer";
    private static final String SIMPLE_REMOVE_OWNER = "com/Harbinger/Spore/Core/utils/simpleRemoval/SimpleRemoveUtil";
    private static final String SIMPLE_REMOVE_INTERFACE = "com/Harbinger/Spore/Core/utils/simpleRemoval/ISimpleRemoval";
    private static final String CHECK_REMOVED_METHOD = "checkIsRemovedAndUpdate";
    private static final String CHECK_REMOVED_DESC = "(Ljava/lang/Object;)Z";
    private static final String LEGACY_CHECK_REMOVED_DESC = "(Lnet/minecraft/world/entity/Entity;)Z";
    private static final String RENDER_DESC_TAIL = "FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V";
    private static final String RENDER_NAME_TAG_DESC_TAIL = "Lnet/minecraft/network/chat/Component;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V";
    private static final String SHOULD_RENDER_DESC_TAIL = "Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z";
    private static final String THROWABLE_INTERNAL = "java/lang/Throwable";
    private static final String THREAD_INTERNAL = "java/lang/Thread";
    private static final String OBJECT_INTERNAL = "java/lang/Object";
    private static final String POSE_STACK_INTERNAL = "com/mojang/blaze3d/vertex/PoseStack";
    private static final String POSE_INTERNAL = "com/mojang/blaze3d/vertex/PoseStack$Pose";
    private static final String POSE_LAST_DESC = "()L" + POSE_INTERNAL + ";";
    private static final int MAX_LOCAL_SLOTS = 65535;
    private static final int MAX_POSE_UNWIND_STEPS = 4096;
    private static final Class<?> TRANSFORM_CLASS =
            BytecodeUtil.resolveHiddenClassOrSelf(
                    SporeEntityRendererTransformer.class
            );
    private static MethodHandle constructor;

    public static SelfTransformer newSelfTransformer() {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor, TRANSFORM_CLASS, SporeEntityRendererTransformer.class
        );
        if (constructor != null) {
            try {
                return (SelfTransformer) constructor.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to init hidden SporeEntityRendererTransformer, %s", t.getMessage());
                LogUtil.printStackTrace(t);
            }
        }
        return new SporeEntityRendererTransformer();
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 10
                || classfileBuffer[0] != (byte) 0xCA || classfileBuffer[1] != (byte) 0xFE
                || classfileBuffer[2] != (byte) 0xBA || classfileBuffer[3] != (byte) 0xBE) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, ClassReader.EXPAND_FRAMES);
            if (classNode.name == null || classNode.superName == null
                    || (classNode.access & Opcodes.ACC_INTERFACE) != 0) {
                return null;
            }
            String effectiveClassName = className == null ? classNode.name : className;
            SuperClassCache.cacheSuperName(classNode.name, classNode.superName);
            if (SporeClassFilter.isOwnInternalName(classNode.name)
                    || !isSubClass(classNode, loader, ENTITY_RENDERER_INTERNAL)) {
                return null;
            }
            boolean removedCheckModified = transformRendererMethods(classNode);
            Map<String, MethodNode> preTryCatchOriginals = new HashMap<>();
            int tryCatchModifiedCount = wrapRendererMethodsWithTryCatch(classNode, loader, preTryCatchOriginals);
            if (removedCheckModified || tryCatchModifiedCount > 0) {
                return toBytesWithSizeFallback(
                        loader,
                        effectiveClassName,
                        classfileBuffer,
                        classNode,
                        removedCheckModified,
                        tryCatchModifiedCount,
                        preTryCatchOriginals
                );
            }
        } catch (Throwable t) {
            LogUtil.errorf("failed to transform EntityRenderer method of %s, %s",
                    className == null ? "<hidden-or-anonymous>" : className,
                    t.getMessage());
            LogUtil.printStackTrace(t);
        }
        return null;
    }

    private boolean isSubClass(ClassNode classNode, ClassLoader loader, String targetInternalName) {
        if (targetInternalName.equals(classNode.name)) {
            return true;
        }
        String superName = classNode.superName;
        Set<String> visited = new HashSet<>();
        while (superName != null && !OBJECT_INTERNAL.equals(superName) && visited.add(superName)) {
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
                ClassLoader context = Thread.currentThread().getContextClassLoader();
                if (context != null && context != loader) {
                    input = context.getResourceAsStream(resource);
                }
            }
            if (input == null) {
                input = ClassLoader.getSystemResourceAsStream(resource);
            }
            if (input == null) {
                ClassLoader own = SporeEntityRendererTransformer.class.getClassLoader();
                if (own != null) {
                    input = own.getResourceAsStream(resource);
                }
            }
            if (input == null) {
                return null;
            }
            try (InputStream closeable = input) {
                ClassReader reader = new ClassReader(closeable);
                if (!internalName.equals(reader.getClassName())) {
                    return null;
                }
                ClassNode node = new ClassNode();
                reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                return node;
            }
        } catch (IOException e) {
            return null;
        } catch (Throwable t) {
            LogUtil.errorf("failed to inspect EntityRenderer parent class %s, %s", internalName, t.getMessage());
            return null;
        }
    }

    private ClassNode loadHierarchyNode(ClassLoader loader, String internalName, Map<String, ClassNode> hierarchy) {
        if (internalName == null) {
            return null;
        }
        if (hierarchy.containsKey(internalName)) {
            return hierarchy.get(internalName);
        }
        ClassNode loaded = tryLoadClassNodeFromLoader(loader, internalName);
        hierarchy.put(internalName, loaded);
        return loaded;
    }

    private boolean transformRendererMethods(ClassNode classNode) {
        boolean modified = false;
        for (MethodNode method : classNode.methods) {
            int shortCircuitOpcode = resolveShortCircuitOpcode(method);
            if (shortCircuitOpcode == -1 || !canPatch(method) || alreadyCallsHook(method)) {
                continue;
            }
            if (patchMethodStart(classNode.name, method, shortCircuitOpcode)) {
                modified = true;
                LogUtil.logf("Transformed EntityRenderer method %s.%s%s",
                        classNode.name,
                        method.name,
                        method.desc);
            }
        }
        return modified;
    }

    private int wrapRendererMethodsWithTryCatch(ClassNode classNode,
                                                ClassLoader loader,
                                                Map<String, MethodNode> preTryCatchOriginals) {
        Map<String, ClassNode> hierarchy = new HashMap<>();
        hierarchy.put(normalizeInternalName(classNode.name), classNode);
        String[] poseMethods = null;
        boolean poseMethodsChecked = false;
        int modifiedCount = 0;

        for (int i = 0; i < classNode.methods.size(); i++) {
            MethodNode original = classNode.methods.get(i);
            if (!isEligibleForTryCatch(original)) {
                continue;
            }
            Type returnType = Type.getReturnType(original.desc);
            boolean defaultReturn = isVoidOrPrimitive(returnType);
            MethodInsnNode superCall = null;
            if (!defaultReturn) {
                superCall = findSuperCall(classNode, original, loader, hierarchy);
                if (superCall == null) {
                    continue;
                }
            }
            int[] poseParamSlots = collectPoseStackParamSlots(original);
            String[] resolvedPoseMethods = null;
            if (poseParamSlots.length > 0) {
                if (!poseMethodsChecked) {
                    poseMethods = resolvePoseStackMethods(loader, hierarchy);
                    poseMethodsChecked = true;
                }
                resolvedPoseMethods = poseMethods;
            }
            if (alreadyWrappedWithTryCatch(original, defaultReturn, returnType, superCall,
                    poseParamSlots.length > 0 && resolvedPoseMethods != null ? poseParamSlots.length : 0,
                    resolvedPoseMethods)) {
                continue;
            }

            MethodNode candidate = cloneMethod(original);
            try {
                if (applyTryCatchWrapper(classNode, candidate, defaultReturn, returnType,
                        superCall, poseParamSlots, resolvedPoseMethods)) {
                    preTryCatchOriginals.put(original.name + original.desc, original);
                    classNode.methods.set(i, candidate);
                    modifiedCount++;
                }
            } catch (Throwable t) {
                LogUtil.errorf("Skipped try-catch wrapping for EntityRenderer method %s.%s%s, %s",
                        classNode.name, original.name, original.desc, t.getMessage());
            }
        }
        return modifiedCount;
    }

    private boolean isEligibleForTryCatch(MethodNode method) {
        if (method == null || method.instructions == null) {
            return false;
        }
        if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) {
            return false;
        }
        if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            return false;
        }
        if (findFirstRealInstruction(method) == null) {
            return false;
        }
        Type returnType = Type.getReturnType(method.desc);
        if (isVoidOrPrimitive(returnType)) {
            return true;
        }
        if ((method.access & Opcodes.ACC_STATIC) != 0) {
            return false;
        }
        return (method.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0;
    }

    private boolean isVoidOrPrimitive(Type type) {
        int sort = type.getSort();
        return sort == Type.VOID
                || sort == Type.BOOLEAN
                || sort == Type.BYTE
                || sort == Type.CHAR
                || sort == Type.SHORT
                || sort == Type.INT
                || sort == Type.LONG
                || sort == Type.FLOAT
                || sort == Type.DOUBLE;
    }

    private int[] collectPoseStackParamSlots(MethodNode method) {
        Type[] args = Type.getArgumentTypes(method.desc);
        int count = 0;
        for (Type arg : args) {
            if (arg.getSort() == Type.OBJECT && POSE_STACK_INTERNAL.equals(arg.getInternalName())) {
                count++;
            }
        }
        if (count == 0) {
            return new int[0];
        }
        int[] slots = new int[count];
        int out = 0;
        int localSlot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : args) {
            if (arg.getSort() == Type.OBJECT && POSE_STACK_INTERNAL.equals(arg.getInternalName())) {
                slots[out++] = localSlot;
            }
            localSlot += arg.getSize();
        }
        return slots;
    }

    private String[] resolvePoseStackMethods(ClassLoader loader, Map<String, ClassNode> hierarchy) {
        ClassNode poseStackNode = loadHierarchyNode(loader, POSE_STACK_INTERNAL, hierarchy);
        if (poseStackNode == null || poseStackNode.methods == null) {
            return null;
        }
        String lastName = null;
        String clearName = null;
        String popPoseName = null;
        for (MethodNode m : poseStackNode.methods) {
            if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) != 0) {
                continue;
            }
            if (lastName == null && POSE_LAST_DESC.equals(m.desc)
                    && ("last".equals(m.name) || "m_85850_".equals(m.name))) {
                lastName = m.name;
            } else if (clearName == null && "()Z".equals(m.desc)
                    && ("clear".equals(m.name) || "m_85851_".equals(m.name))) {
                clearName = m.name;
            } else if (popPoseName == null && "()V".equals(m.desc)
                    && ("popPose".equals(m.name) || "m_85849_".equals(m.name))) {
                popPoseName = m.name;
            }
        }
        if (lastName == null || clearName == null || popPoseName == null) {
            return null;
        }
        return new String[]{lastName, clearName, popPoseName};
    }

    private boolean applyTryCatchWrapper(ClassNode classNode,
                                         MethodNode method,
                                         boolean defaultReturn,
                                         Type returnType,
                                         MethodInsnNode superCall,
                                         int[] poseParamSlots,
                                         String[] poseMethods) {
        AbstractInsnNode firstRealInsn = findFirstRealInstruction(method);
        AbstractInsnNode lastRealInsn = findLastRealInstruction(method);
        if (firstRealInsn == null || lastRealInsn == null) {
            return false;
        }

        boolean hasPoseProtection = poseParamSlots.length > 0 && poseMethods != null;
        boolean needsParamBackup = !defaultReturn;
        boolean needsBackupSlots = needsParamBackup || hasPoseProtection;
        boolean emitFrames = shouldEmitFrames(classNode, method);

        if (emitFrames && !allFramesExpanded(method)) {
            return false;
        }

        // Remove any invalid trailing frames after the last real instruction so handler frame never collides.
        removeTrailingFramesAfter(method, lastRealInsn);

        Type[] argTypes = Type.getArgumentTypes(method.desc);
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;

        int backupBase = 0;
        int[] poseBackupSlots = new int[hasPoseProtection ? poseParamSlots.length : 0];
        int[] savedPoseSlots = new int[hasPoseProtection ? poseParamSlots.length : 0];
        int guardSlot = -1;
        List<Object> backupFrameTypes = null;

        if (needsBackupSlots) {
            backupBase = computeBackupBase(method);
            backupFrameTypes = new ArrayList<>();
            int nextSlot = backupBase;
            if (needsParamBackup) {
                backupFrameTypes.add(classNode.name);
                nextSlot++;
                for (Type arg : argTypes) {
                    backupFrameTypes.add(toFrameType(arg));
                    nextSlot += arg.getSize();
                }
                if (hasPoseProtection) {
                    for (int i = 0; i < poseParamSlots.length; i++) {
                        // Param slot p is backed up at backupBase + p (since non-static, slot 0 is this).
                        poseBackupSlots[i] = backupBase + poseParamSlots[i];
                        savedPoseSlots[i] = nextSlot++;
                        backupFrameTypes.add(POSE_INTERNAL);
                    }
                }
            } else {
                for (int i = 0; i < poseParamSlots.length; i++) {
                    poseBackupSlots[i] = nextSlot++;
                    backupFrameTypes.add(POSE_STACK_INTERNAL);
                    savedPoseSlots[i] = nextSlot++;
                    backupFrameTypes.add(POSE_INTERNAL);
                }
            }
            if (hasPoseProtection) {
                guardSlot = nextSlot;
                if (guardSlot >= MAX_LOCAL_SLOTS) {
                    return false;
                }
            } else if (nextSlot > MAX_LOCAL_SLOTS) {
                return false;
            }
        }

        boolean existingFrameBeforeFirstReal = hasFrameBefore(method, firstRealInsn);
        boolean needsOffsetZeroFrame = emitFrames && !existingFrameBeforeFirstReal
                && (hasPoseProtection || hasBranchTargetBefore(method, firstRealInsn));

        if (emitFrames && needsBackupSlots) {
            extendExistingFrames(method, backupBase, backupFrameTypes);
        }

        LabelNode tryStart = new LabelNode();
        LabelNode tryEnd = new LabelNode();
        LabelNode catchHandler = new LabelNode();

        if (needsBackupSlots) {
            InsnList entry = new InsnList();
            if (needsParamBackup) {
                entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
                entry.add(new VarInsnNode(Opcodes.ASTORE, backupBase));
                int srcSlot = 1;
                int dstSlot = backupBase + 1;
                for (Type arg : argTypes) {
                    entry.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), srcSlot));
                    entry.add(new VarInsnNode(arg.getOpcode(Opcodes.ISTORE), dstSlot));
                    srcSlot += arg.getSize();
                    dstSlot += arg.getSize();
                }
                for (int i = 0; i < savedPoseSlots.length; i++) {
                    entry.add(new InsnNode(Opcodes.ACONST_NULL));
                    entry.add(new VarInsnNode(Opcodes.ASTORE, savedPoseSlots[i]));
                }
            } else {
                for (int i = 0; i < poseParamSlots.length; i++) {
                    entry.add(new VarInsnNode(Opcodes.ALOAD, poseParamSlots[i]));
                    entry.add(new VarInsnNode(Opcodes.ASTORE, poseBackupSlots[i]));
                    entry.add(new InsnNode(Opcodes.ACONST_NULL));
                    entry.add(new VarInsnNode(Opcodes.ASTORE, savedPoseSlots[i]));
                }
            }
            entry.add(tryStart);

            List<Object> entryFullLocals = emitFrames
                    ? buildPaddedFrameLocals(
                    createInitialFrameLocals(classNode.name, method, isStatic),
                    backupBase,
                    backupFrameTypes)
                    : null;

            if (hasPoseProtection) {
                for (int i = 0; i < poseBackupSlots.length; i++) {
                    LabelNode skipCapture = new LabelNode();
                    entry.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                    entry.add(new JumpInsnNode(Opcodes.IFNULL, skipCapture));
                    entry.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                    entry.add(new MethodInsnNode(
                            Opcodes.INVOKEVIRTUAL,
                            POSE_STACK_INTERNAL,
                            poseMethods[0],
                            POSE_LAST_DESC,
                            false
                    ));
                    entry.add(new VarInsnNode(Opcodes.ASTORE, savedPoseSlots[i]));
                    entry.add(skipCapture);
                    boolean isLastCapture = (i == poseBackupSlots.length - 1);
                    if (emitFrames && (!isLastCapture || !existingFrameBeforeFirstReal)) {
                        entry.add(new FrameNode(
                                Opcodes.F_NEW,
                                entryFullLocals.size(),
                                entryFullLocals.toArray(),
                                0,
                                null
                        ));
                    }
                }
            } else if (needsOffsetZeroFrame) {
                entry.add(new FrameNode(
                        Opcodes.F_NEW,
                        entryFullLocals.size(),
                        entryFullLocals.toArray(),
                        0,
                        null
                ));
            }
            method.instructions.insert(entry);
        } else {
            method.instructions.insert(tryStart);
        }

        if (method.tryCatchBlocks == null) {
            method.tryCatchBlocks = new ArrayList<>();
        }

        InsnList tail = new InsnList();
        tail.add(tryEnd);
        tail.add(catchHandler);

        List<Object> catchBaseLocals = null;
        if (emitFrames) {
            if (needsBackupSlots) {
                catchBaseLocals = buildTopPaddedFrameLocals(backupBase, backupFrameTypes);
                tail.add(new FrameNode(
                        Opcodes.F_NEW,
                        catchBaseLocals.size(),
                        catchBaseLocals.toArray(),
                        1,
                        new Object[]{THROWABLE_INTERNAL}
                ));
            } else {
                tail.add(new FrameNode(
                        Opcodes.F_NEW,
                        0,
                        new Object[0],
                        1,
                        new Object[]{THROWABLE_INTERNAL}
                ));
            }
        }
        tail.add(new InsnNode(Opcodes.POP));
        tail.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                THREAD_INTERNAL,
                "interrupted",
                "()Z",
                false
        ));
        tail.add(new InsnNode(Opcodes.POP));

        if (hasPoseProtection) {
            List<Object> loopLocals = null;
            if (emitFrames) {
                loopLocals = new ArrayList<>(catchBaseLocals.size() + 1);
                loopLocals.addAll(catchBaseLocals);
                loopLocals.add(Opcodes.INTEGER);
            }
            for (int i = 0; i < poseBackupSlots.length; i++) {
                LabelNode restoreTryStart = new LabelNode();
                LabelNode restoreLoop = new LabelNode();
                LabelNode restoreTryEnd = new LabelNode();
                LabelNode restoreCatch = new LabelNode();
                LabelNode afterRestore = new LabelNode();

                tail.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                tail.add(new JumpInsnNode(Opcodes.IFNULL, afterRestore));
                tail.add(new VarInsnNode(Opcodes.ALOAD, savedPoseSlots[i]));
                tail.add(new JumpInsnNode(Opcodes.IFNULL, afterRestore));
                tail.add(new IntInsnNode(Opcodes.SIPUSH, MAX_POSE_UNWIND_STEPS));
                tail.add(new VarInsnNode(Opcodes.ISTORE, guardSlot));

                tail.add(restoreTryStart);
                tail.add(restoreLoop);
                if (emitFrames) {
                    tail.add(new FrameNode(
                            Opcodes.F_NEW,
                            loopLocals.size(),
                            loopLocals.toArray(),
                            0,
                            null
                    ));
                }
                tail.add(new VarInsnNode(Opcodes.ILOAD, guardSlot));
                tail.add(new JumpInsnNode(Opcodes.IFLE, afterRestore));
                tail.add(new IincInsnNode(guardSlot, -1));
                tail.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                tail.add(new MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL,
                        POSE_STACK_INTERNAL,
                        poseMethods[1],
                        "()Z",
                        false
                ));
                tail.add(new JumpInsnNode(Opcodes.IFNE, afterRestore));
                tail.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                tail.add(new MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL,
                        POSE_STACK_INTERNAL,
                        poseMethods[0],
                        POSE_LAST_DESC,
                        false
                ));
                tail.add(new VarInsnNode(Opcodes.ALOAD, savedPoseSlots[i]));
                tail.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, afterRestore));
                tail.add(new VarInsnNode(Opcodes.ALOAD, poseBackupSlots[i]));
                tail.add(new MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL,
                        POSE_STACK_INTERNAL,
                        poseMethods[2],
                        "()V",
                        false
                ));
                tail.add(new JumpInsnNode(Opcodes.GOTO, restoreLoop));
                tail.add(restoreTryEnd);
                tail.add(restoreCatch);
                if (emitFrames) {
                    tail.add(new FrameNode(
                            Opcodes.F_NEW,
                            catchBaseLocals.size(),
                            catchBaseLocals.toArray(),
                            1,
                            new Object[]{THROWABLE_INTERNAL}
                    ));
                }
                tail.add(new InsnNode(Opcodes.POP));
                tail.add(afterRestore);
                if (emitFrames) {
                    tail.add(new FrameNode(
                            Opcodes.F_NEW,
                            catchBaseLocals.size(),
                            catchBaseLocals.toArray(),
                            0,
                            null
                    ));
                }
                // Added before outerTry so outerTry stays the last tryCatchBlock for idempotency.
                method.tryCatchBlocks.add(new TryCatchBlockNode(
                        restoreTryStart, restoreTryEnd, restoreCatch, THROWABLE_INTERNAL
                ));
            }
        }

        if (defaultReturn) {
            appendDefaultReturn(tail, returnType);
        } else {
            tail.add(new VarInsnNode(Opcodes.ALOAD, backupBase));
            int slot = backupBase + 1;
            for (Type arg : argTypes) {
                tail.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
                slot += arg.getSize();
            }
            tail.add(new MethodInsnNode(
                    Opcodes.INVOKESPECIAL,
                    superCall.owner,
                    superCall.name,
                    superCall.desc,
                    superCall.itf
            ));
            tail.add(new InsnNode(Opcodes.ARETURN));
        }

        method.instructions.add(tail);
        method.tryCatchBlocks.add(new TryCatchBlockNode(tryStart, tryEnd, catchHandler, THROWABLE_INTERNAL));
        return true;
    }

    private void appendDefaultReturn(InsnList list, Type returnType) {
        switch (returnType.getSort()) {
            case Type.VOID -> list.add(new InsnNode(Opcodes.RETURN));
            case Type.LONG -> {
                list.add(new InsnNode(Opcodes.LCONST_0));
                list.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.FLOAT -> {
                list.add(new InsnNode(Opcodes.FCONST_0));
                list.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.DOUBLE -> {
                list.add(new InsnNode(Opcodes.DCONST_0));
                list.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                list.add(new InsnNode(Opcodes.ICONST_0));
                list.add(new InsnNode(Opcodes.IRETURN));
            }
        }
    }

    private boolean alreadyWrappedWithTryCatch(MethodNode method,
                                               boolean defaultReturn,
                                               Type returnType,
                                               MethodInsnNode expectedSuperCall,
                                               int expectedPoseBlocks,
                                               String[] poseMethods) {
        if (method.tryCatchBlocks == null || method.tryCatchBlocks.isEmpty()) {
            return false;
        }
        TryCatchBlockNode last = method.tryCatchBlocks.get(method.tryCatchBlocks.size() - 1);
        if (!THROWABLE_INTERNAL.equals(last.type)
                || last.start == null || last.end == null || last.handler == null) {
            return false;
        }
        boolean allowBackupPrologue = !defaultReturn || expectedPoseBlocks > 0;
        if (!isValidEntryBeforeTryStart(method, last.start, allowBackupPrologue)) {
            return false;
        }
        // Must have no real instructions between tryEnd and catchHandler.
        if (nextRealInsnBetween(last.end, last.handler) != null) {
            return false;
        }

        AbstractInsnNode cursor = nextRealInsn(last.handler);
        if (cursor == null || cursor.getOpcode() != Opcodes.POP) {
            return false;
        }
        cursor = nextRealInsn(cursor.getNext());
        if (!(cursor instanceof MethodInsnNode clearInterrupt)
                || clearInterrupt.getOpcode() != Opcodes.INVOKESTATIC
                || !THREAD_INTERNAL.equals(clearInterrupt.owner)
                || !"interrupted".equals(clearInterrupt.name)
                || !"()Z".equals(clearInterrupt.desc)) {
            return false;
        }
        cursor = nextRealInsn(clearInterrupt.getNext());
        if (cursor == null || cursor.getOpcode() != Opcodes.POP) {
            return false;
        }
        cursor = nextRealInsn(cursor.getNext());

        if (expectedPoseBlocks > 0) {
            int matchedPoseBlocks = 0;
            while (cursor instanceof VarInsnNode loadPose && loadPose.getOpcode() == Opcodes.ALOAD) {
                AbstractInsnNode next = nextRealInsn(loadPose.getNext());
                if (!(next instanceof JumpInsnNode ifNullPose) || ifNullPose.getOpcode() != Opcodes.IFNULL) {
                    break;
                }
                AbstractInsnNode afterBlock = nextRealInsn(ifNullPose.label);
                if (!matchesPoseRestoreBlock(loadPose, ifNullPose.label, poseMethods)) {
                    break;
                }
                matchedPoseBlocks++;
                cursor = afterBlock;
            }
            if (matchedPoseBlocks != expectedPoseBlocks) {
                return false;
            }
        }

        if (defaultReturn) {
            return matchesDefaultReturnTail(cursor, returnType);
        }
        return matchesSuperReturnTail(cursor, method, expectedSuperCall);
    }

    private boolean isValidEntryBeforeTryStart(MethodNode method, LabelNode tryStart, boolean allowBackupPrologue) {
        if (!allowBackupPrologue) {
            return nextRealInsnBetween(method.instructions.getFirst(), tryStart) == null;
        }
        int paramSlots = computeParamSlots(method);
        AbstractInsnNode insn = method.instructions.getFirst();
        while (insn != null && insn != tryStart) {
            int opcode = insn.getOpcode();
            if (opcode < 0) {
                insn = insn.getNext();
                continue;
            }
            if (opcode == Opcodes.ACONST_NULL) {
                AbstractInsnNode store = nextRealInsnBetween(insn.getNext(), tryStart);
                if (!(store instanceof VarInsnNode storeVar)
                        || storeVar.getOpcode() != Opcodes.ASTORE
                        || storeVar.var < paramSlots) {
                    return false;
                }
                insn = store.getNext();
                continue;
            }
            if (insn instanceof VarInsnNode loadVar && isLoadOpcode(opcode) && loadVar.var < paramSlots) {
                AbstractInsnNode store = nextRealInsnBetween(insn.getNext(), tryStart);
                if (!(store instanceof VarInsnNode storeVar)
                        || !isMatchingStoreOpcode(opcode, storeVar.getOpcode())
                        || storeVar.var < paramSlots) {
                    return false;
                }
                insn = store.getNext();
                continue;
            }
            return false;
        }
        return insn == tryStart;
    }

    private boolean isLoadOpcode(int opcode) {
        return opcode == Opcodes.ILOAD || opcode == Opcodes.LLOAD
                || opcode == Opcodes.FLOAD || opcode == Opcodes.DLOAD
                || opcode == Opcodes.ALOAD;
    }

    private boolean isMatchingStoreOpcode(int loadOpcode, int storeOpcode) {
        return switch (loadOpcode) {
            case Opcodes.ILOAD -> storeOpcode == Opcodes.ISTORE;
            case Opcodes.LLOAD -> storeOpcode == Opcodes.LSTORE;
            case Opcodes.FLOAD -> storeOpcode == Opcodes.FSTORE;
            case Opcodes.DLOAD -> storeOpcode == Opcodes.DSTORE;
            case Opcodes.ALOAD -> storeOpcode == Opcodes.ASTORE;
            default -> false;
        };
    }

    private boolean matchesPoseRestoreBlock(VarInsnNode startLoad, LabelNode endLabel, String[] poseMethods) {
        boolean sawClear = false;
        boolean sawLast = false;
        boolean sawPop = false;
        for (AbstractInsnNode n = startLoad.getNext(); n != null && n != endLabel; n = n.getNext()) {
            if (n instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && POSE_STACK_INTERNAL.equals(call.owner)) {
                if (poseMethods[1].equals(call.name) && "()Z".equals(call.desc)) {
                    sawClear = true;
                } else if (poseMethods[0].equals(call.name) && POSE_LAST_DESC.equals(call.desc)) {
                    sawLast = true;
                } else if (poseMethods[2].equals(call.name) && "()V".equals(call.desc)) {
                    sawPop = true;
                }
            }
        }
        return sawClear && sawLast && sawPop;
    }

    private boolean matchesDefaultReturnTail(AbstractInsnNode cursor, Type returnType) {
        if (cursor == null) {
            return false;
        }
        if (returnType.getSort() == Type.VOID) {
            return cursor.getOpcode() == Opcodes.RETURN && nextRealInsn(cursor.getNext()) == null;
        }
        int expectedConst;
        int expectedReturn;
        switch (returnType.getSort()) {
            case Type.LONG -> {
                expectedConst = Opcodes.LCONST_0;
                expectedReturn = Opcodes.LRETURN;
            }
            case Type.FLOAT -> {
                expectedConst = Opcodes.FCONST_0;
                expectedReturn = Opcodes.FRETURN;
            }
            case Type.DOUBLE -> {
                expectedConst = Opcodes.DCONST_0;
                expectedReturn = Opcodes.DRETURN;
            }
            default -> {
                expectedConst = Opcodes.ICONST_0;
                expectedReturn = Opcodes.IRETURN;
            }
        }
        if (cursor.getOpcode() != expectedConst) {
            return false;
        }
        AbstractInsnNode ret = nextRealInsn(cursor.getNext());
        return ret != null && ret.getOpcode() == expectedReturn && nextRealInsn(ret.getNext()) == null;
    }

    private boolean matchesSuperReturnTail(AbstractInsnNode cursor, MethodNode method, MethodInsnNode expectedSuperCall) {
        if (!(cursor instanceof VarInsnNode loadThis) || loadThis.getOpcode() != Opcodes.ALOAD) {
            return false;
        }
        if (loadThis.var < computeParamSlots(method)) {
            return false;
        }
        int expectedSlot = loadThis.var + 1;
        cursor = nextRealInsn(loadThis.getNext());
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            if (!(cursor instanceof VarInsnNode loadArg)
                    || loadArg.getOpcode() != arg.getOpcode(Opcodes.ILOAD)
                    || loadArg.var != expectedSlot) {
                return false;
            }
            expectedSlot += arg.getSize();
            cursor = nextRealInsn(loadArg.getNext());
        }
        if (!(cursor instanceof MethodInsnNode call)
                || call.getOpcode() != Opcodes.INVOKESPECIAL
                || call.itf != expectedSuperCall.itf
                || !expectedSuperCall.owner.equals(call.owner)
                || !expectedSuperCall.name.equals(call.name)
                || !expectedSuperCall.desc.equals(call.desc)) {
            return false;
        }
        AbstractInsnNode ret = nextRealInsn(call.getNext());
        return ret != null && ret.getOpcode() == Opcodes.ARETURN && nextRealInsn(ret.getNext()) == null;
    }

    private MethodInsnNode findSuperCall(ClassNode current,
                                         MethodNode method,
                                         ClassLoader loader,
                                         Map<String, ClassNode> hierarchy) {
        String currentName = normalizeInternalName(current.name);
        boolean classExactShadowed = false;
        Set<String> visited = new HashSet<>();
        String cursorName = current.superName;

        // 1. Exact (name, desc) lookup along the superclass chain.
        while (cursorName != null && visited.add(cursorName)) {
            ClassNode parent = loadHierarchyNode(loader, cursorName, hierarchy);
            if (parent == null) {
                return null;
            }
            MethodNode declared = findDeclaredMethod(parent, method.name, method.desc);
            if (declared != null) {
                if ((declared.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_BRIDGE)) != 0
                        || !isMemberAccessibleFrom(currentName, parent.name, declared.access)) {
                    classExactShadowed = true;
                    break;
                }
                if ((declared.access & Opcodes.ACC_ABSTRACT) != 0) {
                    break;
                }
                return new MethodInsnNode(Opcodes.INVOKESPECIAL, current.superName, method.name, method.desc, false);
            }
            cursorName = parent.superName;
        }

        // 2. Exact (name, desc) default method lookup on direct superinterfaces (Java 8+).
        if ((current.version & 0xFFFF) >= Opcodes.V1_8) {
            MethodInsnNode exactInterfaceCall = findDirectInterfaceDefault(
                    current, method.name, method.desc, loader, hierarchy
            );
            if (exactInterfaceCall != null) {
                return exactInterfaceCall;
            }
        }

        if (classExactShadowed) {
            return null;
        }

        // 3. Generic-erased fallback: same name, same arg count, narrower-to-wider assignable args,
        //    and return type directly assignable without CHECKCAST.
        //    Skip synthetic bridge methods so generic superclasses with both real + bridge methods
        //    select the concrete real method instead of treating the pair as ambiguous or re-dispatching.
        Type[] subArgs = Type.getArgumentTypes(method.desc);
        Type subReturn = Type.getReturnType(method.desc);
        visited.clear();
        cursorName = current.superName;
        List<ClassNode> traversedParents = new ArrayList<>();
        while (cursorName != null && visited.add(cursorName)) {
            ClassNode parent = loadHierarchyNode(loader, cursorName, hierarchy);
            if (parent == null) {
                return null;
            }
            List<MethodNode> matches = new ArrayList<>();
            if (parent.methods != null) {
                for (MethodNode cand : parent.methods) {
                    if (!method.name.equals(cand.name)
                            || (cand.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_BRIDGE)) != 0) {
                        continue;
                    }
                    if (isErasedSuperCompatible(cand.desc, subArgs, subReturn, loader, hierarchy)) {
                        matches.add(cand);
                    }
                }
            }
            if (!matches.isEmpty()) {
                MethodNode match = selectMostSpecificCandidate(matches, loader, hierarchy);
                if (match == null) {
                    return null;
                }
                if (!isMemberAccessibleFrom(currentName, parent.name, match.access)) {
                    return null;
                }
                if ((match.access & Opcodes.ACC_ABSTRACT) != 0) {
                    break;
                }
                if (isExactSignatureShadowed(traversedParents, currentName, match.name, match.desc)) {
                    return null;
                }
                return new MethodInsnNode(Opcodes.INVOKESPECIAL, current.superName, match.name, match.desc, false);
            }
            traversedParents.add(parent);
            cursorName = parent.superName;
        }

        // 4. Generic-erased direct superinterface default method fallback (Java 8+).
        if ((current.version & 0xFFFF) >= Opcodes.V1_8) {
            return findDirectInterfaceErasedDefault(current, method.name, subArgs, subReturn, loader, hierarchy);
        }
        return null;
    }

    private MethodNode selectMostSpecificCandidate(List<MethodNode> candidates,
                                                   ClassLoader loader,
                                                   Map<String, ClassNode> hierarchy) {
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        MethodNode best = null;
        for (MethodNode cand : candidates) {
            Type[] candArgs = Type.getArgumentTypes(cand.desc);
            boolean dominatesAll = true;
            for (MethodNode other : candidates) {
                if (other == cand) {
                    continue;
                }
                Type[] otherArgs = Type.getArgumentTypes(other.desc);
                if (!areArgsAssignable(otherArgs, candArgs, loader, hierarchy)) {
                    dominatesAll = false;
                    break;
                }
            }
            if (dominatesAll) {
                if (best != null) {
                    return null;
                }
                best = cand;
            }
        }
        return best;
    }

    private boolean areArgsAssignable(Type[] targetArgs,
                                      Type[] sourceArgs,
                                      ClassLoader loader,
                                      Map<String, ClassNode> hierarchy) {
        if (targetArgs.length != sourceArgs.length) {
            return false;
        }
        for (int i = 0; i < targetArgs.length; i++) {
            if (!isTypeAssignable(targetArgs[i], sourceArgs[i], loader, hierarchy)) {
                return false;
            }
        }
        return true;
    }

    private boolean isExactSignatureShadowed(List<ClassNode> intermediateParents,
                                             String currentName,
                                             String name,
                                             String desc) {
        for (ClassNode intermediate : intermediateParents) {
            MethodNode shadow = findDeclaredMethod(intermediate, name, desc);
            if (shadow != null) {
                if ((shadow.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE
                        | Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE)) != 0
                        || !isMemberAccessibleFrom(currentName, intermediate.name, shadow.access)) {
                    return true;
                }
            }
        }
        return false;
    }

    private MethodInsnNode findDirectInterfaceDefault(ClassNode current,
                                                      String name,
                                                      String desc,
                                                      ClassLoader loader,
                                                      Map<String, ClassNode> hierarchy) {
        if (current.interfaces == null || current.interfaces.isEmpty()) {
            return null;
        }
        Set<String> allDefaults = findDefaultsFromRoots(current.interfaces, name, desc, loader, hierarchy);
        if (allDefaults == null || allDefaults.size() != 1) {
            return null;
        }
        String targetDeclaring = allDefaults.iterator().next();
        for (String direct : current.interfaces) {
            Set<String> directDefaults = findDefaultsFromRoots(
                    java.util.Collections.singletonList(direct), name, desc, loader, hierarchy
            );
            if (directDefaults != null && directDefaults.size() == 1 && directDefaults.contains(targetDeclaring)) {
                return new MethodInsnNode(Opcodes.INVOKESPECIAL, direct, name, desc, true);
            }
        }
        return null;
    }

    private Set<String> findDefaultsFromRoots(List<String> roots,
                                              String name,
                                              String desc,
                                              ClassLoader loader,
                                              Map<String, ClassNode> hierarchy) {
        Set<String> defaults = new HashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        ArrayDeque<String> shadowed = new ArrayDeque<>();
        int declarations = 0;
        pending.addAll(roots);
        while (!pending.isEmpty()) {
            String ifaceName = pending.remove();
            if (!visited.add(ifaceName)) {
                continue;
            }
            ClassNode contract = loadHierarchyNode(loader, ifaceName, hierarchy);
            if (contract == null) {
                return null;
            }
            MethodNode declared = findNonStaticNonPrivateMethod(contract, name, desc);
            if (declared == null) {
                if (contract.interfaces != null) {
                    pending.addAll(contract.interfaces);
                }
                continue;
            }
            declarations++;
            if ((declared.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE)) == 0) {
                defaults.add(ifaceName);
            }
            if (contract.interfaces != null) {
                shadowed.addAll(contract.interfaces);
            }
        }
        if (declarations < 2 || defaults.isEmpty()) {
            return defaults;
        }
        visited.clear();
        while (!shadowed.isEmpty() && !defaults.isEmpty()) {
            String ifaceName = shadowed.remove();
            if (!visited.add(ifaceName)) {
                continue;
            }
            defaults.remove(ifaceName);
            ClassNode ancestor = loadHierarchyNode(loader, ifaceName, hierarchy);
            if (ancestor == null) {
                return null;
            }
            if (ancestor.interfaces != null) {
                shadowed.addAll(ancestor.interfaces);
            }
        }
        return defaults;
    }

    private MethodInsnNode findDirectInterfaceErasedDefault(ClassNode current,
                                                            String name,
                                                            Type[] subArgs,
                                                            Type subReturn,
                                                            ClassLoader loader,
                                                            Map<String, ClassNode> hierarchy) {
        if (current.interfaces == null || current.interfaces.isEmpty()) {
            return null;
        }
        Set<String> candidateDescs = collectCompatibleInterfaceDescs(
                current.interfaces, name, subArgs, subReturn, loader, hierarchy
        );
        if (candidateDescs == null || candidateDescs.isEmpty()) {
            return null;
        }
        MethodInsnNode matched = null;
        for (String desc : candidateDescs) {
            MethodInsnNode candidate = findDirectInterfaceDefault(current, name, desc, loader, hierarchy);
            if (candidate == null) {
                continue;
            }
            if (matched != null) {
                return null;
            }
            matched = candidate;
        }
        return matched;
    }

    private Set<String> collectCompatibleInterfaceDescs(List<String> roots,
                                                        String name,
                                                        Type[] subArgs,
                                                        Type subReturn,
                                                        ClassLoader loader,
                                                        Map<String, ClassNode> hierarchy) {
        Set<String> descs = new HashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.addAll(roots);
        while (!pending.isEmpty()) {
            String ifaceName = pending.remove();
            if (!visited.add(ifaceName)) {
                continue;
            }
            ClassNode contract = loadHierarchyNode(loader, ifaceName, hierarchy);
            if (contract == null) {
                return null;
            }
            if (contract.methods != null) {
                for (MethodNode cand : contract.methods) {
                    if (name.equals(cand.name)
                            && (cand.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE
                            | Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE)) == 0
                            && isErasedSuperCompatible(cand.desc, subArgs, subReturn, loader, hierarchy)) {
                        descs.add(cand.desc);
                    }
                }
            }
            if (contract.interfaces != null) {
                pending.addAll(contract.interfaces);
            }
        }
        return descs;
    }

    private boolean isErasedSuperCompatible(String superDesc,
                                            Type[] subArgs,
                                            Type subReturn,
                                            ClassLoader loader,
                                            Map<String, ClassNode> hierarchy) {
        Type[] superArgs = Type.getArgumentTypes(superDesc);
        if (superArgs.length != subArgs.length) {
            return false;
        }
        for (int i = 0; i < subArgs.length; i++) {
            if (!isTypeAssignable(superArgs[i], subArgs[i], loader, hierarchy)) {
                return false;
            }
        }
        Type superReturn = Type.getReturnType(superDesc);
        return isTypeAssignable(subReturn, superReturn, loader, hierarchy);
    }

    private boolean isTypeAssignable(Type target,
                                     Type source,
                                     ClassLoader loader,
                                     Map<String, ClassNode> hierarchy) {
        if (target.equals(source)) {
            return true;
        }
        int targetSort = target.getSort();
        int sourceSort = source.getSort();
        if ((targetSort != Type.OBJECT && targetSort != Type.ARRAY)
                || (sourceSort != Type.OBJECT && sourceSort != Type.ARRAY)) {
            return false;
        }
        if (targetSort == Type.OBJECT && OBJECT_INTERNAL.equals(target.getInternalName())) {
            return true;
        }
        if (sourceSort == Type.ARRAY) {
            if (targetSort == Type.OBJECT) {
                String targetName = target.getInternalName();
                return "java/lang/Cloneable".equals(targetName) || "java/io/Serializable".equals(targetName);
            }
            if (target.getDimensions() != source.getDimensions()) {
                return false;
            }
            return isTypeAssignable(target.getElementType(), source.getElementType(), loader, hierarchy);
        }
        if (targetSort == Type.ARRAY) {
            return false;
        }
        return isInternalAssignable(target.getInternalName(), source.getInternalName(), loader, hierarchy);
    }

    private boolean isInternalAssignable(String targetInternal,
                                         String sourceInternal,
                                         ClassLoader loader,
                                         Map<String, ClassNode> hierarchy) {
        if (targetInternal == null || sourceInternal == null) {
            return false;
        }
        if (targetInternal.equals(sourceInternal) || OBJECT_INTERNAL.equals(targetInternal)) {
            return true;
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(sourceInternal);
        while (!pending.isEmpty()) {
            String current = pending.remove();
            if (!visited.add(current)) {
                continue;
            }
            if (targetInternal.equals(current)) {
                return true;
            }
            ClassNode node = loadHierarchyNode(loader, current, hierarchy);
            if (node == null) {
                continue;
            }
            if (node.superName != null && !visited.contains(node.superName)) {
                pending.add(node.superName);
            }
            if (node.interfaces != null) {
                for (String iface : node.interfaces) {
                    if (iface != null && !visited.contains(iface)) {
                        pending.add(iface);
                    }
                }
            }
        }
        return false;
    }

    private MethodNode findDeclaredMethod(ClassNode node, String name, String desc) {
        if (node.methods == null) {
            return null;
        }
        for (MethodNode candidate : node.methods) {
            if (name.equals(candidate.name) && desc.equals(candidate.desc)) {
                return candidate;
            }
        }
        return null;
    }

    private MethodNode findNonStaticNonPrivateMethod(ClassNode node, String name, String desc) {
        if (node.methods == null) {
            return null;
        }
        for (MethodNode candidate : node.methods) {
            if ((candidate.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && name.equals(candidate.name) && desc.equals(candidate.desc)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean isMemberAccessibleFrom(String currentInternal, String ownerInternal, int memberAccess) {
        if ((memberAccess & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) {
            return true;
        }
        if ((memberAccess & Opcodes.ACC_PRIVATE) != 0) {
            return false;
        }
        return samePackage(currentInternal, ownerInternal);
    }

    private boolean samePackage(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        int slash = first.lastIndexOf('/');
        return slash == second.lastIndexOf('/') && first.regionMatches(0, second, 0, slash + 1);
    }

    private String normalizeInternalName(String name) {
        if (name == null) {
            return null;
        }
        String normalized = name.replace('.', '/');
        int slash = normalized.indexOf("/0x");
        if (slash >= 0) {
            normalized = normalized.substring(0, slash);
        }
        int plus = normalized.indexOf("+0x");
        return plus < 0 ? normalized : normalized.substring(0, plus);
    }

    private boolean shouldEmitFrames(ClassNode classNode, MethodNode method) {
        int majorVersion = classNode.version & 0xFFFF;
        if (majorVersion >= Opcodes.V1_7) {
            return true;
        }
        if (majorVersion < Opcodes.V1_6) {
            return false;
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FrameNode) {
                return true;
            }
        }
        return false;
    }

    private boolean allFramesExpanded(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FrameNode frame && frame.type != Opcodes.F_NEW) {
                return false;
            }
        }
        return true;
    }

    private int computeParamSlots(MethodNode method) {
        int paramSlots = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            paramSlots += arg.getSize();
        }
        return paramSlots;
    }

    private int computeBackupBase(MethodNode method) {
        int maxSlot = Math.max(0, method.maxLocals);
        maxSlot = Math.max(maxSlot, computeParamSlots(method));
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                int opcode = varInsn.getOpcode();
                int size = (opcode == Opcodes.LLOAD || opcode == Opcodes.DLOAD
                        || opcode == Opcodes.LSTORE || opcode == Opcodes.DSTORE) ? 2 : 1;
                maxSlot = Math.max(maxSlot, varInsn.var + size);
            } else if (insn instanceof IincInsnNode iincInsn) {
                maxSlot = Math.max(maxSlot, iincInsn.var + 1);
            } else if (insn instanceof FrameNode frame && frame.local != null) {
                maxSlot = Math.max(maxSlot, countFrameSlots(frame.local));
            }
        }
        if (method.localVariables != null) {
            for (LocalVariableNode lv : method.localVariables) {
                if (lv != null && lv.desc != null) {
                    maxSlot = Math.max(maxSlot, lv.index + Type.getType(lv.desc).getSize());
                }
            }
        }
        return maxSlot;
    }

    private int countFrameSlots(List<Object> locals) {
        int slots = 0;
        for (Object entry : locals) {
            if (Opcodes.LONG.equals(entry) || Opcodes.DOUBLE.equals(entry)) {
                slots += 2;
            } else {
                slots += 1;
            }
        }
        return slots;
    }

    private void extendExistingFrames(MethodNode method, int backupBase, List<Object> backupFrameTypes) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FrameNode frame) {
                List<Object> existing = frame.local == null ? new ArrayList<>() : frame.local;
                frame.local = buildPaddedFrameLocals(existing, backupBase, backupFrameTypes);
            }
        }
    }

    private List<Object> buildPaddedFrameLocals(List<Object> baseLocals,
                                                int backupBase,
                                                List<Object> backupFrameTypes) {
        int usedSlots = countFrameSlots(baseLocals);
        int topPadding = Math.max(0, backupBase - usedSlots);
        List<Object> extended = new ArrayList<>(baseLocals.size() + topPadding + backupFrameTypes.size());
        extended.addAll(baseLocals);
        for (int i = 0; i < topPadding; i++) {
            extended.add(Opcodes.TOP);
        }
        extended.addAll(backupFrameTypes);
        return extended;
    }

    private List<Object> buildTopPaddedFrameLocals(int backupBase, List<Object> backupFrameTypes) {
        List<Object> locals = new ArrayList<>(backupBase + backupFrameTypes.size());
        for (int i = 0; i < backupBase; i++) {
            locals.add(Opcodes.TOP);
        }
        locals.addAll(backupFrameTypes);
        return locals;
    }

    private boolean hasFrameBefore(MethodNode method, AbstractInsnNode limit) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null && insn != limit; insn = insn.getNext()) {
            if (insn instanceof FrameNode) {
                return true;
            }
        }
        return false;
    }

    private boolean hasBranchTargetBefore(MethodNode method, AbstractInsnNode limit) {
        Set<LabelNode> leadingLabels = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null && insn != limit; insn = insn.getNext()) {
            if (insn instanceof LabelNode label) {
                leadingLabels.add(label);
            }
        }
        if (leadingLabels.isEmpty()) {
            return false;
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof JumpInsnNode jump && leadingLabels.contains(jump.label)) {
                return true;
            }
            if (insn instanceof TableSwitchInsnNode table) {
                if (leadingLabels.contains(table.dflt)) {
                    return true;
                }
                for (LabelNode label : table.labels) {
                    if (leadingLabels.contains(label)) {
                        return true;
                    }
                }
            }
            if (insn instanceof LookupSwitchInsnNode lookup) {
                if (leadingLabels.contains(lookup.dflt)) {
                    return true;
                }
                for (LabelNode label : lookup.labels) {
                    if (leadingLabels.contains(label)) {
                        return true;
                    }
                }
            }
        }
        if (method.tryCatchBlocks != null) {
            for (TryCatchBlockNode tcb : method.tryCatchBlocks) {
                if (tcb != null && leadingLabels.contains(tcb.handler)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void removeTrailingFramesAfter(MethodNode method, AbstractInsnNode lastRealInsn) {
        AbstractInsnNode insn = lastRealInsn.getNext();
        while (insn != null) {
            AbstractInsnNode next = insn.getNext();
            if (insn instanceof FrameNode) {
                method.instructions.remove(insn);
            }
            insn = next;
        }
    }

    private MethodNode cloneMethod(MethodNode method) {
        String[] exceptions = method.exceptions == null || method.exceptions.isEmpty()
                ? null
                : method.exceptions.toArray(new String[0]);
        MethodNode copy = new MethodNode(
                Opcodes.ASM9,
                method.access,
                method.name,
                method.desc,
                method.signature,
                exceptions
        );
        method.accept(copy);
        return copy;
    }

    private int resolveShortCircuitOpcode(MethodNode method) {
        if (("render".equals(method.name) || "m_7392_".equals(method.name))
                && matchesDescriptorTail(method, RENDER_DESC_TAIL)) {
            return Opcodes.RETURN;
        }
        if (("renderNameTag".equals(method.name) || "m_7649_".equals(method.name))
                && matchesDescriptorTail(method, RENDER_NAME_TAG_DESC_TAIL)) {
            return Opcodes.RETURN;
        }
        if (("shouldRender".equals(method.name) || "m_5523_".equals(method.name))
                && matchesDescriptorTail(method, SHOULD_RENDER_DESC_TAIL)) {
            return Opcodes.IRETURN;
        }
        return -1;
    }

    private boolean matchesDescriptorTail(MethodNode method, String expectedTail) {
        Type[] arguments = Type.getArgumentTypes(method.desc);
        if (arguments.length == 0 || arguments[0].getSort() != Type.OBJECT) {
            return false;
        }
        int tailStart = 1 + arguments[0].getDescriptor().length();
        return tailStart < method.desc.length() && expectedTail.equals(method.desc.substring(tailStart));
    }

    private boolean canPatch(MethodNode method) {
        if (method == null || method.instructions == null) {
            return false;
        }
        if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            return false;
        }
        return !"<init>".equals(method.name) && !"<clinit>".equals(method.name);
    }

    private boolean alreadyCallsHook(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode methodInsn
                    && SIMPLE_REMOVE_INTERFACE.equals(methodInsn.owner)
                    && CHECK_REMOVED_METHOD.equals(methodInsn.name)
                    && (CHECK_REMOVED_DESC.equals(methodInsn.desc)
                    || LEGACY_CHECK_REMOVED_DESC.equals(methodInsn.desc))) {
                return true;
            }
        }
        return false;
    }

    private boolean patchMethodStart(String classInternalName, MethodNode method, int shortCircuitOpcode) {
        AbstractInsnNode firstRealInsn = findFirstRealInstruction(method);
        if (firstRealInsn == null) {
            return false;
        }
        LabelNode continueLabel = new LabelNode();
        InsnList inject = new InsnList();
        inject.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                SIMPLE_REMOVE_OWNER,
                "INSTANCE",
                "L" + SIMPLE_REMOVE_INTERFACE + ";"
        ));
        inject.add(new VarInsnNode(Opcodes.ALOAD, 1));
        inject.add(new MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                SIMPLE_REMOVE_INTERFACE,
                CHECK_REMOVED_METHOD,
                CHECK_REMOVED_DESC,
                true
        ));
        inject.add(new JumpInsnNode(Opcodes.IFEQ, continueLabel));
        if (shortCircuitOpcode == Opcodes.IRETURN) {
            inject.add(new InsnNode(Opcodes.ICONST_0));
        }
        inject.add(new InsnNode(shortCircuitOpcode));
        inject.add(continueLabel);
        List<Object> locals = createInitialFrameLocals(classInternalName, method, false);
        inject.add(new FrameNode(Opcodes.F_NEW, locals.size(), locals.toArray(), 0, null));
        method.instructions.insertBefore(firstRealInsn, inject);
        return true;
    }

    private List<Object> createInitialFrameLocals(String classInternalName, MethodNode method, boolean isStatic) {
        List<Object> locals = new ArrayList<>();
        if (!isStatic) {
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

    private AbstractInsnNode findFirstRealInstruction(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LabelNode || insn instanceof LineNumberNode || insn.getType() == AbstractInsnNode.FRAME) {
                continue;
            }
            return insn;
        }
        return null;
    }

    private AbstractInsnNode findLastRealInstruction(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getLast(); insn != null; insn = insn.getPrevious()) {
            if (insn.getOpcode() >= 0) {
                return insn;
            }
        }
        return null;
    }

    private AbstractInsnNode nextRealInsn(AbstractInsnNode cursor) {
        while (cursor != null && cursor.getOpcode() < 0) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    private AbstractInsnNode nextRealInsnBetween(AbstractInsnNode start, AbstractInsnNode endExclusive) {
        for (AbstractInsnNode cursor = start; cursor != null && cursor != endExclusive; cursor = cursor.getNext()) {
            if (cursor.getOpcode() >= 0) {
                return cursor;
            }
        }
        return null;
    }

    private byte[] toBytesWithSizeFallback(ClassLoader loader,
                                           String effectiveClassName,
                                           byte[] inputBytes,
                                           ClassNode classNode,
                                           boolean removedCheckModified,
                                           int tryCatchModifiedCount,
                                           Map<String, MethodNode> preTryCatchOriginals) {
        int remainingTryCatch = tryCatchModifiedCount;
        while (true) {
            try {
                return toBytes(loader, effectiveClassName, inputBytes, classNode);
            } catch (MethodTooLargeException tooLarge) {
                String key = tooLarge.getMethodName() + tooLarge.getDescriptor();
                MethodNode reverted = preTryCatchOriginals.remove(key);
                if (reverted == null) {
                    throw tooLarge;
                }
                replaceMethod(classNode, tooLarge.getMethodName(), tooLarge.getDescriptor(), reverted);
                remainingTryCatch--;
                LogUtil.errorf("Skipped try-catch wrapping for oversized EntityRenderer method %s.%s%s (code size %d)",
                        classNode.name,
                        tooLarge.getMethodName(),
                        tooLarge.getDescriptor(),
                        tooLarge.getCodeSize());
                if (!removedCheckModified && remainingTryCatch <= 0) {
                    return null;
                }
            }
        }
    }

    private void replaceMethod(ClassNode classNode, String name, String desc, MethodNode replacement) {
        for (int i = 0; i < classNode.methods.size(); i++) {
            MethodNode current = classNode.methods.get(i);
            if (name.equals(current.name) && desc.equals(current.desc)) {
                classNode.methods.set(i, replacement);
                return;
            }
        }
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
}
