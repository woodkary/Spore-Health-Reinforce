package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * One coordination point for Spore's post-definition retransformation windows.
 * The lock coordinates Spore callers only: a foreign agent is not covered by it.
 * Dependencies and transformer metadata must be prepared before calling this API.
 */
public final class HiddenRetransformCoordinator {
    public static final HiddenRetransformCoordinator INSTANCE = new HiddenRetransformCoordinator();

    public enum Status { SUBMITTED, UNMODIFIABLE, UNAVAILABLE, FAILED, RESTORE_FAILED }

    public record Result(Status status, Throwable failure) {
        public boolean successful() { return status == Status.SUBMITTED; }
    }

    private static final int HIDDEN = 0x04000000;
    private static final int BEING_REDEFINED = 0x00100000;
    // Use an intrinsic monitor rather than ReentrantLock/LockSupport: an eetop=0 worker thread
    // can contend on synchronized (which tracks JavaThread* via OS TLS) without risking a missed
    // LockSupport.unpark(Thread) wakeup.
    private final Object lock = new Object();
    private volatile Layout layout;

    private HiddenRetransformCoordinator() { }

    /**
     * Ordinary classes can be batched. A hidden class is submitted by itself, so
     * a failed batch cannot hold several hidden flags clear during bisection.
     * SUBMITTED confirms the JVM request and both restorations, not matcher success.
     */
    public Result retransform(IJVNTIPointer jvmti, Class<?>... requested) {
        return retransformInternal(jvmti, null, requested);
    }

    /**
     * Submits classes directly through {@code VM_RedefineClasses} (Tier B -> Tier A -> Point 1)
     * without registering or depending on JVMTI {@code ClassFileLoadHook}.
     * Preserves hidden-class flag-window coordination and constant-pool self-reference repair.
     */
    public Result retransformViaVmRedefine(IJVNTIPointer jvmti,
                                           IJVNTIPointer.VmRedefineCallback callback,
                                           Class<?>... requested) {
        if (callback == null) {
            return result(Status.FAILED, "VM_RedefineClasses callback is required");
        }
        return retransformInternal(jvmti, callback, requested);
    }

    private Result retransformInternal(IJVNTIPointer jvmti,
                                       IJVNTIPointer.VmRedefineCallback vmCallback,
                                       Class<?>... requested) {
        Class<?>[] targets;
        ClassLoader originalLoader;
        ClassLoader targetLoader;
        Layout preparedLayout = null;
        boolean useVmRedefine = vmCallback != null;
        int vmTier = 0;
        try {
            if (useVmRedefine) {
                if (jvmti == null || !jvmti.hasExactClassReferences()) {
                    return result(Status.UNAVAILABLE, "Exact JNI class references are required for VM_RedefineClasses");
                }
                vmTier = jvmti.ensureVmRedefineBridge();
                if (vmTier <= 0) {
                    return result(Status.UNAVAILABLE, "Direct VM_RedefineClasses bridge is unavailable");
                }
            } else if (jvmti == null || !jvmti.hasExactClassReferences()
                    || !jvmti.isRetransformClassesSupported() || !jvmti.isTransformerHookInstalled()) {
                return result(Status.UNAVAILABLE, "Exact JNI retransformation and ClassFileLoadHook are required");
            }
            if (requested == null || requested.length == 0) {
                return result(Status.FAILED, "No classes were supplied");
            }
            targets = requested.clone();
            originalLoader = Thread.currentThread().getContextClassLoader();
            targetLoader = targets[0] == null ? originalLoader : targets[0].getClassLoader();
            boolean hiddenLike = false;
            for (Class<?> target : targets) {
                if (target == null || target.isArray() || target.isPrimitive()) {
                    return result(Status.UNMODIFIABLE, "Null, array and primitive classes cannot be retransformed");
                }
                // Read names before the window; hidden suffixes remain useful while another
                // coordinated caller temporarily clears Class.isHidden().
                String name = target.getName();
                hiddenLike |= target.isHidden() || name.contains("/0x") || name.contains("+0x");
                if (target.getClassLoader() != targetLoader) targetLoader = originalLoader;
            }
            if (hiddenLike) {
                if (Boolean.getBoolean("spore.transformer.disableUnsafeHiddenRetransform")) {
                    return result(Status.UNAVAILABLE, "Unsafe hidden retransformation is disabled by configuration");
                }
                preparedLayout = prepareLayout();
                if (!jvmti.canRepairHiddenClassSelfReferences()) {
                    return result(Status.UNAVAILABLE, "The JNI bridge does not provide hidden constant-pool repair");
                }
            }
            // Initialize the result and snapshot classes before any hidden flag is touched.
            Status.values();
            new Result(Status.SUBMITTED, null);
            new Flags(null, 0L, 0, false);
            HiddenRestoreFailure.class.getName();
            JVMTIPointerUtil.VmRedefineUnmodifiableException.class.getName();
        } catch (Throwable failure) {
            return new Result(Status.UNAVAILABLE, failure);
        }

        if (Thread.holdsLock(lock)) {
            return result(Status.FAILED, "Recursive retransformation from a transform callback is not supported");
        }
        synchronized (lock) {
            Flags flags = null;
            Status status = Status.FAILED;
            Throwable failure = null;
            try {
                int hiddenCount = 0;
                for (Class<?> target : targets) if (target.isHidden()) hiddenCount++;
                if (hiddenCount > 0 && targets.length != 1) {
                    status = Status.FAILED;
                    failure = new IllegalArgumentException("Hidden classes require an isolated single-class window");
                } else if (hiddenCount > 0 && targets[0].getPackageName().isEmpty()) {
                    // HotSpot 17 ClassFileParser/Reflection::verify_class_access dereferences a null
                    // ModuleEntry when redefining weak hidden classes defined in the unnamed package.
                    status = Status.UNMODIFIABLE;
                    failure = new UnsupportedOperationException("Unnamed-package hidden classes cannot be safely retransformed");
                } else if (hiddenCount > 0 && (preparedLayout == null || !preparedLayout.available())) {
                    status = Status.UNAVAILABLE;
                    failure = new UnsupportedOperationException(preparedLayout == null
                            ? "Hidden metadata was not prepared" : preparedLayout.reason());
                } else {
                    if (Thread.currentThread().getContextClassLoader() != targetLoader) {
                        Thread.currentThread().setContextClassLoader(targetLoader);
                    }
                    if (hiddenCount > 0) flags = openWindow(preparedLayout, targets[0]);
                    // Under zero-JVMTI tiers (Tier A / Tier B), avoid calling jvmti->IsModifiableClass;
                    // HotSpot's native RetransformClasses checks is_modifiable_class and returns error 79.
                    boolean modifiable = true;
                    if (!useVmRedefine || vmTier < 2) {
                        for (Class<?> target : targets) modifiable &= jvmti.isModifiableClass(target);
                    }
                    if (modifiable) {
                        if (useVmRedefine) {
                            if (flags == null) jvmti.retransformViaVmRedefine(targets, vmCallback);
                            else jvmti.retransformHiddenClassViaVmRedefine(
                                    targets[0], flags.klass(), preparedLayout.nativeLayout(), vmCallback);
                        } else {
                            if (flags == null) jvmti.retransformClasses(targets);
                            else jvmti.retransformHiddenClass(targets[0], flags.klass(), preparedLayout.nativeLayout());
                        }
                        status = Status.SUBMITTED;
                    } else {
                        status = Status.UNMODIFIABLE;
                    }
                }
            } catch (HiddenRestoreFailure restoration) {
                status = Status.RESTORE_FAILED;
                failure = restoration;
            } catch (JVMTIPointerUtil.VmRedefineUnmodifiableException unmodifiable) {
                status = Status.UNMODIFIABLE;
                failure = unmodifiable;
            } catch (UnsupportedOperationException unavailable) {
                status = Status.UNAVAILABLE;
                failure = unavailable;
            } catch (Throwable submittedFailure) {
                status = Status.FAILED;
                failure = submittedFailure;
            } finally {
                if (flags != null) {
                    try {
                        restoreWindow(preparedLayout, flags);
                    } catch (Throwable restoreFailure) {
                        failure = combine(failure, restoreFailure);
                        status = Status.RESTORE_FAILED;
                    }
                }
                try {
                    Thread thread = Thread.currentThread();
                    if (thread.getContextClassLoader() != originalLoader) thread.setContextClassLoader(originalLoader);
                    if (thread.getContextClassLoader() != originalLoader) {
                        throw new IllegalStateException("Context class loader was not restored");
                    }
                } catch (Throwable restoreFailure) {
                    failure = combine(failure, restoreFailure);
                    status = Status.RESTORE_FAILED;
                    // A transient denial should not leak this request's loader into
                    // the next bisection branch. A failed first restoration still
                    // prevents success, even if this final best effort succeeds.
                    try {
                        if (Thread.currentThread().getContextClassLoader() != originalLoader) {
                            Thread.currentThread().setContextClassLoader(originalLoader);
                        }
                    } catch (Throwable finalRestoreFailure) {
                        failure = combine(failure, finalRestoreFailure);
                    }
                }
            }
            return new Result(status, failure);
        }
    }

    private Flags openWindow(Layout prepared, Class<?> target) {
        Unsafe unsafe = prepared.unsafe();
        long klass = unsafe.getLong(target, prepared.classKlassOffset());
        if (klass < 65536L || (klass & 7L) != 0L) {
            throw new UnsupportedOperationException("The Class mirror has no expected aligned Klass pointer");
        }
        long address = klass + prepared.accessFlagsOffset();
        int original = unsafe.getIntVolatile(null, address);
        if ((original & HIDDEN) == 0 || !target.isHidden()) {
            throw new UnsupportedOperationException("The runtime hidden flag does not match Class.isHidden()");
        }
        if ((original & BEING_REDEFINED) != 0) {
            throw new IllegalStateException("A class redefinition is already active");
        }
        Flags flags = new Flags(target, klass, original, true);
        // Never erase BEING_REDEFINED. If a foreign actor changed the flags after
        // the snapshot, do not open the window using stale metadata.
        if (!unsafe.compareAndSwapInt(null, address, original, original & ~HIDDEN)) {
            throw new IllegalStateException("Class access flags changed before opening the hidden window");
        }
        try {
            if (target.isHidden()) throw new IllegalStateException("Hidden compatibility flag did not take effect");
        } catch (Throwable failure) {
            // The caller cannot own the snapshot until this method returns.
            try {
                restoreWindow(prepared, flags);
            } catch (Throwable restoration) {
                failure.addSuppressed(restoration);
                throw new HiddenRestoreFailure(failure);
            }
            throw failure;
        }
        return flags;
    }

    private void restoreWindow(Layout prepared, Flags flags) {
        Unsafe unsafe = prepared.unsafe();
        long address = flags.klass() + prepared.accessFlagsOffset();
        int expected = flags.original() & ~HIDDEN;
        boolean exact = unsafe.compareAndSwapInt(null, address, expected, flags.original());
        if (!exact) {
            // Do not overwrite unrelated state from an external agent. Restore
            // the hidden bit where possible, then report a failed restoration.
            for (int attempt = 0; attempt < 8; attempt++) {
                int current = unsafe.getIntVolatile(null, address);
                if ((current & HIDDEN) != 0 || unsafe.compareAndSwapInt(null, address, current, current | HIDDEN)) break;
            }
        }
        if (!exact || unsafe.getLong(flags.target(), prepared.classKlassOffset()) != flags.klass()
                || unsafe.getIntVolatile(null, address) != flags.original()
                || flags.target().isHidden() != flags.wasHidden()) {
            throw new IllegalStateException("Hidden class state could not be restored exactly");
        }
    }

    private Result result(Status status, String message) {
        return new Result(status, new IllegalStateException(message));
    }

    private Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    /** Resolves exported HotSpot metadata before any target's flags are changed. */
    private Layout prepareLayout() {
        Layout existing = layout;
        if (existing != null) return existing;
        synchronized (this) {
            if (layout != null) return layout;
            try {
                String vm = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT);
                String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
                if ((!vm.contains("hotspot") && !vm.contains("openjdk"))
                        || (!arch.equals("amd64") && !arch.equals("x86_64"))) {
                    throw new UnsupportedOperationException("HotSpot x64 metadata is required for hidden retransformation");
                }
                Unsafe unsafe = ClassUtil.getUnsafe();
                if (unsafe == null || unsafe.addressSize() != 8) {
                    throw new UnsupportedOperationException("64-bit Unsafe is unavailable");
                }
                NativeLibrary jvm = NativeLibrary.getInstance("jvm");
                Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMStructs").getPointer(0);
                long typeOffset = globalLong(jvm, "gHotSpotVMStructEntryTypeNameOffset");
                long nameOffset = globalLong(jvm, "gHotSpotVMStructEntryFieldNameOffset");
                long staticOffset = globalLong(jvm, "gHotSpotVMStructEntryIsStaticOffset");
                long offsetOffset = globalLong(jvm, "gHotSpotVMStructEntryOffsetOffset");
                long addressOffset = globalLong(jvm, "gHotSpotVMStructEntryAddressOffset");
                long stride = globalLong(jvm, "gHotSpotVMStructEntryArrayStride");
                if (table == null || stride < 32 || stride > 128
                        || Arrays.stream(new long[]{typeOffset, nameOffset, staticOffset, offsetOffset, addressOffset})
                        .anyMatch(offset -> offset < 0 || offset >= stride)) {
                    throw new UnsupportedOperationException("Unexpected HotSpot VMStruct table layout");
                }
                long mirrorKlass = -1, accessFlags = -1;
                Map<String, Long> offsets = new HashMap<>();
                for (int i = 0; i < 20000; i++) {
                    Pointer entry = table.share(i * stride);
                    Pointer typePointer = entry.getPointer(typeOffset);
                    Pointer namePointer = entry.getPointer(nameOffset);
                    if (typePointer == null || namePointer == null) break;
                    String type = typePointer.getString(0);
                    String name = namePointer.getString(0);
                    if (entry.getInt(staticOffset) == 0) offsets.put(type + "::" + name, entry.getLong(offsetOffset));
                    if (type.equals("java_lang_Class") && name.equals("_klass_offset")
                            && entry.getInt(staticOffset) != 0) {
                        Pointer address = entry.getPointer(addressOffset);
                        if (address != null) mirrorKlass = address.getInt(0);
                    } else if (type.equals("Klass") && name.equals("_access_flags")
                            && entry.getInt(staticOffset) == 0) {
                        accessFlags = entry.getLong(offsetOffset);
                    }
                }
                if (mirrorKlass < 8L || mirrorKlass > 256L || (mirrorKlass & 7L) != 0L
                        || accessFlags < 8L || accessFlags > 1024L || (accessFlags & 3L) != 0L) {
                    throw new UnsupportedOperationException("Unsupported Class/Klass offsets: "
                            + mirrorKlass + "/" + accessFlags);
                }
                for (Class<?> ordinary : new Class<?>[]{Object.class, String.class, HiddenRetransformCoordinator.class}) {
                    long klass = unsafe.getLong(ordinary, mirrorKlass);
                    if (ordinary.isHidden() || klass < 65536L || (klass & 7L) != 0
                            || (unsafe.getInt(klass + accessFlags) & HIDDEN) != 0) {
                        throw new UnsupportedOperationException("HotSpot Klass layout sanity check failed");
                    }
                }
                Class<?> hiddenProbe = createHiddenProbeClass();
                if (hiddenProbe == null || !hiddenProbe.isHidden()) {
                    throw new UnsupportedOperationException("Could not create hidden probe class to verify Klass offsets");
                }
                long hiddenKlass = unsafe.getLong(hiddenProbe, mirrorKlass);
                if (hiddenKlass < 65536L || (hiddenKlass & 7L) != 0L
                        || (unsafe.getInt(hiddenKlass + accessFlags) & HIDDEN) == 0) {
                    throw new UnsupportedOperationException("HotSpot hidden Klass offset verification failed: "
                            + mirrorKlass + "/" + accessFlags);
                }
                long[] nativeLayout = {
                        mirrorKlass, accessFlags, offset(offsets, "Klass::_name"),
                        offset(offsets, "InstanceKlass::_constants"), offset(offsets, "ConstantPool::_tags"),
                        offset(offsets, "ConstantPool::_resolved_klasses"), offset(offsets, "ConstantPool::_length"),
                        offset(offsets, "ConstantPool::_pool_holder"), typeSize(jvm, "ConstantPool"),
                        offset(offsets, "Array<u1>::_data"), offset(offsets, "Array<Klass*>::_length"),
                        offset(offsets, "Array<Klass*>::_data[0]"), offset(offsets, "Symbol::_length"),
                        offset(offsets, "Symbol::_body[0]")
                };
                layout = new Layout(unsafe, mirrorKlass, accessFlags, nativeLayout, null);
            } catch (Throwable failure) {
                // An unavailable metadata read may be transient. Keep it retryable.
                return new Layout(null, -1L, -1L, null, failure.toString());
            }
            return layout;
        }
    }

    private static Class<?> createHiddenProbeClass() {
        try {
            Runnable lambda = () -> { };
            Class<?> lambdaClass = lambda.getClass();
            if (lambdaClass.isHidden()) {
                return lambdaClass;
            }
        } catch (Throwable ignored) {
        }
        try {
            String probeName = HiddenRetransformCoordinator.class.getPackageName().replace('.', '/')
                    + "/HiddenOffsetProbe";
            ClassWriter writer = new ClassWriter(0);
            writer.visit(Opcodes.V17, Opcodes.ACC_FINAL, probeName, null, "java/lang/Object", null);
            writer.visitEnd();
            return MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), false).lookupClass();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private long globalLong(NativeLibrary jvm, String name) {
        return jvm.getGlobalVariableAddress(name).getLong(0);
    }

    private long offset(Map<String, Long> offsets, String field) {
        Long value = offsets.get(field);
        if (value == null || value < 0 || value > 8192) {
            throw new UnsupportedOperationException("HotSpot metadata field is unavailable: " + field);
        }
        return value;
    }

    private long typeSize(NativeLibrary jvm, String wanted) {
        Pointer table = jvm.getGlobalVariableAddress("gHotSpotVMTypes").getPointer(0);
        long nameOffset = globalLong(jvm, "gHotSpotVMTypeEntryTypeNameOffset");
        long sizeOffset = globalLong(jvm, "gHotSpotVMTypeEntrySizeOffset");
        long stride = globalLong(jvm, "gHotSpotVMTypeEntryArrayStride");
        if (table == null || stride < 24 || stride > 128 || nameOffset < 0 || nameOffset >= stride
                || sizeOffset < 0 || sizeOffset >= stride) {
            throw new UnsupportedOperationException("Unexpected HotSpot VMType table layout");
        }
        for (int i = 0; i < 20000; i++) {
            Pointer entry = table.share(i * stride);
            Pointer name = entry.getPointer(nameOffset);
            if (name == null) break;
            if (wanted.equals(name.getString(0))) {
                long size = entry.getLong(sizeOffset);
                if (size > 0 && size <= 8192 && (size & 7) == 0) return size;
                break;
            }
        }
        throw new UnsupportedOperationException("HotSpot metadata type size is unavailable: " + wanted);
    }

    private record Layout(Unsafe unsafe, long classKlassOffset, long accessFlagsOffset, long[] nativeLayout, String reason) {
        boolean available() { return unsafe != null && reason == null; }
    }

    private record Flags(Class<?> target, long klass, int original, boolean wasHidden) { }

    private static final class HiddenRestoreFailure extends IllegalStateException {
        HiddenRestoreFailure(Throwable cause) { super("Could not restore a partially opened hidden window", cause); }
    }
}
