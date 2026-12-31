package com.Harbinger.Spore.Core.agents;

import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;

public interface IJVNTIPointer {
    IJVNTIPointer addTransformer(SelfTransformer transformer);

    /** Uses the built-in's named class as its key across factory retries. */
    default IJVNTIPointer addTransformer(Class<?> registrationKey, SelfTransformer transformer) {
        return addTransformer(transformer);
    }

    /** Returns a complete snapshot of live class identities, or throws if enumeration failed. */
    Class<?>[] getAllLoadedClasses();

    default boolean canScanHeapReferences() { return false; }

    default JVMTIPointerUtil.ReferenceScan beginReferenceScan(Object[] targets) {
        throw new UnsupportedOperationException("Heap references require the JNI bridge and can_tag_objects");
    }
    /** Per-target bits 1 (collections) and 2 (direct references). */
    default JVMTIPointerUtil.ReferenceScan beginReferenceScan(Object[] targets, byte[] modes) {
        throw new UnsupportedOperationException("Mixed reference scans require the JNI bridge");
    }

    /** JNA cannot safely retain the JNI class references used by these operations. */
    default boolean hasExactClassReferences() { return false; }

    /** Identity metadata for a synchronous submission, without loading the target in a callback. */
    default Class<?> currentRetransformClass(ClassLoader loader, String internalName) { return null; }
    /** Native post-submission repair of HotSpot's hidden self constant-pool entry. */
    default boolean canRepairHiddenClassSelfReferences() { return false; }

    /** Installs the native JVMTI per-class bytecode filter for the supplied internal package prefixes. */
    default boolean installJvmtiFilter(String[] protectedPrefixes) { return false; }

    default boolean isJvmtiFilterInstalled() { return false; }

    /**
     * Installs the native java.dll IAT + clean bypass trampoline filter on JVM_DefineClassWithSource
     * and JVM_LookupDefineClass so protected prefixes bypass third-party native hooks.
     */
    default boolean installDefineClassFilter(String[] protectedPrefixes) { return false; }

    default boolean isDefineClassFilterInstalled() { return false; }

    /**
     * Registers a {@link SelfTransformer} on the native java.dll IAT hooks for
     * {@code JVM_DefineClassWithSource} and {@code JVM_LookupDefineClass} (JVMTI-independent).
     */
    default boolean addDefineClassTransformer(Class<?> registrationKey, SelfTransformer transformer) {
        return addDefineClassTransformer(registrationKey, transformer, null);
    }

    default boolean addDefineClassTransformer(Class<?> registrationKey,
                                              SelfTransformer transformer,
                                              String requiredAsciiHint) {
        return false;
    }

    default boolean isDefineClassTransformerHookInstalled() { return false; }

    /** Callback receiving native java.dll IAT JVM_LookupDefineClass interceptions (JVMTI-independent). */
    interface LookupDefineCallback {
        byte[] onBeforeLookupDefine(Class<?> lookup,
                                    String name,
                                    byte[] bytes,
                                    boolean initialize,
                                    int flags);

        void onAfterLookupDefine(Class<?> definedClass,
                                 Class<?> lookup,
                                 String name,
                                 byte[] effectiveBytes,
                                 int flags);
    }

    /** Installs native java.dll IAT JVM_LookupDefineClass before/after hook (JVMTI-independent). */
    default boolean installLookupDefineHook(LookupDefineCallback callback) { return false; }

    default boolean isLookupDefineHookInstalled() { return false; }

    /** Re-asserts ClassFileLoadHook notification (DISABLE -> ENABLE) to self-heal silenced JVMTI flags. */
    default boolean reassertClassFileLoadHook() {
        setEventNotificationMode();
        return isTransformerHookInstalled();
    }

    /** Callback receiving native ClassLoader.defineClass0 interceptions before/after class creation. */
    interface DefineClass0Callback {
        byte[] onBeforeDefine(ClassLoader loader,
                              Class<?> lookup,
                              String name,
                              byte[] bytes,
                              int off,
                              int len,
                              boolean initialize,
                              int flags);

        void onAfterDefine(Class<?> definedClass,
                           String name,
                           byte[] effectiveBytes,
                           int off,
                           int len);
    }

    /** Installs native RegisterNatives hook on java.lang.ClassLoader.defineClass0. */
    default boolean installDefineClass0Hook(DefineClass0Callback callback) { return false; }

    default boolean isDefineClass0HookInstalled() { return false; }

    /** Returns true if current JNIEnv function pointers remain inside jvm.dll. */
    default boolean isJniTableIntact() { return true; }

    /** Callback invoked directly by the VM_RedefineClasses bridge (no JVMTI ClassFileLoadHook). */
    @FunctionalInterface
    interface VmRedefineCallback {
        byte[] transformForVmRedefine(Class<?> targetClass, byte[] classfileBuffer);
    }

    /**
     * Initializes (if needed) and returns the active VM_RedefineClasses bridge tier:
     * 0 = unavailable, 1 = Point 1 (JVMTI trigger + vtable[1]),
     * 2 = Tier A (zero-JVMTI unwrapped member + VMThread::execute),
     * 3 = Tier B (zero-JVMTI Clean-Bypass-Trampoline + shadow vtable clean_doit).
     */
    default int ensureVmRedefineBridge() { return 0; }

    /** Returns the highest initialized VM_RedefineClasses tier (0..3). */
    default int vmRedefineTier() { return 0; }

    /** Returns the tier actually used by the latest VM_RedefineClasses submission on this thread. */
    default int vmRedefineLastUsedTier() { return 0; }

    /** Diagnostic: true if VM_RedefineClasses::doit (vtable[0]) differs from on-disk jvm.dll. */
    default boolean isVmRedefineDoitHooked() { return false; }

    /** Submits a batch of ordinary classes directly through VM_RedefineClasses without JVMTI CFLH. */
    default IJVNTIPointer retransformViaVmRedefine(Class<?>[] classes, VmRedefineCallback callback) {
        throw new UnsupportedOperationException("Direct VM_RedefineClasses bridge is unavailable");
    }

    /** Submits a single hidden class (inside coordinator's open window) directly through VM_RedefineClasses. */
    default IJVNTIPointer retransformHiddenClassViaVmRedefine(Class<?> target,
                                                              long klass,
                                                              long[] layout,
                                                              VmRedefineCallback callback) {
        throw new UnsupportedOperationException("Direct VM_RedefineClasses hidden bridge is unavailable");
    }

    /** Called only inside the shared coordinator's verified, single-class window. */
    default IJVNTIPointer retransformHiddenClass(Class<?> target, long klass, long[] layout) {
        throw new UnsupportedOperationException("Native hidden self-reference repair is unavailable");
    }
    boolean isModifiableClass(Class<?> clazz);
    boolean isRetransformClassesSupported();
    boolean isTransformerHookInstalled();
    IJVNTIPointer retransformClasses(Class<?>[] classes);

    IJVNTIPointer allocate();

    IJVNTIPointer deallocate();

    IJVNTIPointer addCapabilities();

    IJVNTIPointer setEventCallbacks();

    IJVNTIPointer setEventNotificationMode();
}
