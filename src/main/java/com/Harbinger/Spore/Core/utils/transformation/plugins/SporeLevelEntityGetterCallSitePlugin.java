package com.Harbinger.Spore.Core.utils.transformation.plugins;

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
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.EnumSet;

public final class SporeLevelEntityGetterCallSitePlugin implements ILaunchPluginService {
    private final String sporePrefix = "com/Harbinger/Spore/";
    private final String getterOwner = "net/minecraft/world/level/entity/LevelEntityGetter";
    private final String entityAccessOwner = "net/minecraft/world/level/entity/EntityAccess";
    private final String intDescPrefix = "(I)L";
    private final String uuidDescPrefix = "(Ljava/util/UUID;)L";
    private final String iterableDesc = "()Ljava/lang/Iterable;";
    private final String hookOwner = "com/Harbinger/Spore/Core/entityStorages/retransform/EntityStorageHooks";
    private final String hookInterface = "com/Harbinger/Spore/Core/entityStorages/retransform/IEntityStorageHooks";
    private final String hookInstanceDesc = "L" + hookInterface + ";";
    private final String getHookName = "entityGetterGetHook";
    private final String getIntHookDesc = "(Ljava/lang/Object;I)Ljava/lang/Object;";
    private final String getUuidHookDesc = "(Ljava/lang/Object;Ljava/util/UUID;)Ljava/lang/Object;";
    private final String getAllHookName = "entityGetterGetAllHook";
    private final String getAllHookDesc = "(Ljava/lang/Iterable;)Ljava/lang/Iterable;";

    public SporeLevelEntityGetterCallSitePlugin() {
    }

    @Override
    public String name() {
        return "SporeLevelEntityGetterCallSitePlugin";
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty) {
        return isEmpty ? EnumSet.noneOf(Phase.class) : EnumSet.of(Phase.AFTER);
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty, String reason) {
        // Mixin 的字节码读取和帧计算必须看到未包装的调用点及局部变量布局。
        if ("mixin".equals(reason) || "computing_frames".equals(reason)) {
            return EnumSet.noneOf(Phase.class);
        }
        return handlesClass(classType, isEmpty);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        if (phase != Phase.AFTER || classNode == null || classNode.name == null || classNode.name.isEmpty()) {
            return false;
        }
        SuperNameCache.INSTANCE.put(classNode.name, classNode.superName, classNode.interfaces);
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
                if (instruction instanceof MethodInsnNode call && wrapIfTarget(method.instructions, call)) {
                    modified = true;
                }
                instruction = next;
            }
        }
        return modified;
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType, String reason) {
        if ("mixin".equals(reason) || "computing_frames".equals(reason)) {
            return false;
        }
        return processClass(phase, classNode, classType);
    }

    @Override
    public int processClassWithFlags(Phase phase, ClassNode classNode, Type classType, String reason) {
        return processClass(phase, classNode, classType, reason)
                ? ComputeFlags.COMPUTE_MAXS
                : ComputeFlags.NO_REWRITE;
    }

    private boolean wrapIfTarget(InsnList instructions, MethodInsnNode call) {
        int opcode = call.getOpcode();
        boolean validOpcode = (opcode == Opcodes.INVOKEINTERFACE && call.itf)
                || (opcode == Opcodes.INVOKEVIRTUAL && !call.itf)
                || opcode == Opcodes.INVOKESPECIAL;
        if (!validOpcode || call.name == null || call.desc == null || call.owner == null) {
            return false;
        }

        if (("get".equals(call.name) || "m_142597_".equals(call.name)) && call.desc.startsWith(intDescPrefix)) {
            String returnInternalName = extractReturnInternalName(call.desc, intDescPrefix);
            if (returnInternalName != null
                    && isEntityAccessReturn(returnInternalName)
                    && isLevelEntityGetterOwner(call.owner)
                    && !isGetWrapped(call, getIntHookDesc, returnInternalName)) {
                wrapGet(instructions, call, getIntHookDesc, returnInternalName);
                return true;
            }
            return false;
        }

        if (("get".equals(call.name) || "m_142694_".equals(call.name)) && call.desc.startsWith(uuidDescPrefix)) {
            String returnInternalName = extractReturnInternalName(call.desc, uuidDescPrefix);
            if (returnInternalName != null
                    && isEntityAccessReturn(returnInternalName)
                    && isLevelEntityGetterOwner(call.owner)
                    && !isGetWrapped(call, getUuidHookDesc, returnInternalName)) {
                wrapGet(instructions, call, getUuidHookDesc, returnInternalName);
                return true;
            }
            return false;
        }

        if (("getAll".equals(call.name) || "m_142273_".equals(call.name)) && iterableDesc.equals(call.desc)) {
            if (isLevelEntityGetterOwner(call.owner) && !isGetAllWrapped(call)) {
                wrapGetAll(instructions, call);
                return true;
            }
            return false;
        }
        return false;
    }

    private String extractReturnInternalName(String desc, String prefix) {
        int start = prefix.length();
        int end = desc.length() - 1;
        if (end <= start || desc.charAt(end) != ';') {
            return null;
        }
        String internalName = desc.substring(start, end);
        return internalName.indexOf(';') < 0 ? internalName : null;
    }

    private boolean isEntityAccessReturn(String returnInternalName) {
        return entityAccessOwner.equals(returnInternalName)
                || SuperNameCache.INSTANCE.isSameOrSubtype(returnInternalName, entityAccessOwner);
    }

    private boolean isLevelEntityGetterOwner(String owner) {
        return getterOwner.equals(owner)
                || SuperNameCache.INSTANCE.isSameOrSubtype(owner, getterOwner);
    }

    private void wrapGet(InsnList instructions, MethodInsnNode call, String hookDesc, String returnInternalName) {
        // [..., getter, key] -> [..., key, getter, key]
        instructions.insertBefore(call, new InsnNode(Opcodes.DUP_X1));
        InsnList after = new InsnList();
        // [..., key, result] -> [..., result, key]
        after.add(new InsnNode(Opcodes.SWAP));
        // [..., result, key, hook] -> [..., hook, result, key]
        after.add(new FieldInsnNode(Opcodes.GETSTATIC, hookOwner, "INSTANCE", hookInstanceDesc));
        after.add(new InsnNode(Opcodes.DUP_X2));
        after.add(new InsnNode(Opcodes.POP));
        after.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, hookInterface, getHookName, hookDesc, true));
        after.add(new TypeInsnNode(Opcodes.CHECKCAST, returnInternalName));
        instructions.insert(call, after);
    }

    private void wrapGetAll(InsnList instructions, MethodInsnNode call) {
        // [..., iterable] -> [..., hook, iterable]
        InsnList after = new InsnList();
        after.add(new FieldInsnNode(Opcodes.GETSTATIC, hookOwner, "INSTANCE", hookInstanceDesc));
        after.add(new InsnNode(Opcodes.SWAP));
        after.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, hookInterface, getAllHookName, getAllHookDesc, true));
        instructions.insert(call, after);
    }

    private boolean isGetWrapped(MethodInsnNode call, String hookDesc, String returnInternalName) {
        AbstractInsnNode previous = previousInstruction(call);
        if (previous == null || previous.getOpcode() != Opcodes.DUP_X1) {
            return false;
        }
        AbstractInsnNode swap = nextInstruction(call);
        if (swap == null || swap.getOpcode() != Opcodes.SWAP) {
            return false;
        }
        AbstractInsnNode fieldInsn = nextInstruction(swap);
        if (!(fieldInsn instanceof FieldInsnNode field) || !isHookInstanceRead(field)) {
            return false;
        }
        AbstractInsnNode dup = nextInstruction(field);
        if (dup == null || dup.getOpcode() != Opcodes.DUP_X2) {
            return false;
        }
        AbstractInsnNode pop = nextInstruction(dup);
        if (pop == null || pop.getOpcode() != Opcodes.POP) {
            return false;
        }
        AbstractInsnNode hookInsn = nextInstruction(pop);
        if (!(hookInsn instanceof MethodInsnNode hook)
                || hook.getOpcode() != Opcodes.INVOKEINTERFACE
                || !hook.itf
                || !hookInterface.equals(hook.owner)
                || !getHookName.equals(hook.name)
                || !hookDesc.equals(hook.desc)) {
            return false;
        }
        return nextInstruction(hook) instanceof TypeInsnNode cast
                && cast.getOpcode() == Opcodes.CHECKCAST
                && returnInternalName.equals(cast.desc);
    }

    private boolean isGetAllWrapped(MethodInsnNode call) {
        AbstractInsnNode fieldInsn = nextInstruction(call);
        if (!(fieldInsn instanceof FieldInsnNode field) || !isHookInstanceRead(field)) {
            return false;
        }
        AbstractInsnNode swap = nextInstruction(field);
        if (swap == null || swap.getOpcode() != Opcodes.SWAP) {
            return false;
        }
        return nextInstruction(swap) instanceof MethodInsnNode hook
                && hook.getOpcode() == Opcodes.INVOKEINTERFACE
                && hook.itf
                && hookInterface.equals(hook.owner)
                && getAllHookName.equals(hook.name)
                && getAllHookDesc.equals(hook.desc);
    }

    private boolean isHookInstanceRead(FieldInsnNode field) {
        return field.getOpcode() == Opcodes.GETSTATIC
                && hookOwner.equals(field.owner)
                && "INSTANCE".equals(field.name)
                && hookInstanceDesc.equals(field.desc);
    }

    private AbstractInsnNode previousInstruction(AbstractInsnNode instruction) {
        AbstractInsnNode previous = instruction.getPrevious();
        while (previous != null && previous.getOpcode() < 0) {
            previous = previous.getPrevious();
        }
        return previous;
    }

    private AbstractInsnNode nextInstruction(AbstractInsnNode instruction) {
        AbstractInsnNode next = instruction.getNext();
        while (next != null && next.getOpcode() < 0) {
            next = next.getNext();
        }
        return next;
    }
}
