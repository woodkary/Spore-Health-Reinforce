package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteRewriter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.lang.invoke.MethodHandle;

/**
 * Pure-ASM call-site transformer for dynamically defined hidden classes (and early {@code defineClass0}
 * interceptions). Reuses {@link LifeCycleCallSiteRewriter} so hidden classes cannot bypass
 * {@code SporeLifeCycleCallSitePlugin} when calling {@code getHealth()}, {@code isAlive()},
 * {@code MethodUtil.*}, or lifecycle lambdas.
 */
public final class SporeHiddenCallSiteTransformer implements SelfTransformer {
    private static final Class<?> TRANSFORM_CLASS =
            BytecodeUtil.resolveHiddenClassOrSelf(SporeHiddenCallSiteTransformer.class);
    private static MethodHandle constructor;

    public static SelfTransformer newSelfTransformer() {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor, TRANSFORM_CLASS, SporeHiddenCallSiteTransformer.class
        );
        if (constructor != null) {
            try {
                return (SelfTransformer) constructor.invoke();
            } catch (Throwable t) {
                LogUtil.errorf("failed to init hidden SporeHiddenCallSiteTransformer, %s", t.getMessage());
            }
        }
        return new SporeHiddenCallSiteTransformer();
    }

    public static SelfTransformer newHiddenDefineSelfTransformer() {
        return newSelfTransformer();
    }

    public SporeHiddenCallSiteTransformer() {
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 16) {
            return null;
        }
        if (className != null && !className.isEmpty() && !SporeClassFilter.isInspectableHiddenDefineName(className)) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            String internal = reader.getClassName();
            if (internal == null || !SporeClassFilter.isInspectableHiddenDefineName(internal)) {
                return null;
            }
            ClassNode node = new ClassNode();
            reader.accept(node, ClassReader.EXPAND_FRAMES);
            if (!LifeCycleCallSiteRewriter.rewriteClassNode(node, loader)) {
                return null;
            }
            ClassWriter writer = new SporeFrameClassWriter(
                    loader,
                    node,
                    ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS
            );
            node.accept(writer);
            return writer.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
