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
import org.objectweb.asm.tree.VarInsnNode;

import java.util.EnumSet;

public final class SporeSRPSetHealthCallSitePlugin implements ILaunchPluginService {
    private final String srpPrefix = SporeClassFilter.SPORESRP_PACKAGE.replace('.', '/');
    private final String livingOwner = "net/minecraft/world/entity/LivingEntity";
    private final String attributeOwner = "net/minecraft/world/entity/ai/attributes/AttributeInstance";
    private final String modifierOwner = "net/minecraft/world/entity/ai/attributes/AttributeModifier";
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
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty, String reason) {
        return handlesClass(classType, isEmpty);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        if (phase != Phase.BEFORE || classNode == null || classNode.name == null
                || !classNode.name.startsWith(srpPrefix)) {
            return false;
        }

        boolean modified = false;
        for (MethodNode method : classNode.methods) {
            boolean forwardModifiers = isSrpAttributeWriter(classNode.name, method);
            InsnList instructions = method.instructions;
            for (AbstractInsnNode instruction = instructions.getFirst(); instruction != null; ) {
                AbstractInsnNode next = instruction.getNext();
                if (instruction instanceof MethodInsnNode call) {
                    if (isHealthSetter(call)) {
                        replaceSetter(instructions, call);
                        modified = true;
                    } else if (forwardModifiers && isPermanentModifierWrite(call)) {
                        replaceModifierWrite(instructions, call);
                        modified = true;
                    }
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

    private boolean isSrpAttributeWriter(String owner, MethodNode method) {
        if ((method.access & Opcodes.ACC_STATIC) == 0) {
            return false;
        }
        return ("com/maha_fish/sporesrp/phase/PhaseEffects".equals(owner) && "applyAttributesDirect".equals(method.name)
                && ("(L" + livingOwner + ";DDDIDDLcom/maha_fish/sporesrp/data/DifficultyManager$Profile;Z)V").equals(method.desc))
                || ("com/maha_fish/sporesrp/handler/FullHivemindHandler".equals(owner)
                && "applyFullHivemindAttributes".equals(method.name)
                && ("(L" + livingOwner + ";Lnet/minecraft/server/level/ServerLevel;)V").equals(method.desc));
    }

    private boolean isPermanentModifierWrite(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKEVIRTUAL && !call.itf && attributeOwner.equals(call.owner)
                && ("(L" + modifierOwner + ";)V").equals(call.desc)
                && ("m_22125_".equals(call.name) || "addPermanentModifier".equals(call.name));
    }

    private InsnList loadHookReceiver() {
        InsnList replacement = new InsnList();
        replacement.add(new FieldInsnNode(Opcodes.GETSTATIC, hookOwner, "INSTANCE", "L" + hookInterface + ";"));
        // Both virtual calls have a category-one receiver and a category-one argument.
        replacement.add(new InsnNode(Opcodes.DUP_X2));
        replacement.add(new InsnNode(Opcodes.POP));
        return replacement;
    }

    private void replaceSetter(InsnList instructions, MethodInsnNode call) {
        instructions.insertBefore(call, loadHookReceiver());
        instructions.set(call, new MethodInsnNode(Opcodes.INVOKEINTERFACE, hookInterface, "setHeealthCallSiteHook",
                "(L" + livingOwner + ";F)V", true));
    }

    private void replaceModifierWrite(InsnList instructions, MethodInsnNode call) {
        InsnList arguments = loadHookReceiver();
        arguments.add(new VarInsnNode(Opcodes.ALOAD, 0));
        instructions.insertBefore(call, arguments);
        instructions.set(call, new MethodInsnNode(Opcodes.INVOKEINTERFACE, hookInterface, "applySrpAttributeModifier",
                "(L" + attributeOwner + ";L" + modifierOwner + ";L" + livingOwner + ";)V", true));
    }
}
