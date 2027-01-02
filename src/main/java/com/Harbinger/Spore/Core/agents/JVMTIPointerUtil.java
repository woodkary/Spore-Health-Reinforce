package com.Harbinger.Spore.Core.agents;

import com.Harbinger.Spore.Core.agents.transformers.RetransformCallbackObserver;
import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeNativeBridgeLoader;
import com.Harbinger.Spore.Core.jvmti.JvmtiMethod;
import com.Harbinger.Spore.Core.utils.JvmtiCapabilities;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.sun.jna.Callback;
import com.sun.jna.Function;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.File;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import sun.misc.Unsafe;

public final class JVMTIPointerUtil implements IJVNTIPointer {
    private static final int JVMTI_ENABLE = 1;
    private static final int JVMTI_EVENT_CLASS_FILE_LOAD_HOOK = 54;
    private static final int JVMTI_VERSION_1_2 = 0x30010200;
    private static final int JAVA_VM_GET_ENV_INDEX = 6;
    public static final String PROP_VM_REDEFINE_DISABLE = "spore.vmRedefine.disable";
    public static final String PROP_VM_REDEFINE_MAX_TIER = "spore.vmRedefine.maxTier";
    private static IJVNTIPointer INSTANCE;
    private static volatile boolean nativeBackendUnavailable;
    private static volatile boolean nativeBridgeLoaded;
    private static volatile long threadEetopOffset = -1L;
    private static volatile Unsafe cachedUnsafe;
    private static volatile AtomicReference<Predicate<Object>> fallbackSharedIterableFilterHolder;
    public static synchronized IJVNTIPointer newInstance() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        if (isNativeBackendAvailable()) {
            INSTANCE = new JVMTIPointerUtil(Pointer.NULL, true);
            return INSTANCE;
        }
        return newInstance(Pointer.NULL);
    }
    public static synchronized IJVNTIPointer newInstance(Pointer pointer) {
        if (INSTANCE == null) {
            Pointer envPointer = normalizeJvmtiEnvPointer(pointer);
            if (isNullStatic(envPointer)) {
                LogUtil.error("JVMTI env pointer is unavailable.");
                return null;
            }
            INSTANCE = new JVMTIPointerUtil(envPointer, false);
        }
        return INSTANCE;
    }
    private final Pointer jvmti;
    private final boolean nativeBackend;
    private final CopyOnWriteArrayList<SelfTransformer> transformers = new CopyOnWriteArrayList<>();
    private final Map<Class<?>, SelfTransformer> builtInTransformers = new IdentityHashMap<>();
    private final CopyOnWriteArrayList<SelfTransformer> defineClassTransformers = new CopyOnWriteArrayList<>();
    private final Map<Class<?>, SelfTransformer> builtInDefineClassTransformers = new IdentityHashMap<>();
    private String activeDefineClassHint = "";
    private boolean defineClassHintWidened;
    private final ThreadLocal<RetransformRequest> activeRequest = new ThreadLocal<>();
    private volatile boolean capabilitiesAdded;
    private volatile boolean eventCallbacksSet;
    private volatile boolean classFileLoadHookEnabled;
    private volatile DefineClass0Callback defineClass0Callback;
    private ClassFileLoadHookCallback classFileLoadHookCallback;
    private JvmtiEventCallbacks eventCallbacks;

    public JVMTIPointerUtil(Pointer pointer) {
        this(pointer, false);
    }

    private JVMTIPointerUtil(Pointer pointer, boolean nativeBackend) {
        this.jvmti = pointer;
        this.nativeBackend = nativeBackend;
    }

    @Override
    public IJVNTIPointer addTransformer(SelfTransformer transformer) {
        return addTransformer(null, transformer);
    }

    @Override
    public synchronized IJVNTIPointer addTransformer(Class<?> registrationKey, SelfTransformer transformer) {
        if (transformer == null) {
            return this;
        }
        if (registrationKey != null) {
            SelfTransformer registered = builtInTransformers.putIfAbsent(registrationKey, transformer);
            if (registered != null) {
                transformer = registered;
            }
        }
        transformers.addIfAbsent(transformer);
        setEventNotificationMode();
        return this;
    }

    @Override
    public Class<?>[] getAllLoadedClasses() {
        if (!nativeBackend) {
            // GetLoadedClasses returns local JNI references. A JNA function
            // call cannot keep those references alive after its native frame.
            throw new UnsupportedOperationException("Loaded class identities require the JNI bridge");
        }
        Class<?>[] loaded = getAllLoadedClasses0();
        if (loaded == null || loaded.length == 0) {
            throw new IllegalStateException("JVMTI GetLoadedClasses returned no classes");
        }
        for (Class<?> target : loaded) {
            if (target == null) {
                throw new IllegalStateException("JVMTI GetLoadedClasses returned an incomplete class list");
            }
        }
        return loaded;
    }

    @Override
    public boolean hasExactClassReferences() {
        return nativeBackend;
    }

    @Override
    public Class<?> currentRetransformClass(ClassLoader loader, String internalName) {
        RetransformRequest request = activeRequest.get();
        return request == null ? null : request.findTarget(loader, internalName);
    }

    @Override
    public boolean canRepairHiddenClassSelfReferences() {
        if (!nativeBackend) return false;
        try { return hiddenClassRepairVersion0() >= 1; }
        catch (LinkageError unavailable) { return false; }
    }

    @Override
    public boolean reassertClassFileLoadHook() {
        if (nativeBackend) {
            try {
                if (reassertClassFileLoadHook0()) {
                    classFileLoadHookEnabled = true;
                    return true;
                }
            } catch (UnsatisfiedLinkError ignored) {
            } catch (Throwable failure) {
                LogUtil.errorf("Native CFLH re-assertion failed: %s", failure.getMessage());
            }
        }
        setEventNotificationMode();
        return isTransformerHookInstalled();
    }

    @Override
    public boolean installDefineClass0Hook(DefineClass0Callback callback) {
        if (!nativeBackend || callback == null) {
            return false;
        }
        this.defineClass0Callback = callback;
        try {
            return installDefineClass0Hook0(this);
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Native defineClass0 hook unavailable in bridge: %s", missing.getMessage());
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to install native defineClass0 hook: %s", failure.getMessage());
            return false;
        }
    }

    @Override
    public boolean isDefineClass0HookInstalled() {
        if (!nativeBackend) {
            return false;
        }
        try {
            return isDefineClass0HookInstalled0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        }
    }

    @Override
    public boolean isJniTableIntact() {
        if (!nativeBackend) {
            return true;
        }
        try {
            return isJniTableIntact0();
        } catch (UnsatisfiedLinkError missing) {
            return true;
        }
    }

    @SuppressWarnings("unused") // Invoked from native spore_defineClass0_hook
    byte[] onBeforeDefineClass0(ClassLoader loader,
                                Class<?> lookup,
                                String name,
                                byte[] bytes,
                                int off,
                                int len,
                                boolean initialize,
                                int flags) {
        DefineClass0Callback cb = this.defineClass0Callback;
        if (cb == null) {
            return null;
        }
        try {
            return cb.onBeforeDefine(loader, lookup, name, bytes, off, len, initialize, flags);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unused") // Invoked from native spore_defineClass0_hook
    void onAfterDefineClass0(Class<?> definedClass,
                             String name,
                             byte[] bytes,
                             int off,
                             int len) {
        DefineClass0Callback cb = this.defineClass0Callback;
        if (cb == null || definedClass == null) {
            return;
        }
        try {
            cb.onAfterDefine(definedClass, name, bytes, off, len);
        } catch (Throwable ignored) {
        }
    }

    private static String[] normalizeProtectedPrefixes(String[] protectedPrefixes, String filterName) {
        if (protectedPrefixes == null || protectedPrefixes.length == 0) {
            LogUtil.errorf("%s requires at least one protected package prefix.", filterName);
            return null;
        }
        String[] normalized = new String[protectedPrefixes.length];
        for (int i = 0; i < protectedPrefixes.length; i++) {
            String prefix = protectedPrefixes[i];
            if (prefix == null || prefix.isEmpty()) {
                LogUtil.errorf("%s prefix[%d] must be non-empty; skipping installation.", filterName, i);
                return null;
            }
            normalized[i] = prefix.replace('.', '/');
        }
        return normalized;
    }

    /**
     * Installs the native java.dll IAT + clean bypass trampoline filter on
     * {@code JVM_DefineClassWithSource} and {@code JVM_LookupDefineClass}.
     * Deliberately independent of JVMTI availability so protection stays active
     * even if a third-party native agent disabled or killed JVMTI.
     */
    public static boolean installNativeDefineClassFilter(String[] protectedPrefixes) {
        String[] normalized = normalizeProtectedPrefixes(protectedPrefixes, "Native DefineClass filter");
        if (normalized == null) {
            return false;
        }
        ensureNativeBridgeLoaded();
        try {
            boolean installed = installDefineClassFilter0(normalized);
            if (installed) {
                com.Harbinger.Spore.Core.utils.LookupDefineClassGuard.updateActiveNativeFilterPrefixes(normalized);
            } else {
                LogUtil.error("Native DefineClass filter probe or installation failed.");
            }
            return installed;
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Native DefineClass filter is unavailable in installed bridge: %s", missing.getMessage());
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Native DefineClass filter installation failed: %s", failure.getMessage());
            LogUtil.printStackTrace(failure);
            return false;
        }
    }

    public static boolean isNativeDefineClassFilterInstalled() {
        ensureNativeBridgeLoaded();
        try {
            return isDefineClassFilterInstalled0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to query native DefineClass filter status: %s", failure.getMessage());
            return false;
        }
    }

    /**
     * Installs (or attaches to) the process-wide DR0+VEH ClassFileParser::ClassFileParser
     * clean-trampoline bypass without modifying any bytes of jvm.dll.
     */
    public static boolean installNativeClassFileParserBypass() {
        ensureNativeBridgeLoaded();
        if (!nativeBridgeLoaded) {
            return false;
        }
        try {
            return installClassFileParserBypass0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Native ClassFileParser bypass installation failed: %s", failure.getMessage());
            return false;
        }
    }

    public static boolean isNativeClassFileParserBypassReady() {
        if (!nativeBridgeLoaded) {
            return false;
        }
        try {
            return isClassFileParserBypassReady0();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isNativeClassFileParserHooked() {
        if (!nativeBridgeLoaded) {
            return false;
        }
        try {
            return isClassFileParserHooked0();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static long getNativeClassFileParserBypassHits() {
        if (!nativeBridgeLoaded) {
            return 0L;
        }
        try {
            return classFileParserBypassHitCount0();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static long getNativeClassFileParserBypassPassthroughs() {
        if (!nativeBridgeLoaded) {
            return 0L;
        }
        try {
            return classFileParserBypassPassthroughCount0();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * Fast, zero-bootstrap-side-effect scope entry for {@code ClassUtil} / {@code HiddenClassDefiner}.
     * Computes FNV-1a 64-bit hash in pure Java and arms the per-thread DR0..DR3 execution breakpoint
     * ONLY if the native bridge is already loaded in this ClassLoader.
     */
    public static int enterClassFileParserBypassIfLoaded(byte[] classBytes) {
        if (!nativeBridgeLoaded || classBytes == null || classBytes.length < 16) {
            return 0;
        }
        try {
            long h = 0xcbf29ce484222325L;
            for (int i = 0, n = classBytes.length; i < n; i++) {
                h ^= (classBytes[i] & 0xFFL);
                h *= 0x100000001b3L;
            }
            return enterClassFileParserBypassHash0(classBytes.length, h);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int enterClassFileParserBypassAllIfLoaded() {
        if (!nativeBridgeLoaded) {
            return 0;
        }
        try {
            return enterClassFileParserBypassAll0();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static void leaveClassFileParserBypassIfLoaded(int token) {
        if (token <= 0 || !nativeBridgeLoaded) {
            return;
        }
        try {
            leaveClassFileParserBypass0(token);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Non-triggering fast check indicating whether this ClassLoader has already loaded
     * {@code sporeTransformerBridge.dll}. Never triggers {@code SporeNativeBridge.<clinit>}.
     */
    public static boolean isNativeBridgeLoadedFast() {
        return nativeBridgeLoaded;
    }

    /**
     * Invokes the native {@code JVM_LookupDefineClass} / {@code ClassLoader.defineClass0}
     * integrity probe ONLY if the native bridge is already loaded in this ClassLoader.
     * Returns {@code 0} without loading {@code SporeNativeBridge} when not yet loaded.
     */
    public static int inspectNativeLookupDefineClassHookIfLoaded() {
        if (!nativeBridgeLoaded) {
            return 0;
        }
        try {
            return inspectLookupDefineClassHook0();
        } catch (UnsatisfiedLinkError missing) {
            return 0;
        } catch (Throwable failure) {
            return 0;
        }
    }

    /**
     * Loads the native bridge if needed and runs the native {@code JVM_LookupDefineClass}
     * integrity probe. Do not call from {@code ClassUtil.deffineneHiddenClazz} bootstrap paths.
     */
    public static int inspectNativeLookupDefineClassHook() {
        ensureNativeBridgeLoaded();
        try {
            return inspectLookupDefineClassHook0();
        } catch (UnsatisfiedLinkError missing) {
            return 0;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to inspect native LookupDefineClass hook: %s", failure.getMessage());
            return 0;
        }
    }

    @Override
    public boolean installDefineClassFilter(String[] protectedPrefixes) {
        if (!nativeBackend) {
            return false;
        }
        return installNativeDefineClassFilter(protectedPrefixes);
    }

    @Override
    public boolean isDefineClassFilterInstalled() {
        if (!nativeBackend) {
            return false;
        }
        return isNativeDefineClassFilterInstalled();
    }

    /**
     * Returns the process-wide shared {@code AtomicReference<Predicate<Object>>} holder used by
     * {@code SporeIterableForEachHook} across SERVICE/PLUGIN and GAME ClassLoaders.
     */
    @SuppressWarnings("unchecked")
    public static AtomicReference<Predicate<Object>> getOrCreateSharedIterableFilterHolder() {
        AtomicReference<Predicate<Object>> candidate = fallbackSharedIterableFilterHolder;
        if (candidate == null) {
            synchronized (JVMTIPointerUtil.class) {
                candidate = fallbackSharedIterableFilterHolder;
                if (candidate == null) {
                    candidate = new AtomicReference<>();
                    fallbackSharedIterableFilterHolder = candidate;
                }
            }
        }
        try {
            ensureNativeBridgeLoaded();
            if (nativeBridgeLoaded) {
                Object shared = getOrInitSharedIterableFilterHolder0(candidate);
                if (shared instanceof AtomicReference<?> ref) {
                    AtomicReference<Predicate<Object>> typed = (AtomicReference<Predicate<Object>>) ref;
                    fallbackSharedIterableFilterHolder = typed;
                    return typed;
                }
            }
        } catch (UnsatisfiedLinkError ignored) {
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to obtain native shared iterable filter holder: %s", failure.getMessage());
        }
        return candidate;
    }

    @Override
    public synchronized boolean addDefineClassTransformer(Class<?> registrationKey,
                                                          SelfTransformer transformer,
                                                          String requiredAsciiHint) {
        if (!nativeBackend || transformer == null) {
            return false;
        }
        if (registrationKey != null) {
            SelfTransformer existing = builtInDefineClassTransformers.putIfAbsent(registrationKey, transformer);
            if (existing != null) {
                transformer = existing;
            }
        }
        defineClassTransformers.addIfAbsent(transformer);
        if (requiredAsciiHint == null || requiredAsciiHint.isEmpty()) {
            defineClassHintWidened = true;
            activeDefineClassHint = null;
        } else if (!defineClassHintWidened) {
            if (activeDefineClassHint != null && activeDefineClassHint.isEmpty()) {
                activeDefineClassHint = requiredAsciiHint;
            } else if (!requiredAsciiHint.equals(activeDefineClassHint)) {
                defineClassHintWidened = true;
                activeDefineClassHint = null;
            }
        }
        if (!isNativeDefineClassFilterInstalled()) {
            if (!installNativeDefineClassFilter(com.Harbinger.Spore.Core.utils.SporeProtectedPrefixes.copy())) {
                return false;
            }
        }
        try {
            return installDefineClassTransformerHook0(this, defineClassHintWidened ? null : activeDefineClassHint);
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Native DefineClass transformer hook unavailable in bridge: %s", missing.getMessage());
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to install native DefineClass transformer hook: %s", failure.getMessage());
            return false;
        }
    }

    @Override
    public boolean isDefineClassTransformerHookInstalled() {
        if (!nativeBackend) {
            return false;
        }
        try {
            return isDefineClassTransformerHookInstalled0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        }
    }

    /**
     * Installs (or atomically upgrades) the dedicated before/after callback on the native
     * {@code java.dll} IAT {@code JVM_LookupDefineClass} hook. Completely independent of JVMTI.
     */
    public static boolean installNativeLookupDefineHook(LookupDefineCallback callback) {
        if (callback == null) {
            return false;
        }
        ensureNativeBridgeLoaded();
        if (!isNativeDefineClassFilterInstalled()) {
            if (!installNativeDefineClassFilter(com.Harbinger.Spore.Core.utils.SporeProtectedPrefixes.copy())) {
                return false;
            }
        }
        try {
            return installLookupDefineHook0(new LookupDefineBridge(callback));
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Native LookupDefineClass hook unavailable in bridge: %s", missing.getMessage());
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to install native LookupDefineClass hook: %s", failure.getMessage());
            return false;
        }
    }

    public static boolean isNativeLookupDefineHookInstalled() {
        if (!nativeBridgeLoaded) {
            ensureNativeBridgeLoaded();
        }
        try {
            return isLookupDefineHookInstalled0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        } catch (Throwable failure) {
            return false;
        }
    }

    @Override
    public boolean installLookupDefineHook(LookupDefineCallback callback) {
        if (!nativeBackend) {
            return false;
        }
        return installNativeLookupDefineHook(callback);
    }

    @Override
    public boolean isLookupDefineHookInstalled() {
        if (!nativeBackend) {
            return false;
        }
        return isNativeLookupDefineHookInstalled();
    }

    private static final class LookupDefineBridge {
        private final LookupDefineCallback callback;

        private LookupDefineBridge(LookupDefineCallback callback) {
            this.callback = callback;
        }

        @SuppressWarnings("unused") // Invoked from native spore_iat_JVM_LookupDefineClass
        byte[] onBeforeLookupDefine(Class<?> lookup,
                                    String name,
                                    byte[] bytes,
                                    boolean initialize,
                                    int flags) {
            try {
                return callback.onBeforeLookupDefine(lookup, name, bytes, initialize, flags);
            } catch (Throwable ignored) {
                return null;
            }
        }

        @SuppressWarnings("unused") // Invoked from native spore_iat_JVM_LookupDefineClass
        void onAfterLookupDefine(Class<?> definedClass,
                                 Class<?> lookup,
                                 String name,
                                 byte[] effectiveBytes,
                                 int flags) {
            if (definedClass == null) {
                return;
            }
            try {
                callback.onAfterLookupDefine(definedClass, lookup, name, effectiveBytes, flags);
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("unused") // Invoked from native spore_iat_JVM_DefineClassWithSource / JVM_LookupDefineClass
    byte[] transformDefineClassFromNative(ClassLoader loader,
                                          Class<?> lookup,
                                          String className,
                                          byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 16 || defineClassTransformers.isEmpty()) {
            return null;
        }
        ClassLoader effectiveLoader = loader != null ? loader : (lookup != null ? lookup.getClassLoader() : null);
        byte[] current = classfileBuffer;
        boolean modified = false;
        for (SelfTransformer transformer : defineClassTransformers) {
            if (transformer == null) {
                continue;
            }
            try {
                byte[] next = transformer.transformClassByte(effectiveLoader, className, current);
                if (next != null && next.length > 0) {
                    current = next;
                    modified = true;
                }
            } catch (Throwable ignored) {
                // Never abort JVM class definition due to a transformer failure.
            }
        }
        return modified ? current : null;
    }

    @Override
    public boolean installJvmtiFilter(String[] protectedPrefixes) {
        if (!nativeBackend) {
            return false;
        }
        String[] normalized = normalizeProtectedPrefixes(protectedPrefixes, "Native JVMTI filter");
        if (normalized == null) {
            return false;
        }
        try {
            // Ensure Spore's own native jvmtiEnv is initialized and registered in the shared whitelist first.
            if (!isNativeJvmtiAvailable0()) {
                LogUtil.error("Native JVMTI environment is unavailable; skipping native JVMTI filter.");
                return false;
            }
            boolean installed = installJvmtiFilter0(normalized, 0);
            if (!installed) {
                LogUtil.error("Native JVMTI filter probe or installation failed; falling back to InstrumentationImpl filter.");
            }
            return installed;
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Native JVMTI filter is unavailable in installed bridge: %s", missing.getMessage());
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Native JVMTI filter installation failed: %s", failure.getMessage());
            LogUtil.printStackTrace(failure);
            return false;
        }
    }

    @Override
    public boolean isJvmtiFilterInstalled() {
        if (!nativeBackend) {
            return false;
        }
        try {
            return isJvmtiFilterInstalled0();
        } catch (UnsatisfiedLinkError missing) {
            return false;
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to query native JVMTI filter status: %s", failure.getMessage());
            return false;
        }
    }

    @Override
    public IJVNTIPointer retransformHiddenClass(Class<?> target, long klass, long[] layout) {
        if (target == null || layout == null || layout.length != 14) {
            throw new IllegalArgumentException("A verified single hidden-class repair plan is required");
        }
        return submitClasses(new Class<?>[]{target}, klass, layout.clone());
    }

    @Override
    public boolean isModifiableClass(Class<?> clazz) {
        return nativeBackend && clazz != null && isModifiableClassNative(clazz);
    }

    @Override
    public boolean isRetransformClassesSupported() {
        if (!nativeBackend) {
            return false;
        }
        addCapabilities();
        return capabilitiesAdded;
    }

    @Override
    public boolean isTransformerHookInstalled() {
        return eventCallbacksSet && classFileLoadHookEnabled;
    }

    @Override
    public IJVNTIPointer retransformClasses(Class<?>[] classes) {
        return submitClasses(classes, 0L, null);
    }

    @Override
    public int ensureVmRedefineBridge() {
        if (!nativeBackend || Boolean.getBoolean(PROP_VM_REDEFINE_DISABLE)) {
            return 0;
        }
        return initVmRedefineBridgeStatic();
    }

    @Override
    public int vmRedefineTier() {
        if (!nativeBackend || Boolean.getBoolean(PROP_VM_REDEFINE_DISABLE)) {
            return 0;
        }
        try {
            return vmRedefineTier0();
        } catch (UnsatisfiedLinkError ignored) {
            return 0;
        }
    }

    @Override
    public int vmRedefineLastUsedTier() {
        if (!nativeBackend) {
            return 0;
        }
        try {
            return vmRedefineLastUsedTier0();
        } catch (UnsatisfiedLinkError ignored) {
            return 0;
        }
    }

    @Override
    public boolean isVmRedefineDoitHooked() {
        if (!nativeBackend) {
            return false;
        }
        try {
            return isVmRedefineDoitHooked0();
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    @Override
    public IJVNTIPointer retransformViaVmRedefine(Class<?>[] classes, VmRedefineCallback callback) {
        return submitViaVmRedefine(classes, 0L, null, callback);
    }

    @Override
    public IJVNTIPointer retransformHiddenClassViaVmRedefine(Class<?> target,
                                                             long klass,
                                                             long[] layout,
                                                             VmRedefineCallback callback) {
        if (target == null || layout == null) {
            throw new IllegalArgumentException("Hidden VM_RedefineClasses retransformation requires target and layout");
        }
        return submitViaVmRedefine(new Class<?>[]{target}, klass, layout, callback);
    }

    private IJVNTIPointer submitViaVmRedefine(Class<?>[] classes,
                                              long hiddenKlass,
                                              long[] hiddenLayout,
                                              VmRedefineCallback callback) {
        if (classes == null || classes.length == 0 || callback == null) {
            throw new IllegalArgumentException("VM_RedefineClasses requires target classes and callback");
        }
        Class<?>[] targets = classes.clone();
        for (Class<?> target : targets) {
            if (target == null) {
                throw new IllegalArgumentException("VM_RedefineClasses received a null target");
            }
        }
        if (!nativeBackend || Boolean.getBoolean(PROP_VM_REDEFINE_DISABLE)) {
            throw new UnsupportedOperationException("Direct VM_RedefineClasses bridge is disabled or unavailable");
        }
        int tier = ensureVmRedefineBridge();
        if (tier <= 0) {
            throw new UnsupportedOperationException("Direct VM_RedefineClasses bridge initialization failed");
        }
        int requestedMaxTier = resolveRequestedMaxTier();
        if (tier == 1 || requestedMaxTier == 1) {
            addCapabilities();
        }
        int error;
        try {
            error = hiddenLayout == null
                    ? retransformViaVmRedefine0(targets, callback, requestedMaxTier)
                    : retransformHiddenClassViaVmRedefine0(targets[0], hiddenKlass, hiddenLayout, callback, requestedMaxTier);
        } catch (UnsatisfiedLinkError missing) {
            throw new UnsupportedOperationException("Direct VM_RedefineClasses JNI export is unavailable", missing);
        }
        if (error != 0) {
            if (error == -1) {
                throw new UnsupportedOperationException("Direct VM_RedefineClasses bridge is unavailable");
            }
            if (error == -2) {
                throw new UnsupportedOperationException("VM_RedefineClasses argument or hidden metadata validation failed");
            }
            if (error == -3) {
                throw new IllegalStateException("Hidden self-reference repair failed after VM_RedefineClasses submission");
            }
            if (error == 79) {
                throw new VmRedefineUnmodifiableException("VM_RedefineClasses reported JVMTI_ERROR_UNMODIFIABLE_CLASS (79)");
            }
            throw new IllegalStateException("VM_RedefineClasses failed, error=" + error + getNativeErrorSuffix(error));
        }
        return this;
    }

    private static int resolveRequestedMaxTier() {
        String raw = System.getProperty(PROP_VM_REDEFINE_MAX_TIER);
        if (raw == null || raw.isBlank()) {
            return 3;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed < 1) return 1;
            return Math.min(3, parsed);
        } catch (NumberFormatException ignored) {
            return 3;
        }
    }

    public static int initVmRedefineBridgeStatic() {
        if (Boolean.getBoolean(PROP_VM_REDEFINE_DISABLE)) {
            return 0;
        }
        ensureNativeBridgeLoaded();
        if (!nativeBridgeLoaded) {
            return 0;
        }
        try {
            int existing = vmRedefineTier0();
            if (existing >= 3) {
                return existing;
            }
            long eetop = readCurrentThreadEetop();
            return initVmRedefineBridge0(eetop);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static long readCurrentThreadEetop() {
        try {
            Unsafe unsafe = cachedUnsafe;
            if (unsafe == null) {
                Field f = Unsafe.class.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                unsafe = (Unsafe) f.get(null);
                cachedUnsafe = unsafe;
            }
            long off = threadEetopOffset;
            if (off < 0L) {
                Field ef = Thread.class.getDeclaredField("eetop");
                off = unsafe.objectFieldOffset(ef);
                threadEetopOffset = off;
            }
            return unsafe.getLongVolatile(Thread.currentThread(), off);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * Clears {@code Thread.eetop} on the current thread after startup so Java-level thread
     * enumeration/interruption observes it as non-live while OS TLS operations continue normally.
     */
    public static boolean clearCurrentThreadEetop() {
        try {
            Unsafe unsafe = cachedUnsafe;
            if (unsafe == null) {
                Field f = Unsafe.class.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                unsafe = (Unsafe) f.get(null);
                cachedUnsafe = unsafe;
            }
            long off = threadEetopOffset;
            if (off < 0L) {
                Field ef = Thread.class.getDeclaredField("eetop");
                off = unsafe.objectFieldOffset(ef);
                threadEetopOffset = off;
            }
            Thread current = Thread.currentThread();
            if (unsafe.getLongVolatile(current, off) == 0L) {
                return true;
            }
            unsafe.putLongVolatile(current, off, 0L);
            return unsafe.getLongVolatile(current, off) == 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Marker exception allowing HiddenRetransformCoordinator to distinguish unmodifiable classes under zero-JVMTI tiers. */
    public static final class VmRedefineUnmodifiableException extends IllegalStateException {
        VmRedefineUnmodifiableException(String message) {
            super(message);
        }
    }

    private IJVNTIPointer submitClasses(Class<?>[] classes, long hiddenKlass, long[] hiddenLayout) {
        if (classes == null || classes.length == 0) {
            throw new IllegalArgumentException("RetransformClasses requires a target class");
        }
        Class<?>[] targets = classes.clone();
        for (Class<?> target : targets) {
            if (target == null) {
                throw new IllegalArgumentException("RetransformClasses received a null target");
            }
        }
        if (!nativeBackend) {
            throw new UnsupportedOperationException("RetransformClasses requires exact JNI class references");
        }
        if (transformers.isEmpty() || !isTransformerHookInstalled()) {
            throw new IllegalStateException("JVMTI ClassFileLoadHook is not installed");
        }
        RetransformRequest previous = activeRequest.get();
        RetransformRequest request = new RetransformRequest(targets);
        activeRequest.set(request);
        try {
            int error = hiddenLayout == null ? retransformClassesNative(targets)
                    : retransformHiddenClass0(targets[0], hiddenKlass, hiddenLayout);
            if (error != 0) {
                if (error == -2) throw new UnsupportedOperationException("Hidden constant-pool layout verification failed before submission");
                if (error == -3) throw new IllegalStateException("Hidden self-reference repair failed after JVMTI submission");
                throw new IllegalStateException("JVMTI RetransformClasses failed, error=" + error + getNativeErrorSuffix(error));
            }
            if (request.failure != null) {
                throw new IllegalStateException("JVMTI transformer callback failed", request.failure);
            }
            return this;
        } finally {
            if (previous == null) {
                activeRequest.remove();
            } else {
                activeRequest.set(previous);
            }
        }
    }

    private static native int hiddenClassRepairVersion0();
    private static native int retransformHiddenClass0(Class<?> target, long klass, long[] layout);
    private static native int initVmRedefineBridge0(long currentThreadEetop);
    private static native int vmRedefineTier0();
    private static native int vmRedefineLastUsedTier0();
    private static native boolean isVmRedefineDoitHooked0();
    private static native int retransformViaVmRedefine0(Class<?>[] classes, Object callback, int maxTier);
    private static native int retransformHiddenClassViaVmRedefine0(Class<?> target, long klass, long[] layout, Object callback, int maxTier);

    @Override
    public IJVNTIPointer allocate(){
        Function allocate = getFunction(JvmtiMethod.ALLOCATE);
        if (allocate == null) {
            LogUtil.error("JVMTI Allocate function is unavailable.");
        }
        return this;
    }

    public Pointer allocate(long size) {
        if (size <= 0) {
            return null;
        }
        Function allocate = getFunction(JvmtiMethod.ALLOCATE);
        if (allocate == null) {
            return null;
        }
        PointerByReference memoryRef = new PointerByReference();
        int error = allocate.invokeInt(new Object[]{jvmti, size, memoryRef});
        if (!checkError("Allocate", error)) {
            return null;
        }
        return memoryRef.getValue();
    }

    @Override
    public IJVNTIPointer deallocate(){
        return this;
    }

    public void deallocate(Pointer memory) {
        if (isNull(memory)) {
            return;
        }
        Function deallocate = getFunction(JvmtiMethod.DEALLOCATE);
        if (deallocate == null) {
            return;
        }
        int error = deallocate.invokeInt(new Object[]{jvmti, memory});
        checkError("Deallocate", error);
    }

    @Override
    public synchronized IJVNTIPointer addCapabilities() {
        if (capabilitiesAdded) {
            return this;
        }
        if (nativeBackend) {
            capabilitiesAdded = addCapabilitiesNative() && canRetransformClassesNative();
            return this;
        }
        JvmtiCapabilities capabilities = new JvmtiCapabilities()
                .setCanRedefineClasses(true)
                .setCanRedefineAnyClass(true)
                .setCanRetransformClasses(true)
                .setCanRetransformAnyClass(true)
                .setCanGenerateAllClassHookEvents(true);
        if (addCapabilities(capabilities)) {
            JvmtiCapabilities granted = getCapabilities();
            capabilitiesAdded = granted != null && granted.canRetransformClasses();
        }
        return this;
    }

    public boolean addCapabilities(JvmtiCapabilities capabilities) {
        if (capabilities == null) {
            return false;
        }
        Function addCapabilities = getFunction(JvmtiMethod.ADD_CAPABILITIES);
        if (addCapabilities == null) {
            return false;
        }
        capabilities.write();
        int error = addCapabilities.invokeInt(new Object[]{jvmti, capabilities.getPointer()});
        return checkError("AddCapabilities", error);
    }

    @Override
    public synchronized IJVNTIPointer setEventCallbacks() {
        if (eventCallbacksSet) {
            return this;
        }
        // This environment's retransformation capability is fixed at the
        // first enable of ClassFileLoadHook. The JNI installer also enables it.
        addCapabilities();
        if (!capabilitiesAdded) {
            return this;
        }
        if (nativeBackend) {
            installNativeTransformerHook();
            return this;
        }
        Function setEventCallbacks = getFunction(JvmtiMethod.SET_EVENT_CALLBACKS);
        if (setEventCallbacks == null) {
            return this;
        }
        classFileLoadHookCallback = this::onClassFileLoadHook;
        eventCallbacks = new JvmtiEventCallbacks();
        eventCallbacks.ClassFileLoadHook = classFileLoadHookCallback;
        eventCallbacks.write();
        int error = setEventCallbacks.invokeInt(new Object[]{jvmti, eventCallbacks.getPointer(), eventCallbacks.size()});
        if (checkError("SetEventCallbacks", error)) {
            eventCallbacksSet = true;
        } else {
            eventCallbacks = null;
            classFileLoadHookCallback = null;
        }
        return this;
    }

    @Override
    public synchronized IJVNTIPointer setEventNotificationMode() {
        if (classFileLoadHookEnabled) {
            return this;
        }
        setEventCallbacks();
        if (!eventCallbacksSet || nativeBackend) {
            return this;
        }
        Function setEventNotificationMode = getFunction(JvmtiMethod.SET_EVENT_NOTIFICATION_MODE);
        if (setEventNotificationMode == null) {
            return this;
        }
        int error = setEventNotificationMode.invokeInt(new Object[]{
                jvmti,
                JVMTI_ENABLE,
                JVMTI_EVENT_CLASS_FILE_LOAD_HOOK,
                Pointer.NULL
        });
        if (checkError("SetEventNotificationMode ClassFileLoadHook", error)) {
            classFileLoadHookEnabled = true;
        }
        return this;
    }

    private void onClassFileLoadHook(Pointer jvmtiEnv,
                                     Pointer jniEnv,
                                     Pointer classBeingRedefined,
                                     Pointer loader,
                                     String name,
                                     Pointer protectionDomain,
                                     int classDataLen,
                                     Pointer classData,
                                     IntByReference newClassDataLen,
                                     PointerByReference newClassData) {
        // JNA supplies an opaque jobject here. Only a null reference has
        // an unambiguous Java loader (the bootstrap loader).
        if (!isNull(loader) || transformers.isEmpty() || classDataLen <= 0 || isNull(classData)) {
            return;
        }
        try {
            String className = name;
            if ((className == null || className.isBlank()) && !isNull(classBeingRedefined)) {
                className = sigToInternalName(getClassSignature(classBeingRedefined));
            }
            byte[] current = transformFromNative(null, className, classData.getByteArray(0L, classDataLen));
            if (current == null) {
                return;
            }
            Pointer output = allocate(current.length);
            if (output == null) {
                return;
            }
            output.write(0L, current, 0, current.length);
            newClassDataLen.setValue(current.length);
            newClassData.setValue(output);
        } catch (Throwable t) {
            LogUtil.errorf("failed to transform class %s by JVMTI ClassFileLoadHook, %s",name, t.getMessage());
            LogUtil.printStackTrace(t);
        }
    }

    private byte[] transformFromNative(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (transformers.isEmpty() || classfileBuffer == null || classfileBuffer.length == 0) {
            return null;
        }
        try {
            byte[] current = classfileBuffer;
            boolean modified = false;
            // Entries are append-only. Snapshot the length without loading an
            // iterator class inside the VM's class-load callback.
            int count = transformers.size();
            for (int i = 0; i < count; i++) {
                byte[] transformed = transformers.get(i).transformClassByte(loader, className, current);
                if (transformed != null && transformed.length > 0) {
                    current = transformed;
                    modified = true;
                }
            }
            RetransformRequest request = activeRequest.get();
            if (request != null && RetransformCallbackObserver.isObserving()) {
                Class<?> matchedTarget = request.findTarget(loader, className);
                if (matchedTarget != null) {
                    RetransformCallbackObserver.recordConfirmedClass(matchedTarget);
                } else {
                    RetransformCallbackObserver.recordCallback(loader, className, modified);
                }
            }
            return modified ? current : null;
        } catch (Throwable t) {
            RetransformRequest request = activeRequest.get();
            if (request != null) {
                request.recordFailure(loader, className, t);
            }
            LogUtil.errorf("failed to transform class %s by native JVMTI ClassFileLoadHook, %s",className, t.getMessage());
            LogUtil.printStackTrace(t);
            return null;
        }
    }

    // The event is synchronous on the initiating thread. The native ABI
    // returns null for both an unchanged class and a Java callback exception.
    private static final class RetransformRequest {
        private final Class<?>[] targets;
        private Throwable failure;

        private RetransformRequest(Class<?>[] targets) {
            this.targets = targets;
        }

        private void recordFailure(ClassLoader loader, String className, Throwable cause) {
            if (findTarget(loader, className) != null) failure = cause;
        }

        private Class<?> findTarget(ClassLoader loader, String className) {
            if (className != null) className = className.replace("+0x", "/0x");
            Class<?> compatible = null;
            for (Class<?> target : targets) {
                if (target.getClassLoader() != loader) continue;
                String actualName = target.getName().replace('.', '/');
                if (actualName.equals(className)) return target;
                // HotSpot may provide either the live hidden signature or the original
                // classfile name. Hidden submissions are single-class windows.
                int suffix = actualName.indexOf("/0x");
                boolean matches = className == null || (suffix >= 0
                        && actualName.substring(0, suffix).equals(className));
                if (matches) {
                    if (compatible != null) return null; // Never guess between class identities.
                    compatible = target;
                }
            }
            return compatible;
        }
    }

    private void installNativeTransformerHook() {
        if (!nativeBackend || classFileLoadHookEnabled) {
            return;
        }
        // Pre-load observer before enabling JVMTI ClassFileLoadHook so CFLH never triggers its class load.
        RetransformCallbackObserver.isObserving();
        if (installTransformerHookNative(this)) {
            eventCallbacksSet = true;
            classFileLoadHookEnabled = true;
        }
    }

    private static boolean isNativeBackendAvailable() {
        if (nativeBackendUnavailable) {
            return false;
        }
        ensureNativeBridgeLoaded();
        try {
            if (isNativeJvmtiAvailable0()) {
                return true;
            }
            return initVmRedefineBridgeStatic() >= 2;
        } catch (Throwable t) {
            nativeBackendUnavailable = true;
            LogUtil.errorf("Native JVMTI backend is unavailable, fallback to JNA: %s", t.getMessage());
            return false;
        }
    }

    private static void ensureNativeBridgeLoaded() {
        try {
            SporeNativeBridgeLoader.load();
            if (!nativeBridgeLoaded) {
                try {
                    isDefineClassFilterInstalled0();
                    nativeBridgeLoaded = true;
                } catch (UnsatisfiedLinkError ignored) {
                }
            }
        } catch (Throwable t) {
            LogUtil.errorf("failed to load SporeNativeBridgeLoader, %s", t.getMessage());
        }
    }

    private boolean addCapabilitiesNative() {
        try {
            return addCapabilities0();
        } catch (Throwable t) {
            LogUtil.errorf("Native JVMTI AddCapabilities failed: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private boolean canRetransformClassesNative() {
        try {
            return canRetransformClasses0();
        } catch (Throwable t) {
            LogUtil.errorf("Native JVMTI GetCapabilities failed: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private boolean isModifiableClassNative(Class<?> clazz) {
        try {
            return isModifiableClass0(clazz);
        } catch (Throwable t) {
            LogUtil.errorf("Native JVMTI IsModifiableClass failed for %s: %s", clazz.getName(), t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private boolean installTransformerHookNative(JVMTIPointerUtil owner) {
        try {
            return installTransformerHook0(owner);
        } catch (Throwable t) {
            LogUtil.errorf("Native JVMTI SetEventCallbacks failed: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private int retransformClassesNative(Class<?>[] classes) {
        try {
            return retransformClasses0(classes);
        } catch (Throwable t) {
            LogUtil.errorf("Native JVMTI RetransformClasses failed: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return Integer.MIN_VALUE;
        }
    }

    private static String getNativeErrorSuffix(int error) {
        if (error == Integer.MIN_VALUE) {
            return " (SPORE_NATIVE_CALL_FAILED)";
        }
        try {
            String name = getJvmtiErrorName0(error);
            return name == null || name.isBlank() ? "" : " (" + name + ")";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static native boolean isNativeJvmtiAvailable0();

    @Override
    public boolean canScanHeapReferences() {
        if (!nativeBackend) return false;
        try {
            return canScanHeapReferences0();
        } catch (UnsatisfiedLinkError missing) {
            LogUtil.errorf("Heap scan unavailable in installed bridge: %s", missing);
            return false;
        }
    }

    @Override
    public ReferenceScan beginReferenceScan(Object[] targets) {
        if (!nativeBackend) return IJVNTIPointer.super.beginReferenceScan(targets);
        return new ReferenceScan(targets, null);
    }

    @Override
    public ReferenceScan beginReferenceScan(Object[] targets, byte[] modes) {
        if (!nativeBackend) return IJVNTIPointer.super.beginReferenceScan(targets, modes);
        return new ReferenceScan(targets, modes);
    }

    /** Exclusive ownership of the isolated environment. Never expose a raw pointer to callers. */
    public static final class ReferenceScan implements AutoCloseable {
        private long handle;
        private boolean ready;

        private Object[] snapshot;

        private ReferenceScan(Object[] targets, byte[] modes) {
            if (targets.length == 0) throw new IllegalArgumentException("Empty target set");
            if (modes != null) {
                if (targets.length != modes.length) throw new IllegalArgumentException("Mismatched modes");
                modes = modes.clone();
                boolean direct = false;
                for (byte mode : modes) {
                    if (mode < 1 || mode > 3) throw new IllegalArgumentException("Invalid mode");
                    if ((mode & 2) != 0) direct = true;
                }
                if (direct) snapshot = targets.clone();
                else modes = null;
            }
            handle = beginTargetScan0(targets, snapshot, modes);
            if (handle == 0) throw new IllegalStateException("JVMTI reference scan unavailable");
        }

        public synchronized boolean advance(int budget) {
            if (handle == 0 || budget <= 0) throw new IllegalStateException("Invalid scan or budget");
            try {
                ready = advanceReferenceAnalysis0(handle, budget);
                return ready;
            } catch (Throwable failure) {
                close();
                throw failure;
            }
        }

        public synchronized ReferenceBatch read() {
            if (!ready || handle == 0) throw new IllegalStateException("Reference analysis incomplete");
            try {
                ReferenceBatch batch = new ReferenceBatch(snapshot != null);
                readReferenceBatch0(handle, batch, batch.metrics, snapshot);
                if (batch.collectionsIncomplete()) {
                    batch.candidates.clear();
                    if (snapshot == null) throw new IllegalStateException("Incomplete JVMTI scan: result or location limit");
                }
                batch.finishReferences();
                return batch;
            } finally {
                close();
            }
        }

        @Override
        public synchronized void close() {
            snapshot = null;
            long owned = handle;
            handle = 0;
            if (owned != 0) closeReferenceScan0(owned);
        }
    }

    private static native boolean canScanHeapReferences0();
    private static native long beginTargetScan0(Object[] targets, Object[] snapshot, byte[] modes);
    private static native boolean advanceReferenceAnalysis0(long handle, int budget);
    private static native void readReferenceBatch0(long handle, ReferenceBatch batch, long[] metrics, Object[] snapshot);
    private static native void closeReferenceScan0(long handle);

    private static native boolean addCapabilities0();

    private static native boolean canRetransformClasses0();

    private static native Class<?>[] getAllLoadedClasses0();

    private static native boolean isModifiableClass0(Class<?> clazz);

    private static native boolean installTransformerHook0(JVMTIPointerUtil owner);

    private static native int retransformClasses0(Class<?>[] classes);

    private static native String getJvmtiErrorName0(int error);

    private static native boolean installJvmtiFilter0(String[] protectedPrefixes, int mode);

    private static native boolean isJvmtiFilterInstalled0();

    private static native boolean installDefineClassFilter0(String[] protectedPrefixes);

    private static native boolean isDefineClassFilterInstalled0();

    private static native boolean installDefineClassTransformerHook0(JVMTIPointerUtil owner, String requiredAsciiHint);

    private static native boolean isDefineClassTransformerHookInstalled0();

    private static native boolean installLookupDefineHook0(Object owner);

    private static native boolean isLookupDefineHookInstalled0();

    private static native Object getOrInitSharedIterableFilterHolder0(Object candidate);

    private static native int inspectLookupDefineClassHook0();

    /**
     * Intentionally unimplemented and never invoked; used by {@link #inspectLookupDefineClassHook0()}
     * to read HotSpot's exact unbound {@code Method::_native_function} stub address dynamically.
     */
    @SuppressWarnings("unused")
    private static native void unboundNativeAnchor0();

    private static native boolean installDefineClass0Hook0(JVMTIPointerUtil owner);

    private static native boolean isDefineClass0HookInstalled0();

    private static native boolean reassertClassFileLoadHook0();

    private static native boolean isJniTableIntact0();

    private static native boolean installClassFileParserBypass0();

    private static native boolean isClassFileParserBypassReady0();

    private static native boolean isClassFileParserHooked0();

    private static native int enterClassFileParserBypassHash0(int expectedLen, long expectedHash);

    private static native int enterClassFileParserBypassAll0();

    private static native void leaveClassFileParserBypass0(int token);

    private static native long classFileParserBypassHitCount0();

    private static native long classFileParserBypassPassthroughCount0();

    private JvmtiCapabilities getCapabilities() {
        Function getCapabilities = getFunction(JvmtiMethod.GET_CAPABILITIES);
        if (getCapabilities == null) {
            return null;
        }
        JvmtiCapabilities capabilities = new JvmtiCapabilities();
        capabilities.write();
        int error = getCapabilities.invokeInt(new Object[]{jvmti, capabilities.getPointer()});
        if (!checkError("GetCapabilities", error)) {
            return null;
        }
        capabilities.read();
        return capabilities;
    }

    private Function getFunction(JvmtiMethod method) {
        if (method == null || isNull(jvmti)) {
            return null;
        }
        try {
            Pointer table = jvmti.getPointer(0L);
            if (isNull(table)) {
                return null;
            }
            Pointer functionPointer = table.getPointer((long) (method.getIndex() - 1) * Native.POINTER_SIZE);
            if (isNull(functionPointer)) {
                LogUtil.errorf("JVMTI function pointer is null: %s", method);
                return null;
            }
            return Function.getFunction(functionPointer);
        } catch (Throwable t) {
            LogUtil.errorf("failed to resolve JVMTI function %s, %s", method, t.getMessage());
            return null;
        }
    }

    private static Pointer resolveJvmtiEnvPointer() {
        try {
            Pointer javaVM = getJavaVM();
            if (isNullStatic(javaVM)) {
                return null;
            }
            Pointer functions = javaVM.getPointer(0L);
            if (isNullStatic(functions)) {
                return null;
            }
            Pointer getEnvPointer = functions.getPointer((long) JAVA_VM_GET_ENV_INDEX * Native.POINTER_SIZE);
            if (isNullStatic(getEnvPointer)) {
                return null;
            }
            Function getEnv = Function.getFunction(getEnvPointer);
            PointerByReference jvmtiRef = new PointerByReference();
            int error = getEnv.invokeInt(new Object[]{javaVM, jvmtiRef, JVMTI_VERSION_1_2});
            if (error != 0) {
                LogUtil.errorf("JNI GetEnv(JVMTI) failed, error=%d", error);
                return null;
            }
            return jvmtiRef.getValue();
        } catch (Throwable t) {
            LogUtil.errorf("failed to resolve JVMTI env pointer, %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return null;
        }
    }

    private static Pointer normalizeJvmtiEnvPointer(Pointer pointer) {
        if (isNullStatic(pointer)) {
            return resolveJvmtiEnvPointer();
        }
        try {
            return isNullStatic(pointer.getPointer(0L)) ? null : pointer;
        } catch (RuntimeException ex) {
            LogUtil.errorf("Invalid JVMTI environment pointer: %s", ex.getMessage());
            return null;
        }
    }

    private static Pointer getJavaVM() {
        Pointer[] vmBuf = new Pointer[1];
        IntByReference nVms = new IntByReference();
        int error = JvmDll.INSTANCE.JNI_GetCreatedJavaVMs(vmBuf, 1, nVms);
        if (error != 0 || nVms.getValue() <= 0 || isNullStatic(vmBuf[0])) {
            LogUtil.errorf("JNI_GetCreatedJavaVMs failed, error=%d, count=%d", error, nVms.getValue());
            return null;
        }
        return vmBuf[0];
    }

    private static String resolveJvmLibraryPath() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            File serverJvm = new File(javaHome, "bin/server/jvm.dll");
            if (serverJvm.isFile()) {
                return serverJvm.getAbsolutePath();
            }
            File clientJvm = new File(javaHome, "bin/client/jvm.dll");
            if (clientJvm.isFile()) {
                return clientJvm.getAbsolutePath();
            }
            File macJvm = new File(javaHome, "lib/server/libjvm.dylib");
            if (macJvm.isFile()) {
                return macJvm.getAbsolutePath();
            }
            File linuxJvm = new File(javaHome, "lib/server/libjvm.so");
            if (linuxJvm.isFile()) {
                return linuxJvm.getAbsolutePath();
            }
        }
        return "jvm";
    }

    private String getClassSignature(Pointer classPtr) {
        if (isNull(classPtr)) {
            return null;
        }
        Function getClassSignature = getFunction(JvmtiMethod.GET_CLASS_SIGNATURE);
        if (getClassSignature == null) {
            return null;
        }
        PointerByReference signatureRef = new PointerByReference();
        PointerByReference genericRef = new PointerByReference();
        int error = getClassSignature.invokeInt(new Object[]{jvmti, classPtr, signatureRef, genericRef});
        if (!checkError("GetClassSignature", error)) {
            return null;
        }
        Pointer signaturePtr = signatureRef.getValue();
        Pointer genericPtr = genericRef.getValue();
        try {
            return isNull(signaturePtr) ? null : signaturePtr.getString(0L);
        } finally {
            deallocate(signaturePtr);
            deallocate(genericPtr);
        }
    }

    private boolean checkError(String action, int error) {
        if (error == 0) {
            return true;
        }
        LogUtil.errorf("JVMTI %s failed, error=%d%s", action, error, getErrorSuffix(error));
        return false;
    }

    private String getErrorSuffix(int error) {
        String errorName = getErrorName(error);
        return errorName == null || errorName.isBlank() ? "" : " (" + errorName + ")";
    }

    private String getErrorName(int error) {
        Function getErrorName = getFunction(JvmtiMethod.GET_ERROR_NAME);
        if (getErrorName == null) {
            return null;
        }
        PointerByReference nameRef = new PointerByReference();
        int result = getErrorName.invokeInt(new Object[]{jvmti, error, nameRef});
        if (result != 0) {
            return null;
        }
        Pointer namePtr = nameRef.getValue();
        try {
            return isNull(namePtr) ? null : namePtr.getString(0L);
        } finally {
            deallocate(namePtr);
        }
    }

    private String sigToInternalName(String signature) {
        if (signature == null) {
            return null;
        }
        if (signature.startsWith("L") && signature.endsWith(";")) {
            return signature.substring(1, signature.length() - 1);
        }
        return signature.replace('.', '/');
    }

    private boolean isNull(Pointer pointer) {
        return isNullStatic(pointer);
    }

    private static boolean isNullStatic(Pointer pointer) {
        return pointer == null || Pointer.nativeValue(pointer) == 0L;
    }

    public interface ClassFileLoadHookCallback extends Callback {
        void callback(Pointer jvmtiEnv,
                      Pointer jniEnv,
                      Pointer classBeingRedefined,
                      Pointer loader,
                      String name,
                      Pointer protectionDomain,
                      int classDataLen,
                      Pointer classData,
                      IntByReference newClassDataLen,
                      PointerByReference newClassData);
    }

    public static final class JvmtiEventCallbacks extends Structure {
        public Pointer VMInit;
        public Pointer VMDeath;
        public Pointer ThreadStart;
        public Pointer ThreadEnd;
        public ClassFileLoadHookCallback ClassFileLoadHook;

        @Override
        protected List<String> getFieldOrder() {
            return List.of("VMInit", "VMDeath", "ThreadStart", "ThreadEnd", "ClassFileLoadHook");
        }
    }

    public interface JvmDll extends StdCallLibrary {
        JvmDll INSTANCE = Native.load(resolveJvmLibraryPath(), JvmDll.class);

        int JNI_GetCreatedJavaVMs(Pointer[] vmBuf, int bufLen, IntByReference nVms);
    }
}
