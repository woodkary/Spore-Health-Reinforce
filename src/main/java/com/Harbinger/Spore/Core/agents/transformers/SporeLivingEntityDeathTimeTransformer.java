package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.util.HashSet;
import java.util.Set;

public final class SporeLivingEntityDeathTimeTransformer implements SelfTransformer {
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String LIVING_RENDERER_INTERNAL = "net/minecraft/client/renderer/entity/LivingEntityRenderer";
    private static final String ROTATIONS_DESC = "(L" + LIVING_ENTITY_INTERNAL + ";Lcom/mojang/blaze3d/vertex/PoseStack;FFF)V";
    private static final String OVERLAY_DESC = "(L" + LIVING_ENTITY_INTERNAL + ";F)I";
    private static final String DEATH_TIME_NAME = "deathTime";
    private static final String DEATH_TIME_OBF_NAME = "f_20919_";
    private static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/CustomDeathTimeManager";
    private static final String HOOK_INTERFACE = "com/Harbinger/Spore/Core/asmHooks/IDeathTimeManager";
    private static final String HOOK_METHOD = "deathTimeGetFieldHook";
    private static final String FALLBACK_METHOD = "deathTimeFallbackFieldHook";
    private static final String RENDER_METHOD = "deathTimeRenderFieldHook";
    private static final String INCREMENT_METHOD = "deathTimeIncrementHook";
    private static final String HOOK_DESC = "(L" + LIVING_ENTITY_INTERNAL + ";I)I";
    private static final Class<?> TRANSFORM_CLASS =
            BytecodeUtil.resolveHiddenClassOrSelf(
                    SporeLivingEntityDeathTimeTransformer.class
            );
    private static MethodHandle constructor;

    public static SelfTransformer newSelfTransformer() {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor, TRANSFORM_CLASS, SporeLivingEntityDeathTimeTransformer.class
        );
        if (constructor != null) {
            try {
                return (SelfTransformer) constructor.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to init hidden SporeLivingEntityDeathTimeTransformer, %s", t.getMessage());
                LogUtil.printStackTrace(t);
            }
        }
        return new SporeLivingEntityDeathTimeTransformer();
    }

    public SporeLivingEntityDeathTimeTransformer() {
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
            boolean renderer = LIVING_RENDERER_INTERNAL.equals(classNode.name);
            if (!renderer && !isSubClass(classNode, loader, LIVING_ENTITY_INTERNAL)) {
                return null;
            }
            // The increment and the threshold reads must be submitted in the same class definition.
            boolean increment = false;
            String readHook = renderer ? RENDER_METHOD : HOOK_METHOD;
            if (LIVING_ENTITY_INTERNAL.equals(classNode.name)) {
                MethodNode tickDeath = findTickDeath(classNode);
                if (tickDeath == null) {
                    LogUtil.errorf("%s has no executable tickDeath/m_6153_()V. Preserving the original death counter.",
                            classNode.name);
                    readHook = FALLBACK_METHOD;
                } else {
                    increment = patchTickDeath(tickDeath);
                }
            }
            int transformedReads = patchDeathTimeReads(classNode, loader, readHook);
            if (increment || transformedReads > 0) {
                LogUtil.logf("Transformed %d deathTime reads in %s (tickDeath patched: %s)",
                        transformedReads, classNode.name, increment);
                return toBytes(loader, effectiveClassName, classfileBuffer, classNode);
            }
        } catch (Throwable t) {
            LogUtil.errorf("failed to transform deathTime of %s, %s",
                    className == null ? "<hidden-or-anonymous>" : className,
                    t.getMessage());
            LogUtil.printStackTrace(t);
        }
        return null;
    }

    private MethodNode findTickDeath(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (("tickDeath".equals(method.name) || "m_6153_".equals(method.name))
                    && "()V".equals(method.desc)
                    && (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0) {
                return method;
            }
        }
        return null;
    }

    private boolean patchTickDeath(MethodNode method) {
        FieldInsnNode target = null;
        int matches = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (isHook(insn, INCREMENT_METHOD) && isInjectedIncrement(insn)) {
                return false;
            }
            if (isDeathTimeWrite(insn) && isVanillaIncrement((FieldInsnNode) insn)) {
                target = (FieldInsnNode) insn;
                matches++;
            }
        }
        InsnList hook = new InsnList();
        hook.add(loadManager());
        if (matches == 1) {
            // [this, next, manager] -> [this, manager, this, next] -> [this, effective]
            hook.add(new InsnNode(Opcodes.SWAP));
            hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new InsnNode(Opcodes.SWAP));
            hook.add(callHook(INCREMENT_METHOD));
            method.instructions.insertBefore(target, hook);
        } else {
            // A mod rewrote the increment. Leave all its writes alone and advance once on
            // entry to this same tickDeath. The returned value is unused for ordinary mobs.
            LogUtil.errorf("%s.%s%s: expected one deathTime increment, found %d. Using tickDeath entry fallback.",
                    LIVING_ENTITY_INTERNAL, method.name, method.desc, matches);
            hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new InsnNode(Opcodes.ICONST_0));
            hook.add(callHook(INCREMENT_METHOD));
            hook.add(new InsnNode(Opcodes.POP));
            method.instructions.insert(hook);
        }
        return true;
    }

    private boolean isInjectedIncrement(AbstractInsnNode call) {
        AbstractInsnNode arg = previousCode(call);
        if (arg == null || !isThis(previousCode(arg))) return false;
        AbstractInsnNode prefix = previousCode(previousCode(arg));
        if (opcode(arg, Opcodes.ICONST_0) && opcode(nextCode(call), Opcodes.POP)) {
            return isManagerLoad(prefix);
        }
        return opcode(arg, Opcodes.SWAP) && opcode(prefix, Opcodes.SWAP)
                && isManagerLoad(previousCode(prefix)) && isDeathTimeWrite(nextCode(call));
    }

    private boolean isThis(AbstractInsnNode insn) {
        return insn instanceof VarInsnNode self && self.getOpcode() == Opcodes.ALOAD && self.var == 0;
    }

    private boolean isManagerLoad(AbstractInsnNode insn) {
        return insn instanceof FieldInsnNode manager && manager.getOpcode() == Opcodes.GETSTATIC
                && HOOK_OWNER.equals(manager.owner) && "INSTANCE".equals(manager.name)
                && ("L" + HOOK_INTERFACE + ";").equals(manager.desc);
    }

    private boolean isDeathTimeWrite(AbstractInsnNode insn) {
        return insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                && LIVING_ENTITY_INTERNAL.equals(field.owner) && isDeathTimeField(field);
    }

    private boolean isVanillaIncrement(FieldInsnNode write) {
        AbstractInsnNode add = previousCode(write);
        if (!opcode(add, Opcodes.IADD)) return false;
        AbstractInsnNode one = previousCode(add);
        if (!opcode(one, Opcodes.ICONST_1)) return false;
        AbstractInsnNode read = previousCode(one);
        // A previous definition may already have the original read-only transformer applied.
        boolean hooked = isHook(read, HOOK_METHOD) || isHook(read, FALLBACK_METHOD);
        if (hooked) read = previousCode(read);
        if (!(read instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETFIELD
                || !write.owner.equals(field.owner) || !write.name.equals(field.name) || !"I".equals(field.desc)) {
            return false;
        }
        AbstractInsnNode dup = previousCode(read);
        if (hooked) {
            if (!opcode(dup, Opcodes.DUP) || !opcode(previousCode(dup), Opcodes.SWAP)) return false;
            AbstractInsnNode load = previousCode(previousCode(dup));
            if (!isManagerLoad(load)) return false;
            dup = previousCode(load);
        }
        return opcode(dup, Opcodes.DUP) && isThis(previousCode(dup));
    }

    private boolean opcode(AbstractInsnNode insn, int opcode) {
        return insn != null && insn.getOpcode() == opcode;
    }

    private AbstractInsnNode previousCode(AbstractInsnNode insn) {
        AbstractInsnNode previous = insn.getPrevious();
        while (previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
        return previous;
    }

    private AbstractInsnNode nextCode(AbstractInsnNode insn) {
        AbstractInsnNode next = insn.getNext();
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        return next;
    }

    private boolean isRenderTarget(MethodNode method) {
        return (ROTATIONS_DESC.equals(method.desc) && ("setupRotations".equals(method.name) || "m_7523_".equals(method.name)))
                || (OVERLAY_DESC.equals(method.desc) && ("getOverlayCoords".equals(method.name) || "m_115338_".equals(method.name)));
    }

    private int patchDeathTimeReads(ClassNode classNode, ClassLoader loader, String hook) {
        int transformed = 0;
        boolean renderer = RENDER_METHOD.equals(hook);
        for (MethodNode method : classNode.methods) {
            if (method == null || method.instructions == null
                    || (renderer && !isRenderTarget(method))
                    || (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                AbstractInsnNode next = insn.getNext();
                if (insn instanceof FieldInsnNode fieldInsn
                        && fieldInsn.getOpcode() == Opcodes.GETFIELD && isDeathTimeField(fieldInsn)
                        && (renderer ? LIVING_ENTITY_INTERNAL.equals(fieldInsn.owner)
                                     : isLivingEntityFieldOwner(fieldInsn.owner, classNode, loader))
                        && !isHook(nextCode(fieldInsn), hook)) {
                    AbstractInsnNode existing = nextCode(fieldInsn);
                    if (isHook(existing, HOOK_METHOD) || isHook(existing, FALLBACK_METHOD) || isHook(existing, RENDER_METHOD)) {
                        ((MethodInsnNode) existing).name = hook;
                    } else {
                        injectHook(method, fieldInsn, hook);
                    }
                    transformed++;
                }
                insn = next;
            }
        }
        return transformed;
    }

    private boolean isDeathTimeField(FieldInsnNode fieldInsn) {
        return "I".equals(fieldInsn.desc)
                && (DEATH_TIME_OBF_NAME.equals(fieldInsn.name) || DEATH_TIME_NAME.equals(fieldInsn.name));
    }

    private boolean isLivingEntityFieldOwner(String owner, ClassNode currentClass, ClassLoader loader) {
        if (LIVING_ENTITY_INTERNAL.equals(owner)) {
            return true;
        }
        if (currentClass.name.equals(owner)) {
            return !declaresDeathTimeField(currentClass);
        }
        ClassNode ownerNode = tryLoadClassNodeFromLoader(loader, owner);
        return ownerNode != null
                && !declaresDeathTimeField(ownerNode)
                && isSubClass(ownerNode, loader, LIVING_ENTITY_INTERNAL);
    }

    private boolean declaresDeathTimeField(ClassNode classNode) {
        for (FieldNode field : classNode.fields) {
            if ("I".equals(field.desc)
                    && (DEATH_TIME_OBF_NAME.equals(field.name) || DEATH_TIME_NAME.equals(field.name))) {
                return true;
            }
        }
        return false;
    }

    private boolean isHook(AbstractInsnNode insn, String name) {
        return insn instanceof MethodInsnNode methodInsn
                && methodInsn.getOpcode() == Opcodes.INVOKEINTERFACE
                && methodInsn.itf
                && HOOK_INTERFACE.equals(methodInsn.owner)
                && name.equals(methodInsn.name)
                && HOOK_DESC.equals(methodInsn.desc);
    }

    private FieldInsnNode loadManager() {
        return new FieldInsnNode(Opcodes.GETSTATIC, HOOK_OWNER, "INSTANCE", "L" + HOOK_INTERFACE + ";");
    }

    private MethodInsnNode callHook(String name) {
        return new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOOK_INTERFACE, name, HOOK_DESC, true);
    }

    private void injectHook(MethodNode method, FieldInsnNode fieldInsn, String hook) {
        InsnList prefix = new InsnList();
        prefix.add(loadManager());
        prefix.add(new InsnNode(Opcodes.SWAP));
        prefix.add(new InsnNode(Opcodes.DUP));
        method.instructions.insertBefore(fieldInsn, prefix);
        method.instructions.insert(fieldInsn, callHook(hook));
    }

    private boolean isSubClass(ClassNode classNode, ClassLoader loader, String targetInternalName) {
        if (targetInternalName.equals(classNode.name)) {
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
        if (internalName == null) {
            return null;
        }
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
                input = SporeLivingEntityDeathTimeTransformer.class.getClassLoader().getResourceAsStream(resource);
            }
            if (input == null) {
                return null;
            }
            try (InputStream closeable = input) {
                ClassReader reader = new ClassReader(closeable);
                ClassNode node = new ClassNode();
                reader.accept(node, ClassReader.SKIP_FRAMES);
                return node;
            }
        } catch (IOException e) {
            return null;
        } catch (Throwable t) {
            LogUtil.errorf("failed to inspect parent class %s, %s", internalName, t.getMessage());
            return null;
        }
    }

    private byte[] toBytes(ClassLoader loader,
                           String className,
                           byte[] inputBytes,
                           ClassNode classNode) {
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
