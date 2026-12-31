package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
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
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    // Slash-separated prefixes are baked into the target method and passed identically to native
    // jvmti_filter.c. Rebuild/restart after editing.
    // An empty array disables filtering; null and empty-string entries are configuration errors.
    private static final String[] PACKAGE_PREFIXES = {
            SPORE_PACKAGE_PREFIX,
            LIVING_ENTITY_INTERNAL,
            "java/",
            "javax/",
            "jdk/",
            "sun/",
            "com/sun/",
            "com/ibm/",
            "org/objectweb/asm/",
            "org/spongepowered/",
            "cpw/mods/modlauncher/",
            "org/openjdk/"
    };
    // These constants identify the exact wrapper emitted by older versions; no helper is called.
    private static final String LEGACY_HELPER_OWNER = "SporeAgent";
    private static final String LEGACY_HELPER_DESC = "(Ljava/lang/instrument/Instrumentation;Ljava/lang/String;[B)[B";
    public static final IInstrumentationImplTransformer INSTANCE;
    private static final Class<? extends IInstrumentationImplTransformer> UTIL_CLASS;

    static {
        if (ClassUtil.isHiddenOrFallbackCopy(InstrumentationImplTransformUtil.class)) {
            UTIL_CLASS = InstrumentationImplTransformUtil.class;
            INSTANCE = new InstrumentationImplTransformUtil();
        } else {
            @SuppressWarnings("unchecked")
            Class<? extends IInstrumentationImplTransformer>[] impl = (Class<? extends IInstrumentationImplTransformer>[]) new Class<?>[1];
            INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
                    impl, IInstrumentationImplTransformer.class, InstrumentationImplTransformUtil.class, new Class<?>[0]);
            UTIL_CLASS = impl[0] != null ? impl[0] : InstrumentationImplTransformUtil.class;
            if (UTIL_CLASS != InstrumentationImplTransformUtil.class) {
                ClassReflectionUtil.removeCachedReflectionData(UTIL_CLASS);
            }
            ClassReflectionUtil.removeCachedReflectionData(InstrumentationImplTransformUtil.class);
        }
    }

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

    public static String[] protectedPackagePrefixes() {
        return PACKAGE_PREFIXES.clone();
    }

    @Override
    public boolean isInstrumentationImplInstalled() {
        return jvmtiRetransformed;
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
            String[] prefixes = PACKAGE_PREFIXES.clone();
            for (int index = 0; index < prefixes.length; index++) {
                if (prefixes[index] == null || prefixes[index].isEmpty()) {
                    LogUtil.errorf("PACKAGE_PREFIXES[%s] must be a non-empty string; skip this transformation.", index);
                    return null;
                }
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
                    List<AbstractInsnNode[]> wrappers = new ArrayList<>();
                    AbstractInsnNode end = returnInstruction;
                    while (true) {
                        AbstractInsnNode[] wrapper = findReturnFilter(method, end);
                        if (wrapper == null) {
                            wrapper = findLegacyWrapper(method, end);
                        }
                        if (wrapper == null) {
                            break;
                        }
                        wrappers.add(wrapper);
                        end = wrapper[0];
                    }
                    if (wrappers.size() == 1 && matchesPrefixes(wrappers.get(0), prefixes)) {
                        continue;
                    }
                    // Replace recognized filters instead of retaining prefixes removed from the configuration.
                    for (AbstractInsnNode[] wrapper : wrappers) {
                        for (AbstractInsnNode instruction : wrapper) {
                            method.instructions.remove(instruction);
                        }
                        modified = true;
                    }
                    if (prefixes.length > 0) {
                        insertReturnFilter(method, returnInstruction, resultLocal, prefixes);
                        modified = true;
                    }
                }
                // An unrecognized helper use cannot safely be deleted or counted as a complete migration.
                for (AbstractInsnNode instruction : method.instructions) {
                    if (isLegacyHelper(instruction)) {
                        LogUtil.error("Unrecognized legacy InstrumentationImpl wrapper; skip this transformation.");
                        return null;
                    }
                }
                for (AbstractInsnNode returnInstruction : returns) {
                    if (!matchesPrefixes(findReturnFilter(method, returnInstruction), prefixes)) {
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

    private void insertReturnFilter(MethodNode method, AbstractInsnNode returnInstruction, int resultLocal,
                                    String[] prefixes) {
        LabelNode keepResult = new LabelNode();
        LabelNode discardResult = new LabelNode();
        InsnList filter = new InsnList();
        filter.add(new VarInsnNode(Opcodes.ASTORE, resultLocal));
        filter.add(new VarInsnNode(Opcodes.ALOAD, 3));
        filter.add(new JumpInsnNode(Opcodes.IFNULL, keepResult));
        for (int index = 0; index < prefixes.length; index++) {
            filter.add(new VarInsnNode(Opcodes.ALOAD, 3));
            filter.add(new LdcInsnNode(prefixes[index]));
            filter.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith",
                    "(Ljava/lang/String;)Z", false));
            boolean last = index == prefixes.length - 1;
            filter.add(new JumpInsnNode(last ? Opcodes.IFEQ : Opcodes.IFNE, last ? keepResult : discardResult));
        }
        filter.add(discardResult);
        filter.add(new InsnNode(Opcodes.ACONST_NULL));
        filter.add(new VarInsnNode(Opcodes.ASTORE, resultLocal));
        filter.add(keepResult);
        filter.add(new VarInsnNode(Opcodes.ALOAD, resultLocal));
        method.instructions.insertBefore(returnInstruction, filter);
        method.maxLocals = Math.max(method.maxLocals, resultLocal + 1);
    }

    private boolean matchesPrefixes(AbstractInsnNode[] pattern, String[] prefixes) {
        if (prefixes.length == 0) {
            return pattern == null;
        }
        if (pattern == null || pattern.length != 4 * prefixes.length + 6) {
            return false;
        }
        for (int index = 0; index < prefixes.length; index++) {
            if (!prefixes[index].equals(((LdcInsnNode) pattern[4 + 4 * index]).cst)) {
                return false;
            }
        }
        return true;
    }

    private AbstractInsnNode[] findReturnFilter(MethodNode method, AbstractInsnNode end) {
        AbstractInsnNode[] tail = precedingInstructions(end, 3);
        if (tail == null || tail[0].getOpcode() != Opcodes.ACONST_NULL
                || !(tail[1] instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE || store.var < 8
                || !isVariable(tail[2], Opcodes.ALOAD, store.var)) {
            return null;
        }
        List<JumpInsnNode> allowedJumps = new ArrayList<>();
        AbstractInsnNode cursor = tail[0];
        int prefixCount = 0;
        while (true) {
            AbstractInsnNode[] check = precedingInstructions(cursor, 4);
            if (check == null || !isVariable(check[0], Opcodes.ALOAD, 3)
                    || !(check[1] instanceof LdcInsnNode prefix) || !(prefix.cst instanceof String)
                    || !(check[2] instanceof MethodInsnNode startsWith)
                    || startsWith.getOpcode() != Opcodes.INVOKEVIRTUAL || startsWith.itf
                    || !"java/lang/String".equals(startsWith.owner) || !"startsWith".equals(startsWith.name)
                    || !"(Ljava/lang/String;)Z".equals(startsWith.desc)
                    || !(check[3] instanceof JumpInsnNode branch)
                    || branch.getOpcode() != (prefixCount == 0 ? Opcodes.IFEQ : Opcodes.IFNE)
                    || nextInstruction(branch.label) != (prefixCount == 0 ? tail[2] : tail[0])) {
                return null;
            }
            allowedJumps.add(branch);
            prefixCount++;
            cursor = check[0];
            AbstractInsnNode[] head = precedingInstructions(cursor, 3);
            if (head == null) {
                return null;
            }
            if (head[2] instanceof JumpInsnNode nullName && nullName.getOpcode() == Opcodes.IFNULL) {
                if (!isVariable(head[0], Opcodes.ASTORE, store.var) || !isVariable(head[1], Opcodes.ALOAD, 3)
                        || nextInstruction(nullName.label) != tail[2]) {
                    return null;
                }
                allowedJumps.add(nullName);
                if (hasForeignEntry(method, head[0], end, allowedJumps)) {
                    return null;
                }
                // One prefix also recognizes the exact inline filter emitted before PACKAGE_PREFIXES.
                return precedingInstructions(end, 4 * prefixCount + 6);
            }
        }
    }

    private AbstractInsnNode[] findLegacyWrapper(MethodNode method, AbstractInsnNode returnInstruction) {
        AbstractInsnNode[] pattern = precedingInstructions(returnInstruction, 5);
        if (pattern == null || !(pattern[0] instanceof VarInsnNode store)
                || store.getOpcode() != Opcodes.ASTORE || store.var < 8
                || !isVariable(pattern[1], Opcodes.ALOAD, 0)
                || !isVariable(pattern[2], Opcodes.ALOAD, 3)
                || !isVariable(pattern[3], Opcodes.ALOAD, store.var)
                || !isLegacyHelper(pattern[4])
                || hasForeignEntry(method, pattern[0], returnInstruction, List.of())) {
            return null;
        }
        return pattern;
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
                                    List<JumpInsnNode> allowedJumps) {
        List<LabelNode> interiorLabels = new ArrayList<>();
        for (AbstractInsnNode cursor = start.getNext(); cursor != end; cursor = cursor.getNext()) {
            if (cursor instanceof LabelNode label) {
                interiorLabels.add(label);
            }
        }
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof JumpInsnNode jump && !allowedJumps.contains(jump)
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
            if (interiorLabels.contains(block.handler) || interiorLabels.contains(block.start)
                    || interiorLabels.contains(block.end)) {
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
