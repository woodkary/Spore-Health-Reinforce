package com.Harbinger.Spore.Core.utils.transformation.plugins;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.EnumSet;

public final class SporeMinecraftForgeEventBusPlugin implements ILaunchPluginService {
    private final String sporePrefix = "com/Harbinger/Spore/";
    private final String forgeOwner = "net/minecraftforge/common/MinecraftForge";
    private final String eventBusDescriptor = "Lnet/minecraftforge/eventbus/api/IEventBus;";
    private final String hookOwner = "com/Harbinger/Spore/sEvents/SporeEventBus";
    private final String hookDescriptor = "()Lcom/Harbinger/Spore/sEvents/ISporeEventBus;";

    public SporeMinecraftForgeEventBusPlugin() {
    }

    @Override
    public String name() {
        return "SporeMinecraftForgeEventBusPlugin";
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty) {
        return isEmpty ? EnumSet.noneOf(Phase.class) : EnumSet.of(Phase.BEFORE);
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty, String reason) {
        return handlesClass(classType, isEmpty);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        if (phase != Phase.BEFORE || classNode == null || classNode.name == null || classNode.name.isEmpty()) {
            return false;
        }
        // Keep Spore's initialization reads intact without loading any Spore helper classes.
        if (classNode.name.startsWith(sporePrefix) || classNode.methods == null) {
            return false;
        }

        boolean modified = false;
        for (MethodNode method : classNode.methods) {
            if (method == null || method.instructions == null || method.instructions.size() == 0) {
                continue;
            }
            for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null; ) {
                AbstractInsnNode next = instruction.getNext();
                if (instruction instanceof FieldInsnNode field
                        && field.getOpcode() == Opcodes.GETSTATIC
                        && forgeOwner.equals(field.owner)
                        && "EVENT_BUS".equals(field.name)
                        && eventBusDescriptor.equals(field.desc)) {
                    method.instructions.set(field, new MethodInsnNode(
                            Opcodes.INVOKESTATIC, hookOwner, "tick", hookDescriptor, false));
                    modified = true;
                }
                instruction = next;
            }
        }
        return modified;
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType, String reason) {
        return processClass(phase, classNode, classType);
    }

    @Override
    public int processClassWithFlags(Phase phase, ClassNode classNode, Type classType, String reason) {
        return processClass(phase, classNode, classType, reason)
                ? ComputeFlags.COMPUTE_MAXS
                : ComputeFlags.NO_REWRITE;
    }
}
