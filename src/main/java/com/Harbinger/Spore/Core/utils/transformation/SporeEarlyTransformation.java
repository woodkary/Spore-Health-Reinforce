package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.agents.transformers.SporeNoExitTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeNoProcessStartTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeTransformingClassLoaderFilterTransformer;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookSpec;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;

import java.util.function.Supplier;

/** Shared by the early window provider and the mandatory transformation service fallback. */
public final class SporeEarlyTransformation {
    // Interned strings and string-valued System properties are shared across defining loaders.
    // Keep the private receipt distinct from the public flag (including flags from older versions).
    private static final String LOCK = "spore:earlyTransformation:lock:v1".intern();
    private static final String STATE = "spore:earlyTransformation:confirmed:v1";
    private static final String SUCCESS = "spore:earlyTransformed";
    private static final String EXIT = "spore:earlyTransformation:noExit:v1";
    private static final String PROCESS = "spore:earlyTransformation:noProcessStart:v1";
    private static boolean warnedBackend;

    private SporeEarlyTransformation() { }

    public static void ensureInstalled() {
        ensureInstalled(SporeEarlyTransformation::installInstrumentation, JVMTIPointerUtil::newInstance,
                SporeEarlyTransformation::installLoader);
    }

    private static void installInstrumentation() {
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.installJvmtiFilter(InstrumentationImplTransformUtil.protectedPackagePrefixes())) {
                LogUtil.error("Native JVMTI filter was not installed; continuing with InstrumentationImpl filter.");
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Native JVMTI filter installation failed: %s", failure.getMessage());
        }
        InstrumentationImplTransformUtil.INSTANCE.ensureInstrumentationImpl();
    }

    private static void installLoader() {
        SporeTransformingClassLoaderFilterTransformer.INSTANCE.ensureInstalled();
    }

    static void ensureInstalled(Runnable instrumentation, Runnable loader) {
        ensureInstalled(instrumentation, null, loader);
    }

    static void ensureInstalled(Runnable instrumentation, Supplier<IJVNTIPointer> backend, Runnable loader) {
        // synchronized alone is reentrant, including through another copy of this class.
        if (Thread.holdsLock(LOCK)) {
            throw new IllegalStateException("Reentrant Spore early transformation initialization");
        }
        synchronized (LOCK) {
            String state = System.getProperty(STATE);
            boolean complete = "complete".equals(state);
            if (!complete) System.clearProperty(SUCCESS);
            try {
                if (!complete && !"instrumentation".equals(state)) {
                    instrumentation.run();
                    System.setProperty(STATE, "instrumentation");
                }
            } finally {
                // Also report a missing JNI backend when the mandatory first stage itself fails.
                //if (backend != null) installSafety(backend);
            }
            if (!complete) {
                loader.run();
                SporeClassFilter.class.getName();
                SuperNameCache.class.getName();
                LifeCycleCallSiteHookResolver.class.getName();
                LifeCycleCallSiteHookResolver.InterfaceInspectResult.class.getName();
                LifeCycleCallSiteHookSpec.class.getName();
                System.setProperty(STATE, "complete");
            }
            System.setProperty(SUCCESS, "true");
        }
    }

    private static void installSafety(Supplier<IJVNTIPointer> backend) {
        try {
            boolean exit = Boolean.getBoolean(EXIT);
            boolean process = Boolean.getBoolean(PROCESS);
            if (exit && process) return;
            IJVNTIPointer pointer = backend.get();
            if (pointer == null || !pointer.hasExactClassReferences()) {
                if (!warnedBackend) {
                    warnedBackend = true;
                    System.err.println("Spore safety filters lack full JNI callbacks. JNA only sees bootstrap classes.");
                }
                return;
            }
            if (!exit) register(pointer, EXIT);
            if (!process) register(pointer, PROCESS);
        } catch (Throwable failure) {
            if (!warnedBackend) {
                warnedBackend = true;
                System.err.println("Spore safety filters could not obtain JNI callbacks: " + failure.getClass().getName());
            }
        }
    }

    private static void register(IJVNTIPointer pointer, String receipt) {
        try {
            if (EXIT.equals(receipt)) {
                pointer.addTransformer(SporeNoExitTransformer.class, SporeNoExitTransformer.INSTANCE);
            } else {
                pointer.addTransformer(SporeNoProcessStartTransformer.class, SporeNoProcessStartTransformer.INSTANCE);
            }
            if (!pointer.isTransformerHookInstalled()) throw new IllegalStateException("No JVMTI hook");
            System.setProperty(receipt, "true");
        } catch (Throwable failure) {
            System.err.println("Spore did not confirm " + receipt + " (" + failure.getClass().getName() + ")");
        }
    }
}
