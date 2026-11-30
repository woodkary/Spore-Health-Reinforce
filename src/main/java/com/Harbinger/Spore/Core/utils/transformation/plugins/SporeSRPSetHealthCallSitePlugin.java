package com.Harbinger.Spore.Core.utils.transformation.plugins;

import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.EnumSet;

public final class SporeSRPSetHealthCallSitePlugin implements ILaunchPluginService {
    private final String srpPrefix = SporeClassFilter.SPORESRP_PACKAGE.replace('.', '/');
    private final String livingOwner = "net/minecraft/world/entity/LivingEntity";
    private final String hookOwner = "com/Harbinger/Spore/Core/asmHooks/SporeSRPSetHealthCallHook";
    private final String hookInterface = "com/Harbinger/Spore/Core/asmHooks/ISetHealthCallHook";

    @Override
    public String name() {
        return "SporeSRPSetHealthCallSitePlugin";
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty) {
        return isEmpty ? EnumSet.noneOf(Phase.class) : EnumSet.of(Phase.BEFORE);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        if (phase != Phase.BEFORE || classNode == null || classNode.name == null
                || !classNode.name.startsWith(srpPrefix)) {
            return false;
        }

        boolean modified = false;
        for (MethodNode method : classNode.methods) {
            InsnList instructions = method.instructions;
            for (AbstractInsnNode instruction = instructions.getFirst(); instruction != null; ) {
                AbstractInsnNode next = instruction.getNext();
                if (instruction instanceof MethodInsnNode call && isHealthSetter(call)) {
                    replaceSetter(instructions, call);
                    modified = true;
                }
                instruction = next;
            }
        }
        return modified;
    }

    @Override
    public int processClassWithFlags(Phase phase, ClassNode classNode, Type classType, String reason) {
        return processClass(phase, classNode, classType) ? ComputeFlags.COMPUTE_MAXS : ComputeFlags.NO_REWRITE;
    }

    private boolean isHealthSetter(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKEVIRTUAL && !call.itf
                && livingOwner.equals(call.owner) && "(F)V".equals(call.desc)
                && ("m_21153_".equals(call.name) || "setHealth".equals(call.name));
    }

    private void replaceSetter(InsnList instructions, MethodInsnNode call) {
        InsnList replacement = new InsnList();
        replacement.add(new FieldInsnNode(Opcodes.GETSTATIC, hookOwner, "INSTANCE", "L" + hookInterface + ";"));
        // [entity, health, hook] -> [hook, entity, health]
        replacement.add(new InsnNode(Opcodes.DUP_X2));
        replacement.add(new InsnNode(Opcodes.POP));
        replacement.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, hookInterface, "setHeealthCallSiteHook",
                "(L" + livingOwner + ";F)V", true));
        instructions.insertBefore(call, replacement);
        instructions.remove(call);
    }
}
