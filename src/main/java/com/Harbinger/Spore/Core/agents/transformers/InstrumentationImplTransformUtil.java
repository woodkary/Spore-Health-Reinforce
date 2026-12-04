package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.List;

public final class InstrumentationImplTransformUtil implements IInstrumentationImplTransformer {
    private static final String INSTRUMENTATION_IMPL_INTERNAL = "sun/instrument/InstrumentationImpl";
    private static final String TARGET_METHOD_NAME = "transform";
    private static final String TARGET_METHOD_DESC = "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;Ljava/security/ProtectionDomain;[BZ)[B";
    private static final String SPORE_PACKAGE_PREFIX = "com/Harbinger/Spore/";
    // These constants identify the exact wrapper emitted by older versions; no helper is called.
    private static final String LEGACY_HELPER_OWNER = "SporeAgent";
    private static final String LEGACY_HELPER_DESC = "(Ljava/lang/instrument/Instrumentation;Ljava/lang/String;[B)[B";
    public static final IInstrumentationImplTransformer INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IInstrumentationImplTransformer.class,
            InstrumentationImplTransformUtil.class
    );
    private volatile boolean jvmtiInstalled;
    private volatile boolean jvmtiRetransformed;
    private volatile int successfulTransformGeneration;
    private final ThreadLocal<Boolean> completedRequest = new ThreadLocal<>();
    private final Class<?> instImplClass;

    public InstrumentationImplTransformUtil() {
        Class<?> impl = null;
        try {
            impl = Class.forName("sun.instrument.InstrumentationImpl", false, null);
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot load sun.instrument.InstrumentationImpl: %s", failure.getMessage());
        }
        instImplClass = impl;
    }

    @Override
    public synchronized void inspectInstrumentationImpl() {
        if (jvmtiRetransformed || instImplClass == null) {
            return;
        }
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null) {
                return;
            }
            if (!jvmtiInstalled || !jvmti.isTransformerHookInstalled()) {
                // The stable interface key also works when this singleton is a hidden instance.
                jvmti.addTransformer(IInstrumentationImplTransformer.class, this);
                jvmtiInstalled = jvmti.isTransformerHookInstalled();
            }
            if (!canRetransform(jvmti)) {
                return;
            }
            int generation = successfulTransformGeneration;
            completedRequest.set(false);
            try {
                jvmti.retransformClasses(new Class<?>[]{instImplClass});
                if (Boolean.TRUE.equals(completedRequest.get()) && successfulTransformGeneration != generation) {
                    jvmtiRetransformed = true;
                } else {
                    LogUtil.error("JVMTI retransform completed without a complete InstrumentationImpl return filter.");
                }
            } finally {
                completedRequest.remove();
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Cannot retransform sun.instrument.InstrumentationImpl via JVMTI: %s", failure.getMessage());
            LogUtil.printStackTrace(failure);
        }
    }

    private boolean canRetransform(IJVNTIPointer jvmti) {
        return jvmtiInstalled && jvmti.isTransformerHookInstalled()
                && jvmti.isRetransformClassesSupported() && jvmti.isModifiableClass(instImplClass);
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        // Only the bootstrap definition can certify installation on the actual JDK target.
        if (loader != null || classfileBuffer == null || classfileBuffer.length == 0
                || (className != null && !INSTRUMENTATION_IMPL_INTERNAL.equals(className.replace('.', '/')))) {
            return null;
        }
        try {
            ClassNode classNode = new ClassNode();
            new ClassReader(classfileBuffer).accept(classNode, ClassReader.EXPAND_FRAMES);
            if (!INSTRUMENTATION_IMPL_INTERNAL.equals(classNode.name)) {
                return null;
            }
            boolean modified = false;
            boolean complete = false;
            for (MethodNode method : classNode.methods) {
                if (!TARGET_METHOD_NAME.equals(method.name) || !TARGET_METHOD_DESC.equals(method.desc)) {
                    continue;
                }
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                    return null;
                }
                List<AbstractInsnNode> returns = new ArrayList<>();
                for (AbstractInsnNode instruction : method.instructions) {
                    if (instruction.getOpcode() == Opcodes.ARETURN) {
                        returns.add(instruction);
                    }
                }
                if (returns.isEmpty()) {
                    return null;
                }
                int resultLocal = method.maxLocals;
                for (AbstractInsnNode returnInstruction : returns) {
                    if (hasReturnFilter(method, returnInstruction)) {
                        continue;
                    }
                    while (removeLegacyWrapper(method, returnInstruction)) {
                        // Recognize each exact old wrapper if earlier retransforms nested them.
                    }
                    insertReturnFilter(method, returnInstruction, resultLocal);
                    modified = true;
                }
                // An unrecognized helper use cannot safely be deleted or counted as a complete migration.
                for (AbstractInsnNode instruction : method.instructions) {
                    if (isLegacyHelper(instruction)) {
                        LogUtil.error("Unrecognized legacy InstrumentationImpl wrapper; skip this transformation.");
                        return null;
                    }
                }
                for (AbstractInsnNode returnInstruction : returns) {
                    if (!hasReturnFilter(method, returnInstruction)) {
                        return null;
                    }
                }
                complete = true;
            }
            if (!complete) {
                return null;
            }
            byte[] result = modified ? toBytes(loader, classfileBuffer, classNode) : null;
            synchronized (InstrumentationImplTransformUtil.class) {
                successfulTransformGeneration++;
            }
            if (completedRequest.get() != null) {
                completedRequest.set(true);
            }
            return result;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to transform sun.instrument.InstrumentationImpl: %s", failure.getMessage());
            LogUtil.printStackTrace(failure);
            return null;
        }
    }

    private void insertReturnFilter(MethodNode method, AbstractInsnNode returnInstruction, int resultLocal) {
        LabelNode keepResult = new LabelNode();
        InsnList filter = new InsnList();
        filter.add(new VarInsnNode(Opcodes.ASTORE, resultLocal));
        filter.add(new VarInsnNode(Opcodes.ALOAD, 3));
        filter.add(new JumpInsnNode(Opcodes.IFNULL, keepResult));
        filter.add(new VarInsnNode(Opcodes.ALOAD, 3));
        filter.add(new LdcInsnNode(SPORE_PACKAGE_PREFIX));
        filter.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith",
                "(Ljava/lang/String;)Z", false));
        filter.add(new JumpInsnNode(Opcodes.IFEQ, keepResult));
        filter.add(new InsnNode(Opcodes.ACONST_NULL));
        filter.add(new VarInsnNode(Opcodes.ASTORE, resultLocal));
        filter.add(keepResult);
        filter.add(new VarInsnNode(Opcodes.ALOAD, resultLocal));
        method.instructions.insertBefore(returnInstruction, filter);
        method.maxLocals = Math.max(method.maxLocals, resultLocal + 1);
    }

    private boolean hasReturnFilter(MethodNode method, AbstractInsnNode returnInstruction) {
        AbstractInsnNode[] pattern = precedingInstructions(returnInstruction, 10);
        if (pattern == null || !(pattern[0] instanceof VarInsnNode store)
                || store.getOpcode() != Opcodes.ASTORE || store.var < 8
                || !isVariable(pattern[1], Opcodes.ALOAD, 3)
                || !(pattern[2] instanceof JumpInsnNode nullName) || nullName.getOpcode() != Opcodes.IFNULL
                || !isVariable(pattern[3], Opcodes.ALOAD, 3)
                || !(pattern[4] instanceof LdcInsnNode prefix) || !SPORE_PACKAGE_PREFIX.equals(prefix.cst)
                || !(pattern[5] instanceof MethodInsnNode startsWith)
                || startsWith.getOpcode() != Opcodes.INVOKEVIRTUAL || startsWith.itf
                || !"java/lang/String".equals(startsWith.owner) || !"startsWith".equals(startsWith.name)
                || !"(Ljava/lang/String;)Z".equals(startsWith.desc)
                || !(pattern[6] instanceof JumpInsnNode otherPackage) || otherPackage.getOpcode() != Opcodes.IFEQ
                || pattern[7].getOpcode() != Opcodes.ACONST_NULL
                || !isVariable(pattern[8], Opcodes.ASTORE, store.var)
                || !isVariable(pattern[9], Opcodes.ALOAD, store.var)
                || nextInstruction(nullName.label) != pattern[9] || nextInstruction(otherPackage.label) != pattern[9]) {
            return false;
        }
        return !hasForeignEntry(method, pattern[0], returnInstruction, nullName, otherPackage);
    }

    private boolean removeLegacyWrapper(MethodNode method, AbstractInsnNode returnInstruction) {
        AbstractInsnNode[] pattern = precedingInstructions(returnInstruction, 5);
        if (pattern == null || !(pattern[0] instanceof VarInsnNode store)
                || store.getOpcode() != Opcodes.ASTORE || store.var < 8
                || !isVariable(pattern[1], Opcodes.ALOAD, 0)
                || !isVariable(pattern[2], Opcodes.ALOAD, 3)
                || !isVariable(pattern[3], Opcodes.ALOAD, store.var)
                || !isLegacyHelper(pattern[4])
                || hasForeignEntry(method, pattern[0], returnInstruction, null, null)) {
            return false;
        }
        for (AbstractInsnNode instruction : pattern) {
            method.instructions.remove(instruction);
        }
        return true;
    }

    private boolean isLegacyHelper(AbstractInsnNode instruction) {
        return instruction instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                && !call.itf && LEGACY_HELPER_OWNER.equals(call.owner) && "getRealByte".equals(call.name)
                && LEGACY_HELPER_DESC.equals(call.desc);
    }

    private boolean isVariable(AbstractInsnNode instruction, int opcode, int variable) {
        return instruction instanceof VarInsnNode local && local.getOpcode() == opcode && local.var == variable;
    }

    private AbstractInsnNode[] precedingInstructions(AbstractInsnNode end, int count) {
        AbstractInsnNode[] result = new AbstractInsnNode[count];
        AbstractInsnNode cursor = end.getPrevious();
        for (int index = count - 1; index >= 0; index--) {
            while (cursor != null && cursor.getOpcode() < 0) {
                cursor = cursor.getPrevious();
            }
            if (cursor == null) {
                return null;
            }
            result[index] = cursor;
            cursor = cursor.getPrevious();
        }
        return result;
    }

    private AbstractInsnNode nextInstruction(AbstractInsnNode instruction) {
        AbstractInsnNode next = instruction.getNext();
        while (next != null && next.getOpcode() < 0) {
            next = next.getNext();
        }
        return next;
    }

    private boolean hasForeignEntry(MethodNode method, AbstractInsnNode start, AbstractInsnNode end,
                                    JumpInsnNode allowedFirst, JumpInsnNode allowedSecond) {
        List<LabelNode> interiorLabels = new ArrayList<>();
        for (AbstractInsnNode cursor = start.getNext(); cursor != end; cursor = cursor.getNext()) {
            if (cursor instanceof LabelNode label) {
                interiorLabels.add(label);
            }
        }
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof JumpInsnNode jump && jump != allowedFirst && jump != allowedSecond
                    && interiorLabels.contains(jump.label)) {
                return true;
            }
            if (instruction instanceof TableSwitchInsnNode table
                    && (interiorLabels.contains(table.dflt) || containsAny(interiorLabels, table.labels))) {
                return true;
            }
            if (instruction instanceof LookupSwitchInsnNode lookup
                    && (interiorLabels.contains(lookup.dflt) || containsAny(interiorLabels, lookup.labels))) {
                return true;
            }
        }
        for (var block : method.tryCatchBlocks) {
            if (interiorLabels.contains(block.handler)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAny(List<LabelNode> labels, List<LabelNode> targets) {
        for (LabelNode target : targets) {
            if (labels.contains(target)) {
                return true;
            }
        }
        return false;
    }

    private byte[] toBytes(ClassLoader loader, byte[] inputBytes, ClassNode classNode) {
        ClassWriter writer = new SporeFrameClassWriter(loader, classNode,
                ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        classNode.accept(writer);
        byte[] transformed = writer.toByteArray();
        SporeTransformerDebugDump.rememberTransformed(getClass().getName(), INSTRUMENTATION_IMPL_INTERNAL,
                classNode.name, inputBytes, transformed);
        return transformed;
    }
}
