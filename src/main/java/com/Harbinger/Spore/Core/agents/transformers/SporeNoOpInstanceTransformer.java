package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AnalyzerAdapter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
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
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SporeNoOpInstanceTransformer implements SelfTransformer {
    // Opt in by internal name. Registration in targetInternalNames is still required.
    private static final Set<String> CONSTRUCTOR_TARGETS = Set.of(
            "flashfur/omnimobs/entities/metapotent_flashfur/MetapotentFlashfurEventBus"
    );
    private static final Map<String, Type> WRAPPERS = Map.of(
            "java/lang/Boolean", Type.BOOLEAN_TYPE,
            "java/lang/Byte", Type.BYTE_TYPE,
            "java/lang/Character", Type.CHAR_TYPE,
            "java/lang/Short", Type.SHORT_TYPE,
            "java/lang/Integer", Type.INT_TYPE,
            "java/lang/Long", Type.LONG_TYPE,
            "java/lang/Float", Type.FLOAT_TYPE,
            "java/lang/Double", Type.DOUBLE_TYPE
    );
    private static MethodHandle constructor;
    private final Set<String> targetInternalNames;

    public SporeNoOpInstanceTransformer(String[] targetInternalNames) {
        this.targetInternalNames = normalizeTargets(targetInternalNames);
    }

    public static SelfTransformer newSelfTransformer(Collection<String> targetInternalNames) {
        return newSelfTransformer(targetInternalNames == null ? null : targetInternalNames.toArray(new String[0]));
    }

    public static synchronized SelfTransformer newSelfTransformer(String... targetInternalNames) {
        String[] normalizedNames = normalizeTargets(targetInternalNames).toArray(new String[0]);
        try {
            if (constructor == null) {
                Class<?> transformClass = BytecodeUtil.resolveHiddenClassOrSelf(
                        SporeNoOpInstanceTransformer.class, String[].class
                );
                constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                        null, transformClass, SporeNoOpInstanceTransformer.class, String[].class
                );
            }
            if (constructor != null && ClassUtil.isHiddenOrFallbackCopy(constructor.type().returnType())) {
                return (SelfTransformer) constructor.invoke((Object) normalizedNames);
            }
            LogUtil.error("Hidden SporeNoOpInstanceTransformer constructor unavailable, using ordinary instance.");
        } catch (Throwable t) {
            logFailure("create hidden instance", t);
        }
        return new SporeNoOpInstanceTransformer(normalizedNames);
    }

    private static Set<String> normalizeTargets(String[] names) {
        if (names == null || names.length == 0) return Set.of();
        Set<String> targets = new HashSet<>();
        for (String name : names) {
            if (name == null) continue;
            String normalized = normalizeName(name);
            if (!isExcluded(normalized)) targets.add(normalized);
        }
        return Set.copyOf(targets);
    }

    private static String normalizeName(String name) {
        String normalized = name.strip().replace('.', '/');
        int slash = normalized.indexOf("/0x");
        if (slash >= 0) normalized = normalized.substring(0, slash);
        int plus = normalized.indexOf("+0x");
        return plus < 0 ? normalized : normalized.substring(0, plus);
    }

    private static boolean isExcluded(String name) {
        return name.isBlank() || SporeClassFilter.isOwnInternalName(name)
                || name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("jdk/")
                || name.startsWith("sun/") || name.startsWith("com/sun/") || name.startsWith("org/objectweb/asm/");
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 10
                || classfileBuffer[0] != (byte) 0xCA || classfileBuffer[1] != (byte) 0xFE
                || classfileBuffer[2] != (byte) 0xBA || classfileBuffer[3] != (byte) 0xBE) {
            return null;
        }
        try {
            if (targetInternalNames.isEmpty()
                    || (className != null && !targetInternalNames.contains(normalizeName(className)))) {
                return null;
            }
            ClassReader reader = new ClassReader(classfileBuffer);
            String name = normalizeName(reader.getClassName());
            if ((reader.getAccess() & Opcodes.ACC_INTERFACE) != 0 || isExcluded(name)
                    || (className == null && !targetInternalNames.contains(name))) {
                return null;
            }

            boolean minimizeConstructors = CONSTRUCTOR_TARGETS.contains(name) && targetInternalNames.contains(name);
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, minimizeConstructors ? ClassReader.EXPAND_FRAMES : 0);
            // Keep metadata (including misses) local to this loader and this class definition.
            Map<String, ClassNode> hierarchy = new HashMap<>();
            boolean changed = false;
            for (MethodNode method : classNode.methods) {
                if ("<clinit>".equals(method.name)
                        || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0
                        || method.instructions == null || method.instructions.size() == 0) {
                    continue;
                }
                if ("<init>".equals(method.name)) {
                    if (minimizeConstructors && minimizeConstructor(classNode, method)) changed = true;
                    continue;
                }
                Type result = Type.getReturnType(method.desc);
                if (result.getSort() == Type.ARRAY) continue;

                Type primitive = result.getSort() == Type.OBJECT ? WRAPPERS.get(result.getInternalName()) : result;
                InsnList body;
                if (primitive != null) {
                    body = defaultReturn(result, primitive);
                } else {
                    MethodInsnNode call = findSuperCall(classNode, method, loader, hierarchy);
                    if (call == null) continue;
                    body = forwardToSuper(call);
                }
                if (matches(method.instructions, body)) continue;
                replaceBody(method, body);
                changed = true;
            }
            if (!changed) return null;

            ClassWriter writer = new SporeFrameClassWriter(loader, classNode, ClassWriter.COMPUTE_MAXS);
            classNode.accept(writer);
            byte[] transformed = writer.toByteArray();
            SporeTransformerDebugDump.rememberTransformed(
                    getClass().getName(), className == null ? classNode.name : className,
                    classNode.name, classfileBuffer, transformed
            );
            return transformed;
        } catch (Throwable t) {
            logFailure(className, t);
            return null;
        }
    }

    private boolean minimizeConstructor(ClassNode owner, MethodNode method) {
        MethodInsnNode init;
        try {
            init = findThisInitialization(owner, method);
        } catch (RuntimeException failure) {
            logFailure(owner.name + ".<init>" + method.desc, failure);
            return false;
        }

        AbstractInsnNode tail = nextInstruction(init);
        if (tail != null && tail.getOpcode() == Opcodes.RETURN && nextInstruction(tail) == null) return false;

        // The prefix keeps the same control flow, labels and frames. RETURN needs no new frame.
        InsnList instructions = method.instructions;
        while (instructions.getLast() != init) instructions.remove(instructions.getLast());
        instructions.add(new InsnNode(Opcodes.RETURN));
        clearCodeRanges(method);
        return true;
    }

    private AbstractInsnNode nextInstruction(AbstractInsnNode node) {
        do {
            node = node.getNext();
        } while (node != null && node.getOpcode() < 0);
        return node;
    }

    private MethodInsnNode findThisInitialization(ClassNode owner, MethodNode method) {
        AnalyzerAdapter analyzer = new AnalyzerAdapter(owner.name, method.access, method.name, method.desc, null);
        Set<LabelNode> targets = new HashSet<>();
        for (AbstractInsnNode insn : method.instructions) {
            int opcode = insn.getOpcode();
            if (opcode >= 0 && analyzer.stack == null) {
                throw new IllegalStateException("Unknown stack before initialization");
            }
            if (opcode == Opcodes.JSR || opcode == Opcodes.RET
                    || opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT) {
                throw new IllegalStateException("Subroutine or monitor before initialization");
            }
            if (insn instanceof FrameNode frame) {
                checkFrameLabels(method.instructions, frame, frame.local);
                checkFrameLabels(method.instructions, frame, frame.stack);
            } else if (insn instanceof JumpInsnNode jump) {
                targets.add(jump.label);
            } else if (insn instanceof TableSwitchInsnNode table) {
                targets.add(table.dflt);
                targets.addAll(table.labels);
            } else if (insn instanceof LookupSwitchInsnNode lookup) {
                targets.add(lookup.dflt);
                targets.addAll(lookup.labels);
            } else if (insn instanceof MethodInsnNode call && opcode == Opcodes.INVOKESPECIAL
                    && "<init>".equals(call.name)) {
                // Both sizes count JVM slots (including the receiver and two slots for long/double).
                int receiver = analyzer.stack.size() - (Type.getArgumentsAndReturnSizes(call.desc) >> 2);
                if (receiver < 0) throw new IllegalStateException("Missing constructor receiver");
                if (Opcodes.UNINITIALIZED_THIS.equals(analyzer.stack.get(receiver))) {
                    if (receiver != 0 || call.itf
                            || !(owner.name.equals(call.owner) || call.owner.equals(owner.superName))) {
                        throw new IllegalStateException("Unexpected initialization stack or owner");
                    }
                    checkConstructorBoundary(method, call, targets);
                    return call;
                }
            }
            // NEW objects, including instances of this class or its parent, have distinct label values.
            insn.accept(analyzer);
        }
        throw new IllegalStateException("No initialization of this found");
    }

    private void checkFrameLabels(InsnList instructions, FrameNode frame, List<Object> values) {
        // An uninitialized value in a stack map references its NEW by label.
        for (Object value : values) {
            if (value instanceof LabelNode label && instructions.indexOf(label) >= instructions.indexOf(frame)) {
                throw new IllegalStateException("Stack map refers to a later allocation");
            }
        }
    }

    private void checkConstructorBoundary(MethodNode method, MethodInsnNode init, Set<LabelNode> targets) {
        InsnList instructions = method.instructions;
        int end = instructions.indexOf(init);
        for (LabelNode target : targets) {
            AbstractInsnNode frame = target.getNext();
            while (frame instanceof LineNumberNode) frame = frame.getNext();
            if (instructions.indexOf(target) > end || !(frame instanceof FrameNode)) {
                throw new IllegalStateException("Branch bypasses initialization or lacks a stack map frame");
            }
        }
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            if (instructions.indexOf(block.start) <= end || instructions.indexOf(block.handler) <= end) {
                throw new IllegalStateException("Exception handling overlaps initialization");
            }
        }
    }

    private InsnList defaultReturn(Type result, Type primitive) {
        InsnList body = new InsnList();
        if (primitive.getSort() == Type.VOID) {
            body.add(new InsnNode(Opcodes.RETURN));
            return body;
        }
        int zero = switch (primitive.getSort()) {
            case Type.LONG -> Opcodes.LCONST_0;
            case Type.FLOAT -> Opcodes.FCONST_0;
            case Type.DOUBLE -> Opcodes.DCONST_0;
            default -> Opcodes.ICONST_0;
        };
        body.add(new InsnNode(zero));
        if (result.getSort() == Type.OBJECT) {
            body.add(new MethodInsnNode(Opcodes.INVOKESTATIC, result.getInternalName(), "valueOf",
                    Type.getMethodDescriptor(result, primitive), false));
        }
        body.add(new InsnNode(result.getOpcode(Opcodes.IRETURN)));
        return body;
    }

    private InsnList forwardToSuper(MethodInsnNode call) {
        InsnList body = new InsnList();
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        int slot = 1;
        for (Type argument : Type.getArgumentTypes(call.desc)) {
            body.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), slot));
            slot += argument.getSize();
        }
        body.add(call);
        body.add(new InsnNode(Opcodes.ARETURN));
        return body;
    }

    private boolean matches(InsnList instructions, InsnList body) {
        AbstractInsnNode actual = instructions.getFirst();
        for (AbstractInsnNode expected : body) {
            while (actual != null && actual.getOpcode() < 0) actual = actual.getNext();
            if (actual == null || actual.getOpcode() != expected.getOpcode()) return false;
            if (expected instanceof VarInsnNode load && ((VarInsnNode) actual).var != load.var) return false;
            if (expected instanceof MethodInsnNode call) {
                MethodInsnNode other = (MethodInsnNode) actual;
                if (call.itf != other.itf || !call.owner.equals(other.owner)
                        || !call.name.equals(other.name) || !call.desc.equals(other.desc)) return false;
            }
            actual = actual.getNext();
        }
        while (actual != null && actual.getOpcode() < 0) actual = actual.getNext();
        return actual == null;
    }

    private void replaceBody(MethodNode method, InsnList body) {
        method.instructions.clear();
        clearCodeRanges(method);
        method.instructions.add(body);
    }

    private void clearCodeRanges(MethodNode method) {
        if (method.tryCatchBlocks != null) method.tryCatchBlocks.clear();
        if (method.localVariables != null) method.localVariables.clear();
        if (method.visibleLocalVariableAnnotations != null) method.visibleLocalVariableAnnotations.clear();
        if (method.invisibleLocalVariableAnnotations != null) method.invisibleLocalVariableAnnotations.clear();
    }

    private MethodInsnNode findSuperCall(ClassNode current, MethodNode method, ClassLoader loader,
                                                Map<String, ClassNode> hierarchy) throws IOException {
        Set<String> visited = new HashSet<>();
        String name = current.superName;
        while (name != null && visited.add(name)) {
            ClassNode parent = tryLoadClassNodeFromLoader(loader, name, hierarchy);
            if (parent == null) return null;
            MethodNode inherited = declaration(parent, method);
            if (inherited != null && ((inherited.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                    || samePackage(normalizeName(current.name), parent.name))) {
                if ((inherited.access & Opcodes.ACC_ABSTRACT) != 0) break;
                return new MethodInsnNode(Opcodes.INVOKESPECIAL, current.superName, method.name, method.desc, false);
            }
            name = parent.superName;
        }

        // invokespecial may reference an InterfaceMethodref only from class file version 52.
        if ((current.version & 0xFFFF) < Opcodes.V1_8) return null;
        String owner = null;
        for (String direct : current.interfaces) {
            Set<String> defaults = findDefaults(direct, method, loader, hierarchy);
            if (defaults == null || defaults.size() > 1) return null;
            if (defaults.isEmpty()) continue;
            if (owner != null) return null;
            owner = direct;
        }
        return owner == null ? null : new MethodInsnNode(Opcodes.INVOKESPECIAL, owner, method.name, method.desc, true);
    }

    private MethodNode declaration(ClassNode node, MethodNode method) {
        for (MethodNode candidate : node.methods) {
            if ((candidate.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && method.name.equals(candidate.name) && method.desc.equals(candidate.desc)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean samePackage(String first, String second) {
        int slash = first.lastIndexOf('/');
        return slash == second.lastIndexOf('/') && first.regionMatches(0, second, 0, slash + 1);
    }

    private Set<String> findDefaults(String direct, MethodNode method, ClassLoader loader,
                                            Map<String, ClassNode> hierarchy) throws IOException {
        Set<String> defaults = new HashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        ArrayDeque<String> shadowed = new ArrayDeque<>();
        int declarations = 0;
        pending.add(direct);
        while (!pending.isEmpty()) {
            String name = pending.remove();
            if (!visited.add(name)) continue;
            ClassNode contract = tryLoadClassNodeFromLoader(loader, name, hierarchy);
            if (contract == null) return null;
            MethodNode declared = declaration(contract, method);
            if (declared == null) {
                pending.addAll(contract.interfaces);
                continue;
            }
            declarations++;
            if ((declared.access & Opcodes.ACC_ABSTRACT) == 0) defaults.add(name);
            shadowed.addAll(contract.interfaces);
        }
        if (declarations < 2 || defaults.isEmpty()) return defaults;

        // In a diamond, even an abstract redeclaration masks a default reached via another branch.
        visited.clear();
        while (!shadowed.isEmpty() && !defaults.isEmpty()) {
            String name = shadowed.remove();
            if (!visited.add(name)) continue;
            defaults.remove(name);
            ClassNode ancestor = tryLoadClassNodeFromLoader(loader, name, hierarchy);
            if (ancestor == null) return null;
            shadowed.addAll(ancestor.interfaces);
        }
        return defaults;
    }

    private ClassNode tryLoadClassNodeFromLoader(ClassLoader loader, String internalName,
                                                        Map<String, ClassNode> hierarchy) throws IOException {
        if (hierarchy.containsKey(internalName)) return hierarchy.get(internalName);
        String resource = internalName + ".class";
        InputStream input = loader == null ? null : loader.getResourceAsStream(resource);
        if (input == null) input = ClassLoader.getSystemResourceAsStream(resource);
        if (input == null) {
            ClassLoader own = SporeNoOpInstanceTransformer.class.getClassLoader();
            if (own != null) input = own.getResourceAsStream(resource);
        }
        ClassNode node = null;
        if (input != null) {
            try (InputStream closeable = input) {
                ClassReader reader = new ClassReader(closeable);
                if (internalName.equals(reader.getClassName())) {
                    node = new ClassNode();
                    reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
            }
        }
        hierarchy.put(internalName, node);
        return node;
    }

    private static void logFailure(String name, Throwable failure) {
        try {
            LogUtil.errorf("SporeNoOpInstanceTransformer failed for %s, %s", name, failure);
        } catch (Throwable ignored) {
            // Logging may itself be unavailable during a class load callback.
        }
    }
}
