package com.Harbinger.Spore.Core.utils.transformation.plugins;

import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Shared, pure-ASM call-site rewriter invoked by both the hidden
 * {@link SporeLifeCycleCallSitePlugin} (BEFORE &amp; AFTER phases) and runtime hidden-class
 * definition transformers. Keeps zero Minecraft class linkage so it is safe in MC-BOOTSTRAP.
 */
public final class LifeCycleCallSiteRewriter {
    private static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/EntityHeealuthManager";
    private static final String HOOK_INTERFACE = "com/Harbinger/Spore/Core/asmHooks/IEntityHealth";
    private static final String HOOK_INSTANCE_DESC = "L" + HOOK_INTERFACE + ";";

    private LifeCycleCallSiteRewriter() {
    }

    public static boolean rewriteClassNode(ClassNode classNode, ClassLoader fallbackLoader) {
        if (classNode == null || classNode.name == null) {
            return false;
        }
        SuperNameCache.INSTANCE.put(classNode.name, classNode.superName, classNode.interfaces);
        if (SporeClassFilter.isOwnInternalName(classNode.name)) {
            return false;
        }

        boolean modified = false;
        if (classNode.methods == null) {
            return false;
        }
        for (MethodNode method : classNode.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            if (rewriteMethod(classNode, method, fallbackLoader)) {
                modified = true;
            }
        }
        return modified;
    }

    private static boolean rewriteMethod(ClassNode ownerClass, MethodNode method, ClassLoader fallbackLoader) {
        boolean modified = false;
        boolean inConstructor = "<init>".equals(method.name);
        boolean seenSuperInit = !inConstructor;

        for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null; ) {
            AbstractInsnNode next = instruction.getNext();
            if (inConstructor && !seenSuperInit && instruction instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESPECIAL
                    && "<init>".equals(call.name)
                    && (call.owner.equals(ownerClass.superName) || call.owner.equals(ownerClass.name))) {
                seenSuperInit = true;
            }

            if (instruction instanceof MethodInsnNode call) {
                LifeCycleCallSiteHookSpec hook = LifeCycleCallSiteHookResolver.resolveCallSite(
                        ownerClass.name,
                        call,
                        fallbackLoader
                );
                if (hook != null
                        && !shouldSkipIgnoredObjectResult(call, hook)
                        && !isAlreadyWrapped(call, hook)) {
                    wrapCallSite(method, call, hook);
                    modified = true;
                }
            } else if (instruction instanceof InvokeDynamicInsnNode indy) {
                LifeCycleCallSiteHookResolver.LambdaWrapSpec lambdaSpec =
                        LifeCycleCallSiteHookResolver.resolveLambdaWrap(indy);
                if (lambdaSpec != null
                        && (!lambdaSpec.boundEntityCapture() || seenSuperInit)
                        && !isLambdaAlreadyWrapped(indy, lambdaSpec)) {
                    wrapLambdaSite(method, indy, lambdaSpec);
                    modified = true;
                }
            }
            instruction = next;
        }
        return modified;
    }

    private static void wrapCallSite(MethodNode method, MethodInsnNode call, LifeCycleCallSiteHookSpec hook) {
        Type[] argumentTypes = Type.getArgumentTypes(call.desc);
        Type returnType = Type.getReturnType(call.desc);
        int nextLocal = safeNextLocal(method);

        int ownerLocal = -1;
        if (!hook.isStaticCall()) {
            ownerLocal = nextLocal++;
        }
        int[] argumentLocals = new int[argumentTypes.length];
        for (int i = 0; i < argumentTypes.length; i++) {
            argumentLocals[i] = nextLocal;
            nextLocal += argumentTypes[i].getSize();
        }
        int resultLocal = nextLocal;
        nextLocal += returnType.getSize();
        method.maxLocals = nextLocal;

        InsnList before = new InsnList();
        for (int i = argumentTypes.length - 1; i >= 0; i--) {
            before.add(new VarInsnNode(argumentTypes[i].getOpcode(Opcodes.ISTORE), argumentLocals[i]));
        }
        if (!hook.isStaticCall()) {
            before.add(new VarInsnNode(Opcodes.ASTORE, ownerLocal));
            before.add(new VarInsnNode(Opcodes.ALOAD, ownerLocal));
        }
        for (int i = 0; i < argumentTypes.length; i++) {
            before.add(new VarInsnNode(argumentTypes[i].getOpcode(Opcodes.ILOAD), argumentLocals[i]));
        }
        method.instructions.insertBefore(call, before);

        int entityLocal = hook.isStaticCall() ? argumentLocals[hook.entityArgumentIndex()] : ownerLocal;

        InsnList after = new InsnList();
        after.add(new VarInsnNode(returnType.getOpcode(Opcodes.ISTORE), resultLocal));
        after.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                HOOK_OWNER,
                "INSTANCE",
                HOOK_INSTANCE_DESC
        ));
        if (hook.resultFirstObjectHook()) {
            after.add(new VarInsnNode(returnType.getOpcode(Opcodes.ILOAD), resultLocal));
            after.add(new VarInsnNode(Opcodes.ALOAD, entityLocal));
        } else {
            after.add(new VarInsnNode(Opcodes.ALOAD, entityLocal));
            after.add(new VarInsnNode(returnType.getOpcode(Opcodes.ILOAD), resultLocal));
        }
        if (hook.declaredReturnType() != null) {
            after.add(new LdcInsnNode(hook.declaredReturnType()));
        }
        after.add(new MethodInsnNode(
                Opcodes.INVOKEINTERFACE,
                HOOK_INTERFACE,
                hook.hookMethodName(),
                hook.hookMethodDescriptor(),
                true
        ));
        if (hook.needsCheckCast()) {
            after.add(new TypeInsnNode(Opcodes.CHECKCAST, hook.declaredReturnType().getInternalName()));
        }
        method.instructions.insert(call, after);
    }

    private static void wrapLambdaSite(MethodNode method,
                                       InvokeDynamicInsnNode indy,
                                       LifeCycleCallSiteHookResolver.LambdaWrapSpec spec) {
        if (spec.boundEntityCapture()) {
            method.instructions.insertBefore(indy, new InsnNode(Opcodes.DUP));
        }
        InsnList after = new InsnList();
        after.add(pushInt(spec.kind()));
        after.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                LifeCycleCallSiteHookResolver.LAMBDA_ADAPTER_OWNER,
                spec.adapterMethodName(),
                spec.adapterMethodDesc(),
                false
        ));
        method.instructions.insert(indy, after);
    }

    private static AbstractInsnNode pushInt(int value) {
        return switch (value) {
            case 0 -> new InsnNode(Opcodes.ICONST_0);
            case 1 -> new InsnNode(Opcodes.ICONST_1);
            case 2 -> new InsnNode(Opcodes.ICONST_2);
            case 3 -> new InsnNode(Opcodes.ICONST_3);
            case 4 -> new InsnNode(Opcodes.ICONST_4);
            case 5 -> new InsnNode(Opcodes.ICONST_5);
            default -> new IntInsnNode(Opcodes.BIPUSH, value);
        };
    }

    private static int readIntConstant(AbstractInsnNode insn) {
        if (insn == null) {
            return Integer.MIN_VALUE;
        }
        int op = insn.getOpcode();
        if (op >= Opcodes.ICONST_0 && op <= Opcodes.ICONST_5) {
            return op - Opcodes.ICONST_0;
        }
        if (insn instanceof IntInsnNode intInsn && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)) {
            return intInsn.operand;
        }
        return Integer.MIN_VALUE;
    }

    private static boolean isLambdaAlreadyWrapped(InvokeDynamicInsnNode indy,
                                                  LifeCycleCallSiteHookResolver.LambdaWrapSpec spec) {
        AbstractInsnNode cursor = nextInstruction(indy);
        if (readIntConstant(cursor) != spec.kind()) {
            return false;
        }
        cursor = nextInstruction(cursor);
        return cursor instanceof MethodInsnNode adapterCall
                && adapterCall.getOpcode() == Opcodes.INVOKESTATIC
                && LifeCycleCallSiteHookResolver.LAMBDA_ADAPTER_OWNER.equals(adapterCall.owner)
                && spec.adapterMethodName().equals(adapterCall.name)
                && spec.adapterMethodDesc().equals(adapterCall.desc);
    }

    private static boolean shouldSkipIgnoredObjectResult(MethodInsnNode call, LifeCycleCallSiteHookSpec hook) {
        if (hook.declaredReturnType() == null) {
            return false;
        }
        AbstractInsnNode next = nextInstruction(call);
        return next != null && next.getOpcode() == Opcodes.POP;
    }

    private static int safeNextLocal(MethodNode method) {
        int locals = Math.max(method.maxLocals, minimumLocals(method));
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                int op = varInsn.getOpcode();
                int width = (op == Opcodes.LLOAD || op == Opcodes.DLOAD
                        || op == Opcodes.LSTORE || op == Opcodes.DSTORE) ? 2 : 1;
                locals = Math.max(locals, varInsn.var + width);
            } else if (insn instanceof IincInsnNode iinc) {
                locals = Math.max(locals, iinc.var + 1);
            }
        }
        return locals;
    }

    private static int minimumLocals(MethodNode method) {
        int locals = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type argumentType : Type.getArgumentTypes(method.desc)) {
            locals += argumentType.getSize();
        }
        return locals;
    }

    private static boolean isAlreadyWrapped(MethodInsnNode call, LifeCycleCallSiteHookSpec hook) {
        Type returnType = Type.getReturnType(call.desc);
        AbstractInsnNode cursor = nextInstruction(call);
        if (!(cursor instanceof VarInsnNode resultStore)
                || resultStore.getOpcode() != returnType.getOpcode(Opcodes.ISTORE)) {
            return false;
        }

        cursor = nextInstruction(cursor);
        if (!(cursor instanceof FieldInsnNode instanceRead)
                || instanceRead.getOpcode() != Opcodes.GETSTATIC
                || !HOOK_OWNER.equals(instanceRead.owner)
                || !"INSTANCE".equals(instanceRead.name)
                || !HOOK_INSTANCE_DESC.equals(instanceRead.desc)) {
            return false;
        }

        AbstractInsnNode firstLoad = nextInstruction(cursor);
        AbstractInsnNode secondLoad = firstLoad == null ? null : nextInstruction(firstLoad);
        if (!(firstLoad instanceof VarInsnNode v1) || !(secondLoad instanceof VarInsnNode v2)) {
            return false;
        }
        int expectedResultLoad = returnType.getOpcode(Opcodes.ILOAD);
        boolean matchesEntityFirst = v1.getOpcode() == Opcodes.ALOAD
                && v2.getOpcode() == expectedResultLoad
                && v2.var == resultStore.var;
        boolean matchesResultFirst = v1.getOpcode() == expectedResultLoad
                && v1.var == resultStore.var
                && v2.getOpcode() == Opcodes.ALOAD;
        if (!matchesEntityFirst && !matchesResultFirst) {
            return false;
        }

        cursor = nextInstruction(secondLoad);
        if (hook.declaredReturnType() != null) {
            if (!(cursor instanceof LdcInsnNode declaredTypeLoad)
                    || !hook.declaredReturnType().equals(declaredTypeLoad.cst)) {
                return false;
            }
            cursor = nextInstruction(cursor);
        }
        if (!(cursor instanceof MethodInsnNode hookCall)
                || hookCall.getOpcode() != Opcodes.INVOKEINTERFACE
                || !HOOK_INTERFACE.equals(hookCall.owner)
                || !hook.hookMethodName().equals(hookCall.name)) {
            return false;
        }
        if (!hook.needsCheckCast()) {
            return true;
        }
        cursor = nextInstruction(cursor);
        return cursor instanceof TypeInsnNode checkCast
                && checkCast.getOpcode() == Opcodes.CHECKCAST
                && hook.declaredReturnType().getInternalName().equals(checkCast.desc);
    }

    private static AbstractInsnNode nextInstruction(AbstractInsnNode instruction) {
        AbstractInsnNode cursor = instruction.getNext();
        while (cursor != null && cursor.getOpcode() < 0) {
            cursor = cursor.getNext();
        }
        return cursor;
    }
}
