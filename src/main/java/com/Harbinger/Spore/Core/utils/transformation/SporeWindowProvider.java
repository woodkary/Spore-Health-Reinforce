package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.utils.LogUtil;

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
            initialized = true;
        } catch (Throwable failure) {
            // Optional provider: the transformation service must retry before publishing plugins.
            LogUtil.errorf("Early Spore protection is incomplete; service will retry: %s", failure);
        }
    }
    @Override
    public String name() {
        init();
        return "spore";
    }

    @Override
    public Runnable initialize(final String[] arguments) {
        init();
        return () -> {};
    }

    @Override
    public void updateFramebufferSize(final IntConsumer width, final IntConsumer height) {
        init();
    }

    @Override
    public long setupMinecraftWindow(final IntSupplier width, final IntSupplier height,
                                     final Supplier<String> title, final LongSupplier monitor) {
        init();
        return 0L;
    }

    @Override
    public boolean positionWindow(final Optional<Object> monitor, final IntConsumer width,
                                  final IntConsumer height, final IntConsumer x, final IntConsumer y) {
        init();
        return false;
    }

    @Override
    public <T> Supplier<T> loadingOverlay(final Supplier<?> minecraft, final Supplier<?> reload,
                                          final Consumer<Optional<Throwable>> exception, final boolean fade) {
        init();
        return null;
    }

    @Override
    public void updateModuleReads(final ModuleLayer layer) {
        init();
    }


    @Override
    public void periodicTick() {
        init();
    }

    @Override
    public String getGLVersion() {
        init();
        return "4.6";
    }
}
