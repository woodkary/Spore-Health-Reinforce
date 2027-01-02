/*
 * Native JVMTI per-class bytecode filter for 64-bit Windows HotSpot JDK 17.
 *
 * - Shares a single process-wide state block across multiple temporary DLL
 *   copies loaded by distinct ClassLoaders (Boot/Service vs Game layer) via
 *   Local\SporeJvmtiFilterMux_<pid> and Local\SporeJvmtiFilterMap_<pid>.
 * - Dynamically probes JvmtiEnvBase offsets (magic, next, ClassFileLoadHook)
 *   and jvm.dll's _head_environment without hardcoded HotSpot offsets.
 * - Fails closed without modifying memory if any probe invariant fails.
 * - Enforces strict lock discipline: SRWLOCK is NEVER held across any JVMTI,
 *   JNI, or external callback invocation.
 */

#include "com_Harbinger_Spore_Core_agents_JVMTIPointerUtil.h"
#include "spore_jvmti_filter.h"
#include "spore_cfp_bypass.h"

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

#define SPORE_FILTER_SHM_MAGIC      UINT64_C(0x53504F52454A564D) /* "SPOREJVM" */
#define SPORE_FILTER_SHM_VERSION    3u
#define SPORE_FILTER_STATE_MAGIC    UINT64_C(0x53504F5245535433) /* "SPOREST3" */

/* Diagnostic bitmask returned by JVMTIPointerUtil.inspectLookupDefineClassHook0() */
#define SPORE_LDC_PROBE_OK                   (1 << 0)
#define SPORE_LDC_JVM_INLINE_HOOK            (1 << 1)
#define SPORE_LDC_JVM_EAT_HOOK               (1 << 2)
#define SPORE_LDC_JAVA_IAT_FOREIGN           (1 << 3)
#define SPORE_LDC_JAVA_WRAPPER_INLINE_HOOK   (1 << 4)
#define SPORE_LDC_SPORE_IAT_ACTIVE           (1 << 5)
#define SPORE_LDC_SPORE_DC0_ACTIVE           (1 << 6)
#define SPORE_LDC_PROBE_FAILED               (1 << 7)
#define SPORE_LDC_REGISTERNATIVES_FOREIGN    (1 << 8)

#define SPORE_JVMTI_MAGIC_LIVE      0x71EEu
#define SPORE_JVMTI_MAGIC_DISPOSED  0xDEFCu

#define SPORE_MAX_CHAIN_WALK        4096u
#define SPORE_MAX_PROBE_ATTEMPTS    4u
#define SPORE_MAX_CUSTOM_VTABLES    32u
#define SPORE_INITIAL_WRAPPED_CAP   256u
#define SPORE_INITIAL_WHITELIST_CAP 64u

#define SPORE_SCAN_MAGIC_MAX        256u
#define SPORE_SCAN_NEXT_MAX         256u
#define SPORE_SCAN_CFLH_MAX         2048u

#define SPORE_FILTER_MODE_SHORT_CIRCUIT 0

#if defined(_WIN64)

typedef struct SporeJvmtiFilterSharedHeader {
    uint64_t magic;                     /* +0  */
    uint32_t version;                   /* +8  */
    uint32_t reserved;                  /* +12 */
    uint64_t state_ptr;                 /* +16 */
    /* Fixed-offset read-only inspection mirror readable from pure Java across ClassLoaders. */
    uint64_t iat_slot_lookup_define;    /* +24 */
    uint64_t iat_handler_lookup_define; /* +32 */
    uint64_t clean_lookup_define;       /* +40 */
    uint64_t define_class0_handler;     /* +48 */
    uint32_t define_filter_installed;   /* +56 */
    uint32_t reserved2;                 /* +60 */
} SporeJvmtiFilterSharedHeader;

typedef struct SporePrefixEntry {
    const char *data;
    size_t length;
} SporePrefixEntry;

typedef struct SporePrefixSnapshot {
    struct SporePrefixSnapshot *prev_retired;
    size_t count;
    /* Followed in the same HeapAlloc block by:
     *   SporePrefixEntry entries[count];
     *   char bytes[total_bytes];
     */
} SporePrefixSnapshot;

typedef struct SporeWrappedEnv {
    jvmtiEnv *env;
    const struct jvmtiInterface_1_ *orig_fn;
    jvmtiEventClassFileLoadHook orig_cflh; /* atomic */
    int in_use;
} SporeWrappedEnv;

typedef struct SporeCustomVtable {
    const struct jvmtiInterface_1_ *orig_fn;
    struct jvmtiInterface_1_ *shadow_fn;
} SporeCustomVtable;

typedef jclass (JNICALL *spore_jvm_define_class_with_source_fn)(
    JNIEnv *env,
    const char *name,
    jobject loader,
    const jbyte *buf,
    jsize len,
    jobject pd,
    const char *source
);

typedef jclass (JNICALL *spore_jvm_lookup_define_class_fn)(
    JNIEnv *env,
    jclass lookup,
    const char *name,
    const jbyte *buf,
    jsize len,
    jobject pd,
    jboolean init,
    jint flags,
    jobject classData
);

#define SPORE_DEFINE_HINT_MAX 32u

typedef struct SporeDefineTransformerSlot {
    struct SporeDefineTransformerSlot *prev_retired;
    jobject owner;          /* JNI GlobalRef to JVMTIPointerUtil instance */
    jmethodID mid;          /* transformDefineClassFromNative(ClassLoader, Class, String, [B)[B */
    size_t hint_len;        /* 0 = no pre-filter; >0 = required ASCII byte substring */
    char hint[SPORE_DEFINE_HINT_MAX];
} SporeDefineTransformerSlot;

typedef struct SporeLookupDefineHookSlot {
    struct SporeLookupDefineHookSlot *prev_retired;
    jobject owner;          /* JNI GlobalRef to Java LookupDefineBridge instance */
    jmethodID before_mid;   /* onBeforeLookupDefine(Class, String, [B, Z, I)[B */
    jmethodID after_mid;    /* onAfterLookupDefine(Class, Class, String, [B, I)V */
} SporeLookupDefineHookSlot;

typedef struct SporeJvmtiFilterState {
    uint64_t magic;
    uint32_t version;
    int installed;               /* atomic: 0 = not installed, 1 = JVMTI filter installed */
    int define_filter_installed; /* atomic: 0 = not installed, 1 = DefineClass IAT filter installed */

    SRWLOCK lock;

    JavaVM *vm;
    const struct JNIInvokeInterface_ *orig_vm_functions;   /* atomic */
    struct JNIInvokeInterface_ shadow_vm_functions;

    const struct jvmtiInterface_1_ *orig_jvmti_functions;  /* atomic */
    struct jvmtiInterface_1_ shadow_jvmti_functions;

    size_t off_magic;
    size_t off_next;
    size_t off_cflh;
    size_t env_min_size;
    uintptr_t head_env_slot;

    SporePrefixSnapshot *prefixes; /* atomic, immutable once published */

    SporeWrappedEnv *wrapped_envs; /* guarded by lock */
    size_t wrapped_capacity;

    jvmtiEnv **whitelist;          /* guarded by lock */
    size_t whitelist_count;
    size_t whitelist_capacity;

    SporeCustomVtable custom_vtables[SPORE_MAX_CUSTOM_VTABLES]; /* guarded by lock */
    size_t custom_vtable_count;

    /* Native DefineClass IAT + Clean Bypass Trampoline filter state (JVMTI-independent). */
    uintptr_t iat_slot_define_with_source;
    uintptr_t iat_slot_lookup_define;
    uintptr_t iat_handler_lookup_define;                             /* atomic */
    uintptr_t define_class0_handler;                                 /* atomic */
    spore_jvm_define_class_with_source_fn orig_define_with_source;   /* atomic */
    spore_jvm_lookup_define_class_fn orig_lookup_define;             /* atomic */
    spore_jvm_define_class_with_source_fn clean_define_with_source;  /* atomic */
    spore_jvm_lookup_define_class_fn clean_lookup_define;            /* atomic */
    void *define_trampoline_page;

    /* Native DefineClass transformer upcall & shared cross-ClassLoader filter holder. */
    SporeDefineTransformerSlot *define_transformer_slot;             /* atomic, immutable once published */
    jobject shared_iterable_filter_holder;                           /* atomic JNI GlobalRef */
    /* Dedicated JVM_LookupDefineClass before/after hook slot (hidden & Lookup.defineClass, JVMTI-independent). */
    SporeLookupDefineHookSlot *lookup_define_hook_slot;              /* atomic, immutable once published */
} SporeJvmtiFilterState;

static SporeJvmtiFilterState *g_local_state = NULL;        /* atomic cache in this DLL copy */
static SporeJvmtiFilterSharedHeader *g_local_shm_hdr = NULL; /* atomic cache in this DLL copy */
static HANDLE g_local_shm_handle = NULL;                   /* keeps file mapping alive in process */
static volatile int g_probe_sentinel_sink = 0;
#if defined(_MSC_VER)
static __declspec(thread) int g_tls_in_define_transform = 0;
static __declspec(thread) int g_tls_in_lookup_define_hook = 0;
#else
static _Thread_local int g_tls_in_define_transform = 0;
static _Thread_local int g_tls_in_lookup_define_hook = 0;
#endif

/* Forward declarations of hook functions */
static jint JNICALL wrapped_GetEnv(JavaVM *vm, void **penv, jint version);
static jvmtiError JNICALL wrapped_SetEventCallbacks(jvmtiEnv *env,
                                                    const jvmtiEventCallbacks *callbacks,
                                                    jint size_of_callbacks);
static jvmtiError JNICALL wrapped_RetransformClasses(jvmtiEnv *env,
                                                     jint class_count,
                                                     const jclass *classes);
static jvmtiError JNICALL wrapped_RedefineClasses(jvmtiEnv *env,
                                                  jint class_count,
                                                  const jvmtiClassDefinition *class_definitions);
static jvmtiError JNICALL wrapped_DisposeEnvironment(jvmtiEnv *env);
static void JNICALL spore_cflh_proxy(jvmtiEnv *jvmti_env,
                                     JNIEnv *jni_env,
                                     jclass class_being_redefined,
                                     jobject loader,
                                     const char *name,
                                     jobject protection_domain,
                                     jint class_data_len,
                                     const unsigned char *class_data,
                                     jint *new_class_data_len,
                                     unsigned char **new_class_data);

/* ------------------------------------------------------------------------- */
/* Memory / Pointer Helpers                                                  */
/* ------------------------------------------------------------------------- */

static int is_plausible_user_ptr(uintptr_t addr)
{
    return addr >= (uintptr_t)0x10000u
        && (addr & (uintptr_t)0x7u) == 0u
        && addr <= (uintptr_t)0x00007FFFFFFFFFFFULL;
}

static int is_plausible_code_ptr(uintptr_t addr)
{
    return addr >= (uintptr_t)0x10000u
        && addr <= (uintptr_t)0x00007FFFFFFFFFFFULL;
}

static int is_page_readable(DWORD protect)
{
    if ((protect & (PAGE_NOACCESS | PAGE_GUARD)) != 0u)
    {
        return 0;
    }
    return (protect & (PAGE_READONLY | PAGE_READWRITE | PAGE_WRITECOPY
                     | PAGE_EXECUTE_READ | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY)) != 0u;
}

static int is_page_writable(DWORD protect)
{
    if ((protect & (PAGE_NOACCESS | PAGE_GUARD)) != 0u)
    {
        return 0;
    }
    return (protect & (PAGE_READWRITE | PAGE_WRITECOPY
                     | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY)) != 0u;
}

static int check_memory_range(const void *addr, size_t len, int require_write)
{
    uintptr_t cur;
    uintptr_t end;

    if (addr == NULL || len == 0u)
    {
        return 0;
    }
    cur = (uintptr_t)addr;
    if (cur < (uintptr_t)0x10000u || cur > (uintptr_t)0x00007FFFFFFFFFFFULL)
    {
        return 0;
    }
    if (len > (size_t)((uintptr_t)0x00007FFFFFFFFFFFULL - cur))
    {
        return 0;
    }
    end = cur + len;

    while (cur < end)
    {
        MEMORY_BASIC_INFORMATION mbi;
        uintptr_t region_end;
        if (VirtualQuery((LPCVOID)cur, &mbi, sizeof(mbi)) != sizeof(mbi))
        {
            return 0;
        }
        if (mbi.State != MEM_COMMIT)
        {
            return 0;
        }
        if (require_write ? !is_page_writable(mbi.Protect) : !is_page_readable(mbi.Protect))
        {
            return 0;
        }
        region_end = (uintptr_t)mbi.BaseAddress + mbi.RegionSize;
        if (region_end <= cur)
        {
            return 0;
        }
        cur = region_end;
    }
    return 1;
}

static int is_readable_range(const void *addr, size_t len)
{
    return check_memory_range(addr, len, 0);
}

static int is_writable_range(const void *addr, size_t len)
{
    return check_memory_range(addr, len, 1);
}

static uint32_t read_u32_at(const void *base, size_t offset)
{
    uint32_t value = 0;
    memcpy(&value, (const unsigned char *)base + offset, sizeof(value));
    return value;
}

static uintptr_t read_uptr_at(const void *base, size_t offset)
{
    uintptr_t value = 0;
    memcpy(&value, (const unsigned char *)base + offset, sizeof(value));
    return value;
}

static uintptr_t atomic_load_uptr_at(const void *base, size_t offset)
{
    const uintptr_t *slot = (const uintptr_t *)((uintptr_t)base + offset);
    return __atomic_load_n(slot, __ATOMIC_ACQUIRE);
}

static void atomic_store_uptr_at(void *base, size_t offset, uintptr_t value)
{
    uintptr_t *slot = (uintptr_t *)((uintptr_t)base + offset);
    __atomic_store_n(slot, value, __ATOMIC_RELEASE);
}

static int atomic_cas_uptr_at(void *base, size_t offset, uintptr_t *expected, uintptr_t desired)
{
    uintptr_t *slot = (uintptr_t *)((uintptr_t)base + offset);
    return __atomic_compare_exchange_n(slot, expected, desired, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE);
}

/* ------------------------------------------------------------------------- */
/* Process-Wide Shared State Across Multiple DLL Copies                      */
/* ------------------------------------------------------------------------- */

static int format_pid_object_name(char *buf, size_t cap, const char *prefix, DWORD pid)
{
    char digits[24];
    size_t prefix_len = strlen(prefix);
    size_t digit_count = 0u;
    unsigned long value = (unsigned long)pid;
    size_t i;

    do
    {
        digits[digit_count++] = (char)('0' + (value % 10ul));
        value /= 10ul;
    } while (value != 0ul && digit_count < sizeof(digits));

    if (prefix_len + digit_count + 1u > cap)
    {
        return 0;
    }
    memcpy(buf, prefix, prefix_len);
    for (i = 0u; i < digit_count; ++i)
    {
        buf[prefix_len + i] = digits[digit_count - 1u - i];
    }
    buf[prefix_len + digit_count] = '\0';
    return 1;
}

static HANDLE open_process_mutex(void)
{
    char name[96];
    if (!format_pid_object_name(name, sizeof(name), "Local\\SporeJvmtiFilterMux_", GetCurrentProcessId()))
    {
        return NULL;
    }
    return CreateMutexA(NULL, FALSE, name);
}

static int lock_process_mutex(HANDLE mux)
{
    DWORD wait_rc;
    if (mux == NULL)
    {
        return 0;
    }
    wait_rc = WaitForSingleObject(mux, INFINITE);
    return wait_rc == WAIT_OBJECT_0 || wait_rc == WAIT_ABANDONED;
}

static SporeJvmtiFilterState *get_or_init_shared_state(void)
{
    SporeJvmtiFilterState *cached = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    HANDLE mux = NULL;
    HANDLE hmap = NULL;
    SporeJvmtiFilterSharedHeader *hdr = NULL;
    SporeJvmtiFilterState *state = NULL;
    char map_name[96];

    if (cached != NULL)
    {
        return cached;
    }

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        return NULL;
    }

    cached = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    if (cached != NULL)
    {
        ReleaseMutex(mux);
        CloseHandle(mux);
        return cached;
    }

    if (!format_pid_object_name(map_name, sizeof(map_name), "Local\\SporeJvmtiFilterMap_", GetCurrentProcessId()))
    {
        goto done;
    }

    hmap = CreateFileMappingA(INVALID_HANDLE_VALUE,
                              NULL,
                              PAGE_READWRITE,
                              0u,
                              (DWORD)sizeof(SporeJvmtiFilterSharedHeader),
                              map_name);
    if (hmap == NULL)
    {
        goto done;
    }

    hdr = (SporeJvmtiFilterSharedHeader *)MapViewOfFile(hmap,
                                                        FILE_MAP_ALL_ACCESS,
                                                        0u,
                                                        0u,
                                                        sizeof(SporeJvmtiFilterSharedHeader));
    if (hdr == NULL)
    {
        CloseHandle(hmap);
        hmap = NULL;
        goto done;
    }

    if (hdr->magic == SPORE_FILTER_SHM_MAGIC
        && hdr->version == SPORE_FILTER_SHM_VERSION
        && hdr->state_ptr != 0u)
    {
        uintptr_t ptr_val = (uintptr_t)hdr->state_ptr;
        if (is_plausible_user_ptr(ptr_val)
            && is_readable_range((const void *)ptr_val, sizeof(SporeJvmtiFilterState)))
        {
            SporeJvmtiFilterState *existing = (SporeJvmtiFilterState *)ptr_val;
            if (existing->magic == SPORE_FILTER_STATE_MAGIC
                && existing->version == SPORE_FILTER_SHM_VERSION)
            {
                state = existing;
            }
        }
    }
    else if (hdr->magic == 0u)
    {
        state = (SporeJvmtiFilterState *)HeapAlloc(GetProcessHeap(),
                                                   HEAP_ZERO_MEMORY,
                                                   sizeof(SporeJvmtiFilterState));
        if (state != NULL)
        {
            state->magic = SPORE_FILTER_STATE_MAGIC;
            state->version = SPORE_FILTER_SHM_VERSION;
            InitializeSRWLock(&state->lock);

            hdr->version = SPORE_FILTER_SHM_VERSION;
            hdr->reserved = 0u;
            hdr->state_ptr = (uint64_t)(uintptr_t)state;
            __atomic_thread_fence(__ATOMIC_RELEASE);
            hdr->magic = SPORE_FILTER_SHM_MAGIC;
        }
    }

    if (state != NULL)
    {
        g_local_shm_handle = hmap;
        hmap = NULL;
        __atomic_store_n(&g_local_shm_hdr, hdr, __ATOMIC_RELEASE);
        hdr = NULL;
        __atomic_store_n(&g_local_state, state, __ATOMIC_RELEASE);
    }
    else
    {
        if (hdr != NULL)
        {
            UnmapViewOfFile(hdr);
            hdr = NULL;
        }
        if (hmap != NULL)
        {
            CloseHandle(hmap);
            hmap = NULL;
        }
    }

done:
    ReleaseMutex(mux);
    CloseHandle(mux);
    return state;
}

/* ------------------------------------------------------------------------- */
/* Prefix Snapshot Management & Matching                                     */
/* ------------------------------------------------------------------------- */

static SporePrefixEntry *snapshot_entries(SporePrefixSnapshot *snap)
{
    return (SporePrefixEntry *)(snap + 1);
}

static const SporePrefixEntry *snapshot_entries_const(const SporePrefixSnapshot *snap)
{
    return (const SporePrefixEntry *)(snap + 1);
}

static int snapshots_equal(const SporePrefixSnapshot *a, const SporePrefixSnapshot *b)
{
    const SporePrefixEntry *ea;
    const SporePrefixEntry *eb;
    size_t i;

    if (a == NULL || b == NULL || a->count != b->count)
    {
        return 0;
    }
    ea = snapshot_entries_const(a);
    eb = snapshot_entries_const(b);
    for (i = 0; i < a->count; ++i)
    {
        if (ea[i].length != eb[i].length)
        {
            return 0;
        }
        if (ea[i].length > 0u && memcmp(ea[i].data, eb[i].data, ea[i].length) != 0)
        {
            return 0;
        }
    }
    return 1;
}

static SporePrefixSnapshot *build_prefix_snapshot_from_jni(JNIEnv *env, jobjectArray prefix_array)
{
    jsize count;
    jsize i;
    size_t total_chars = 0;
    size_t alloc_size;
    SporePrefixSnapshot *snap = NULL;
    SporePrefixEntry *entries;
    char *cursor;

    if (env == NULL || prefix_array == NULL)
    {
        return NULL;
    }

    count = (*env)->GetArrayLength(env, prefix_array);
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    if (count <= 0 || count > 4096)
    {
        return NULL;
    }

    /* Pass 1: validate every entry and compute total UTF-8 byte length */
    for (i = 0; i < count; ++i)
    {
        jstring elem = (jstring)(*env)->GetObjectArrayElement(env, prefix_array, i);
        const char *utf;
        size_t len;

        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
            if (elem != NULL)
            {
                (*env)->DeleteLocalRef(env, elem);
            }
            return NULL;
        }
        if (elem == NULL)
        {
            return NULL;
        }
        utf = (*env)->GetStringUTFChars(env, elem, NULL);
        if ((*env)->ExceptionCheck(env) || utf == NULL)
        {
            if ((*env)->ExceptionCheck(env))
            {
                (*env)->ExceptionClear(env);
            }
            if (utf != NULL)
            {
                (*env)->ReleaseStringUTFChars(env, elem, utf);
            }
            (*env)->DeleteLocalRef(env, elem);
            return NULL;
        }
        len = strlen(utf);
        (*env)->ReleaseStringUTFChars(env, elem, utf);
        (*env)->DeleteLocalRef(env, elem);

        if (len == 0u || len > 4096u || total_chars > (size_t)1048576u - len - 1u)
        {
            return NULL;
        }
        total_chars += len + 1u;
    }

    alloc_size = sizeof(SporePrefixSnapshot)
               + (size_t)count * sizeof(SporePrefixEntry)
               + total_chars;
    snap = (SporePrefixSnapshot *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, alloc_size);
    if (snap == NULL)
    {
        return NULL;
    }
    snap->count = (size_t)count;
    entries = snapshot_entries(snap);
    cursor = (char *)(entries + (size_t)count);

    /* Pass 2: deep copy and normalize '.' -> '/' */
    for (i = 0; i < count; ++i)
    {
        jstring elem = (jstring)(*env)->GetObjectArrayElement(env, prefix_array, i);
        const char *utf;
        size_t len;
        size_t k;

        if ((*env)->ExceptionCheck(env) || elem == NULL)
        {
            if ((*env)->ExceptionCheck(env))
            {
                (*env)->ExceptionClear(env);
            }
            if (elem != NULL)
            {
                (*env)->DeleteLocalRef(env, elem);
            }
            HeapFree(GetProcessHeap(), 0u, snap);
            return NULL;
        }
        utf = (*env)->GetStringUTFChars(env, elem, NULL);
        if ((*env)->ExceptionCheck(env) || utf == NULL)
        {
            if ((*env)->ExceptionCheck(env))
            {
                (*env)->ExceptionClear(env);
            }
            if (utf != NULL)
            {
                (*env)->ReleaseStringUTFChars(env, elem, utf);
            }
            (*env)->DeleteLocalRef(env, elem);
            HeapFree(GetProcessHeap(), 0u, snap);
            return NULL;
        }
        len = strlen(utf);
        if (len == 0u || (size_t)(cursor - (char *)(entries + (size_t)count)) + len + 1u > total_chars)
        {
            (*env)->ReleaseStringUTFChars(env, elem, utf);
            (*env)->DeleteLocalRef(env, elem);
            HeapFree(GetProcessHeap(), 0u, snap);
            return NULL;
        }
        for (k = 0; k < len; ++k)
        {
            cursor[k] = (utf[k] == '.') ? '/' : utf[k];
        }
        cursor[len] = '\0';
        entries[i].data = cursor;
        entries[i].length = len;
        cursor += len + 1u;

        (*env)->ReleaseStringUTFChars(env, elem, utf);
        (*env)->DeleteLocalRef(env, elem);
    }

    return snap;
}

static void publish_prefix_snapshot(SporeJvmtiFilterState *st, SporePrefixSnapshot *new_snap)
{
    SporePrefixSnapshot *old_snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);
    if (old_snap != NULL && snapshots_equal(old_snap, new_snap))
    {
        HeapFree(GetProcessHeap(), 0u, new_snap);
        return;
    }
    /* Keep retired snapshots reachable instead of freeing while lock-free readers may traverse them. */
    new_snap->prev_retired = old_snap;
    __atomic_store_n(&st->prefixes, new_snap, __ATOMIC_RELEASE);
}

static int prefix_matches_name(const char *prefix, size_t prefix_len,
                               const char *name, size_t name_len)
{
    size_t i;
    if (prefix_len == 0u || name_len < prefix_len)
    {
        return 0;
    }
    for (i = 0; i < prefix_len; ++i)
    {
        char c = name[i];
        if (c == '.')
        {
            c = '/';
        }
        if (c != prefix[i])
        {
            return 0;
        }
    }
    return 1;
}

static int contains_spore_hidden_marker(const char *name, size_t name_len)
{
    static const char k_marker[] = "$SporeHidden_0x";
    const size_t marker_len = sizeof(k_marker) - 1u;
    size_t i;

    if (name == NULL || name_len < marker_len)
    {
        return 0;
    }
    for (i = 0u; i + marker_len <= name_len; ++i)
    {
        if (name[i] == '$' && memcmp(name + i, k_marker, marker_len) == 0)
        {
            return 1;
        }
    }
    return 0;
}

static int name_is_protected(const SporePrefixSnapshot *snap,
                             const char *name,
                             size_t name_len)
{
    const SporePrefixEntry *entries;
    size_t i;

    if (snap == NULL || name == NULL || name_len == 0u)
    {
        return 0;
    }
    if (contains_spore_hidden_marker(name, name_len))
    {
        return 1;
    }
    entries = snapshot_entries_const(snap);
    for (i = 0; i < snap->count; ++i)
    {
        if (prefix_matches_name(entries[i].data, entries[i].length, name, name_len))
        {
            return 1;
        }
    }
    return 0;
}

/* ------------------------------------------------------------------------- */
/* Zero-Heap-Allocation, Three-Pass ClassFile Constant Pool Parser (JDK 17)  */
/* ------------------------------------------------------------------------- */

static uint16_t cf_read_u2(const unsigned char *data, size_t pos)
{
    return (uint16_t)(((uint16_t)data[pos] << 8) | (uint16_t)data[pos + 1u]);
}

static int cf_step_cp_entry(const unsigned char *data,
                            size_t len,
                            size_t *pos_io,
                            uint16_t *idx_io,
                            uint16_t cp_count)
{
    size_t pos = *pos_io;
    size_t rem;
    unsigned char tag;

    if (pos >= len)
    {
        return 0;
    }
    tag = data[pos];
    rem = len - pos - 1u;

    switch (tag)
    {
        case 1: /* CONSTANT_Utf8 */
        {
            uint16_t utf_len;
            if (rem < 2u)
            {
                return 0;
            }
            utf_len = cf_read_u2(data, pos + 1u);
            if (rem - 2u < (size_t)utf_len)
            {
                return 0;
            }
            *pos_io = pos + 3u + (size_t)utf_len;
            *idx_io = (uint16_t)(*idx_io + 1u);
            return 1;
        }
        case 3:  /* CONSTANT_Integer */
        case 4:  /* CONSTANT_Float */
        case 9:  /* CONSTANT_Fieldref */
        case 10: /* CONSTANT_Methodref */
        case 11: /* CONSTANT_InterfaceMethodref */
        case 12: /* CONSTANT_NameAndType */
        case 17: /* CONSTANT_Dynamic */
        case 18: /* CONSTANT_InvokeDynamic */
            if (rem < 4u)
            {
                return 0;
            }
            *pos_io = pos + 5u;
            *idx_io = (uint16_t)(*idx_io + 1u);
            return 1;

        case 5: /* CONSTANT_Long */
        case 6: /* CONSTANT_Double */
            if (rem < 8u || (uint32_t)(*idx_io) + 1u >= (uint32_t)cp_count)
            {
                return 0;
            }
            *pos_io = pos + 9u;
            *idx_io = (uint16_t)(*idx_io + 2u);
            return 1;

        case 7:  /* CONSTANT_Class */
        case 8:  /* CONSTANT_String */
        case 16: /* CONSTANT_MethodType */
        case 19: /* CONSTANT_Module */
        case 20: /* CONSTANT_Package */
            if (rem < 2u)
            {
                return 0;
            }
            *pos_io = pos + 3u;
            *idx_io = (uint16_t)(*idx_io + 1u);
            return 1;

        case 15: /* CONSTANT_MethodHandle */
            if (rem < 3u)
            {
                return 0;
            }
            *pos_io = pos + 4u;
            *idx_io = (uint16_t)(*idx_io + 1u);
            return 1;

        default:
            return 0;
    }
}

static int parse_classfile_this_class(const unsigned char *data,
                                      size_t len,
                                      const char **out_name,
                                      size_t *out_len)
{
    uint16_t cp_count;
    uint16_t idx;
    uint16_t this_class;
    uint16_t name_index = 0;
    size_t pos;
    int found_class = 0;

    if (data == NULL || out_name == NULL || out_len == NULL || len < 14u)
    {
        return 0;
    }
    if (data[0] != 0xCAu || data[1] != 0xFEu || data[2] != 0xBAu || data[3] != 0xBEu)
    {
        return 0;
    }

    cp_count = cf_read_u2(data, 8u);
    if (cp_count < 3u)
    {
        return 0;
    }

    /* Pass 1: validate entire constant pool and locate this_class */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        if (!cf_step_cp_entry(data, len, &pos, &idx, cp_count))
        {
            return 0;
        }
    }
    if (pos > len || len - pos < 4u)
    {
        return 0;
    }
    this_class = cf_read_u2(data, pos + 2u);
    if (this_class < 1u || this_class >= cp_count)
    {
        return 0;
    }

    /* Pass 2: locate CONSTANT_Class entry at this_class */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        if (idx == this_class)
        {
            if (pos >= len || data[pos] != 7u || len - pos - 1u < 2u)
            {
                return 0;
            }
            name_index = cf_read_u2(data, pos + 1u);
            found_class = 1;
            break;
        }
        if (idx > this_class)
        {
            /* this_class pointed at the unusable second slot of Long/Double */
            return 0;
        }
        if (!cf_step_cp_entry(data, len, &pos, &idx, cp_count))
        {
            return 0;
        }
    }
    if (!found_class || name_index < 1u || name_index >= cp_count)
    {
        return 0;
    }

    /* Pass 3: locate CONSTANT_Utf8 entry at name_index */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        if (idx == name_index)
        {
            uint16_t utf_len;
            if (pos >= len || data[pos] != 1u || len - pos - 1u < 2u)
            {
                return 0;
            }
            utf_len = cf_read_u2(data, pos + 1u);
            if (len - pos - 3u < (size_t)utf_len)
            {
                return 0;
            }
            *out_name = (const char *)(data + pos + 3u);
            *out_len = (size_t)utf_len;
            return 1;
        }
        if (idx > name_index)
        {
            /* name_index pointed at the unusable second slot of Long/Double */
            return 0;
        }
        if (!cf_step_cp_entry(data, len, &pos, &idx, cp_count))
        {
            return 0;
        }
    }

    return 0;
}

/* ------------------------------------------------------------------------- */
/* Class Signature Helper (Called ONLY without holding SRWLOCK!)             */
/* ------------------------------------------------------------------------- */

static int jclass_is_protected_unlocked(jvmtiEnv *env,
                                        const struct jvmtiInterface_1_ *orig_fn,
                                        const SporePrefixSnapshot *snap,
                                        jclass klass)
{
    char *sig = NULL;
    char *generic = NULL;
    int matched = 0;

    if (env == NULL || orig_fn == NULL || snap == NULL || klass == NULL)
    {
        return 0;
    }
    if (orig_fn->GetClassSignature(env, klass, &sig, &generic) == JVMTI_ERROR_NONE && sig != NULL)
    {
        const char *start = sig;
        size_t len = strlen(sig);
        if (len >= 2u && sig[0] == 'L')
        {
            start = sig + 1u;
            len -= 1u;
            if (len > 0u && start[len - 1u] == ';')
            {
                len -= 1u;
            }
        }
        matched = name_is_protected(snap, start, len);
    }
    if (sig != NULL)
    {
        orig_fn->Deallocate(env, (unsigned char *)sig);
    }
    if (generic != NULL)
    {
        orig_fn->Deallocate(env, (unsigned char *)generic);
    }
    return matched;
}

/* ------------------------------------------------------------------------- */
/* Whitelist, WrappedEnv, and Shadow Vtable Tables (Lock Held by Caller)     */
/* ------------------------------------------------------------------------- */

static int is_whitelisted_locked(const SporeJvmtiFilterState *st, jvmtiEnv *env)
{
    size_t i;
    for (i = 0; i < st->whitelist_count; ++i)
    {
        if (st->whitelist[i] == env)
        {
            return 1;
        }
    }
    return 0;
}

static int add_whitelist_locked(SporeJvmtiFilterState *st, jvmtiEnv *env)
{
    if (env == NULL)
    {
        return 0;
    }
    if (is_whitelisted_locked(st, env))
    {
        return 1;
    }
    if (st->whitelist_count >= st->whitelist_capacity)
    {
        size_t new_cap = st->whitelist_capacity == 0u
                       ? SPORE_INITIAL_WHITELIST_CAP
                       : st->whitelist_capacity * 2u;
        jvmtiEnv **new_arr;
        if (new_cap > 65536u)
        {
            return 0;
        }
        if (st->whitelist == NULL)
        {
            new_arr = (jvmtiEnv **)HeapAlloc(GetProcessHeap(),
                                             HEAP_ZERO_MEMORY,
                                             new_cap * sizeof(jvmtiEnv *));
        }
        else
        {
            new_arr = (jvmtiEnv **)HeapReAlloc(GetProcessHeap(),
                                               HEAP_ZERO_MEMORY,
                                               st->whitelist,
                                               new_cap * sizeof(jvmtiEnv *));
        }
        if (new_arr == NULL)
        {
            return 0;
        }
        st->whitelist = new_arr;
        st->whitelist_capacity = new_cap;
    }
    st->whitelist[st->whitelist_count++] = env;
    return 1;
}

static void remove_whitelist_locked(SporeJvmtiFilterState *st, jvmtiEnv *env)
{
    size_t i;
    for (i = 0; i < st->whitelist_count; ++i)
    {
        if (st->whitelist[i] == env)
        {
            st->whitelist[i] = st->whitelist[st->whitelist_count - 1u];
            st->whitelist[st->whitelist_count - 1u] = NULL;
            st->whitelist_count--;
            return;
        }
    }
}

static SporeWrappedEnv *find_wrapped_locked(SporeJvmtiFilterState *st, jvmtiEnv *env)
{
    size_t i;
    if (env == NULL || st->wrapped_envs == NULL)
    {
        return NULL;
    }
    for (i = 0; i < st->wrapped_capacity; ++i)
    {
        if (st->wrapped_envs[i].in_use && st->wrapped_envs[i].env == env)
        {
            return &st->wrapped_envs[i];
        }
    }
    return NULL;
}

static int ensure_wrapped_capacity_locked(SporeJvmtiFilterState *st, size_t min_cap)
{
    size_t new_cap;
    SporeWrappedEnv *new_arr;

    if (st->wrapped_capacity >= min_cap)
    {
        return 1;
    }
    new_cap = st->wrapped_capacity == 0u ? SPORE_INITIAL_WRAPPED_CAP : st->wrapped_capacity;
    while (new_cap < min_cap)
    {
        if (new_cap >= 32768u)
        {
            return 0;
        }
        new_cap *= 2u;
    }
    if (st->wrapped_envs == NULL)
    {
        new_arr = (SporeWrappedEnv *)HeapAlloc(GetProcessHeap(),
                                               HEAP_ZERO_MEMORY,
                                               new_cap * sizeof(SporeWrappedEnv));
    }
    else
    {
        new_arr = (SporeWrappedEnv *)HeapReAlloc(GetProcessHeap(),
                                                 HEAP_ZERO_MEMORY,
                                                 st->wrapped_envs,
                                                 new_cap * sizeof(SporeWrappedEnv));
    }
    if (new_arr == NULL)
    {
        return 0;
    }
    st->wrapped_envs = new_arr;
    st->wrapped_capacity = new_cap;
    return 1;
}

static SporeWrappedEnv *upsert_wrapped_locked(SporeJvmtiFilterState *st,
                                              jvmtiEnv *env,
                                              const struct jvmtiInterface_1_ *orig_fn)
{
    size_t i;
    size_t free_idx = (size_t)-1;

    if (env == NULL || orig_fn == NULL)
    {
        return NULL;
    }
    for (i = 0; i < st->wrapped_capacity; ++i)
    {
        if (st->wrapped_envs[i].in_use)
        {
            if (st->wrapped_envs[i].env == env)
            {
                /* ABA reuse: overwrite stale slot for this env address. */
                st->wrapped_envs[i].orig_fn = orig_fn;
                __atomic_store_n(&st->wrapped_envs[i].orig_cflh,
                                 (jvmtiEventClassFileLoadHook)NULL,
                                 __ATOMIC_RELEASE);
                return &st->wrapped_envs[i];
            }
        }
        else if (free_idx == (size_t)-1)
        {
            free_idx = i;
        }
    }

    if (free_idx == (size_t)-1)
    {
        size_t old_cap = st->wrapped_capacity;
        if (!ensure_wrapped_capacity_locked(st, old_cap == 0u ? SPORE_INITIAL_WRAPPED_CAP : old_cap + 1u))
        {
            return NULL;
        }
        free_idx = old_cap;
    }

    st->wrapped_envs[free_idx].env = env;
    st->wrapped_envs[free_idx].orig_fn = orig_fn;
    __atomic_store_n(&st->wrapped_envs[free_idx].orig_cflh,
                     (jvmtiEventClassFileLoadHook)NULL,
                     __ATOMIC_RELEASE);
    st->wrapped_envs[free_idx].in_use = 1;
    return &st->wrapped_envs[free_idx];
}

static int is_our_shadow_vtable_locked(const SporeJvmtiFilterState *st,
                                       const struct jvmtiInterface_1_ *fn)
{
    size_t i;
    if (fn == &st->shadow_jvmti_functions)
    {
        return 1;
    }
    for (i = 0; i < st->custom_vtable_count; ++i)
    {
        if (fn == st->custom_vtables[i].shadow_fn)
        {
            return 1;
        }
    }
    return 0;
}

static struct jvmtiInterface_1_ *get_or_create_shadow_vtable_locked(
    SporeJvmtiFilterState *st,
    const struct jvmtiInterface_1_ *orig_fn)
{
    const struct jvmtiInterface_1_ *std_orig = __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
    struct jvmtiInterface_1_ *custom;
    size_t i;

    if (orig_fn == NULL)
    {
        return NULL;
    }
    if (orig_fn == std_orig)
    {
        return &st->shadow_jvmti_functions;
    }
    for (i = 0; i < st->custom_vtable_count; ++i)
    {
        if (st->custom_vtables[i].orig_fn == orig_fn)
        {
            return st->custom_vtables[i].shadow_fn;
        }
    }
    if (st->custom_vtable_count >= SPORE_MAX_CUSTOM_VTABLES)
    {
        return NULL;
    }
    custom = (struct jvmtiInterface_1_ *)HeapAlloc(GetProcessHeap(), 0u, sizeof(*custom));
    if (custom == NULL)
    {
        return NULL;
    }
    memcpy(custom, orig_fn, sizeof(*custom));
    custom->SetEventCallbacks = &wrapped_SetEventCallbacks;
    custom->RetransformClasses = &wrapped_RetransformClasses;
    custom->RedefineClasses = &wrapped_RedefineClasses;
    custom->DisposeEnvironment = &wrapped_DisposeEnvironment;

    st->custom_vtables[st->custom_vtable_count].orig_fn = orig_fn;
    st->custom_vtables[st->custom_vtable_count].shadow_fn = custom;
    st->custom_vtable_count++;
    return custom;
}

static void wrap_existing_env_locked(SporeJvmtiFilterState *st, jvmtiEnv *env, int patch_existing_cflh)
{
    uintptr_t orig_fn_addr;
    const struct jvmtiInterface_1_ *orig_fn;
    struct jvmtiInterface_1_ *shadow_fn;
    SporeWrappedEnv *entry;

    if (env == NULL || is_whitelisted_locked(st, env))
    {
        return;
    }
    if (find_wrapped_locked(st, env) != NULL && patch_existing_cflh)
    {
        /* Already wrapped (e.g. concurrently via wrapped_GetEnv). */
        return;
    }

    orig_fn_addr = atomic_load_uptr_at(env, 0u);
    if (!is_plausible_user_ptr(orig_fn_addr)
        || !is_readable_range((const void *)orig_fn_addr, sizeof(struct jvmtiInterface_1_)))
    {
        return;
    }
    orig_fn = (const struct jvmtiInterface_1_ *)orig_fn_addr;
    if (is_our_shadow_vtable_locked(st, orig_fn))
    {
        return;
    }

    shadow_fn = get_or_create_shadow_vtable_locked(st, orig_fn);
    if (shadow_fn == NULL)
    {
        return;
    }

    entry = upsert_wrapped_locked(st, env, orig_fn);
    if (entry == NULL)
    {
        return;
    }

    /* Replace vtable pointer first so any subsequent SetEventCallbacks goes through wrapper. */
    atomic_store_uptr_at(env, 0u, (uintptr_t)shadow_fn);

    if (patch_existing_cflh && st->off_cflh != 0u)
    {
        unsigned int cas_tries;
        for (cas_tries = 0; cas_tries < 8u; ++cas_tries)
        {
            uintptr_t cur_cb = atomic_load_uptr_at(env, st->off_cflh);
            uintptr_t expected = cur_cb;
            if (cur_cb == 0u || cur_cb == (uintptr_t)&spore_cflh_proxy)
            {
                if (cur_cb == 0u)
                {
                    __atomic_store_n(&entry->orig_cflh,
                                     (jvmtiEventClassFileLoadHook)NULL,
                                     __ATOMIC_RELEASE);
                }
                break;
            }
            /* Publish orig_cflh BEFORE installing spore_cflh_proxy into the env's callback slot. */
            __atomic_store_n(&entry->orig_cflh,
                             (jvmtiEventClassFileLoadHook)cur_cb,
                             __ATOMIC_RELEASE);
            if (atomic_cas_uptr_at(env, st->off_cflh, &expected, (uintptr_t)&spore_cflh_proxy))
            {
                break;
            }
        }
    }
}

/* ------------------------------------------------------------------------- */
/* Hook Implementations                                                      */
/* ------------------------------------------------------------------------- */

static jint JNICALL wrapped_GetEnv(JavaVM *vm, void **penv, jint version)
{
    SporeJvmtiFilterState *st = get_or_init_shared_state();
    const struct JNIInvokeInterface_ *orig_vm;
    jint rc;

    if (st == NULL)
    {
        return JNI_EVERSION;
    }
    orig_vm = __atomic_load_n(&st->orig_vm_functions, __ATOMIC_ACQUIRE);
    if (orig_vm == NULL || orig_vm->GetEnv == NULL)
    {
        return JNI_EVERSION;
    }

    rc = orig_vm->GetEnv(vm, penv, version);
    if (rc == JNI_OK
        && penv != NULL
        && *penv != NULL
        && (((uint32_t)version & (uint32_t)JVMTI_VERSION_MASK_INTERFACE_TYPE)
            == (uint32_t)JVMTI_VERSION_INTERFACE_JVMTI))
    {
        jvmtiEnv *new_env = (jvmtiEnv *)(*penv);
        AcquireSRWLockExclusive(&st->lock);
        if (!is_whitelisted_locked(st, new_env))
        {
            wrap_existing_env_locked(st, new_env, 0);
        }
        ReleaseSRWLockExclusive(&st->lock);
    }

    return rc;
}

static void JNICALL spore_cflh_proxy(jvmtiEnv *jvmti_env,
                                     JNIEnv *jni_env,
                                     jclass class_being_redefined,
                                     jobject loader,
                                     const char *name,
                                     jobject protection_domain,
                                     jint class_data_len,
                                     const unsigned char *class_data,
                                     jint *new_class_data_len,
                                     unsigned char **new_class_data)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    const SporePrefixSnapshot *snap;
    const struct jvmtiInterface_1_ *orig_fn = NULL;
    jvmtiEventClassFileLoadHook orig_cflh = NULL;

    if (st == NULL)
    {
        st = get_or_init_shared_state();
        if (st == NULL)
        {
            return;
        }
    }

    snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);

    /* Fast path: check provided internal class name without acquiring SRWLOCK. */
    if (name != NULL && name[0] != '\0')
    {
        if (name_is_protected(snap, name, strlen(name)))
        {
            /* Entry short-circuit: do not call orig_cflh, keep *new_class_data untouched (NULL). */
            return;
        }
    }

    /* Briefly read orig_fn and orig_cflh under shared SRWLOCK, then release immediately. */
    AcquireSRWLockShared(&st->lock);
    {
        SporeWrappedEnv *entry = find_wrapped_locked(st, jvmti_env);
        if (entry != NULL)
        {
            orig_fn = entry->orig_fn;
            orig_cflh = __atomic_load_n(&entry->orig_cflh, __ATOMIC_ACQUIRE);
        }
        else
        {
            orig_fn = __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
        }
    }
    ReleaseSRWLockShared(&st->lock);

    /* Secondary identification paths: class_being_redefined signature, then ClassFile parser when name is NULL/empty. */
    if (class_being_redefined != NULL
        && jclass_is_protected_unlocked(jvmti_env, orig_fn, snap, class_being_redefined))
    {
        return;
    }
    if ((name == NULL || name[0] == '\0') && class_data != NULL && class_data_len > 0)
    {
        const char *cf_name = NULL;
        size_t cf_len = 0u;
        if (parse_classfile_this_class(class_data, (size_t)class_data_len, &cf_name, &cf_len)
            && name_is_protected(snap, cf_name, cf_len))
        {
            return;
        }
    }

    if (orig_cflh != NULL && orig_cflh != &spore_cflh_proxy)
    {
        orig_cflh(jvmti_env,
                  jni_env,
                  class_being_redefined,
                  loader,
                  name,
                  protection_domain,
                  class_data_len,
                  class_data,
                  new_class_data_len,
                  new_class_data);
    }
}

static jvmtiError JNICALL wrapped_SetEventCallbacks(jvmtiEnv *env,
                                                    const jvmtiEventCallbacks *callbacks,
                                                    jint size_of_callbacks)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    const struct jvmtiInterface_1_ *orig_fn = NULL;
    size_t cflh_end = offsetof(jvmtiEventCallbacks, ClassFileLoadHook)
                    + sizeof(jvmtiEventClassFileLoadHook);
    unsigned char stack_buf[sizeof(jvmtiEventCallbacks)];
    unsigned char *copy_buf = NULL;
    int heap_allocated = 0;
    jvmtiEventClassFileLoadHook incoming = NULL;
    jvmtiEventClassFileLoadHook prev_cflh = NULL;
    int published_incoming = 0;
    jvmtiError err;

    if (st == NULL)
    {
        st = get_or_init_shared_state();
        if (st == NULL)
        {
            return JVMTI_ERROR_INTERNAL;
        }
    }

    AcquireSRWLockShared(&st->lock);
    {
        SporeWrappedEnv *entry = find_wrapped_locked(st, env);
        orig_fn = (entry != NULL) ? entry->orig_fn : __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
    }
    ReleaseSRWLockShared(&st->lock);

    if (orig_fn == NULL || orig_fn->SetEventCallbacks == NULL)
    {
        return JVMTI_ERROR_INTERNAL;
    }

    if (size_of_callbacks < 0)
    {
        return orig_fn->SetEventCallbacks(env, callbacks, size_of_callbacks);
    }

    if (callbacks == NULL)
    {
        err = orig_fn->SetEventCallbacks(env, NULL, size_of_callbacks);
        if (err == JVMTI_ERROR_NONE)
        {
            AcquireSRWLockExclusive(&st->lock);
            {
                SporeWrappedEnv *entry = find_wrapped_locked(st, env);
                if (entry != NULL)
                {
                    __atomic_store_n(&entry->orig_cflh,
                                     (jvmtiEventClassFileLoadHook)NULL,
                                     __ATOMIC_RELEASE);
                }
            }
            ReleaseSRWLockExclusive(&st->lock);
        }
        return err;
    }

    if ((size_t)size_of_callbacks <= sizeof(stack_buf))
    {
        copy_buf = stack_buf;
    }
    else
    {
        size_t alloc_len = (size_t)size_of_callbacks;
        if (alloc_len > (size_t)1048576u)
        {
            /* HotSpot only reads up to sizeof(jvmtiEventCallbacks) bytes. */
            alloc_len = sizeof(jvmtiEventCallbacks);
            size_of_callbacks = (jint)alloc_len;
        }
        copy_buf = (unsigned char *)HeapAlloc(GetProcessHeap(), 0u, alloc_len);
        if (copy_buf == NULL)
        {
            return JVMTI_ERROR_OUT_OF_MEMORY;
        }
        heap_allocated = 1;
    }

    if (size_of_callbacks > 0)
    {
        memcpy(copy_buf, callbacks, (size_t)size_of_callbacks);
    }

    if ((size_t)size_of_callbacks >= cflh_end)
    {
        memcpy(&incoming,
               copy_buf + offsetof(jvmtiEventCallbacks, ClassFileLoadHook),
               sizeof(incoming));
    }

    if (incoming != NULL)
    {
        jvmtiEventClassFileLoadHook proxy_ptr = &spore_cflh_proxy;
        int should_substitute = 0;

        if (incoming == &spore_cflh_proxy)
        {
            should_substitute = 1;
        }
        else
        {
            AcquireSRWLockExclusive(&st->lock);
            {
                SporeWrappedEnv *entry = find_wrapped_locked(st, env);
                if (entry != NULL)
                {
                    prev_cflh = __atomic_load_n(&entry->orig_cflh, __ATOMIC_ACQUIRE);
                    __atomic_store_n(&entry->orig_cflh, incoming, __ATOMIC_RELEASE);
                    published_incoming = 1;
                    should_substitute = 1;
                }
            }
            ReleaseSRWLockExclusive(&st->lock);
        }

        if (should_substitute)
        {
            memcpy(copy_buf + offsetof(jvmtiEventCallbacks, ClassFileLoadHook),
                   &proxy_ptr,
                   sizeof(proxy_ptr));
        }

        err = orig_fn->SetEventCallbacks(env,
                                         (const jvmtiEventCallbacks *)copy_buf,
                                         size_of_callbacks);
        if (err != JVMTI_ERROR_NONE && published_incoming)
        {
            AcquireSRWLockExclusive(&st->lock);
            {
                SporeWrappedEnv *entry = find_wrapped_locked(st, env);
                if (entry != NULL)
                {
                    jvmtiEventClassFileLoadHook expected = incoming;
                    __atomic_compare_exchange_n(&entry->orig_cflh,
                                                &expected,
                                                prev_cflh,
                                                0,
                                                __ATOMIC_RELEASE,
                                                __ATOMIC_RELAXED);
                }
            }
            ReleaseSRWLockExclusive(&st->lock);
        }
    }
    else
    {
        err = orig_fn->SetEventCallbacks(env,
                                         (const jvmtiEventCallbacks *)copy_buf,
                                         size_of_callbacks);
        if (err == JVMTI_ERROR_NONE)
        {
            AcquireSRWLockExclusive(&st->lock);
            {
                SporeWrappedEnv *entry = find_wrapped_locked(st, env);
                if (entry != NULL)
                {
                    __atomic_store_n(&entry->orig_cflh,
                                     (jvmtiEventClassFileLoadHook)NULL,
                                     __ATOMIC_RELEASE);
                }
            }
            ReleaseSRWLockExclusive(&st->lock);
        }
    }

    if (heap_allocated)
    {
        HeapFree(GetProcessHeap(), 0u, copy_buf);
    }
    return err;
}

static jvmtiError JNICALL wrapped_RetransformClasses(jvmtiEnv *env,
                                                     jint class_count,
                                                     const jclass *classes)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    const struct jvmtiInterface_1_ *orig_fn = NULL;
    const SporePrefixSnapshot *snap;
    jclass stack_out[64];
    jclass *out = stack_out;
    int heap_allocated = 0;
    jint out_count = 0;
    jint i;
    jvmtiError err;

    if (st == NULL)
    {
        st = get_or_init_shared_state();
        if (st == NULL)
        {
            return JVMTI_ERROR_INTERNAL;
        }
    }

    AcquireSRWLockShared(&st->lock);
    {
        SporeWrappedEnv *entry = find_wrapped_locked(st, env);
        orig_fn = (entry != NULL) ? entry->orig_fn : __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
    }
    ReleaseSRWLockShared(&st->lock);

    if (orig_fn == NULL || orig_fn->RetransformClasses == NULL)
    {
        return JVMTI_ERROR_INTERNAL;
    }

    if (class_count <= 0 || classes == NULL)
    {
        return orig_fn->RetransformClasses(env, class_count, classes);
    }

    snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);
    if (snap == NULL || snap->count == 0u)
    {
        return orig_fn->RetransformClasses(env, class_count, classes);
    }

    if ((size_t)class_count > (sizeof(stack_out) / sizeof(stack_out[0])))
    {
        out = (jclass *)HeapAlloc(GetProcessHeap(), 0u, (size_t)class_count * sizeof(jclass));
        if (out == NULL)
        {
            return JVMTI_ERROR_OUT_OF_MEMORY;
        }
        heap_allocated = 1;
    }

    for (i = 0; i < class_count; ++i)
    {
        if (classes[i] != NULL && jclass_is_protected_unlocked(env, orig_fn, snap, classes[i]))
        {
            continue;
        }
        out[out_count++] = classes[i];
    }

    if (out_count == 0)
    {
        jvmtiCapabilities caps;
        memset(&caps, 0, sizeof(caps));
        err = orig_fn->GetCapabilities(env, &caps);
        if (err == JVMTI_ERROR_NONE && !caps.can_retransform_classes)
        {
            err = JVMTI_ERROR_MUST_POSSESS_CAPABILITY;
        }
    }
    else
    {
        err = orig_fn->RetransformClasses(env, out_count, out);
    }

    if (heap_allocated)
    {
        HeapFree(GetProcessHeap(), 0u, out);
    }
    return err;
}

static jvmtiError JNICALL wrapped_RedefineClasses(jvmtiEnv *env,
                                                  jint class_count,
                                                  const jvmtiClassDefinition *class_definitions)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    const struct jvmtiInterface_1_ *orig_fn = NULL;
    const SporePrefixSnapshot *snap;
    jvmtiClassDefinition stack_out[32];
    jvmtiClassDefinition *out = stack_out;
    int heap_allocated = 0;
    jint out_count = 0;
    jint i;
    jvmtiError err;

    if (st == NULL)
    {
        st = get_or_init_shared_state();
        if (st == NULL)
        {
            return JVMTI_ERROR_INTERNAL;
        }
    }

    AcquireSRWLockShared(&st->lock);
    {
        SporeWrappedEnv *entry = find_wrapped_locked(st, env);
        orig_fn = (entry != NULL) ? entry->orig_fn : __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
    }
    ReleaseSRWLockShared(&st->lock);

    if (orig_fn == NULL || orig_fn->RedefineClasses == NULL)
    {
        return JVMTI_ERROR_INTERNAL;
    }

    if (class_count <= 0 || class_definitions == NULL)
    {
        return orig_fn->RedefineClasses(env, class_count, class_definitions);
    }

    snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);
    if (snap == NULL || snap->count == 0u)
    {
        return orig_fn->RedefineClasses(env, class_count, class_definitions);
    }

    if ((size_t)class_count > (sizeof(stack_out) / sizeof(stack_out[0])))
    {
        out = (jvmtiClassDefinition *)HeapAlloc(GetProcessHeap(),
                                                0u,
                                                (size_t)class_count * sizeof(jvmtiClassDefinition));
        if (out == NULL)
        {
            return JVMTI_ERROR_OUT_OF_MEMORY;
        }
        heap_allocated = 1;
    }

    for (i = 0; i < class_count; ++i)
    {
        int blocked = 0;
        if (class_definitions[i].klass != NULL
            && jclass_is_protected_unlocked(env, orig_fn, snap, class_definitions[i].klass))
        {
            blocked = 1;
        }
        if (!blocked
            && class_definitions[i].class_bytes != NULL
            && class_definitions[i].class_byte_count > 0)
        {
            const char *cf_name = NULL;
            size_t cf_len = 0u;
            if (parse_classfile_this_class(class_definitions[i].class_bytes,
                                           (size_t)class_definitions[i].class_byte_count,
                                           &cf_name,
                                           &cf_len)
                && name_is_protected(snap, cf_name, cf_len))
            {
                blocked = 1;
            }
        }
        if (!blocked)
        {
            out[out_count++] = class_definitions[i];
        }
    }

    if (out_count == 0)
    {
        jvmtiCapabilities caps;
        memset(&caps, 0, sizeof(caps));
        err = orig_fn->GetCapabilities(env, &caps);
        if (err == JVMTI_ERROR_NONE && !caps.can_redefine_classes)
        {
            err = JVMTI_ERROR_MUST_POSSESS_CAPABILITY;
        }
    }
    else
    {
        err = orig_fn->RedefineClasses(env, out_count, out);
    }

    if (heap_allocated)
    {
        HeapFree(GetProcessHeap(), 0u, out);
    }
    return err;
}

static jvmtiError JNICALL wrapped_DisposeEnvironment(jvmtiEnv *env)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    const struct jvmtiInterface_1_ *orig_fn = NULL;

    if (st == NULL)
    {
        st = get_or_init_shared_state();
        if (st == NULL)
        {
            return JVMTI_ERROR_INTERNAL;
        }
    }

    AcquireSRWLockExclusive(&st->lock);
    {
        SporeWrappedEnv *entry = find_wrapped_locked(st, env);
        if (entry != NULL)
        {
            orig_fn = entry->orig_fn;
            if (env != NULL && orig_fn != NULL)
            {
                atomic_store_uptr_at(env, 0u, (uintptr_t)orig_fn);
            }
            __atomic_store_n(&entry->orig_cflh,
                             (jvmtiEventClassFileLoadHook)NULL,
                             __ATOMIC_RELEASE);
            entry->env = NULL;
            entry->orig_fn = NULL;
            entry->in_use = 0;
        }
        else
        {
            orig_fn = __atomic_load_n(&st->orig_jvmti_functions, __ATOMIC_ACQUIRE);
        }
    }
    ReleaseSRWLockExclusive(&st->lock);

    if (orig_fn == NULL || orig_fn->DisposeEnvironment == NULL)
    {
        return JVMTI_ERROR_INTERNAL;
    }
    return orig_fn->DisposeEnvironment(env);
}

/* ------------------------------------------------------------------------- */
/* Dynamic HotSpot JvmtiEnvBase Layout & _head_environment Probing           */
/* ------------------------------------------------------------------------- */

static void JNICALL probe_sentinel_vminit(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread)
{
    (void)jvmti_env;
    (void)jni_env;
    (void)thread;
    g_probe_sentinel_sink = 1;
}

static void JNICALL probe_sentinel_cflh_1(jvmtiEnv *jvmti_env,
                                          JNIEnv *jni_env,
                                          jclass class_being_redefined,
                                          jobject loader,
                                          const char *name,
                                          jobject protection_domain,
                                          jint class_data_len,
                                          const unsigned char *class_data,
                                          jint *new_class_data_len,
                                          unsigned char **new_class_data)
{
    (void)jvmti_env;
    (void)jni_env;
    (void)class_being_redefined;
    (void)loader;
    (void)name;
    (void)protection_domain;
    (void)class_data_len;
    (void)class_data;
    (void)new_class_data_len;
    (void)new_class_data;
    g_probe_sentinel_sink = 2;
}

static void JNICALL probe_sentinel_cflh_2(jvmtiEnv *jvmti_env,
                                          JNIEnv *jni_env,
                                          jclass class_being_redefined,
                                          jobject loader,
                                          const char *name,
                                          jobject protection_domain,
                                          jint class_data_len,
                                          const unsigned char *class_data,
                                          jint *new_class_data_len,
                                          unsigned char **new_class_data)
{
    (void)jvmti_env;
    (void)jni_env;
    (void)class_being_redefined;
    (void)loader;
    (void)name;
    (void)protection_domain;
    (void)class_data_len;
    (void)class_data;
    (void)new_class_data_len;
    (void)new_class_data;
    g_probe_sentinel_sink = 3;
}

static int probe_chain_hits_abc(uintptr_t head,
                                size_t off_magic,
                                size_t off_next,
                                size_t env_min_size,
                                jvmtiEnv *pA,
                                jvmtiEnv *pB,
                                jvmtiEnv *pC,
                                size_t *out_live_count)
{
    uintptr_t cur = head;
    uintptr_t slow = head;
    unsigned int steps = 0u;
    int stage = 0;
    size_t live = 0u;

    if (!is_plausible_user_ptr(head))
    {
        return 0;
    }

    while (cur != 0u)
    {
        uint32_t magic;

        if (steps >= SPORE_MAX_CHAIN_WALK)
        {
            return 0;
        }
        if (!is_plausible_user_ptr(cur) || !is_readable_range((const void *)cur, env_min_size))
        {
            return 0;
        }
        magic = read_u32_at((const void *)cur, off_magic);
        if (magic != SPORE_JVMTI_MAGIC_LIVE && magic != SPORE_JVMTI_MAGIC_DISPOSED)
        {
            return 0;
        }
        if (magic == SPORE_JVMTI_MAGIC_LIVE)
        {
            live++;
        }

        if (stage == 0 && cur == (uintptr_t)pA)
        {
            stage = 1;
        }
        else if (stage == 1 && cur == (uintptr_t)pB)
        {
            stage = 2;
        }
        else if (stage == 2 && cur == (uintptr_t)pC)
        {
            stage = 3;
        }

        cur = read_uptr_at((const void *)cur, off_next);
        steps++;
        if ((steps & 1u) == 0u && slow != 0u)
        {
            slow = read_uptr_at((const void *)slow, off_next);
        }
        if (cur != 0u && cur == slow)
        {
            /* Cycle detected. */
            return 0;
        }
    }

    if (stage == 3)
    {
        if (out_live_count != NULL)
        {
            *out_live_count = live;
        }
        return 1;
    }
    return 0;
}

static int probe_find_head_environment(JavaVM *vm,
                                       const struct JNIInvokeInterface_ *orig_vm_fn,
                                       size_t off_magic,
                                       size_t off_next,
                                       size_t env_min_size,
                                       jvmtiEnv *pA,
                                       jvmtiEnv *pB,
                                       jvmtiEnv *pC,
                                       uintptr_t *out_head_slot,
                                       size_t *out_live_count)
{
    HMODULE jvm_mod = NULL;
    const IMAGE_DOS_HEADER *dos;
    const IMAGE_NT_HEADERS64 *nt;
    const IMAGE_SECTION_HEADER *sections;
    WORD sec_count;
    WORD s;
    uintptr_t found_slot = 0u;
    size_t found_live = 0u;
    unsigned int head_hits = 0u;

    if (!GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                            | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            (LPCSTR)(uintptr_t)vm,
                            &jvm_mod)
        || jvm_mod == NULL)
    {
        if (!GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                                | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                                (LPCSTR)(uintptr_t)orig_vm_fn,
                                &jvm_mod)
            || jvm_mod == NULL)
        {
            return 0;
        }
    }

    if (!is_readable_range((const void *)jvm_mod, sizeof(IMAGE_DOS_HEADER)))
    {
        return 0;
    }
    dos = (const IMAGE_DOS_HEADER *)jvm_mod;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew <= 0 || dos->e_lfanew > 0x100000)
    {
        return 0;
    }
    nt = (const IMAGE_NT_HEADERS64 *)((const unsigned char *)jvm_mod + (size_t)dos->e_lfanew);
    if (!is_readable_range(nt, sizeof(IMAGE_NT_HEADERS64)))
    {
        return 0;
    }
    if (nt->Signature != IMAGE_NT_SIGNATURE
        || nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC)
    {
        return 0;
    }

    sec_count = nt->FileHeader.NumberOfSections;
    if (sec_count == 0u || sec_count > 256u)
    {
        return 0;
    }
    sections = IMAGE_FIRST_SECTION(nt);
    if (!is_readable_range(sections, (size_t)sec_count * sizeof(IMAGE_SECTION_HEADER)))
    {
        return 0;
    }

    for (s = 0; s < sec_count; ++s)
    {
        size_t sec_size;
        uintptr_t sec_start;
        uintptr_t sec_end;
        uintptr_t cursor;

        if ((sections[s].Characteristics & IMAGE_SCN_MEM_WRITE) == 0u)
        {
            continue;
        }
        sec_size = sections[s].Misc.VirtualSize != 0u
                 ? (size_t)sections[s].Misc.VirtualSize
                 : (size_t)sections[s].SizeOfRawData;
        if (sec_size < sizeof(uintptr_t))
        {
            continue;
        }
        sec_start = (uintptr_t)jvm_mod + (uintptr_t)sections[s].VirtualAddress;
        sec_end = sec_start + sec_size;
        if (sec_end <= sec_start)
        {
            continue;
        }

        cursor = sec_start;
        while (cursor + sizeof(uintptr_t) <= sec_end)
        {
            MEMORY_BASIC_INFORMATION mbi;
            uintptr_t region_end;
            uintptr_t scan_end;
            uintptr_t addr;

            if (VirtualQuery((LPCVOID)cursor, &mbi, sizeof(mbi)) != sizeof(mbi))
            {
                break;
            }
            region_end = (uintptr_t)mbi.BaseAddress + mbi.RegionSize;
            if (region_end <= cursor)
            {
                break;
            }
            scan_end = region_end < sec_end ? region_end : sec_end;

            if (mbi.State == MEM_COMMIT && is_page_readable(mbi.Protect))
            {
                addr = (cursor + (sizeof(uintptr_t) - 1u)) & ~(uintptr_t)(sizeof(uintptr_t) - 1u);
                while (addr + sizeof(uintptr_t) <= scan_end)
                {
                    uintptr_t candidate = read_uptr_at((const void *)addr, 0u);
                    if (is_plausible_user_ptr(candidate)
                        && is_readable_range((const void *)candidate, env_min_size))
                    {
                        uint32_t m = read_u32_at((const void *)candidate, off_magic);
                        if (m == SPORE_JVMTI_MAGIC_LIVE || m == SPORE_JVMTI_MAGIC_DISPOSED)
                        {
                            size_t live = 0u;
                            if (probe_chain_hits_abc(candidate,
                                                     off_magic,
                                                     off_next,
                                                     env_min_size,
                                                     pA,
                                                     pB,
                                                     pC,
                                                     &live))
                            {
                                found_slot = addr;
                                found_live = live;
                                head_hits++;
                                if (head_hits > 1u)
                                {
                                    return 0;
                                }
                            }
                        }
                    }
                    addr += sizeof(uintptr_t);
                }
            }

            cursor = region_end;
        }
    }

    if (head_hits != 1u)
    {
        return 0;
    }
    *out_head_slot = found_slot;
    if (out_live_count != NULL)
    {
        *out_live_count = found_live;
    }
    return 1;
}

static int is_probe_env(jvmtiEnv *env, jvmtiEnv *const *probes, size_t probe_count)
{
    size_t i;
    for (i = 0; i < probe_count; ++i)
    {
        if (probes[i] == env)
        {
            return 1;
        }
    }
    return 0;
}

static int install_filter_under_mutex(SporeJvmtiFilterState *st,
                                      JavaVM *vm,
                                      SporePrefixSnapshot *snap)
{
    const struct JNIInvokeInterface_ *orig_vm_fn;
    const struct jvmtiInterface_1_ *orig_jvmti_fn = NULL;
    jvmtiEnv *all_probes[SPORE_MAX_PROBE_ATTEMPTS * 3u];
    size_t all_probe_count = 0u;
    jvmtiEnv *pA = NULL;
    jvmtiEnv *pB = NULL;
    jvmtiEnv *pC = NULL;
    size_t off_magic = 0u;
    size_t off_next = 0u;
    size_t off_vminit = 0u;
    size_t off_cflh = 0u;
    size_t env_min_size = 0u;
    uintptr_t head_slot = 0u;
    size_t live_count = 0u;
    unsigned int attempt;
    int found_layout = 0;
    size_t cb_delta = offsetof(jvmtiEventCallbacks, ClassFileLoadHook)
                    - offsetof(jvmtiEventCallbacks, VMInit);
    jvmtiEventCallbacks cb1;
    jvmtiEventCallbacks cb2;
    jvmtiEventCallbacks cb0;
    unsigned int cflh_hits = 0u;
    size_t off;
    HMODULE self_mod = NULL;
    int success = 0;

    if (__atomic_load_n(&st->installed, __ATOMIC_ACQUIRE) != 0)
    {
        publish_prefix_snapshot(st, snap);
        return 1;
    }

    if (vm == NULL || !is_writable_range(vm, sizeof(void *)))
    {
        HeapFree(GetProcessHeap(), 0u, snap);
        return 0;
    }
    orig_vm_fn = *vm;
    if (orig_vm_fn == NULL
        || !is_readable_range(orig_vm_fn, sizeof(struct JNIInvokeInterface_))
        || orig_vm_fn->GetEnv == NULL)
    {
        HeapFree(GetProcessHeap(), 0u, snap);
        return 0;
    }

    /* Ensure the three sentinel functions have distinct addresses (no ICF collapse). */
    if ((uintptr_t)&probe_sentinel_cflh_1 == (uintptr_t)&probe_sentinel_cflh_2
        || (uintptr_t)&probe_sentinel_vminit == (uintptr_t)&probe_sentinel_cflh_1
        || (uintptr_t)&probe_sentinel_vminit == (uintptr_t)&probe_sentinel_cflh_2)
    {
        HeapFree(GetProcessHeap(), 0u, snap);
        return 0;
    }

    /* Step 1: Probe off_magic and off_next using triples (pA, pB, pC), keeping all probes alive. */
    for (attempt = 0u; attempt < SPORE_MAX_PROBE_ATTEMPTS; ++attempt)
    {
        jvmtiEnv *a = NULL;
        jvmtiEnv *b = NULL;
        jvmtiEnv *c = NULL;
        unsigned int magic_hits = 0u;
        unsigned int next_hits = 0u;
        size_t cand_magic = 0u;
        size_t cand_next = 0u;

        if (orig_vm_fn->GetEnv(vm, (void **)&a, JVMTI_VERSION_1_2) != JNI_OK || a == NULL)
        {
            goto cleanup;
        }
        all_probes[all_probe_count++] = a;

        if (orig_vm_fn->GetEnv(vm, (void **)&b, JVMTI_VERSION_1_2) != JNI_OK || b == NULL)
        {
            goto cleanup;
        }
        all_probes[all_probe_count++] = b;

        if (orig_vm_fn->GetEnv(vm, (void **)&c, JVMTI_VERSION_1_2) != JNI_OK || c == NULL)
        {
            goto cleanup;
        }
        all_probes[all_probe_count++] = c;

        if (a == b || b == c || a == c)
        {
            goto cleanup;
        }
        if (*a == NULL || *a != *b || *b != *c)
        {
            goto cleanup;
        }
        orig_jvmti_fn = *a;
        if (!is_readable_range(orig_jvmti_fn, sizeof(struct jvmtiInterface_1_)))
        {
            goto cleanup;
        }

        for (off = 8u; off + 8u <= SPORE_SCAN_MAGIC_MAX; off += 4u)
        {
            if (!is_readable_range((const unsigned char *)a + off, 8u)
                || !is_readable_range((const unsigned char *)b + off, 8u)
                || !is_readable_range((const unsigned char *)c + off, 8u))
            {
                break;
            }
            if (read_u32_at(a, off) == SPORE_JVMTI_MAGIC_LIVE
                && read_u32_at(b, off) == SPORE_JVMTI_MAGIC_LIVE
                && read_u32_at(c, off) == SPORE_JVMTI_MAGIC_LIVE
                && read_u32_at(a, off + 4u) == (uint32_t)JVMTI_VERSION_1_2
                && read_u32_at(b, off + 4u) == (uint32_t)JVMTI_VERSION_1_2
                && read_u32_at(c, off + 4u) == (uint32_t)JVMTI_VERSION_1_2)
            {
                cand_magic = off;
                magic_hits++;
            }
        }
        if (magic_hits != 1u)
        {
            goto cleanup;
        }

        for (off = 8u; off + sizeof(uintptr_t) <= SPORE_SCAN_NEXT_MAX; off += sizeof(uintptr_t))
        {
            if (!is_readable_range((const unsigned char *)a + off, sizeof(uintptr_t))
                || !is_readable_range((const unsigned char *)b + off, sizeof(uintptr_t))
                || !is_readable_range((const unsigned char *)c + off, sizeof(uintptr_t)))
            {
                break;
            }
            if (read_uptr_at(a, off) == (uintptr_t)b
                && read_uptr_at(b, off) == (uintptr_t)c)
            {
                cand_next = off;
                next_hits++;
            }
        }

        if (next_hits == 1u && cand_next != cand_magic)
        {
            pA = a;
            pB = b;
            pC = c;
            off_magic = cand_magic;
            off_next = cand_next;
            found_layout = 1;
            break;
        }
        if (next_hits > 1u)
        {
            goto cleanup;
        }
        /* next_hits == 0: possible concurrent env insertion between pA/pB/pC; retry. */
    }

    if (!found_layout || orig_jvmti_fn == NULL)
    {
        goto cleanup;
    }

    /* Step 2: Probe off_cflh via two-phase SetEventCallbacks sentinel verification. */
    memset(&cb1, 0, sizeof(cb1));
    cb1.VMInit = &probe_sentinel_vminit;
    cb1.ClassFileLoadHook = &probe_sentinel_cflh_1;
    if (orig_jvmti_fn->SetEventCallbacks(pA, &cb1, (jint)sizeof(cb1)) != JVMTI_ERROR_NONE)
    {
        goto cleanup;
    }

    for (off = 8u; off + cb_delta + sizeof(uintptr_t) <= SPORE_SCAN_CFLH_MAX; off += sizeof(uintptr_t))
    {
        if (!is_readable_range((const unsigned char *)pA + off, cb_delta + sizeof(uintptr_t)))
        {
            break;
        }
        if (read_uptr_at(pA, off) == (uintptr_t)&probe_sentinel_vminit
            && read_uptr_at(pA, off + cb_delta) == (uintptr_t)&probe_sentinel_cflh_1)
        {
            off_vminit = off;
            off_cflh = off + cb_delta;
            cflh_hits++;
        }
    }

    memset(&cb0, 0, sizeof(cb0));
    if (cflh_hits != 1u || off_cflh == off_magic || off_cflh == off_next)
    {
        orig_jvmti_fn->SetEventCallbacks(pA, &cb0, (jint)sizeof(cb0));
        goto cleanup;
    }

    cb2 = cb1;
    cb2.ClassFileLoadHook = &probe_sentinel_cflh_2;
    if (orig_jvmti_fn->SetEventCallbacks(pA, &cb2, (jint)sizeof(cb2)) != JVMTI_ERROR_NONE
        || read_uptr_at(pA, off_vminit) != (uintptr_t)&probe_sentinel_vminit
        || read_uptr_at(pA, off_cflh) != (uintptr_t)&probe_sentinel_cflh_2)
    {
        orig_jvmti_fn->SetEventCallbacks(pA, &cb0, (jint)sizeof(cb0));
        goto cleanup;
    }

    if (orig_jvmti_fn->SetEventCallbacks(pA, &cb0, (jint)sizeof(cb0)) != JVMTI_ERROR_NONE
        || read_uptr_at(pA, off_cflh) != 0u)
    {
        goto cleanup;
    }

    /* Step 3: Compute dynamic min env size and locate unique _head_environment in jvm.dll. */
    env_min_size = off_magic + 8u;
    if (off_next + sizeof(uintptr_t) > env_min_size)
    {
        env_min_size = off_next + sizeof(uintptr_t);
    }
    if (off_cflh + sizeof(uintptr_t) > env_min_size)
    {
        env_min_size = off_cflh + sizeof(uintptr_t);
    }

    if (!probe_find_head_environment(vm,
                                     orig_vm_fn,
                                     off_magic,
                                     off_next,
                                     env_min_size,
                                     pA,
                                     pB,
                                     pC,
                                     &head_slot,
                                     &live_count))
    {
        goto cleanup;
    }

    /* Step 4: Pre-allocate wrapped table capacity and pin this DLL permanently before mutating memory. */
    AcquireSRWLockExclusive(&st->lock);
    {
        size_t needed = live_count + SPORE_INITIAL_WRAPPED_CAP;
        int ok = ensure_wrapped_capacity_locked(st, needed);
        ReleaseSRWLockExclusive(&st->lock);
        if (!ok)
        {
            goto cleanup;
        }
    }

    if (!GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                            | GET_MODULE_HANDLE_EX_FLAG_PIN,
                            (LPCSTR)(uintptr_t)&wrapped_GetEnv,
                            &self_mod)
        || self_mod == NULL)
    {
        goto cleanup;
    }

    /* Step 5: Publish immutable configuration and shadow tables before activating hooks. */
    st->vm = vm;
    st->off_magic = off_magic;
    st->off_next = off_next;
    st->off_cflh = off_cflh;
    st->env_min_size = env_min_size;
    st->head_env_slot = head_slot;

    memcpy(&st->shadow_vm_functions, orig_vm_fn, sizeof(st->shadow_vm_functions));
    st->shadow_vm_functions.GetEnv = &wrapped_GetEnv;

    memcpy(&st->shadow_jvmti_functions, orig_jvmti_fn, sizeof(st->shadow_jvmti_functions));
    st->shadow_jvmti_functions.SetEventCallbacks = &wrapped_SetEventCallbacks;
    st->shadow_jvmti_functions.RetransformClasses = &wrapped_RetransformClasses;
    st->shadow_jvmti_functions.RedefineClasses = &wrapped_RedefineClasses;
    st->shadow_jvmti_functions.DisposeEnvironment = &wrapped_DisposeEnvironment;

    publish_prefix_snapshot(st, snap);
    snap = NULL; /* ownership transferred */

    __atomic_store_n(&st->orig_jvmti_functions, orig_jvmti_fn, __ATOMIC_RELEASE);
    __atomic_store_n(&st->orig_vm_functions, orig_vm_fn, __ATOMIC_RELEASE);

    /* Step 6: Atomically swap *vm first to eliminate any GetEnv leak window, then walk _head_environment. */
    atomic_store_uptr_at(vm, 0u, (uintptr_t)&st->shadow_vm_functions);

    {
        uintptr_t cur = atomic_load_uptr_at((const void *)head_slot, 0u);
        uintptr_t slow = cur;
        unsigned int steps = 0u;

        while (cur != 0u && steps < SPORE_MAX_CHAIN_WALK)
        {
            uint32_t magic;
            uintptr_t next_env;

            if (!is_plausible_user_ptr(cur) || !is_readable_range((const void *)cur, env_min_size))
            {
                break;
            }
            magic = read_u32_at((const void *)cur, off_magic);
            if (magic != SPORE_JVMTI_MAGIC_LIVE && magic != SPORE_JVMTI_MAGIC_DISPOSED)
            {
                break;
            }
            next_env = atomic_load_uptr_at((const void *)cur, off_next);

            if (magic == SPORE_JVMTI_MAGIC_LIVE
                && !is_probe_env((jvmtiEnv *)cur, all_probes, all_probe_count))
            {
                AcquireSRWLockExclusive(&st->lock);
                wrap_existing_env_locked(st, (jvmtiEnv *)cur, 1);
                ReleaseSRWLockExclusive(&st->lock);
            }

            cur = next_env;
            steps++;
            if ((steps & 1u) == 0u && slow != 0u)
            {
                slow = atomic_load_uptr_at((const void *)slow, off_next);
            }
            if (cur != 0u && cur == slow)
            {
                break;
            }
        }
    }

    __atomic_store_n(&st->installed, 1, __ATOMIC_RELEASE);
    success = 1;

cleanup:
    if (snap != NULL)
    {
        HeapFree(GetProcessHeap(), 0u, snap);
    }
    {
        size_t i;
        for (i = 0; i < all_probe_count; ++i)
        {
            if (all_probes[i] != NULL)
            {
                const struct jvmtiInterface_1_ *fn = orig_jvmti_fn != NULL ? orig_jvmti_fn : *all_probes[i];
                if (fn != NULL && fn->DisposeEnvironment != NULL)
                {
                    fn->DisposeEnvironment(all_probes[i]);
                }
            }
        }
    }
    return success;
}

/* ------------------------------------------------------------------------- */
/* Internal Helper APIs for SporeClassFileTransformer0.c and reference_scan.c */
/* ------------------------------------------------------------------------- */

jint spore_jvmti_open_internal_env(JavaVM *vm,
                                   jvmtiEnv **out,
                                   jint version,
                                   int persistent_whitelist)
{
    SporeJvmtiFilterState *st;
    const struct JNIInvokeInterface_ *orig_vm = NULL;
    jvmtiEnv *raw = NULL;
    jint rc;

    if (out != NULL)
    {
        *out = NULL;
    }
    if (vm == NULL || out == NULL || *vm == NULL)
    {
        return JNI_EINVAL;
    }

    st = get_or_init_shared_state();
    if (st != NULL)
    {
        orig_vm = __atomic_load_n(&st->orig_vm_functions, __ATOMIC_ACQUIRE);
    }

    if (orig_vm != NULL && orig_vm->GetEnv != NULL)
    {
        rc = orig_vm->GetEnv(vm, (void **)&raw, version);
    }
    else
    {
        rc = (*vm)->GetEnv(vm, (void **)&raw, version);
    }

    if (rc != JNI_OK || raw == NULL)
    {
        return rc;
    }

    if (st != NULL)
    {
        int need_lock = persistent_whitelist
                     || (orig_vm == NULL)
                     || (__atomic_load_n(&st->installed, __ATOMIC_ACQUIRE) == 0);
        if (need_lock)
        {
            AcquireSRWLockExclusive(&st->lock);
            if (persistent_whitelist)
            {
                add_whitelist_locked(st, raw);
            }
            /* If this env raced with concurrent installation and got wrapped, unwrap it cleanly. */
            {
                SporeWrappedEnv *entry = find_wrapped_locked(st, raw);
                if (entry != NULL)
                {
                    if (entry->orig_fn != NULL)
                    {
                        atomic_store_uptr_at(raw, 0u, (uintptr_t)entry->orig_fn);
                    }
                    __atomic_store_n(&entry->orig_cflh,
                                     (jvmtiEventClassFileLoadHook)NULL,
                                     __ATOMIC_RELEASE);
                    entry->env = NULL;
                    entry->orig_fn = NULL;
                    entry->in_use = 0;
                }
            }
            ReleaseSRWLockExclusive(&st->lock);
        }
    }

    *out = raw;
    return JNI_OK;
}

jvmtiError spore_jvmti_dispose_internal_env(jvmtiEnv *env)
{
    SporeJvmtiFilterState *st;
    const struct jvmtiInterface_1_ *dispose_fn = NULL;

    if (env == NULL)
    {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }

    st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    if (st == NULL)
    {
        st = get_or_init_shared_state();
    }

    if (st != NULL)
    {
        AcquireSRWLockExclusive(&st->lock);
        remove_whitelist_locked(st, env);
        {
            SporeWrappedEnv *entry = find_wrapped_locked(st, env);
            if (entry != NULL)
            {
                dispose_fn = entry->orig_fn;
                if (dispose_fn != NULL)
                {
                    atomic_store_uptr_at(env, 0u, (uintptr_t)dispose_fn);
                }
                __atomic_store_n(&entry->orig_cflh,
                                 (jvmtiEventClassFileLoadHook)NULL,
                                 __ATOMIC_RELEASE);
                entry->env = NULL;
                entry->orig_fn = NULL;
                entry->in_use = 0;
            }
        }
        ReleaseSRWLockExclusive(&st->lock);
    }

    if (dispose_fn == NULL)
    {
        dispose_fn = *env;
    }
    if (dispose_fn == NULL || dispose_fn->DisposeEnvironment == NULL)
    {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    return dispose_fn->DisposeEnvironment(env);
}

/* ------------------------------------------------------------------------- */
/* Native DefineClass IAT + Clean Bypass Trampoline Filter (Win64)           */
/* ------------------------------------------------------------------------- */

#define SPORE_DEFINE_PROLOGUE_READ_LEN 64u
#define SPORE_DEFINE_DIFF_SCAN_LEN     48u
#define SPORE_DEFINE_MIN_STOLEN_BYTES  16u
#define SPORE_DEFINE_MAX_STOLEN_BYTES  48u
#define SPORE_DEFINE_POST_VERIFY_LEN   16u
#define SPORE_DEFINE_TRAMP_SLOT_STRIDE 128u
#define SPORE_DEFINE_TRAMP_PAGE_SIZE   4096u

typedef struct SporeX64Insn {
    size_t length;
    int has_rip_rel;     /* ModRM mod==0 && rm==5 disp32 */
    int is_rel32_branch; /* E8 call rel32 or 0F 8x jcc rel32 */
    int unsupported_cf;  /* ret / rel8 branch / indirect call or jmp / E9 */
    size_t disp_offset;  /* offset of 4-byte RIP-relative displacement inside instruction */
} SporeX64Insn;

static int ascii_tolower_byte(unsigned char c)
{
    if (c >= 'A' && c <= 'Z')
    {
        return (int)(c + ('a' - 'A'));
    }
    return (int)c;
}

static int ascii_stricmp(const char *a, const char *b)
{
    size_t i = 0u;
    if (a == NULL || b == NULL)
    {
        return (a == b) ? 0 : 1;
    }
    for (;;)
    {
        int ca = ascii_tolower_byte((unsigned char)a[i]);
        int cb = ascii_tolower_byte((unsigned char)b[i]);
        if (ca != cb)
        {
            return ca - cb;
        }
        if (ca == 0)
        {
            return 0;
        }
        i++;
    }
}

static int pe_rva_to_file_offset(const IMAGE_SECTION_HEADER *sections,
                                 WORD num_sections,
                                 uint64_t file_size,
                                 uint32_t rva,
                                 size_t min_bytes,
                                 int require_exec,
                                 uint64_t *out_offset)
{
    WORD i;
    for (i = 0u; i < num_sections; ++i)
    {
        uint32_t va = sections[i].VirtualAddress;
        uint32_t raw_size = sections[i].SizeOfRawData;
        uint32_t raw_ptr = sections[i].PointerToRawData;
        if (raw_size == 0u || rva < va)
        {
            continue;
        }
        if ((uint64_t)rva - (uint64_t)va >= (uint64_t)raw_size)
        {
            continue;
        }
        if (require_exec && (sections[i].Characteristics & IMAGE_SCN_MEM_EXECUTE) == 0u)
        {
            return 0;
        }
        {
            uint32_t delta = rva - va;
            uint64_t foff = (uint64_t)raw_ptr + (uint64_t)delta;
            if ((size_t)(raw_size - delta) < min_bytes)
            {
                return 0;
            }
            if (foff > file_size || file_size - foff < (uint64_t)min_bytes)
            {
                return 0;
            }
            *out_offset = foff;
            return 1;
        }
    }
    return 0;
}

static int pe_find_export_rva_in_image(const unsigned char *file_base,
                                       uint64_t file_size,
                                       const IMAGE_NT_HEADERS64 *nt,
                                       const IMAGE_SECTION_HEADER *sections,
                                       WORD num_sections,
                                       const char *export_name,
                                       uint32_t *out_fn_rva)
{
    uint32_t exp_rva;
    uint32_t exp_size;
    uint64_t exp_off = 0u;
    IMAGE_EXPORT_DIRECTORY exp_dir;
    uint64_t names_off = 0u;
    uint64_t ords_off = 0u;
    uint64_t funcs_off = 0u;
    uint32_t lo;
    uint32_t hi;

    if (out_fn_rva == NULL || export_name == NULL)
    {
        return 0;
    }
    *out_fn_rva = 0u;

    if (nt->OptionalHeader.NumberOfRvaAndSizes <= IMAGE_DIRECTORY_ENTRY_EXPORT)
    {
        return 0;
    }
    exp_rva = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT].VirtualAddress;
    exp_size = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT].Size;
    if (exp_rva == 0u || exp_size < sizeof(IMAGE_EXPORT_DIRECTORY))
    {
        return 0;
    }
    if (!pe_rva_to_file_offset(sections, num_sections, file_size, exp_rva,
                               sizeof(IMAGE_EXPORT_DIRECTORY), 0, &exp_off))
    {
        return 0;
    }
    memcpy(&exp_dir, file_base + exp_off, sizeof(exp_dir));
    if (exp_dir.NumberOfNames == 0u || exp_dir.NumberOfFunctions == 0u
        || exp_dir.NumberOfNames > 262144u || exp_dir.NumberOfFunctions > 262144u)
    {
        return 0;
    }
    if (!pe_rva_to_file_offset(sections, num_sections, file_size, exp_dir.AddressOfNames,
                               (size_t)exp_dir.NumberOfNames * sizeof(uint32_t), 0, &names_off)
        || !pe_rva_to_file_offset(sections, num_sections, file_size, exp_dir.AddressOfNameOrdinals,
                                  (size_t)exp_dir.NumberOfNames * sizeof(uint16_t), 0, &ords_off)
        || !pe_rva_to_file_offset(sections, num_sections, file_size, exp_dir.AddressOfFunctions,
                                  (size_t)exp_dir.NumberOfFunctions * sizeof(uint32_t), 0, &funcs_off))
    {
        return 0;
    }

    /* Binary search sorted export name table (standard PE/COFF invariant). */
    lo = 0u;
    hi = exp_dir.NumberOfNames;
    while (lo < hi)
    {
        uint32_t mid = lo + ((hi - lo) >> 1);
        uint32_t name_rva = 0u;
        uint64_t name_off = 0u;
        size_t avail;
        size_t max_cmp;
        char name_buf[128];
        size_t k;
        int cmp;

        memcpy(&name_rva, file_base + names_off + (uint64_t)mid * sizeof(uint32_t), sizeof(name_rva));
        if (!pe_rva_to_file_offset(sections, num_sections, file_size, name_rva, 1u, 0, &name_off))
        {
            return 0;
        }
        avail = (size_t)(file_size - name_off);
        max_cmp = avail < (sizeof(name_buf) - 1u) ? avail : (sizeof(name_buf) - 1u);
        for (k = 0u; k < max_cmp; ++k)
        {
            char c = (char)file_base[name_off + k];
            name_buf[k] = c;
            if (c == '\0')
            {
                break;
            }
        }
        name_buf[k] = '\0';

        cmp = strcmp(name_buf, export_name);
        if (cmp == 0)
        {
            uint16_t ord = 0u;
            uint32_t fn_rva = 0u;
            memcpy(&ord, file_base + ords_off + (uint64_t)mid * sizeof(uint16_t), sizeof(ord));
            if (ord >= exp_dir.NumberOfFunctions)
            {
                return 0;
            }
            memcpy(&fn_rva, file_base + funcs_off + (uint64_t)ord * sizeof(uint32_t), sizeof(fn_rva));
            if (fn_rva == 0u || (fn_rva >= exp_rva && fn_rva < exp_rva + exp_size))
            {
                /* Missing or forwarded export: fail closed. */
                return 0;
            }
            *out_fn_rva = fn_rva;
            return 1;
        }
        if (cmp < 0)
        {
            lo = mid + 1u;
        }
        else
        {
            hi = mid;
        }
    }

    return 0;
}

static int pe_apply_base_relocs_for_range(const unsigned char *file_base,
                                          uint64_t file_size,
                                          const IMAGE_NT_HEADERS64 *nt,
                                          const IMAGE_SECTION_HEADER *sections,
                                          WORD num_sections,
                                          int64_t image_delta,
                                          uint32_t range_rva,
                                          unsigned char *buf,
                                          size_t buf_len)
{
    uint32_t reloc_rva;
    uint32_t reloc_size;
    uint64_t reloc_off = 0u;
    uint32_t cursor = 0u;

    if (image_delta == 0)
    {
        return 1;
    }
    if (nt->OptionalHeader.NumberOfRvaAndSizes <= IMAGE_DIRECTORY_ENTRY_BASERELOC)
    {
        return 1;
    }
    reloc_rva = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_BASERELOC].VirtualAddress;
    reloc_size = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_BASERELOC].Size;
    if (reloc_rva == 0u || reloc_size < sizeof(IMAGE_BASE_RELOCATION))
    {
        return 1;
    }
    if (!pe_rva_to_file_offset(sections, num_sections, file_size, reloc_rva,
                               reloc_size, 0, &reloc_off))
    {
        return 0;
    }

    while (cursor + sizeof(IMAGE_BASE_RELOCATION) <= reloc_size)
    {
        IMAGE_BASE_RELOCATION block;
        uint32_t entry_count;
        uint32_t i;

        memcpy(&block, file_base + reloc_off + cursor, sizeof(block));
        if (block.SizeOfBlock < sizeof(IMAGE_BASE_RELOCATION)
            || (block.SizeOfBlock & 1u) != 0u
            || block.SizeOfBlock > reloc_size - cursor)
        {
            break;
        }
        entry_count = (block.SizeOfBlock - (uint32_t)sizeof(IMAGE_BASE_RELOCATION)) / 2u;

        /* Only inspect entries when this 4KB page can overlap [range_rva, range_rva + buf_len). */
        if ((uint64_t)block.VirtualAddress + 4096u > (uint64_t)range_rva
            && (uint64_t)block.VirtualAddress < (uint64_t)range_rva + (uint64_t)buf_len)
        {
            const unsigned char *entries_ptr = file_base + reloc_off + cursor + sizeof(IMAGE_BASE_RELOCATION);
            for (i = 0u; i < entry_count; ++i)
            {
                uint16_t raw_entry = 0u;
                uint16_t type;
                uint32_t target_rva;
                memcpy(&raw_entry, entries_ptr + (size_t)i * 2u, sizeof(raw_entry));
                type = (uint16_t)(raw_entry >> 12);
                if (type == IMAGE_REL_BASED_ABSOLUTE)
                {
                    continue;
                }
                target_rva = block.VirtualAddress + (uint32_t)(raw_entry & 0x0FFFu);
                if ((uint64_t)target_rva + 8u > (uint64_t)range_rva
                    && (uint64_t)target_rva < (uint64_t)range_rva + (uint64_t)buf_len)
                {
                    if (type == IMAGE_REL_BASED_DIR64
                        && target_rva >= range_rva
                        && (size_t)(target_rva - range_rva) + 8u <= buf_len)
                    {
                        uint64_t val = 0u;
                        size_t boff = (size_t)(target_rva - range_rva);
                        memcpy(&val, buf + boff, sizeof(val));
                        val = (uint64_t)((int64_t)val + image_delta);
                        memcpy(buf + boff, &val, sizeof(val));
                    }
                    else
                    {
                        /* Partial or unsupported relocation overlapping prologue: fail closed. */
                        return 0;
                    }
                }
            }
        }

        cursor += block.SizeOfBlock;
    }

    return 1;
}

static int read_disk_jvm_exports_prologues(HMODULE h_jvm,
                                           uintptr_t *out_va_define_with_source,
                                           unsigned char out_disk_define_with_source[SPORE_DEFINE_PROLOGUE_READ_LEN],
                                           uintptr_t *out_va_lookup_define,
                                           unsigned char out_disk_lookup_define[SPORE_DEFINE_PROLOGUE_READ_LEN])
{
    wchar_t path_buf[4096];
    DWORD path_len;
    HANDLE hfile = INVALID_HANDLE_VALUE;
    HANDLE hmap = NULL;
    const unsigned char *file_base = NULL;
    LARGE_INTEGER file_size_li;
    uint64_t file_size;
    IMAGE_DOS_HEADER dos;
    IMAGE_NT_HEADERS64 nt;
    IMAGE_SECTION_HEADER sections[128];
    uint64_t sec_table_off;
    uint32_t rva_dws = 0u;
    uint32_t rva_ldc = 0u;
    uint64_t foff_dws = 0u;
    uint64_t foff_ldc = 0u;
    int64_t image_delta;
    int ok = 0;

    if (h_jvm == NULL || out_va_define_with_source == NULL || out_va_lookup_define == NULL)
    {
        return 0;
    }
    *out_va_define_with_source = 0u;
    *out_va_lookup_define = 0u;

    path_len = GetModuleFileNameW(h_jvm, path_buf, (DWORD)(sizeof(path_buf) / sizeof(path_buf[0])));
    if (path_len == 0u || path_len >= (DWORD)(sizeof(path_buf) / sizeof(path_buf[0])))
    {
        return 0;
    }

    hfile = CreateFileW(path_buf,
                        GENERIC_READ,
                        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                        NULL,
                        OPEN_EXISTING,
                        FILE_ATTRIBUTE_NORMAL,
                        NULL);
    if (hfile == INVALID_HANDLE_VALUE)
    {
        return 0;
    }

    if (!GetFileSizeEx(hfile, &file_size_li) || file_size_li.QuadPart < (LONGLONG)sizeof(IMAGE_DOS_HEADER))
    {
        goto cleanup;
    }
    file_size = (uint64_t)file_size_li.QuadPart;

    hmap = CreateFileMappingW(hfile, NULL, PAGE_READONLY, 0u, 0u, NULL);
    if (hmap == NULL)
    {
        goto cleanup;
    }
    file_base = (const unsigned char *)MapViewOfFile(hmap, FILE_MAP_READ, 0u, 0u, 0u);
    if (file_base == NULL)
    {
        goto cleanup;
    }

    memcpy(&dos, file_base, sizeof(dos));
    if (dos.e_magic != IMAGE_DOS_SIGNATURE
        || dos.e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER)
        || (uint64_t)dos.e_lfanew > file_size
        || file_size - (uint64_t)dos.e_lfanew < sizeof(IMAGE_NT_HEADERS64))
    {
        goto cleanup;
    }

    memcpy(&nt, file_base + (uint64_t)dos.e_lfanew, sizeof(nt));
    if (nt.Signature != IMAGE_NT_SIGNATURE
        || nt.FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64
        || nt.OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC
        || nt.FileHeader.NumberOfSections == 0u
        || nt.FileHeader.NumberOfSections > 128u)
    {
        goto cleanup;
    }

    sec_table_off = (uint64_t)dos.e_lfanew
                  + offsetof(IMAGE_NT_HEADERS64, OptionalHeader)
                  + (uint64_t)nt.FileHeader.SizeOfOptionalHeader;
    if (sec_table_off > file_size
        || file_size - sec_table_off < (uint64_t)nt.FileHeader.NumberOfSections * sizeof(IMAGE_SECTION_HEADER))
    {
        goto cleanup;
    }
    memcpy(sections,
           file_base + sec_table_off,
           (size_t)nt.FileHeader.NumberOfSections * sizeof(IMAGE_SECTION_HEADER));

    if (!pe_find_export_rva_in_image(file_base, file_size, &nt, sections,
                                     nt.FileHeader.NumberOfSections,
                                     "JVM_DefineClassWithSource", &rva_dws)
        || !pe_find_export_rva_in_image(file_base, file_size, &nt, sections,
                                        nt.FileHeader.NumberOfSections,
                                        "JVM_LookupDefineClass", &rva_ldc))
    {
        goto cleanup;
    }

    if (rva_dws >= nt.OptionalHeader.SizeOfImage
        || rva_ldc >= nt.OptionalHeader.SizeOfImage
        || nt.OptionalHeader.SizeOfImage - rva_dws < SPORE_DEFINE_PROLOGUE_READ_LEN
        || nt.OptionalHeader.SizeOfImage - rva_ldc < SPORE_DEFINE_PROLOGUE_READ_LEN)
    {
        goto cleanup;
    }

    if (!pe_rva_to_file_offset(sections, nt.FileHeader.NumberOfSections, file_size,
                               rva_dws, SPORE_DEFINE_PROLOGUE_READ_LEN, 1, &foff_dws)
        || !pe_rva_to_file_offset(sections, nt.FileHeader.NumberOfSections, file_size,
                                  rva_ldc, SPORE_DEFINE_PROLOGUE_READ_LEN, 1, &foff_ldc))
    {
        goto cleanup;
    }

    memcpy(out_disk_define_with_source, file_base + foff_dws, SPORE_DEFINE_PROLOGUE_READ_LEN);
    memcpy(out_disk_lookup_define, file_base + foff_ldc, SPORE_DEFINE_PROLOGUE_READ_LEN);

    image_delta = (int64_t)((uintptr_t)h_jvm - (uintptr_t)nt.OptionalHeader.ImageBase);
    if (!pe_apply_base_relocs_for_range(file_base, file_size, &nt, sections,
                                        nt.FileHeader.NumberOfSections, image_delta,
                                        rva_dws, out_disk_define_with_source, SPORE_DEFINE_PROLOGUE_READ_LEN)
        || !pe_apply_base_relocs_for_range(file_base, file_size, &nt, sections,
                                           nt.FileHeader.NumberOfSections, image_delta,
                                           rva_ldc, out_disk_lookup_define, SPORE_DEFINE_PROLOGUE_READ_LEN))
    {
        goto cleanup;
    }

    *out_va_define_with_source = (uintptr_t)h_jvm + (uintptr_t)rva_dws;
    *out_va_lookup_define = (uintptr_t)h_jvm + (uintptr_t)rva_ldc;
    ok = 1;

cleanup:
    if (file_base != NULL)
    {
        UnmapViewOfFile(file_base);
    }
    if (hmap != NULL)
    {
        CloseHandle(hmap);
    }
    if (hfile != INVALID_HANDLE_VALUE)
    {
        CloseHandle(hfile);
    }
    return ok;
}

static int spore_x64_decode_insn(const unsigned char *code, size_t max_len, SporeX64Insn *out)
{
    size_t pos = 0u;
    int has_66 = 0;
    int rex_w = 0;
    int has_modrm = 0;
    int is_rel32_branch = 0;
    int unsupported_cf = 0;
    size_t imm_size = 0u;
    unsigned char op;

    if (code == NULL || max_len == 0u || out == NULL)
    {
        return 0;
    }
    memset(out, 0, sizeof(*out));

    /* 1. Legacy prefixes (fail closed on 0x67 address-size override). */
    while (pos < max_len && pos < 8u)
    {
        unsigned char b = code[pos];
        if (b == 0xF0u || b == 0xF2u || b == 0xF3u
            || b == 0x2Eu || b == 0x36u || b == 0x3Eu || b == 0x26u
            || b == 0x64u || b == 0x65u)
        {
            pos++;
        }
        else if (b == 0x66u)
        {
            has_66 = 1;
            pos++;
        }
        else if (b == 0x67u)
        {
            return 0;
        }
        else
        {
            break;
        }
    }
    if (pos >= max_len)
    {
        return 0;
    }

    /* 2. Optional REX prefix (0x40..0x4F). */
    if ((code[pos] & 0xF0u) == 0x40u)
    {
        rex_w = (code[pos] & 0x08u) != 0u;
        pos++;
        if (pos >= max_len)
        {
            return 0;
        }
    }

    /* 3. Primary opcode (1-byte or 0x0F 2-byte). */
    op = code[pos++];
    if (op == 0x0Fu)
    {
        unsigned char op2;
        if (pos >= max_len)
        {
            return 0;
        }
        op2 = code[pos++];
        if (op2 == 0x1Eu || op2 == 0x1Fu
            || (op2 >= 0x10u && op2 <= 0x17u)
            || (op2 >= 0x28u && op2 <= 0x2Fu)
            || (op2 >= 0x40u && op2 <= 0x4Fu)
            || (op2 >= 0x50u && op2 <= 0x5Fu)
            || op2 == 0x6Eu || op2 == 0x6Fu
            || op2 == 0x7Eu || op2 == 0x7Fu
            || (op2 >= 0x90u && op2 <= 0x9Fu)
            || op2 == 0xA3u || op2 == 0xABu || op2 == 0xAFu
            || op2 == 0xB3u || op2 == 0xB6u || op2 == 0xB7u
            || op2 == 0xBBu || op2 == 0xBCu || op2 == 0xBDu
            || op2 == 0xBEu || op2 == 0xBFu || op2 == 0xD6u)
        {
            has_modrm = 1;
        }
        else if (op2 == 0xBAu)
        {
            has_modrm = 1;
            imm_size = 1u;
        }
        else if (op2 >= 0x80u && op2 <= 0x8Fu)
        {
            is_rel32_branch = 1;
            imm_size = 4u;
        }
        else if (op2 >= 0xC8u && op2 <= 0xCFu)
        {
            has_modrm = 0;
        }
        else
        {
            return 0;
        }
    }
    else
    {
        if ((op <= 0x3Bu && (op & 0x07u) <= 0x03u)
            || op == 0x63u
            || (op >= 0x84u && op <= 0x8Bu)
            || op == 0x8Du
            || (op >= 0xD0u && op <= 0xD3u)
            || op == 0xFEu)
        {
            has_modrm = 1;
        }
        else if ((op <= 0x3Cu && (op & 0x07u) == 0x04u)
                 || op == 0x6Au || op == 0xA8u
                 || (op >= 0xB0u && op <= 0xB7u))
        {
            imm_size = 1u;
        }
        else if ((op <= 0x3Du && (op & 0x07u) == 0x05u)
                 || op == 0xA9u)
        {
            imm_size = (has_66 && !rex_w) ? 2u : 4u;
        }
        else if ((op >= 0x50u && op <= 0x5Fu)
                 || (op >= 0x90u && op <= 0x99u)
                 || (op >= 0x9Cu && op <= 0x9Fu))
        {
            has_modrm = 0;
        }
        else if (op == 0x68u)
        {
            imm_size = has_66 ? 2u : 4u;
        }
        else if (op == 0x69u || op == 0x81u || op == 0xC7u)
        {
            has_modrm = 1;
            imm_size = (has_66 && !rex_w) ? 2u : 4u;
        }
        else if (op == 0x6Bu || op == 0x80u || op == 0x82u || op == 0x83u
                 || op == 0xC0u || op == 0xC1u || op == 0xC6u)
        {
            has_modrm = 1;
            imm_size = 1u;
        }
        else if (op >= 0xB8u && op <= 0xBFu)
        {
            imm_size = rex_w ? 8u : (has_66 ? 2u : 4u);
        }
        else if (op == 0xE8u)
        {
            is_rel32_branch = 1;
            imm_size = 4u;
        }
        else if (op == 0xF6u || op == 0xF7u)
        {
            unsigned char reg;
            if (pos >= max_len)
            {
                return 0;
            }
            reg = (unsigned char)((code[pos] >> 3) & 0x07u);
            has_modrm = 1;
            if (reg == 0u || reg == 1u)
            {
                imm_size = (op == 0xF6u) ? 1u : ((has_66 && !rex_w) ? 2u : 4u);
            }
        }
        else if (op == 0xFFu)
        {
            unsigned char reg;
            if (pos >= max_len)
            {
                return 0;
            }
            reg = (unsigned char)((code[pos] >> 3) & 0x07u);
            has_modrm = 1;
            if (reg != 0u && reg != 1u && reg != 6u)
            {
                unsupported_cf = 1;
            }
        }
        else if ((op >= 0x70u && op <= 0x7Fu)
                 || op == 0xC2u || op == 0xC3u || op == 0xCAu || op == 0xCBu
                 || op == 0xE9u || op == 0xEBu)
        {
            unsupported_cf = 1;
            return 0;
        }
        else
        {
            return 0;
        }
    }

    if (unsupported_cf)
    {
        return 0;
    }

    /* 4. ModRM + SIB + displacement. */
    if (has_modrm)
    {
        unsigned char modrm;
        unsigned char mod;
        unsigned char rm;
        size_t disp_size = 0u;

        if (pos >= max_len)
        {
            return 0;
        }
        modrm = code[pos++];
        mod = (unsigned char)((modrm >> 6) & 0x03u);
        rm = (unsigned char)(modrm & 0x07u);

        if (mod != 3u && rm == 4u)
        {
            unsigned char sib;
            unsigned char base;
            if (pos >= max_len)
            {
                return 0;
            }
            sib = code[pos++];
            base = (unsigned char)(sib & 0x07u);
            if (mod == 0u && base == 5u)
            {
                disp_size = 4u;
            }
            else if (mod == 1u)
            {
                disp_size = 1u;
            }
            else if (mod == 2u)
            {
                disp_size = 4u;
            }
        }
        else if (mod == 0u && rm == 5u)
        {
            out->has_rip_rel = 1;
            out->disp_offset = pos;
            disp_size = 4u;
        }
        else if (mod == 1u)
        {
            disp_size = 1u;
        }
        else if (mod == 2u)
        {
            disp_size = 4u;
        }

        if (pos + disp_size > max_len)
        {
            return 0;
        }
        pos += disp_size;
    }

    /* 5. Immediate / rel32 branch target. */
    if (is_rel32_branch)
    {
        out->is_rel32_branch = 1;
        out->disp_offset = pos;
    }
    if (pos + imm_size > max_len)
    {
        return 0;
    }
    pos += imm_size;

    if (pos == 0u || pos > 15u)
    {
        return 0;
    }
    out->length = pos;
    return 1;
}

static void *alloc_trampoline_page_near(uintptr_t anchor)
{
    SYSTEM_INFO si;
    uintptr_t gran;
    uintptr_t lo_bound;
    uintptr_t hi_bound;
    uintptr_t min_user;
    uintptr_t max_user;
    uintptr_t cur;
    unsigned int probes = 0u;

    GetSystemInfo(&si);
    gran = si.dwAllocationGranularity >= 4096u ? (uintptr_t)si.dwAllocationGranularity : (uintptr_t)0x10000u;
    min_user = (uintptr_t)si.lpMinimumApplicationAddress;
    max_user = (uintptr_t)si.lpMaximumApplicationAddress;
    if (min_user < (uintptr_t)0x10000000u)
    {
        min_user = (uintptr_t)0x10000000u;
    }

    lo_bound = anchor > (uintptr_t)0x60000000u ? (anchor - (uintptr_t)0x60000000u) : min_user;
    if (lo_bound < min_user)
    {
        lo_bound = min_user;
    }
    hi_bound = (max_user > (uintptr_t)0x60000000u && anchor < max_user - (uintptr_t)0x60000000u)
             ? (anchor + (uintptr_t)0x60000000u)
             : max_user;

    /* Search upward from anchor first. */
    cur = (anchor + gran - 1u) & ~(gran - 1u);
    while (cur < hi_bound && probes < 512u)
    {
        MEMORY_BASIC_INFORMATION mbi;
        probes++;
        if (VirtualQuery((LPCVOID)cur, &mbi, sizeof(mbi)) != sizeof(mbi))
        {
            break;
        }
        if (mbi.State == MEM_FREE && mbi.RegionSize >= SPORE_DEFINE_TRAMP_PAGE_SIZE)
        {
            uintptr_t aligned = ((uintptr_t)mbi.BaseAddress + gran - 1u) & ~(gran - 1u);
            if (aligned >= (uintptr_t)mbi.BaseAddress
                && aligned + SPORE_DEFINE_TRAMP_PAGE_SIZE <= (uintptr_t)mbi.BaseAddress + mbi.RegionSize
                && aligned < hi_bound)
            {
                void *mem = VirtualAlloc((LPVOID)aligned,
                                         SPORE_DEFINE_TRAMP_PAGE_SIZE,
                                         MEM_RESERVE | MEM_COMMIT,
                                         PAGE_READWRITE);
                if (mem != NULL)
                {
                    return mem;
                }
            }
        }
        if (mbi.RegionSize == 0u || (uintptr_t)mbi.BaseAddress + mbi.RegionSize <= cur)
        {
            break;
        }
        cur = ((uintptr_t)mbi.BaseAddress + mbi.RegionSize + gran - 1u) & ~(gran - 1u);
    }

    /* Search downward from anchor. */
    probes = 0u;
    cur = anchor & ~(gran - 1u);
    while (cur > lo_bound + gran && probes < 512u)
    {
        MEMORY_BASIC_INFORMATION mbi;
        probes++;
        cur -= gran;
        if (VirtualQuery((LPCVOID)cur, &mbi, sizeof(mbi)) != sizeof(mbi))
        {
            break;
        }
        if (mbi.State == MEM_FREE && mbi.RegionSize >= SPORE_DEFINE_TRAMP_PAGE_SIZE)
        {
            uintptr_t aligned = cur & ~(gran - 1u);
            if (aligned >= lo_bound
                && aligned >= (uintptr_t)mbi.BaseAddress
                && aligned + SPORE_DEFINE_TRAMP_PAGE_SIZE <= (uintptr_t)mbi.BaseAddress + mbi.RegionSize)
            {
                void *mem = VirtualAlloc((LPVOID)aligned,
                                         SPORE_DEFINE_TRAMP_PAGE_SIZE,
                                         MEM_RESERVE | MEM_COMMIT,
                                         PAGE_READWRITE);
                if (mem != NULL)
                {
                    return mem;
                }
            }
        }
        if ((uintptr_t)mbi.BaseAddress <= lo_bound + gran)
        {
            break;
        }
        cur = (uintptr_t)mbi.BaseAddress & ~(gran - 1u);
    }

    /* Fallback anywhere in address space (sufficient when prologue has no RIP-relative insns). */
    return VirtualAlloc(NULL,
                        SPORE_DEFINE_TRAMP_PAGE_SIZE,
                        MEM_RESERVE | MEM_COMMIT,
                        PAGE_READWRITE);
}

static int build_clean_bypass_trampoline(uintptr_t export_va,
                                         const unsigned char disk_bytes[SPORE_DEFINE_PROLOGUE_READ_LEN],
                                         unsigned char *tramp_slot,
                                         size_t slot_capacity)
{
    unsigned char live_bytes[SPORE_DEFINE_PROLOGUE_READ_LEN];
    size_t min_k = SPORE_DEFINE_MIN_STOLEN_BYTES;
    size_t k = 0u;
    size_t i;
    size_t verify_len;
    uintptr_t resume_va;

    if (!is_plausible_code_ptr(export_va)
        || !is_readable_range((const void *)export_va, SPORE_DEFINE_PROLOGUE_READ_LEN)
        || tramp_slot == NULL
        || slot_capacity < SPORE_DEFINE_MAX_STOLEN_BYTES + 14u)
    {
        return 0;
    }

    memcpy(live_bytes, (const void *)export_va, SPORE_DEFINE_PROLOGUE_READ_LEN);

    for (i = 0u; i < SPORE_DEFINE_DIFF_SCAN_LEN; ++i)
    {
        if (live_bytes[i] != disk_bytes[i] && i + 1u > min_k)
        {
            min_k = i + 1u;
        }
    }
    if (min_k > SPORE_DEFINE_MAX_STOLEN_BYTES)
    {
        return 0;
    }

    /* Decode pristine on-disk instructions until reaching a clean instruction boundary >= min_k. */
    while (k < min_k)
    {
        SporeX64Insn insn;
        if (!spore_x64_decode_insn(disk_bytes + k, SPORE_DEFINE_MAX_STOLEN_BYTES - k, &insn))
        {
            return 0;
        }
        if (k + insn.length > SPORE_DEFINE_MAX_STOLEN_BYTES)
        {
            return 0;
        }
        memcpy(tramp_slot + k, disk_bytes + k, insn.length);

        if (insn.has_rip_rel || insn.is_rel32_branch)
        {
            int32_t old_disp = 0;
            int64_t orig_next_ip = (int64_t)(export_va + k + insn.length);
            int64_t tramp_next_ip = (int64_t)((uintptr_t)tramp_slot + k + insn.length);
            int64_t target;
            int64_t new_disp;
            int32_t new_disp32;

            memcpy(&old_disp, disk_bytes + k + insn.disp_offset, sizeof(old_disp));
            target = orig_next_ip + (int64_t)old_disp;
            new_disp = target - tramp_next_ip;
            if (new_disp < (int64_t)INT32_MIN || new_disp > (int64_t)INT32_MAX)
            {
                return 0;
            }
            new_disp32 = (int32_t)new_disp;
            memcpy(tramp_slot + k + insn.disp_offset, &new_disp32, sizeof(new_disp32));
        }

        k += insn.length;
    }

    /* Verify live memory immediately after K is uncorrupted and matches on-disk jvm.dll. */
    verify_len = SPORE_DEFINE_PROLOGUE_READ_LEN - k;
    if (verify_len > SPORE_DEFINE_POST_VERIFY_LEN)
    {
        verify_len = SPORE_DEFINE_POST_VERIFY_LEN;
    }
    if (verify_len < 8u || memcmp(live_bytes + k, disk_bytes + k, verify_len) != 0)
    {
        return 0;
    }

    /* Emit 14-byte register-preserving absolute jump: FF 25 00 00 00 00 <resume_va>. */
    resume_va = export_va + k;
    tramp_slot[k + 0u] = 0xFFu;
    tramp_slot[k + 1u] = 0x25u;
    tramp_slot[k + 2u] = 0x00u;
    tramp_slot[k + 3u] = 0x00u;
    tramp_slot[k + 4u] = 0x00u;
    tramp_slot[k + 5u] = 0x00u;
    memcpy(tramp_slot + k + 6u, &resume_va, sizeof(resume_va));
    return 1;
}

void *spore_alloc_trampoline_page_near(uintptr_t anchor)
{
    return alloc_trampoline_page_near(anchor);
}

int spore_build_clean_bypass_trampoline(uintptr_t func_va,
                                        const unsigned char disk_bytes[64],
                                        unsigned char *tramp_slot,
                                        size_t slot_capacity)
{
    return build_clean_bypass_trampoline(func_va, disk_bytes, tramp_slot, slot_capacity);
}

static int find_java_dll_iat_slots(HMODULE h_java,
                                   uintptr_t *out_slot_define_with_source,
                                   uintptr_t *out_slot_lookup_define)
{
    uintptr_t base = (uintptr_t)h_java;
    IMAGE_DOS_HEADER dos;
    IMAGE_NT_HEADERS64 nt;
    uint32_t img_size;
    uint32_t imp_rva;
    uint32_t imp_size;
    size_t desc_off;
    uintptr_t slot_dws = 0u;
    uintptr_t slot_ldc = 0u;
    unsigned int hits_dws = 0u;
    unsigned int hits_ldc = 0u;

    if (h_java == NULL || out_slot_define_with_source == NULL || out_slot_lookup_define == NULL)
    {
        return 0;
    }
    *out_slot_define_with_source = 0u;
    *out_slot_lookup_define = 0u;

    if (!is_readable_range((const void *)base, sizeof(IMAGE_DOS_HEADER)))
    {
        return 0;
    }
    memcpy(&dos, (const void *)base, sizeof(dos));
    if (dos.e_magic != IMAGE_DOS_SIGNATURE || dos.e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) || dos.e_lfanew > 0x10000)
    {
        return 0;
    }
    if (!is_readable_range((const void *)(base + (uintptr_t)dos.e_lfanew), sizeof(IMAGE_NT_HEADERS64)))
    {
        return 0;
    }
    memcpy(&nt, (const void *)(base + (uintptr_t)dos.e_lfanew), sizeof(nt));
    if (nt.Signature != IMAGE_NT_SIGNATURE
        || nt.FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64
        || nt.OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC
        || nt.OptionalHeader.SizeOfImage < 0x1000u
        || nt.OptionalHeader.NumberOfRvaAndSizes <= IMAGE_DIRECTORY_ENTRY_IMPORT)
    {
        return 0;
    }

    img_size = nt.OptionalHeader.SizeOfImage;
    imp_rva = nt.OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT].VirtualAddress;
    imp_size = nt.OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT].Size;
    if (imp_rva == 0u || imp_size < sizeof(IMAGE_IMPORT_DESCRIPTOR)
        || imp_rva >= img_size || img_size - imp_rva < imp_size)
    {
        return 0;
    }

    for (desc_off = 0u; desc_off + sizeof(IMAGE_IMPORT_DESCRIPTOR) <= (size_t)imp_size;
         desc_off += sizeof(IMAGE_IMPORT_DESCRIPTOR))
    {
        IMAGE_IMPORT_DESCRIPTOR desc;
        const char *dll_name;
        uint32_t idx;

        if (!is_readable_range((const void *)(base + (uintptr_t)imp_rva + desc_off), sizeof(desc)))
        {
            return 0;
        }
        memcpy(&desc, (const void *)(base + (uintptr_t)imp_rva + desc_off), sizeof(desc));
        if (desc.Name == 0u && desc.FirstThunk == 0u && desc.OriginalFirstThunk == 0u)
        {
            break;
        }
        if (desc.Name == 0u || desc.Name >= img_size
            || desc.OriginalFirstThunk == 0u || desc.OriginalFirstThunk >= img_size
            || desc.FirstThunk == 0u || desc.FirstThunk >= img_size)
        {
            continue;
        }
        dll_name = (const char *)(base + (uintptr_t)desc.Name);
        if (!is_readable_range(dll_name, 8u))
        {
            continue;
        }
        if (ascii_stricmp(dll_name, "jvm.dll") != 0)
        {
            continue;
        }

        for (idx = 0u; idx < 4096u; ++idx)
        {
            uintptr_t int_addr = base + (uintptr_t)desc.OriginalFirstThunk + (uintptr_t)idx * sizeof(IMAGE_THUNK_DATA64);
            uintptr_t iat_addr = base + (uintptr_t)desc.FirstThunk + (uintptr_t)idx * sizeof(IMAGE_THUNK_DATA64);
            IMAGE_THUNK_DATA64 thunk;
            uint64_t hint_rva;
            const char *fn_name;

            if (int_addr + sizeof(IMAGE_THUNK_DATA64) > base + (uintptr_t)img_size
                || iat_addr + sizeof(IMAGE_THUNK_DATA64) > base + (uintptr_t)img_size
                || !is_readable_range((const void *)int_addr, sizeof(thunk))
                || !is_readable_range((const void *)iat_addr, sizeof(uintptr_t)))
            {
                return 0;
            }
            memcpy(&thunk, (const void *)int_addr, sizeof(thunk));
            if (thunk.u1.AddressOfData == 0u)
            {
                break;
            }
            if (IMAGE_SNAP_BY_ORDINAL64(thunk.u1.Ordinal))
            {
                continue;
            }
            hint_rva = (uint64_t)thunk.u1.AddressOfData;
            if (hint_rva + 32u > (uint64_t)img_size)
            {
                continue;
            }
            fn_name = (const char *)(base + (uintptr_t)hint_rva + 2u);
            if (!is_readable_range(fn_name, 26u))
            {
                continue;
            }
            if (strcmp(fn_name, "JVM_DefineClassWithSource") == 0)
            {
                slot_dws = iat_addr;
                hits_dws++;
            }
            else if (strcmp(fn_name, "JVM_LookupDefineClass") == 0)
            {
                slot_ldc = iat_addr;
                hits_ldc++;
            }
        }
    }

    if (hits_dws != 1u || hits_ldc != 1u || slot_dws == 0u || slot_ldc == 0u || slot_dws == slot_ldc)
    {
        return 0;
    }

    *out_slot_define_with_source = slot_dws;
    *out_slot_lookup_define = slot_ldc;
    return 1;
}

static int patch_iat_slot(uintptr_t slot_addr, uintptr_t new_target)
{
    DWORD old_protect = 0u;
    DWORD restore_protect = 0u;

    if (!is_plausible_user_ptr(slot_addr) || !is_plausible_code_ptr(new_target))
    {
        return 0;
    }
    if (!VirtualProtect((LPVOID)slot_addr, sizeof(uintptr_t), PAGE_READWRITE, &old_protect))
    {
        return 0;
    }
    atomic_store_uptr_at((void *)slot_addr, 0u, new_target);
    VirtualProtect((LPVOID)slot_addr, sizeof(uintptr_t), old_protect, &restore_protect);
    return 1;
}

static int define_class_is_protected(const SporePrefixSnapshot *snap,
                                     const char *name,
                                     const jbyte *buf,
                                     jsize len)
{
    const char *parsed_name = NULL;
    size_t parsed_len = 0u;

    if (snap == NULL)
    {
        return 0;
    }
    if (name != NULL && name[0] != '\0')
    {
        if (name_is_protected(snap, name, strlen(name)))
        {
            return 1;
        }
    }
    if (buf != NULL && len >= 14)
    {
        if (parse_classfile_this_class((const unsigned char *)buf, (size_t)len, &parsed_name, &parsed_len))
        {
            if (name_is_protected(snap, parsed_name, parsed_len))
            {
                return 1;
            }
        }
    }
    return 0;
}

static int buf_contains_ascii(const unsigned char *buf,
                              size_t len,
                              const char *needle,
                              size_t needle_len)
{
    const unsigned char *cursor;
    const unsigned char *end;
    unsigned char first;

    if (needle == NULL || needle_len == 0u)
    {
        return 1;
    }
    if (buf == NULL || len < needle_len)
    {
        return 0;
    }
    first = (unsigned char)needle[0];
    cursor = buf;
    end = buf + (len - needle_len) + 1u;
    while (cursor < end)
    {
        const unsigned char *hit = (const unsigned char *)memchr(cursor, (int)first, (size_t)(end - cursor));
        if (hit == NULL)
        {
            return 0;
        }
        if (needle_len == 1u || memcmp(hit + 1, needle + 1, needle_len - 1u) == 0)
        {
            return 1;
        }
        cursor = hit + 1;
    }
    return 0;
}

static int name_is_synthetic_lambda(const char *name, size_t len)
{
    static const char k_lambda[] = "$$Lambda";
    return buf_contains_ascii((const unsigned char *)name, len, k_lambda, sizeof(k_lambda) - 1u);
}

static int lookup_name_starts_with_either(const char *name,
                                          size_t len,
                                          const char *slash_prefix,
                                          const char *dot_prefix,
                                          size_t plen)
{
    if (name == NULL || len < plen)
    {
        return 0;
    }
    return memcmp(name, slash_prefix, plen) == 0 || memcmp(name, dot_prefix, plen) == 0;
}

static int should_fast_skip_lookup_define_name_len(const char *name, size_t len)
{
    if (name == NULL || len == 0u)
    {
        return 0;
    }
    if (name_is_synthetic_lambda(name, len))
    {
        return 1;
    }
    if (lookup_name_starts_with_either(name, len, "java/", "java.", 5u)
        || lookup_name_starts_with_either(name, len, "jdk/", "jdk.", 4u)
        || lookup_name_starts_with_either(name, len, "sun/", "sun.", 4u)
        || lookup_name_starts_with_either(name, len, "javax/", "javax.", 6u)
        || lookup_name_starts_with_either(name, len, "com/sun/", "com.sun.", 8u)
        || lookup_name_starts_with_either(name, len, "org/objectweb/asm/", "org.objectweb.asm.", 18u)
        || lookup_name_starts_with_either(name, len, "org/spongepowered/", "org.spongepowered.", 18u)
        || lookup_name_starts_with_either(name, len, "cpw/mods/modlauncher/", "cpw.mods.modlauncher.", 21u)
        || lookup_name_starts_with_either(name, len, "com/Harbinger/Spore/", "com.Harbinger.Spore.", 20u)
        || lookup_name_starts_with_either(name, len, "com/maha_fish/sporesrp/", "com.maha_fish.sporesrp.", 23u))
    {
        return 1;
    }
    return 0;
}

/*
 * Fast C-level filter for JVM_LookupDefineClass dedicated hidden-define hooks.
 * Prefers the authoritative classfile this_class name over the advisory name argument so
 * a caller cannot evade inspection by passing a spoofed JDK name, while keeping non-lambda
 * hidden classes injected into net.minecraft or net.minecraftforge packages inspectable.
 */
static int should_fast_skip_lookup_define(const char *name, const jbyte *buf, jsize len)
{
    const char *parsed_name = NULL;
    size_t parsed_len = 0u;

    if (buf != NULL && len >= 14
        && parse_classfile_this_class((const unsigned char *)buf, (size_t)len,
                                      &parsed_name, &parsed_len))
    {
        return should_fast_skip_lookup_define_name_len(parsed_name, parsed_len);
    }
    if (name != NULL && name[0] != '\0')
    {
        return should_fast_skip_lookup_define_name_len(name, strlen(name));
    }
    return 0;
}

static int apply_native_define_transform(JNIEnv *env,
                                         const SporeJvmtiFilterState *st,
                                         jobject loader,
                                         jclass lookup,
                                         const char *name,
                                         const jbyte *buf,
                                         jsize len,
                                         unsigned char **out_buf,
                                         jsize *out_len)
{
    const SporeDefineTransformerSlot *slot;
    jstring jname = NULL;
    jbyteArray in_arr = NULL;
    jbyteArray out_arr = NULL;
    unsigned char *copy_buf = NULL;
    jsize new_len = 0;

    *out_buf = NULL;
    *out_len = 0;

    if (st == NULL || env == NULL || buf == NULL || len < 16 || g_tls_in_define_transform != 0)
    {
        return 0;
    }
    slot = __atomic_load_n(&st->define_transformer_slot, __ATOMIC_ACQUIRE);
    if (slot == NULL || slot->owner == NULL || slot->mid == NULL)
    {
        return 0;
    }
    /* Fast C-level filter: skip synthetic Lambda proxies and classes missing required ASCII hint. */
    if (name != NULL && name[0] != '\0' && name_is_synthetic_lambda(name, strlen(name)))
    {
        return 0;
    }
    if (slot->hint_len > 0u
        && !buf_contains_ascii((const unsigned char *)buf, (size_t)len, slot->hint, slot->hint_len))
    {
        return 0;
    }
    if ((*env)->ExceptionCheck(env))
    {
        return 0;
    }

    g_tls_in_define_transform = 1;

    if (name != NULL && name[0] != '\0')
    {
        jname = (*env)->NewStringUTF(env, name);
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
            jname = NULL;
        }
    }

    in_arr = (*env)->NewByteArray(env, len);
    if (in_arr == NULL || (*env)->ExceptionCheck(env))
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        goto cleanup;
    }
    (*env)->SetByteArrayRegion(env, in_arr, 0, len, buf);
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        goto cleanup;
    }

    out_arr = (jbyteArray)(*env)->CallObjectMethod(env, slot->owner, slot->mid,
                                                   loader, lookup, jname, in_arr);
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        out_arr = NULL;
        goto cleanup;
    }
    if (out_arr != NULL)
    {
        new_len = (*env)->GetArrayLength(env, out_arr);
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
            new_len = 0;
        }
        else if (new_len > 0)
        {
            copy_buf = (unsigned char *)HeapAlloc(GetProcessHeap(), 0u, (size_t)new_len);
            if (copy_buf != NULL)
            {
                (*env)->GetByteArrayRegion(env, out_arr, 0, new_len, (jbyte *)copy_buf);
                if ((*env)->ExceptionCheck(env))
                {
                    (*env)->ExceptionClear(env);
                    HeapFree(GetProcessHeap(), 0u, copy_buf);
                    copy_buf = NULL;
                    new_len = 0;
                }
            }
        }
    }

cleanup:
    if (out_arr != NULL)
    {
        (*env)->DeleteLocalRef(env, out_arr);
    }
    if (in_arr != NULL)
    {
        (*env)->DeleteLocalRef(env, in_arr);
    }
    if (jname != NULL)
    {
        (*env)->DeleteLocalRef(env, jname);
    }
    g_tls_in_define_transform = 0;

    if (copy_buf != NULL && new_len > 0)
    {
        *out_buf = copy_buf;
        *out_len = new_len;
        return 1;
    }
    return 0;
}

static jclass JNICALL spore_iat_JVM_DefineClassWithSource(JNIEnv *env,
                                                          const char *name,
                                                          jobject loader,
                                                          const jbyte *buf,
                                                          jsize len,
                                                          jobject pd,
                                                          const char *source)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    if (st != NULL)
    {
        const SporePrefixSnapshot *snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);
        if (define_class_is_protected(snap, name, buf, len))
        {
            spore_jvm_define_class_with_source_fn clean_fn =
                __atomic_load_n(&st->clean_define_with_source, __ATOMIC_ACQUIRE);
            if (clean_fn != NULL)
            {
                int cfp_tok = spore_cfp_bypass_enter_bytes((const unsigned char *)buf, (size_t)len);
                jclass defined = clean_fn(env, name, loader, buf, len, pd, source);
                spore_cfp_bypass_leave(cfp_tok);
                return defined;
            }
        }
        {
            spore_jvm_define_class_with_source_fn orig_fn =
                __atomic_load_n(&st->orig_define_with_source, __ATOMIC_ACQUIRE);
            if (orig_fn != NULL)
            {
                unsigned char *mod_buf = NULL;
                jsize mod_len = 0;
                const jbyte *effective_buf = buf;
                jsize effective_len = len;
                jclass defined;

                if (apply_native_define_transform(env, st, loader, NULL, name, buf, len, &mod_buf, &mod_len))
                {
                    effective_buf = (const jbyte *)mod_buf;
                    effective_len = mod_len;
                    spore_cfp_bypass_note_transformed_bytes((const unsigned char *)effective_buf, (size_t)effective_len);
                }
                defined = orig_fn(env, name, loader, effective_buf, effective_len, pd, source);
                if (mod_buf != NULL)
                {
                    HeapFree(GetProcessHeap(), 0u, mod_buf);
                }
                return defined;
            }
        }
    }
    return NULL;
}

static jclass JNICALL spore_iat_JVM_LookupDefineClass(JNIEnv *env,
                                                      jclass lookup,
                                                      const char *name,
                                                      const jbyte *buf,
                                                      jsize len,
                                                      jobject pd,
                                                      jboolean init,
                                                      jint flags,
                                                      jobject classData)
{
    SporeJvmtiFilterState *st = __atomic_load_n(&g_local_state, __ATOMIC_ACQUIRE);
    if (st != NULL)
    {
        const SporePrefixSnapshot *snap = __atomic_load_n(&st->prefixes, __ATOMIC_ACQUIRE);
        if (define_class_is_protected(snap, name, buf, len))
        {
            spore_jvm_lookup_define_class_fn clean_fn =
                __atomic_load_n(&st->clean_lookup_define, __ATOMIC_ACQUIRE);
            if (clean_fn != NULL)
            {
                int cfp_tok = spore_cfp_bypass_enter_bytes((const unsigned char *)buf, (size_t)len);
                jclass defined = clean_fn(env, lookup, name, buf, len, pd, init, flags, classData);
                spore_cfp_bypass_leave(cfp_tok);
                return defined;
            }
        }
        {
            spore_jvm_lookup_define_class_fn orig_fn =
                __atomic_load_n(&st->orig_lookup_define, __ATOMIC_ACQUIRE);
            if (orig_fn != NULL)
            {
                unsigned char *mod_buf1 = NULL;
                jsize mod_len1 = 0;
                unsigned char *mod_buf2 = NULL;
                jsize mod_len2 = 0;
                const jbyte *effective_buf = buf;
                jsize effective_len = len;
                const SporeLookupDefineHookSlot *hook_slot = NULL;
                int run_lookup_hook = 0;
                jstring jname = NULL;
                jbyteArray effective_arr = NULL;
                jclass defined;

                /* Pass 1: generic DefineClass transformers (e.g. SporeIterableForEachTransformer). */
                if (apply_native_define_transform(env, st, NULL, lookup, name,
                                                  effective_buf, effective_len,
                                                  &mod_buf1, &mod_len1))
                {
                    effective_buf = (const jbyte *)mod_buf1;
                    effective_len = mod_len1;
                }

                /* Pass 2 (before): dedicated JVM_LookupDefineClass hook (HiddenDefineHook / early guard). */
                if (env != NULL && effective_buf != NULL && effective_len >= 16
                    && g_tls_in_lookup_define_hook == 0)
                {
                    hook_slot = __atomic_load_n(&st->lookup_define_hook_slot, __ATOMIC_ACQUIRE);
                    if (hook_slot != NULL && hook_slot->owner != NULL
                        && (hook_slot->before_mid != NULL || hook_slot->after_mid != NULL)
                        && !should_fast_skip_lookup_define(name, effective_buf, effective_len)
                        && !(*env)->ExceptionCheck(env))
                    {
                        run_lookup_hook = 1;
                        g_tls_in_lookup_define_hook = 1;

                        if (name != NULL && name[0] != '\0')
                        {
                            jname = (*env)->NewStringUTF(env, name);
                            if ((*env)->ExceptionCheck(env))
                            {
                                (*env)->ExceptionClear(env);
                                jname = NULL;
                            }
                        }

                        effective_arr = (*env)->NewByteArray(env, effective_len);
                        if (effective_arr != NULL && !(*env)->ExceptionCheck(env))
                        {
                            (*env)->SetByteArrayRegion(env, effective_arr, 0, effective_len, effective_buf);
                            if ((*env)->ExceptionCheck(env))
                            {
                                (*env)->ExceptionClear(env);
                                (*env)->DeleteLocalRef(env, effective_arr);
                                effective_arr = NULL;
                            }
                        }
                        else
                        {
                            if ((*env)->ExceptionCheck(env))
                            {
                                (*env)->ExceptionClear(env);
                            }
                            effective_arr = NULL;
                        }

                        if (effective_arr != NULL && hook_slot->before_mid != NULL)
                        {
                            jbyteArray out_arr = (jbyteArray)(*env)->CallObjectMethod(
                                env,
                                hook_slot->owner,
                                hook_slot->before_mid,
                                lookup,
                                jname,
                                effective_arr,
                                init,
                                flags
                            );
                            if ((*env)->ExceptionCheck(env))
                            {
                                (*env)->ExceptionClear(env);
                                out_arr = NULL;
                            }
                            if (out_arr != NULL)
                            {
                                jsize new_len = (*env)->GetArrayLength(env, out_arr);
                                if ((*env)->ExceptionCheck(env))
                                {
                                    (*env)->ExceptionClear(env);
                                    (*env)->DeleteLocalRef(env, out_arr);
                                }
                                else if (new_len > 0)
                                {
                                    unsigned char *copy_buf =
                                        (unsigned char *)HeapAlloc(GetProcessHeap(), 0u, (size_t)new_len);
                                    if (copy_buf != NULL)
                                    {
                                        (*env)->GetByteArrayRegion(env, out_arr, 0, new_len, (jbyte *)copy_buf);
                                        if ((*env)->ExceptionCheck(env))
                                        {
                                            (*env)->ExceptionClear(env);
                                            HeapFree(GetProcessHeap(), 0u, copy_buf);
                                            (*env)->DeleteLocalRef(env, out_arr);
                                        }
                                        else
                                        {
                                            mod_buf2 = copy_buf;
                                            mod_len2 = new_len;
                                            effective_buf = (const jbyte *)mod_buf2;
                                            effective_len = mod_len2;
                                            (*env)->DeleteLocalRef(env, effective_arr);
                                            effective_arr = out_arr;
                                        }
                                    }
                                    else
                                    {
                                        (*env)->DeleteLocalRef(env, out_arr);
                                    }
                                }
                                else
                                {
                                    (*env)->DeleteLocalRef(env, out_arr);
                                }
                            }
                        }

                        /* Release TLS guard BEFORE orig_fn so nested hidden classes defined inside
                         * <clinit> (when init == JNI_TRUE) are also intercepted. */
                        g_tls_in_lookup_define_hook = 0;
                    }
                }

                if (effective_buf != buf)
                {
                    spore_cfp_bypass_note_transformed_bytes((const unsigned char *)effective_buf, (size_t)effective_len);
                }
                defined = orig_fn(env, lookup, name, effective_buf, effective_len,
                                  pd, init, flags, classData);

                /* Pass 2 (after): notify Java hook with the defined Class<?> and final bytes. */
                if (run_lookup_hook && defined != NULL && hook_slot != NULL
                    && hook_slot->after_mid != NULL && effective_arr != NULL
                    && !(*env)->ExceptionCheck(env))
                {
                    g_tls_in_lookup_define_hook = 1;
                    (*env)->CallVoidMethod(
                        env,
                        hook_slot->owner,
                        hook_slot->after_mid,
                        defined,
                        lookup,
                        jname,
                        effective_arr,
                        flags
                    );
                    if ((*env)->ExceptionCheck(env))
                    {
                        (*env)->ExceptionClear(env);
                    }
                    g_tls_in_lookup_define_hook = 0;
                }

                if (effective_arr != NULL)
                {
                    (*env)->DeleteLocalRef(env, effective_arr);
                }
                if (jname != NULL)
                {
                    (*env)->DeleteLocalRef(env, jname);
                }
                if (mod_buf2 != NULL)
                {
                    HeapFree(GetProcessHeap(), 0u, mod_buf2);
                }
                if (mod_buf1 != NULL)
                {
                    HeapFree(GetProcessHeap(), 0u, mod_buf1);
                }
                return defined;
            }
        }
    }
    return NULL;
}

static int install_define_class_filter_under_mutex(SporeJvmtiFilterState *st,
                                                   SporePrefixSnapshot *snap)
{
    HMODULE h_jvm;
    HMODULE h_java;
    HMODULE self_mod = NULL;
    uintptr_t va_dws = 0u;
    uintptr_t va_ldc = 0u;
    unsigned char disk_dws[SPORE_DEFINE_PROLOGUE_READ_LEN];
    unsigned char disk_ldc[SPORE_DEFINE_PROLOGUE_READ_LEN];
    uintptr_t slot_dws = 0u;
    uintptr_t slot_ldc = 0u;
    uintptr_t orig_dws = 0u;
    uintptr_t orig_ldc = 0u;
    void *tramp_page = NULL;
    unsigned char *tramp_dws = NULL;
    unsigned char *tramp_ldc = NULL;
    DWORD old_protect = 0u;

    if (st == NULL || snap == NULL)
    {
        if (snap != NULL)
        {
            HeapFree(GetProcessHeap(), 0u, snap);
        }
        return 0;
    }

    /* Idempotent across repeat calls and multiple DLL copies. */
    if (__atomic_load_n(&st->define_filter_installed, __ATOMIC_ACQUIRE) != 0)
    {
        publish_prefix_snapshot(st, snap);
        return 1;
    }

    h_jvm = GetModuleHandleA("jvm.dll");
    h_java = GetModuleHandleA("java.dll");
    if (h_jvm == NULL || h_java == NULL)
    {
        goto fail;
    }

    if (!read_disk_jvm_exports_prologues(h_jvm, &va_dws, disk_dws, &va_ldc, disk_ldc))
    {
        goto fail;
    }

    if (!find_java_dll_iat_slots(h_java, &slot_dws, &slot_ldc))
    {
        goto fail;
    }

    orig_dws = atomic_load_uptr_at((const void *)slot_dws, 0u);
    orig_ldc = atomic_load_uptr_at((const void *)slot_ldc, 0u);
    if (!is_plausible_code_ptr(orig_dws) || !is_plausible_code_ptr(orig_ldc)
        || !is_readable_range((const void *)orig_dws, 16u)
        || !is_readable_range((const void *)orig_ldc, 16u)
        || orig_dws == (uintptr_t)&spore_iat_JVM_DefineClassWithSource
        || orig_ldc == (uintptr_t)&spore_iat_JVM_LookupDefineClass)
    {
        goto fail;
    }

    tramp_page = alloc_trampoline_page_near(va_dws);
    if (tramp_page == NULL)
    {
        goto fail;
    }
    memset(tramp_page, 0xCC, SPORE_DEFINE_TRAMP_PAGE_SIZE);
    tramp_dws = (unsigned char *)tramp_page;
    tramp_ldc = (unsigned char *)tramp_page + SPORE_DEFINE_TRAMP_SLOT_STRIDE;

    if (!build_clean_bypass_trampoline(va_dws, disk_dws, tramp_dws, SPORE_DEFINE_TRAMP_SLOT_STRIDE)
        || !build_clean_bypass_trampoline(va_ldc, disk_ldc, tramp_ldc, SPORE_DEFINE_TRAMP_SLOT_STRIDE))
    {
        goto fail;
    }

    if (!VirtualProtect(tramp_page, SPORE_DEFINE_TRAMP_PAGE_SIZE, PAGE_EXECUTE_READ, &old_protect))
    {
        goto fail;
    }
    FlushInstructionCache(GetCurrentProcess(), tramp_page, SPORE_DEFINE_TRAMP_PAGE_SIZE);

    /* Pin this DLL permanently before exposing its wrapper addresses in java.dll's IAT. */
    if (!GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                            | GET_MODULE_HANDLE_EX_FLAG_PIN,
                            (LPCSTR)(uintptr_t)&spore_iat_JVM_DefineClassWithSource,
                            &self_mod)
        || self_mod == NULL)
    {
        goto fail;
    }

    /* Publish all dispatch targets and prefixes BEFORE patching java.dll's IAT. */
    publish_prefix_snapshot(st, snap);
    snap = NULL; /* ownership transferred */

    st->iat_slot_define_with_source = slot_dws;
    st->iat_slot_lookup_define = slot_ldc;
    st->define_trampoline_page = tramp_page;
    __atomic_store_n(&st->iat_handler_lookup_define,
                     (uintptr_t)&spore_iat_JVM_LookupDefineClass,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&st->orig_define_with_source,
                     (spore_jvm_define_class_with_source_fn)orig_dws,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&st->orig_lookup_define,
                     (spore_jvm_lookup_define_class_fn)orig_ldc,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&st->clean_define_with_source,
                     (spore_jvm_define_class_with_source_fn)(uintptr_t)tramp_dws,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&st->clean_lookup_define,
                     (spore_jvm_lookup_define_class_fn)(uintptr_t)tramp_ldc,
                     __ATOMIC_RELEASE);
    {
        SporeJvmtiFilterSharedHeader *hdr = __atomic_load_n(&g_local_shm_hdr, __ATOMIC_ACQUIRE);
        if (hdr != NULL)
        {
            __atomic_store_n(&hdr->iat_slot_lookup_define, (uint64_t)slot_ldc, __ATOMIC_RELEASE);
            __atomic_store_n(&hdr->iat_handler_lookup_define,
                             (uint64_t)(uintptr_t)&spore_iat_JVM_LookupDefineClass,
                             __ATOMIC_RELEASE);
            __atomic_store_n(&hdr->clean_lookup_define, (uint64_t)(uintptr_t)tramp_ldc, __ATOMIC_RELEASE);
        }
    }

    if (!patch_iat_slot(slot_dws, (uintptr_t)&spore_iat_JVM_DefineClassWithSource))
    {
        goto fail_after_publish;
    }
    if (!patch_iat_slot(slot_ldc, (uintptr_t)&spore_iat_JVM_LookupDefineClass))
    {
        /* Roll back first IAT slot if second fails. */
        patch_iat_slot(slot_dws, orig_dws);
        goto fail_after_publish;
    }

    __atomic_store_n(&st->define_filter_installed, 1, __ATOMIC_RELEASE);
    {
        SporeJvmtiFilterSharedHeader *hdr = __atomic_load_n(&g_local_shm_hdr, __ATOMIC_ACQUIRE);
        if (hdr != NULL)
        {
            __atomic_store_n(&hdr->define_filter_installed, 1u, __ATOMIC_RELEASE);
        }
    }
    /* Arm process-wide DR0+VEH ClassFileParser bypass alongside the IAT filter. */
    spore_cfp_bypass_init();
    return 1;

fail_after_publish:
    st->iat_slot_define_with_source = 0u;
    st->iat_slot_lookup_define = 0u;
    st->define_trampoline_page = NULL;
    __atomic_store_n(&st->iat_handler_lookup_define, (uintptr_t)0u, __ATOMIC_RELEASE);
    __atomic_store_n(&st->orig_define_with_source, (spore_jvm_define_class_with_source_fn)NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&st->orig_lookup_define, (spore_jvm_lookup_define_class_fn)NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&st->clean_define_with_source, (spore_jvm_define_class_with_source_fn)NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&st->clean_lookup_define, (spore_jvm_lookup_define_class_fn)NULL, __ATOMIC_RELEASE);
    {
        SporeJvmtiFilterSharedHeader *hdr = __atomic_load_n(&g_local_shm_hdr, __ATOMIC_ACQUIRE);
        if (hdr != NULL)
        {
            __atomic_store_n(&hdr->define_filter_installed, 0u, __ATOMIC_RELEASE);
            __atomic_store_n(&hdr->iat_slot_lookup_define, (uint64_t)0u, __ATOMIC_RELEASE);
            __atomic_store_n(&hdr->iat_handler_lookup_define, (uint64_t)0u, __ATOMIC_RELEASE);
            __atomic_store_n(&hdr->clean_lookup_define, (uint64_t)0u, __ATOMIC_RELEASE);
        }
    }

fail:
    if (tramp_page != NULL)
    {
        VirtualFree(tramp_page, 0u, MEM_RELEASE);
    }
    if (snap != NULL)
    {
        HeapFree(GetProcessHeap(), 0u, snap);
    }
    return 0;
}

/* ------------------------------------------------------------------------- */
/* JNI Entry Points                                                          */
/* ------------------------------------------------------------------------- */

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installJvmtiFilter0
  (JNIEnv *env, jclass owner, jobjectArray prefixes, jint mode)
{
    JavaVM *vm = NULL;
    SporeJvmtiFilterState *st;
    SporePrefixSnapshot *snap;
    HANDLE mux;
    int installed;

    (void)owner;

    if (env == NULL || prefixes == NULL || mode != SPORE_FILTER_MODE_SHORT_CIRCUIT)
    {
        return JNI_FALSE;
    }
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK || vm == NULL)
    {
        return JNI_FALSE;
    }

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }

    snap = build_prefix_snapshot_from_jni(env, prefixes);
    if (snap == NULL)
    {
        return JNI_FALSE;
    }

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        HeapFree(GetProcessHeap(), 0u, snap);
        return JNI_FALSE;
    }

    installed = install_filter_under_mutex(st, vm, snap);

    ReleaseMutex(mux);
    CloseHandle(mux);
    return installed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isJvmtiFilterInstalled0
  (JNIEnv *env, jclass owner)
{
    SporeJvmtiFilterState *st;

    (void)env;
    (void)owner;

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    return __atomic_load_n(&st->installed, __ATOMIC_ACQUIRE) != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installDefineClassFilter0
  (JNIEnv *env, jclass owner, jobjectArray prefixes)
{
    SporeJvmtiFilterState *st;
    SporePrefixSnapshot *snap;
    HANDLE mux;
    int installed;

    (void)owner;

    if (env == NULL || prefixes == NULL)
    {
        return JNI_FALSE;
    }

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }

    snap = build_prefix_snapshot_from_jni(env, prefixes);
    if (snap == NULL)
    {
        return JNI_FALSE;
    }

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        HeapFree(GetProcessHeap(), 0u, snap);
        return JNI_FALSE;
    }

    installed = install_define_class_filter_under_mutex(st, snap);

    ReleaseMutex(mux);
    CloseHandle(mux);
    return installed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isDefineClassFilterInstalled0
  (JNIEnv *env, jclass owner)
{
    SporeJvmtiFilterState *st;

    (void)env;
    (void)owner;

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    return __atomic_load_n(&st->define_filter_installed, __ATOMIC_ACQUIRE) != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installDefineClassTransformerHook0
  (JNIEnv *env, jclass cls, jobject owner, jstring required_ascii_hint)
{
    SporeJvmtiFilterState *st;
    jclass owner_cls = NULL;
    jmethodID mid = NULL;
    jobject owner_ref = NULL;
    SporeDefineTransformerSlot *slot = NULL;
    SporeDefineTransformerSlot *old_slot = NULL;
    HANDLE mux = NULL;

    (void)cls;

    if (env == NULL || owner == NULL)
    {
        return JNI_FALSE;
    }
    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    owner_cls = (*env)->GetObjectClass(env, owner);
    if (owner_cls == NULL || (*env)->ExceptionCheck(env))
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        return JNI_FALSE;
    }
    mid = (*env)->GetMethodID(env, owner_cls, "transformDefineClassFromNative",
                              "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[B)[B");
    (*env)->DeleteLocalRef(env, owner_cls);
    if (mid == NULL || (*env)->ExceptionCheck(env))
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        return JNI_FALSE;
    }

    owner_ref = (*env)->NewGlobalRef(env, owner);
    if (owner_ref == NULL)
    {
        return JNI_FALSE;
    }

    slot = (SporeDefineTransformerSlot *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(*slot));
    if (slot == NULL)
    {
        (*env)->DeleteGlobalRef(env, owner_ref);
        return JNI_FALSE;
    }
    slot->owner = owner_ref;
    slot->mid = mid;

    if (required_ascii_hint != NULL)
    {
        const char *utf = (*env)->GetStringUTFChars(env, required_ascii_hint, NULL);
        if (utf != NULL)
        {
            size_t hlen = strlen(utf);
            if (hlen > 0u && hlen < SPORE_DEFINE_HINT_MAX)
            {
                memcpy(slot->hint, utf, hlen);
                slot->hint[hlen] = '\0';
                slot->hint_len = hlen;
            }
            (*env)->ReleaseStringUTFChars(env, required_ascii_hint, utf);
        }
        else if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
    }

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        (*env)->DeleteGlobalRef(env, owner_ref);
        HeapFree(GetProcessHeap(), 0u, slot);
        return JNI_FALSE;
    }

    /* Keep retired slots reachable so concurrent lock-free readers never dereference freed refs. */
    old_slot = __atomic_load_n(&st->define_transformer_slot, __ATOMIC_ACQUIRE);
    slot->prev_retired = old_slot;
    __atomic_store_n(&st->define_transformer_slot, slot, __ATOMIC_RELEASE);

    ReleaseMutex(mux);
    CloseHandle(mux);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isDefineClassTransformerHookInstalled0
  (JNIEnv *env, jclass cls)
{
    SporeJvmtiFilterState *st;
    const SporeDefineTransformerSlot *slot;

    (void)env;
    (void)cls;

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    slot = __atomic_load_n(&st->define_transformer_slot, __ATOMIC_ACQUIRE);
    return (slot != NULL && slot->owner != NULL && slot->mid != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installLookupDefineHook0
  (JNIEnv *env, jclass cls, jobject owner)
{
    SporeJvmtiFilterState *st;
    jclass owner_cls = NULL;
    jmethodID before_mid = NULL;
    jmethodID after_mid = NULL;
    jobject owner_ref = NULL;
    SporeLookupDefineHookSlot *slot = NULL;
    SporeLookupDefineHookSlot *old_slot = NULL;
    HANDLE mux = NULL;

    (void)cls;

    if (env == NULL || owner == NULL)
    {
        return JNI_FALSE;
    }
    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    owner_cls = (*env)->GetObjectClass(env, owner);
    if (owner_cls == NULL || (*env)->ExceptionCheck(env))
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        return JNI_FALSE;
    }
    before_mid = (*env)->GetMethodID(env, owner_cls, "onBeforeLookupDefine",
                                     "(Ljava/lang/Class;Ljava/lang/String;[BZI)[B");
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        before_mid = NULL;
    }
    after_mid = (*env)->GetMethodID(env, owner_cls, "onAfterLookupDefine",
                                    "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/String;[BI)V");
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        after_mid = NULL;
    }
    (*env)->DeleteLocalRef(env, owner_cls);
    if (before_mid == NULL || after_mid == NULL)
    {
        return JNI_FALSE;
    }

    owner_ref = (*env)->NewGlobalRef(env, owner);
    if (owner_ref == NULL)
    {
        return JNI_FALSE;
    }

    slot = (SporeLookupDefineHookSlot *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(*slot));
    if (slot == NULL)
    {
        (*env)->DeleteGlobalRef(env, owner_ref);
        return JNI_FALSE;
    }
    slot->owner = owner_ref;
    slot->before_mid = before_mid;
    slot->after_mid = after_mid;

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        (*env)->DeleteGlobalRef(env, owner_ref);
        HeapFree(GetProcessHeap(), 0u, slot);
        return JNI_FALSE;
    }

    /* Keep retired slots reachable so concurrent lock-free readers never dereference freed refs. */
    old_slot = __atomic_load_n(&st->lookup_define_hook_slot, __ATOMIC_ACQUIRE);
    slot->prev_retired = old_slot;
    __atomic_store_n(&st->lookup_define_hook_slot, slot, __ATOMIC_RELEASE);

    ReleaseMutex(mux);
    CloseHandle(mux);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isLookupDefineHookInstalled0
  (JNIEnv *env, jclass cls)
{
    SporeJvmtiFilterState *st;
    const SporeLookupDefineHookSlot *slot;

    (void)env;
    (void)cls;

    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return JNI_FALSE;
    }
    if (__atomic_load_n(&st->define_filter_installed, __ATOMIC_ACQUIRE) == 0)
    {
        return JNI_FALSE;
    }
    slot = __atomic_load_n(&st->lookup_define_hook_slot, __ATOMIC_ACQUIRE);
    return (slot != NULL && slot->owner != NULL
            && (slot->before_mid != NULL || slot->after_mid != NULL)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobject JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_getOrInitSharedIterableFilterHolder0
  (JNIEnv *env, jclass cls, jobject candidate)
{
    SporeJvmtiFilterState *st;
    jobject existing;
    HANDLE mux;

    (void)cls;

    if (env == NULL)
    {
        return NULL;
    }
    st = get_or_init_shared_state();
    if (st == NULL)
    {
        return candidate;
    }
    existing = __atomic_load_n(&st->shared_iterable_filter_holder, __ATOMIC_ACQUIRE);
    if (existing != NULL)
    {
        return (*env)->NewLocalRef(env, existing);
    }
    if (candidate == NULL)
    {
        return NULL;
    }

    mux = open_process_mutex();
    if (!lock_process_mutex(mux))
    {
        if (mux != NULL)
        {
            CloseHandle(mux);
        }
        return candidate;
    }

    existing = __atomic_load_n(&st->shared_iterable_filter_holder, __ATOMIC_ACQUIRE);
    if (existing == NULL)
    {
        jobject gref = (*env)->NewGlobalRef(env, candidate);
        if (gref != NULL)
        {
            __atomic_store_n(&st->shared_iterable_filter_holder, gref, __ATOMIC_RELEASE);
            existing = gref;
        }
    }

    ReleaseMutex(mux);
    CloseHandle(mux);
    return existing != NULL ? (*env)->NewLocalRef(env, existing) : candidate;
}

void spore_jvmti_publish_define_class0_handler(uintptr_t handler)
{
    SporeJvmtiFilterState *st = get_or_init_shared_state();
    if (st != NULL)
    {
        __atomic_store_n(&st->define_class0_handler, handler, __ATOMIC_RELEASE);
    }
    {
        SporeJvmtiFilterSharedHeader *hdr = __atomic_load_n(&g_local_shm_hdr, __ATOMIC_ACQUIRE);
        if (hdr != NULL)
        {
            __atomic_store_n(&hdr->define_class0_handler, (uint64_t)handler, __ATOMIC_RELEASE);
        }
    }
}

/* ------------------------------------------------------------------------- */
/* Read-only JVM_LookupDefineClass & ClassLoader.defineClass0 Integrity Probe */
/* ------------------------------------------------------------------------- */

typedef struct SporeLookupInspectBaseline {
    HMODULE h_jvm;
    HMODULE h_java;
    uintptr_t jvm_base;
    uintptr_t jvm_end;
    uintptr_t va_ldc;
    unsigned char disk_ldc[SPORE_DEFINE_PROLOGUE_READ_LEN];
    uintptr_t va_java_dc0;
    unsigned char disk_java_dc0[SPORE_DEFINE_PROLOGUE_READ_LEN];
    uintptr_t va_java_for_name0;
    uintptr_t va_java_find_loaded0;
    uintptr_t slot_ldc;
    int has_native_fn_offset;
    size_t off_native_function;
    jmethodID mid_define_class0;
    uintptr_t unbound_native_stub;
} SporeLookupInspectBaseline;

static volatile int g_lookup_inspect_state = 0; /* 0 = uninit, 1 = initing, 2 = ready, -1 = failed */
static SporeLookupInspectBaseline g_lookup_inspect_baseline;

static int is_executable_code_ptr(uintptr_t addr)
{
    MEMORY_BASIC_INFORMATION mbi;
    DWORD prot;

    if (!is_plausible_code_ptr(addr))
    {
        return 0;
    }
    if (VirtualQuery((LPCVOID)addr, &mbi, sizeof(mbi)) != sizeof(mbi))
    {
        return 0;
    }
    if (mbi.State != MEM_COMMIT)
    {
        return 0;
    }
    prot = mbi.Protect & 0xFFu;
    return prot == PAGE_EXECUTE
        || prot == PAGE_EXECUTE_READ
        || prot == PAGE_EXECUTE_READWRITE
        || prot == PAGE_EXECUTE_WRITECOPY;
}

static int read_disk_module_exports(HMODULE h_mod,
                                    const char *name1,
                                    uintptr_t *out_va1,
                                    unsigned char *out_bytes1,
                                    const char *name2,
                                    uintptr_t *out_va2,
                                    const char *name3,
                                    uintptr_t *out_va3,
                                    uintptr_t *out_img_end)
{
    wchar_t path_buf[1024];
    DWORD path_len;
    HANDLE hfile = INVALID_HANDLE_VALUE;
    HANDLE hmap = NULL;
    const unsigned char *file_base = NULL;
    LARGE_INTEGER file_size_li;
    uint64_t file_size;
    IMAGE_DOS_HEADER dos;
    IMAGE_NT_HEADERS64 nt;
    IMAGE_SECTION_HEADER sections[128];
    uint64_t sec_table_off;
    uint32_t rva1 = 0u;
    uint32_t rva2 = 0u;
    uint32_t rva3 = 0u;
    uint64_t foff1 = 0u;
    int64_t image_delta;
    int ok = 0;

    if (h_mod == NULL || name1 == NULL || out_va1 == NULL)
    {
        return 0;
    }
    *out_va1 = 0u;
    if (out_va2 != NULL)
    {
        *out_va2 = 0u;
    }
    if (out_va3 != NULL)
    {
        *out_va3 = 0u;
    }
    if (out_img_end != NULL)
    {
        *out_img_end = 0u;
    }

    path_len = GetModuleFileNameW(h_mod, path_buf, (DWORD)(sizeof(path_buf) / sizeof(path_buf[0])));
    if (path_len == 0u || path_len >= (DWORD)(sizeof(path_buf) / sizeof(path_buf[0])))
    {
        return 0;
    }

    hfile = CreateFileW(path_buf,
                        GENERIC_READ,
                        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                        NULL,
                        OPEN_EXISTING,
                        FILE_ATTRIBUTE_NORMAL,
                        NULL);
    if (hfile == INVALID_HANDLE_VALUE)
    {
        return 0;
    }
    if (!GetFileSizeEx(hfile, &file_size_li) || file_size_li.QuadPart < (LONGLONG)sizeof(IMAGE_DOS_HEADER))
    {
        goto cleanup;
    }
    file_size = (uint64_t)file_size_li.QuadPart;

    hmap = CreateFileMappingW(hfile, NULL, PAGE_READONLY, 0u, 0u, NULL);
    if (hmap == NULL)
    {
        goto cleanup;
    }
    file_base = (const unsigned char *)MapViewOfFile(hmap, FILE_MAP_READ, 0u, 0u, 0u);
    if (file_base == NULL)
    {
        goto cleanup;
    }

    memcpy(&dos, file_base, sizeof(dos));
    if (dos.e_magic != IMAGE_DOS_SIGNATURE
        || dos.e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER)
        || (uint64_t)dos.e_lfanew > file_size
        || file_size - (uint64_t)dos.e_lfanew < sizeof(IMAGE_NT_HEADERS64))
    {
        goto cleanup;
    }

    memcpy(&nt, file_base + (uint64_t)dos.e_lfanew, sizeof(nt));
    if (nt.Signature != IMAGE_NT_SIGNATURE
        || nt.FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64
        || nt.OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC
        || nt.FileHeader.NumberOfSections == 0u
        || nt.FileHeader.NumberOfSections > 128u)
    {
        goto cleanup;
    }

    sec_table_off = (uint64_t)dos.e_lfanew
                  + offsetof(IMAGE_NT_HEADERS64, OptionalHeader)
                  + (uint64_t)nt.FileHeader.SizeOfOptionalHeader;
    if (sec_table_off > file_size
        || file_size - sec_table_off < (uint64_t)nt.FileHeader.NumberOfSections * sizeof(IMAGE_SECTION_HEADER))
    {
        goto cleanup;
    }
    memcpy(sections,
           file_base + sec_table_off,
           (size_t)nt.FileHeader.NumberOfSections * sizeof(IMAGE_SECTION_HEADER));

    if (!pe_find_export_rva_in_image(file_base, file_size, &nt, sections,
                                     nt.FileHeader.NumberOfSections, name1, &rva1))
    {
        goto cleanup;
    }
    if (rva1 >= nt.OptionalHeader.SizeOfImage
        || nt.OptionalHeader.SizeOfImage - rva1 < SPORE_DEFINE_PROLOGUE_READ_LEN)
    {
        goto cleanup;
    }
    if (out_bytes1 != NULL)
    {
        if (!pe_rva_to_file_offset(sections, nt.FileHeader.NumberOfSections, file_size,
                                   rva1, SPORE_DEFINE_PROLOGUE_READ_LEN, 1, &foff1))
        {
            goto cleanup;
        }
        memcpy(out_bytes1, file_base + foff1, SPORE_DEFINE_PROLOGUE_READ_LEN);
        image_delta = (int64_t)((uintptr_t)h_mod - (uintptr_t)nt.OptionalHeader.ImageBase);
        if (!pe_apply_base_relocs_for_range(file_base, file_size, &nt, sections,
                                            nt.FileHeader.NumberOfSections, image_delta,
                                            rva1, out_bytes1, SPORE_DEFINE_PROLOGUE_READ_LEN))
        {
            goto cleanup;
        }
    }
    *out_va1 = (uintptr_t)h_mod + (uintptr_t)rva1;

    if (name2 != NULL && out_va2 != NULL
        && pe_find_export_rva_in_image(file_base, file_size, &nt, sections,
                                       nt.FileHeader.NumberOfSections, name2, &rva2)
        && rva2 < nt.OptionalHeader.SizeOfImage)
    {
        *out_va2 = (uintptr_t)h_mod + (uintptr_t)rva2;
    }
    if (name3 != NULL && out_va3 != NULL
        && pe_find_export_rva_in_image(file_base, file_size, &nt, sections,
                                       nt.FileHeader.NumberOfSections, name3, &rva3)
        && rva3 < nt.OptionalHeader.SizeOfImage)
    {
        *out_va3 = (uintptr_t)h_mod + (uintptr_t)rva3;
    }
    if (out_img_end != NULL)
    {
        *out_img_end = (uintptr_t)h_mod + (uintptr_t)nt.OptionalHeader.SizeOfImage;
    }
    ok = 1;

cleanup:
    if (file_base != NULL)
    {
        UnmapViewOfFile(file_base);
    }
    if (hmap != NULL)
    {
        CloseHandle(hmap);
    }
    if (hfile != INVALID_HANDLE_VALUE)
    {
        CloseHandle(hfile);
    }
    return ok;
}

static void probe_native_function_offset(JNIEnv *env, jclass owner, SporeLookupInspectBaseline *b)
{
    jclass cls_class = NULL;
    jclass cls_loader = NULL;
    jmethodID mid_for_name0 = NULL;
    jmethodID mid_find_loaded0 = NULL;
    jmethodID mid_define0 = NULL;
    jmethodID mid_unbound = NULL;
    uintptr_t m1 = 0u;
    uintptr_t m2 = 0u;
    size_t off;
    size_t matched_off = 0u;
    int match_count = 0;

    if (env == NULL || *env == NULL || b == NULL
        || b->va_java_for_name0 == 0u || b->va_java_find_loaded0 == 0u)
    {
        return;
    }

    cls_class = (*env)->FindClass(env, "java/lang/Class");
    if (cls_class == NULL || (*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        goto cleanup;
    }
    cls_loader = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (cls_loader == NULL || (*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        goto cleanup;
    }

    mid_for_name0 = (*env)->GetStaticMethodID(
        env, cls_class, "forName0",
        "(Ljava/lang/String;ZLjava/lang/ClassLoader;Ljava/lang/Class;)Ljava/lang/Class;");
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        mid_for_name0 = NULL;
    }
    mid_find_loaded0 = (*env)->GetMethodID(
        env, cls_loader, "findLoadedClass0",
        "(Ljava/lang/String;)Ljava/lang/Class;");
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        mid_find_loaded0 = NULL;
    }
    mid_define0 = (*env)->GetStaticMethodID(
        env, cls_loader, "defineClass0",
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIILjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;");
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        mid_define0 = NULL;
    }

    if (mid_for_name0 == NULL || mid_find_loaded0 == NULL || mid_define0 == NULL)
    {
        goto cleanup;
    }
    if (!is_plausible_user_ptr((uintptr_t)mid_for_name0)
        || !is_plausible_user_ptr((uintptr_t)mid_find_loaded0)
        || !is_readable_range((const void *)mid_for_name0, sizeof(uintptr_t))
        || !is_readable_range((const void *)mid_find_loaded0, sizeof(uintptr_t)))
    {
        goto cleanup;
    }
    m1 = atomic_load_uptr_at((const void *)mid_for_name0, 0u);
    m2 = atomic_load_uptr_at((const void *)mid_find_loaded0, 0u);
    if (!is_plausible_user_ptr(m1) || !is_plausible_user_ptr(m2)
        || !is_readable_range((const void *)m1, 256u)
        || !is_readable_range((const void *)m2, 256u))
    {
        goto cleanup;
    }

    /* Self-verifying 2-anchor probe: both resolved java.dll natives must agree on exact offset. */
    for (off = 0u; off <= 248u; off += sizeof(uintptr_t))
    {
        uintptr_t p1 = atomic_load_uptr_at((const void *)m1, off);
        uintptr_t p2 = atomic_load_uptr_at((const void *)m2, off);
        if (p1 == b->va_java_for_name0 && p2 == b->va_java_find_loaded0)
        {
            matched_off = off;
            match_count++;
        }
    }
    if (match_count == 1)
    {
        b->off_native_function = matched_off;
        b->mid_define_class0 = mid_define0;
        b->has_native_fn_offset = 1;

        if (owner != NULL)
        {
            mid_unbound = (*env)->GetStaticMethodID(env, owner, "unboundNativeAnchor0", "()V");
            if ((*env)->ExceptionCheck(env))
            {
                (*env)->ExceptionClear(env);
                mid_unbound = NULL;
            }
            if (mid_unbound != NULL
                && is_plausible_user_ptr((uintptr_t)mid_unbound)
                && is_readable_range((const void *)mid_unbound, sizeof(uintptr_t)))
            {
                uintptr_t m_unbound = atomic_load_uptr_at((const void *)mid_unbound, 0u);
                if (is_plausible_user_ptr(m_unbound)
                    && is_readable_range((const void *)m_unbound, matched_off + sizeof(uintptr_t)))
                {
                    b->unbound_native_stub = atomic_load_uptr_at((const void *)m_unbound, matched_off);
                }
            }
        }
    }

cleanup:
    if (cls_class != NULL)
    {
        (*env)->DeleteLocalRef(env, cls_class);
    }
    if (cls_loader != NULL)
    {
        (*env)->DeleteLocalRef(env, cls_loader);
    }
}

static int ensure_lookup_inspect_baseline(JNIEnv *env, jclass owner)
{
    int state = __atomic_load_n(&g_lookup_inspect_state, __ATOMIC_ACQUIRE);
    int expected = 0;

    if (state == 2)
    {
        return 1;
    }
    if (state < 0)
    {
        return 0;
    }

    if (__atomic_compare_exchange_n(&g_lookup_inspect_state, &expected, 1, 0,
                                    __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE))
    {
        SporeLookupInspectBaseline tmp;
        uintptr_t slot_dws = 0u;
        uintptr_t slot_ldc = 0u;
        int ok = 0;

        memset(&tmp, 0, sizeof(tmp));
        tmp.h_jvm = GetModuleHandleA("jvm.dll");
        tmp.h_java = GetModuleHandleA("java.dll");
        if (tmp.h_jvm != NULL && tmp.h_java != NULL)
        {
            tmp.jvm_base = (uintptr_t)tmp.h_jvm;
            if (read_disk_module_exports(tmp.h_jvm,
                                         "JVM_LookupDefineClass", &tmp.va_ldc, tmp.disk_ldc,
                                         NULL, NULL,
                                         NULL, NULL,
                                         &tmp.jvm_end)
                && read_disk_module_exports(tmp.h_java,
                                            "Java_java_lang_ClassLoader_defineClass0", &tmp.va_java_dc0, tmp.disk_java_dc0,
                                            "Java_java_lang_Class_forName0", &tmp.va_java_for_name0,
                                            "Java_java_lang_ClassLoader_findLoadedClass0", &tmp.va_java_find_loaded0,
                                            NULL)
                && find_java_dll_iat_slots(tmp.h_java, &slot_dws, &slot_ldc))
            {
                tmp.slot_ldc = slot_ldc;
                probe_native_function_offset(env, owner, &tmp);
                g_lookup_inspect_baseline = tmp;
                ok = 1;
            }
        }
        __atomic_store_n(&g_lookup_inspect_state, ok ? 2 : -1, __ATOMIC_RELEASE);
        return ok;
    }

    /* Spin briefly while initializing thread completes. */
    while ((state = __atomic_load_n(&g_lookup_inspect_state, __ATOMIC_ACQUIRE)) == 1)
    {
        SwitchToThread();
    }
    return state == 2;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_inspectLookupDefineClassHook0
  (JNIEnv *env, jclass owner)
{
    jint flags = 0;
    const SporeLookupInspectBaseline *b;
    SporeJvmtiFilterState *st;
    uintptr_t iat_target = 0u;
    uintptr_t eat_target = 0u;
    uintptr_t spore_iat_handler = 0u;
    uintptr_t spore_clean_ldc = 0u;
    uintptr_t spore_dc0_handler = 0u;
    int spore_filter_on = 0;

    if (!ensure_lookup_inspect_baseline(env, owner))
    {
        return (jint)SPORE_LDC_PROBE_FAILED;
    }
    b = &g_lookup_inspect_baseline;
    flags |= SPORE_LDC_PROBE_OK;

    /* Read process-wide Spore state (safe even if another ClassLoader's DLL installed it). */
    st = get_or_init_shared_state();
    if (st != NULL)
    {
        spore_filter_on = __atomic_load_n(&st->define_filter_installed, __ATOMIC_ACQUIRE) != 0;
        spore_iat_handler = __atomic_load_n(&st->iat_handler_lookup_define, __ATOMIC_ACQUIRE);
        spore_clean_ldc = (uintptr_t)__atomic_load_n(&st->clean_lookup_define, __ATOMIC_ACQUIRE);
        spore_dc0_handler = __atomic_load_n(&st->define_class0_handler, __ATOMIC_ACQUIRE);
    }
    if (spore_dc0_handler != 0u)
    {
        flags |= SPORE_LDC_SPORE_DC0_ACTIVE;
    }

    /* 1. Check jvm.dll!JVM_LookupDefineClass live prologue vs relocated disk bytes. */
    if (!is_readable_range((const void *)b->va_ldc, SPORE_DEFINE_DIFF_SCAN_LEN)
        || memcmp((const void *)b->va_ldc, b->disk_ldc, SPORE_DEFINE_DIFF_SCAN_LEN) != 0)
    {
        flags |= SPORE_LDC_JVM_INLINE_HOOK;
    }

    /* 2. Check jvm.dll EAT for JVM_LookupDefineClass. */
    eat_target = (uintptr_t)GetProcAddress(b->h_jvm, "JVM_LookupDefineClass");
    if (eat_target == 0u || eat_target != b->va_ldc)
    {
        flags |= SPORE_LDC_JVM_EAT_HOOK;
    }

    /* 3. Check java.dll IAT slot for JVM_LookupDefineClass. */
    if (!is_readable_range((const void *)b->slot_ldc, sizeof(uintptr_t)))
    {
        flags |= SPORE_LDC_JAVA_IAT_FOREIGN;
    }
    else
    {
        iat_target = atomic_load_uptr_at((const void *)b->slot_ldc, 0u);
        if (spore_filter_on
            && spore_iat_handler != 0u
            && spore_clean_ldc != 0u
            && iat_target == spore_iat_handler
            && is_executable_code_ptr(spore_clean_ldc))
        {
            flags |= SPORE_LDC_SPORE_IAT_ACTIVE;
        }
        else if (iat_target != b->va_ldc)
        {
            flags |= SPORE_LDC_JAVA_IAT_FOREIGN;
        }
    }

    /* 4. Check java.dll!Java_java_lang_ClassLoader_defineClass0 live prologue vs disk bytes. */
    if (!is_readable_range((const void *)b->va_java_dc0, SPORE_DEFINE_DIFF_SCAN_LEN)
        || memcmp((const void *)b->va_java_dc0, b->disk_java_dc0, SPORE_DEFINE_DIFF_SCAN_LEN) != 0)
    {
        flags |= SPORE_LDC_JAVA_WRAPPER_INLINE_HOOK;
    }

    /* 5. Check ClassLoader.defineClass0 native_function binding (catches foreign RegisterNatives). */
    if (b->has_native_fn_offset
        && b->mid_define_class0 != NULL
        && is_readable_range((const void *)b->mid_define_class0, sizeof(uintptr_t)))
    {
        uintptr_t m_dc0 = atomic_load_uptr_at((const void *)b->mid_define_class0, 0u);
        if (is_plausible_user_ptr(m_dc0)
            && is_readable_range((const void *)m_dc0, b->off_native_function + sizeof(uintptr_t)))
        {
            uintptr_t fn_ptr = atomic_load_uptr_at((const void *)m_dc0, b->off_native_function);
            int is_unbound_stub = (b->unbound_native_stub != 0u && fn_ptr == b->unbound_native_stub);
            int is_jvm_lazy_stub = is_unbound_stub || (fn_ptr >= b->jvm_base && fn_ptr < b->jvm_end);
            int is_clean_java_fn = (fn_ptr == b->va_java_dc0);
            int is_spore_dc0_fn = (spore_dc0_handler != 0u && fn_ptr == spore_dc0_handler);
            if (fn_ptr != 0u && !is_jvm_lazy_stub && !is_clean_java_fn && !is_spore_dc0_fn)
            {
                flags |= SPORE_LDC_REGISTERNATIVES_FOREIGN;
            }
        }
    }

    return flags;
}

#else /* Non-64-bit Windows: fail-closed soft degradation */

jint spore_jvmti_open_internal_env(JavaVM *vm,
                                   jvmtiEnv **out,
                                   jint version,
                                   int persistent_whitelist)
{
    (void)persistent_whitelist;
    if (out != NULL)
    {
        *out = NULL;
    }
    if (vm == NULL || out == NULL || *vm == NULL)
    {
        return JNI_EINVAL;
    }
    return (*vm)->GetEnv(vm, (void **)out, version);
}

jvmtiError spore_jvmti_dispose_internal_env(jvmtiEnv *env)
{
    if (env == NULL || *env == NULL || (*env)->DisposeEnvironment == NULL)
    {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    return (*env)->DisposeEnvironment(env);
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installJvmtiFilter0
  (JNIEnv *env, jclass owner, jobjectArray prefixes, jint mode)
{
    (void)env;
    (void)owner;
    (void)prefixes;
    (void)mode;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isJvmtiFilterInstalled0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installDefineClassFilter0
  (JNIEnv *env, jclass owner, jobjectArray prefixes)
{
    (void)env;
    (void)owner;
    (void)prefixes;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isDefineClassFilterInstalled0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installDefineClassTransformerHook0
  (JNIEnv *env, jclass cls, jobject owner, jstring required_ascii_hint)
{
    (void)env;
    (void)cls;
    (void)owner;
    (void)required_ascii_hint;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isDefineClassTransformerHookInstalled0
  (JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installLookupDefineHook0
  (JNIEnv *env, jclass cls, jobject owner)
{
    (void)env;
    (void)cls;
    (void)owner;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isLookupDefineHookInstalled0
  (JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return JNI_FALSE;
}

JNIEXPORT jobject JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_getOrInitSharedIterableFilterHolder0
  (JNIEnv *env, jclass cls, jobject candidate)
{
    (void)env;
    (void)cls;
    return candidate;
}

void spore_jvmti_publish_define_class0_handler(uintptr_t handler)
{
    (void)handler;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_inspectLookupDefineClassHook0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jint)SPORE_LDC_PROBE_FAILED;
}

#endif /* _WIN64 */
