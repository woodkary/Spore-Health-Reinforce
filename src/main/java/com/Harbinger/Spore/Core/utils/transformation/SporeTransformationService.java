package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookSpec;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.ITransformationBootStrap;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.SporeTransformationBootStrap;
import cpw.mods.modlauncher.*;
import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.ITransformer;
import cpw.mods.modlauncher.api.IncompatibleEnvironmentException;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Set;

public final class SporeTransformationService implements ISporeTransformationService {
    public SporeTransformationService() {
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return;
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
    }

    @Override
    public @NotNull String name() {
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return "SporeTransformationService";
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return "SporeTransformationService";
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
        return "SporeTransformationService";
    }

    @Override
    public void initialize(IEnvironment environment) {
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return;
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
    }

    @Override
    public void onLoad(IEnvironment env, Set<String> otherServices) {
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return;
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
    }

    @Override
    public @NotNull List<ITransformer> transformers() {
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return List.of();
        }
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return List.of();
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.wrapLaunchPluginHandler(handler);
        return List.of();
    }
    private static void init(){
        if(!Boolean.getBoolean("spore:earlyTransformed")) {
            SporeClassFilter.class.getName();
            SuperNameCache.class.getName();
            LifeCycleCallSiteHookResolver.class.getName();
            LifeCycleCallSiteHookSpec.class.getName();
            SporeClassFilter.class.getName();
            InstrumentationImplTransformUtil.INSTANCE.inspectInstrumentationImpl();
        }
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        KlassPointerUtil.INSTANCE.replaceClass(launcher,Launcher.class,"",0,0.0f);
        Object value = ClassUtil.getFieldValue(Launcher.class, launcher, "launchPlugins");
        if (!(value instanceof LaunchPluginHandler handler)) {
            return;
        }
        ITransformationBootStrap bootstrap = SporeTransformationBootStrap.INSTANCE;
        bootstrap.initPluginsMap(handler);
        bootstrap.coexistenceCoreAndMod();
        bootstrap.wrapLaunchPluginHandler(handler);
    }
    static{
        LogUtil.log("Initializing SporeTransformationService");
        init();
    }

}
