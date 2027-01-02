package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.InstrumentationImplTransformUtil;
import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeHiddenCallSiteTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeIterableForEachTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeNoExitTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeNoProcessStartTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeSelfIntegrityTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeTransformingClassLoaderFilterTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeUnsafePutTransformer;
import com.Harbinger.Spore.Core.asmHooks.IUnsafePutHook;
import com.Harbinger.Spore.Core.asmHooks.SporeIterableForEachHook;
import com.Harbinger.Spore.Core.asmHooks.UnsafePutHook;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import com.Harbinger.Spore.Core.utils.SporeProtectedPrefixes;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookSpec;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteRewriter;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;
import org.objectweb.asm.ClassReader;

import java.util.Arrays;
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
        // Read pure-data prefixes without triggering InstrumentationImplTransformUtil.<clinit>
        // so the native java.dll IAT filter is armed BEFORE any Spore hidden-singleton bootstrap.
        String[] protectedPrefixes = SporeProtectedPrefixes.copy();
        try {
            if (!JVMTIPointerUtil.installNativeClassFileParserBypass()) {
                LogUtil.error("Native ClassFileParser DR0+VEH bypass was not installed during early bootstrap.");
            } else {
                LogUtil.logf("Native ClassFileParser DR0+VEH bypass armed in early bootstrap (hooked=%s).",
                        JVMTIPointerUtil.isNativeClassFileParserHooked());
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Native ClassFileParser bypass installation failed: %s", failure.getMessage());
        }
        try {
            if (!JVMTIPointerUtil.installNativeDefineClassFilter(protectedPrefixes)) {
                LogUtil.error("Native DefineClass filter was not installed; continuing with JVMTI/InstrumentationImpl filters.");
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Native DefineClass filter installation failed: %s", failure.getMessage());
        }
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.installJvmtiFilter(protectedPrefixes)) {
                LogUtil.error("Native JVMTI filter was not installed; continuing with InstrumentationImpl filter.");
            }
        } catch (Throwable failure) {
            LogUtil.errorf("Native JVMTI filter installation failed: %s", failure.getMessage());
        }
        InstrumentationImplTransformUtil.INSTANCE.ensureInstrumentationImpl();
    }

    private static void installLoader() {
        SporeFileSystemIntegrityGuard.scanAndRestoreAll();
        SporeTransformingClassLoaderFilterTransformer.INSTANCE.ensureInstalled();
        try {
            SporeSelfIntegrityTransformer.INSTANCE.ensureInstalled();
        } catch (Throwable failure) {
            LogUtil.errorf("SporeSelfIntegrityTransformer installation failed: %s", failure.getMessage());
        }
        try {
            IUnsafePutHook.class.getName();
            UnsafePutHook.class.getName();
            SporeUnsafePutTransformer.install();
        } catch (Throwable failure) {
            LogUtil.errorf("Early SporeUnsafePutTransformer installation failed: %s", failure.getMessage());
        }
        try {
            SporeIterableForEachHook.class.getName();
            SporeIterableForEachTransformer.ensureInstalled();
        } catch (Throwable failure) {
            LogUtil.errorf("Early SporeIterableForEachTransformer installation failed: %s", failure.getMessage());
        }
        installEarlyLookupDefineGuard();
    }

    private static void installEarlyLookupDefineGuard() {
        try {
            if (JVMTIPointerUtil.isNativeLookupDefineHookInstalled()) {
                return;
            }
            SelfTransformer unsafeTransformer = SporeUnsafePutTransformer.newHiddenDefineSelfTransformer();
            SelfTransformer callSiteTransformer = SporeHiddenCallSiteTransformer.newHiddenDefineSelfTransformer();
            boolean installed = JVMTIPointerUtil.installNativeLookupDefineHook(new IJVNTIPointer.LookupDefineCallback() {
                @Override
                public byte[] onBeforeLookupDefine(Class<?> lookup,
                                                   String name,
                                                   byte[] bytes,
                                                   boolean initialize,
                                                   int flags) {
                    return transformEarlyHiddenDefine(null, lookup, name, bytes, unsafeTransformer, callSiteTransformer);
                }

                @Override
                public void onAfterLookupDefine(Class<?> definedClass,
                                                Class<?> lookup,
                                                String name,
                                                byte[] effectiveBytes,
                                                int flags) {
                }
            });
            if (installed) {
                return;
            }
            // Fallback (2A): only use RegisterNatives(ClassLoader.defineClass0) if IAT installation failed.
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.hasExactClassReferences() || jvmti.isDefineClass0HookInstalled()) {
                return;
            }
            jvmti.installDefineClass0Hook(new IJVNTIPointer.DefineClass0Callback() {
                @Override
                public byte[] onBeforeDefine(ClassLoader loader,
                                             Class<?> lookup,
                                             String name,
                                             byte[] bytes,
                                             int off,
                                             int len,
                                             boolean initialize,
                                             int flags) {
                    if (bytes == null || len <= 0 || off < 0 || off + len > bytes.length) {
                        return null;
                    }
                    byte[] working = (off == 0 && len == bytes.length) ? bytes : Arrays.copyOfRange(bytes, off, off + len);
                    return transformEarlyHiddenDefine(loader, lookup, name, working, unsafeTransformer, callSiteTransformer);
                }

                @Override
                public void onAfterDefine(Class<?> definedClass, String name, byte[] effectiveBytes, int off, int len) {
                }
            });
        } catch (Throwable failure) {
            LogUtil.errorf("Early JVM_LookupDefineClass hook installation failed: %s", failure.getMessage());
        }
    }

    private static byte[] transformEarlyHiddenDefine(ClassLoader loader,
                                                     Class<?> lookup,
                                                     String name,
                                                     byte[] working,
                                                     SelfTransformer unsafeTransformer,
                                                     SelfTransformer callSiteTransformer) {
        if (working == null || working.length == 0) {
            return null;
        }
        if (lookup != null && SporeClassFilter.isOwnInternalName(lookup.getName().replace('.', '/'))) {
            return null;
        }
        String internalName = null;
        try {
            internalName = new ClassReader(working).getClassName();
        } catch (Throwable ignored) {
        }
        if (internalName == null && name != null) {
            internalName = name.replace('.', '/');
        }
        if (internalName == null || !SporeClassFilter.isInspectableHiddenDefineName(internalName)) {
            return null;
        }
        ClassLoader effectiveLoader = loader != null ? loader : (lookup == null ? null : lookup.getClassLoader());
        boolean modified = false;
        byte[] u = unsafeTransformer.transformClassByte(effectiveLoader, internalName, working);
        if (u != null && u.length > 0) {
            working = u;
            modified = true;
        }
        if (canLinkGameLayerHooks(effectiveLoader)) {
            byte[] c = callSiteTransformer.transformClassByte(effectiveLoader, internalName, working);
            if (c != null && c.length > 0) {
                working = c;
                modified = true;
            }
        }
        return modified ? working : null;
    }

    private static boolean canLinkGameLayerHooks(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        try {
            return loader.getResource("net/minecraft/world/entity/LivingEntity.class") != null;
        } catch (Throwable ignored) {
            return false;
        }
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
                LifeCycleCallSiteHookResolver.LambdaWrapSpec.class.getName();
                LifeCycleCallSiteHookSpec.class.getName();
                LifeCycleCallSiteRewriter.class.getName();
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
