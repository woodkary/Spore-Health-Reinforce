package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookSpec;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;

import java.util.Optional;
import java.util.function.*;

public final class SporeWindowProvider implements ISporeWP {
    static{
        init();
    }
    private static void init(){
        SporeClassFilter.class.getName();
        SuperNameCache.class.getName();
        LifeCycleCallSiteHookResolver.class.getName();
        LifeCycleCallSiteHookSpec.class.getName();
        SporeClassFilter.class.getName();
        InstrumentationImplTransformUtil.INSTANCE.inspectInstrumentationImpl();
        System.setProperty("spore:earlyTransformed", String.valueOf(true));
    }
    @Override
    public String name() {
        return "spore";
    }

    @Override
    public Runnable initialize(final String[] arguments) {
        return () -> {};
    }

    @Override
    public void updateFramebufferSize(final IntConsumer width, final IntConsumer height) {
        
    }

    @Override
    public long setupMinecraftWindow(final IntSupplier width, final IntSupplier height,
                                     final Supplier<String> title, final LongSupplier monitor) {
        return 0L;
    }

    @Override
    public boolean positionWindow(final Optional<Object> monitor, final IntConsumer width,
                                  final IntConsumer height, final IntConsumer x, final IntConsumer y) {
        return false;
    }

    @Override
    public <T> Supplier<T> loadingOverlay(final Supplier<?> minecraft, final Supplier<?> reload,
                                          final Consumer<Optional<Throwable>> exception, final boolean fade) {
        return null;
    }

    @Override
    public void updateModuleReads(final ModuleLayer layer) {
        
    }


    @Override
    public void periodicTick() {
        
    }

    @Override
    public String getGLVersion() {
        return "4.6";
    }
}
