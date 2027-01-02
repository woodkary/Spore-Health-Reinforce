package com.Harbinger.Spore.Core;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.agents.transformers.SporeIterableForEachTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeSelfIntegrityTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeUnsafePutTransformer;
import com.Harbinger.Spore.Core.asmHooks.HiddenDefineHook;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeProtectedPrefixes;
import com.Harbinger.Spore.Core.utils.transformation.SporeEarlyTransformation;
import com.Harbinger.Spore.Core.utils.transformation.SporeFileSystemIntegrityGuard;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.ITransformationBootStrap;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.SporeTransformationBootStrap;
import cpw.mods.modlauncher.LaunchPluginHandler;
import cpw.mods.modlauncher.Launcher;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

public final class SporeMixinPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {

    }

    @Override
    public String getRefMapperConfig() {
        return "";
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {

    }

    @Override
    public List<String> getMixins() {
        return List.of();
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }

    private static void init(){
        Throwable.class.toString();
        try{
            Class.forName("java.lang.Throwable$WrappedPrintStream");
        }catch (ClassNotFoundException ignored){}
        String[] protectedPrefixes = SporeProtectedPrefixes.copy();
        try {
            boolean cfpReady = JVMTIPointerUtil.installNativeClassFileParserBypass();
            LogUtil.logf("Native ClassFileParser DR0+VEH bypass in SporeMixinPlugin: ready=%s hooked=%s hits=%d passthroughs=%d",
                    cfpReady,
                    JVMTIPointerUtil.isNativeClassFileParserHooked(),
                    JVMTIPointerUtil.getNativeClassFileParserBypassHits(),
                    JVMTIPointerUtil.getNativeClassFileParserBypassPassthroughs());
        } catch (Throwable e) {
            LogUtil.errorf("failed to install native ClassFileParser bypass, %s", e.getMessage());
        }
        try {
            if (!JVMTIPointerUtil.installNativeDefineClassFilter(protectedPrefixes)) {
                LogUtil.error("Native DefineClass filter was not installed during SporeMixinPlugin.init; continuing.");
            }
        } catch (Throwable e) {
            LogUtil.errorf("failed to install native DefineClass filter, %s", e.getMessage());
        }
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.installJvmtiFilter(protectedPrefixes)) {
                LogUtil.error("Native JVMTI filter was not installed during SporeMixinPlugin.init; continuing with fallback.");
            }
        } catch (Throwable e) {
            LogUtil.errorf("failed to install native JVMTI filter, %s", e.getMessage());
        }
        ClassLoader classLoader = SporeMixinPlugin.class.getClassLoader();
        if (classLoader != null) {
            try {
                BytecodeUtil.deffineneClazz(classLoader, "com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil");
            } catch (Throwable e) {
                LogUtil.errorf("failed to load agents transformer class");
            }
        }
        // Repair any UnionFileSystemProvider / ModuleReference tampering installed after MC-BOOTSTRAP
        // and ensure stream-layer integrity guard is armed in the game layer as well.
        try {
            SporeFileSystemIntegrityGuard.scanAndRestoreAll();
        } catch (Throwable ignored) {
        }
        try {
            SporeSelfIntegrityTransformer.INSTANCE.ensureInstalled();
        } catch (Throwable e) {
            LogUtil.errorf("failed to install SporeSelfIntegrityTransformer, %s", e.getMessage());
        }
        if(classLoader!=null) {
            try {
                BytecodeUtil.deffineneClazz(classLoader,"com.Harbinger.Spore.Core.asmHooks.HiddenDefineHook");
            } catch (Throwable e) {
                LogUtil.errorf("failed to load agents transformer class");
            }
        }
        HiddenDefineHook.inspectHiddenDefine();

        InstrumentationImplTransformUtil.INSTANCE.inspectInstrumentationImpl();

        // Define the hook API/implementation before installing the class-load
        // transformer, because injected bytecode resolves these symbols while
        // classes are being linked by the bootstrap and mod class loaders.
        if (classLoader != null) {
            try {
                BytecodeUtil.deffineneClazz(classLoader, "com.Harbinger.Spore.Core.asmHooks.IUnsafePutHook");
                BytecodeUtil.deffineneClazz(classLoader, "com.Harbinger.Spore.Core.asmHooks.UnsafePutHook");
                BytecodeUtil.deffineneClazz(classLoader, "com.Harbinger.Spore.Core.asmHooks.SporeIterableForEachHook");
            } catch (Throwable e) {
                LogUtil.errorf("failed to load Unsafe put / Iterable forEach hook classes, %s", e.getMessage());
            }
        }
        try {
            SporeUnsafePutTransformer.install();
        } catch (Throwable e) {
            LogUtil.errorf("failed to install Unsafe put transformer, %s", e.getMessage());
            LogUtil.printStackTrace(e);
        }
        try {
            SporeIterableForEachTransformer.ensureInstalled();
        } catch (Throwable e) {
            LogUtil.errorf("failed to install Iterable forEach transformer, %s", e.getMessage());
            LogUtil.printStackTrace(e);
        }

        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return;
        }
        // Dev and dedicated launches may not put our transformation service in the boot layer.
        // Install the loader guard before publishing plugins that resolve our own helper classes.
        SporeEarlyTransformation.ensureInstalled();
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
    }
    static{
        init();
    }
}
