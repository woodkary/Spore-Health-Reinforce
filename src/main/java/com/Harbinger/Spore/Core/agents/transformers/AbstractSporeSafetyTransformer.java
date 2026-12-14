package com.Harbinger.Spore.Core.agents.transformers;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Call-site filters. No game symbols need to be resolved by the defining loader. */
abstract class AbstractSporeSafetyTransformer implements SelfTransformer {
    private static final String CRASH = "(Lnet/minecraft/CrashReport;)V";
    private static final String CREATE = "(Ljava/lang/Thread;"
            + "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;"
            + "Lnet/minecraft/server/packs/repository/PackRepository;Ljava/util/Collection;"
            + "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/gametest/framework/GameTestServer;";
    private static final Map<String, Set<String>> TRUSTED = Map.ofEntries(
            Map.entry("net/minecraft/client/Minecraft", Set.of(
                    "destroy()V", "m_91393_()V", "crash" + CRASH, "m_91332_" + CRASH)),
            Map.entry("net/minecraft/Util", Set.of(
                    "onThreadException(Ljava/lang/Thread;Ljava/lang/Throwable;)V",
                    "m_137495_(Ljava/lang/Thread;Ljava/lang/Throwable;)V")),
            Map.entry("net/minecraft/server/dedicated/ServerWatchdog", Set.of("exit()V", "m_139787_()V")),
            Map.entry("net/minecraft/server/dedicated/ServerWatchdog$1", Set.of("run()V")),
            Map.entry("net/minecraft/gametest/framework/GameTestServer", Set.of(
                    "create" + CREATE, "m_206606_" + CREATE, "onServerExit()V", "m_6988_()V",
                    "onServerCrash" + CRASH, "m_7268_" + CRASH)),
            Map.entry("net/minecraftforge/server/ServerLifecycleHooks", Set.of("handleExit(I)V")),
            Map.entry("net/minecraftforge/fml/earlydisplay/DisplayWindow", Set.of(
                    "lambda$crashElegantly$6(Ljava/lang/StringBuilder;)V",   // 47.4.20
                    "lambda$crashElegantly$10(Ljava/lang/StringBuilder;)V")), // 47.1.0
            Map.entry("net/minecraftforge/fml/server/ServerMain", Set.of("main([Ljava/lang/String;)V")),
            Map.entry("net/minecraftforge/fml/server/ServerMain$Runner", Set.of("runLauncher([Ljava/lang/String;)V")),
            Map.entry("net/minecraft/Util$OS", Set.of(
                    "openUrl(Ljava/net/URL;)V", "m_137650_(Ljava/net/URL;)V",
                    "lambda$openUrl$0(Ljava/net/URL;)Ljava/lang/Process;",
                    "m_137653_(Ljava/net/URL;)Ljava/lang/Process;"))
    );

    private final AtomicBoolean warned = new AtomicBoolean();

    @Override
    public final byte[] transformClassByte(ClassLoader loader, String className, byte[] bytes) {
        if (bytes == null || bytes.length < 10 || bytes[0] != (byte) 0xca || bytes[1] != (byte) 0xfe
                || bytes[2] != (byte) 0xba || bytes[3] != (byte) 0xbe) return null;
        String name = className == null ? null : className.replace('.', '/');
        if (name != null && excluded(name)) return null;
        try {
            ClassReader reader = new ClassReader(bytes);
            String owner = reader.getClassName();
            if (name == null ? excluded(owner) : !name.equals(owner)) return null;
            if (!hasCandidate(reader)) return null;

            ClassNode node = new ClassNode(Opcodes.ASM9);
            reader.accept(node, 0);
            Set<String> trusted = TRUSTED.get(owner);
            boolean changed = false;
            for (MethodNode method : node.methods) {
                if (trusted != null && trusted.contains(method.name + method.desc)) continue;
                boolean edited = false;
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                    AbstractInsnNode next = insn.getNext();
                    if (insn instanceof MethodInsnNode call && !call.itf && rewrite(node, method, call)) {
                        edited = true;
                    }
                    insn = next;
                }
                if (edited) {
                    method.maxStack += extraStack();
                    if (method.maxStack > 65535) return null;
                    changed = true;
                }
            }
            if (!changed || !finish(node)) return null;
            // Both replacements have the original stack effect at every existing frame.
            ClassWriter writer = new ClassWriter(reader, 0);
            node.accept(writer);
            return writer.toByteArray();
        } catch (Throwable failure) {
            // Never let a bad input abort the other transformers in the native dispatcher.
            if (warned.compareAndSet(false, true)) {
                System.err.println(getClass().getSimpleName() + " skipped " + name
                        + " (" + failure.getClass().getName() + "), further warnings suppressed");
            }
            return null;
        }
    }

    protected boolean excluded(String owner) {
        return owner.startsWith("java/") || owner.startsWith("javax/") || owner.startsWith("jdk/")
                || owner.startsWith("sun/") || owner.startsWith("com/sun/") || owner.startsWith("org/objectweb/asm/")
                || owner.startsWith("com/Harbinger/Spore/Core/agents/transformers/");
    }

    // Only a CONSTANT_Methodref can name one of the JDK class methods we handle.
    // Avoid materializing methods, instructions and frames for the common negative case.
    private boolean hasCandidate(ClassReader reader) {
        char[] buffer = null;
        for (int i = 1; i < reader.getItemCount(); i++) {
            int ref = reader.getItem(i);
            if (ref == 0 || reader.readByte(ref - 1) != 10) continue;
            if (buffer == null) buffer = new char[reader.getMaxStringLength()];
            String owner = reader.readClass(ref, buffer);
            if (!owner.startsWith("java/lang/")) continue;
            int nameAndType = reader.getItem(reader.readUnsignedShort(ref + 2));
            if (candidate(owner, reader.readUTF8(nameAndType, buffer))) return true;
        }
        return false;
    }

    protected abstract boolean candidate(String owner, String name);
    protected abstract boolean rewrite(ClassNode node, MethodNode method, MethodInsnNode call);
    protected int extraStack() { return 0; }
    protected boolean finish(ClassNode node) { return true; }
}
