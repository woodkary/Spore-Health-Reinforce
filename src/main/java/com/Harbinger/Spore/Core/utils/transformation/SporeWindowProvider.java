package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.transformers.SporeIterableForEachTransformer;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.ITransformationBootStrap;
import com.Harbinger.Spore.Core.utils.transformation.transBootStrap.SporeTransformationBootStrap;
import cpw.mods.modlauncher.LaunchPluginHandler;
import cpw.mods.modlauncher.Launcher;

import java.util.Optional;
import java.util.function.*;

public final class SporeWindowProvider implements ISporeWP {
    private static volatile boolean initialized;
    static{
        init();
    }
    private static void init(){
        if (initialized) return;
        try {
            SporeEarlyTransformation.ensureInstalled();
            SporeIterableForEachTransformer.ensureInstalled();
            initialized = true;
        } catch (Throwable failure) {
            // Optional provider: the transformation service must retry before publishing plugins.
            LogUtil.errorf("Early Spore protection is incomplete; service will retry: %s", failure);
        }
    }
    private static void initHandler(){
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
    public String name() {
        init();
        initHandler();
        return "spore";
    }

    @Override
    public Runnable initialize(final String[] arguments) {
        init();
        initHandler();
        return () -> {};
    }

    @Override
    public void updateFramebufferSize(final IntConsumer width, final IntConsumer height) {
        init();
        initHandler();
    }

    @Override
    public long setupMinecraftWindow(final IntSupplier width, final IntSupplier height,
                                     final Supplier<String> title, final LongSupplier monitor) {
        init();
        initHandler();
        return 0L;
    }

    @Override
    public boolean positionWindow(final Optional<Object> monitor, final IntConsumer width,
                                  final IntConsumer height, final IntConsumer x, final IntConsumer y) {
        init();
        initHandler();
        return false;
    }

    @Override
    public <T> Supplier<T> loadingOverlay(final Supplier<?> minecraft, final Supplier<?> reload,
                                          final Consumer<Optional<Throwable>> exception, final boolean fade) {
        init();
        initHandler();
        return null;
    }

    @Override
    public void updateModuleReads(final ModuleLayer layer) {
        init();
        initHandler();
    }


    @Override
    public void periodicTick() {
        init();
        initHandler();
    }

    @Override
    public String getGLVersion() {
        init();
        initHandler();
        return "4.6";
    }
}
