package com.Harbinger.Spore.Core.utils;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.objectweb.asm.Type;
import sun.misc.Unsafe;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 64-bit Windows x86_64 HotSpot (JDK 17) {@code Method*} execution entry-pointer dual-trampoline
 * redirection support.
 *
 * <p>Redirects invocations of a target Java {@link Method} ({@code M_old}) to a replacement Java
 * {@link Method} ({@code M_new}) completely outside {@code ClassFileParser} and JVMTI
 * {@code RedefineClasses}/{@code RetransformClasses}:
 * <ul>
 *   <li>Preserves {@code M_old->_constMethod}, {@code ConstantPool}, {@code method_holder()},
 *       {@code method_idnum}, and {@code InstanceKlass::_methods} intact (zero cross-module
 *       {@link IllegalAccessError}, zero Metaspace double-free risk on redefinition).</li>
 *   <li>Keeps {@code M_old->_from_compiled_entry} pointing at HotSpot's own
 *       {@code M_old->_adapter->_c2i_entry} inside {@code CodeCache}, preventing
 *       {@code CodeCache::find_blob} or 32-bit relative jump overflows.</li>
 *   <li>Installs two 13-byte (or 16-byte if offset &gt;= 128) frameless x86_64 tail-jump
 *       trampolines in executable memory:
 *       <ul>
 *         <li>{@code M_old->_from_interpreted_entry -> movabs rbx, M_new; jmp [rbx + _from_interpreted_entry]}</li>
 *         <li>{@code M_old->_i2i_entry              -> movabs rbx, M_new; jmp [rbx + _i2i_entry]}</li>
 *       </ul>
 *       so interpreted calls, {@code JavaCalls} (Reflection/JNI), {@code MethodHandle}, and
 *       compiled {@code c2i} calls all transfer cleanly to {@code M_new} while {@code M_new}
 *       itself can still be JIT-compiled normally.</li>
 *   <li>Verifies exact Java signature compatibility AND HotSpot's own
 *       {@code M_old->_adapter == M_new->_adapter} fingerprint before touching any memory.</li>
 * </ul>
 */
public final class HotSpotMethodRedirectSupport {
    public static final HotSpotMethodRedirectSupport INSTANCE = new HotSpotMethodRedirectSupport();

    public static final String PROP_DISABLED = "spore.methodredirect.disabled";

    private static final int JVM_ACC_NATIVE = 0x0100;
    private static final int JVM_ACC_ABSTRACT = 0x0400;
    private static final int JVM_ACC_QUEUED = 0x01000000;
    private static final int JVM_ACC_NOT_C2_COMPILABLE = 0x02000000;
    private static final int JVM_ACC_NOT_C1_COMPILABLE = 0x04000000;
    private static final int JVM_ACC_NOT_C2_OSR_COMPILABLE = 0x08000000;
    private static final int JVM_ACC_NOT_COMPILABLE_MASK =
            JVM_ACC_NOT_C2_COMPILABLE | JVM_ACC_NOT_C1_COMPILABLE | JVM_ACC_NOT_C2_OSR_COMPILABLE;
    private static final int METHOD_FLAG_DONT_INLINE = 0x0004;

    private static final long[] POST_INSTALL_ENFORCE_DELAYS_MS = {15L, 60L, 200L, 600L};
    private static final long CONTINUOUS_PATROL_INTERVAL_MS = 2000L;

    public static final class MethodRedirectSnapshot {
        private final WeakReference<Class<?>> oldOwnerRef;
        private final WeakReference<Method> oldMethodRef;
        private final String oldOwnerName;
        private final String oldSignature;
        // Strong references keep M_new's Metaspace Method* / ConstMethod* / ConstantPool* alive forever.
        private final Class<?> pinnedNewOwner;
        private final Method pinnedNewMethod;
        private final long newMethodPtr;
        private final long interpTrampolineAddr;
        private final long i2iTrampolineAddr;
        private final List<WeakReference<Method>> callerMethodsToReset;

        private volatile long oldMethodPtr;
        private volatile long origI2iEntry;
        private volatile long origFromInterpretedEntry;
        private volatile int origAccessFlags;
        private volatile int origMethodFlags;

        MethodRedirectSnapshot(Class<?> oldOwner,
                               Method oldMethod,
                               String oldSignature,
                               Class<?> pinnedNewOwner,
                               Method pinnedNewMethod,
                               long oldMethodPtr,
                               long newMethodPtr,
                               long interpTrampolineAddr,
                               long i2iTrampolineAddr,
                               long origI2iEntry,
                               long origFromInterpretedEntry,
                               int origAccessFlags,
                               int origMethodFlags,
                               List<WeakReference<Method>> callerMethodsToReset) {
            this.oldOwnerRef = new WeakReference<>(oldOwner);
            this.oldMethodRef = new WeakReference<>(oldMethod);
            this.oldOwnerName = oldOwner != null ? oldOwner.getName() : "<unknown>";
            this.oldSignature = oldSignature;
            this.pinnedNewOwner = pinnedNewOwner;
            this.pinnedNewMethod = pinnedNewMethod;
            this.oldMethodPtr = oldMethodPtr;
            this.newMethodPtr = newMethodPtr;
            this.interpTrampolineAddr = interpTrampolineAddr;
            this.i2iTrampolineAddr = i2iTrampolineAddr;
            this.origI2iEntry = origI2iEntry;
            this.origFromInterpretedEntry = origFromInterpretedEntry;
            this.origAccessFlags = origAccessFlags;
            this.origMethodFlags = origMethodFlags;
            this.callerMethodsToReset = callerMethodsToReset;
        }

        public Class<?> oldOwner() {
            return oldOwnerRef.get();
        }

        public Method oldMethod() {
            return oldMethodRef.get();
        }

        public String oldOwnerName() {
            return oldOwnerName;
        }

        public String oldSignature() {
            return oldSignature;
        }

        public Class<?> newOwner() {
            return pinnedNewOwner;
        }

        public Method newMethod() {
            return pinnedNewMethod;
        }

        public long oldMethodPtr() {
            return oldMethodPtr;
        }

        public long newMethodPtr() {
            return newMethodPtr;
        }

        public long interpTrampolineAddr() {
            return interpTrampolineAddr;
        }

        public long i2iTrampolineAddr() {
            return i2iTrampolineAddr;
        }
    }

    private final ReentrantLock redirectLock = new ReentrantLock();
    private final ClassValue<ConcurrentHashMap<String, MethodRedirectSnapshot>> redirectsByOwner =
            new ClassValue<>() {
                @Override
                protected ConcurrentHashMap<String, MethodRedirectSnapshot> computeValue(Class<?> type) {
                    return new ConcurrentHashMap<>();
                }
            };
    private final Set<MethodRedirectSnapshot> activeSnapshots = ConcurrentHashMap.newKeySet();
    private volatile ScheduledExecutorService enforcementExecutor;
    private volatile boolean continuousPatrolScheduled;
    private volatile String cachedUnavailableReason;

    private HotSpotMethodRedirectSupport() {
    }

    public boolean isAvailable() {
        return resolveEntryOffsets() != null && Win64ExecAllocator.isAvailable();
    }

    public HotSpotMethodBytecodePatchSupport.ResolutionMode getResolutionMode() {
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null || !Win64ExecAllocator.isAvailable()) {
            return HotSpotMethodBytecodePatchSupport.ResolutionMode.UNAVAILABLE;
        }
        return offsets.mode();
    }

    public String getUnavailableReason() {
        if (isAvailable()) {
            return null;
        }
        String reason = cachedUnavailableReason;
        if (reason != null) {
            return reason;
        }
        if (Boolean.getBoolean(PROP_DISABLED)) {
            return "Disabled by system property " + PROP_DISABLED;
        }
        if (!isSupportedWin64X64Platform()) {
            return "Requires 64-bit little-endian Windows x86_64 HotSpot JVM";
        }
        if (!HotSpotMethodBytecodePatchSupport.INSTANCE.isAvailable()) {
            return "HotSpotMethodBytecodePatchSupport unavailable: "
                    + HotSpotMethodBytecodePatchSupport.INSTANCE.getUnavailableReason();
        }
        if (!Win64ExecAllocator.isAvailable()) {
            return "Win64 executable trampoline allocator unavailable: " + Win64ExecAllocator.getUnavailableReason();
        }
        return "Unknown unavailability reason";
    }

    /**
     * Redirects {@code oldMethod} to {@code newMethod} via HotSpot {@code Method*} entry-pointer
     * dual trampolines. Safe to call repeatedly (idempotent).
     */
    public boolean redirectMethod(Method oldMethod, Method newMethod) {
        return redirectMethod(oldMethod, newMethod, Collections.emptyList());
    }

    /**
     * Redirects {@code oldMethod} to {@code newMethod} and optionally resets any already-compiled
     * direct caller methods back to the interpreter so previously-inlined copies stop executing.
     */
    public boolean redirectMethod(Method oldMethod,
                                  Method newMethod,
                                  Collection<Method> callerMethodsToReset) {
        if (oldMethod == null || newMethod == null) {
            return false;
        }
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null || !Win64ExecAllocator.isAvailable()) {
            return false;
        }

        Class<?> oldOwner = oldMethod.getDeclaringClass();
        Class<?> newOwner = newMethod.getDeclaringClass();
        if (!isOwnerEligible(oldOwner) || !isOwnerEligible(newOwner)) {
            return false;
        }
        if (!isAbiCompatible(oldMethod, newMethod)) {
            LogUtil.errorf("HotSpotMethodRedirectSupport ABI mismatch: %s.%s -> %s.%s",
                    oldOwner.getName(), formatSignature(oldMethod),
                    newOwner.getName(), formatSignature(newMethod));
            return false;
        }

        // Ensure replacement class <clinit> has completed BEFORE any caller jumps into M_new.
        try {
            ClassUtil.ensureClassInitialized(newOwner);
        } catch (Throwable t) {
            LogUtil.errorf("HotSpotMethodRedirectSupport failed to initialize target owner %s: %s",
                    newOwner.getName(), t.getMessage());
            return false;
        }

        long mpOld = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(oldMethod);
        long mpNew = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(newMethod);
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(mpOld)
                || !HotSpotInstanceKlassSupport.isValidNativePointer(mpNew)
                || mpOld == mpNew) {
            return false;
        }

        Unsafe unsafe = offsets.unsafe();
        int oldAcc = unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset());
        int newAcc = unsafe.getIntVolatile(null, mpNew + offsets.methodAccessFlagsOffset());
        if ((oldAcc & (JVM_ACC_NATIVE | JVM_ACC_ABSTRACT)) != 0
                || (newAcc & (JVM_ACC_NATIVE | JVM_ACC_ABSTRACT)) != 0) {
            return false;
        }

        long oldAdapter = unsafe.getLongVolatile(null, mpOld + offsets.methodAdapterOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(oldAdapter)) {
            // oldOwner has not been linked yet (e.g. loaded via Class.forName(..., false, cl));
            // link/initialize it first so HotSpot assigns Method::_adapter and _i2i_entry and won't
            // later overwrite our trampolines during InstanceKlass::link_class_impl().
            try {
                ClassUtil.ensureClassInitialized(oldOwner);
            } catch (Throwable t) {
                LogUtil.errorf("HotSpotMethodRedirectSupport failed to link/initialize old owner %s: %s",
                        oldOwner.getName(), t.getMessage());
                return false;
            }
            mpOld = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(oldMethod);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(mpOld) || mpOld == mpNew) {
                return false;
            }
            oldAdapter = unsafe.getLongVolatile(null, mpOld + offsets.methodAdapterOffset());
        }
        long newAdapter = unsafe.getLongVolatile(null, mpNew + offsets.methodAdapterOffset());
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(oldAdapter)
                || !HotSpotInstanceKlassSupport.isValidNativePointer(newAdapter)
                || oldAdapter != newAdapter) {
            LogUtil.errorf("HotSpotMethodRedirectSupport adapter mismatch: old=0x%x new=0x%x (%s -> %s)",
                    oldAdapter, newAdapter, formatSignature(oldMethod), formatSignature(newMethod));
            return false;
        }
        long oldC2i = unsafe.getLongVolatile(null, oldAdapter + offsets.adapterC2iEntryOffset());
        long oldI2i = unsafe.getLongVolatile(null, mpOld + offsets.methodI2iEntryOffset());
        long newI2i = unsafe.getLongVolatile(null, mpNew + offsets.methodI2iEntryOffset());
        if (!HotSpotMethodBytecodePatchSupport.isValidCodeAddress(oldC2i)
                || !HotSpotMethodBytecodePatchSupport.isValidCodeAddress(oldI2i)
                || !HotSpotMethodBytecodePatchSupport.isValidCodeAddress(newI2i)) {
            return false;
        }

        String oldSig = formatSignature(oldMethod);
        ConcurrentHashMap<String, MethodRedirectSnapshot> ownerMap = redirectsByOwner.get(oldOwner);

        // Lock-free idempotent fast path when already redirected, intact, and callers uncompiled.
        MethodRedirectSnapshot existingFast = ownerMap.get(oldSig);
        if (existingFast != null
                && existingFast.newMethodPtr == mpNew
                && existingFast.oldMethodPtr == mpOld
                && !needsEnforcement(unsafe, offsets, existingFast)
                && !anyCallerCompiled(offsets, callerMethodsToReset)) {
            return true;
        }

        redirectLock.lock();
        try {
            MethodRedirectSnapshot existing = ownerMap.get(oldSig);
            if (existing != null && existing.newMethodPtr == mpNew) {
                if (existing.oldMethodPtr != mpOld) {
                    // Owner class was redefined and HotSpot allocated a new Method*; rebind existing trampolines.
                    existing.origI2iEntry = unsafe.getLongVolatile(null, mpOld + offsets.methodI2iEntryOffset());
                    existing.origFromInterpretedEntry =
                            unsafe.getLongVolatile(null, mpOld + offsets.methodFromInterpretedEntryOffset());
                    existing.origAccessFlags = unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset());
                    existing.origMethodFlags = offsets.methodFlagsOffset() >= 0
                            ? Short.toUnsignedInt(unsafe.getShortVolatile(null, mpOld + offsets.methodFlagsOffset()))
                            : -1;
                    existing.oldMethodPtr = mpOld;
                }
                applyTrampolinesLocked(offsets, oldOwner, mpOld, existing.interpTrampolineAddr, existing.i2iTrampolineAddr);
                resetCallersLocked(offsets, callerMethodsToReset);
                resetWeakCallersLocked(offsets, existing.callerMethodsToReset);
                return true;
            }

            long slot = Win64ExecAllocator.allocateSlot64();
            if (slot == 0L) {
                return false;
            }
            long interpTramp = slot;
            long i2iTramp = slot + 32L;
            emitTailJumpTrampoline(unsafe, interpTramp, mpNew, (int) offsets.methodFromInterpretedEntryOffset());
            emitTailJumpTrampoline(unsafe, i2iTramp, mpNew, (int) offsets.methodI2iEntryOffset());
            Win64ExecAllocator.flush(slot, 64L);
            unsafe.storeFence();

            long origCode = unsafe.getLongVolatile(null, mpOld + offsets.methodCodeOffset());
            long origI2i = unsafe.getLongVolatile(null, mpOld + offsets.methodI2iEntryOffset());
            long origFromInterp = unsafe.getLongVolatile(null, mpOld + offsets.methodFromInterpretedEntryOffset());
            int origAcc = unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset());
            int origFlags = offsets.methodFlagsOffset() >= 0
                    ? Short.toUnsignedInt(unsafe.getShortVolatile(null, mpOld + offsets.methodFlagsOffset()))
                    : -1;

            applyTrampolinesLocked(offsets, oldOwner, mpOld, interpTramp, i2iTramp);
            resetCallersLocked(offsets, callerMethodsToReset);

            List<WeakReference<Method>> callerRefs = new ArrayList<>();
            if (callerMethodsToReset != null) {
                for (Method cm : callerMethodsToReset) {
                    if (cm != null) {
                        callerRefs.add(new WeakReference<>(cm));
                    }
                }
            }

            MethodRedirectSnapshot snap = new MethodRedirectSnapshot(
                    oldOwner,
                    oldMethod,
                    oldSig,
                    newOwner,
                    newMethod,
                    mpOld,
                    mpNew,
                    interpTramp,
                    i2iTramp,
                    origI2i,
                    origFromInterp,
                    origAcc,
                    origFlags,
                    Collections.unmodifiableList(callerRefs)
            );
            if (existing != null) {
                activeSnapshots.remove(existing);
            }
            ownerMap.put(oldSig, snap);
            activeSnapshots.add(snap);

            ensureContinuousPatrolStarted(offsets);
            if (origCode != 0L || (origAcc & JVM_ACC_QUEUED) != 0) {
                schedulePostInstallEnforcement(offsets, snap);
            }
            LogUtil.logf("HotSpotMethodRedirectSupport[%s]: redirected %s#%s (0x%x) -> %s#%s (0x%x) [interpTramp=0x%x, i2iTramp=0x%x]",
                    offsets.mode(),
                    oldOwner.getName(), oldSig, mpOld,
                    newOwner.getName(), formatSignature(newMethod), mpNew,
                    interpTramp, i2iTramp);
            return true;
        } catch (Throwable t) {
            LogUtil.errorf("HotSpotMethodRedirectSupport.redirectMethod failed (%s -> %s): %s",
                    oldMethod, newMethod, t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        } finally {
            redirectLock.unlock();
        }
    }

    /**
     * Resets a compiled caller method back to interpreter execution (clearing {@code Method::_code}
     * and restoring {@code _from_interpreted_entry} / {@code _from_compiled_entry}) so previously
     * inlined copies of a redirected callee stop executing.
     */
    public boolean resetCompiledCallerMethod(Method callerMethod) {
        if (callerMethod == null) {
            return false;
        }
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null) {
            return false;
        }
        redirectLock.lock();
        try {
            return resetSingleCallerLocked(offsets, callerMethod);
        } finally {
            redirectLock.unlock();
        }
    }

    public boolean isMethodRedirected(Method oldMethod) {
        return getSnapshot(oldMethod) != null;
    }

    public MethodRedirectSnapshot getSnapshot(Method oldMethod) {
        if (oldMethod == null) {
            return null;
        }
        return redirectsByOwner.get(oldMethod.getDeclaringClass()).get(formatSignature(oldMethod));
    }

    /**
     * Package-private diagnostic/test helper returning {@code Method::_code} for {@code method},
     * or {@code -1L} if unavailable.
     */
    long readMethodCodePointer(Method method) {
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null || method == null) {
            return -1L;
        }
        long mp = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(method);
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(mp)) {
            return -1L;
        }
        return offsets.unsafe().getLongVolatile(null, mp + offsets.methodCodeOffset());
    }

    /**
     * Package-private diagnostic/test helper running one full anti-tamper patrol pass.
     */
    int enforceAllRedirectsNow() {
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null) {
            return 0;
        }
        return enforceAllRedirects(offsets);
    }

    /**
     * Package-private restore helper (for unit tests and diagnostics).
     */
    boolean restoreRedirect(Method oldMethod) {
        if (oldMethod == null) {
            return false;
        }
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets = resolveEntryOffsets();
        if (offsets == null) {
            return false;
        }
        Class<?> oldOwner = oldMethod.getDeclaringClass();
        String sig = formatSignature(oldMethod);
        redirectLock.lock();
        try {
            ConcurrentHashMap<String, MethodRedirectSnapshot> ownerMap = redirectsByOwner.get(oldOwner);
            MethodRedirectSnapshot snap = ownerMap.get(sig);
            if (snap == null) {
                return false;
            }
            long mp = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(oldMethod);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(mp)) {
                mp = snap.oldMethodPtr;
            }
            Unsafe unsafe = offsets.unsafe();
            long adapter = unsafe.getLongVolatile(null, mp + offsets.methodAdapterOffset());
            long c2i = HotSpotInstanceKlassSupport.isValidNativePointer(adapter)
                    ? unsafe.getLongVolatile(null, adapter + offsets.adapterC2iEntryOffset())
                    : 0L;

            if (HotSpotMethodBytecodePatchSupport.isValidCodeAddress(snap.origI2iEntry)) {
                unsafe.putLongVolatile(null, mp + offsets.methodI2iEntryOffset(), snap.origI2iEntry);
                unsafe.putLongVolatile(null, mp + offsets.methodFromInterpretedEntryOffset(), snap.origI2iEntry);
            }
            if (HotSpotMethodBytecodePatchSupport.isValidCodeAddress(c2i)) {
                unsafe.putLongVolatile(null, mp + offsets.methodFromCompiledEntryOffset(), c2i);
            }
            unsafe.putLongVolatile(null, mp + offsets.methodCodeOffset(), 0L);

            int addedNoComp = JVM_ACC_NOT_COMPILABLE_MASK & ~snap.origAccessFlags;
            if (addedNoComp != 0) {
                casClearBit(unsafe, mp + offsets.methodAccessFlagsOffset(), addedNoComp);
            }
            if (offsets.methodFlagsOffset() >= 0 && snap.origMethodFlags >= 0
                    && (snap.origMethodFlags & METHOD_FLAG_DONT_INLINE) == 0) {
                casClearU2Bit(unsafe, mp + offsets.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
            }
            unsafe.storeFence();
            clearOwnerOsrNmethods(offsets, oldOwner);
            ownerMap.remove(sig, snap);
            activeSnapshots.remove(snap);
            return true;
        } finally {
            redirectLock.unlock();
        }
    }

    private void applyTrampolinesLocked(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                        Class<?> oldOwner,
                                        long mpOld,
                                        long interpTramp,
                                        long i2iTramp) {
        Unsafe unsafe = offsets.unsafe();
        int preAcc = unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset());

        // Step 1: Prevent C1/C2/OSR compilation and caller inlining of M_old.
        casSetBits(unsafe, mpOld + offsets.methodAccessFlagsOffset(), JVM_ACC_NOT_COMPILABLE_MASK);
        if (offsets.methodFlagsOffset() >= 0) {
            casSetU2Bit(unsafe, mpOld + offsets.methodFlagsOffset(), METHOD_FLAG_DONT_INLINE);
        }
        unsafe.fullFence();

        // Step 2: Install dual trampolines while keeping _from_compiled_entry == adapter->_c2i_entry in CodeCache.
        writeTrampolineEntries(offsets, mpOld, interpTramp, i2iTramp);

        // Step 3: Drain any already-queued/in-flight C1/C2 compile task so its stale nmethod is cleared
        // immediately after CompileBroker finishes Method::set_code() and clears JVM_ACC_QUEUED.
        // Zero overhead for cold methods (JVM_ACC_QUEUED == 0).
        if (((preAcc | unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset())) & JVM_ACC_QUEUED) != 0) {
            long deadline = System.nanoTime() + 500_000_000L;
            while (System.nanoTime() < deadline) {
                if (unsafe.getLongVolatile(null, mpOld + offsets.methodCodeOffset()) != 0L
                        || unsafe.getLongVolatile(null, mpOld + offsets.methodFromInterpretedEntryOffset()) != interpTramp) {
                    writeTrampolineEntries(offsets, mpOld, interpTramp, i2iTramp);
                }
                if ((unsafe.getIntVolatile(null, mpOld + offsets.methodAccessFlagsOffset()) & JVM_ACC_QUEUED) == 0) {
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
            writeTrampolineEntries(offsets, mpOld, interpTramp, i2iTramp);
        } else if (unsafe.getLongVolatile(null, mpOld + offsets.methodCodeOffset()) != 0L) {
            writeTrampolineEntries(offsets, mpOld, interpTramp, i2iTramp);
        }

        // Step 4: Clear any existing OSR nmethods on oldOwner.
        clearOwnerOsrNmethods(offsets, oldOwner);
    }

    private static void writeTrampolineEntries(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                               long mpOld,
                                               long interpTramp,
                                               long i2iTramp) {
        Unsafe unsafe = offsets.unsafe();
        long adapter = unsafe.getLongVolatile(null, mpOld + offsets.methodAdapterOffset());
        long c2i = HotSpotInstanceKlassSupport.isValidNativePointer(adapter)
                ? unsafe.getLongVolatile(null, adapter + offsets.adapterC2iEntryOffset())
                : 0L;

        // Order matters: publish _i2i_entry BEFORE resetting _from_compiled_entry to c2i so any
        // compiled caller entering c2i immediately observes i2iTramp.
        unsafe.putLongVolatile(null, mpOld + offsets.methodI2iEntryOffset(), i2iTramp);
        unsafe.putLongVolatile(null, mpOld + offsets.methodFromInterpretedEntryOffset(), interpTramp);
        if (HotSpotMethodBytecodePatchSupport.isValidCodeAddress(c2i)) {
            unsafe.putLongVolatile(null, mpOld + offsets.methodFromCompiledEntryOffset(), c2i);
        }
        unsafe.putLongVolatile(null, mpOld + offsets.methodCodeOffset(), 0L);
        unsafe.storeFence();
    }

    private static void emitTailJumpTrampoline(Unsafe unsafe,
                                               long addr,
                                               long targetMethodPtr,
                                               int entryFieldOffset) {
        // 48 BB <8B imm64> : movabs rbx, targetMethodPtr
        unsafe.putByte(addr + 0L, (byte) 0x48);
        unsafe.putByte(addr + 1L, (byte) 0xBB);
        unsafe.putLong(addr + 2L, targetMethodPtr);
        int padStart;
        if (entryFieldOffset >= 0 && entryFieldOffset <= 127) {
            // FF 63 <disp8> : jmp qword ptr [rbx + disp8]
            unsafe.putByte(addr + 10L, (byte) 0xFF);
            unsafe.putByte(addr + 11L, (byte) 0x63);
            unsafe.putByte(addr + 12L, (byte) entryFieldOffset);
            padStart = 13;
        } else {
            // FF A3 <disp32> : jmp qword ptr [rbx + disp32]
            unsafe.putByte(addr + 10L, (byte) 0xFF);
            unsafe.putByte(addr + 11L, (byte) 0xA3);
            unsafe.putInt(addr + 12L, entryFieldOffset);
            padStart = 16;
        }
        for (int i = padStart; i < 32; i++) {
            unsafe.putByte(addr + i, (byte) 0xCC);
        }
    }

    private static boolean anyCallerCompiled(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                             Collection<Method> callers) {
        if (callers == null || callers.isEmpty()) {
            return false;
        }
        Unsafe unsafe = offsets.unsafe();
        for (Method caller : callers) {
            if (caller == null) {
                continue;
            }
            long mp = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(caller);
            if (HotSpotInstanceKlassSupport.isValidNativePointer(mp)
                    && unsafe.getLongVolatile(null, mp + offsets.methodCodeOffset()) != 0L) {
                return true;
            }
        }
        return false;
    }

    private static void resetCallersLocked(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                           Collection<Method> callers) {
        if (callers == null || callers.isEmpty()) {
            return;
        }
        for (Method caller : callers) {
            if (caller != null) {
                resetSingleCallerLocked(offsets, caller);
            }
        }
    }

    private static void resetWeakCallersLocked(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                               List<WeakReference<Method>> callerRefs) {
        if (callerRefs == null || callerRefs.isEmpty()) {
            return;
        }
        for (WeakReference<Method> ref : callerRefs) {
            Method caller = ref != null ? ref.get() : null;
            if (caller != null) {
                resetSingleCallerLocked(offsets, caller);
            }
        }
    }

    private static boolean resetSingleCallerLocked(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                                   Method caller) {
        long mp = HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(caller);
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(mp)) {
            return false;
        }
        Unsafe unsafe = offsets.unsafe();
        if (unsafe.getLongVolatile(null, mp + offsets.methodCodeOffset()) == 0L) {
            return false;
        }
        long i2i = unsafe.getLongVolatile(null, mp + offsets.methodI2iEntryOffset());
        if (!HotSpotMethodBytecodePatchSupport.isValidCodeAddress(i2i)) {
            return false;
        }
        long adapter = unsafe.getLongVolatile(null, mp + offsets.methodAdapterOffset());
        long c2i = HotSpotInstanceKlassSupport.isValidNativePointer(adapter)
                ? unsafe.getLongVolatile(null, adapter + offsets.adapterC2iEntryOffset())
                : 0L;
        unsafe.putLongVolatile(null, mp + offsets.methodFromInterpretedEntryOffset(), i2i);
        if (HotSpotMethodBytecodePatchSupport.isValidCodeAddress(c2i)) {
            unsafe.putLongVolatile(null, mp + offsets.methodFromCompiledEntryOffset(), c2i);
        }
        unsafe.putLongVolatile(null, mp + offsets.methodCodeOffset(), 0L);
        unsafe.storeFence();
        clearOwnerOsrNmethods(offsets, caller.getDeclaringClass());
        return true;
    }

    private static boolean needsEnforcement(Unsafe unsafe,
                                            HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                            MethodRedirectSnapshot snap) {
        long mp = snap.oldMethodPtr;
        if (!HotSpotInstanceKlassSupport.isValidNativePointer(mp)) {
            return true;
        }
        if (unsafe.getLongVolatile(null, mp + offsets.methodCodeOffset()) != 0L) {
            return true;
        }
        if (unsafe.getLongVolatile(null, mp + offsets.methodI2iEntryOffset()) != snap.i2iTrampolineAddr) {
            return true;
        }
        if (unsafe.getLongVolatile(null, mp + offsets.methodFromInterpretedEntryOffset()) != snap.interpTrampolineAddr) {
            return true;
        }
        long adapter = unsafe.getLongVolatile(null, mp + offsets.methodAdapterOffset());
        long c2i = HotSpotInstanceKlassSupport.isValidNativePointer(adapter)
                ? unsafe.getLongVolatile(null, adapter + offsets.adapterC2iEntryOffset())
                : 0L;
        if (HotSpotMethodBytecodePatchSupport.isValidCodeAddress(c2i)
                && unsafe.getLongVolatile(null, mp + offsets.methodFromCompiledEntryOffset()) != c2i) {
            return true;
        }
        int acc = unsafe.getIntVolatile(null, mp + offsets.methodAccessFlagsOffset());
        if ((acc & JVM_ACC_NOT_COMPILABLE_MASK) != JVM_ACC_NOT_COMPILABLE_MASK) {
            return true;
        }
        if (offsets.methodFlagsOffset() >= 0) {
            int fl = Short.toUnsignedInt(unsafe.getShortVolatile(null, mp + offsets.methodFlagsOffset()));
            if ((fl & METHOD_FLAG_DONT_INLINE) == 0) {
                return true;
            }
        }
        return false;
    }

    private int enforceAllRedirects(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets) {
        if (activeSnapshots.isEmpty()) {
            return 0;
        }
        int repaired = 0;
        for (MethodRedirectSnapshot snap : activeSnapshots) {
            if (enforceSingleRedirect(offsets, snap)) {
                repaired++;
            }
        }
        return repaired;
    }

    private boolean enforceSingleRedirect(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                          MethodRedirectSnapshot snap) {
        Class<?> pinnedOldOwner = snap.oldOwner();
        Method pinnedOldMethod = snap.oldMethod();
        if (pinnedOldOwner == null) {
            activeSnapshots.remove(snap);
            return false;
        }
        if (!activeSnapshots.contains(snap)) {
            return false;
        }
        try {
            Unsafe unsafe = offsets.unsafe();
            long liveMp = pinnedOldMethod != null
                    ? HotSpotInstanceKlassSupport.INSTANCE.resolveMethodPointer(pinnedOldMethod)
                    : snap.oldMethodPtr;
            boolean ptrChanged = HotSpotInstanceKlassSupport.isValidNativePointer(liveMp) && liveMp != snap.oldMethodPtr;
            if (!ptrChanged && !needsEnforcement(unsafe, offsets, snap)) {
                return false;
            }
            redirectLock.lock();
            try {
                if (!activeSnapshots.contains(snap)) {
                    return false;
                }
                if (ptrChanged) {
                    snap.origI2iEntry = unsafe.getLongVolatile(null, liveMp + offsets.methodI2iEntryOffset());
                    snap.origFromInterpretedEntry =
                            unsafe.getLongVolatile(null, liveMp + offsets.methodFromInterpretedEntryOffset());
                    snap.origAccessFlags = unsafe.getIntVolatile(null, liveMp + offsets.methodAccessFlagsOffset());
                    snap.origMethodFlags = offsets.methodFlagsOffset() >= 0
                            ? Short.toUnsignedInt(unsafe.getShortVolatile(null, liveMp + offsets.methodFlagsOffset()))
                            : -1;
                    snap.oldMethodPtr = liveMp;
                } else if (!needsEnforcement(unsafe, offsets, snap)) {
                    return false;
                }
                applyTrampolinesLocked(offsets, pinnedOldOwner, snap.oldMethodPtr,
                        snap.interpTrampolineAddr, snap.i2iTrampolineAddr);
                resetWeakCallersLocked(offsets, snap.callerMethodsToReset);
                return true;
            } catch (Throwable ignored) {
                return false;
            } finally {
                redirectLock.unlock();
            }
        } finally {
            Reference.reachabilityFence(pinnedOldOwner);
            Reference.reachabilityFence(pinnedOldMethod);
        }
    }

    private ScheduledExecutorService getEnforcementExecutor() {
        ScheduledExecutorService exec = enforcementExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (this) {
            if (enforcementExecutor == null) {
                enforcementExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "Spore-MethodRedirect-Enforcer");
                    t.setDaemon(true);
                    return t;
                });
            }
            return enforcementExecutor;
        }
    }

    private void ensureContinuousPatrolStarted(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets) {
        if (continuousPatrolScheduled || offsets == null) {
            return;
        }
        synchronized (this) {
            if (continuousPatrolScheduled) {
                return;
            }
            try {
                getEnforcementExecutor().scheduleWithFixedDelay(
                        () -> enforceAllRedirects(offsets),
                        CONTINUOUS_PATROL_INTERVAL_MS,
                        CONTINUOUS_PATROL_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                );
                continuousPatrolScheduled = true;
            } catch (Throwable ignored) {
            }
        }
    }

    private void schedulePostInstallEnforcement(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                                MethodRedirectSnapshot snap) {
        try {
            ScheduledExecutorService exec = getEnforcementExecutor();
            for (long delayMs : POST_INSTALL_ENFORCE_DELAYS_MS) {
                exec.schedule(() -> enforceSingleRedirect(offsets, snap), delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ignored) {
        }
    }

    private HotSpotMethodBytecodePatchSupport.MethodEntryOffsets resolveEntryOffsets() {
        if (Boolean.getBoolean(PROP_DISABLED)) {
            cachedUnavailableReason = "Disabled by system property " + PROP_DISABLED;
            return null;
        }
        if (!isSupportedWin64X64Platform()) {
            cachedUnavailableReason = "Requires 64-bit little-endian Windows x86_64 HotSpot JVM";
            return null;
        }
        HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets =
                HotSpotMethodBytecodePatchSupport.INSTANCE.getVerifiedEntryOffsets();
        if (offsets == null) {
            cachedUnavailableReason = "HotSpotMethodBytecodePatchSupport unavailable: "
                    + HotSpotMethodBytecodePatchSupport.INSTANCE.getUnavailableReason();
            return null;
        }
        return offsets;
    }

    private static boolean isSupportedWin64X64Platform() {
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
            return false;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return os.contains("win") && (arch.equals("amd64") || arch.equals("x86_64"));
    }

    private static boolean isOwnerEligible(Class<?> owner) {
        if (owner == null || owner == Object.class) {
            return false;
        }
        if (owner.isPrimitive() || owner.isArray() || owner.isInterface()) {
            return false;
        }
        return !HotSpotInstanceKlassSupport.isProtectedJdkClass(owner);
    }

    private static boolean isAbiCompatible(Method oldMethod, Method newMethod) {
        int oldMod = oldMethod.getModifiers();
        int newMod = newMethod.getModifiers();
        if (Modifier.isNative(oldMod) || Modifier.isAbstract(oldMod)
                || Modifier.isNative(newMod) || Modifier.isAbstract(newMod)) {
            return false;
        }
        if (oldMethod.getReturnType() != newMethod.getReturnType()) {
            return false;
        }
        boolean oldStatic = Modifier.isStatic(oldMod);
        boolean newStatic = Modifier.isStatic(newMod);
        Class<?>[] oldParams = oldMethod.getParameterTypes();
        Class<?>[] newParams = newMethod.getParameterTypes();

        if (oldStatic && newStatic) {
            if (Modifier.isSynchronized(oldMod) != Modifier.isSynchronized(newMod)) {
                return false;
            }
            return Arrays.equals(oldParams, newParams);
        }
        if (!oldStatic && newStatic) {
            // Instance method redirected to static(self, args...) hook.
            // Reject synchronized instance -> synchronized static (different monitor objects).
            if (Modifier.isSynchronized(oldMod) || Modifier.isSynchronized(newMod)) {
                return false;
            }
            if (newParams.length != oldParams.length + 1) {
                return false;
            }
            if (newParams[0].isPrimitive() || !newParams[0].isAssignableFrom(oldMethod.getDeclaringClass())) {
                return false;
            }
            for (int i = 0; i < oldParams.length; i++) {
                if (oldParams[i] != newParams[i + 1]) {
                    return false;
                }
            }
            return true;
        }
        if (!oldStatic && !newStatic) {
            if (Modifier.isSynchronized(oldMod) != Modifier.isSynchronized(newMod)) {
                return false;
            }
            if (!newMethod.getDeclaringClass().isAssignableFrom(oldMethod.getDeclaringClass())) {
                return false;
            }
            return Arrays.equals(oldParams, newParams);
        }
        return false;
    }

    private static String formatSignature(Method m) {
        return m.getName() + Type.getMethodDescriptor(m);
    }

    private static void clearOwnerOsrNmethods(HotSpotMethodBytecodePatchSupport.MethodEntryOffsets offsets,
                                              Class<?> owner) {
        if (offsets == null || offsets.ikOsrNmethodsHeadOffset() < 0L || owner == null) {
            return;
        }
        try {
            long klassPtr = HotSpotInstanceKlassSupport.INSTANCE.readKlassPointer(owner);
            if (!HotSpotInstanceKlassSupport.isValidNativePointer(klassPtr)) {
                return;
            }
            long headAddr = klassPtr + offsets.ikOsrNmethodsHeadOffset();
            Unsafe unsafe = offsets.unsafe();
            if (unsafe.getLongVolatile(null, headAddr) != 0L) {
                unsafe.putLongVolatile(null, headAddr, 0L);
            }
        } catch (Throwable ignored) {
        }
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

    /**
     * Isolated JNA Win64 kernel32 executable slab allocator so absence of JNA on classpath never
     * fails classloading of {@link HotSpotMethodRedirectSupport}.
     */
    private static final class Win64ExecAllocator {
        private static final int MEM_COMMIT_RESERVE = 0x3000;
        private static final int PAGE_EXECUTE_READWRITE = 0x40;
        private static final long PAGE_SIZE = 4096L;
        private static final long SLOT_SIZE = 64L;

        private static final Object LOCK = new Object();
        private static volatile int initState = 0; // 0 = uninit, 1 = ok, -1 = failed
        private static volatile String unavailableReason;
        private static Function fnVirtualAlloc;
        private static Function fnFlushInstructionCache;
        private static Pointer currentProcessHandle;
        private static long currentPageBase = 0L;
        private static long currentPageOffset = PAGE_SIZE;

        static boolean isAvailable() {
            return ensureInit();
        }

        static String getUnavailableReason() {
            ensureInit();
            return unavailableReason;
        }

        static long allocateSlot64() {
            if (!ensureInit()) {
                return 0L;
            }
            synchronized (LOCK) {
                if (currentPageBase == 0L || currentPageOffset + SLOT_SIZE > PAGE_SIZE) {
                    Pointer page = fnVirtualAlloc.invokePointer(new Object[]{
                            Pointer.NULL, PAGE_SIZE, MEM_COMMIT_RESERVE, PAGE_EXECUTE_READWRITE
                    });
                    long addr = page != null ? Pointer.nativeValue(page) : 0L;
                    if (!HotSpotMethodBytecodePatchSupport.isValidCodeAddress(addr)) {
                        return 0L;
                    }
                    currentPageBase = addr;
                    currentPageOffset = 0L;
                }
                long slot = currentPageBase + currentPageOffset;
                currentPageOffset += SLOT_SIZE;
                return slot;
            }
        }

        static void flush(long addr, long size) {
            if (!ensureInit() || addr == 0L || size <= 0L) {
                return;
            }
            try {
                fnFlushInstructionCache.invokeInt(new Object[]{
                        currentProcessHandle, new Pointer(addr), size
                });
            } catch (Throwable ignored) {
            }
        }

        private static boolean ensureInit() {
            int state = initState;
            if (state != 0) {
                return state > 0;
            }
            synchronized (LOCK) {
                if (initState != 0) {
                    return initState > 0;
                }
                try {
                    NativeLibrary k32 = NativeLibrary.getInstance("kernel32");
                    fnVirtualAlloc = k32.getFunction("VirtualAlloc");
                    fnFlushInstructionCache = k32.getFunction("FlushInstructionCache");
                    Function fnGetCurrentProcess = k32.getFunction("GetCurrentProcess");
                    currentProcessHandle = fnGetCurrentProcess.invokePointer(new Object[0]);
                    if (fnVirtualAlloc == null || fnFlushInstructionCache == null || currentProcessHandle == null) {
                        unavailableReason = "Failed to bind kernel32 VirtualAlloc/FlushInstructionCache";
                        initState = -1;
                        return false;
                    }
                    initState = 1;
                    return true;
                } catch (Throwable t) {
                    unavailableReason = t.getClass().getSimpleName() + ": " + t.getMessage();
                    initState = -1;
                    return false;
                }
            }
        }
    }
}
