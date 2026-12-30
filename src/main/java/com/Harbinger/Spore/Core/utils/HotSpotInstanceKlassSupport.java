package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.HiddenRetransformCoordinator;
import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 64-bit HotSpot (JDK 17) InstanceKlass support for safely subclassing {@code final}
 * classes and overriding {@code final} virtual methods (Strategy A) across all four
 * {@code ±UseCompressedOops × ±UseCompressedClassPointers} runtime modes.
 *
 * <p>Primary layout resolution uses JNA {@code gHotSpotVMStructs}/{@code gHotSpotVMTypes};
 * if JNA is unavailable, disabled via {@code -Dspore.instanceklass.disableJna=true}, or fails
 * self-verification, it transparently falls back to a pure-Java dynamic memory scanner using
 * only {@link Unsafe} and {@link MethodHandles.Lookup}.
 */
public final class HotSpotInstanceKlassSupport {
    public static final HotSpotInstanceKlassSupport INSTANCE = new HotSpotInstanceKlassSupport();

    public static final String PROP_DISABLED = "spore.instanceklass.disabled";
    public static final String PROP_DISABLE_JNA = "spore.instanceklass.disableJna";
    public static final String PROP_DISABLE_UNSEAL = "spore.instanceklass.disableUnseal";

    private static final ThreadLocal<Map<String, FlushSpec>> ACTIVE_DEOPT_FLUSH = new ThreadLocal<>();

    private static final int JVM_ACC_PUBLIC = 0x0001;
    private static final int JVM_ACC_PRIVATE = 0x0002;
    private static final int JVM_ACC_PROTECTED = 0x0004;
    private static final int JVM_ACC_STATIC = 0x0008;
    private static final int JVM_ACC_FINAL = 0x0010;
    private static final int JVM_ACC_SYNCHRONIZED = 0x0020;
    private static final int JVM_ACC_SUPER = 0x0020;
    private static final int JVM_ACC_INTERFACE = 0x0200;
    private static final int JVM_ACC_ABSTRACT = 0x0400;
    private static final int JVM_ACC_HIDDEN = 0x04000000;

    private static final int VTABLE_NONVIRTUAL = -2;
    private static final int VTABLE_INVALID = -3;
    private static final byte INIT_STATE_LINKED = 2;

    private static final long MIN_NATIVE_PTR = 0x100000L;
    private static final long MAX_METASPACE_DELTA = 64L << 20;

    public enum ResolutionMode {
        VMSTRUCTS_JNA,
        PURE_JAVA_SCAN,
        UNAVAILABLE
    }

    public record PreparedSubclassInfo(
            Class<?> targetClass,
            boolean subclassable,
            boolean targetWasFinal,
            boolean targetUnfinalized,
            Map<Class<?>, Set<String>> nonVirtualMethodsByOwner,
            Map<Class<?>, Set<String>> clearedFinalMethodsByOwner
    ) {
        public boolean isNonVirtual(Class<?> owner, String signature) {
            if (owner == null || signature == null) {
                return false;
            }
            Set<String> set = nonVirtualMethodsByOwner.get(owner);
            return set != null && set.contains(signature);
        }

        public boolean wasFinalMethodCleared(Class<?> owner, String signature) {
            if (owner == null || signature == null) {
                return false;
            }
            Set<String> set = clearedFinalMethodsByOwner.get(owner);
            return set != null && set.contains(signature);
        }

        public boolean canOverrideMethod(Class<?> owner, String signature, int reflectedModifiers) {
            if (isNonVirtual(owner, signature)) {
                return false;
            }
            if (Modifier.isFinal(reflectedModifiers)) {
                return wasFinalMethodCleared(owner, signature);
            }
            return true;
        }
    }

    private final ReentrantLock metadataLock = new ReentrantLock();
    private final Map<Class<?>, PreparedClassRecord> preparedClassCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private volatile Layout cachedLayout;

    private HotSpotInstanceKlassSupport() {
    }

    public boolean isAvailable() {
        return resolveLayout().available();
    }

    public ResolutionMode getResolutionMode() {
        return resolveLayout().mode();
    }

    public String getUnavailableReason() {
        return resolveLayout().reason();
    }

    public boolean isCompressedClassPointers() {
        Layout layout = resolveLayout();
        if (layout.available()) {
            return layout.compressedClassPointers();
        }
        return detectCompressedClassPointersByFieldOffset(ClassUtil.getUnsafe());
    }

    /**
     * Returns whether clearing {@code InstanceKlass::_permitted_subclasses} to dynamically subclass
     * {@code sealed} non-JDK classes is available and enabled.
     */
    public boolean canUnsealClasses() {
        if (Boolean.getBoolean(PROP_DISABLE_UNSEAL)) {
            return false;
        }
        Layout layout = resolveLayout();
        return layout.available() && layout.ikPermittedSubclassesOffset() >= 0L;
    }

    /**
     * Triggers a JVMTI {@code RetransformClasses} safepoint on {@code targets} when the exact
     * JNI bridge is available, returning identical bytecode so HotSpot actually executes
     * {@code VM_RedefineClasses} / {@code CodeCache::flush_evol_dependents_on}, deoptimizing
     * callers that devirtualized/inlined {@code final} or patched methods and clearing
     * {@code CompiledIC} call sites.
     */
    static boolean flushJitEvolutionDependencies(Class<?>... targets) {
        if (targets == null || targets.length == 0 || ACTIVE_DEOPT_FLUSH.get() != null) {
            return false;
        }
        Map<Class<?>, FlushSpec> specs = new LinkedHashMap<>();
        for (Class<?> target : targets) {
            if (target != null) {
                specs.put(target, FlushSpec.IDENTITY);
            }
        }
        return flushJitEvolutionDependenciesWithSpecs(specs);
    }

    private static boolean flushJitEvolutionDependenciesWithSpecs(Map<Class<?>, FlushSpec> specs) {
        if (specs == null || specs.isEmpty() || ACTIVE_DEOPT_FLUSH.get() != null) {
            return false;
        }
        try {
            return JvmtiDeoptBridge.flush(specs);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Prepares {@code target} and its non-JDK superclass chain for dynamic subclassing
     * under Strategy A:
     * <ul>
     *   <li>If {@code target} is {@code final}, promotes all non-static, non-private,
     *       non-constructor methods with {@code vtable_index < 0} to {@code Method::JVM_ACC_FINAL}
     *       <em>before</em> clearing {@code Klass::JVM_ACC_FINAL} (leaving
     *       {@code Klass::_modifier_flags} untouched).</li>
     *   <li>Across {@code target} and its non-JDK superclasses, clears {@code Method::JVM_ACC_FINAL}
     *       for any {@code final} method with {@code vtable_index >= 0}, while preserving and
     *       recording all {@code vtable_index < 0} non-virtual methods so callers skip them.</li>
     * </ul>
     */
    public PreparedSubclassInfo prepareForSubclassing(Class<?> target) {
        if (target == null) {
            return new PreparedSubclassInfo(null, false, false, false, Map.of(), Map.of());
        }
        boolean targetModifierFinal = Modifier.isFinal(target.getModifiers());
        boolean targetWasSealed = target.isSealed();
        if (target.isPrimitive() || target.isArray() || target.isInterface()
                || target.isHidden()) {
            return new PreparedSubclassInfo(target, false, targetModifierFinal, false, Map.of(), Map.of());
        }
        if (isProtectedJdkClass(target)) {
            return new PreparedSubclassInfo(target, !targetModifierFinal && !targetWasSealed, targetModifierFinal, false, Map.of(), Map.of());
        }

        Layout layout = resolveLayout();
        if (!layout.available()) {
            return new PreparedSubclassInfo(target, !targetModifierFinal && !targetWasSealed, targetModifierFinal, false, Map.of(), Map.of());
        }

        List<Class<?>> deoptFlushTargets = new ArrayList<>();
        PreparedSubclassInfo result;
        metadataLock.lock();
        try {
            Map<Class<?>, Set<String>> nonVirtualByOwner = new IdentityHashMap<>();
            Map<Class<?>, Set<String>> clearedFinalByOwner = new IdentityHashMap<>();
            boolean targetUnfinalized = false;
            boolean subclassable = !targetModifierFinal && !targetWasSealed;

            for (Class<?> cursor = target;
                 cursor != null && cursor != Object.class && !isProtectedJdkClass(cursor);
                 cursor = cursor.getSuperclass()) {
                boolean allowUnfinalizeClass = (cursor == target);
                PreparedClassRecord rec = prepareSingleClassLocked(layout, cursor, allowUnfinalizeClass, deoptFlushTargets);
                if (cursor == target) {
                    targetUnfinalized = rec.classUnfinalized();
                    subclassable = !rec.klassStillFinal() && !rec.klassStillSealed();
                }
                if (!rec.nonVirtualSignatures().isEmpty()) {
                    nonVirtualByOwner.put(cursor, rec.nonVirtualSignatures());
                }
                if (!rec.clearedFinalSignatures().isEmpty()) {
                    clearedFinalByOwner.put(cursor, rec.clearedFinalSignatures());
                }
            }

            result = new PreparedSubclassInfo(
                    target,
                    subclassable,
                    targetModifierFinal,
                    targetUnfinalized,
                    Collections.unmodifiableMap(nonVirtualByOwner),
                    Collections.unmodifiableMap(clearedFinalByOwner)
            );
        } catch (Throwable t) {
            LogUtil.errorf("HotSpotInstanceKlassSupport.prepareForSubclassing failed for %s: %s",
                    target.getName(), t.getMessage());
            LogUtil.printStackTrace(t);
            return new PreparedSubclassInfo(target, !targetModifierFinal && !targetWasSealed, targetModifierFinal, false, Map.of(), Map.of());
        } finally {
            metadataLock.unlock();
        }

        if (!deoptFlushTargets.isEmpty()) {
            // Safepoint flush outside metadataLock to deoptimize C1/C2 callers that devirtualized/inlined
            // previously-final classes or methods, synchronizing class/method ACC_FINAL bits in the
            // scratch classfile so VM_RedefineClasses passes modifier checks and flushes evol_method
            // dependencies cleanly.
            Map<Class<?>, FlushSpec> specs = new LinkedHashMap<>();
            for (Class<?> flushed : deoptFlushTargets) {
                PreparedClassRecord rec = preparedClassCache.get(flushed);
                if (rec != null) {
                    specs.put(flushed, new FlushSpec(
                            true,
                            flushed == target && rec.classUnfinalized(),
                            rec.clearedFinalSignatures(),
                            rec.nonVirtualSignatures()
                    ));
                } else {
                    specs.put(flushed, FlushSpec.IDENTITY);
                }
            }
            if (flushJitEvolutionDependenciesWithSpecs(specs)) {
                reassertClearedFinalBitsAfterFlush(layout, target, deoptFlushTargets);
            }
        }
        return result;
    }

    private void reassertClearedFinalBitsAfterFlush(Layout layout, Class<?> target, List<Class<?>> flushedClasses) {
        metadataLock.lock();
        try {
            Unsafe unsafe = layout.unsafe();
            for (Class<?> clazz : flushedClasses) {
                long klassPtr = readClassKlassPointer(layout, clazz);
                if (!isValidNativePointer(klassPtr)) {
                    continue;
                }
                PreparedClassRecord rec = preparedClassCache.get(clazz);
                if (rec == null) {
                    continue;
                }
                if (clazz == target && rec.classUnfinalized()) {
                    casClearBit(unsafe, klassPtr + layout.klassAccessFlagsOffset(), JVM_ACC_FINAL);
                }
                if (!rec.clearedFinalSignatures().isEmpty() || !rec.nonVirtualSignatures().isEmpty()) {
                    for (MethodMeta meta : inspectClassMethods(layout, clazz, klassPtr)) {
                        if (meta.isConstructorOrClinit() || meta.signature() == null) {
                            continue;
                        }
                        if (rec.clearedFinalSignatures().contains(meta.signature()) && meta.vtableIndex() >= 0) {
                            casClearBit(unsafe, meta.methodPtr() + layout.methodAccessFlagsOffset(), JVM_ACC_FINAL);
                        } else if (rec.nonVirtualSignatures().contains(meta.signature()) && meta.vtableIndex() < 0) {
                            casSetBit(unsafe, meta.methodPtr() + layout.methodAccessFlagsOffset(), JVM_ACC_FINAL);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            metadataLock.unlock();
        }
    }

    /**
     * Verifies that {@code wrapper} has the exact same HotSpot instance size ({@code _layout_helper})
     * as {@code target} before replacing an object's {@code KlassPointer}.
     */
    public boolean verifyCompatibleLayout(Class<?> target, Class<?> wrapper) {
        if (target == null || wrapper == null) {
            return false;
        }
        Layout layout = resolveLayout();
        if (!layout.available()) {
            return true;
        }
        try {
            long targetKlass = readClassKlassPointer(layout, target);
            long wrapperKlass = readClassKlassPointer(layout, wrapper);
            if (!isValidNativePointer(targetKlass) || !isValidNativePointer(wrapperKlass)) {
                return false;
            }
            int targetLh = layout.unsafe().getInt(targetKlass + layout.klassLayoutHelperOffset());
            int wrapperLh = layout.unsafe().getInt(wrapperKlass + layout.klassLayoutHelperOffset());
            if (targetLh <= 0 || targetLh != wrapperLh) {
                LogUtil.errorf("HotSpotInstanceKlassSupport layout mismatch: target=%s (lh=%d), wrapper=%s (lh=%d)",
                        target.getName(), targetLh, wrapper.getName(), wrapperLh);
                return false;
            }
            return true;
        } catch (Throwable t) {
            LogUtil.errorf("HotSpotInstanceKlassSupport.verifyCompatibleLayout failed: %s", t.getMessage());
            return false;
        }
    }

    /**
     * Diagnostic helper returning the native 64-bit {@code Klass*} for {@code clazz}, or {@code 0} if unavailable.
     */
    long readKlassPointer(Class<?> clazz) {
        Layout layout = resolveLayout();
        if (!layout.available() || clazz == null) {
            return 0L;
        }
        return readClassKlassPointer(layout, clazz);
    }

    /**
     * Diagnostic helper decoding an instance's object-header KlassPointer into a 64-bit {@code Klass*}.
     */
    long decodeInstanceKlassPointer(Object instance) {
        Layout layout = resolveLayout();
        if (!layout.available() || instance == null) {
            return 0L;
        }
        return decodeObjectKlassPointer(layout, instance);
    }

    /**
     * Package-private entry exposing verified {@code Method*} metadata for sibling HotSpot helpers.
     */
    record MethodPointerEntry(long methodPtr, String signature, int vtableIndex, boolean constructorOrClinit) {
    }

    /**
     * Package-private bridge exposing core {@code Method} offsets already verified by this support.
     */
    record CoreMethodOffsets(
            ResolutionMode mode,
            Unsafe unsafe,
            long methodAccessFlagsOffset,
            long methodVtableIndexOffset,
            long methodConstMethodOffset
    ) {
    }

    CoreMethodOffsets getCoreMethodOffsets() {
        Layout layout = resolveLayout();
        if (!layout.available()) {
            return null;
        }
        return new CoreMethodOffsets(
                layout.mode(),
                layout.unsafe(),
                layout.methodAccessFlagsOffset(),
                layout.methodVtableIndexOffset(),
                layout.methodConstMethodOffset()
        );
    }

    /**
     * Inspects declared HotSpot {@code Method*} entries of {@code clazz} using the already-verified
     * layout (both JNA VMStructs and Pure-Java scanner paths). Unlike {@link #prepareForSubclassing},
     * this supports {@code sealed} and {@code hidden} classes without modifying any flags.
     */
    List<MethodPointerEntry> inspectDeclaredMethods(Class<?> clazz, boolean ensureLinked) {
        if (clazz == null || clazz.isPrimitive() || clazz.isArray() || clazz.isInterface()) {
            return List.of();
        }
        Layout layout = resolveLayout();
        if (!layout.available()) {
            return List.of();
        }
        long klassPtr = readClassKlassPointer(layout, clazz);
        if (!isValidNativePointer(klassPtr)) {
            return List.of();
        }
        if (ensureLinked && isClassUnlinked(layout, klassPtr)) {
            triggerLinkWithoutClinit(clazz);
        }
        List<MethodMeta> metas = inspectClassMethods(layout, clazz, klassPtr);
        if (metas.isEmpty()) {
            return List.of();
        }
        List<MethodPointerEntry> result = new ArrayList<>(metas.size());
        for (MethodMeta meta : metas) {
            result.add(new MethodPointerEntry(
                    meta.methodPtr(),
                    meta.signature(),
                    meta.vtableIndex(),
                    meta.isConstructorOrClinit()
            ));
        }
        return result;
    }

    /**
     * Resolves the native 64-bit HotSpot {@code Method*} for a single reflected method without
     * running {@code <clinit>}.
     */
    long resolveMethodPointer(Method method) {
        if (method == null) {
            return 0L;
        }
        Layout layout = resolveLayout();
        if (!layout.available()) {
            return 0L;
        }
        if (layout.dmhClass() != null && layout.rmnVmTargetOffset() >= 0) {
            try {
                MethodHandle mh = ClassUtil.getLookup().unreflect(method);
                long mPtr = extractMethodPtrFromHandle(layout, mh);
                if (isValidNativePointer(mPtr)) {
                    return mPtr;
                }
            } catch (Throwable ignored) {
            }
        }
        Class<?> owner = method.getDeclaringClass();
        String sig = method.getName() + Type.getMethodDescriptor(method);
        for (MethodPointerEntry entry : inspectDeclaredMethods(owner, true)) {
            if (sig.equals(entry.signature())) {
                return entry.methodPtr();
            }
        }
        return 0L;
    }

    /**
     * Diagnostic helper reading HotSpot's internal {@code Klass::_access_flags} for {@code clazz}.
     */
    int readKlassAccessFlags(Class<?> clazz) {
        Layout layout = resolveLayout();
        if (!layout.available() || clazz == null) {
            return 0;
        }
        long klass = readClassKlassPointer(layout, clazz);
        return layout.unsafe().getIntVolatile(null, klass + layout.klassAccessFlagsOffset());
    }

    private PreparedClassRecord prepareSingleClassLocked(Layout layout,
                                                         Class<?> clazz,
                                                         boolean allowUnfinalizeClass,
                                                         List<Class<?>> deoptFlushTargets) {
        PreparedClassRecord existing = preparedClassCache.get(clazz);
        if (existing != null && (!allowUnfinalizeClass || (!existing.klassStillFinal() && !existing.klassStillSealed()))) {
            return existing;
        }

        Unsafe unsafe = layout.unsafe();
        long klassPtr = readClassKlassPointer(layout, clazz);
        if (!isValidNativePointer(klassPtr)) {
            throw new IllegalStateException("Invalid Klass* for " + clazz.getName());
        }

        long klassAccAddr = klassPtr + layout.klassAccessFlagsOffset();
        int klassAcc = unsafe.getIntVolatile(null, klassAccAddr);
        boolean klassIsFinal = (klassAcc & JVM_ACC_FINAL) != 0;
        boolean klassIsSealed = clazz.isSealed();
        boolean unfinalizedNow = false;
        boolean unsealedNow = false;
        boolean newlyClearedAnyMethodFinal = false;

        // CRITICAL: Never clear Klass::JVM_ACC_FINAL before HotSpot links the class!
        // ClassFileParser::compute_vtable_size() sized the InstanceKlass vtable buffer at LOAD time
        // while the class was still final. Clearing JVM_ACC_FINAL before link_class() causes
        // klassVtable::initialize_vtable() to write new vtable entries past the allocated vtable
        // buffer (Metaspace overflow, fatal especially under -UseCompressedClassPointers).
        // Always link FIRST while Klass::JVM_ACC_FINAL is intact (without triggering <clinit>).
        boolean wasInitiallyUnlinked = isClassUnlinked(layout, klassPtr);
        if (wasInitiallyUnlinked) {
            triggerLinkWithoutClinit(clazz);
        }

        List<MethodMeta> methods = inspectClassMethods(layout, clazz, klassPtr);
        boolean stillUnlinked = isClassUnlinked(layout, klassPtr) || hasInvalidVtableIndex(methods);

        Set<String> nonVirtualSigs = new LinkedHashSet<>();
        Set<String> clearedFinalSigs = new LinkedHashSet<>();
        List<String> skippedLogEntries = new ArrayList<>();

        // Step 1 (CRITICAL ORDERING): Inspect and update Method::_access_flags BEFORE clearing Klass::JVM_ACC_FINAL
        // so no thread can ever observe a non-final class with a non-final vt<0 method.
        if (!stillUnlinked) {
            for (MethodMeta meta : methods) {
                if (meta.isConstructorOrClinit()) {
                    continue;
                }
                int mAcc = unsafe.getIntVolatile(null, meta.methodPtr() + layout.methodAccessFlagsOffset());
                if ((mAcc & (JVM_ACC_STATIC | JVM_ACC_PRIVATE)) != 0) {
                    continue;
                }

                int vt = meta.vtableIndex();
                if (vt < 0) {
                    if (klassIsFinal && allowUnfinalizeClass && (mAcc & JVM_ACC_FINAL) == 0) {
                        casSetBit(unsafe, meta.methodPtr() + layout.methodAccessFlagsOffset(), JVM_ACC_FINAL);
                    }
                    if (meta.signature() != null) {
                        nonVirtualSigs.add(meta.signature());
                        skippedLogEntries.add(meta.signature() + "[vt=" + vt + "]");
                    }
                } else {
                    if ((mAcc & JVM_ACC_FINAL) != 0) {
                        if (casClearBit(unsafe, meta.methodPtr() + layout.methodAccessFlagsOffset(), JVM_ACC_FINAL)) {
                            newlyClearedAnyMethodFinal = true;
                            if (meta.signature() != null) {
                                clearedFinalSigs.add(meta.signature());
                            }
                        }
                    } else if (existing != null && meta.signature() != null
                            && existing.clearedFinalSignatures().contains(meta.signature())) {
                        clearedFinalSigs.add(meta.signature());
                    }
                }
            }
        } else {
            // Still unlinked after link attempt: conservatively preserve explicit final methods.
            for (MethodMeta meta : methods) {
                if (meta.isConstructorOrClinit()) {
                    continue;
                }
                int mAcc = unsafe.getIntVolatile(null, meta.methodPtr() + layout.methodAccessFlagsOffset());
                if ((mAcc & (JVM_ACC_STATIC | JVM_ACC_PRIVATE)) != 0) {
                    continue;
                }
                if ((mAcc & JVM_ACC_FINAL) != 0 && meta.signature() != null) {
                    nonVirtualSigs.add(meta.signature());
                    skippedLogEntries.add(meta.signature() + "[vt=" + meta.vtableIndex() + ",unlinked]");
                }
            }
        }

        // Step 2: Clear Klass::_access_flags JVM_ACC_FINAL (leaving Klass::_modifier_flags untouched).
        if (klassIsFinal && allowUnfinalizeClass) {
            if (casClearBit(unsafe, klassAccAddr, JVM_ACC_FINAL)) {
                unfinalizedNow = true;
                klassIsFinal = false;
            } else {
                klassIsFinal = (unsafe.getIntVolatile(null, klassAccAddr) & JVM_ACC_FINAL) != 0;
            }
        }

        // Step 3: Replace InstanceKlass::_permitted_subclasses with HotSpot's empty short array
        // (same value observed on unsealed probe classes) on sealed target classes when enabled.
        if (klassIsSealed && allowUnfinalizeClass
                && !Boolean.getBoolean(PROP_DISABLE_UNSEAL)
                && layout.ikPermittedSubclassesOffset() >= 0L) {
            if (casWriteLong(unsafe, klassPtr + layout.ikPermittedSubclassesOffset(),
                    layout.emptyPermittedSubclassesPtr())) {
                klassIsSealed = clazz.isSealed();
                unsealedNow = !klassIsSealed;
            }
        }

        boolean wasUnfinalized = unfinalizedNow || (existing != null && existing.classUnfinalized());
        if (existing != null && !existing.clearedFinalSignatures().isEmpty()) {
            clearedFinalSigs.addAll(existing.clearedFinalSignatures());
        }

        if (!wasInitiallyUnlinked && (unfinalizedNow || newlyClearedAnyMethodFinal)) {
            deoptFlushTargets.add(clazz);
        }

        if (unfinalizedNow || unsealedNow || !clearedFinalSigs.isEmpty() || !skippedLogEntries.isEmpty()) {
            LogUtil.logf(
                    "HotSpotInstanceKlassSupport[%s]: prepared %s (unfinalizedClass=%s, unsealedClass=%s, clearedFinalMethods=%d, skippedNonVirtual=%s)",
                    layout.mode(),
                    clazz.getName(),
                    unfinalizedNow,
                    unsealedNow,
                    clearedFinalSigs.size(),
                    skippedLogEntries.isEmpty() ? "[]" : skippedLogEntries.toString()
            );
        }

        PreparedClassRecord record = new PreparedClassRecord(
                wasUnfinalized,
                klassIsFinal,
                klassIsSealed,
                nonVirtualSigs.isEmpty() ? Set.of() : Collections.unmodifiableSet(nonVirtualSigs),
                clearedFinalSigs.isEmpty() ? Set.of() : Collections.unmodifiableSet(clearedFinalSigs)
        );
        preparedClassCache.put(clazz, record);
        return record;
    }

    private boolean isClassUnlinked(Layout layout, long klassPtr) {
        if (layout.ikInitStateOffset() >= 0) {
            byte state = layout.unsafe().getByte(klassPtr + layout.ikInitStateOffset());
            return state < INIT_STATE_LINKED;
        }
        Unsafe unsafe = layout.unsafe();
        long methodsArr = unsafe.getLong(klassPtr + layout.ikMethodsOffset());
        if (!isValidNativePointer(methodsArr)) {
            return false;
        }
        int len = unsafe.getInt(methodsArr + layout.arrayLengthOffset());
        if (len <= 0 || len > 65536) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            long mPtr = unsafe.getLong(methodsArr + layout.arrayDataOffset() + i * 8L);
            if (isValidNativePointer(mPtr)
                    && unsafe.getInt(mPtr + layout.methodVtableIndexOffset()) == VTABLE_INVALID) {
                return true;
            }
        }
        return false;
    }

    private boolean hasInvalidVtableIndex(List<MethodMeta> methods) {
        for (MethodMeta meta : methods) {
            if (meta.vtableIndex() == VTABLE_INVALID) {
                return true;
            }
        }
        return false;
    }

    private void triggerLinkWithoutClinit(Class<?> clazz) {
        try {
            MethodHandles.Lookup trusted = ClassUtil.getLookup();
            Method[] declared = ClassReflectionUtil.getDeclaredMethods(clazz);
            for (Method m : declared) {
                try {
                    trusted.unreflect(m);
                    return;
                } catch (Throwable ignored) {
                }
            }
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    trusted.unreflectConstructor(ctor);
                    return;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private List<MethodMeta> inspectClassMethods(Layout layout, Class<?> clazz, long klassPtr) {
        Unsafe unsafe = layout.unsafe();
        long methodsArr = unsafe.getLong(klassPtr + layout.ikMethodsOffset());
        if (!isValidNativePointer(methodsArr)) {
            return List.of();
        }
        int len = unsafe.getInt(methodsArr + layout.arrayLengthOffset());
        if (len <= 0 || len > 65536) {
            return List.of();
        }

        if (layout.hasSymbolOffsets()) {
            List<MethodMeta> result = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                long mPtr = unsafe.getLong(methodsArr + layout.arrayDataOffset() + i * 8L);
                if (!isValidNativePointer(mPtr)) {
                    continue;
                }
                String name = readMethodNameFromSymbol(layout, mPtr);
                String desc = readMethodDescFromSymbol(layout, mPtr);
                boolean ctorOrClinit = "<init>".equals(name) || "<clinit>".equals(name);
                String sig = (name != null && desc != null) ? (name + desc) : null;
                int vt = unsafe.getInt(mPtr + layout.methodVtableIndexOffset());
                result.add(new MethodMeta(mPtr, sig, vt, ctorOrClinit));
            }
            return result;
        }

        // Pure-Java fallback: map Method* -> signature and constructor Method*s via ResolvedMethodName::vmtarget.
        Map<Long, String> ptrToSig = new HashMap<>();
        Set<Long> ctorPtrs = new HashSet<>();
        populateMethodPtrMapFromReflection(layout, clazz, ptrToSig, ctorPtrs);

        List<MethodMeta> result = new ArrayList<>(len);
        for (int i = 0; i < len; i++) {
            long mPtr = unsafe.getLong(methodsArr + layout.arrayDataOffset() + i * 8L);
            if (!isValidNativePointer(mPtr)) {
                continue;
            }
            boolean isCtor = ctorPtrs.contains(mPtr);
            String sig = ptrToSig.get(mPtr);
            int vt = unsafe.getInt(mPtr + layout.methodVtableIndexOffset());
            result.add(new MethodMeta(mPtr, sig, vt, isCtor));
        }
        return result;
    }

    private void populateMethodPtrMapFromReflection(Layout layout,
                                                    Class<?> clazz,
                                                    Map<Long, String> ptrToSig,
                                                    Set<Long> ctorPtrs) {
        MethodHandles.Lookup trusted = ClassUtil.getLookup();
        for (Method method : ClassReflectionUtil.getDeclaredMethods(clazz)) {
            try {
                MethodHandle mh = trusted.unreflect(method);
                long mPtr = extractMethodPtrFromHandle(layout, mh);
                if (isValidNativePointer(mPtr)) {
                    ptrToSig.put(mPtr, method.getName() + Type.getMethodDescriptor(method));
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    MethodHandle mh = trusted.unreflectConstructor(ctor);
                    long mPtr = extractMethodPtrFromHandle(layout, mh);
                    if (isValidNativePointer(mPtr)) {
                        ctorPtrs.add(mPtr);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static long extractMethodPtrFromHandle(Layout layout, MethodHandle mh) {
        if (mh == null
                || layout.dmhClass() == null
                || layout.mnClass() == null
                || layout.rmnClass() == null
                || layout.dmhMemberOffset() < 0
                || layout.mnMethodOffset() < 0
                || layout.rmnVmTargetOffset() < 0) {
            return 0L;
        }
        if (mh.isVarargsCollector()) {
            mh = mh.asFixedArity();
        }
        if (!layout.dmhClass().isInstance(mh)) {
            return 0L;
        }
        Unsafe unsafe = layout.unsafe();
        Object memberName = unsafe.getObject(mh, layout.dmhMemberOffset());
        if (!layout.mnClass().isInstance(memberName)) {
            return 0L;
        }
        Object rmn = unsafe.getObject(memberName, layout.mnMethodOffset());
        if (!layout.rmnClass().isInstance(rmn)) {
            return 0L;
        }
        return unsafe.getLong(rmn, layout.rmnVmTargetOffset());
    }

    private static String readMethodNameFromSymbol(Layout layout, long methodPtr) {
        return readConstMethodSymbol(layout, methodPtr, layout.constMethodNameIndexOffset());
    }

    private static String readMethodDescFromSymbol(Layout layout, long methodPtr) {
        return readConstMethodSymbol(layout, methodPtr, layout.constMethodSigIndexOffset());
    }

    private static String readConstMethodSymbol(Layout layout, long methodPtr, long indexOffset) {
        Unsafe unsafe = layout.unsafe();
        long cm = unsafe.getLong(methodPtr + layout.methodConstMethodOffset());
        if (!isValidNativePointer(cm)) {
            return null;
        }
        long cp = unsafe.getLong(cm + layout.constMethodConstantsOffset());
        if (!isValidNativePointer(cp)) {
            return null;
        }
        int cpIdx = Short.toUnsignedInt(unsafe.getShort(cm + indexOffset));
        if (cpIdx <= 0) {
            return null;
        }
        long symPtr = unsafe.getLong(cp + layout.constantPoolSize() + cpIdx * 8L);
        if (!isValidNativePointer(symPtr)) {
            return null;
        }
        int symLen = Short.toUnsignedInt(unsafe.getShort(symPtr + layout.symbolLengthOffset()));
        if (symLen < 0 || symLen > 65535) {
            return null;
        }
        byte[] bytes = new byte[symLen];
        long bodyBase = symPtr + layout.symbolBodyOffset();
        for (int i = 0; i < symLen; i++) {
            bytes[i] = unsafe.getByte(bodyBase + i);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static boolean casSetBit(Unsafe unsafe, long address, int bit) {
        for (int attempt = 0; attempt < 32; attempt++) {
            int current = unsafe.getIntVolatile(null, address);
            if ((current & bit) != 0) {
                return true;
            }
            if (unsafe.compareAndSwapInt(null, address, current, current | bit)) {
                return true;
            }
        }
        return (unsafe.getIntVolatile(null, address) & bit) != 0;
    }

    private static boolean casClearBit(Unsafe unsafe, long address, int bit) {
        for (int attempt = 0; attempt < 32; attempt++) {
            int current = unsafe.getIntVolatile(null, address);
            if ((current & bit) == 0) {
                return true;
            }
            if (unsafe.compareAndSwapInt(null, address, current, current & ~bit)) {
                return true;
            }
        }
        return (unsafe.getIntVolatile(null, address) & bit) == 0;
    }

    private static boolean casWriteLong(Unsafe unsafe, long address, long desired) {
        for (int attempt = 0; attempt < 32; attempt++) {
            long current = unsafe.getLongVolatile(null, address);
            if (current == desired) {
                return true;
            }
            if (unsafe.compareAndSwapLong(null, address, current, desired)) {
                return true;
            }
        }
        return unsafe.getLongVolatile(null, address) == desired;
    }

    private record PermittedSubclassesInfo(long offset, long emptyPtr) {
        static final PermittedSubclassesInfo UNAVAILABLE = new PermittedSubclassesInfo(-1L, 0L);
    }

    /**
     * Dynamically locates and self-verifies {@code InstanceKlass::_permitted_subclasses} using
     * built-in sealed/unsealed probes plus a throwaway in-memory sealed probe class.
     *
     * <p>Note: under {@code +UseCompressedClassPointers}, {@code InstanceKlass*} resides in
     * Compressed Class Space while {@code Array<u2>* _permitted_subclasses} resides in
     * Non-Class Metaspace (same region as {@code InstanceKlass::_methods}), and unsealed classes
     * share {@code Universe::the_empty_short_array()} (or {@code NULL}).
     */
    private static PermittedSubclassesInfo resolveAndVerifyPermittedSubclassesOffset(Unsafe unsafe,
                                                                                     long classKlassOff,
                                                                                     long ikMethodsOff,
                                                                                     long arrLenOff,
                                                                                     long vmsCandidateOffset) {
        try {
            long kSealed2 = unsafe.getLong(ProbeSealedBase.class, classKlassOff);
            long kSealed1 = unsafe.getLong(ProbeSealedSingle.class, classKlassOff);
            long kBase = unsafe.getLong(ProbeBase.class, classKlassOff);
            long kFinal = unsafe.getLong(ProbeFinal.class, classKlassOff);
            long kSize0 = unsafe.getLong(ProbeSize0.class, classKlassOff);
            if (!isValidNativePointer(kSealed2) || !isValidNativePointer(kSealed1)
                    || !isValidNativePointer(kBase) || !isValidNativePointer(kFinal) || !isValidNativePointer(kSize0)) {
                return PermittedSubclassesInfo.UNAVAILABLE;
            }
            long sealed2Methods = unsafe.getLong(kSealed2 + ikMethodsOff);
            long sealed1Methods = unsafe.getLong(kSealed1 + ikMethodsOff);
            if (!isValidNativePointer(sealed2Methods) || !isValidNativePointer(sealed1Methods)) {
                return PermittedSubclassesInfo.UNAVAILABLE;
            }

            long candidate = -1L;
            if (vmsCandidateOffset >= 8L && vmsCandidateOffset <= 1024L && (vmsCandidateOffset & 7L) == 0L
                    && matchesPermittedSubclassesSlot(unsafe, arrLenOff, vmsCandidateOffset,
                            kSealed2, kSealed1, sealed2Methods, sealed1Methods, kBase, kFinal, kSize0)) {
                candidate = vmsCandidateOffset;
            } else {
                int matches = 0;
                for (long off = 128L; off <= 768L; off += 8L) {
                    if (matchesPermittedSubclassesSlot(unsafe, arrLenOff, off,
                            kSealed2, kSealed1, sealed2Methods, sealed1Methods, kBase, kFinal, kSize0)) {
                        candidate = off;
                        matches++;
                    }
                }
                if (matches != 1) {
                    return PermittedSubclassesInfo.UNAVAILABLE;
                }
            }
            if (candidate < 0L) {
                return PermittedSubclassesInfo.UNAVAILABLE;
            }
            long emptyPtr = unsafe.getLong(kBase + candidate);
            // Bidirectional runtime proof on a disposable in-memory sealed class:
            // replacing klass + candidate with emptyPtr must flip Class.isSealed() from true to false
            // AND allow defining an unlisted subclass without IncompatibleClassChangeError.
            if (!verifyUnsealOnDisposableProbe(unsafe, classKlassOff, candidate, emptyPtr)) {
                return PermittedSubclassesInfo.UNAVAILABLE;
            }
            return new PermittedSubclassesInfo(candidate, emptyPtr);
        } catch (Throwable ignored) {
            return PermittedSubclassesInfo.UNAVAILABLE;
        }
    }

    private static boolean matchesPermittedSubclassesSlot(Unsafe unsafe,
                                                          long arrLenOff,
                                                          long off,
                                                          long kSealed2,
                                                          long kSealed1,
                                                          long sealed2Methods,
                                                          long sealed1Methods,
                                                          long kBase,
                                                          long kFinal,
                                                          long kSize0) {
        long p2 = unsafe.getLong(kSealed2 + off);
        long p1 = unsafe.getLong(kSealed1 + off);
        if (!isValidNativePointer(p2) || !isValidNativePointer(p1) || p1 == p2) {
            return false;
        }
        // Both _permitted_subclasses (Array<u2>*) and _methods (Array<Method*>*) live in Non-Class Metaspace.
        if (Math.abs(p2 - sealed2Methods) > MAX_METASPACE_DELTA
                || Math.abs(p1 - sealed1Methods) > MAX_METASPACE_DELTA
                || Math.abs(p2 - p1) > MAX_METASPACE_DELTA) {
            return false;
        }
        if (unsafe.getInt(p2 + arrLenOff) != 2 || unsafe.getInt(p1 + arrLenOff) != 1) {
            return false;
        }
        // Array<u2> payload starts immediately after the 4-byte _length field.
        long u2DataOff = arrLenOff + 4L;
        int idx2a = Short.toUnsignedInt(unsafe.getShort(p2 + u2DataOff));
        int idx2b = Short.toUnsignedInt(unsafe.getShort(p2 + u2DataOff + 2L));
        int idx1a = Short.toUnsignedInt(unsafe.getShort(p1 + u2DataOff));
        if (idx2a < 1 || idx2b < 1 || idx2a == idx2b || idx1a < 1) {
            return false;
        }
        // Unsealed classes all share the exact same pointer (Universe::the_empty_short_array() or NULL).
        long pBase = unsafe.getLong(kBase + off);
        long pFinal = unsafe.getLong(kFinal + off);
        long pSize0 = unsafe.getLong(kSize0 + off);
        if (pBase != pFinal || pBase != pSize0 || pBase == p1 || pBase == p2) {
            return false;
        }
        if (pBase != 0L) {
            if (!isValidNativePointer(pBase) || unsafe.getInt(pBase + arrLenOff) != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean verifyUnsealOnDisposableProbe(Unsafe unsafe,
                                                         long classKlassOff,
                                                         long permittedOff,
                                                         long emptyPtr) {
        try {
            String probeName = "com/Harbinger/Spore/Core/utils/SporeDisposableSealedProbe";
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, probeName, null, "java/lang/Object", null);
            cw.visitPermittedSubclass("com/Harbinger/Spore/Core/utils/SporeDisposableSealedProbeSub");
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            DisposableSealedLoader loader = new DisposableSealedLoader(HotSpotInstanceKlassSupport.class.getClassLoader());
            Class<?> probe = loader.define(probeName.replace('/', '.'), bytes);
            if (probe == null || !probe.isSealed()) {
                return false;
            }
            long probeKlass = unsafe.getLong(probe, classKlassOff);
            if (!isValidNativePointer(probeKlass)) {
                return false;
            }
            if (!casWriteLong(unsafe, probeKlass + permittedOff, emptyPtr)) {
                return false;
            }
            if (probe.isSealed()) {
                return false;
            }
            // Also verify HotSpot actually allows defining an unlisted subclass after unsealing.
            String unlistedName = "com/Harbinger/Spore/Core/utils/SporeDisposableUnlistedSub";
            ClassWriter subCw = new ClassWriter(0);
            subCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, unlistedName, null, probeName, null);
            subCw.visitEnd();
            Class<?> unlisted = loader.define(unlistedName.replace('/', '.'), subCw.toByteArray());
            return unlisted != null && probe.isAssignableFrom(unlisted);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isProtectedJdkClass(Class<?> clazz) {
        String name = clazz.getName();
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jdk.")
                || name.startsWith("sun.")
                || name.startsWith("com.sun.");
    }

    static boolean isValidNativePointer(long ptr) {
        return ptr >= MIN_NATIVE_PTR && (ptr & 7L) == 0L;
    }

    private static long readClassKlassPointer(Layout layout, Class<?> clazz) {
        return layout.unsafe().getLong(clazz, layout.classKlassOffset());
    }

    private static long decodeObjectKlassPointer(Layout layout, Object instance) {
        Unsafe unsafe = layout.unsafe();
        if (layout.compressedClassPointers()) {
            int narrow = unsafe.getInt(instance, layout.oopKlassOffset());
            return layout.narrowKlassBase() + (Integer.toUnsignedLong(narrow) << layout.narrowKlassShift());
        }
        return unsafe.getLong(instance, layout.oopKlassOffset());
    }

    private static boolean detectCompressedClassPointersByFieldOffset(Unsafe unsafe) {
        if (unsafe == null) {
            return true;
        }
        try {
            Field f = ProbeFirstInt.class.getDeclaredField("x");
            return unsafe.objectFieldOffset(f) == 12L;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private Layout resolveLayout() {
        Layout existing = cachedLayout;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedLayout != null) {
                return cachedLayout;
            }
            Layout resolved = initializeLayout();
            cachedLayout = resolved;
            return resolved;
        }
    }

    private Layout initializeLayout() {
        if (Boolean.getBoolean(PROP_DISABLED)) {
            return Layout.unavailable("Disabled by system property " + PROP_DISABLED);
        }
        String vm = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!vm.contains("hotspot") && !vm.contains("openjdk")) {
            return Layout.unavailable("Unsupported JVM: " + vm);
        }
        if (!arch.equals("amd64") && !arch.equals("x86_64") && !arch.equals("aarch64")) {
            return Layout.unavailable("Unsupported 64-bit architecture: " + arch);
        }
        Unsafe unsafe = ClassUtil.getUnsafe();
        if (unsafe == null || unsafe.addressSize() != 8) {
            return Layout.unavailable("64-bit sun.misc.Unsafe is unavailable");
        }

        // Force-link and initialize all built-in probe classes before any layout scan.
        ProbeBundle probes = ProbeBundle.create();

        String jnaFailure = null;
        if (!Boolean.getBoolean(PROP_DISABLE_JNA)) {
            try {
                Layout jnaLayout = VMStructsResolver.resolve(unsafe, probes);
                String verifyErr = verifyLayout(jnaLayout, probes);
                if (verifyErr == null) {
                    LogUtil.logf("HotSpotInstanceKlassSupport initialized via %s (compressedClassPointers=%s, nkBase=0x%x, nkShift=%d)",
                            jnaLayout.mode(), jnaLayout.compressedClassPointers(),
                            jnaLayout.narrowKlassBase(), jnaLayout.narrowKlassShift());
                    return jnaLayout;
                }
                jnaFailure = "VMStructs verification failed: " + verifyErr;
                LogUtil.logf("HotSpotInstanceKlassSupport JNA path rejected (%s), falling back to pure-Java scanner", jnaFailure);
            } catch (Throwable t) {
                jnaFailure = t.getClass().getSimpleName() + ": " + t.getMessage();
                LogUtil.logf("HotSpotInstanceKlassSupport JNA path unavailable (%s), falling back to pure-Java scanner", jnaFailure);
            }
        } else {
            jnaFailure = "Disabled by " + PROP_DISABLE_JNA;
        }

        try {
            Layout pureJavaLayout = PureJavaLayoutScanner.resolve(unsafe, probes);
            String verifyErr = verifyLayout(pureJavaLayout, probes);
            if (verifyErr == null) {
                LogUtil.logf("HotSpotInstanceKlassSupport initialized via %s (compressedClassPointers=%s, nkBase=0x%x, nkShift=%d)",
                        pureJavaLayout.mode(), pureJavaLayout.compressedClassPointers(),
                        pureJavaLayout.narrowKlassBase(), pureJavaLayout.narrowKlassShift());
                return pureJavaLayout;
            }
            String msg = "Pure-Java scanner verification failed: " + verifyErr + " (JNA: " + jnaFailure + ")";
            LogUtil.error("HotSpotInstanceKlassSupport unavailable: " + msg);
            return Layout.unavailable(msg);
        } catch (Throwable t) {
            String msg = "Pure-Java scanner failed: " + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + " (JNA: " + jnaFailure + ")";
            LogUtil.error("HotSpotInstanceKlassSupport unavailable: " + msg);
            return Layout.unavailable(msg);
        }
    }

    private String verifyLayout(Layout layout, ProbeBundle probes) {
        if (layout == null || !layout.available()) {
            return "layout is unavailable";
        }
        Unsafe unsafe = layout.unsafe();

        // 1. Verify Class -> Klass* and Object header -> Klass* encoding/decoding across all 6 probe instances.
        for (int i = 0; i < probes.classes.length; i++) {
            long fromClass = readClassKlassPointer(layout, probes.classes[i]);
            long fromObj = decodeObjectKlassPointer(layout, probes.instances[i]);
            if (!isValidNativePointer(fromClass) || fromClass != fromObj) {
                return "Klass pointer decode mismatch for " + probes.classes[i].getName()
                        + " (fromClass=0x" + Long.toHexString(fromClass)
                        + ", fromObj=0x" + Long.toHexString(fromObj) + ")";
            }
        }

        // 2. Verify Klass::_layout_helper deltas across ProbeSize0 / ProbeSize2 / ProbeSize6.
        int lh0 = unsafe.getInt(readClassKlassPointer(layout, ProbeSize0.class) + layout.klassLayoutHelperOffset());
        int lh2 = unsafe.getInt(readClassKlassPointer(layout, ProbeSize2.class) + layout.klassLayoutHelperOffset());
        int lh6 = unsafe.getInt(readClassKlassPointer(layout, ProbeSize6.class) + layout.klassLayoutHelperOffset());
        if (lh0 < 12 || lh0 > 32 || (lh0 & 7) != 0 || (lh2 - lh0) != 16 || (lh6 - lh0) != 48) {
            return "Unexpected _layout_helper values: lh0=" + lh0 + ", lh2=" + lh2 + ", lh6=" + lh6;
        }

        // 3. Verify Klass::_access_flags and Klass::_modifier_flags separation.
        int accBase = unsafe.getInt(readClassKlassPointer(layout, ProbeBase.class) + layout.klassAccessFlagsOffset());
        int accFinal = unsafe.getInt(readClassKlassPointer(layout, ProbeFinal.class) + layout.klassAccessFlagsOffset());
        int accAbs = unsafe.getInt(readClassKlassPointer(layout, ProbeAbstract.class) + layout.klassAccessFlagsOffset());
        int accIface = unsafe.getInt(readClassKlassPointer(layout, ProbeInterface.class) + layout.klassAccessFlagsOffset());
        if ((accBase & JVM_ACC_FINAL) != 0 || (accFinal & JVM_ACC_FINAL) == 0
                || (accAbs & JVM_ACC_ABSTRACT) == 0 || (accIface & JVM_ACC_INTERFACE) == 0
                || (accBase & JVM_ACC_HIDDEN) != 0 || (accFinal & JVM_ACC_HIDDEN) != 0) {
            return "Unexpected Klass::_access_flags values";
        }
        if (layout.klassModifierFlagsOffset() >= 0) {
            int modFinal = unsafe.getInt(readClassKlassPointer(layout, ProbeFinal.class) + layout.klassModifierFlagsOffset());
            if (modFinal != ProbeFinal.class.getModifiers()) {
                return "Klass::_modifier_flags does not match Class.getModifiers()";
            }
            if (layout.klassModifierFlagsOffset() == layout.klassAccessFlagsOffset()) {
                return "Klass::_access_flags collided with Klass::_modifier_flags";
            }
        }

        // 4. Verify Method table inspection, Method::_access_flags, and Method::_vtable_index on ProbeFinal.
        long kFinal = readClassKlassPointer(layout, ProbeFinal.class);
        List<MethodMeta> metas = inspectClassMethods(layout, ProbeFinal.class, kFinal);
        Map<String, MethodMeta> bySig = new HashMap<>();
        int ctorCount = 0;
        for (MethodMeta m : metas) {
            if (m.isConstructorOrClinit()) {
                ctorCount++;
            } else if (m.signature() != null) {
                bySig.put(m.signature(), m);
            }
        }
        if (ctorCount < 1) {
            return "No constructor identified in ProbeFinal";
        }
        MethodMeta virt1 = bySig.get("virt1()I");
        MethodMeta virt2 = bySig.get("virt2()I");
        MethodMeta virt3 = bySig.get("virt3()I");
        MethodMeta only = bySig.get("finalClassOnly()I");
        MethodMeta priv = bySig.get("privateHelper()I");
        MethodMeta stat = bySig.get("staticHelper()I");
        if (virt1 == null || virt2 == null || virt3 == null || only == null || priv == null || stat == null) {
            return "Missing expected ProbeFinal methods: found=" + bySig.keySet();
        }
        if (virt1.vtableIndex() < 5 || virt2.vtableIndex() < 5 || virt3.vtableIndex() < 5
                || virt1.vtableIndex() == virt2.vtableIndex()
                || virt2.vtableIndex() == virt3.vtableIndex()
                || virt1.vtableIndex() == virt3.vtableIndex()) {
            return "Unexpected virtual vtable indices on ProbeFinal: "
                    + virt1.vtableIndex() + "," + virt2.vtableIndex() + "," + virt3.vtableIndex();
        }
        if (only.vtableIndex() != VTABLE_NONVIRTUAL
                || priv.vtableIndex() != VTABLE_NONVIRTUAL
                || stat.vtableIndex() != VTABLE_NONVIRTUAL) {
            return "Unexpected non-virtual vtable indices on ProbeFinal: "
                    + only.vtableIndex() + "," + priv.vtableIndex() + "," + stat.vtableIndex();
        }
        int a1 = unsafe.getInt(virt1.methodPtr() + layout.methodAccessFlagsOffset());
        int a2 = unsafe.getInt(virt2.methodPtr() + layout.methodAccessFlagsOffset());
        int a3 = unsafe.getInt(virt3.methodPtr() + layout.methodAccessFlagsOffset());
        int aOnly = unsafe.getInt(only.methodPtr() + layout.methodAccessFlagsOffset());
        int aPriv = unsafe.getInt(priv.methodPtr() + layout.methodAccessFlagsOffset());
        int aStat = unsafe.getInt(stat.methodPtr() + layout.methodAccessFlagsOffset());
        if ((a1 & JVM_ACC_FINAL) != 0
                || (a2 & JVM_ACC_FINAL) == 0
                || (a3 & (JVM_ACC_PROTECTED | JVM_ACC_SYNCHRONIZED)) != (JVM_ACC_PROTECTED | JVM_ACC_SYNCHRONIZED)
                || (aOnly & (JVM_ACC_FINAL | JVM_ACC_STATIC | JVM_ACC_PRIVATE)) != 0
                || (aPriv & JVM_ACC_PRIVATE) == 0
                || (aStat & JVM_ACC_STATIC) == 0) {
            return "Unexpected Method::_access_flags on ProbeFinal";
        }
        return null;
    }

    /**
     * Isolated JNA VMStructs resolver so absence of JNA on classpath never fails classloading of
     * {@link HotSpotInstanceKlassSupport}.
     */
    private static final class VMStructsResolver {
        private static Layout resolve(Unsafe unsafe, ProbeBundle probes) {
            NativeLibrary jvm = NativeLibrary.getInstance("jvm");
            Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMStructs").getPointer(0);
            long typeOffset = globalLong(jvm, "gHotSpotVMStructEntryTypeNameOffset");
            long nameOffset = globalLong(jvm, "gHotSpotVMStructEntryFieldNameOffset");
            long staticOffset = globalLong(jvm, "gHotSpotVMStructEntryIsStaticOffset");
            long offsetOffset = globalLong(jvm, "gHotSpotVMStructEntryOffsetOffset");
            long addressOffset = globalLong(jvm, "gHotSpotVMStructEntryAddressOffset");
            long stride = globalLong(jvm, "gHotSpotVMStructEntryArrayStride");
            if (table == null || stride < 32 || stride > 128) {
                throw new UnsupportedOperationException("Unexpected gHotSpotVMStructs table layout");
            }

            Map<String, Long> fields = new HashMap<>();
            long classKlassOff = -1;
            long nkBaseAddr = 0;
            long nkShiftAddr = 0;

            for (int i = 0; i < 30000; i++) {
                Pointer entry = table.share(i * stride);
                Pointer tp = entry.getPointer(typeOffset);
                Pointer np = entry.getPointer(nameOffset);
                if (tp == null || np == null) {
                    break;
                }
                String type = tp.getString(0);
                String name = np.getString(0);
                boolean isStatic = entry.getInt(staticOffset) != 0;
                if (!isStatic) {
                    fields.put(type + "::" + name, entry.getLong(offsetOffset));
                } else {
                    Pointer addr = entry.getPointer(addressOffset);
                    if (addr != null) {
                        if ("java_lang_Class".equals(type) && "_klass_offset".equals(name)) {
                            classKlassOff = addr.getInt(0);
                        } else if ("CompressedKlassPointers".equals(type) && "_narrow_klass._base".equals(name)) {
                            nkBaseAddr = Pointer.nativeValue(addr);
                        } else if ("CompressedKlassPointers".equals(type) && "_narrow_klass._shift".equals(name)) {
                            nkShiftAddr = Pointer.nativeValue(addr);
                        }
                    }
                }
            }

            long cpSize = readTypeSize(jvm, "ConstantPool");
            long oopKlassOff = fields.getOrDefault("oopDesc::_metadata._klass",
                    fields.getOrDefault("oopDesc::_metadata._compressed_klass", 8L));
            long klassAccessFlagsOff = requireField(fields, "Klass::_access_flags");
            long klassModifierFlagsOff = fields.getOrDefault("Klass::_modifier_flags", -1L);
            long klassLayoutHelperOff = requireField(fields, "Klass::_layout_helper");
            long ikMethodsOff = requireField(fields, "InstanceKlass::_methods");
            long ikInitStateOff = fields.getOrDefault("InstanceKlass::_init_state", -1L);
            PermittedSubclassesInfo permittedInfo = resolveAndVerifyPermittedSubclassesOffset(
                    unsafe,
                    classKlassOff,
                    ikMethodsOff,
                    fields.getOrDefault("Array<Method*>::_length",
                            requireField(fields, "Array<Klass*>::_length")),
                    fields.getOrDefault("InstanceKlass::_permitted_subclasses", -1L)
            );
            long arrLenOff = fields.getOrDefault("Array<Method*>::_length",
                    requireField(fields, "Array<Klass*>::_length"));
            long arrDataOff = fields.getOrDefault("Array<Method*>::_data[0]",
                    requireField(fields, "Array<Klass*>::_data[0]"));
            long methodAccOff = requireField(fields, "Method::_access_flags");
            long methodVtOff = requireField(fields, "Method::_vtable_index");
            long methodCmOff = requireField(fields, "Method::_constMethod");
            long cmConstantsOff = requireField(fields, "ConstMethod::_constants");
            long cmNameOff = requireField(fields, "ConstMethod::_name_index");
            long cmSigOff = requireField(fields, "ConstMethod::_signature_index");
            long symLenOff = requireField(fields, "Symbol::_length");
            long symBodyOff = requireField(fields, "Symbol::_body[0]");

            if (classKlassOff < 8 || classKlassOff > 128) {
                throw new UnsupportedOperationException("Invalid java_lang_Class::_klass_offset: " + classKlassOff);
            }

            long nkBase = nkBaseAddr != 0 ? unsafe.getLong(nkBaseAddr) : 0L;
            int nkShift = nkShiftAddr != 0 ? unsafe.getInt(nkShiftAddr) : 0;
            boolean compressed = detectCompressedClassPointersByFieldOffset(unsafe);

            // Cross-check uncompressed vs compressed against probe instance header
            long sampleKlass = unsafe.getLong(ProbeFinal.class, classKlassOff);
            if (!compressed) {
                if (unsafe.getLong(probes.probeFinal, oopKlassOff) != sampleKlass) {
                    compressed = true;
                }
            } else {
                long decoded = nkBase + (Integer.toUnsignedLong(unsafe.getInt(probes.probeFinal, oopKlassOff)) << nkShift);
                if (decoded != sampleKlass && unsafe.getLong(probes.probeFinal, oopKlassOff) == sampleKlass) {
                    compressed = false;
                }
            }

            return new Layout(
                    ResolutionMode.VMSTRUCTS_JNA,
                    unsafe,
                    compressed,
                    compressed ? nkBase : 0L,
                    compressed ? nkShift : 0,
                    classKlassOff,
                    oopKlassOff,
                    klassAccessFlagsOff,
                    klassModifierFlagsOff,
                    klassLayoutHelperOff,
                    ikMethodsOff,
                    ikInitStateOff,
                    permittedInfo.offset(),
                    permittedInfo.emptyPtr(),
                    arrLenOff,
                    arrDataOff,
                    methodAccOff,
                    methodVtOff,
                    methodCmOff,
                    cmConstantsOff,
                    cmNameOff,
                    cmSigOff,
                    cpSize,
                    symLenOff,
                    symBodyOff,
                    null,
                    null,
                    null,
                    -1L,
                    -1L,
                    -1L,
                    null
            );
        }

        private static long globalLong(NativeLibrary jvm, String name) {
            return jvm.getGlobalVariableAddress(name).getLong(0);
        }

        private static long requireField(Map<String, Long> fields, String key) {
            Long v = fields.get(key);
            if (v == null || v < 0 || v > 8192) {
                throw new UnsupportedOperationException("Missing VMStructs field: " + key);
            }
            return v;
        }

        private static long readTypeSize(NativeLibrary jvm, String wanted) {
            Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMTypes").getPointer(0);
            long nameOffset = globalLong(jvm, "gHotSpotVMTypeEntryTypeNameOffset");
            long sizeOffset = globalLong(jvm, "gHotSpotVMTypeEntrySizeOffset");
            long stride = globalLong(jvm, "gHotSpotVMTypeEntryArrayStride");
            if (table == null || stride < 24 || stride > 128) {
                throw new UnsupportedOperationException("Unexpected gHotSpotVMTypes table layout");
            }
            for (int i = 0; i < 30000; i++) {
                Pointer entry = table.share(i * stride);
                Pointer np = entry.getPointer(nameOffset);
                if (np == null) {
                    break;
                }
                if (wanted.equals(np.getString(0))) {
                    long size = entry.getLong(sizeOffset);
                    if (size > 0 && size <= 8192 && (size & 7L) == 0L) {
                        return size;
                    }
                    break;
                }
            }
            throw new UnsupportedOperationException("Missing VMTypes size for: " + wanted);
        }
    }

    /**
     * Pure-Java dynamic memory scanner (zero JNA dependency).
     * Never dereferences an unverified native pointer: all Metaspace candidates are bounded
     * against known {@code Method*} addresses obtained from {@code ResolvedMethodName}.
     */
    private static final class PureJavaLayoutScanner {
        private static Layout resolve(Unsafe unsafe, ProbeBundle probes) throws Exception {
            long oopKlassOff = 8L;
            boolean compressedKlass = detectCompressedClassPointersByFieldOffset(unsafe);

            // 1. Scan java.lang.Class for _klass_offset and recover (nkBase, nkShift).
            long classKlassOff = -1;
            long nkBase = 0;
            int nkShift = 0;

            for (long off = 8; off <= 128; off += 8) {
                long[] ks = new long[probes.classes.length];
                Set<Long> unique = new HashSet<>();
                boolean allValid = true;
                for (int i = 0; i < probes.classes.length; i++) {
                    long k = unsafe.getLong(probes.classes[i], off);
                    if (!isValidNativePointer(k) || !unique.add(k)) {
                        allValid = false;
                        break;
                    }
                    ks[i] = k;
                }
                if (!allValid) {
                    continue;
                }

                if (!compressedKlass) {
                    boolean match = true;
                    for (int i = 0; i < probes.instances.length; i++) {
                        if (unsafe.getLong(probes.instances[i], oopKlassOff) != ks[i]) {
                            match = false;
                            break;
                        }
                    }
                    if (match) {
                        classKlassOff = off;
                        break;
                    }
                } else {
                    long[] narrowVals = new long[probes.instances.length];
                    for (int i = 0; i < probes.instances.length; i++) {
                        narrowVals[i] = Integer.toUnsignedLong(unsafe.getInt(probes.instances[i], oopKlassOff));
                    }
                    int[] shifts = {0, 3, 1, 2, 4, 5, 6};
                    for (int shift : shifts) {
                        long base = ks[0] - (narrowVals[0] << shift);
                        if (base < 0 || (base & 0xFFFL) != 0L) {
                            continue;
                        }
                        boolean match = true;
                        for (int i = 1; i < probes.instances.length; i++) {
                            if (base + (narrowVals[i] << shift) != ks[i]) {
                                match = false;
                                break;
                            }
                        }
                        if (match) {
                            classKlassOff = off;
                            nkBase = base;
                            nkShift = shift;
                            break;
                        }
                    }
                    if (classKlassOff != -1) {
                        break;
                    }
                }
            }
            if (classKlassOff == -1) {
                throw new IllegalStateException("Unable to locate java_lang_Class::_klass_offset");
            }

            long kBase = unsafe.getLong(ProbeBase.class, classKlassOff);
            long kFinal = unsafe.getLong(ProbeFinal.class, classKlassOff);
            long kAbs = unsafe.getLong(ProbeAbstract.class, classKlassOff);
            long kIface = unsafe.getLong(ProbeInterface.class, classKlassOff);
            long kSize0 = unsafe.getLong(ProbeSize0.class, classKlassOff);
            long kSize2 = unsafe.getLong(ProbeSize2.class, classKlassOff);
            long kSize6 = unsafe.getLong(ProbeSize6.class, classKlassOff);

            // 2. Scan Klass::_layout_helper using 0 / 2 / 6 long fields (deltas 16 and 48, valid for 8 & 16B alignment).
            long layoutHelperOff = -1;
            for (long off = 0; off <= 64; off += 4) {
                int lh0 = unsafe.getInt(kSize0 + off);
                int lh2 = unsafe.getInt(kSize2 + off);
                int lh6 = unsafe.getInt(kSize6 + off);
                if (lh0 >= 12 && lh0 <= 32 && (lh0 & 7) == 0 && (lh2 - lh0) == 16 && (lh6 - lh0) == 48) {
                    layoutHelperOff = off;
                    break;
                }
            }
            if (layoutHelperOff == -1) {
                throw new IllegalStateException("Unable to locate Klass::_layout_helper");
            }

            // 3. Scan Klass::_access_flags and Klass::_modifier_flags.
            long accessFlagsOff = -1;
            long modifierFlagsOff = -1;
            int accessFlagMatches = 0;
            for (long off = 8; off <= 256; off += 4) {
                int fBase = unsafe.getInt(kBase + off);
                int fFinal = unsafe.getInt(kFinal + off);
                int fAbs = unsafe.getInt(kAbs + off);
                int fIface = unsafe.getInt(kIface + off);

                if (fBase == ProbeBase.class.getModifiers()
                        && fFinal == ProbeFinal.class.getModifiers()
                        && fAbs == ProbeAbstract.class.getModifiers()
                        && fIface == ProbeInterface.class.getModifiers()) {
                    modifierFlagsOff = off;
                    continue;
                }
                boolean baseOk = (fBase & (JVM_ACC_PUBLIC | JVM_ACC_SUPER)) == (JVM_ACC_PUBLIC | JVM_ACC_SUPER)
                        && (fBase & (JVM_ACC_FINAL | JVM_ACC_ABSTRACT | JVM_ACC_INTERFACE | JVM_ACC_STATIC | JVM_ACC_HIDDEN)) == 0;
                boolean finalOk = (fFinal & (JVM_ACC_PUBLIC | JVM_ACC_SUPER | JVM_ACC_FINAL)) == (JVM_ACC_PUBLIC | JVM_ACC_SUPER | JVM_ACC_FINAL)
                        && (fFinal & (JVM_ACC_ABSTRACT | JVM_ACC_INTERFACE | JVM_ACC_STATIC | JVM_ACC_HIDDEN)) == 0;
                boolean absOk = (fAbs & (JVM_ACC_PUBLIC | JVM_ACC_SUPER | JVM_ACC_ABSTRACT)) == (JVM_ACC_PUBLIC | JVM_ACC_SUPER | JVM_ACC_ABSTRACT)
                        && (fAbs & (JVM_ACC_FINAL | JVM_ACC_INTERFACE | JVM_ACC_STATIC | JVM_ACC_HIDDEN)) == 0;
                boolean ifaceOk = (fIface & (JVM_ACC_PUBLIC | JVM_ACC_ABSTRACT | JVM_ACC_INTERFACE)) == (JVM_ACC_PUBLIC | JVM_ACC_ABSTRACT | JVM_ACC_INTERFACE)
                        && (fIface & (JVM_ACC_FINAL | JVM_ACC_STATIC | JVM_ACC_HIDDEN)) == 0;
                if (baseOk && finalOk && absOk && ifaceOk) {
                    accessFlagsOff = off;
                    accessFlagMatches++;
                }
            }
            if (accessFlagsOff == -1 || accessFlagMatches != 1) {
                throw new IllegalStateException("Unable to uniquely locate Klass::_access_flags (matches=" + accessFlagMatches + ")");
            }

            // 4. Resolve DirectMethodHandle -> MemberName -> ResolvedMethodName::vmtarget.
            MethodHandles.Lookup trusted = ClassUtil.getLookup();
            Class<?> dmhClass = Class.forName("java.lang.invoke.DirectMethodHandle");
            long dmhMemberOff = unsafe.objectFieldOffset(dmhClass.getDeclaredField("member"));
            Class<?> mnClass = Class.forName("java.lang.invoke.MemberName");
            long mnMethodOff = unsafe.objectFieldOffset(mnClass.getDeclaredField("method"));

            Method mVirt1 = ProbeFinal.class.getDeclaredMethod("virt1");
            Method mVirt2 = ProbeFinal.class.getDeclaredMethod("virt2");
            Method mVirt3 = ProbeFinal.class.getDeclaredMethod("virt3");
            Method mOnly = ProbeFinal.class.getDeclaredMethod("finalClassOnly");
            Method mPriv = ProbeFinal.class.getDeclaredMethod("privateHelper");
            Method mStat = ProbeFinal.class.getDeclaredMethod("staticHelper");
            Method mCreate = ProbeFinal.class.getDeclaredMethod("create");
            Constructor<?> cFinal = ProbeFinal.class.getDeclaredConstructor();

            List<Object> rmnList = List.of(
                    readRmn(unsafe, trusted.unreflect(mVirt1), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mVirt2), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mVirt3), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mOnly), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mPriv), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mStat), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflect(mCreate), dmhMemberOff, mnMethodOff),
                    readRmn(unsafe, trusted.unreflectConstructor(cFinal), dmhMemberOff, mnMethodOff)
            );
            Class<?> rmnClass = rmnList.get(0).getClass();
            int rmnSize = unsafe.getInt(unsafe.getLong(rmnClass, classKlassOff) + layoutHelperOff);

            long vmtargetOff = -1;
            for (long candOff = 16; candOff + 8 <= rmnSize; candOff += 8) {
                long minP = Long.MAX_VALUE;
                long maxP = Long.MIN_VALUE;
                Set<Long> ptrs = new HashSet<>();
                boolean valid = true;
                for (Object rmn : rmnList) {
                    long p = unsafe.getLong(rmn, candOff);
                    if (!isValidNativePointer(p) || !ptrs.add(p)) {
                        valid = false;
                        break;
                    }
                    if (p < minP) minP = p;
                    if (p > maxP) maxP = p;
                }
                if (valid && (maxP - minP) <= (16L << 20)) {
                    vmtargetOff = candOff;
                    break;
                }
            }
            if (vmtargetOff == -1) {
                throw new IllegalStateException("Unable to locate ResolvedMethodName::vmtarget");
            }

            Set<Long> finalMethodPtrs = new HashSet<>();
            for (Object rmn : rmnList) {
                finalMethodPtrs.add(unsafe.getLong(rmn, vmtargetOff));
            }
            long pVirt1 = unsafe.getLong(rmnList.get(0), vmtargetOff);
            long pVirt2 = unsafe.getLong(rmnList.get(1), vmtargetOff);
            long pVirt3 = unsafe.getLong(rmnList.get(2), vmtargetOff);
            long pOnly = unsafe.getLong(rmnList.get(3), vmtargetOff);
            long pPriv = unsafe.getLong(rmnList.get(4), vmtargetOff);
            long pStat = unsafe.getLong(rmnList.get(5), vmtargetOff);

            Object baseVirt1Rmn = readRmn(unsafe, trusted.unreflect(ProbeBase.class.getDeclaredMethod("virt1")),
                    dmhMemberOff, mnMethodOff);
            long sampleBaseMethodPtr = unsafe.getLong(baseVirt1Rmn, vmtargetOff);

            // 5. Safely scan InstanceKlass::_methods (only dereference pointers clustered within 64MB of Method*).
            long ikMethodsOff = -1;
            for (long mArrOff = 200; mArrOff <= 560; mArrOff += 8) {
                long arrFinal = unsafe.getLong(kFinal + mArrOff);
                long arrBase = unsafe.getLong(kBase + mArrOff);
                if (!isValidNativePointer(arrFinal) || !isValidNativePointer(arrBase) || arrFinal == arrBase) {
                    continue;
                }
                if (Math.abs(arrFinal - pVirt1) > MAX_METASPACE_DELTA
                        || Math.abs(arrBase - sampleBaseMethodPtr) > MAX_METASPACE_DELTA) {
                    continue;
                }
                int len = unsafe.getInt(arrFinal);
                if (len != finalMethodPtrs.size()) {
                    continue;
                }
                Set<Long> elems = new HashSet<>();
                for (int i = 0; i < len; i++) {
                    elems.add(unsafe.getLong(arrFinal + 8L + i * 8L));
                }
                if (!elems.equals(finalMethodPtrs)) {
                    continue;
                }
                int baseLen = unsafe.getInt(arrBase);
                boolean foundBase = false;
                if (baseLen > 0 && baseLen <= 32) {
                    for (int i = 0; i < baseLen; i++) {
                        if (unsafe.getLong(arrBase + 8L + i * 8L) == sampleBaseMethodPtr) {
                            foundBase = true;
                            break;
                        }
                    }
                }
                if (foundBase) {
                    ikMethodsOff = mArrOff;
                    break;
                }
            }
            if (ikMethodsOff == -1) {
                throw new IllegalStateException("Unable to locate InstanceKlass::_methods");
            }

            // 6. Scan Method::_access_flags and Method::_vtable_index.
            long methodAccOff = -1;
            long methodVtOff = -1;
            for (long off = 8; off <= 84; off += 4) {
                int a1 = unsafe.getInt(pVirt1 + off);
                int a2 = unsafe.getInt(pVirt2 + off);
                int a3 = unsafe.getInt(pVirt3 + off);
                int aOnly = unsafe.getInt(pOnly + off);
                int aPriv = unsafe.getInt(pPriv + off);
                int aStat = unsafe.getInt(pStat + off);

                if ((a1 & 0xFFFF) == JVM_ACC_PUBLIC
                        && (a2 & 0xFFFF) == (JVM_ACC_PUBLIC | JVM_ACC_FINAL)
                        && (a3 & 0xFFFF) == (JVM_ACC_PROTECTED | JVM_ACC_SYNCHRONIZED)
                        && (aOnly & 0xFFFF) == JVM_ACC_PUBLIC
                        && (aPriv & 0xFFFF) == JVM_ACC_PRIVATE
                        && (aStat & 0xFFFF) == (JVM_ACC_PUBLIC | JVM_ACC_STATIC)) {
                    methodAccOff = off;
                }
                if (a1 >= 5 && a1 < 64 && a2 >= 5 && a2 < 64 && a3 >= 5 && a3 < 64
                        && a1 != a2 && a2 != a3 && a1 != a3
                        && aOnly == VTABLE_NONVIRTUAL && aPriv == VTABLE_NONVIRTUAL && aStat == VTABLE_NONVIRTUAL) {
                    methodVtOff = off;
                }
            }
            if (methodAccOff == -1 || methodVtOff == -1) {
                throw new IllegalStateException("Unable to locate Method offsets: acc=" + methodAccOff + ", vt=" + methodVtOff);
            }

            PermittedSubclassesInfo permittedInfo = resolveAndVerifyPermittedSubclassesOffset(
                    unsafe, classKlassOff, ikMethodsOff, 0L, -1L);

            return new Layout(
                    ResolutionMode.PURE_JAVA_SCAN,
                    unsafe,
                    compressedKlass,
                    compressedKlass ? nkBase : 0L,
                    compressedKlass ? nkShift : 0,
                    classKlassOff,
                    oopKlassOff,
                    accessFlagsOff,
                    modifierFlagsOff,
                    layoutHelperOff,
                    ikMethodsOff,
                    -1L,
                    permittedInfo.offset(),
                    permittedInfo.emptyPtr(),
                    0L,
                    8L,
                    methodAccOff,
                    methodVtOff,
                    -1L,
                    -1L,
                    -1L,
                    -1L,
                    -1L,
                    -1L,
                    -1L,
                    dmhClass,
                    mnClass,
                    rmnClass,
                    dmhMemberOff,
                    mnMethodOff,
                    vmtargetOff,
                    null
            );
        }

        private static Object readRmn(Unsafe unsafe, MethodHandle mh, long dmhMemberOff, long mnMethodOff) {
            Object memberName = unsafe.getObject(mh, dmhMemberOff);
            if (memberName == null) {
                throw new IllegalStateException("DirectMethodHandle.member is null");
            }
            Object rmn = unsafe.getObject(memberName, mnMethodOff);
            if (rmn == null) {
                throw new IllegalStateException("MemberName.method is null");
            }
            return rmn;
        }
    }

    private record MethodMeta(long methodPtr, String signature, int vtableIndex, boolean isConstructorOrClinit) {
    }

    private record PreparedClassRecord(
            boolean classUnfinalized,
            boolean klassStillFinal,
            boolean klassStillSealed,
            Set<String> nonVirtualSignatures,
            Set<String> clearedFinalSignatures
    ) {
    }

    private record FlushSpec(
            boolean syncModifiers,
            boolean clearClassFinal,
            Set<String> clearMethodFinals,
            Set<String> setMethodFinals
    ) {
        static final FlushSpec IDENTITY = new FlushSpec(false, false, Set.of(), Set.of());
    }

    /**
     * Isolated JVMTI deopt bridge so -Xverify:all without JNA on classpath never fails classloading of
     * {@link HotSpotInstanceKlassSupport}.
     */
    private static final class JvmtiDeoptBridge {
        private static final SelfTransformer DEOPT_FLUSH_PROBE = new DeoptFlushProbe();

        static boolean flush(Map<Class<?>, FlushSpec> targetSpecs) {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null || !jvmti.hasExactClassReferences() || !jvmti.isRetransformClassesSupported()) {
                return false;
            }
            // Always register our keyed probe (idempotent in JVMTIPointerUtil) even if other transformers
            // already installed the ClassFileLoadHook, so HotSpot receives non-null scratch bytes and
            // executes VM_RedefineClasses::flush_evol_dependents_on at a Safepoint.
            jvmti.addTransformer(DeoptFlushProbe.class, DEOPT_FLUSH_PROBE);
            if (!jvmti.isTransformerHookInstalled()) {
                return false;
            }
            List<Class<?>> ordinary = new ArrayList<>();
            List<Class<?>> hidden = new ArrayList<>();
            Map<String, FlushSpec> activeByInternalName = new HashMap<>();
            for (Map.Entry<Class<?>, FlushSpec> entry : targetSpecs.entrySet()) {
                Class<?> target = entry.getKey();
                if (target == null || target.isPrimitive() || target.isArray() || isProtectedJdkClass(target)) {
                    continue;
                }
                FlushSpec spec = entry.getValue() != null ? entry.getValue() : FlushSpec.IDENTITY;
                String baseInternal = stripHiddenSuffix(target.getName().replace('.', '/'));
                if (target.isHidden()) {
                    hidden.add(target);
                    activeByInternalName.put(baseInternal, spec);
                } else {
                    try {
                        if (jvmti.isModifiableClass(target)) {
                            ordinary.add(target);
                            activeByInternalName.put(baseInternal, spec);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (ordinary.isEmpty() && hidden.isEmpty()) {
                return false;
            }
            ACTIVE_DEOPT_FLUSH.set(activeByInternalName);
            boolean flushedAny = false;
            try {
                for (Class<?> o : ordinary) {
                    HiddenRetransformCoordinator.Result res = HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, o);
                    if (res.successful()) {
                        flushedAny = true;
                    } else {
                        LogUtil.errorf("HotSpotInstanceKlassSupport deopt flush failed for %s: status=%s, err=%s",
                                o.getName(), res.status(), res.failure());
                    }
                }
                for (Class<?> h : hidden) {
                    HiddenRetransformCoordinator.Result res = HiddenRetransformCoordinator.INSTANCE.retransform(jvmti, h);
                    if (res.successful()) {
                        flushedAny = true;
                    } else {
                        LogUtil.errorf("HotSpotInstanceKlassSupport hidden deopt flush failed for %s: status=%s, err=%s",
                                h.getName(), res.status(), res.failure());
                    }
                }
            } finally {
                ACTIVE_DEOPT_FLUSH.remove();
            }
            return flushedAny;
        }
    }

    private static String stripHiddenSuffix(String internalName) {
        if (internalName == null) {
            return null;
        }
        int slash0x = internalName.indexOf("/0x");
        if (slash0x > 0) {
            return internalName.substring(0, slash0x);
        }
        int plus0x = internalName.indexOf("+0x");
        if (plus0x > 0) {
            return internalName.substring(0, plus0x);
        }
        return internalName;
    }

    private static final class DeoptFlushProbe implements SelfTransformer {
        @Override
        public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
            Map<String, FlushSpec> active = ACTIVE_DEOPT_FLUSH.get();
            if (active == null || active.isEmpty() || classfileBuffer == null || classfileBuffer.length == 0) {
                return null;
            }
            String key = className != null ? stripHiddenSuffix(className.replace('.', '/')) : null;
            FlushSpec spec = key != null ? active.get(key) : null;
            if (spec == null) {
                try {
                    String parsed = stripHiddenSuffix(new ClassReader(classfileBuffer).getClassName());
                    spec = parsed != null ? active.get(parsed) : null;
                } catch (Throwable ignored) {
                    return null;
                }
            }
            if (spec == null) {
                return null;
            }
            if (!spec.syncModifiers()) {
                return classfileBuffer.clone();
            }
            try {
                ClassNode node = new ClassNode();
                new ClassReader(classfileBuffer).accept(node, 0);
                if (spec.clearClassFinal()) {
                    node.access &= ~Opcodes.ACC_FINAL;
                }
                if (node.methods != null
                        && (!spec.clearMethodFinals().isEmpty() || !spec.setMethodFinals().isEmpty())) {
                    for (MethodNode m : node.methods) {
                        if (m == null || m.name == null || m.desc == null) {
                            continue;
                        }
                        String sig = m.name + m.desc;
                        if (spec.clearMethodFinals().contains(sig)) {
                            m.access &= ~Opcodes.ACC_FINAL;
                        } else if (spec.setMethodFinals().contains(sig)) {
                            m.access |= Opcodes.ACC_FINAL;
                        }
                    }
                }
                ClassWriter writer = new ClassWriter(0);
                node.accept(writer);
                return writer.toByteArray();
            } catch (Throwable ignored) {
                return classfileBuffer.clone();
            }
        }
    }

    private static final class DisposableSealedLoader extends ClassLoader {
        DisposableSealedLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    private record Layout(
            ResolutionMode mode,
            Unsafe unsafe,
            boolean compressedClassPointers,
            long narrowKlassBase,
            int narrowKlassShift,
            long classKlassOffset,
            long oopKlassOffset,
            long klassAccessFlagsOffset,
            long klassModifierFlagsOffset,
            long klassLayoutHelperOffset,
            long ikMethodsOffset,
            long ikInitStateOffset,
            long ikPermittedSubclassesOffset,
            long emptyPermittedSubclassesPtr,
            long arrayLengthOffset,
            long arrayDataOffset,
            long methodAccessFlagsOffset,
            long methodVtableIndexOffset,
            long methodConstMethodOffset,
            long constMethodConstantsOffset,
            long constMethodNameIndexOffset,
            long constMethodSigIndexOffset,
            long constantPoolSize,
            long symbolLengthOffset,
            long symbolBodyOffset,
            Class<?> dmhClass,
            Class<?> mnClass,
            Class<?> rmnClass,
            long dmhMemberOffset,
            long mnMethodOffset,
            long rmnVmTargetOffset,
            String reason
    ) {
        boolean available() {
            return mode != ResolutionMode.UNAVAILABLE && unsafe != null && reason == null;
        }

        boolean hasSymbolOffsets() {
            return methodConstMethodOffset >= 0
                    && constMethodConstantsOffset >= 0
                    && constMethodNameIndexOffset >= 0
                    && constMethodSigIndexOffset >= 0
                    && constantPoolSize > 0
                    && symbolLengthOffset >= 0
                    && symbolBodyOffset >= 0;
        }

        static Layout unavailable(String reason) {
            return new Layout(
                    ResolutionMode.UNAVAILABLE, null, false, 0L, 0,
                    -1, -1, -1, -1, -1, -1, -1, -1, 0L, -1, -1, -1, -1,
                    -1, -1, -1, -1, -1, -1, -1,
                    null, null, null,
                    -1, -1, -1,
                    reason
            );
        }
    }

    private static final class ProbeBundle {
        final ProbeBase probeBase;
        final ProbeFinal probeFinal;
        final ProbeSize0 probeSize0;
        final ProbeSize2 probeSize2;
        final ProbeSize6 probeSize6;
        final Class<?>[] classes;
        final Object[] instances;

        private ProbeBundle() {
            this.probeBase = new ProbeBase();
            this.probeFinal = ProbeFinal.create();
            this.probeSize0 = new ProbeSize0();
            this.probeSize2 = new ProbeSize2();
            this.probeSize6 = new ProbeSize6();
            ProbeSealedBase.class.isSealed();
            ProbeSealedSingle.class.isSealed();
            Object obj = new Object();
            String str = "spore-hotspot-probe";
            this.classes = new Class<?>[]{
                    ProbeBase.class, ProbeFinal.class, ProbeSize0.class, ProbeSize2.class, Object.class, String.class
            };
            this.instances = new Object[]{
                    probeBase, probeFinal, probeSize0, probeSize2, obj, str
            };
        }

        static ProbeBundle create() {
            return new ProbeBundle();
        }
    }

    // --- Built-in probe hierarchy (never modified; used solely for layout discovery & self-verification) ---

    public interface ProbeInterface {
        int ifaceMethod();
    }

    public static abstract class ProbeAbstract implements ProbeInterface {
        public abstract int absMethod();
    }

    public static class ProbeBase extends ProbeAbstract {
        @Override
        public int ifaceMethod() {
            return 1;
        }

        @Override
        public int absMethod() {
            return 2;
        }

        public int virt1() {
            return 10;
        }

        public int virt2() {
            return 20;
        }

        protected int virt3() {
            return 30;
        }
    }

    public static final class ProbeFinal extends ProbeBase {
        private ProbeFinal() {
        }

        static ProbeFinal create() {
            return new ProbeFinal();
        }

        @Override
        public int virt1() {
            return 11;
        }

        @Override
        public final int virt2() {
            return 22;
        }

        @Override
        protected synchronized int virt3() {
            return 33;
        }

        public int finalClassOnly() {
            return 44;
        }

        private int privateHelper() {
            return 55;
        }

        public static int staticHelper() {
            return 66;
        }
    }

    public static class ProbeSize0 {
    }

    public static class ProbeSize2 {
        long a;
        long b;
    }

    public static class ProbeSize6 {
        long a;
        long b;
        long c;
        long d;
        long e;
        long f;
    }

    public static class ProbeFirstInt {
        int x;
    }

    public static sealed class ProbeSealedBase permits ProbeSealedSubA, ProbeSealedSubB {
    }

    public static final class ProbeSealedSubA extends ProbeSealedBase {
    }

    public static final class ProbeSealedSubB extends ProbeSealedBase {
    }

    public static sealed class ProbeSealedSingle permits ProbeSealedSingleSub {
    }

    public static final class ProbeSealedSingleSub extends ProbeSealedSingle {
    }
}
