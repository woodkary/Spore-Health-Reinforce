package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import sun.misc.Unsafe;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Detects suspicious native hooks along the {@code ClassLoader.defineClass0 ->
 * java.dll!Java_java_lang_ClassLoader_defineClass0 -> jvm.dll!JVM_LookupDefineClass}
 * path and enforces the fallback policy for {@link ClassUtil#deffineneHiddenClazz}.
 *
 * <p>Default policy (strict forwarding): whenever any external suspicious hook bit in
 * {@link #EXTERNAL_SUSPICIOUS_MASK} is observed, {@link #shouldFallbackToDefineClass0(String)}
 * abandons {@code JVM_LookupDefineClass} and forwards ALL hidden-class definitions (including
 * {@code com/Harbinger/Spore/*}) to {@code Unsafe.defineClass0} so Spore hidden classes never
 * depend on the {@code java.dll} IAT Clean Bypass Trampoline under hooked JVMs. Set
 * {@code -Dspore.hiddenFallback.strict=false} to explicitly opt back into Clean-Trampoline-first
 * Route-A behavior for protected prefixes.
 *
 * <p>Bootstrap discipline: this class MUST NEVER trigger {@code SporeNativeBridge},
 * {@code SporeNativeBridgeLoader}, {@code InstrumentationImplTransformUtil}, {@code BytecodeUtil},
 * or any hidden-class initializer. Before {@code sporeTransformerBridge.dll} is loaded in the
 * current ClassLoader, it performs a pure-Java Win64 PE disk-vs-memory integrity check using
 * {@link Unsafe} + JNA and reads the process-wide shared header
 * {@code Local\SporeJvmtiFilterMap_<pid>} read-only so another ClassLoader's installed
 * native filter (e.g. MC-BOOTSTRAP) is recognized without false positives. Once the
 * native bridge is loaded in this ClassLoader, it delegates to the native inspection
 * probe (which also verifies {@code ClassLoader.defineClass0}'s {@code RegisterNatives}
 * binding).
 */
public final class LookupDefineClassGuard {
    public static final String PROP_FORCE_FALLBACK = "spore.hiddenFallback.force";
    public static final String PROP_DISABLE_FALLBACK = "spore.hiddenFallback.disable";
    public static final String PROP_STRICT_FALLBACK = "spore.hiddenFallback.strict";

    // Diagnostic bitmask constants (kept identical to native jvmti_filter.c)
    public static final int BIT_PROBE_OK = 1 << 0;
    public static final int BIT_JVM_INLINE_HOOK = 1 << 1;
    public static final int BIT_JVM_EAT_HOOK = 1 << 2;
    public static final int BIT_JAVA_IAT_FOREIGN = 1 << 3;
    public static final int BIT_JAVA_WRAPPER_INLINE_HOOK = 1 << 4;
    public static final int BIT_SPORE_IAT_ACTIVE = 1 << 5;
    public static final int BIT_SPORE_DC0_ACTIVE = 1 << 6;
    public static final int BIT_PROBE_FAILED = 1 << 7;
    public static final int BIT_REGISTERNATIVES_FOREIGN = 1 << 8;

    public static final int EXTERNAL_SUSPICIOUS_MASK =
            BIT_JVM_INLINE_HOOK
                    | BIT_JVM_EAT_HOOK
                    | BIT_JAVA_IAT_FOREIGN
                    | BIT_JAVA_WRAPPER_INLINE_HOOK
                    | BIT_REGISTERNATIVES_FOREIGN;

    public static final int BYPASS_BROKEN_MASK =
            BIT_JAVA_IAT_FOREIGN
                    | BIT_JAVA_WRAPPER_INLINE_HOOK
                    | BIT_REGISTERNATIVES_FOREIGN;

    // Shared memory header ABI constants (must match SporeJvmtiFilterSharedHeader v3 in jvmti_filter.c)
    private static final long SHM_MAGIC = 0x53504F52454A564DL; // "SPOREJVM"
    private static final int SHM_VERSION = 3;
    private static final int SHM_HEADER_SIZE = 64;
    private static final long SHM_OFF_MAGIC = 0L;
    private static final long SHM_OFF_VERSION = 8L;
    private static final long SHM_OFF_IAT_HANDLER_LDC = 32L;
    private static final long SHM_OFF_CLEAN_LDC = 40L;
    private static final long SHM_OFF_DC0_HANDLER = 48L;
    private static final long SHM_OFF_DEFINE_FILTER_INSTALLED = 56L;

    private static final int FILE_MAP_READ = 0x0004;
    private static final int MEM_COMMIT = 0x1000;
    private static final int PAGE_EXECUTE = 0x10;
    private static final int PAGE_EXECUTE_READ = 0x20;
    private static final int PAGE_EXECUTE_READWRITE = 0x40;
    private static final int PAGE_EXECUTE_WRITECOPY = 0x80;
    private static final int PROLOGUE_SCAN_LEN = 48;
    private static final int IMAGE_DOS_SIGNATURE = 0x5A4D;
    private static final int IMAGE_NT_SIGNATURE = 0x00004550;
    private static final int IMAGE_FILE_MACHINE_AMD64 = 0x8664;
    private static final int IMAGE_NT_OPTIONAL_HDR64_MAGIC = 0x020B;
    private static final int IMAGE_REL_BASED_DIR64 = 10;

    // Shared pure-data prefix list (never triggers InstrumentationImplTransformUtil.<clinit>).
    private static final String[] DEFAULT_PROTECTED_PREFIXES = SporeProtectedPrefixes.copy();

    private static volatile String[] activeNativeFilterPrefixes = DEFAULT_PROTECTED_PREFIXES;
    private static volatile boolean jnaProbeUnavailable = false;
    private static volatile int lastLoggedSuspiciousFlags = 0;

    private LookupDefineClassGuard() {
    }

    /**
     * Records the normalized prefix snapshot installed into the native DefineClass filter
     * in this ClassLoader so Route-A prefix coverage checks match custom configurations too.
     */
    public static void updateActiveNativeFilterPrefixes(String[] normalizedPrefixes) {
        if (normalizedPrefixes == null || normalizedPrefixes.length == 0) {
            return;
        }
        String[] copy = new String[normalizedPrefixes.length];
        for (int i = 0; i < normalizedPrefixes.length; i++) {
            String p = normalizedPrefixes[i];
            copy[i] = p == null ? "" : p.replace('.', '/');
        }
        activeNativeFilterPrefixes = copy;
    }

    /**
     * Evaluates the fallback policy for a hidden-class definition request.
     *
     * <p>By default ({@code spore.hiddenFallback.strict} unset or not {@code "false"}), any
     * external suspicious hook along the {@code JVM_LookupDefineClass} chain immediately triggers
     * forwarding to {@code Unsafe.defineClass0} for all classes (including protected prefixes).
     * When {@code -Dspore.hiddenFallback.strict=false} is set explicitly, Route-A Clean Bypass
     * Trampoline priority is used for prefixes covered by the active native filter.
     *
     * @param internalClassName slash-separated {@code this_class} internal name parsed from bytecode
     *                          (may be {@code null} if parsing failed)
     * @return {@code true} if {@link ClassUtil#deffineneHiddenClazz} should abandon
     *         {@code JVM_LookupDefineClass} and define a remapped copy via {@code Unsafe.defineClass0}
     */
    public static boolean shouldFallbackToDefineClass0(String internalClassName) {
        if (Boolean.getBoolean(PROP_FORCE_FALLBACK)) {
            return true;
        }
        if (Boolean.getBoolean(PROP_DISABLE_FALLBACK)) {
            return false;
        }
        int flags = inspect();
        if ((flags & BIT_PROBE_OK) == 0) {
            return false;
        }
        if ((flags & EXTERNAL_SUSPICIOUS_MASK) == 0) {
            return false;
        }

        logSuspiciousOnce(flags);

        if (isStrictFallbackEnabled()) {
            return true;
        }

        // Explicit opt-out (-Dspore.hiddenFallback.strict=false) -> legacy Route A:
        // If java.dll's IAT was overwritten by a foreign actor, java.dll's defineClass0 wrapper
        // itself was inline-hooked, or ClassLoader.defineClass0 was hijacked via RegisterNatives,
        // Spore's IAT trampoline cannot protect the call -> must fall back.
        if ((flags & BYPASS_BROKEN_MASK) != 0) {
            return true;
        }
        // If Spore's native IAT + Clean Bypass Trampoline is not currently active (e.g., cold-start
        // bootstrap window or filter installation failed), fall back immediately.
        if ((flags & BIT_SPORE_IAT_ACTIVE) == 0) {
            return true;
        }
        // Spore's Clean Bypass Trampoline is active and intact: genuine hidden classes are safe
        // for classes covered by the native filter's protected prefix snapshot, while non-protected
        // classes (such as dynamically generated net/minecraft/... wrappers) must fall back so they
        // do not pass through the external hook via orig_lookup_define.
        return !isProtectedByNativeDefineClassFilter(internalClassName);
    }

    private static boolean isStrictFallbackEnabled() {
        String prop = System.getProperty(PROP_STRICT_FALLBACK);
        if (prop == null) {
            return true;
        }
        return !"false".equalsIgnoreCase(prop.trim());
    }

    /**
     * Runs the live {@code JVM_LookupDefineClass} / {@code ClassLoader.defineClass0} integrity probe.
     * Prefers the native bridge if already loaded in this ClassLoader; otherwise runs the
     * pure-Java Win64 PE + memory probe without triggering {@code SporeNativeBridge}.
     */
    public static int inspect() {
        try {
            if (JVMTIPointerUtil.isNativeBridgeLoadedFast()) {
                int nativeFlags = JVMTIPointerUtil.inspectNativeLookupDefineClassHookIfLoaded();
                if ((nativeFlags & BIT_PROBE_OK) != 0) {
                    return nativeFlags;
                }
            }
        } catch (Throwable ignored) {
            // Fall through to pure-Java probe.
        }
        return inspectPureJava();
    }

    /**
     * Explicitly runs the pure-Java Win64 PE disk-vs-memory probe (exposed for diagnostics and tests).
     * Isolates all optional JNA types inside {@link JnaPureJavaProbe} so environments without JNA on
     * the classpath cleanly degrade to {@link #BIT_PROBE_FAILED} without {@link NoClassDefFoundError}.
     */
    public static int inspectPureJava() {
        if (jnaProbeUnavailable) {
            return BIT_PROBE_FAILED;
        }
        try {
            return JnaPureJavaProbe.inspect();
        } catch (NoClassDefFoundError | UnsatisfiedLinkError missing) {
            jnaProbeUnavailable = true;
            return BIT_PROBE_FAILED;
        } catch (Throwable ignored) {
            return BIT_PROBE_FAILED;
        }
    }

    public static boolean isProtectedByNativeDefineClassFilter(String internalClassName) {
        if (internalClassName == null || internalClassName.isEmpty()) {
            return false;
        }
        String normalized = internalClassName.replace('.', '/');
        String[] prefixes = activeNativeFilterPrefixes;
        for (String prefix : prefixes) {
            if (prefix != null && !prefix.isEmpty() && normalized.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public static String describeFlags(int flags) {
        StringBuilder sb = new StringBuilder();
        appendFlag(sb, flags, BIT_PROBE_OK, "PROBE_OK");
        appendFlag(sb, flags, BIT_JVM_INLINE_HOOK, "JVM_INLINE_HOOK");
        appendFlag(sb, flags, BIT_JVM_EAT_HOOK, "JVM_EAT_HOOK");
        appendFlag(sb, flags, BIT_JAVA_IAT_FOREIGN, "JAVA_IAT_FOREIGN");
        appendFlag(sb, flags, BIT_JAVA_WRAPPER_INLINE_HOOK, "JAVA_WRAPPER_INLINE_HOOK");
        appendFlag(sb, flags, BIT_SPORE_IAT_ACTIVE, "SPORE_IAT_ACTIVE");
        appendFlag(sb, flags, BIT_SPORE_DC0_ACTIVE, "SPORE_DC0_ACTIVE");
        appendFlag(sb, flags, BIT_PROBE_FAILED, "PROBE_FAILED");
        appendFlag(sb, flags, BIT_REGISTERNATIVES_FOREIGN, "REGISTERNATIVES_FOREIGN");
        return sb.length() == 0 ? "NONE(0x0)" : sb.toString();
    }

    private static void appendFlag(StringBuilder sb, int flags, int bit, String name) {
        if ((flags & bit) != 0) {
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(name);
        }
    }

    private static void logSuspiciousOnce(int flags) {
        int masked = flags & (EXTERNAL_SUSPICIOUS_MASK | BIT_SPORE_IAT_ACTIVE);
        if (masked != lastLoggedSuspiciousFlags) {
            lastLoggedSuspiciousFlags = masked;
            try {
                LogUtil.logf("LookupDefineClassGuard detected suspicious state: %s (0x%x)",
                        describeFlags(flags), flags);
            } catch (Throwable ignored) {
                // Logging must never prevent fallback forwarding (e.g. before Log4j2 is available).
            }
        }
    }

    private static boolean matchesMemoryBytes(Unsafe unsafe, long address, byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            if (unsafe.getByte(address + i) != expected[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Lazy inner holder isolating all optional JNA references so {@link LookupDefineClassGuard}
     * loads and runs cleanly even when JNA is absent from the classpath.
     */
    private static final class JnaPureJavaProbe {
        private static volatile int javaBaselineState = 0; // 0 = uninit, 1 = ready, -1 = unavailable
        private static volatile JavaPeBaseline javaBaseline;
        private static final Object JAVA_BASELINE_LOCK = new Object();

        private static volatile long cachedShmViewAddr = 0L;
        @SuppressWarnings("unused")
        private static volatile com.sun.jna.Pointer cachedShmHandle = null;
        private static final Object SHM_LOCK = new Object();

        private JnaPureJavaProbe() {
        }

        static int inspect() {
            JavaPeBaseline b = ensureJavaPeBaseline();
            if (b == null) {
                return BIT_PROBE_FAILED;
            }
            Unsafe unsafe = ClassUtil.getUnsafe();
            if (unsafe == null) {
                return BIT_PROBE_FAILED;
            }

            int flags = BIT_PROBE_OK;

            // Read process-wide Spore shared header (read-only) if present.
            boolean sporeFilterInstalled = false;
            long sporeIatHandler = 0L;
            long sporeCleanLdc = 0L;
            long sporeDc0Handler = 0L;
            long shmAddr = ensureSharedHeaderMapped(b.kernel32);
            if (shmAddr != 0L) {
                long magic = unsafe.getLongVolatile(null, shmAddr + SHM_OFF_MAGIC);
                int version = unsafe.getIntVolatile(null, shmAddr + SHM_OFF_VERSION);
                if (magic == SHM_MAGIC && version == SHM_VERSION) {
                    sporeFilterInstalled = unsafe.getIntVolatile(null, shmAddr + SHM_OFF_DEFINE_FILTER_INSTALLED) != 0;
                    sporeIatHandler = unsafe.getLongVolatile(null, shmAddr + SHM_OFF_IAT_HANDLER_LDC);
                    sporeCleanLdc = unsafe.getLongVolatile(null, shmAddr + SHM_OFF_CLEAN_LDC);
                    sporeDc0Handler = unsafe.getLongVolatile(null, shmAddr + SHM_OFF_DC0_HANDLER);
                }
            }
            if (sporeDc0Handler != 0L) {
                flags |= BIT_SPORE_DC0_ACTIVE;
            }

            // 1. Compare live jvm.dll!JVM_LookupDefineClass prologue against relocated disk bytes.
            if (!matchesMemoryBytes(unsafe, b.vaLdc, b.diskLdc)) {
                flags |= BIT_JVM_INLINE_HOOK;
            }

            // 2. Compare jvm.dll EAT entry (GetProcAddress) against disk-derived VA.
            try {
                com.sun.jna.Pointer eatPtr = b.kernel32.GetProcAddress(b.hJvm, "JVM_LookupDefineClass");
                long eatAddr = com.sun.jna.Pointer.nativeValue(eatPtr);
                if (eatAddr == 0L || eatAddr != b.vaLdc) {
                    flags |= BIT_JVM_EAT_HOOK;
                }
            } catch (Throwable t) {
                flags |= BIT_JVM_EAT_HOOK;
            }

            // 3. Inspect java.dll's IAT slot for JVM_LookupDefineClass.
            long iatTarget = unsafe.getLongVolatile(null, b.slotLdc);
            if (sporeFilterInstalled
                    && sporeIatHandler != 0L
                    && sporeCleanLdc != 0L
                    && iatTarget == sporeIatHandler
                    && isExecutableAddress(b.kernel32, sporeCleanLdc)) {
                flags |= BIT_SPORE_IAT_ACTIVE;
            } else if (iatTarget != b.vaLdc) {
                flags |= BIT_JAVA_IAT_FOREIGN;
            }

            // 4. Compare live java.dll!Java_java_lang_ClassLoader_defineClass0 prologue against disk bytes.
            if (!matchesMemoryBytes(unsafe, b.vaJavaDc0, b.diskJavaDc0)) {
                flags |= BIT_JAVA_WRAPPER_INLINE_HOOK;
            }

            return flags;
        }

        private static boolean isExecutableAddress(Kernel32Ext kernel32, long address) {
            if (address <= 0x10000L) {
                return false;
            }
            try {
                com.sun.jna.Memory mbi = new com.sun.jna.Memory(48L);
                long res = kernel32.VirtualQuery(new com.sun.jna.Pointer(address), mbi, 48L);
                if (res < 48L) {
                    return false;
                }
                int state = mbi.getInt(32L);
                int protect = mbi.getInt(36L) & 0xFF;
                return state == MEM_COMMIT
                        && (protect == PAGE_EXECUTE
                        || protect == PAGE_EXECUTE_READ
                        || protect == PAGE_EXECUTE_READWRITE
                        || protect == PAGE_EXECUTE_WRITECOPY);
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static long ensureSharedHeaderMapped(Kernel32Ext kernel32) {
            long existing = cachedShmViewAddr;
            if (existing != 0L) {
                return existing;
            }
            synchronized (SHM_LOCK) {
                if (cachedShmViewAddr != 0L) {
                    return cachedShmViewAddr;
                }
                try {
                    int pid = kernel32.GetCurrentProcessId();
                    String mapName = "Local\\SporeJvmtiFilterMap_" + Integer.toUnsignedString(pid);
                    com.sun.jna.Pointer hMap = kernel32.OpenFileMappingA(FILE_MAP_READ, false, mapName);
                    if (hMap == null || com.sun.jna.Pointer.nativeValue(hMap) == 0L) {
                        return 0L;
                    }
                    com.sun.jna.Pointer view = kernel32.MapViewOfFile(hMap, FILE_MAP_READ, 0, 0, SHM_HEADER_SIZE);
                    if (view == null || com.sun.jna.Pointer.nativeValue(view) == 0L) {
                        kernel32.CloseHandle(hMap);
                        return 0L;
                    }
                    cachedShmHandle = hMap;
                    cachedShmViewAddr = com.sun.jna.Pointer.nativeValue(view);
                    return cachedShmViewAddr;
                } catch (Throwable ignored) {
                    return 0L;
                }
            }
        }

        private static JavaPeBaseline ensureJavaPeBaseline() {
            int state = javaBaselineState;
            if (state == 1) {
                return javaBaseline;
            }
            if (state < 0) {
                return null;
            }
            synchronized (JAVA_BASELINE_LOCK) {
                if (javaBaselineState == 1) {
                    return javaBaseline;
                }
                if (javaBaselineState < 0) {
                    return null;
                }
                JavaPeBaseline built = buildJavaPeBaseline();
                if (built != null) {
                    javaBaseline = built;
                    javaBaselineState = 1;
                    return built;
                }
                javaBaselineState = -1;
                return null;
            }
        }

        private static JavaPeBaseline buildJavaPeBaseline() {
            try {
                String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                if (!os.contains("win")) {
                    return null;
                }
                Unsafe unsafe = ClassUtil.getUnsafe();
                if (unsafe == null || unsafe.addressSize() != 8) {
                    return null;
                }
                Kernel32Ext kernel32 = com.sun.jna.Native.load("kernel32", Kernel32Ext.class);
                com.sun.jna.Pointer hJvm = kernel32.GetModuleHandleA("jvm.dll");
                com.sun.jna.Pointer hJava = kernel32.GetModuleHandleA("java.dll");
                long jvmBase = com.sun.jna.Pointer.nativeValue(hJvm);
                long javaBase = com.sun.jna.Pointer.nativeValue(hJava);
                if (jvmBase == 0L || javaBase == 0L) {
                    return null;
                }
                String jvmPath = getModulePath(kernel32, hJvm);
                String javaPath = getModulePath(kernel32, hJava);
                if (jvmPath == null || javaPath == null) {
                    return null;
                }

                ExportPrologue jvmLdc = readDiskExportPrologue(jvmPath, jvmBase, "JVM_LookupDefineClass");
                if (jvmLdc == null) {
                    return null;
                }
                JavaDllInfo javaInfo = readDiskJavaDllInfo(javaPath, javaBase);
                if (javaInfo == null) {
                    return null;
                }
                return new JavaPeBaseline(
                        kernel32,
                        hJvm,
                        hJava,
                        jvmLdc.va,
                        jvmLdc.prologueBytes,
                        javaInfo.vaJavaDc0,
                        javaInfo.diskJavaDc0,
                        javaInfo.slotLdc
                );
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static String getModulePath(Kernel32Ext kernel32, com.sun.jna.Pointer hMod) {
            char[] buf = new char[1024];
            int len = kernel32.GetModuleFileNameW(hMod, buf, buf.length);
            if (len <= 0 || len >= buf.length) {
                return null;
            }
            return new String(buf, 0, len);
        }

        private static final class JavaPeBaseline {
            final Kernel32Ext kernel32;
            final com.sun.jna.Pointer hJvm;
            final com.sun.jna.Pointer hJava;
            final long vaLdc;
            final byte[] diskLdc;
            final long vaJavaDc0;
            final byte[] diskJavaDc0;
            final long slotLdc;

            JavaPeBaseline(Kernel32Ext kernel32,
                           com.sun.jna.Pointer hJvm,
                           com.sun.jna.Pointer hJava,
                           long vaLdc,
                           byte[] diskLdc,
                           long vaJavaDc0,
                           byte[] diskJavaDc0,
                           long slotLdc) {
                this.kernel32 = kernel32;
                this.hJvm = hJvm;
                this.hJava = hJava;
                this.vaLdc = vaLdc;
                this.diskLdc = diskLdc;
                this.vaJavaDc0 = vaJavaDc0;
                this.diskJavaDc0 = diskJavaDc0;
                this.slotLdc = slotLdc;
            }
        }

        private interface Kernel32Ext extends com.sun.jna.win32.StdCallLibrary {
            com.sun.jna.Pointer GetModuleHandleA(String lpModuleName);

            int GetModuleFileNameW(com.sun.jna.Pointer hModule, char[] lpFilename, int nSize);

            com.sun.jna.Pointer GetProcAddress(com.sun.jna.Pointer hModule, String lpProcName);

            int GetCurrentProcessId();

            com.sun.jna.Pointer OpenFileMappingA(int dwDesiredAccess, boolean bInheritHandle, String lpName);

            com.sun.jna.Pointer MapViewOfFile(com.sun.jna.Pointer hFileMappingObject,
                                              int dwDesiredAccess,
                                              int dwFileOffsetHigh,
                                              int dwFileOffsetLow,
                                              long dwNumberOfBytesToMap);

            boolean UnmapViewOfFile(com.sun.jna.Pointer lpBaseAddress);

            boolean CloseHandle(com.sun.jna.Pointer hObject);

            long VirtualQuery(com.sun.jna.Pointer lpAddress, com.sun.jna.Pointer lpBuffer, long dwLength);
        }
    }

    // -------------------------------------------------------------------------
    // Minimal Win64 PE Disk Parser (Headers + Exports + Imports + .reloc DIR64)
    // -------------------------------------------------------------------------

    private static ExportPrologue readDiskExportPrologue(String path, long moduleBase, String exportName)
            throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(path, "r")) {
            PeImage pe = PeImage.parse(raf);
            if (pe == null) {
                return null;
            }
            long rva = pe.findExportRva(raf, exportName);
            if (rva <= 0L || rva + PROLOGUE_SCAN_LEN > pe.sizeOfImage) {
                return null;
            }
            byte[] prologue = pe.readRelocatedBytes(raf, moduleBase, rva, PROLOGUE_SCAN_LEN);
            if (prologue == null) {
                return null;
            }
            return new ExportPrologue(moduleBase + rva, prologue);
        }
    }

    private static JavaDllInfo readDiskJavaDllInfo(String path, long javaBase) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(path, "r")) {
            PeImage pe = PeImage.parse(raf);
            if (pe == null) {
                return null;
            }
            long rvaDc0 = pe.findExportRva(raf, "Java_java_lang_ClassLoader_defineClass0");
            if (rvaDc0 <= 0L || rvaDc0 + PROLOGUE_SCAN_LEN > pe.sizeOfImage) {
                return null;
            }
            byte[] diskDc0 = pe.readRelocatedBytes(raf, javaBase, rvaDc0, PROLOGUE_SCAN_LEN);
            if (diskDc0 == null) {
                return null;
            }
            long iatRva = pe.findImportIatRva(raf, "jvm.dll", "JVM_LookupDefineClass");
            if (iatRva <= 0L || iatRva + 8L > pe.sizeOfImage) {
                return null;
            }
            return new JavaDllInfo(javaBase + rvaDc0, diskDc0, javaBase + iatRva);
        }
    }

    private static final class PeSection {
        final long virtualAddress;
        final long virtualSize;
        final long rawOffset;
        final long rawSize;

        PeSection(long virtualAddress, long virtualSize, long rawOffset, long rawSize) {
            this.virtualAddress = virtualAddress;
            this.virtualSize = virtualSize;
            this.rawOffset = rawOffset;
            this.rawSize = rawSize;
        }
    }

    private static final class PeImage {
        final long fileLength;
        final long imageBase;
        final long sizeOfImage;
        final long exportDirRva;
        final long exportDirSize;
        final long importDirRva;
        final long importDirSize;
        final long relocDirRva;
        final long relocDirSize;
        final PeSection[] sections;

        private PeImage(long fileLength,
                        long imageBase,
                        long sizeOfImage,
                        long exportDirRva,
                        long exportDirSize,
                        long importDirRva,
                        long importDirSize,
                        long relocDirRva,
                        long relocDirSize,
                        PeSection[] sections) {
            this.fileLength = fileLength;
            this.imageBase = imageBase;
            this.sizeOfImage = sizeOfImage;
            this.exportDirRva = exportDirRva;
            this.exportDirSize = exportDirSize;
            this.importDirRva = importDirRva;
            this.importDirSize = importDirSize;
            this.relocDirRva = relocDirRva;
            this.relocDirSize = relocDirSize;
            this.sections = sections;
        }

        static PeImage parse(RandomAccessFile raf) throws IOException {
            long fileLen = raf.length();
            if (fileLen < 0x100L) {
                return null;
            }
            byte[] dos = readExact(raf, 0L, 64);
            if (u16(dos, 0) != IMAGE_DOS_SIGNATURE) {
                return null;
            }
            long eLfanew = u32(dos, 60);
            if (eLfanew < 64L || eLfanew + 264L > fileLen) {
                return null;
            }
            byte[] nt = readExact(raf, eLfanew, 264);
            if (u32(nt, 0) != IMAGE_NT_SIGNATURE) {
                return null;
            }
            int machine = u16(nt, 4);
            int numSections = u16(nt, 6);
            int sizeOfOpt = u16(nt, 20);
            if (machine != IMAGE_FILE_MACHINE_AMD64
                    || numSections <= 0 || numSections > 128
                    || sizeOfOpt < 240) {
                return null;
            }
            int optOff = 24;
            if (u16(nt, optOff) != IMAGE_NT_OPTIONAL_HDR64_MAGIC) {
                return null;
            }
            long imageBase = i64(nt, optOff + 24);
            long sizeOfImage = u32(nt, optOff + 56);
            long numRvaAndSizes = u32(nt, optOff + 108);
            int ddBase = optOff + 112;
            long exportRva = numRvaAndSizes > 0 ? u32(nt, ddBase) : 0L;
            long exportSize = numRvaAndSizes > 0 ? u32(nt, ddBase + 4) : 0L;
            long importRva = numRvaAndSizes > 1 ? u32(nt, ddBase + 8) : 0L;
            long importSize = numRvaAndSizes > 1 ? u32(nt, ddBase + 12) : 0L;
            long relocRva = numRvaAndSizes > 5 ? u32(nt, ddBase + 40) : 0L;
            long relocSize = numRvaAndSizes > 5 ? u32(nt, ddBase + 44) : 0L;

            long secTableOff = eLfanew + 24L + sizeOfOpt;
            if (secTableOff + (long) numSections * 40L > fileLen) {
                return null;
            }
            byte[] secBytes = readExact(raf, secTableOff, numSections * 40);
            PeSection[] sections = new PeSection[numSections];
            for (int i = 0; i < numSections; i++) {
                int base = i * 40;
                long vSize = u32(secBytes, base + 8);
                long vAddr = u32(secBytes, base + 12);
                long rawSize = u32(secBytes, base + 16);
                long rawOff = u32(secBytes, base + 20);
                sections[i] = new PeSection(vAddr, vSize, rawOff, rawSize);
            }
            return new PeImage(
                    fileLen, imageBase, sizeOfImage,
                    exportRva, exportSize,
                    importRva, importSize,
                    relocRva, relocSize,
                    sections
            );
        }

        long rvaToFileOffset(long rva, long length) {
            if (rva < 0L || length < 0L) {
                return -1L;
            }
            for (PeSection s : sections) {
                long span = Math.max(s.virtualSize, s.rawSize);
                if (rva >= s.virtualAddress && rva + length <= s.virtualAddress + span) {
                    long delta = rva - s.virtualAddress;
                    if (delta + length <= s.rawSize) {
                        long foff = s.rawOffset + delta;
                        if (foff >= 0L && foff + length <= fileLength) {
                            return foff;
                        }
                    }
                    return -1L;
                }
            }
            return -1L;
        }

        long findExportRva(RandomAccessFile raf, String targetName) throws IOException {
            if (exportDirRva == 0L || exportDirSize < 40L) {
                return -1L;
            }
            long dirOff = rvaToFileOffset(exportDirRva, 40L);
            if (dirOff < 0L) {
                return -1L;
            }
            byte[] dir = readExact(raf, dirOff, 40);
            long numFunctions = u32(dir, 20);
            long numNames = u32(dir, 24);
            long funcsRva = u32(dir, 28);
            long namesRva = u32(dir, 32);
            long ordsRva = u32(dir, 36);
            if (numNames == 0L || numNames > 200_000L || numFunctions == 0L || numFunctions > 200_000L) {
                return -1L;
            }
            long namesOff = rvaToFileOffset(namesRva, numNames * 4L);
            long ordsOff = rvaToFileOffset(ordsRva, numNames * 2L);
            long funcsOff = rvaToFileOffset(funcsRva, numFunctions * 4L);
            if (namesOff < 0L || ordsOff < 0L || funcsOff < 0L) {
                return -1L;
            }
            byte[] namesTable = readExact(raf, namesOff, (int) (numNames * 4L));

            // PE export name table is lexicographically sorted -> binary search.
            int lo = 0;
            int hi = (int) numNames - 1;
            int matchedIndex = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long nameRva = u32(namesTable, mid * 4);
                String name = readAsciiAtRva(raf, nameRva, 128);
                if (name == null) {
                    break;
                }
                int cmp = name.compareTo(targetName);
                if (cmp == 0) {
                    matchedIndex = mid;
                    break;
                } else if (cmp < 0) {
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            // Fallback linear scan if export table is unexpectedly unsorted.
            if (matchedIndex < 0) {
                for (int i = 0; i < (int) numNames; i++) {
                    long nameRva = u32(namesTable, i * 4);
                    String name = readAsciiAtRva(raf, nameRva, 128);
                    if (targetName.equals(name)) {
                        matchedIndex = i;
                        break;
                    }
                }
            }
            if (matchedIndex < 0) {
                return -1L;
            }

            byte[] ordBytes = readExact(raf, ordsOff + matchedIndex * 2L, 2);
            int ordinal = u16(ordBytes, 0);
            if (ordinal < 0 || ordinal >= numFunctions) {
                return -1L;
            }
            byte[] funcBytes = readExact(raf, funcsOff + ordinal * 4L, 4);
            long funcRva = u32(funcBytes, 0);
            // Reject forwarded exports (RVA inside export directory).
            if (funcRva >= exportDirRva && funcRva < exportDirRva + exportDirSize) {
                return -1L;
            }
            return funcRva;
        }

        long findImportIatRva(RandomAccessFile raf, String targetDll, String targetFunction) throws IOException {
            if (importDirRva == 0L || importDirSize < 20L) {
                return -1L;
            }
            long matchedSlotRva = -1L;
            int hits = 0;
            for (int descIdx = 0; descIdx < 256; descIdx++) {
                long descRva = importDirRva + descIdx * 20L;
                if (descRva + 20L > importDirRva + importDirSize) {
                    break;
                }
                long descOff = rvaToFileOffset(descRva, 20L);
                if (descOff < 0L) {
                    return -1L;
                }
                byte[] desc = readExact(raf, descOff, 20);
                long origFirstThunk = u32(desc, 0);
                long nameRva = u32(desc, 12);
                long firstThunk = u32(desc, 16);
                if (origFirstThunk == 0L && nameRva == 0L && firstThunk == 0L) {
                    break;
                }
                if (nameRva == 0L || firstThunk == 0L) {
                    continue;
                }
                String dllName = readAsciiAtRva(raf, nameRva, 128);
                if (dllName == null || !dllName.equalsIgnoreCase(targetDll)) {
                    continue;
                }
                long lookupRva = origFirstThunk != 0L ? origFirstThunk : firstThunk;
                for (int idx = 0; idx < 4096; idx++) {
                    long thunkOff = rvaToFileOffset(lookupRva + idx * 8L, 8L);
                    if (thunkOff < 0L) {
                        return -1L;
                    }
                    long entry = i64(readExact(raf, thunkOff, 8), 0);
                    if (entry == 0L) {
                        break;
                    }
                    if (entry < 0L) {
                        // IMAGE_ORDINAL_FLAG64
                        continue;
                    }
                    String fnName = readAsciiAtRva(raf, entry + 2L, 128);
                    if (targetFunction.equals(fnName)) {
                        matchedSlotRva = firstThunk + idx * 8L;
                        hits++;
                    }
                }
            }
            return hits == 1 ? matchedSlotRva : -1L;
        }

        byte[] readRelocatedBytes(RandomAccessFile raf, long moduleBase, long targetRva, int len) throws IOException {
            // Read up to 8 bytes of padding on each side when available so boundary-straddling
            // DIR64 relocations can be applied cleanly.
            int padLeft = (int) Math.min(8L, targetRva);
            long paddedRva = targetRva - padLeft;
            int paddedLen = padLeft + len + 8;
            long foff = rvaToFileOffset(paddedRva, paddedLen);
            if (foff < 0L) {
                padLeft = 0;
                paddedRva = targetRva;
                paddedLen = len;
                foff = rvaToFileOffset(paddedRva, paddedLen);
                if (foff < 0L) {
                    return null;
                }
            }
            byte[] buf = readExact(raf, foff, paddedLen);
            long imageDelta = moduleBase - imageBase;
            if (imageDelta != 0L && relocDirRva != 0L && relocDirSize >= 8L) {
                long relocOff = rvaToFileOffset(relocDirRva, relocDirSize);
                if (relocOff < 0L) {
                    return null;
                }
                long endRva = relocDirRva + relocDirSize;
                long cursor = relocDirRva;
                while (cursor + 8L <= endRva) {
                    long blkOff = rvaToFileOffset(cursor, 8L);
                    if (blkOff < 0L) {
                        return null;
                    }
                    byte[] hdr = readExact(raf, blkOff, 8);
                    long pageRva = u32(hdr, 0);
                    long blkSize = u32(hdr, 4);
                    if (blkSize < 8L || cursor + blkSize > endRva) {
                        return null;
                    }
                    if (pageRva + 0x1000L + 8L >= paddedRva && pageRva <= paddedRva + paddedLen) {
                        int entryCount = (int) ((blkSize - 8L) / 2L);
                        long entriesOff = rvaToFileOffset(cursor + 8L, entryCount * 2L);
                        if (entriesOff < 0L) {
                            return null;
                        }
                        byte[] entries = readExact(raf, entriesOff, entryCount * 2);
                        for (int i = 0; i < entryCount; i++) {
                            int item = u16(entries, i * 2);
                            int type = item >>> 12;
                            int off = item & 0x0FFF;
                            if (type == 0) {
                                continue;
                            }
                            long relocTargetRva = pageRva + off;
                            boolean overlapsTarget = relocTargetRva + 8L > targetRva && relocTargetRva < targetRva + len;
                            if (!overlapsTarget) {
                                continue;
                            }
                            if (type != IMAGE_REL_BASED_DIR64) {
                                return null;
                            }
                            long bufIdxLong = relocTargetRva - paddedRva;
                            if (bufIdxLong < 0L || bufIdxLong + 8L > buf.length) {
                                return null;
                            }
                            int bufIdx = (int) bufIdxLong;
                            long val = i64(buf, bufIdx) + imageDelta;
                            putI64(buf, bufIdx, val);
                        }
                    }
                    cursor += blkSize;
                }
            }
            return Arrays.copyOfRange(buf, padLeft, padLeft + len);
        }

        private String readAsciiAtRva(RandomAccessFile raf, long rva, int maxLen) throws IOException {
            long foff = rvaToFileOffset(rva, 1L);
            if (foff < 0L) {
                return null;
            }
            int avail = (int) Math.min(maxLen, fileLength - foff);
            if (avail <= 0) {
                return null;
            }
            byte[] tmp = readExact(raf, foff, avail);
            int end = 0;
            while (end < tmp.length && tmp[end] != 0) {
                end++;
            }
            if (end == tmp.length) {
                return null;
            }
            return new String(tmp, 0, end, StandardCharsets.US_ASCII);
        }

        private static byte[] readExact(RandomAccessFile raf, long offset, int length) throws IOException {
            byte[] buf = new byte[length];
            raf.seek(offset);
            raf.readFully(buf);
            return buf;
        }

        private static int u16(byte[] b, int o) {
            return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
        }

        private static long u32(byte[] b, int o) {
            return (b[o] & 0xFFL)
                    | ((b[o + 1] & 0xFFL) << 8)
                    | ((b[o + 2] & 0xFFL) << 16)
                    | ((b[o + 3] & 0xFFL) << 24);
        }

        private static long i64(byte[] b, int o) {
            return (b[o] & 0xFFL)
                    | ((b[o + 1] & 0xFFL) << 8)
                    | ((b[o + 2] & 0xFFL) << 16)
                    | ((b[o + 3] & 0xFFL) << 24)
                    | ((b[o + 4] & 0xFFL) << 32)
                    | ((b[o + 5] & 0xFFL) << 40)
                    | ((b[o + 6] & 0xFFL) << 48)
                    | ((b[o + 7] & 0xFFL) << 56);
        }

        private static void putI64(byte[] b, int o, long v) {
            b[o] = (byte) v;
            b[o + 1] = (byte) (v >>> 8);
            b[o + 2] = (byte) (v >>> 16);
            b[o + 3] = (byte) (v >>> 24);
            b[o + 4] = (byte) (v >>> 32);
            b[o + 5] = (byte) (v >>> 40);
            b[o + 6] = (byte) (v >>> 48);
            b[o + 7] = (byte) (v >>> 56);
        }
    }

    private static final class ExportPrologue {
        final long va;
        final byte[] prologueBytes;

        ExportPrologue(long va, byte[] prologueBytes) {
            this.va = va;
            this.prologueBytes = prologueBytes;
        }
    }

    private static final class JavaDllInfo {
        final long vaJavaDc0;
        final byte[] diskJavaDc0;
        final long slotLdc;

        JavaDllInfo(long vaJavaDc0, byte[] diskJavaDc0, long slotLdc) {
            this.vaJavaDc0 = vaJavaDc0;
            this.diskJavaDc0 = diskJavaDc0;
            this.slotLdc = slotLdc;
        }
    }
}
