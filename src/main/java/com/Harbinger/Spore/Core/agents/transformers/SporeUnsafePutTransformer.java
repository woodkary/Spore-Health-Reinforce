package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.asmHooks.UnsafePutHook;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Guards {@code sun.misc.Unsafe} and {@code jdk.internal.misc.Unsafe} put / volatile / ordered /
 * CAS / getAndSet writes and {@link MethodHandle} invokes made by external mod classes.
 *
 * <ul>
 *   <li>Blocks all writes to Spore mod targets ({@code isSporeModTarget}).</li>
 *   <li>When a matching width {@code getInt*}/{@code getLong*} read appears in the same method,
 *       blocks all writes to Spore wrapper targets ({@code isSporeWrapperTarget}).</li>
 *   <li>Even WITHOUT a paired read in the same method, guards all 32-bit/64-bit writes against
 *       overwriting a Spore wrapper's HotSpot object-header {@code KlassPointer}
 *       ({@code isSporeWrapperHeaderWrite}).</li>
 * </ul>
 */
public final class SporeUnsafePutTransformer implements SelfTransformer {
    private static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/IUnsafePutHook";
    private static final String UNSAFE_PUT_HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/UnsafePutHook";
    private static final String METHOD_HANDLE_OWNER = "java/lang/invoke/MethodHandle";
    private static final String[] UNSAFE_OWNERS = {"sun/misc/Unsafe", "jdk/internal/misc/Unsafe"};
    private static final String HOOK_DESC = "L" + HOOK_OWNER + ";";
    private static final String IS_TARGET_DESC = "(Ljava/lang/Object;)Z";
    private static final String IS_HEADER_WRITE_DESC = "(Ljava/lang/Object;JI)Z";
    private static final String IS_HANDLE_DESC = "(Ljava/lang/invoke/MethodHandle;)I";
    private static final int KIND_INT_32 = 1;
    private static final int KIND_LONG_64 = 2;
    private static final Class<?> TRANSFORM_CLASS =
            BytecodeUtil.resolveHiddenClassOrSelf(SporeUnsafePutTransformer.class);

    private static MethodHandle constructor;
    private static MethodHandle hiddenDefineConstructor;
    private static SelfTransformer registeredTransformer;
    private static boolean jvmtiInstalled;

    private final boolean hiddenDefineMode;

    public SporeUnsafePutTransformer() {
        this(false);
    }

    public SporeUnsafePutTransformer(boolean hiddenDefineMode) {
        this.hiddenDefineMode = hiddenDefineMode;
    }

    public static SelfTransformer newSelfTransformer() {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor, TRANSFORM_CLASS, SporeUnsafePutTransformer.class
        );
        if (constructor != null) {
            try {
                return (SelfTransformer) constructor.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to init hidden SporeUnsafePutTransformer, %s", t.getMessage());
                LogUtil.printStackTrace(t);
            }
        }
        return new SporeUnsafePutTransformer(false);
    }

    public static SelfTransformer newHiddenDefineSelfTransformer() {
        if (hiddenDefineConstructor == null && TRANSFORM_CLASS != null) {
            try {
                hiddenDefineConstructor = ClassUtil.getLookup().findConstructor(
                        TRANSFORM_CLASS, MethodType.methodType(void.class, boolean.class));
            } catch (Throwable ignored) {
            }
        }
        if (hiddenDefineConstructor != null) {
            try {
                return (SelfTransformer) hiddenDefineConstructor.invoke(true);
            } catch (Throwable ignored) {
            }
        }
        return new SporeUnsafePutTransformer(true);
    }

    public static synchronized void install() {
        IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
        if (jvmti == null) {
            return;
        }
        if (!jvmtiInstalled) {
            if (registeredTransformer == null) {
                registeredTransformer = newSelfTransformer();
            }
            jvmti.addTransformer(SporeUnsafePutTransformer.class, registeredTransformer);
            jvmtiInstalled = jvmti.isTransformerHookInstalled();
        }
        if (jvmtiInstalled) {
            retransformEarlyHighRiskClasses(jvmti);
        }
    }

    private static void retransformEarlyHighRiskClasses(IJVNTIPointer jvmti) {
        if (!jvmti.hasExactClassReferences() || !jvmti.isRetransformClassesSupported()) {
            return;
        }
        try {
            Class<?>[] loaded = jvmti.getAllLoadedClasses();
            if (loaded == null || loaded.length == 0) {
                return;
            }
            List<Class<?>> targets = new ArrayList<>();
            for (Class<?> clazz : loaded) {
                if (clazz == null || clazz.isInterface() || clazz.isArray() || clazz.isPrimitive()) {
                    continue;
                }
                String name = clazz.getName();
                if (name == null) {
                    continue;
                }
                if ((name.startsWith("apphhzp.") || name.startsWith("net.apphhzp."))
                        && jvmti.isModifiableClass(clazz)) {
                    targets.add(clazz);
                }
            }
            if (!targets.isEmpty()) {
                jvmti.retransformClasses(targets.toArray(new Class<?>[0]));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length == 0) return null;
        String normalized = className == null ? null : className.replace('/', '.');
        if (normalized != null && !isBadModNameCopy(normalized)) return null;
        if (normalized != null && shouldSkip(normalized)) return null;
        try {
            ClassNode node = new ClassNode();
            new ClassReader(classfileBuffer).accept(node, ClassReader.EXPAND_FRAMES);
            String effective = (node.name == null ? normalized : node.name.replace('/', '.'));
            if (effective == null || !isBadModNameCopy(effective) || shouldSkip(effective)) return null;
            boolean modified = false;
            for (MethodNode method : node.methods) {
                if (method == null || method.instructions == null
                        || (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
                // Presence anywhere in this method is sufficient, including reads after a write.
                int wrapperReads = 0;
                for (AbstractInsnNode insn : method.instructions) {
                    if (insn instanceof MethodInsnNode call) wrapperReads |= wrapperReadKind(call);
                }
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                    AbstractInsnNode next = insn.getNext();
                    if (insn instanceof MethodInsnNode call) {
                        int writeKind = wrapperWriteKind(call);
                        boolean pairedRead = (wrapperReads & writeKind) != 0;
                        int writeWidth = writeWidthBytes(writeKind);
                        if (isUnsafePut(call)) {
                            modified |= patchUnsafePut(method, call, pairedRead, writeWidth);
                        } else if (isUnsafeCasOrSwap(call, writeKind)) {
                            modified |= patchUnsafeCasOrSwap(method, call, pairedRead, writeWidth);
                        } else if (isMethodHandleInvoke(call)) {
                            modified |= patchMethodHandleInvoke(method, call);
                        }
                    }
                    insn = next;
                }
            }
            if (!modified) return null;
            ClassWriter writer = new SporeFrameClassWriter(loader, node,
                    ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] transformed = writer.toByteArray();
            SporeTransformerDebugDump.rememberTransformed(getClass().getName(), className, node.name,
                    classfileBuffer, transformed);
            return transformed;
        } catch (Throwable t) {
            LogUtil.errorf("failed to transform Unsafe put call sites of %s, %s", className, t.getMessage());
            return null;
        }
    }

    private boolean patchUnsafePut(MethodNode method,
                                   MethodInsnNode call,
                                   boolean protectWrapper,
                                   int headerWriteWidth) {
        Type[] args = Type.getArgumentTypes(call.desc);
        if (args.length == 0 || !isExactObject(args[0]) || Type.getReturnType(call.desc).getSort() != Type.VOID) {
            return false;
        }
        boolean guardHeader = !protectWrapper && headerWriteWidth > 0 && args.length >= 2 && args[1].getSort() == Type.LONG;
        if (protectWrapper && hasWrapperGuard(call, args)) return false;
        if (guardHeader && hasHeaderWrapperGuard(call, args)) return false;
        if (!protectWrapper && !guardHeader && hasModTargetGuard(call, args)) return false;

        int[] locals = allocateLocals(method, args, true);
        InsnList code = new InsnList();
        storeStack(code, args, locals, locals[args.length]);
        LabelNode invoke = new LabelNode(), done = new LabelNode();
        if (protectWrapper || guardHeader) {
            // Arguments have already been evaluated; a null receiver must still throw at the call.
            code.add(new VarInsnNode(Opcodes.ALOAD, locals[args.length]));
            code.add(new JumpInsnNode(Opcodes.IFNULL, invoke));
            LabelNode wrapperCheck = new LabelNode();
            addTargetCheck(code, locals[0], wrapperCheck);
            code.add(new JumpInsnNode(Opcodes.GOTO, done));
            code.add(wrapperCheck);
            code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
            code.add(new VarInsnNode(Opcodes.ALOAD, locals[0]));
            if (protectWrapper) {
                code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                        "isSporeWrapperTarget", IS_TARGET_DESC, true));
            } else {
                code.add(new VarInsnNode(Opcodes.LLOAD, locals[1]));
                code.add(pushInt(headerWriteWidth));
                code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                        "isSporeWrapperHeaderWrite", IS_HEADER_WRITE_DESC, true));
            }
            code.add(new JumpInsnNode(Opcodes.IFNE, done));
        } else {
            addTargetCheck(code, locals[0], invoke);
            code.add(new JumpInsnNode(Opcodes.GOTO, done));
        }
        code.add(invoke);
        loadCall(code, locals, args, locals[args.length]);
        code.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
        code.add(done);
        method.instructions.insertBefore(call, code);
        method.instructions.remove(call);
        return true;
    }

    private boolean patchUnsafeCasOrSwap(MethodNode method,
                                         MethodInsnNode call,
                                         boolean protectWrapper,
                                         int headerWriteWidth) {
        Type[] args = Type.getArgumentTypes(call.desc);
        Type ret = Type.getReturnType(call.desc);
        int retSort = ret.getSort();
        if (args.length < 3 || !isExactObject(args[0]) || args[1].getSort() != Type.LONG) {
            return false;
        }
        if (retSort != Type.BOOLEAN && retSort != Type.INT && retSort != Type.LONG) {
            return false;
        }
        if (protectWrapper && hasWrapperGuard(call, args)) return false;
        if (!protectWrapper && hasHeaderWrapperGuard(call, args)) return false;

        int[] locals = allocateLocals(method, args, true);
        InsnList code = new InsnList();
        storeStack(code, args, locals, locals[args.length]);
        LabelNode invoke = new LabelNode(), blocked = new LabelNode(), done = new LabelNode();

        code.add(new VarInsnNode(Opcodes.ALOAD, locals[args.length]));
        code.add(new JumpInsnNode(Opcodes.IFNULL, invoke));
        LabelNode wrapperCheck = new LabelNode();
        addTargetCheck(code, locals[0], wrapperCheck);
        code.add(new JumpInsnNode(Opcodes.GOTO, blocked));
        code.add(wrapperCheck);
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
        code.add(new VarInsnNode(Opcodes.ALOAD, locals[0]));
        if (protectWrapper) {
            code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                    "isSporeWrapperTarget", IS_TARGET_DESC, true));
        } else {
            code.add(new VarInsnNode(Opcodes.LLOAD, locals[1]));
            code.add(pushInt(headerWriteWidth));
            code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                    "isSporeWrapperHeaderWrite", IS_HEADER_WRITE_DESC, true));
        }
        code.add(new JumpInsnNode(Opcodes.IFNE, blocked));

        code.add(invoke);
        loadCall(code, locals, args, locals[args.length]);
        code.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
        code.add(new JumpInsnNode(Opcodes.GOTO, done));

        code.add(blocked);
        if (retSort == Type.LONG) {
            code.add(new InsnNode(Opcodes.LCONST_0));
        } else {
            code.add(new InsnNode(Opcodes.ICONST_0));
        }
        code.add(done);

        method.instructions.insertBefore(call, code);
        method.instructions.remove(call);
        return true;
    }

    private int wrapperReadKind(MethodInsnNode call) {
        if (call.getOpcode() != Opcodes.INVOKEVIRTUAL || !isUnsafeOwner(call.owner)) return 0;
        return switch (call.name + call.desc) {
            case "getInt(Ljava/lang/Object;J)I",
                 "getIntVolatile(Ljava/lang/Object;J)I",
                 "getIntAcquire(Ljava/lang/Object;J)I",
                 "getIntOpaque(Ljava/lang/Object;J)I" -> KIND_INT_32;
            case "getLong(Ljava/lang/Object;J)J",
                 "getLongVolatile(Ljava/lang/Object;J)J",
                 "getLongAcquire(Ljava/lang/Object;J)J",
                 "getLongOpaque(Ljava/lang/Object;J)J" -> KIND_LONG_64;
            default -> 0;
        };
    }

    private int wrapperWriteKind(MethodInsnNode call) {
        if (call.getOpcode() != Opcodes.INVOKEVIRTUAL || !isUnsafeOwner(call.owner)) return 0;
        return switch (call.name + call.desc) {
            case "putInt(Ljava/lang/Object;JI)V",
                 "putIntVolatile(Ljava/lang/Object;JI)V",
                 "putIntRelease(Ljava/lang/Object;JI)V",
                 "putIntOpaque(Ljava/lang/Object;JI)V",
                 "putOrderedInt(Ljava/lang/Object;JI)V",
                 "compareAndSwapInt(Ljava/lang/Object;JII)Z",
                 "compareAndSetInt(Ljava/lang/Object;JII)Z",
                 "weakCompareAndSetInt(Ljava/lang/Object;JII)Z",
                 "getAndSetInt(Ljava/lang/Object;JI)I" -> KIND_INT_32;
            case "putLong(Ljava/lang/Object;JJ)V",
                 "putLongVolatile(Ljava/lang/Object;JJ)V",
                 "putLongRelease(Ljava/lang/Object;JJ)V",
                 "putLongOpaque(Ljava/lang/Object;JJ)V",
                 "putOrderedLong(Ljava/lang/Object;JJ)V",
                 "compareAndSwapLong(Ljava/lang/Object;JJJ)Z",
                 "compareAndSetLong(Ljava/lang/Object;JJJ)Z",
                 "weakCompareAndSetLong(Ljava/lang/Object;JJJ)Z",
                 "getAndSetLong(Ljava/lang/Object;JJ)J" -> KIND_LONG_64;
            default -> 0;
        };
    }

    private static int writeWidthBytes(int writeKind) {
        if (writeKind == KIND_INT_32) return 4;
        if (writeKind == KIND_LONG_64) return 8;
        return 0;
    }

    private boolean hasWrapperGuard(MethodInsnNode call, Type[] args) {
        AbstractInsnNode cursor = matchReloadPrefix(call, args);
        if (cursor == null) return false;
        int targetLocal = extractLoadedLocal(call, args, 0);
        if (!(cursor instanceof JumpInsnNode branch) || branch.getOpcode() != Opcodes.IFNE) return false;
        if (!branchTargetsAfterCall(call, branch)) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof MethodInsnNode hook) || hook.getOpcode() != Opcodes.INVOKEINTERFACE
                || !HOOK_OWNER.equals(hook.owner) || !"isSporeWrapperTarget".equals(hook.name)
                || !IS_TARGET_DESC.equals(hook.desc)) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof VarInsnNode target) || target.getOpcode() != Opcodes.ALOAD
                || target.var != targetLocal) return false;
        cursor = previousInstruction(cursor);
        return cursor instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
                && UNSAFE_PUT_HOOK_OWNER.equals(field.owner) && "INSTANCE".equals(field.name)
                && HOOK_DESC.equals(field.desc);
    }

    private boolean hasHeaderWrapperGuard(MethodInsnNode call, Type[] args) {
        AbstractInsnNode cursor = matchReloadPrefix(call, args);
        if (cursor == null) return false;
        int targetLocal = extractLoadedLocal(call, args, 0);
        int offsetLocal = extractLoadedLocal(call, args, 1);
        if (!(cursor instanceof JumpInsnNode branch) || branch.getOpcode() != Opcodes.IFNE) return false;
        if (!branchTargetsAfterCall(call, branch)) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof MethodInsnNode hook) || hook.getOpcode() != Opcodes.INVOKEINTERFACE
                || !HOOK_OWNER.equals(hook.owner) || !"isSporeWrapperHeaderWrite".equals(hook.name)
                || !IS_HEADER_WRITE_DESC.equals(hook.desc)) return false;
        cursor = previousInstruction(cursor); // width int const
        if (cursor == null) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof VarInsnNode offLoad) || offLoad.getOpcode() != Opcodes.LLOAD
                || offLoad.var != offsetLocal) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof VarInsnNode target) || target.getOpcode() != Opcodes.ALOAD
                || target.var != targetLocal) return false;
        cursor = previousInstruction(cursor);
        return cursor instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
                && UNSAFE_PUT_HOOK_OWNER.equals(field.owner) && "INSTANCE".equals(field.name)
                && HOOK_DESC.equals(field.desc);
    }

    private boolean hasModTargetGuard(MethodInsnNode call, Type[] args) {
        AbstractInsnNode cursor = matchReloadPrefix(call, args);
        if (cursor == null) return false;
        if (!(cursor instanceof JumpInsnNode gotoDone) || gotoDone.getOpcode() != Opcodes.GOTO) return false;
        if (!branchTargetsAfterCall(call, gotoDone)) return false;
        cursor = previousInstruction(cursor);
        if (!(cursor instanceof JumpInsnNode ifeqInvoke) || ifeqInvoke.getOpcode() != Opcodes.IFEQ) return false;
        cursor = previousInstruction(cursor);
        return cursor instanceof MethodInsnNode hook && hook.getOpcode() == Opcodes.INVOKEINTERFACE
                && HOOK_OWNER.equals(hook.owner) && "isSporeModTarget".equals(hook.name)
                && IS_TARGET_DESC.equals(hook.desc);
    }

    private AbstractInsnNode matchReloadPrefix(MethodInsnNode call, Type[] args) {
        AbstractInsnNode cursor = previousInstruction(call);
        for (int i = args.length - 1; i >= 0; i--) {
            if (!(cursor instanceof VarInsnNode load) || load.getOpcode() != loadOpcode(args[i])) return null;
            cursor = previousInstruction(cursor);
        }
        if (!(cursor instanceof VarInsnNode receiver) || receiver.getOpcode() != Opcodes.ALOAD) return null;
        return previousInstruction(cursor);
    }

    private int extractLoadedLocal(MethodInsnNode call, Type[] args, int argIndex) {
        AbstractInsnNode cursor = previousInstruction(call);
        for (int i = args.length - 1; i >= 0; i--) {
            if (i == argIndex && cursor instanceof VarInsnNode load) {
                return load.var;
            }
            cursor = previousInstruction(cursor);
        }
        return -1;
    }

    private boolean branchTargetsAfterCall(MethodInsnNode call, JumpInsnNode branch) {
        AbstractInsnNode afterCall = call.getNext();
        while (afterCall != null && afterCall.getOpcode() < 0) {
            if (afterCall == branch.label) return true;
            afterCall = afterCall.getNext();
        }
        // For CAS/swap, `GOTO done` sits immediately after call, followed by `blocked:` label.
        if (afterCall instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO) {
            AbstractInsnNode afterGoto = jump.getNext();
            while (afterGoto != null && afterGoto.getOpcode() < 0) {
                if (afterGoto == branch.label) return true;
                afterGoto = afterGoto.getNext();
            }
        }
        return false;
    }

    private AbstractInsnNode previousInstruction(AbstractInsnNode insn) {
        AbstractInsnNode previous = insn.getPrevious();
        while (previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
        return previous;
    }

    private boolean patchMethodHandleInvoke(MethodNode method, MethodInsnNode call) {
        Type[] args = Type.getArgumentTypes(call.desc);
        Type ret = Type.getReturnType(call.desc);
        int retSort = ret.getSort();
        if ((retSort != Type.VOID && retSort != Type.BOOLEAN) || args.length == 0) return false;
        boolean directShape = args.length > 1 && isReference(args[1]);
        boolean boundShape = isReference(args[0]);
        if (!directShape && !boundShape) return false;
        if (hasMethodHandleGuard(call, args)) return false;

        int[] locals = allocateLocals(method, args, true);
        int typeLocal = method.maxLocals++;
        InsnList code = new InsnList();
        storeStack(code, args, locals, locals[args.length]);
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
        code.add(new VarInsnNode(Opcodes.ALOAD, locals[args.length]));
        code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                "isUnsafeRelatedMethodHandle", IS_HANDLE_DESC, true));
        code.add(new VarInsnNode(Opcodes.ISTORE, typeLocal));
        LabelNode direct = new LabelNode(), bound = new LabelNode(), invoke = new LabelNode();
        LabelNode blocked = new LabelNode(), done = new LabelNode();
        if (directShape) {
            code.add(new VarInsnNode(Opcodes.ILOAD, typeLocal));
            code.add(new InsnNode(Opcodes.ICONST_0));
            code.add(new JumpInsnNode(Opcodes.IF_ICMPEQ, direct));
        }
        if (boundShape) {
            code.add(new VarInsnNode(Opcodes.ILOAD, typeLocal));
            code.add(new InsnNode(Opcodes.ICONST_1));
            code.add(new JumpInsnNode(Opcodes.IF_ICMPEQ, bound));
        }
        code.add(new JumpInsnNode(Opcodes.GOTO, invoke));
        if (directShape) {
            int offsetIdx = (args.length > 2 && args[2].getSort() == Type.LONG) ? 2 : -1;
            addHandleTargetCheck(code, locals, 1, offsetIdx, direct, invoke, blocked);
        }
        if (boundShape) {
            int offsetIdx = (args.length > 1 && args[1].getSort() == Type.LONG) ? 1 : -1;
            addHandleTargetCheck(code, locals, 0, offsetIdx, bound, invoke, blocked);
        }
        code.add(invoke);
        loadCall(code, locals, args, locals[args.length]);
        code.add(new MethodInsnNode(call.getOpcode(), call.owner, call.name, call.desc, call.itf));
        if (retSort == Type.BOOLEAN) {
            code.add(new JumpInsnNode(Opcodes.GOTO, done));
            code.add(blocked);
            code.add(new InsnNode(Opcodes.ICONST_0));
            code.add(done);
        } else {
            code.add(blocked);
            code.add(done);
        }
        method.instructions.insertBefore(call, code);
        method.instructions.remove(call);
        return true;
    }

    private boolean hasMethodHandleGuard(MethodInsnNode call, Type[] args) {
        AbstractInsnNode cursor = matchReloadPrefix(call, args);
        if (cursor == null) return false;
        int steps = 0;
        while (cursor != null && steps < 20) {
            if (cursor instanceof MethodInsnNode hook && hook.getOpcode() == Opcodes.INVOKEINTERFACE
                    && HOOK_OWNER.equals(hook.owner)
                    && "isUnsafeRelatedMethodHandle".equals(hook.name)) {
                return true;
            }
            cursor = previousInstruction(cursor);
            steps++;
        }
        return false;
    }

    private void addHandleTargetCheck(InsnList code,
                                      int[] locals,
                                      int targetIndex,
                                      int offsetIndex,
                                      LabelNode entry,
                                      LabelNode invoke,
                                      LabelNode blocked) {
        code.add(entry);
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
        code.add(new VarInsnNode(Opcodes.ALOAD, locals[targetIndex]));
        code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER, "isSporeModTarget", IS_TARGET_DESC, true));
        code.add(new JumpInsnNode(Opcodes.IFNE, blocked));
        if (offsetIndex >= 0) {
            code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
            code.add(new VarInsnNode(Opcodes.ALOAD, locals[targetIndex]));
            code.add(new VarInsnNode(Opcodes.LLOAD, locals[offsetIndex]));
            code.add(pushInt(8));
            code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER,
                    "isSporeWrapperHeaderWrite", IS_HEADER_WRITE_DESC, true));
            code.add(new JumpInsnNode(Opcodes.IFNE, blocked));
        }
        code.add(new JumpInsnNode(Opcodes.GOTO, invoke));
    }

    private void addTargetCheck(InsnList code, int targetLocal, LabelNode invoke) {
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, UNSAFE_PUT_HOOK_OWNER, "INSTANCE", HOOK_DESC));
        code.add(new VarInsnNode(Opcodes.ALOAD, targetLocal));
        code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_OWNER, "isSporeModTarget", IS_TARGET_DESC, true));
        code.add(new JumpInsnNode(Opcodes.IFEQ, invoke));
    }

    private static AbstractInsnNode pushInt(int value) {
        return switch (value) {
            case 4 -> new InsnNode(Opcodes.ICONST_4);
            case 8 -> new IntInsnNode(Opcodes.BIPUSH, 8);
            default -> new IntInsnNode(Opcodes.BIPUSH, value);
        };
    }

    private int[] allocateLocals(MethodNode method, Type[] args, boolean withReceiver) {
        int[] locals = new int[args.length + 1];
        int next = method.maxLocals;
        for (int i = args.length - 1; i >= 0; i--) {
            locals[i] = next;
            next += args[i].getSize();
        }
        locals[args.length] = next;
        method.maxLocals = next + 1;
        return locals;
    }

    private void storeStack(InsnList code, Type[] args, int[] locals, int receiverLocal) {
        for (int i = args.length - 1; i >= 0; i--) code.add(new VarInsnNode(storeOpcode(args[i]), locals[i]));
        code.add(new VarInsnNode(Opcodes.ASTORE, receiverLocal));
    }

    private void loadCall(InsnList code, int[] locals, Type[] args, int receiverLocal) {
        code.add(new VarInsnNode(Opcodes.ALOAD, receiverLocal));
        for (int i = 0; i < args.length; i++) code.add(new VarInsnNode(loadOpcode(args[i]), locals[i]));
    }

    private int storeOpcode(Type t) {
        return t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY ? Opcodes.ASTORE : t.getOpcode(Opcodes.ISTORE);
    }

    private int loadOpcode(Type t) {
        return t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY ? Opcodes.ALOAD : t.getOpcode(Opcodes.ILOAD);
    }

    private boolean isExactObject(Type t) {
        return t.getSort() == Type.OBJECT && "java/lang/Object".equals(t.getInternalName());
    }

    private boolean isReference(Type t) {
        return t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY;
    }

    private boolean isUnsafePut(MethodInsnNode c) {
        if (!isUnsafeOwner(c.owner) || c.getOpcode() != Opcodes.INVOKEVIRTUAL || !c.name.startsWith("put"))
            return false;
        Type[] args = Type.getArgumentTypes(c.desc);
        return args.length > 0 && isExactObject(args[0]);
    }

    private boolean isUnsafeCasOrSwap(MethodInsnNode c, int writeKind) {
        return writeKind != 0 && !c.name.startsWith("put");
    }

    private boolean isMethodHandleInvoke(MethodInsnNode c) {
        return c.getOpcode() == Opcodes.INVOKEVIRTUAL
                && METHOD_HANDLE_OWNER.equals(c.owner)
                && ("invoke".equals(c.name) || "invokeExact".equals(c.name));
    }

    private boolean isUnsafeOwner(String owner) {
        for (String s : UNSAFE_OWNERS) if (s.equals(owner)) return true;
        return false;
    }

    private boolean shouldSkip(String name) {
        return name.equals(SporeUnsafePutTransformer.class.getName()) || name.equals(UnsafePutHook.class.getName()) || name.equals("com.Harbinger.Spore.Core.asmHooks.IUnsafePutHook");
    }

    private boolean isBadModNameCopy(String name) {
        return hiddenDefineMode
                ? SporeClassFilter.isInspectableHiddenDefineName(name)
                : SporeClassFilter.isBadModNamePure(name);
    }
}
