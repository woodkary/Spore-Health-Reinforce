package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.agents.transformers.SporeTransformingClassLoaderFilterTransformer;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookSpec;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;

/** Shared by the early window provider and the mandatory transformation service fallback. */
public final class SporeEarlyTransformation {
    // Interned strings and string-valued System properties are shared across defining loaders.
    // Keep the private receipt distinct from the public flag (including flags from older versions).
    private static final String LOCK = "spore:earlyTransformation:lock:v1".intern();
    private static final String STATE = "spore:earlyTransformation:confirmed:v1";
    private static final String SUCCESS = "spore:earlyTransformed";

    private SporeEarlyTransformation() { }

    public static void ensureInstalled() {
        ensureInstalled(SporeEarlyTransformation::installInstrumentation, SporeEarlyTransformation::installLoader);
    }

    private static void installInstrumentation() {
        InstrumentationImplTransformUtil.INSTANCE.ensureInstrumentationImpl();
    }

    private static void installLoader() {
        SporeTransformingClassLoaderFilterTransformer.INSTANCE.ensureInstalled();
    }

    static void ensureInstalled(Runnable instrumentation, Runnable loader) {
        // synchronized alone is reentrant, including through another copy of this class.
        if (Thread.holdsLock(LOCK)) {
            throw new IllegalStateException("Reentrant Spore early transformation initialization");
        }
        synchronized (LOCK) {
            if ("complete".equals(System.getProperty(STATE))) {
                System.setProperty(SUCCESS, "true");
                return;
            }
            System.clearProperty(SUCCESS);
            if (!"instrumentation".equals(System.getProperty(STATE))) {
                instrumentation.run();
                System.setProperty(STATE, "instrumentation");
            }
            loader.run();
            SporeClassFilter.class.getName();
            SuperNameCache.class.getName();
            LifeCycleCallSiteHookResolver.class.getName();
            LifeCycleCallSiteHookSpec.class.getName();
            System.setProperty(STATE, "complete");
            System.setProperty(SUCCESS, "true");
        }
    }
}
