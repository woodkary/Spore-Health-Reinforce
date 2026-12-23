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

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

#define SPORE_FILTER_SHM_MAGIC      UINT64_C(0x53504F52454A564D) /* "SPOREJVM" */
#define SPORE_FILTER_SHM_VERSION    1u
#define SPORE_FILTER_STATE_MAGIC    UINT64_C(0x53504F5245535431) /* "SPOREST1" */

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
    uint64_t magic;
    uint32_t version;
    uint32_t reserved;
    uint64_t state_ptr;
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

typedef struct SporeJvmtiFilterState {
    uint64_t magic;
    uint32_t version;
    int installed; /* atomic: 0 = not installed, 1 = installed */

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
} SporeJvmtiFilterState;

static SporeJvmtiFilterState *g_local_state = NULL; /* atomic cache in this DLL copy */
static HANDLE g_local_shm_handle = NULL;            /* keeps file mapping alive in process */
static volatile int g_probe_sentinel_sink = 0;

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

    UnmapViewOfFile(hdr);
    hdr = NULL;

    if (state != NULL)
    {
        g_local_shm_handle = hmap;
        hmap = NULL;
        __atomic_store_n(&g_local_state, state, __ATOMIC_RELEASE);
    }
    else if (hmap != NULL)
    {
        CloseHandle(hmap);
        hmap = NULL;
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

#endif /* _WIN64 */
