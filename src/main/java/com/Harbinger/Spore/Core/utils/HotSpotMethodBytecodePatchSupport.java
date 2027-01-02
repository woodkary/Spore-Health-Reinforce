package com.Harbinger.Spore.Core.utils;

import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import sun.misc.Unsafe;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 64-bit HotSpot (JDK 17) {@code Method} entry-pointer and {@code ConstMethod} prefix bytecode
 * patching support for non-player {@link LivingEntity} death-state methods (Scheme A, Option 1).
 *
 * <p>Patches are intentionally non-destructive to {@code ConstMethod} layout metadata:
 * <ul>
 *   <li>Keeps {@code ConstMethod::_code_size} and {@code ConstMethod::_flags} unchanged so concurrent
 *       interpreter frames at {@code bci >= patch.length} and trailing line/exception/annotation tables
 *       remain structurally intact.</li>
 *   <li>Marks the target {@code Method} non-compilable ({@code NOT_C1 | NOT_C2 | NOT_C2_OSR}) and
 *       non-inlinable ({@code Method::_flags |= _dont_inline}) before writing the 1-2 byte constant
 *       return prefix atomically via a single 4-byte aligned CAS at {@code codeBase}.</li>
 *   <li>Resets {@code Method::_from_interpreted_entry}, {@code Method::_from_compiled_entry}, and
 *       {@code Method::_code} to force interpreted execution of the patched bytecode.</li>
 * </ul>
 *
 * <p>Primary layout resolution uses JNA {@code gHotSpotVMStructs}/{@code gHotSpotVMTypes} combined
 * with cold/hot probe verification for {@code Method::_adapter} and {@code AdapterHandlerEntry::_c2i_entry};
 * when JNA is absent, disabled via {@code -Dspore.instanceklass.disableJna=true}, or fails
 * self-verification, it transparently falls back to a pure-Java dynamic memory scanner.
 */
public final class HotSpotMethodBytecodePatchSupport {
    public static final HotSpotMethodBytecodePatchSupport INSTANCE = new HotSpotMethodBytecodePatchSupport();

    public static final String PROP_DISABLED = "spore.methodpatch.disabled";
    public static final String PROP_DISABLE_JNA = HotSpotInstanceKlassSupport.PROP_DISABLE_JNA;

    private static final int JVM_ACC_NATIVE = 0x0100;
    private static final int JVM_ACC_ABSTRACT = 0x0400;
    private static final int JVM_ACC_QUEUED = 0x01000000;
    private static final int JVM_ACC_NOT_C2_COMPILABLE = 0x02000000;
    private static final int JVM_ACC_NOT_C1_COMPILABLE = 0x04000000;
    private static final int JVM_ACC_NOT_C2_OSR_COMPILABLE = 0x08000000;
    private static final int JVM_ACC_NOT_COMPILABLE_MASK =
            JVM_ACC_NOT_C2_COMPILABLE | JVM_ACC_NOT_C1_COMPILABLE | JVM_ACC_NOT_C2_OSR_COMPILABLE;
    private static final long[] POST_PATCH_ENFORCE_DELAYS_MS = {15L, 60L, 200L, 600L};
    private static final long CONTINUOUS_PATROL_INTERVAL_MS = 2000L;

    // OpenJDK 17 Method::_flags bits (u2)
    private static final int METHOD_FLAG_CALLER_SENSITIVE = 0x0001;
    private static final int METHOD_FLAG_DONT_INLINE = 0x0004;

    private static final long MAX_METASPACE_DELTA = 64L << 20;
    private static final long MAX_NMETHOD_ENTRY_DELTA = 64L << 10;

    private static final String ALL_RETURN_WRAPPER_SUFFIX = "SporeAllReturnWrapper";

    public enum ResolutionMode {
        VMSTRUCTS_JNA,
        PURE_JAVA_SCAN,
        UNAVAILABLE
    }

    /**
     * Constant-return bytecode templates requiring zero constant-pool entries (1-2 bytes).
     *
     * <p>Reference/array return types are intentionally excluded: invoking {@code EntityHeealuthManager}
     * requires new constant-pool entries that cannot be added in-place to a live {@code ConstMethod},
     * while a zero-CP {@code aconst_null; areturn} prefix would trigger {@link NullPointerException}
     * on boxed {@code Float}/{@code Double}, {@code Supplier}, or array callers. Non-primitive health
     * methods are handled by call-site wrapping, JVMTI/hidden-define transformation, and dynamic
     * wrapper subclasses instead.
     */
    public enum DeathBytecodeTemplate {
        FLOAT_ZERO(new byte[]{0x0B, (byte) 0xAE}, 1),      // fconst_0; freturn
        DOUBLE_ZERO(new byte[]{0x0E, (byte) 0xAF}, 2),     // dconst_0; dreturn
        INT_ZERO(new byte[]{0x03, (byte) 0xAC}, 1),        // iconst_0; ireturn
        LONG_ZERO(new byte[]{0x09, (byte) 0xAD}, 2),       // lconst_0; lreturn
        BOOLEAN_TRUE(new byte[]{0x04, (byte) 0xAC}, 1),    // iconst_1; ireturn
        BOOLEAN_FALSE(new byte[]{0x03, (byte) 0xAC}, 1),   // iconst_0; ireturn
        VOID_RETURN(new byte[]{(byte) 0xB1}, 0);           // return

        final byte[] bytes;
        final int minStack;

        DeathBytecodeTemplate(byte[] bytes, int minStack) {
            this.bytes = bytes;
            this.minStack = minStack;
        }

        public int byteLength() {
            return bytes.length;
        }

        public int minStack() {
            return minStack;
        }
    }

    /**
     * Snapshot of original {@code Method} and {@code ConstMethod} prefix state prior to patching.
     */
    public static final class MethodPatchSnapshot {
        private final WeakReference<Class<?>> ownerRef;
        private final String ownerName;
        private final String signature;
        private final long methodPtr;
        private final long constMethodPtr;
        private final DeathBytecodeTemplate template;
        private final byte[] originalPrefix;
        private final int originalMaxStack;
        private final int originalAccessFlags;
        private final int originalMethodFlags;

        MethodPatchSnapshot(Class<?> owner,
                            String signature,
                            long methodPtr,
                            long constMethodPtr,
                            DeathBytecodeTemplate template,
                            byte[] originalPrefix,
                            int originalMaxStack,
                            int originalAccessFlags,
                            int originalMethodFlags) {
            this.ownerRef = new WeakReference<>(owner);
            this.ownerName = owner != null ? owner.getName() : "<unknown>";
            this.signature = signature;
            this.methodPtr = methodPtr;
            this.constMethodPtr = constMethodPtr;
            this.template = template;
            this.originalPrefix = originalPrefix;
            this.originalMaxStack = originalMaxStack;
            this.originalAccessFlags = originalAccessFlags;
            this.originalMethodFlags = originalMethodFlags;
        }

        public Class<?> owner() {
            return ownerRef.get();
        }

        public String ownerName() {
            return ownerName;
        }

        public String signature() {
            return signature;
        }

        public long methodPtr() {
            return methodPtr;
        }

        public long constMethodPtr() {
            return constMethodPtr;
        }

        public DeathBytecodeTemplate template() {
            return template;
        }

        public byte[] originalPrefix() {
            return originalPrefix.clone();
        }
    }

    private final ReentrantLock patchLock = new ReentrantLock();
    private final Map<Long, MethodPatchSnapshot> patchedByMethodPtr = new ConcurrentHashMap<>();
    private final Map<Long, Long> methodPtrAliases = new ConcurrentHashMap<>();
    private volatile MethodPatchLayout cachedLayout;
    private volatile ScheduledExecutorService enforcementExecutor;
    private volatile boolean continuousPatrolScheduled;

    // Anti-DCE sink and non-constant invoker for JIT probe warmup (prevents caller inlining of hotIntArg)
    private static volatile float probeWarmupSink;
    private static volatile java.util.function.IntFunction<Float> probeHotInvoker = MethodProbeTarget::hotIntArg;

    private HotSpotMethodBytecodePatchSupport() {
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

    /**
     * Package-private bridge exposing verified {@code Method} entry-pointer and flag offsets for
     * sibling HotSpot helpers (such as {@link HotSpotMethodRedirectSupport}).
     */
    record MethodEntryOffsets(
            ResolutionMode mode,
            Unsafe unsafe,
            long methodConstMethodOffset,
            long methodAdapterOffset,
            long adapterC2iEntryOffset,
            long methodAccessFlagsOffset,
            long methodFlagsOffset,
            long methodI2iEntryOffset,
            long methodFromCompiledEntryOffset,
            long methodCodeOffset,
            long methodFromInterpretedEntryOffset,
            long ikOsrNmethodsHeadOffset
    ) {
    }

    MethodEntryOffsets getVerifiedEntryOffsets() {
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available()) {
            return null;
        }
        return new MethodEntryOffsets(
                layout.mode(),
                layout.unsafe(),
                layout.methodConstMethodOffset(),
                layout.methodAdapterOffset(),
                layout.adapterC2iEntryOffset(),
                layout.methodAccessFlagsOffset(),
                layout.methodFlagsOffset(),
                layout.methodI2iEntryOffset(),
                layout.methodFromCompiledEntryOffset(),
                layout.methodCodeOffset(),
                layout.methodFromInterpretedEntryOffset(),
                layout.ikOsrNmethodsHeadOffset()
        );
    }

    /**
     * Checks whether {@code owner} is eligible for in-place non-player {@code Method}/{@code ConstMethod}
     * patching. Strictly forbids JDK classes, vanilla Minecraft/Forge classes (unless {@code owner} is
     * a foreign hidden {@link LivingEntity} subclass), Spore's own classes, and all {@link Player} types.
     */
    public boolean isClassPatchAllowed(Class<?> owner, boolean allowOwnDeathWrapper) {
        if (owner == null || owner == Object.class) {
            return false;
        }
        if (owner.isPrimitive() || owner.isArray() || owner.isInterface()) {
            return false;
        }
        if (owner == Player.class || SporeJudge.isRealPlayer(owner)) {
            return false;
        }
        if (HotSpotInstanceKlassSupport.isProtectedJdkClass(owner)) {
            return false;
        }
        String name = owner.getName();
        String internal = name.replace('.', '/');
        if (SporeClassFilter.isOwnInternalName(internal)) {
            return false;
        }
        boolean isDeathWrapper = name.contains(LivingEntityHealthLifecycleWrapperUtil.DEATH_WRAPPER_SUFFIX);
        boolean isOwnWrapper = isDeathWrapper
                || name.contains(LivingEntityHealthLifecycleWrapperUtil.WRAPPER_SUFFIX)
                || name.contains(ALL_RETURN_WRAPPER_SUFFIX);
        if (isOwnWrapper) {
            return allowOwnDeathWrapper && isDeathWrapper;
        }
        if (owner.isHidden()) {
            // Allow neutralizing foreign hidden LivingEntity subclasses even if hosted in a vanilla package.
            return LivingEntity.class.isAssignableFrom(owner);
        }
        return !StackTraceUtil.isMinecraftVanillaStrict(name);
    }

    public boolean patchMethod(Class<?> owner, String signature, DeathBytecodeTemplate template) {
        return patchMethod(owner, signature, template, false);
    }

    public boolean patchMethod(Class<?> owner,
                               String signature,
                               DeathBytecodeTemplate template,
                               boolean allowOwnDeathWrapper) {
        if (owner == null || signature == null || template == null) {
            return false;
        }
        return patchClassMethods(owner, Collections.singletonMap(signature, template), allowOwnDeathWrapper) > 0;
    }

    /**
     * Patches the specified declared methods on {@code owner} in-place.
     *
     * @return number of methods successfully patched (including already-patched idempotent hits)
     */
    public int patchClassMethods(Class<?> owner,
                                 Map<String, DeathBytecodeTemplate> targets,
                                 boolean allowOwnDeathWrapper) {
        if (owner == null || targets == null || targets.isEmpty()) {
            return 0;
        }
        if (!isClassPatchAllowed(owner, allowOwnDeathWrapper)) {
            return 0;
        }
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available()) {
            return 0;
        }

        List<HotSpotInstanceKlassSupport.MethodPointerEntry> entries =
                HotSpotInstanceKlassSupport.INSTANCE.inspectDeclaredMethods(owner, true);
        if (entries.isEmpty()) {
            return 0;
        }

        // Check whether any requested method still needs patching before paying for a Safepoint flush.
        Map<String, Long> preFlushMethodPtrs = new HashMap<>();
        Map<String, MethodPatchSnapshot> existingOwnerSnapshots = new HashMap<>();
        boolean needsFreshPatch = false;
        for (HotSpotInstanceKlassSupport.MethodPointerEntry entry : entries) {
            if (entry.constructorOrClinit() || entry.signature() == null) {
                continue;
            }
            preFlushMethodPtrs.put(entry.signature(), entry.methodPtr());
            MethodPatchSnapshot prev = patchedByMethodPtr.get(entry.methodPtr());
            if (prev != null && prev.owner() == owner) {
                existingOwnerSnapshots.put(entry.signature(), prev);
            }
            DeathBytecodeTemplate wanted = targets.get(entry.signature());
            if (wanted != null && (prev == null || prev.owner() != owner || prev.template != wanted)) {
                needsFreshPatch = true;
            }
        }

        // Pre-mark target methods non-compilable / non-inlinable BEFORE the Safepoint flush so no
        // concurrent thread can re-inline them while VM_RedefineClasses is running (these bits sit
        // outside JVM_RECOGNIZED_METHOD_MODIFIERS so RetransformClasses accepts them cleanly).
        if (needsFreshPatch) {
            Unsafe unsafe = layout.unsafe();
            for (HotSpotInstanceKlassSupport.MethodPointerEntry entry : entries) {
                if (entry.constructorOrClinit() || entry.signature() == null
                        || !targets.containsKey(entry.signature())) {
                    continue;
                }
                long mPtr = entry.methodPtr();
                if (HotSpotInstanceKlassSupport.isValidNativePointer(mPtr)) {
                    casSetBits(unsafe, mPtr + layout.methodAccessFlagsOffset(), JVM_ACC_NOT_COMPILABLE_MASK);
                    if (layout.methodFlagsOffset() >= 0) {
                        casSetU2Bit(unsafe, mPtr + layout.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
                    }
                }
            }
            if (HotSpotInstanceKlassSupport.flushJitEvolutionDependencies(owner)) {
                List<HotSpotInstanceKlassSupport.MethodPointerEntry> refreshed =
                        HotSpotInstanceKlassSupport.INSTANCE.inspectDeclaredMethods(owner, true);
                if (!refreshed.isEmpty()) {
                    entries = refreshed;
                }
            }
        }

        int patchedCount = 0;
        List<String> newlyPatched = new ArrayList<>();
        patchLock.lock();
        try {
            // Rebind any already-patched methods on this owner if the Safepoint flush allocated new Method*.
            if (!existingOwnerSnapshots.isEmpty()) {
                for (HotSpotInstanceKlassSupport.MethodPointerEntry entry : entries) {
                    if (entry.constructorOrClinit() || entry.signature() == null) {
                        continue;
                    }
                    MethodPatchSnapshot oldSnap = existingOwnerSnapshots.get(entry.signature());
                    if (oldSnap != null && oldSnap.methodPtr != entry.methodPtr()
                            && !targets.containsKey(entry.signature())) {
                        rebindPatchedMethodAfterFlushLocked(layout, owner, entry.methodPtr(), oldSnap);
                    }
                }
            }

            for (HotSpotInstanceKlassSupport.MethodPointerEntry entry : entries) {
                if (entry.constructorOrClinit() || entry.signature() == null) {
                    continue;
                }
                DeathBytecodeTemplate template = targets.get(entry.signature());
                if (template == null) {
                    continue;
                }
                Long preFlushPtr = preFlushMethodPtrs.get(entry.signature());
                MethodPatchSnapshot prev = patchedByMethodPtr.get(entry.methodPtr());
                if (prev == null && preFlushPtr != null) {
                    prev = existingOwnerSnapshots.get(entry.signature());
                }
                boolean existed = prev != null && prev.owner() == owner;
                if (patchSingleMethodLocked(layout, owner, entry.signature(), entry.methodPtr(), template)) {
                    patchedCount++;
                    if (preFlushPtr != null && preFlushPtr != entry.methodPtr()) {
                        methodPtrAliases.put(preFlushPtr, entry.methodPtr());
                    }
                    if (!existed) {
                        newlyPatched.add(entry.signature() + "->" + template.name());
                    }
                }
            }
            if (patchedCount > 0) {
                clearOwnerOsrNmethods(layout, owner);
            }
        } catch (Throwable t) {
            LogUtil.errorf("HotSpotMethodBytecodePatchSupport.patchClassMethods failed for %s: %s",
                    owner.getName(), t.getMessage());
            LogUtil.printStackTrace(t);
        } finally {
            patchLock.unlock();
        }

        if (patchedCount > 0) {
            ensureContinuousPatrolStarted(layout);
        }
        if (!newlyPatched.isEmpty()) {
            LogUtil.logf("HotSpotMethodBytecodePatchSupport[%s]: patched %s methods=%s",
                    layout.mode(), owner.getName(), newlyPatched);
        }
        return patchedCount;
    }

    private void rebindPatchedMethodAfterFlushLocked(MethodPatchLayout layout,
                                                     Class<?> owner,
                                                     long newMethodPtr,
                                                     MethodPatchSnapshot oldSnap) {
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(newMethodPtr)) {
            return;
        }
        Unsafe unsafe = layout.unsafe();
        long newCmPtr = unsafe.getLongVolatile(null, newMethodPtr + layout.methodConstMethodOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(newCmPtr)) {
            return;
        }
        casSetBits(unsafe, newMethodPtr + layout.methodAccessFlagsOffset(), JVM_ACC_NOT_COMPILABLE_MASK);
        if (layout.methodFlagsOffset() >= 0) {
            casSetU2Bit(unsafe, newMethodPtr + layout.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
        }
        int maxStack = Short.toUnsignedInt(unsafe.getShortVolatile(null, newCmPtr + layout.constMethodMaxStackOffset()));
        if (maxStack < oldSnap.template.minStack) {
            casUpdateU2(unsafe, newCmPtr + layout.constMethodMaxStackOffset(), oldSnap.template.minStack);
        }
        casWriteCodePrefix(unsafe, newCmPtr + layout.constMethodHeaderSize(), oldSnap.template.bytes);
        unsafe.storeFence();
        resetMethodEntriesToInterpreter(layout, newMethodPtr);

        MethodPatchSnapshot rebound = new MethodPatchSnapshot(
                owner,
                oldSnap.signature,
                newMethodPtr,
                newCmPtr,
                oldSnap.template,
                oldSnap.originalPrefix,
                oldSnap.originalMaxStack,
                oldSnap.originalAccessFlags,
                oldSnap.originalMethodFlags
        );
        patchedByMethodPtr.remove(oldSnap.methodPtr, oldSnap);
        patchedByMethodPtr.put(newMethodPtr, rebound);
        methodPtrAliases.put(oldSnap.methodPtr, newMethodPtr);
    }

    private long resolveMethodPtrAlias(long methodPtr) {
        long current = methodPtr;
        for (int hops = 0; hops < 8; hops++) {
            Long mapped = methodPtrAliases.get(current);
            if (mapped == null || mapped == current) {
                return current;
            }
            current = mapped;
        }
        return current;
    }

    public boolean isMethodPatched(long methodPtr) {
        return patchedByMethodPtr.containsKey(resolveMethodPtrAlias(methodPtr));
    }

    public MethodPatchSnapshot getSnapshot(long methodPtr) {
        return patchedByMethodPtr.get(resolveMethodPtrAlias(methodPtr));
    }

    /**
     * Diagnostic/test helper returning the native {@code Method::_code} pointer for {@code method},
     * or {@code -1L} if layout support is unavailable.
     */
    long readMethodCodePointer(Method method) {
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available() || method == null) {
            return -1L;
        }
        long methodPtr = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(method);
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(methodPtr)) {
            return -1L;
        }
        return layout.unsafe().getLongVolatile(null, methodPtr + layout.methodCodeOffset());
    }

    /**
     * Diagnostic/test helper returning the native {@code Method*} for {@code method}, or {@code 0L}.
     */
    long resolveMethodPointer(Method method) {
        return HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(method);
    }

    /**
     * Diagnostic/test helper checking whether {@code method} currently has {@code JVM_ACC_QUEUED} set.
     */
    boolean isMethodQueuedForCompilation(Method method) {
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available() || method == null) {
            return false;
        }
        long methodPtr = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(method);
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(methodPtr)) {
            return false;
        }
        int acc = layout.unsafe().getIntVolatile(null, methodPtr + layout.methodAccessFlagsOffset());
        return (acc & JVM_ACC_QUEUED) != 0;
    }

    /**
     * Package-private restore helper (primarily for verification tests and diagnostics).
     */
    boolean restoreMethod(long methodPtr) {
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available()) {
            return false;
        }
        long effectivePtr = resolveMethodPtrAlias(methodPtr);
        patchLock.lock();
        Class<?> pinnedOwner = null;
        try {
            MethodPatchSnapshot snap = patchedByMethodPtr.get(effectivePtr);
            pinnedOwner = (snap != null) ? snap.owner() : null;
            if (snap == null || pinnedOwner == null) {
                if (snap != null) {
                    patchedByMethodPtr.remove(effectivePtr, snap);
                }
                return false;
            }
            Unsafe unsafe = layout.unsafe();
            long liveCm = unsafe.getLongVolatile(null, effectivePtr + layout.methodConstMethodOffset());
            long cmPtr = HotSpotInstanceKlassSupport.isValidNativePointer(liveCm) ? liveCm : snap.constMethodPtr;
            long codeBase = cmPtr + layout.constMethodHeaderSize();
            if (!casWriteCodePrefix(unsafe, codeBase, snap.originalPrefix)) {
                return false;
            }
            casUpdateU2(unsafe, cmPtr + layout.constMethodMaxStackOffset(), snap.originalMaxStack);
            int addedNoCompBits = JVM_ACC_NOT_COMPILABLE_MASK & ~snap.originalAccessFlags;
            if (addedNoCompBits != 0) {
                casClearBit(unsafe, effectivePtr + layout.methodAccessFlagsOffset(), addedNoCompBits);
            }
            if (layout.methodFlagsOffset() >= 0 && snap.originalMethodFlags >= 0
                    && (snap.originalMethodFlags & METHOD_FLAG_DONT_INLINE) == 0) {
                casClearU2Bit(unsafe, effectivePtr + layout.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
            }
            unsafe.storeFence();
            resetMethodEntriesToInterpreter(layout, effectivePtr);
            patchedByMethodPtr.remove(effectivePtr);
            methodPtrAliases.values().removeIf(v -> v == effectivePtr);
            return true;
        } finally {
            Reference.reachabilityFence(pinnedOwner);
            patchLock.unlock();
        }
    }

    private boolean patchSingleMethodLocked(MethodPatchLayout layout,
                                            Class<?> owner,
                                            String signature,
                                            long methodPtr,
                                            DeathBytecodeTemplate template) {
        MethodPatchSnapshot existing = patchedByMethodPtr.get(methodPtr);
        if (existing != null) {
            if (existing.owner() != owner) {
                // Guard against Metaspace Method* address reuse after a previous hidden class unloaded.
                patchedByMethodPtr.remove(methodPtr, existing);
                existing = null;
            } else if (existing.template == template) {
                // Re-ensure interpreter entry if an external actor somehow reinstalled code.
                resetMethodEntriesToInterpreter(layout, methodPtr);
                return true;
            }
        }

        if (!HotSpotInstanceKlassSupport.isValidNativePointer(methodPtr)) {
            return false;
        }
        Unsafe unsafe = layout.unsafe();

        int origAcc = unsafe.getIntVolatile(null, methodPtr + layout.methodAccessFlagsOffset());
        if ((origAcc & (JVM_ACC_NATIVE | JVM_ACC_ABSTRACT)) != 0) {
            return false;
        }
        long origCode = unsafe.getLongVolatile(null, methodPtr + layout.methodCodeOffset());

        long cmPtr = unsafe.getLongVolatile(null, methodPtr + layout.methodConstMethodOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(cmPtr)) {
            return false;
        }

        int codeSize = Short.toUnsignedInt(unsafe.getShortVolatile(null, cmPtr + layout.constMethodCodeSizeOffset()));
        if (codeSize < template.bytes.length) {
            return false;
        }

        int origMaxStack = Short.toUnsignedInt(unsafe.getShortVolatile(null, cmPtr + layout.constMethodMaxStackOffset()));
        int origMethodFlags = layout.methodFlagsOffset() >= 0
                ? Short.toUnsignedInt(unsafe.getShortVolatile(null, methodPtr + layout.methodFlagsOffset()))
                : -1;

        long codeBase = cmPtr + layout.constMethodHeaderSize();
        byte[] origPrefix = new byte[template.bytes.length];
        for (int i = 0; i < origPrefix.length; i++) {
            origPrefix[i] = unsafe.getByteVolatile(null, codeBase + i);
        }

        // Step 1: Prevent future C1/C2/OSR compilation and inlining BEFORE mutating bytecode.
        casSetBits(
                unsafe,
                methodPtr + layout.methodAccessFlagsOffset(),
                JVM_ACC_NOT_COMPILABLE_MASK
        );
        if (layout.methodFlagsOffset() >= 0) {
            casSetU2Bit(unsafe, methodPtr + layout.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
        }

        // Step 2: Raise ConstMethod::_max_stack if needed (e.g. double requires >= 2 slots).
        if (origMaxStack < template.minStack) {
            casUpdateU2(unsafe, cmPtr + layout.constMethodMaxStackOffset(), template.minStack);
        }

        // Step 3: Atomically overwrite prefix bytes [0..len-1] while keeping _code_size and _flags intact.
        if (!casWriteCodePrefix(unsafe, codeBase, template.bytes)) {
            return false;
        }
        unsafe.storeFence();

        // Step 4: Force interpreted execution by resetting Method entry pointers and clearing Method::_code.
        resetMethodEntriesToInterpreter(layout, methodPtr);
        // Drain any already-queued compile task briefly so its stale nmethod is cleared immediately.
        if (((origAcc | unsafe.getIntVolatile(null, methodPtr + layout.methodAccessFlagsOffset())) & JVM_ACC_QUEUED) != 0) {
            long deadline = System.nanoTime() + 15_000_000L;
            while (System.nanoTime() < deadline) {
                if (unsafe.getLongVolatile(null, methodPtr + layout.methodCodeOffset()) != 0L) {
                    resetMethodEntriesToInterpreter(layout, methodPtr);
                }
                if ((unsafe.getIntVolatile(null, methodPtr + layout.methodAccessFlagsOffset()) & JVM_ACC_QUEUED) == 0) {
                    break;
                }
                Thread.onSpinWait();
                try {
                    Thread.sleep(1L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            resetMethodEntriesToInterpreter(layout, methodPtr);
        } else if (unsafe.getLongVolatile(null, methodPtr + layout.methodCodeOffset()) != 0L) {
            resetMethodEntriesToInterpreter(layout, methodPtr);
        }

        MethodPatchSnapshot snap = existing;
        if (snap == null) {
            snap = new MethodPatchSnapshot(
                    owner,
                    signature,
                    methodPtr,
                    cmPtr,
                    template,
                    origPrefix,
                    origMaxStack,
                    origAcc,
                    origMethodFlags
            );
            patchedByMethodPtr.put(methodPtr, snap);
        }

        // Schedule fast convergence checks immediately after patching AND ensure the continuous
        // low-frequency daemon patrol is running so external ConstMethod/Method tampering is reverted.
        if (origCode != 0L || (origAcc & JVM_ACC_QUEUED) != 0) {
            schedulePostPatchEnforcement(layout, methodPtr, snap);
        }
        return true;
    }

    private ScheduledExecutorService getEnforcementExecutor() {
        ScheduledExecutorService exec = enforcementExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (this) {
            if (enforcementExecutor == null) {
                enforcementExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "Spore-MethodPatch-Enforcer");
                    t.setDaemon(true);
                    return t;
                });
            }
            return enforcementExecutor;
        }
    }

    private void ensureContinuousPatrolStarted(MethodPatchLayout layout) {
        if (continuousPatrolScheduled || layout == null || !layout.available()) {
            return;
        }
        synchronized (this) {
            if (continuousPatrolScheduled) {
                return;
            }
            try {
                getEnforcementExecutor().scheduleWithFixedDelay(
                        () -> enforceAllPatchedMethods(layout),
                        CONTINUOUS_PATROL_INTERVAL_MS,
                        CONTINUOUS_PATROL_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                );
                continuousPatrolScheduled = true;
            } catch (Throwable ignored) {
            }
        }
    }

    private void schedulePostPatchEnforcement(MethodPatchLayout layout, long methodPtr, MethodPatchSnapshot snap) {
        try {
            ScheduledExecutorService exec = getEnforcementExecutor();
            for (long delayMs : POST_PATCH_ENFORCE_DELAYS_MS) {
                exec.schedule(() -> enforcePatchedMethod(layout, methodPtr, snap),
                        delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Package-private deterministic trigger for tests and diagnostics to run one full anti-tamper patrol pass.
     */
    int enforceAllPatchedMethodsNow() {
        MethodPatchLayout layout = resolveLayout();
        if (!layout.available()) {
            return 0;
        }
        return enforceAllPatchedMethods(layout);
    }

    private int enforceAllPatchedMethods(MethodPatchLayout layout) {
        if (patchedByMethodPtr.isEmpty()) {
            return 0;
        }
        int repaired = 0;
        for (Map.Entry<Long, MethodPatchSnapshot> entry : patchedByMethodPtr.entrySet()) {
            if (enforcePatchedMethod(layout, entry.getKey(), entry.getValue())) {
                repaired++;
            }
        }
        return repaired;
    }

    private boolean enforcePatchedMethod(MethodPatchLayout layout, long methodPtr, MethodPatchSnapshot snap) {
        Class<?> pinnedOwner = snap.owner();
        if (pinnedOwner == null) {
            patchedByMethodPtr.remove(methodPtr, snap);
            methodPtrAliases.values().removeIf(v -> v == methodPtr);
            return false;
        }
        if (patchedByMethodPtr.get(methodPtr) != snap) {
            return false;
        }
        try {
            Unsafe unsafe = layout.unsafe();
            if (!needsEnforcement(unsafe, layout, methodPtr, snap)) {
                return false;
            }
            patchLock.lock();
            try {
                if (patchedByMethodPtr.get(methodPtr) != snap) {
                    return false;
                }
                if (!needsEnforcement(unsafe, layout, methodPtr, snap)) {
                    return false;
                }
                casSetBits(unsafe, methodPtr + layout.methodAccessFlagsOffset(), JVM_ACC_NOT_COMPILABLE_MASK);
                if (layout.methodFlagsOffset() >= 0) {
                    casSetU2Bit(unsafe, methodPtr + layout.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
                }
                long currentCm = unsafe.getLongVolatile(null, methodPtr + layout.methodConstMethodOffset());
                long targetCm = HotSpotInstanceKlassSupport.isValidNativePointer(currentCm)
                        ? currentCm : snap.constMethodPtr;
                int maxStack = Short.toUnsignedInt(unsafe.getShortVolatile(null, targetCm + layout.constMethodMaxStackOffset()));
                if (maxStack < snap.template.minStack) {
                    casUpdateU2(unsafe, targetCm + layout.constMethodMaxStackOffset(), snap.template.minStack);
                }
                long codeBase = targetCm + layout.constMethodHeaderSize();
                casWriteCodePrefix(unsafe, codeBase, snap.template.bytes);
                if (currentCm != snap.constMethodPtr && HotSpotInstanceKlassSupport.isValidNativePointer(snap.constMethodPtr)) {
                    // Also keep original ConstMethod patched in case a caller switches back to it.
                    casWriteCodePrefix(unsafe, snap.constMethodPtr + layout.constMethodHeaderSize(), snap.template.bytes);
                }
                unsafe.storeFence();
                resetMethodEntriesToInterpreter(layout, methodPtr);
                clearOwnerOsrNmethods(layout, pinnedOwner);
                return true;
            } catch (Throwable ignored) {
                return false;
            } finally {
                patchLock.unlock();
            }
        } finally {
            Reference.reachabilityFence(pinnedOwner);
        }
    }

    private static boolean needsEnforcement(Unsafe unsafe,
                                            MethodPatchLayout layout,
                                            long methodPtr,
                                            MethodPatchSnapshot snap) {
        if (unsafe.getLongVolatile(null, methodPtr + layout.methodCodeOffset()) != 0L) {
            return true;
        }
        long i2i = unsafe.getLongVolatile(null, methodPtr + layout.methodI2iEntryOffset());
        long fromInterp = unsafe.getLongVolatile(null, methodPtr + layout.methodFromInterpretedEntryOffset());
        if (isValidCodeAddress(i2i) && fromInterp != i2i) {
            return true;
        }
        int acc = unsafe.getIntVolatile(null, methodPtr + layout.methodAccessFlagsOffset());
        if ((acc & JVM_ACC_NOT_COMPILABLE_MASK) != JVM_ACC_NOT_COMPILABLE_MASK) {
            return true;
        }
        if (layout.methodFlagsOffset() >= 0) {
            int flags = Short.toUnsignedInt(unsafe.getShortVolatile(null, methodPtr + layout.methodFlagsOffset()));
            if ((flags & METHOD_FLAG_DONT_INLINE) == 0) {
                return true;
            }
        }
        long currentCm = unsafe.getLongVolatile(null, methodPtr + layout.methodConstMethodOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(currentCm)) {
            return true;
        }
        long codeBase = currentCm + layout.constMethodHeaderSize();
        byte[] expected = snap.template.bytes;
        for (int i = 0; i < expected.length; i++) {
            if (unsafe.getByteVolatile(null, codeBase + i) != expected[i]) {
                return true;
            }
        }
        return false;
    }

    private static void clearOwnerOsrNmethods(MethodPatchLayout layout, Class<?> owner) {
        if (layout == null || layout.ikOsrNmethodsHeadOffset() < 0L || owner == null) {
            return;
        }
        try {
            long klassPtr = HotSpotInstanceKlassSupport.INSTANCE.readKlassPointer(owner);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(klassPtr)) {
                return;
            }
            long headAddr = klassPtr + layout.ikOsrNmethodsHeadOffset();
            Unsafe unsafe = layout.unsafe();
            if (unsafe.getLongVolatile(null, headAddr) != 0L) {
                unsafe.putLongVolatile(null, headAddr, 0L);
            }
        } catch (Throwable ignored) {
        }
    }

    static boolean isValidCodeAddress(long addr) {
        // HotSpot CodeCache entry points (_i2i_entry, _from_interpreted_entry, _from_compiled_entry,
        // AdapterHandlerEntry::_c2i_entry) are arbitrary byte-aligned machine-code addresses inside
        // CodeBlobs (e.g. ...f55), NOT 8-byte aligned struct pointers.
        return addr >= 0x10000L;
    }

    private static void resetMethodEntriesToInterpreter(MethodPatchLayout layout, long methodPtr) {
        Unsafe unsafe = layout.unsafe();
        long i2i = unsafe.getLongVolatile(null, methodPtr + layout.methodI2iEntryOffset());
        if (!isValidCodeAddress(i2i)) {
            return;
        }
        long c2i = 0L;
        if (layout.methodAdapterOffset() >= 0 && layout.adapterC2iEntryOffset() >= 0) {
            long adapter = unsafe.getLongVolatile(null, methodPtr + layout.methodAdapterOffset());
            if (HotSpotInstanceKlassSupport.isValidNativePointer(adapter)) {
                long candidateC2i = unsafe.getLongVolatile(null, adapter + layout.adapterC2iEntryOffset());
                if (isValidCodeAddress(candidateC2i)) {
                    c2i = candidateC2i;
                }
            }
        }
        unsafe.putLongVolatile(null, methodPtr + layout.methodFromInterpretedEntryOffset(), i2i);
        // Never overwrite _from_compiled_entry with _i2i_entry (compiled ABI != interpreter ABI).
        // If adapter is not yet materialized, _from_compiled_entry is still the lazy c2i trampoline.
        if (c2i != 0L) {
            unsafe.putLongVolatile(null, methodPtr + layout.methodFromCompiledEntryOffset(), c2i);
        }
        unsafe.putLongVolatile(null, methodPtr + layout.methodCodeOffset(), 0L);
    }

    private static boolean casWriteCodePrefix(Unsafe unsafe, long codeBase, byte[] prefix) {
        if (prefix == null || prefix.length < 1 || prefix.length > 2) {
            return false;
        }
        if ((codeBase & 3L) != 0L) {
            // Fallback if codeBase were ever not 4-byte aligned (HotSpot ConstMethod is 8-byte aligned).
            for (int i = prefix.length - 1; i >= 0; i--) {
                unsafe.putByteVolatile(null, codeBase + i, prefix[i]);
            }
            return true;
        }
        int keepMask = (prefix.length == 2) ? 0xFFFF0000 : 0xFFFFFF00;
        int newLow = (prefix.length == 2)
                ? ((prefix[0] & 0xFF) | ((prefix[1] & 0xFF) << 8))
                : (prefix[0] & 0xFF);
        for (int attempt = 0; attempt < 32; attempt++) {
            int current = unsafe.getIntVolatile(null, codeBase);
            int next = (current & keepMask) | newLow;
            if (current == next || unsafe.compareAndSwapInt(null, codeBase, current, next)) {
                return true;
            }
        }
        return false;
    }

    private static boolean casUpdateU2(Unsafe unsafe, long u2Address, int newU2Value) {
        long alignedAddr = u2Address & ~3L;
        int shift = (int) ((u2Address & 3L) * 8L);
        int clearMask = ~(0xFFFF << shift);
        int shiftedVal = (newU2Value & 0xFFFF) << shift;
        for (int attempt = 0; attempt < 32; attempt++) {
            int current = unsafe.getIntVolatile(null, alignedAddr);
            int next = (current & clearMask) | shiftedVal;
            if (current == next || unsafe.compareAndSwapInt(null, alignedAddr, current, next)) {
                return true;
            }
        }
        return false;
    }

    private static boolean casSetBits(Unsafe unsafe, long address, int mask) {
        for (int attempt = 0; attempt < 32; attempt++) {
            int current = unsafe.getIntVolatile(null, address);
            if ((current & mask) == mask) {
                return true;
            }
            if (unsafe.compareAndSwapInt(null, address, current, current | mask)) {
                return true;
            }
        }
        return (unsafe.getIntVolatile(null, address) & mask) == mask;
    }

    private static boolean casSetU2Bit(Unsafe unsafe, long u2Address, int u2Bit) {
        long alignedAddr = u2Address & ~3L;
        int shift = (int) ((u2Address & 3L) * 8L);
        int bitMask = (u2Bit & 0xFFFF) << shift;
        return casSetBits(unsafe, alignedAddr, bitMask);
    }

    private static boolean casClearU2Bit(Unsafe unsafe, long u2Address, int u2Bit) {
        long alignedAddr = u2Address & ~3L;
        int shift = (int) ((u2Address & 3L) * 8L);
        int bitMask = (u2Bit & 0xFFFF) << shift;
        return casClearBit(unsafe, alignedAddr, bitMask);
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

    private MethodPatchLayout resolveLayout() {
        MethodPatchLayout existing = cachedLayout;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedLayout != null) {
                return cachedLayout;
            }
            MethodPatchLayout resolved = initializeLayout();
            cachedLayout = resolved;
            return resolved;
        }
    }

    private MethodPatchLayout initializeLayout() {
        if (Boolean.getBoolean(PROP_DISABLED)) {
            return MethodPatchLayout.unavailable("Disabled by system property " + PROP_DISABLED);
        }
        if (Boolean.getBoolean(HotSpotInstanceKlassSupport.PROP_DISABLED)) {
            return MethodPatchLayout.unavailable("Disabled by system property " + HotSpotInstanceKlassSupport.PROP_DISABLED);
        }
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
            return MethodPatchLayout.unavailable("Only little-endian 64-bit HotSpot is supported");
        }
        HotSpotInstanceKlassSupport.CoreMethodOffsets core = HotSpotInstanceKlassSupport.INSTANCE.getCoreMethodOffsets();
        if (core == null) {
            return MethodPatchLayout.unavailable("HotSpotInstanceKlassSupport unavailable: "
                    + HotSpotInstanceKlassSupport.INSTANCE.getUnavailableReason());
        }

        MethodProbeBundle probes;
        try {
            probes = MethodProbeBundle.create();
        } catch (Throwable t) {
            return MethodPatchLayout.unavailable("Failed to initialize method probe bundle: " + t.getMessage());
        }

        String jnaFailure = null;
        if (!Boolean.getBoolean(PROP_DISABLE_JNA)) {
            try {
                MethodPatchLayout jnaLayout = VMStructsResolver.resolve(core, probes);
                String verifyErr = verifyLayout(jnaLayout, probes);
                if (verifyErr == null) {
                    LogUtil.logf("HotSpotMethodBytecodePatchSupport initialized via %s (cmHdr=%d, adpOff=%d, c2iOff=%d, flagsOff=%d)",
                            jnaLayout.mode(), jnaLayout.constMethodHeaderSize(),
                            jnaLayout.methodAdapterOffset(), jnaLayout.adapterC2iEntryOffset(),
                            jnaLayout.methodFlagsOffset());
                    return jnaLayout;
                }
                jnaFailure = "VMStructs verification failed: " + verifyErr;
                LogUtil.logf("HotSpotMethodBytecodePatchSupport JNA path rejected (%s), falling back to pure-Java scanner", jnaFailure);
            } catch (Throwable t) {
                jnaFailure = t.getClass().getSimpleName() + ": " + t.getMessage();
                LogUtil.logf("HotSpotMethodBytecodePatchSupport JNA path unavailable (%s), falling back to pure-Java scanner", jnaFailure);
            }
        } else {
            jnaFailure = "Disabled by " + PROP_DISABLE_JNA;
        }

        try {
            MethodPatchLayout pureLayout = PureJavaMethodLayoutScanner.resolve(core, probes);
            String verifyErr = verifyLayout(pureLayout, probes);
            if (verifyErr == null) {
                LogUtil.logf("HotSpotMethodBytecodePatchSupport initialized via %s (cmHdr=%d, adpOff=%d, c2iOff=%d, flagsOff=%d)",
                        pureLayout.mode(), pureLayout.constMethodHeaderSize(),
                        pureLayout.methodAdapterOffset(), pureLayout.adapterC2iEntryOffset(),
                        pureLayout.methodFlagsOffset());
                return pureLayout;
            }
            String msg = "Pure-Java scanner verification failed: " + verifyErr + " (JNA: " + jnaFailure + ")";
            LogUtil.error("HotSpotMethodBytecodePatchSupport unavailable: " + msg);
            return MethodPatchLayout.unavailable(msg);
        } catch (Throwable t) {
            String msg = "Pure-Java scanner failed: " + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + " (JNA: " + jnaFailure + ")";
            LogUtil.error("HotSpotMethodBytecodePatchSupport unavailable: " + msg);
            return MethodPatchLayout.unavailable(msg);
        }
    }

    private static String verifyLayout(MethodPatchLayout layout, MethodProbeBundle probes) {
        if (layout == null || !layout.available()) {
            return "layout is unavailable";
        }
        Unsafe unsafe = layout.unsafe();

        // 1. Verify ConstMethod header size, _code_size, _max_stack, _max_locals and exact known bytecodes.
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdF0, new byte[]{0x0B, (byte) 0xAE}, 2, 1, 0)) {
            return "ConstMethod mismatch on coldF0";
        }
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdD0, new byte[]{0x0E, (byte) 0xAF}, 2, 2, 0)) {
            return "ConstMethod mismatch on coldD0";
        }
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdZ1, new byte[]{0x04, (byte) 0xAC}, 2, 1, 0)) {
            return "ConstMethod mismatch on coldZ1";
        }
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdV, new byte[]{(byte) 0xB1}, 1, 0, 0)) {
            return "ConstMethod mismatch on coldV";
        }
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdIntArg,
                new byte[]{0x1A, 0x05, 0x60, (byte) 0x86, (byte) 0xAE}, 5, 2, 1)) {
            return "ConstMethod mismatch on coldIntArg";
        }
        if (!verifyProbeConstMethod(unsafe, layout, probes.mpColdMultiArg,
                new byte[]{0x1F, 0x1A, (byte) 0x85, 0x61, (byte) 0xAD}, 5, 4, 6)) {
            return "ConstMethod mismatch on coldMultiArg";
        }
        // Distinguish _max_locals from _size_of_parameters via coldWithLocal (1 param, 3 locals).
        long cmLocal = unsafe.getLong(probes.mpColdWithLocal + layout.methodConstMethodOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(cmLocal)) {
            return "Invalid ConstMethod* on coldWithLocal";
        }
        int localCount = Short.toUnsignedInt(unsafe.getShort(cmLocal + layout.constMethodMaxLocalsOffset()));
        if (localCount < 3) {
            return "Unexpected _max_locals on coldWithLocal: " + localCount;
        }

        // 2. Verify cold Method entry invariants: _code == 0, _from_interpreted == _i2i, _from_compiled == adapter->_c2i.
        long i2iF0 = unsafe.getLong(probes.mpColdF0 + layout.methodI2iEntryOffset());
        long i2iD0 = unsafe.getLong(probes.mpColdD0 + layout.methodI2iEntryOffset());
        long i2iInt = unsafe.getLong(probes.mpColdIntArg + layout.methodI2iEntryOffset());
        long i2iMulti = unsafe.getLong(probes.mpColdMultiArg + layout.methodI2iEntryOffset());
        if (!isValidCodeAddress(i2iF0)
                || i2iF0 != i2iD0 || i2iF0 != i2iInt || i2iF0 != i2iMulti) {
            return "Method::_i2i_entry mismatch across cold probes";
        }

        long[] coldProbes = {probes.mpColdF0, probes.mpColdD0, probes.mpColdZ1, probes.mpColdV,
                probes.mpColdIntArg, probes.mpColdMultiArg};
        for (long mp : coldProbes) {
            if (unsafe.getLong(mp + layout.methodCodeOffset()) != 0L) {
                return "Cold probe unexpectedly has non-zero Method::_code";
            }
            if (unsafe.getLong(mp + layout.methodFromInterpretedEntryOffset()) != i2iF0) {
                return "Cold probe _from_interpreted_entry != _i2i_entry";
            }
            long adp = unsafe.getLong(mp + layout.methodAdapterOffset());
            long fComp = unsafe.getLong(mp + layout.methodFromCompiledEntryOffset());
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(adp)
                    || !isValidCodeAddress(fComp)) {
                return "Invalid adapter or _from_compiled_entry on cold probe";
            }
            long c2i = unsafe.getLong(adp + layout.adapterC2iEntryOffset());
            if (c2i != fComp) {
                return "Cold probe _from_compiled_entry != adapter->_c2i_entry";
            }
        }

        // Verify signature-grouped adapters match and distinct signatures differ.
        long adpEmpty1 = unsafe.getLong(probes.mpColdF0 + layout.methodAdapterOffset());
        long adpEmpty2 = unsafe.getLong(probes.mpColdD0 + layout.methodAdapterOffset());
        long adpIntCold = unsafe.getLong(probes.mpColdIntArg + layout.methodAdapterOffset());
        long adpIntHot = unsafe.getLong(probes.mpHotIntArg + layout.methodAdapterOffset());
        long adpMulti = unsafe.getLong(probes.mpColdMultiArg + layout.methodAdapterOffset());
        if (adpEmpty1 != adpEmpty2 || adpIntCold != adpIntHot
                || adpEmpty1 == adpIntCold || adpIntCold == adpMulti || adpEmpty1 == adpMulti) {
            return "AdapterHandlerEntry grouping verification failed";
        }

        // 3. Verify Method::_flags if present (clean probes must have 0; Class.forName(String) is @CallerSensitive).
        if (layout.methodFlagsOffset() >= 0) {
            for (long mp : coldProbes) {
                int fl = Short.toUnsignedInt(unsafe.getShort(mp + layout.methodFlagsOffset()));
                if ((fl & (METHOD_FLAG_CALLER_SENSITIVE | METHOD_FLAG_DONT_INLINE)) != 0) {
                    return "Unexpected Method::_flags bits on clean probe: 0x" + Integer.toHexString(fl);
                }
            }
            if (HotSpotInstanceKlassSupport.isValidNativePointer(probes.mpCallerSensitive)) {
                int csFl = Short.toUnsignedInt(unsafe.getShort(probes.mpCallerSensitive + layout.methodFlagsOffset()));
                if ((csFl & METHOD_FLAG_CALLER_SENSITIVE) == 0) {
                    return "Class.forName(String) missing _caller_sensitive bit at Method::_flags";
                }
            }
        }

        // 4. Verify compiled hot probe (when JIT compiled; under -Xint JNA mode still passes).
        long hotCode = unsafe.getLong(probes.mpHotIntArg + layout.methodCodeOffset());
        if (hotCode != 0L) {
            long hotFComp = unsafe.getLong(probes.mpHotIntArg + layout.methodFromCompiledEntryOffset());
            long hotFInterp = unsafe.getLong(probes.mpHotIntArg + layout.methodFromInterpretedEntryOffset());
            long coldIntFComp = unsafe.getLong(probes.mpColdIntArg + layout.methodFromCompiledEntryOffset());
            long entryDelta = hotFComp - hotCode;
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(hotCode)
                    || !isValidCodeAddress(hotFComp)
                    || !isValidCodeAddress(hotFInterp)
                    || entryDelta <= 0 || entryDelta >= MAX_NMETHOD_ENTRY_DELTA
                    || hotFComp == coldIntFComp
                    || hotFInterp == i2iF0) {
                return "Compiled hot probe entry invariant mismatch";
            }
        } else if (layout.mode() == ResolutionMode.PURE_JAVA_SCAN) {
            return "Pure-Java scanner requires compiled hot probe";
        }

        return null;
    }

    private static boolean verifyProbeConstMethod(Unsafe unsafe,
                                                  MethodPatchLayout layout,
                                                  long methodPtr,
                                                  byte[] expectedCode,
                                                  int expectedCodeSize,
                                                  int expectedMaxStack,
                                                  int expectedMaxLocals) {
        long cm = unsafe.getLong(methodPtr + layout.methodConstMethodOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(cm)) {
            return false;
        }
        int codeSize = Short.toUnsignedInt(unsafe.getShort(cm + layout.constMethodCodeSizeOffset()));
        int maxStack = Short.toUnsignedInt(unsafe.getShort(cm + layout.constMethodMaxStackOffset()));
        int maxLocals = Short.toUnsignedInt(unsafe.getShort(cm + layout.constMethodMaxLocalsOffset()));
        if (codeSize != expectedCodeSize || maxStack != expectedMaxStack || maxLocals != expectedMaxLocals) {
            return false;
        }
        long codeBase = cm + layout.constMethodHeaderSize();
        for (int i = 0; i < expectedCode.length; i++) {
            if (unsafe.getByte(codeBase + i) != expectedCode[i]) {
                return false;
            }
        }
        return true;
    }

    private static long[] resolveAdapterAndC2iOffsets(Unsafe unsafe,
                                                      MethodProbeBundle probes,
                                                      long methodConstMethodOff,
                                                      long methodAccessFlagsOff,
                                                      long methodFromCompiledOff,
                                                      long adapterTypeSize) {
        long maxScan = Math.min(Math.max(adapterTypeSize, 48L), 96L);
        long coldF0Comp = unsafe.getLong(probes.mpColdF0 + methodFromCompiledOff);
        long coldIntComp = unsafe.getLong(probes.mpColdIntArg + methodFromCompiledOff);
        long coldMultiComp = unsafe.getLong(probes.mpColdMultiArg + methodFromCompiledOff);

        for (long adpOff = 8; adpOff + 8 <= methodAccessFlagsOff; adpOff += 8) {
            if (adpOff == methodConstMethodOff) {
                continue;
            }
            long adpF0 = unsafe.getLong(probes.mpColdF0 + adpOff);
            long adpD0 = unsafe.getLong(probes.mpColdD0 + adpOff);
            long adpIntCold = unsafe.getLong(probes.mpColdIntArg + adpOff);
            long adpIntHot = unsafe.getLong(probes.mpHotIntArg + adpOff);
            long adpMulti = unsafe.getLong(probes.mpColdMultiArg + adpOff);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(adpF0)
                    || !HotSpotInstanceKlassSupport.isValidNativePointer(adpIntCold)
                    || !HotSpotInstanceKlassSupport.isValidNativePointer(adpMulti)) {
                continue;
            }
            if (adpF0 != adpD0 || adpIntCold != adpIntHot
                    || adpF0 == adpIntCold || adpIntCold == adpMulti || adpF0 == adpMulti) {
                continue;
            }
            for (long c2iOff = 0; c2iOff + 8 <= maxScan; c2iOff += 8) {
                if (unsafe.getLong(adpF0 + c2iOff) == coldF0Comp
                        && unsafe.getLong(adpIntCold + c2iOff) == coldIntComp
                        && unsafe.getLong(adpMulti + c2iOff) == coldMultiComp) {
                    return new long[]{adpOff, c2iOff};
                }
            }
        }
        return new long[]{-1L, -1L};
    }

    /**
     * Isolated JNA VMStructs resolver so absence of JNA on classpath never fails classloading of
     * {@link HotSpotMethodBytecodePatchSupport}.
     */
    private static final class VMStructsResolver {
        private static MethodPatchLayout resolve(HotSpotInstanceKlassSupport.CoreMethodOffsets core,
                                                 MethodProbeBundle probes) {
            NativeLibrary jvm = NativeLibrary.getInstance("jvm");
            Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMStructs").getPointer(0);
            long typeOffset = globalLong(jvm, "gHotSpotVMStructEntryTypeNameOffset");
            long nameOffset = globalLong(jvm, "gHotSpotVMStructEntryFieldNameOffset");
            long staticOffset = globalLong(jvm, "gHotSpotVMStructEntryIsStaticOffset");
            long offsetOffset = globalLong(jvm, "gHotSpotVMStructEntryOffsetOffset");
            long stride = globalLong(jvm, "gHotSpotVMStructEntryArrayStride");
            if (table == null || stride < 32 || stride > 128) {
                throw new UnsupportedOperationException("Unexpected gHotSpotVMStructs table layout");
            }

            Map<String, Long> fields = new HashMap<>();
            for (int i = 0; i < 30000; i++) {
                Pointer entry = table.share(i * stride);
                Pointer tp = entry.getPointer(typeOffset);
                Pointer np = entry.getPointer(nameOffset);
                if (tp == null || np == null) {
                    break;
                }
                if (entry.getInt(staticOffset) == 0) {
                    String type = tp.getString(0);
                    if ("Method".equals(type) || "ConstMethod".equals(type) || "InstanceKlass".equals(type)) {
                        fields.put(type + "::" + np.getString(0), entry.getLong(offsetOffset));
                    }
                }
            }

            long cmHeaderSize = readTypeSize(jvm, "ConstMethod");
            long adapterSize = readTypeSizeOrDefault(jvm, "AdapterHandlerEntry", 56L);

            long methodCmOff = requireField(fields, "Method::_constMethod");
            long methodAccOff = requireField(fields, "Method::_access_flags");
            long methodFlagsOff = fields.getOrDefault("Method::_flags", -1L);
            long methodI2iOff = requireField(fields, "Method::_i2i_entry");
            long methodFromCompOff = requireField(fields, "Method::_from_compiled_entry");
            long methodCodeOff = requireField(fields, "Method::_code");
            long methodFromInterpOff = requireField(fields, "Method::_from_interpreted_entry");

            long cmCodeSizeOff = requireField(fields, "ConstMethod::_code_size");
            long cmMaxStackOff = requireField(fields, "ConstMethod::_max_stack");
            long cmMaxLocalsOff = requireField(fields, "ConstMethod::_max_locals");
            long ikOsrNmethodsHeadOff = fields.getOrDefault("InstanceKlass::_osr_nmethods_head", -1L);
            if (ikOsrNmethodsHeadOff < 8L || ikOsrNmethodsHeadOff > 1024L || (ikOsrNmethodsHeadOff & 7L) != 0L) {
                ikOsrNmethodsHeadOff = -1L;
            }

            // Warm up hot probe so we can also verify compiled Method::_code / entry transition.
            probes.ensureHotCompiled(core.unsafe(), methodCodeOff, methodI2iOff, methodFromInterpOff);

            long[] adpAndC2i = resolveAdapterAndC2iOffsets(
                    core.unsafe(),
                    probes,
                    methodCmOff,
                    methodAccOff,
                    methodFromCompOff,
                    adapterSize
            );
            if (adpAndC2i[0] < 0 || adpAndC2i[1] < 0) {
                throw new UnsupportedOperationException("Unable to verify Method::_adapter / AdapterHandlerEntry::_c2i_entry");
            }

            return new MethodPatchLayout(
                    ResolutionMode.VMSTRUCTS_JNA,
                    core.unsafe(),
                    methodCmOff,
                    adpAndC2i[0],
                    adpAndC2i[1],
                    methodAccOff,
                    methodFlagsOff,
                    methodI2iOff,
                    methodFromCompOff,
                    methodCodeOff,
                    methodFromInterpOff,
                    cmHeaderSize,
                    cmCodeSizeOff,
                    cmMaxStackOff,
                    cmMaxLocalsOff,
                    ikOsrNmethodsHeadOff,
                    null
            );
        }

        private static long globalLong(NativeLibrary jvm, String name) {
            return jvm.getGlobalVariableAddress(name).getLong(0);
        }

        private static long requireField(Map<String, Long> fields, String key) {
            Long v = fields.get(key);
            if (v == null || v < 0 || v > 512) {
                throw new UnsupportedOperationException("Missing VMStructs field: " + key);
            }
            return v;
        }

        private static long readTypeSize(NativeLibrary jvm, String wanted) {
            long sz = readTypeSizeOrDefault(jvm, wanted, -1L);
            if (sz <= 0) {
                throw new UnsupportedOperationException("Missing VMTypes size for: " + wanted);
            }
            return sz;
        }

        private static long readTypeSizeOrDefault(NativeLibrary jvm, String wanted, long fallback) {
            Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMTypes").getPointer(0);
            long nameOffset = globalLong(jvm, "gHotSpotVMTypeEntryTypeNameOffset");
            long sizeOffset = globalLong(jvm, "gHotSpotVMTypeEntrySizeOffset");
            long stride = globalLong(jvm, "gHotSpotVMTypeEntryArrayStride");
            if (table == null || stride < 24 || stride > 128) {
                return fallback;
            }
            for (int i = 0; i < 30000; i++) {
                Pointer entry = table.share(i * stride);
                Pointer np = entry.getPointer(nameOffset);
                if (np == null) {
                    break;
                }
                if (wanted.equals(np.getString(0))) {
                    long size = entry.getLong(sizeOffset);
                    if (size > 0 && size <= 1024 && (size & 7L) == 0L) {
                        return size;
                    }
                    break;
                }
            }
            return fallback;
        }
    }

    /**
     * Pure-Java dynamic memory scanner (zero JNA dependency).
     * Never dereferences an unverified native pointer: {@code ConstMethod*} candidates are bounded
     * within {@code MAX_METASPACE_DELTA} of their owning {@code Method*}.
     */
    private static final class PureJavaMethodLayoutScanner {
        private static MethodPatchLayout resolve(HotSpotInstanceKlassSupport.CoreMethodOffsets core,
                                                 MethodProbeBundle probes) {
            Unsafe unsafe = core.unsafe();
            long methodAccOff = core.methodAccessFlagsOffset();
            long methodVtOff = core.methodVtableIndexOffset();

            // 1. Locate Method::_constMethod and ConstMethod header size by matching exact probe bytecodes.
            long methodCmOff = -1L;
            long cmHeaderSize = -1L;
            long[] allProbes = {
                    probes.mpColdF0, probes.mpColdD0, probes.mpColdZ1, probes.mpColdV,
                    probes.mpColdIntArg, probes.mpColdMultiArg, probes.mpColdWithLocal
            };
            for (long off = 8; off + 8 <= methodAccOff; off += 8) {
                Set<Long> cmPtrs = new HashSet<>();
                boolean validAll = true;
                for (long mp : allProbes) {
                    long cm = unsafe.getLong(mp + off);
                    if (!HotSpotInstanceKlassSupport.isValidNativePointer(cm)
                            || Math.abs(cm - mp) > MAX_METASPACE_DELTA
                            || !cmPtrs.add(cm)) {
                        validAll = false;
                        break;
                    }
                }
                if (!validAll) {
                    continue;
                }
                long cmF0 = unsafe.getLong(probes.mpColdF0 + off);
                long cmD0 = unsafe.getLong(probes.mpColdD0 + off);
                long cmZ1 = unsafe.getLong(probes.mpColdZ1 + off);
                long cmV = unsafe.getLong(probes.mpColdV + off);
                long cmInt = unsafe.getLong(probes.mpColdIntArg + off);
                long cmMulti = unsafe.getLong(probes.mpColdMultiArg + off);

                for (long hdr = 32; hdr <= 80; hdr += 8) {
                    if (matchesBytes(unsafe, cmF0 + hdr, new byte[]{0x0B, (byte) 0xAE})
                            && matchesBytes(unsafe, cmD0 + hdr, new byte[]{0x0E, (byte) 0xAF})
                            && matchesBytes(unsafe, cmZ1 + hdr, new byte[]{0x04, (byte) 0xAC})
                            && matchesBytes(unsafe, cmV + hdr, new byte[]{(byte) 0xB1})
                            && matchesBytes(unsafe, cmInt + hdr, new byte[]{0x1A, 0x05, 0x60, (byte) 0x86, (byte) 0xAE})
                            && matchesBytes(unsafe, cmMulti + hdr, new byte[]{0x1F, 0x1A, (byte) 0x85, 0x61, (byte) 0xAD})) {
                        methodCmOff = off;
                        cmHeaderSize = hdr;
                        break;
                    }
                }
                if (methodCmOff != -1L) {
                    break;
                }
            }
            if (methodCmOff == -1L || cmHeaderSize == -1L) {
                throw new IllegalStateException("Unable to locate Method::_constMethod / ConstMethod header size");
            }

            // 2. Locate ConstMethod::_code_size, _max_stack, _max_locals (distinguished from _size_of_parameters).
            long cmF0 = unsafe.getLong(probes.mpColdF0 + methodCmOff);
            long cmD0 = unsafe.getLong(probes.mpColdD0 + methodCmOff);
            long cmZ1 = unsafe.getLong(probes.mpColdZ1 + methodCmOff);
            long cmV = unsafe.getLong(probes.mpColdV + methodCmOff);
            long cmInt = unsafe.getLong(probes.mpColdIntArg + methodCmOff);
            long cmMulti = unsafe.getLong(probes.mpColdMultiArg + methodCmOff);
            long cmLocal = unsafe.getLong(probes.mpColdWithLocal + methodCmOff);

            long cmCodeSizeOff = -1L;
            long cmMaxStackOff = -1L;
            long cmMaxLocalsOff = -1L;
            for (long off = 24; off + 2 <= cmHeaderSize; off += 2) {
                int vF0 = Short.toUnsignedInt(unsafe.getShort(cmF0 + off));
                int vD0 = Short.toUnsignedInt(unsafe.getShort(cmD0 + off));
                int vZ1 = Short.toUnsignedInt(unsafe.getShort(cmZ1 + off));
                int vV = Short.toUnsignedInt(unsafe.getShort(cmV + off));
                int vInt = Short.toUnsignedInt(unsafe.getShort(cmInt + off));
                int vMulti = Short.toUnsignedInt(unsafe.getShort(cmMulti + off));
                int vLocal = Short.toUnsignedInt(unsafe.getShort(cmLocal + off));

                if (vF0 == 2 && vD0 == 2 && vZ1 == 2 && vV == 1 && vInt == 5 && vMulti == 5 && vLocal >= 8) {
                    cmCodeSizeOff = off;
                }
                if (vF0 == 1 && vD0 == 2 && vZ1 == 1 && vV == 0 && vInt == 2 && vMulti == 4 && vLocal >= 2) {
                    cmMaxStackOff = off;
                }
                if (vF0 == 0 && vD0 == 0 && vZ1 == 0 && vV == 0 && vInt == 1 && vMulti == 6 && vLocal >= 3) {
                    cmMaxLocalsOff = off;
                }
            }
            if (cmCodeSizeOff == -1L || cmMaxStackOff == -1L || cmMaxLocalsOff == -1L) {
                throw new IllegalStateException("Unable to locate ConstMethod u2 offsets: codeSize="
                        + cmCodeSizeOff + ", maxStack=" + cmMaxStackOff + ", maxLocals=" + cmMaxLocalsOff);
            }

            // 3. Locate Method entry pointers by warming up hotIntArg and comparing against cold probes.
            // OpenJDK 17 Method layout after _vtable_index (44) + _intrinsic_id (48) + _flags (50):
            // 4 consecutive 8-byte slots at [entryScanStart .. entryScanStart + 24] (offsets 56, 64, 72, 80; sizeof(Method) == 88).
            // Never read past entryScanStart + 24 to stay strictly within Method's 88-byte footprint!
            long entryScanStart = ((Math.max(methodAccOff, methodVtOff) + 8L) + 7L) & ~7L;
            long entryScanEnd = entryScanStart + 24L;

            // Snapshot candidate slots that are 0L across all cold probes BEFORE/DURING hot warmup,
            // and the two slots sharing _i2i_entry across all cold probes (_i2i_entry & _from_interpreted_entry).
            List<Long> zeroOnColdSlots = new ArrayList<>();
            List<Long> sameColdSlots = new ArrayList<>();
            for (long off = entryScanStart; off <= entryScanEnd; off += 8) {
                long vF0 = unsafe.getLong(probes.mpColdF0 + off);
                long vD0 = unsafe.getLong(probes.mpColdD0 + off);
                long vInt = unsafe.getLong(probes.mpColdIntArg + off);
                long vMulti = unsafe.getLong(probes.mpColdMultiArg + off);
                if (vF0 == 0L && vD0 == 0L && vInt == 0L && vMulti == 0L) {
                    zeroOnColdSlots.add(off);
                } else if (isValidCodeAddress(vF0) && vD0 == vF0 && vInt == vF0 && vMulti == vF0) {
                    sameColdSlots.add(off);
                }
            }
            long refI2i = (sameColdSlots.size() == 2
                    && unsafe.getLong(probes.mpColdF0 + sameColdSlots.get(0))
                    == unsafe.getLong(probes.mpColdF0 + sameColdSlots.get(1)))
                    ? unsafe.getLong(probes.mpColdF0 + sameColdSlots.get(0))
                    : 0L;

            long methodCodeOff = probes.ensureHotCompiledAnySlot(unsafe, zeroOnColdSlots, sameColdSlots, refI2i);
            if (methodCodeOff == -1L) {
                throw new IllegalStateException("JIT compilation did not install nmethod on probe (e.g. -Xint)");
            }

            // Identify _i2i_entry and _from_interpreted_entry:
            // Both hold the exact same CodeCache pointer on all cold probes; on compiled hotIntArg,
            // _i2i_entry stays equal while _from_interpreted_entry switches to i2c_entry.
            long methodI2iOff = -1L;
            long methodFromInterpOff = -1L;
            if (sameColdSlots.size() == 2 && refI2i != 0L) {
                long s0 = sameColdSlots.get(0);
                long s1 = sameColdSlots.get(1);
                long h0 = unsafe.getLongVolatile(null, probes.mpHotIntArg + s0);
                long h1 = unsafe.getLongVolatile(null, probes.mpHotIntArg + s1);
                if (h0 == refI2i && h1 != refI2i && isValidCodeAddress(h1)) {
                    methodI2iOff = s0;
                    methodFromInterpOff = s1;
                } else if (h1 == refI2i && h0 != refI2i && isValidCodeAddress(h0)) {
                    methodI2iOff = s1;
                    methodFromInterpOff = s0;
                }
            }
            if (methodI2iOff == -1L || methodFromInterpOff == -1L) {
                throw new IllegalStateException("Unable to separate Method::_i2i_entry and Method::_from_interpreted_entry");
            }

            // Identify _from_compiled_entry:
            // Matches between empty-arg probes (coldF0 == coldD0), differs for (I) and (IJDF),
            // and on hotIntArg points just inside the compiled nmethod (0 < fComp - code < 64KB).
            long hotCode = unsafe.getLong(probes.mpHotIntArg + methodCodeOff);
            long methodFromCompOff = -1L;
            for (long off = entryScanStart; off <= entryScanEnd; off += 8) {
                if (off == methodCodeOff || off == methodI2iOff || off == methodFromInterpOff) {
                    continue;
                }
                long cF0 = unsafe.getLong(probes.mpColdF0 + off);
                long cD0 = unsafe.getLong(probes.mpColdD0 + off);
                long cInt = unsafe.getLong(probes.mpColdIntArg + off);
                long cMulti = unsafe.getLong(probes.mpColdMultiArg + off);
                long hInt = unsafe.getLong(probes.mpHotIntArg + off);
                if (!isValidCodeAddress(cF0)
                        || !isValidCodeAddress(cInt)
                        || !isValidCodeAddress(cMulti)
                        || !isValidCodeAddress(hInt)) {
                    continue;
                }
                long delta = hInt - hotCode;
                if (cF0 == cD0 && cF0 != cInt && cInt != cMulti && hInt != cInt
                        && delta > 0 && delta < MAX_NMETHOD_ENTRY_DELTA) {
                    methodFromCompOff = off;
                    break;
                }
            }
            if (methodFromCompOff == -1L) {
                throw new IllegalStateException("Unable to locate Method::_from_compiled_entry");
            }

            // 4. Locate Method::_adapter and AdapterHandlerEntry::_c2i_entry.
            long[] adpAndC2i = resolveAdapterAndC2iOffsets(
                    unsafe,
                    probes,
                    methodCmOff,
                    methodAccOff,
                    methodFromCompOff,
                    64L
            );
            if (adpAndC2i[0] < 0 || adpAndC2i[1] < 0) {
                throw new IllegalStateException("Unable to locate Method::_adapter / AdapterHandlerEntry::_c2i_entry");
            }

            // 5. Optional: locate Method::_flags (u2) between _vtable_index + 4 and _i2i_entry via @CallerSensitive probe.
            long methodFlagsOff = -1L;
            if (HotSpotInstanceKlassSupport.isValidNativePointer(probes.mpCallerSensitive)) {
                int matches = 0;
                long candidate = -1L;
                for (long off = methodVtOff + 4; off + 2 <= methodI2iOff; off += 2) {
                    int fColdF0 = Short.toUnsignedInt(unsafe.getShort(probes.mpColdF0 + off));
                    int fColdInt = Short.toUnsignedInt(unsafe.getShort(probes.mpColdIntArg + off));
                    int fCs = Short.toUnsignedInt(unsafe.getShort(probes.mpCallerSensitive + off));
                    if (fColdF0 == 0 && fColdInt == 0 && (fCs & METHOD_FLAG_CALLER_SENSITIVE) != 0) {
                        candidate = off;
                        matches++;
                    }
                }
                if (matches == 1) {
                    methodFlagsOff = candidate;
                }
            }

            return new MethodPatchLayout(
                    ResolutionMode.PURE_JAVA_SCAN,
                    unsafe,
                    methodCmOff,
                    adpAndC2i[0],
                    adpAndC2i[1],
                    methodAccOff,
                    methodFlagsOff,
                    methodI2iOff,
                    methodFromCompOff,
                    methodCodeOff,
                    methodFromInterpOff,
                    cmHeaderSize,
                    cmCodeSizeOff,
                    cmMaxStackOff,
                    cmMaxLocalsOff,
                    -1L,
                    null
            );
        }

        private static boolean matchesBytes(Unsafe unsafe, long base, byte[] expected) {
            for (int i = 0; i < expected.length; i++) {
                if (unsafe.getByte(base + i) != expected[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private record MethodPatchLayout(
            ResolutionMode mode,
            Unsafe unsafe,
            long methodConstMethodOffset,
            long methodAdapterOffset,
            long adapterC2iEntryOffset,
            long methodAccessFlagsOffset,
            long methodFlagsOffset,
            long methodI2iEntryOffset,
            long methodFromCompiledEntryOffset,
            long methodCodeOffset,
            long methodFromInterpretedEntryOffset,
            long constMethodHeaderSize,
            long constMethodCodeSizeOffset,
            long constMethodMaxStackOffset,
            long constMethodMaxLocalsOffset,
            long ikOsrNmethodsHeadOffset,
            String reason
    ) {
        boolean available() {
            return mode != ResolutionMode.UNAVAILABLE && unsafe != null && reason == null;
        }

        static MethodPatchLayout unavailable(String reason) {
            return new MethodPatchLayout(
                    ResolutionMode.UNAVAILABLE, null,
                    -1, -1, -1, -1, -1, -1, -1, -1, -1,
                    -1, -1, -1, -1, -1,
                    reason
            );
        }
    }

    private static final class MethodProbeBundle {
        final long mpColdF0;
        final long mpColdD0;
        final long mpColdZ1;
        final long mpColdV;
        final long mpColdIntArg;
        final long mpHotIntArg;
        final long mpColdMultiArg;
        final long mpColdWithLocal;
        final long mpCallerSensitive;

        private MethodProbeBundle() throws Exception {
            // Link and initialize MethodProbeTarget via a single hotIntArg call so HotSpot populates
            // Method::_i2i_entry and Method::_adapter on all methods while keeping all cold* methods
            // at zero invocations (Method::_code == 0).
            probeWarmupSink = MethodProbeTarget.hotIntArg(0);

            Map<String, Long> ptrs = new HashMap<>();
            for (HotSpotInstanceKlassSupport.MethodPointerEntry e :
                    HotSpotInstanceKlassSupport.INSTANCE.inspectDeclaredMethods(MethodProbeTarget.class, true)) {
                if (!e.constructorOrClinit() && e.signature() != null) {
                    ptrs.put(e.signature(), e.methodPtr());
                }
            }
            this.mpColdF0 = requirePtr(ptrs, "coldF0()F");
            this.mpColdD0 = requirePtr(ptrs, "coldD0()D");
            this.mpColdZ1 = requirePtr(ptrs, "coldZ1()Z");
            this.mpColdV = requirePtr(ptrs, "coldV()V");
            this.mpColdIntArg = requirePtr(ptrs, "coldIntArg(I)F");
            this.mpHotIntArg = requirePtr(ptrs, "hotIntArg(I)F");
            this.mpColdMultiArg = requirePtr(ptrs, "coldMultiArg(IJDF)J");
            this.mpColdWithLocal = requirePtr(ptrs, "coldWithLocal(I)I");

            long csPtr = 0L;
            try {
                Method forName = Class.class.getDeclaredMethod("forName", String.class);
                csPtr = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(forName);
            } catch (Throwable ignored) {
            }
            this.mpCallerSensitive = csPtr;
        }

        static MethodProbeBundle create() throws Exception {
            return new MethodProbeBundle();
        }

        private static long requirePtr(Map<String, Long> ptrs, String sig) {
            Long p = ptrs.get(sig);
            if (p == null || !HotSpotInstanceKlassSupport.isValidNativePointer(p)) {
                throw new IllegalStateException("Missing probe Method* for " + sig);
            }
            return p;
        }

        void ensureHotCompiled(Unsafe unsafe, long methodCodeOff, long methodI2iOff, long methodFromInterpOff) {
            long refI2i = unsafe.getLongVolatile(null, mpColdF0 + methodI2iOff);
            if (isHotEntryPublished(unsafe, methodCodeOff, methodFromInterpOff, refI2i)) {
                return;
            }
            float acc = 0.0f;
            for (int round = 0; round < 30; round++) {
                for (int i = 0; i < 20_000; i++) {
                    acc += (round == 0) ? MethodProbeTarget.hotIntArg(i) : probeHotInvoker.apply(i);
                }
                probeWarmupSink = acc;
                if (isHotEntryPublished(unsafe, methodCodeOff, methodFromInterpOff, refI2i)) {
                    return;
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private boolean isHotEntryPublished(Unsafe unsafe, long methodCodeOff, long methodFromInterpOff, long refI2i) {
            long codePtr = unsafe.getLongVolatile(null, mpHotIntArg + methodCodeOff);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(codePtr)) {
                return false;
            }
            // Method::set_code writes _code -> _from_compiled_entry -> _from_interpreted_entry last.
            // Wait until _from_interpreted_entry differs from _i2i_entry so all 3 stores are visible.
            long hotFInterp = unsafe.getLongVolatile(null, mpHotIntArg + methodFromInterpOff);
            return hotFInterp != refI2i && isValidCodeAddress(hotFInterp);
        }

        long ensureHotCompiledAnySlot(Unsafe unsafe,
                                      List<Long> candidateCodeSlots,
                                      List<Long> sameColdSlots,
                                      long refI2i) {
            if (candidateCodeSlots.isEmpty()) {
                return -1L;
            }
            float acc = 0.0f;
            for (int round = 0; round < 30; round++) {
                for (int i = 0; i < 20_000; i++) {
                    acc += (round == 0) ? MethodProbeTarget.hotIntArg(i) : probeHotInvoker.apply(i);
                }
                probeWarmupSink = acc;
                for (long off : candidateCodeSlots) {
                    long codePtr = unsafe.getLongVolatile(null, mpHotIntArg + off);
                    if (!HotSpotInstanceKlassSupport.isValidNativePointer(codePtr)) {
                        continue;
                    }
                    // Wait for Method::set_code to finish publishing _from_interpreted_entry (last store).
                    if (sameColdSlots.size() == 2 && refI2i != 0L) {
                        long h0 = unsafe.getLongVolatile(null, mpHotIntArg + sameColdSlots.get(0));
                        long h1 = unsafe.getLongVolatile(null, mpHotIntArg + sameColdSlots.get(1));
                        boolean separated = (h0 == refI2i && h1 != refI2i && isValidCodeAddress(h1))
                                || (h1 == refI2i && h0 != refI2i && isValidCodeAddress(h0));
                        if (!separated) {
                            continue;
                        }
                    }
                    return off;
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return -1L;
                }
            }
            return -1L;
        }
    }

    // --- Built-in probe methods (never modified; cold methods must NEVER be invoked) ---

    private static final class MethodProbeTarget {
        static float coldF0() {
            return 0.0f;
        }

        static double coldD0() {
            return 0.0d;
        }

        static boolean coldZ1() {
            return true;
        }

        static void coldV() {
        }

        static float coldIntArg(int x) {
            return (float) (x + 2);
        }

        static float hotIntArg(int x) {
            return (float) (x + 1);
        }

        static long coldMultiArg(int a, long b, double c, float d) {
            return b + a;
        }

        static int coldWithLocal(int a) {
            int b = a + 1;
            int c = b + 2;
            return (c + b) ^ (a + 3);
        }
    }
}
