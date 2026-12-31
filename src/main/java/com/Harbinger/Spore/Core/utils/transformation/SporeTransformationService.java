package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.transformers.SporeIterableForEachTransformer;
import com.Harbinger.Spore.Core.utils.*;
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
        SporeEarlyTransformation.ensureInstalled();
        SporeIterableForEachTransformer.ensureInstalled();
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
        SporeEarlyTransformation.ensureInstalled();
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
        SporeEarlyTransformation.ensureInstalled();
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
        SporeEarlyTransformation.ensureInstalled();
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
        SporeEarlyTransformation.ensureInstalled();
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
        SporeEarlyTransformation.ensureInstalled();
        SporeIterableForEachTransformer.ensureInstalled();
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
        init();
        LogUtil.log("SporeTransformationService early protections confirmed");
    }

}
