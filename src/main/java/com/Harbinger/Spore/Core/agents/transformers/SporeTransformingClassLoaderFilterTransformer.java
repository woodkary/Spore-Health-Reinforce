package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import cpw.mods.modlauncher.TransformingClassLoader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.io.InputStream;

/** An entry guard on the actual ModLauncher definition, including future retransforms. */
public final class SporeTransformingClassLoaderFilterTransformer implements SelfTransformer {
    private static final String TARGET = "cpw/mods/modlauncher/TransformingClassLoader";
    private static final String METHOD = "maybeTransformClassBytes";
    private static final String DESC = "([BLjava/lang/String;Ljava/lang/String;)[B";
    private static final String[] PREFIXES = {
            "com.Harbinger.Spore.Core.", "com/Harbinger/Spore/Core/",
            "com.Harbinger.Spore.mixin.", "com/Harbinger/Spore/mixin/",
            "com.Harbinger.Spore.Sentities.", "com/Harbinger/Spore/Sentities/",
            "net.minecraftforge.server.command.EntityCommand","net/minecraftforge/server/command/EntityCommand",
            "net.minecraft.server.commands.SayCommand","net/minecraft/server/commands/SayCommand",
            "com.Harbinger.Spore.sEvents.SporeEventBus","com/Harbinger/Spore/sEvents/SporeEventBus"
    };
    public static final SporeTransformingClassLoaderFilterTransformer INSTANCE =
            new SporeTransformingClassLoaderFilterTransformer();

    private final Class<?> targetClass = TransformingClassLoader.class;
    private final ClassLoader targetLoader = targetClass.getClassLoader();
    private final ThreadLocal<Boolean> completedRequest = new ThreadLocal<>();
    private boolean warmed;
    private boolean installed;

    public synchronized void ensureInstalled() {
        if (installed) return;
        // Exercise the reader, tree, pattern matcher and writer before enabling our callback.
        warmUp();
        ensureInstalled(JVMTIPointerUtil.newInstance());
    }

    synchronized void ensureInstalled(IJVNTIPointer jvmti) {
        if (installed) return;
        if (completedRequest.get() != null) {
            throw new IllegalStateException("Reentrant TransformingClassLoader patch installation");
        }
        warmUp();
        if (jvmti == null) throw new IllegalStateException("JVMTI is unavailable");
        // The instance is retained after success. The key only deduplicates within this backend.
        jvmti.addTransformer(SporeTransformingClassLoaderFilterTransformer.class, this);
        if (!jvmti.isTransformerHookInstalled() || !jvmti.isRetransformClassesSupported()
                || !jvmti.isModifiableClass(targetClass)) {
            throw new IllegalStateException("JVMTI cannot retransform the actual TransformingClassLoader");
        }
        completedRequest.set(false);
        try {
            jvmti.retransformClasses(new Class<?>[]{targetClass});
            if (!Boolean.TRUE.equals(completedRequest.get())) {
                throw new IllegalStateException("TransformingClassLoader entry filter was not confirmed");
            }
            installed = true;
        } finally {
            completedRequest.remove();
        }
    }

    private void warmUp() {
        if (warmed) return;
        try (InputStream input = targetClass.getResourceAsStream("/" + TARGET + ".class")) {
            if (input == null) throw new IllegalStateException("Missing TransformingClassLoader bytecode");
            byte[] original = input.readAllBytes();
            byte[] patched = patch(original);
            patch(patched == null ? original : patched);
            warmed = true;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot prewarm TransformingClassLoader patcher", failure);
        }
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        // No hidden singleton, stack inspector, class filter or ASM access before identity checks.
        if (loader != targetLoader || (className != null
                && !TARGET.equals(className) && !"cpw.mods.modlauncher.TransformingClassLoader".equals(className))
                || classfileBuffer == null || classfileBuffer.length == 0) return null;
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!TARGET.equals(reader.getClassName())) return null;
        byte[] result = patch(reader);
        if (completedRequest.get() != null) completedRequest.set(true);
        return result;
    }

    private static byte[] patch(byte[] input) {
        return patch(new ClassReader(input));
    }

    private static byte[] patch(ClassReader reader) {
        ClassNode node = new ClassNode();
        // Preserve every existing frame; no hierarchy lookup or Mixin frame writer is needed.
        reader.accept(node, 0);
        MethodNode target = null;
        for (MethodNode method : node.methods) {
            if (METHOD.equals(method.name) && DESC.equals(method.desc)) target = method;
        }
        if (!TARGET.equals(node.name) || target == null
                || (target.access & (Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0
                || target.instructions.size() == 0) {
            throw new IllegalStateException("Unsupported TransformingClassLoader." + METHOD + DESC);
        }
        if (hasCompleteFilter(target)) return null;

        LabelNode original = new LabelNode();
        LabelNode excluded = new LabelNode();
        InsnList guard = new InsnList();
        guard.add(new VarInsnNode(Opcodes.ALOAD, 2));
        guard.add(new JumpInsnNode(Opcodes.IFNULL, original));
        for (int i = 0; i < PREFIXES.length; i++) {
            guard.add(new VarInsnNode(Opcodes.ALOAD, 2));
            guard.add(new LdcInsnNode(PREFIXES[i]));
            guard.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith",
                    "(Ljava/lang/String;)Z", false));
            boolean last = i == PREFIXES.length - 1;
            guard.add(new JumpInsnNode(last ? Opcodes.IFEQ : Opcodes.IFNE, last ? original : excluded));
        }
        guard.add(excluded);
        guard.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        guard.add(new VarInsnNode(Opcodes.ALOAD, 1));
        guard.add(new InsnNode(Opcodes.ARETURN));
        guard.add(original);
        // An existing entry frame already describes this offset (e.g. a loop back to entry).
        boolean entryFrame = false;
        for (AbstractInsnNode insn = target.instructions.getFirst(); insn != null && insn.getOpcode() < 0;
             insn = insn.getNext()) {
            if (insn instanceof FrameNode) entryFrame = true;
        }
        if (!entryFrame) guard.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        target.instructions.insert(guard);
        if (!hasCompleteFilter(target)) throw new IllegalStateException("Incomplete entry filter");
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** Recognize all checks, locals, return and branch destinations, never a marker alone. */
    private static boolean hasCompleteFilter(MethodNode method) {
        AbstractInsnNode cursor = nextCode(method.instructions.getFirst());
        if (!isLoad(cursor, 2)) return false;
        cursor = nextCode(cursor.getNext());
        if (!(cursor instanceof JumpInsnNode nullName) || cursor.getOpcode() != Opcodes.IFNULL) return false;
        AbstractInsnNode original = nextCode(nullName.label);
        AbstractInsnNode excluded = null;
        cursor = nextCode(cursor.getNext());
        for (int i = 0; i < PREFIXES.length; i++) {
            if (!isLoad(cursor, 2)) return false;
            cursor = nextCode(cursor.getNext());
            if (!(cursor instanceof LdcInsnNode prefix) || !PREFIXES[i].equals(prefix.cst)) return false;
            cursor = nextCode(cursor.getNext());
            if (!(cursor instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || call.itf || !"java/lang/String".equals(call.owner) || !"startsWith".equals(call.name)
                    || !"(Ljava/lang/String;)Z".equals(call.desc)) return false;
            cursor = nextCode(cursor.getNext());
            boolean last = i == PREFIXES.length - 1;
            if (!(cursor instanceof JumpInsnNode branch)
                    || branch.getOpcode() != (last ? Opcodes.IFEQ : Opcodes.IFNE)) return false;
            AbstractInsnNode destination = nextCode(branch.label);
            if (last) {
                if (destination != original) return false;
            } else {
                if (excluded == null) excluded = destination;
                if (destination != excluded) return false;
            }
            cursor = nextCode(cursor.getNext());
        }
        if (cursor != excluded || !isLoad(cursor, 1)) return false;
        cursor = nextCode(cursor.getNext());
        return cursor != null && cursor.getOpcode() == Opcodes.ARETURN
                && original != null && nextCode(cursor.getNext()) == original;
    }

    private static boolean isLoad(AbstractInsnNode insn, int local) {
        return insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == local;
    }

    private static AbstractInsnNode nextCode(AbstractInsnNode insn) {
        while (insn != null && insn.getOpcode() < 0) insn = insn.getNext();
        return insn;
    }
}
