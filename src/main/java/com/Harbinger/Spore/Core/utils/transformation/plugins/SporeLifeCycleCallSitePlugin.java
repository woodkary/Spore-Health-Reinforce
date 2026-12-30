package com.Harbinger.Spore.Core.utils.transformation.plugins;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.util.EnumSet;

public final class SporeLifeCycleCallSitePlugin implements ILaunchPluginService {
    @Override
    public String name() {
        return "SporeLifeCycleCallSitePlugin";
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty, String reason) {
        if (isEmpty) {
            return EnumSet.noneOf(Phase.class);
        }
        if ("mixin".equals(reason) || "computing_frames".equals(reason)) {
            return EnumSet.of(Phase.BEFORE);
        }
        return EnumSet.of(Phase.BEFORE, Phase.AFTER);
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty) {
        return handlesClass(classType, isEmpty, null);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        return processClass(phase, classNode, classType, null);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType, String reason) {
        if (classNode == null || classNode.name == null) {
            return false;
        }
        if (phase != Phase.BEFORE && phase != Phase.AFTER) {
            return false;
        }
        if (phase == Phase.AFTER && ("mixin".equals(reason) || "computing_frames".equals(reason))) {
            return false;
        }
        return LifeCycleCallSiteRewriter.rewriteClassNode(classNode, getClass().getClassLoader());
    }

    @Override
    public int processClassWithFlags(Phase phase, ClassNode classNode, Type classType, String reason) {
        return processClass(phase, classNode, classType, reason)
                ? ComputeFlags.COMPUTE_FRAMES
                : ComputeFlags.NO_REWRITE;
    }
}
