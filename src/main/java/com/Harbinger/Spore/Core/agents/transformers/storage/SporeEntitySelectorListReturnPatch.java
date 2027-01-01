package com.Harbinger.Spore.Core.agents.transformers.storage;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Objects;

/**
 * Named method patch modeled after {@code EntitySelectorListReturnPatch} that routes every
 * {@code ARETURN} through an {@code IEntityStorageHooks} return-filtering bridge while spilling
 * the return value into a fresh local so operand stacks beneath the return value stay intact.
 */
public final class SporeEntitySelectorListReturnPatch implements Opcodes {
    public static final String HOOK_ENTRY = "com/Harbinger/Spore/Core/entityStorages/retransform/EntityStorageHooks";
    public static final String HOOK_INTERFACE = "com/Harbinger/Spore/Core/entityStorages/retransform/IEntityStorageHooks";
    public static final String LIST_DESCRIPTOR = "(Ljava/util/List;)Ljava/util/List;";
    public static final String COLLECTION_DESCRIPTOR = "(Ljava/util/Collection;)Ljava/util/Collection;";
    public static final String OBJECT_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/lang/Object;";

    private final String hookMethodName;
    private final String hookMethodDescriptor;
    private final String checkCastInternalName;

    public SporeEntitySelectorListReturnPatch(String hookMethodName,
                                              String hookMethodDescriptor,
                                              String checkCastInternalName) {
        this.hookMethodName = Objects.requireNonNull(hookMethodName);
        this.hookMethodDescriptor = Objects.requireNonNull(hookMethodDescriptor);
        this.checkCastInternalName = checkCastInternalName;
    }

    public static SporeEntitySelectorListReturnPatch forSelectorList() {
        return new SporeEntitySelectorListReturnPatch("filterSelectorList", LIST_DESCRIPTOR, null);
    }

    public static SporeEntitySelectorListReturnPatch forSelectorCollection() {
        return new SporeEntitySelectorListReturnPatch("filterSelectorCollection", COLLECTION_DESCRIPTOR, null);
    }

    public static SporeEntitySelectorListReturnPatch forRequiredEntities() {
        return new SporeEntitySelectorListReturnPatch("filterRequiredEntities", COLLECTION_DESCRIPTOR, null);
    }

    public static SporeEntitySelectorListReturnPatch forRequiredPlayers() {
        return new SporeEntitySelectorListReturnPatch("filterRequiredPlayers", COLLECTION_DESCRIPTOR, null);
    }

    public static SporeEntitySelectorListReturnPatch forRequiredSingleEntity(String returnInternalName) {
        return new SporeEntitySelectorListReturnPatch("filterRequiredSingleEntity", OBJECT_DESCRIPTOR, returnInternalName);
    }

    public static SporeEntitySelectorListReturnPatch forRequiredSinglePlayer(String returnInternalName) {
        return new SporeEntitySelectorListReturnPatch("filterRequiredSinglePlayer", OBJECT_DESCRIPTOR, returnInternalName);
    }

    public boolean apply(MethodNode method) {
        if (method == null || method.instructions == null) {
            return false;
        }
        boolean modified = false;
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (instruction.getOpcode() != ARETURN) {
                continue;
            }
            int local = method.maxLocals;
            method.maxLocals += Type.getType(Object.class).getSize();
            InsnList filter = new InsnList();
            filter.add(new VarInsnNode(ASTORE, local));
            filter.add(new FieldInsnNode(GETSTATIC, HOOK_ENTRY, "INSTANCE", "L" + HOOK_INTERFACE + ";"));
            filter.add(new VarInsnNode(ALOAD, local));
            filter.add(new MethodInsnNode(INVOKEINTERFACE, HOOK_INTERFACE, hookMethodName, hookMethodDescriptor, true));
            if (checkCastInternalName != null && !checkCastInternalName.isEmpty()) {
                filter.add(new TypeInsnNode(CHECKCAST, checkCastInternalName));
            }
            method.instructions.insertBefore(instruction, filter);
            modified = true;
        }
        return modified;
    }
}
