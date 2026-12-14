package com.Harbinger.Spore.Core.agents.transformers;

import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.objectweb.asm.Opcodes.*;

public final class SporeNoExitTransformer extends AbstractSporeSafetyTransformer {
    public static final SporeNoExitTransformer INSTANCE = new SporeNoExitTransformer();

    private SporeNoExitTransformer() {}

    @Override
    protected boolean candidate(String owner, String name) {
        return ("java/lang/System".equals(owner) && "exit".equals(name))
                || ("java/lang/Runtime".equals(owner) && ("exit".equals(name) || "halt".equals(name)));
    }

    @Override
    protected boolean rewrite(ClassNode node, MethodNode method, MethodInsnNode call) {
        if (!"(I)V".equals(call.desc) || !candidate(call.owner, call.name)) return false;
        boolean system = "java/lang/System".equals(call.owner);
        if (call.getOpcode() != (system ? INVOKESTATIC : INVOKEVIRTUAL)) return false;
        // Evaluation has already happened. The receiver and the int each occupy one slot.
        method.instructions.set(call, new InsnNode(system ? POP : POP2));
        return true;
    }
}
