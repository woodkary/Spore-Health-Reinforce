package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Early JVMTI {@code ClassFileLoadHook} guard protecting {@code com/Harbinger/Spore/*} classes
 * against stream-layer bytecode tampering (such as {@code EntityEraserUFSP} / {@code EntityEraserModuleRef}
 * injecting {@code AllReturn.allReturn} early-return kill switches or rewriting calls to
 * {@code MethodUtil.*}).
 *
 * <p>Zero Minecraft class linkage: safe to install during {@code SporeEarlyTransformation}.
 */
public final class SporeSelfIntegrityTransformer implements SelfTransformer {
    private static final String SPORE_PREFIX_INTERNAL = "com/Harbinger/Spore/";
    private static final String SPORE_PREFIX_BINARY = "com.Harbinger.Spore.";
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String LIVING_ENTITY_INNER_PREFIX = "net/minecraft/world/entity/LivingEntity$";
    private static final String[] KNOWN_TAMPER_OWNER_PREFIXES = {
            "net/apphhzp/eraser_re_service/",
            "apphhzp/lib/",
            "net/apphhzp/"
    };
    private static final ThreadLocal<Boolean> IN_TRANSFORM = new ThreadLocal<>();

    public static final SporeSelfIntegrityTransformer INSTANCE = new SporeSelfIntegrityTransformer();

    private volatile boolean warmed;
    private volatile boolean installed;

    private SporeSelfIntegrityTransformer() {
    }

    public synchronized void ensureInstalled() {
        if (installed) {
            return;
        }
        warmUp();
        ensureInstalled(JVMTIPointerUtil.newInstance());
    }

    synchronized void ensureInstalled(IJVNTIPointer jvmti) {
        if (installed) {
            return;
        }
        warmUp();
        if (jvmti == null) {
            return;
        }
        jvmti.addTransformer(SporeSelfIntegrityTransformer.class, this);
        installed = jvmti.isTransformerHookInstalled();
    }

    private void warmUp() {
        if (warmed) {
            return;
        }
        try {
            SporeClassFilter.isStrictForgePackage("net/minecraftforge/common/MinecraftForge");
            byte[] selfBytes = BytecodeUtil.loadClassBytesFromCodeSourceQuietly(
                    SporeSelfIntegrityTransformer.class,
                    SporeSelfIntegrityTransformer.class.getName()
            );
            if (selfBytes != null && selfBytes.length > 0) {
                ClassNode probe = new ClassNode();
                new ClassReader(selfBytes).accept(probe, 0);
                containsTamperSignature(probe);
            }
            warmed = true;
        } catch (Throwable ignored) {
        }
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 16) {
            return null;
        }
        if (Boolean.TRUE.equals(IN_TRANSFORM.get())) {
            return null;
        }
        String internalName = normalizeInternalName(className);
        if (internalName != null) {
            if (!isWatchedTarget(internalName) || isBootstrapSelf(internalName)) {
                return null;
            }
        }
        IN_TRANSFORM.set(Boolean.TRUE);
        try {
            if (internalName == null) {
                ClassReader quick = new ClassReader(classfileBuffer);
                internalName = quick.getClassName();
                if (internalName == null
                        || !isWatchedTarget(internalName)
                        || isBootstrapSelf(internalName)) {
                    return null;
                }
            }
            boolean allowDiskReload = internalName.startsWith(SPORE_PREFIX_INTERNAL);
            return sanitize(loader, internalName, classfileBuffer, allowDiskReload);
        } catch (Throwable ignored) {
            return null;
        } finally {
            IN_TRANSFORM.remove();
        }
    }

    /**
     * Inspects a Spore class buffer for stream-layer tampering. If detected, reloads pristine bytes
     * directly from the Spore JAR/classes directory (when {@code allowDiskReload} is true and the
     * disk copy is clean), otherwise falls back to surgical ASM instruction stripping.
     *
     * @return sanitized class bytes, or {@code null} if no tampering was found
     */
    public byte[] sanitize(String internalName, byte[] classfileBuffer, boolean allowDiskReload) {
        return sanitize(null, internalName, classfileBuffer, allowDiskReload);
    }

    public byte[] sanitize(ClassLoader loader, String internalName, byte[] classfileBuffer, boolean allowDiskReload) {
        if (classfileBuffer == null || classfileBuffer.length < 16) {
            return null;
        }
        ClassReader reader = new ClassReader(classfileBuffer);
        String effectiveName = internalName != null ? internalName : reader.getClassName();
        if (effectiveName == null || !isWatchedTarget(effectiveName)) {
            return null;
        }
        ClassNode node = new ClassNode();
        reader.accept(node, 0);
        if (!containsTamperSignature(node)) {
            return null;
        }

        if (allowDiskReload && effectiveName.startsWith(SPORE_PREFIX_INTERNAL)) {
            byte[] pristine = BytecodeUtil.loadClassBytesFromCodeSourceQuietly(
                    SporeSelfIntegrityTransformer.class,
                    effectiveName.replace('/', '.')
            );
            if (pristine != null && pristine.length > 0 && BytecodeUtil.isValidClassBytes(pristine)) {
                ClassNode check = new ClassNode();
                new ClassReader(pristine).accept(check, 0);
                if (!containsTamperSignature(check)) {
                    LogUtil.logf("SporeSelfIntegrityTransformer restored pristine bytecode for %s from JAR/classes",
                            effectiveName);
                    return pristine;
                }
            }
        }

        // Fallback: surgical ASM stripping of AllReturn kill-switches and MethodUtil hijacks
        ClassNode expanded = new ClassNode();
        new ClassReader(classfileBuffer).accept(expanded, ClassReader.EXPAND_FRAMES);
        boolean stripped = stripTampering(expanded);
        if (!stripped) {
            return null;
        }
        ClassWriter writer = new SporeFrameClassWriter(
                loader,
                expanded,
                ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES
        );
        expanded.accept(writer);
        LogUtil.logf("SporeSelfIntegrityTransformer stripped stream-layer tampering from %s", effectiveName);
        return writer.toByteArray();
    }

    private static boolean isWatchedTarget(String internalName) {
        return internalName.startsWith(SPORE_PREFIX_INTERNAL)
                || LIVING_ENTITY_INTERNAL.equals(internalName)
                || internalName.startsWith(LIVING_ENTITY_INNER_PREFIX);
    }

    static boolean containsTamperSignature(ClassNode node) {
        if (node == null || node.methods == null) {
            return false;
        }
        for (MethodNode method : node.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            if (findEntryAllReturnGuard(method) != null) {
                return true;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode f && isKnownTamperOwner(f.owner)) {
                    return true;
                }
                if (insn instanceof MethodInsnNode m && isKnownTamperOwner(m.owner)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean stripTampering(ClassNode node) {
        boolean modified = false;
        if (node.methods == null) {
            return false;
        }
        for (MethodNode method : node.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            // Strip any entry-level AllReturn kill-switch blocks (loop in case injected multiple times)
            AllReturnGuardRange guard;
            while ((guard = findEntryAllReturnGuard(method)) != null) {
                removeRange(method.instructions, guard.first, guard.lastInclusive);
                modified = true;
            }

            // Rewrite known MethodUtil static hijacks on standard LivingEntity/Entity queries back to virtual calls
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                AbstractInsnNode next = insn.getNext();
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESTATIC
                        && isKnownTamperOwner(call.owner)
                        && call.owner.endsWith("MethodUtil")) {
                    MethodInsnNode restored = tryRestoreMethodUtilCall(call);
                    if (restored != null) {
                        method.instructions.set(call, restored);
                        modified = true;
                    }
                }
                insn = next;
            }
        }
        return modified;
    }

    private static MethodInsnNode tryRestoreMethodUtilCall(MethodInsnNode call) {
        if ("(Ljava/lang/Object;)F".equals(call.desc) && ("getHealth".equals(call.name) || "m_21223_".equals(call.name))) {
            return new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/entity/LivingEntity",
                    call.name, "()F", false);
        }
        if ("(Ljava/lang/Object;)F".equals(call.desc) && ("getMaxHealth".equals(call.name) || "m_21233_".equals(call.name))) {
            return new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/entity/LivingEntity",
                    call.name, "()F", false);
        }
        if ("(Ljava/lang/Object;)Z".equals(call.desc) && ("isAlive".equals(call.name) || "m_6084_".equals(call.name))) {
            return new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/entity/Entity",
                    call.name, "()Z", false);
        }
        if ("(Ljava/lang/Object;)Z".equals(call.desc) && ("isDeadOrDying".equals(call.name) || "m_21224_".equals(call.name))) {
            return new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/entity/LivingEntity",
                    call.name, "()Z", false);
        }
        return null;
    }

    private record AllReturnGuardRange(AbstractInsnNode first, AbstractInsnNode lastInclusive) {
    }

    /**
     * Detects an injected entry-level kill-switch of the form:
     * <pre>
     *   GETSTATIC &lt;foreignOwner&gt;.&lt;allReturnField&gt; : Z
     *   IFEQ L_continue   (or IFNE L_continue)
     *   [optional constant/null push]
     *   RETURN / IRETURN / FRETURN / LRETURN / DRETURN / ARETURN
     * L_continue:
     * </pre>
     */
    private static AllReturnGuardRange findEntryAllReturnGuard(MethodNode method) {
        AbstractInsnNode first = nextReal(method.instructions.getFirst());
        if (!(first instanceof FieldInsnNode getStatic)
                || getStatic.getOpcode() != Opcodes.GETSTATIC
                || !"Z".equals(getStatic.desc)
                || !isForeignAllReturnField(getStatic)) {
            return null;
        }
        AbstractInsnNode second = nextReal(getStatic.getNext());
        if (!(second instanceof JumpInsnNode jump)
                || (jump.getOpcode() != Opcodes.IFEQ && jump.getOpcode() != Opcodes.IFNE)) {
            return null;
        }
        LabelNode continueLabel = jump.label;
        AbstractInsnNode cursor = nextReal(jump.getNext());
        AbstractInsnNode returnInsn = null;
        int steps = 0;
        while (cursor != null && steps < 4) {
            int op = cursor.getOpcode();
            if (isReturnOpcode(op)) {
                returnInsn = cursor;
                break;
            }
            if (!isSimpleConstantPush(cursor)) {
                return null;
            }
            cursor = nextReal(cursor.getNext());
            steps++;
        }
        if (returnInsn == null) {
            return null;
        }
        // Confirm jump target is immediately after returnInsn (ignoring labels/frames/lines)
        AbstractInsnNode afterReturn = returnInsn.getNext();
        boolean reachesContinue = false;
        while (afterReturn != null && afterReturn.getOpcode() < 0) {
            if (afterReturn == continueLabel) {
                reachesContinue = true;
                break;
            }
            afterReturn = afterReturn.getNext();
        }
        if (!reachesContinue) {
            return null;
        }
        return new AllReturnGuardRange(getStatic, returnInsn);
    }

    private static boolean isForeignAllReturnField(FieldInsnNode field) {
        if (field.owner == null) {
            return false;
        }
        if (isKnownTamperOwner(field.owner)) {
            return true;
        }
        if (field.owner.startsWith(SPORE_PREFIX_INTERNAL)
                || SporeClassFilter.isStrictMinecraftPackage(field.owner)
                || SporeClassFilter.isStrictForgePackage(field.owner)
                || field.owner.startsWith("java/")
                || field.owner.startsWith("javax/")
                || field.owner.startsWith("jdk/")
                || SporeClassFilter.isStrictCpwModsPackage(field.owner)) {
            return false;
        }
        String lowerName = field.name == null ? "" : field.name.toLowerCase(Locale.ROOT);
        String lowerOwner = field.owner.toLowerCase(Locale.ROOT);
        return lowerName.contains("allreturn") || lowerOwner.contains("allreturn");
    }

    private static boolean isKnownTamperOwner(String owner) {
        if (owner == null) {
            return false;
        }
        for (String prefix : KNOWN_TAMPER_OWNER_PREFIXES) {
            if (owner.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isReturnOpcode(int op) {
        return op == Opcodes.RETURN
                || op == Opcodes.IRETURN
                || op == Opcodes.FRETURN
                || op == Opcodes.LRETURN
                || op == Opcodes.DRETURN
                || op == Opcodes.ARETURN;
    }

    private static boolean isSimpleConstantPush(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return op == Opcodes.ACONST_NULL
                || (op >= Opcodes.ICONST_M1 && op <= Opcodes.DCONST_1)
                || op == Opcodes.BIPUSH
                || op == Opcodes.SIPUSH
                || insn instanceof LdcInsnNode;
    }

    private static void removeRange(InsnList list, AbstractInsnNode first, AbstractInsnNode lastInclusive) {
        List<AbstractInsnNode> toRemove = new ArrayList<>();
        for (AbstractInsnNode cursor = first; cursor != null; cursor = cursor.getNext()) {
            toRemove.add(cursor);
            if (cursor == lastInclusive) {
                break;
            }
        }
        for (AbstractInsnNode n : toRemove) {
            list.remove(n);
        }
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
        while (insn != null && insn.getOpcode() < 0) {
            insn = insn.getNext();
        }
        return insn;
    }

    private static String normalizeInternalName(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        return name.indexOf('.') >= 0 ? name.replace('.', '/') : name;
    }

    private static boolean isBootstrapSelf(String internalName) {
        return "com/Harbinger/Spore/Core/agents/transformers/SporeSelfIntegrityTransformer".equals(internalName)
                || "com/Harbinger/Spore/Core/agents/transformers/SporeTransformingClassLoaderFilterTransformer".equals(internalName)
                || "com/Harbinger/Spore/Core/utils/BytecodeUtil".equals(internalName)
                || "com/Harbinger/Spore/Core/utils/LogUtil".equals(internalName)
                || "com/Harbinger/Spore/Core/utils/transformation/SporeEarlyTransformation".equals(internalName);
    }
}
