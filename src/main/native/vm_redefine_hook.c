#include "spore_vm_redefine.h"
#include "spore_jvmti_filter.h"
#include "spore_cfp_bypass.h"

#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#if defined(_WIN32) && (defined(_M_X64) || defined(__x86_64__))

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#if defined(_MSC_VER)
#define SPORE_VM_TLS __declspec(thread)
#else
#define SPORE_VM_TLS _Thread_local
#endif

#define SPORE_VM_REDEF_VTABLE_SLOTS   9
#define SPORE_VM_REDEF_OP_BUF_SIZE    512
#define SPORE_VM_REDEF_TRAMP_STRIDE   128u
#define SPORE_VM_REDEF_PROLOGUE_LEN   64u
#define SPORE_VM_LOAD_KIND_REDEFINE   0x66

typedef unsigned char (*vm_doit_prologue_fn)(void *self);
typedef void (*vm_redefine_ctor_fn)(void *self,
                                    jint class_count,
                                    const jvmtiClassDefinition *class_defs,
                                    jint class_load_kind);
typedef void (*vm_thread_execute_fn)(void *op);
typedef jvmtiError (*jvmti_retransform_member_fn)(void *jvmti_env_this,
                                                  jint class_count,
                                                  const jclass *classes);
typedef jvmtiError (*jvmti_redefine_member_fn)(void *jvmti_env_this,
                                               jint class_count,
                                               const jvmtiClassDefinition *defs);
typedef void (*safepoint_slow_fn)(void *java_thread, unsigned char blocking);
typedef void (*check_special_cond_fn)(void *java_thread, unsigned char is_java);

typedef struct SporeCapturedClass {
    jclass klass;
    unsigned char *bytes;
    jint length;
} SporeCapturedClass;

typedef struct SporeCaptureCtx {
    SporeCapturedClass *items;
    jint count;
    int hook_invoked;
    int oom;
} SporeCaptureCtx;

/* Synchronization for one-time initialization. */
static SRWLOCK g_init_lock = SRWLOCK_INIT;
static volatile int g_ready_tier = SPORE_VM_REDEF_TIER_NONE;
static int g_init_attempted = 0;

/* VM_RedefineClasses vtable & dynamic offsets. */
static uintptr_t *g_live_vtable = NULL;
static uintptr_t g_disk_vtable_live[SPORE_VM_REDEF_VTABLE_SLOTS];
static uintptr_t g_shadow_vtable[SPORE_VM_REDEF_VTABLE_SLOTS];
static vm_doit_prologue_fn g_orig_doit_prologue = NULL;
static int g_vtable1_hooked = 0;

static unsigned char g_disk_doit_bytes[SPORE_VM_REDEF_PROLOGUE_LEN];
static int g_disk_doit_captured = 0;

static size_t g_off_class_count = 0x18u;
static size_t g_off_class_defs  = 0x20u;
static size_t g_off_res         = 0x50u;

/* Resolved HotSpot internal entry points (live addresses). */
static vm_redefine_ctor_fn g_vm_redefine_ctor = NULL;
static vm_thread_execute_fn g_vm_thread_execute = NULL;
static jvmti_retransform_member_fn g_jvmti_retransform_member = NULL;

/* Disk-backed Clean Bypass Trampolines (Tier B). */
static jvmti_retransform_member_fn g_clean_retransform_member = NULL;
static vm_redefine_ctor_fn g_clean_vm_redefine_ctor = NULL;
static vm_thread_execute_fn g_clean_vm_thread_execute = NULL;
static uintptr_t g_clean_doit_va = 0u;

/* ThreadInVMfromNative transition state (derived from gHotSpotVMStructs + jvmti_RedefineClasses). */
static int g_thread_trans_ready = 0;
static uintptr_t g_jni_env_offset = 0u;
static uint32_t g_off_thread_state = 0u;
static uint32_t g_off_suspend_flags = 0u;
static uint32_t g_off_async_exc = 0u;
static uint32_t g_off_poll_word = 0u;
static safepoint_slow_fn g_safepoint_process_slow = NULL;
static check_special_cond_fn g_check_special_cond = NULL;

/* Per-thread capture context and telemetry. */
static SPORE_VM_TLS SporeCaptureCtx *g_tls_capture_ctx = NULL;
static SPORE_VM_TLS int g_tls_last_used_tier = SPORE_VM_REDEF_TIER_NONE;

/* ------------------------------------------------------------------------- */
/* PE Disk Image Helpers                                                     */
/* ------------------------------------------------------------------------- */

typedef struct SporeDiskPe {
    unsigned char *raw;
    DWORD raw_size;
    uint64_t pref_image_base;
    const IMAGE_SECTION_HEADER *sections;
    WORD num_sections;
    DWORD text_rva;
    DWORD text_raw_off;
    DWORD text_raw_sz;
    DWORD rdata_rva;
    DWORD rdata_raw_off;
    DWORD rdata_raw_sz;
    DWORD pdata_rva;
    DWORD pdata_sz;
} SporeDiskPe;

static int load_module_disk_pe(HMODULE mod, SporeDiskPe *out)
{
    char path[MAX_PATH * 2];
    DWORD path_len;
    HANDLE hf;
    LARGE_INTEGER li;
    DWORD rd = 0;
    const IMAGE_DOS_HEADER *dos;
    const IMAGE_NT_HEADERS64 *nt;
    const IMAGE_SECTION_HEADER *sec;
    WORD i;

    memset(out, 0, sizeof(*out));
    path_len = GetModuleFileNameA(mod, path, (DWORD)(sizeof(path) - 1u));
    if (path_len == 0 || path_len >= sizeof(path) - 1u)
    {
        return 0;
    }
    path[path_len] = '\0';

    hf = CreateFileA(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                     NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (hf == INVALID_HANDLE_VALUE)
    {
        return 0;
    }
    if (!GetFileSizeEx(hf, &li) || li.QuadPart < (LONGLONG)sizeof(IMAGE_DOS_HEADER)
        || li.QuadPart > (LONGLONG)(128LL * 1024LL * 1024LL))
    {
        CloseHandle(hf);
        return 0;
    }
    out->raw_size = (DWORD)li.QuadPart;
    out->raw = (unsigned char *)malloc(out->raw_size);
    if (out->raw == NULL)
    {
        CloseHandle(hf);
        return 0;
    }
    if (!ReadFile(hf, out->raw, out->raw_size, &rd, NULL) || rd != out->raw_size)
    {
        free(out->raw);
        out->raw = NULL;
        CloseHandle(hf);
        return 0;
    }
    CloseHandle(hf);

    dos = (const IMAGE_DOS_HEADER *)out->raw;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew <= 0
        || (DWORD)dos->e_lfanew + sizeof(IMAGE_NT_HEADERS64) > out->raw_size)
    {
        free(out->raw);
        out->raw = NULL;
        return 0;
    }
    nt = (const IMAGE_NT_HEADERS64 *)(out->raw + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE || nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC)
    {
        free(out->raw);
        out->raw = NULL;
        return 0;
    }
    out->pref_image_base = nt->OptionalHeader.ImageBase;
    out->num_sections = nt->FileHeader.NumberOfSections;
    sec = IMAGE_FIRST_SECTION(nt);
    if ((const unsigned char *)(sec + out->num_sections) > out->raw + out->raw_size)
    {
        free(out->raw);
        out->raw = NULL;
        return 0;
    }
    out->sections = sec;
    if (nt->OptionalHeader.NumberOfRvaAndSizes > IMAGE_DIRECTORY_ENTRY_EXCEPTION)
    {
        out->pdata_rva = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXCEPTION].VirtualAddress;
        out->pdata_sz = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXCEPTION].Size;
    }

    for (i = 0; i < out->num_sections; ++i)
    {
        if (strncmp((const char *)sec[i].Name, ".text", 8) == 0)
        {
            out->text_rva = sec[i].VirtualAddress;
            out->text_raw_off = sec[i].PointerToRawData;
            out->text_raw_sz = sec[i].SizeOfRawData;
        }
        else if (strncmp((const char *)sec[i].Name, ".rdata", 8) == 0)
        {
            out->rdata_rva = sec[i].VirtualAddress;
            out->rdata_raw_off = sec[i].PointerToRawData;
            out->rdata_raw_sz = sec[i].SizeOfRawData;
        }
    }

    if (out->text_raw_sz == 0 || out->rdata_raw_sz == 0
        || (uint64_t)out->text_raw_off + out->text_raw_sz > out->raw_size
        || (uint64_t)out->rdata_raw_off + out->rdata_raw_sz > out->raw_size)
    {
        free(out->raw);
        out->raw = NULL;
        return 0;
    }
    return 1;
}

static void free_disk_pe(SporeDiskPe *pe)
{
    if (pe != NULL && pe->raw != NULL)
    {
        free(pe->raw);
        pe->raw = NULL;
    }
}

static const unsigned char *disk_rva_ptr(const SporeDiskPe *pe, DWORD rva, size_t min_bytes)
{
    WORD i;
    for (i = 0; i < pe->num_sections; ++i)
    {
        DWORD va = pe->sections[i].VirtualAddress;
        DWORD raw_sz = pe->sections[i].SizeOfRawData;
        DWORD raw_off = pe->sections[i].PointerToRawData;
        if (rva >= va && (uint64_t)(rva - va) + min_bytes <= (uint64_t)raw_sz)
        {
            uint64_t file_off = (uint64_t)raw_off + (uint64_t)(rva - va);
            if (file_off + min_bytes <= (uint64_t)pe->raw_size)
            {
                return pe->raw + file_off;
            }
        }
    }
    return NULL;
}

static DWORD find_func_start_pdata(const SporeDiskPe *pe, DWORD rva)
{
    const RUNTIME_FUNCTION *tbl;
    DWORD n;
    DWORD lo, hi;
    const RUNTIME_FUNCTION *rf = NULL;
    int hops;

    if (pe->pdata_rva == 0 || pe->pdata_sz < sizeof(RUNTIME_FUNCTION))
    {
        return 0;
    }
    tbl = (const RUNTIME_FUNCTION *)disk_rva_ptr(pe, pe->pdata_rva, pe->pdata_sz);
    if (tbl == NULL)
    {
        return 0;
    }
    n = pe->pdata_sz / (DWORD)sizeof(RUNTIME_FUNCTION);
    lo = 0;
    hi = n;
    while (lo < hi)
    {
        DWORD mid = lo + (hi - lo) / 2u;
        if (rva < tbl[mid].BeginAddress)
        {
            hi = mid;
        }
        else if (rva >= tbl[mid].EndAddress)
        {
            lo = mid + 1u;
        }
        else
        {
            rf = &tbl[mid];
            break;
        }
    }
    if (rf == NULL)
    {
        return 0;
    }
    /* Follow UNW_FLAG_CHAININFO (bit 0x04 in Flags = byte0 >> 3) to root function start. */
    for (hops = 0; hops < 8; ++hops)
    {
        DWORD unw_rva = rf->UnwindData & ~1u;
        const unsigned char *unw = disk_rva_ptr(pe, unw_rva, 4u);
        unsigned char flags;
        unsigned char count_of_codes;
        size_t chain_off;
        const RUNTIME_FUNCTION *chained;
        if (unw == NULL)
        {
            break;
        }
        flags = (unsigned char)((unw[0] >> 3) & 0x1Fu);
        if ((flags & 0x04u) == 0u)
        {
            break;
        }
        count_of_codes = unw[2];
        chain_off = 4u + (((size_t)count_of_codes + ((size_t)count_of_codes & 1u)) * 2u);
        chained = (const RUNTIME_FUNCTION *)disk_rva_ptr(pe, unw_rva + (DWORD)chain_off, sizeof(RUNTIME_FUNCTION));
        if (chained == NULL || chained->BeginAddress == 0 || chained->BeginAddress == rf->BeginAddress)
        {
            break;
        }
        rf = chained;
    }
    return rf->BeginAddress;
}

static int find_text_lea_refs(const SporeDiskPe *pe, DWORD target_rva, DWORD *out_rvas, int max_out)
{
    const unsigned char *text = pe->raw + pe->text_raw_off;
    DWORD sz = pe->text_raw_sz;
    DWORD i;
    int found = 0;

    for (i = 0; i + 7u <= sz; ++i)
    {
        if ((text[i] == 0x48u || text[i] == 0x4Cu) && text[i + 1u] == 0x8Du && (text[i + 2u] & 0xC7u) == 0x05u)
        {
            int32_t disp = 0;
            DWORD eff;
            memcpy(&disp, text + i + 3u, sizeof(disp));
            eff = (DWORD)((int64_t)pe->text_rva + (int64_t)i + 7 + (int64_t)disp);
            if (eff == target_rva)
            {
                if (found < max_out)
                {
                    out_rvas[found] = pe->text_rva + i;
                }
                found++;
            }
        }
    }
    return found;
}

static int find_text_call_refs(const SporeDiskPe *pe, DWORD target_rva, DWORD *out_rvas, int max_out)
{
    const unsigned char *text = pe->raw + pe->text_raw_off;
    DWORD sz = pe->text_raw_sz;
    DWORD i;
    int found = 0;

    for (i = 0; i + 5u <= sz; ++i)
    {
        if (text[i] == 0xE8u)
        {
            int32_t disp = 0;
            DWORD eff;
            memcpy(&disp, text + i + 1u, sizeof(disp));
            eff = (DWORD)((int64_t)pe->text_rva + (int64_t)i + 5 + (int64_t)disp);
            if (eff == target_rva)
            {
                if (found < max_out)
                {
                    out_rvas[found] = pe->text_rva + i;
                }
                found++;
            }
        }
    }
    return found;
}

static DWORD find_leaf_or_pdata_func_start(const SporeDiskPe *pe, DWORD rva)
{
    DWORD pdata_start = find_func_start_pdata(pe, rva);
    DWORD back;
    DWORD best_aligned = 0;

    if (pdata_start != 0)
    {
        return pdata_start;
    }
    /* Leaf functions on x64 Windows PE (such as VM_RedefineClasses::VM_RedefineClasses)
     * omit .pdata RUNTIME_FUNCTION entries. Scan backward up to 64 bytes for a function
     * boundary preceded by int3/ret padding that is directly CALL-referenced in .text. */
    for (back = 0; back <= 64u && rva >= pe->text_rva + back; ++back)
    {
        DWORD cand = rva - back;
        const unsigned char *prev = (cand > pe->text_rva) ? disk_rva_ptr(pe, cand - 1u, 1u) : NULL;
        if (prev != NULL && (*prev == 0xCCu || *prev == 0xC3u))
        {
            DWORD dummy[4];
            if (find_text_call_refs(pe, cand, dummy, 4) >= 1)
            {
                return cand;
            }
            if (best_aligned == 0 && (cand & 0xFu) == 0u)
            {
                best_aligned = cand;
            }
        }
    }
    return best_aligned;
}

/* ------------------------------------------------------------------------- */
/* gHotSpotVMStructs Lookup                                                  */
/* ------------------------------------------------------------------------- */

static int lookup_vmstruct_offset(HMODULE h_jvm,
                                  const char *wanted_type,
                                  const char *wanted_field,
                                  uint32_t *out_offset)
{
    const unsigned char *const *table_ptr;
    const uint64_t *p_type_off;
    const uint64_t *p_field_off;
    const uint64_t *p_off_off;
    const uint64_t *p_static_off;
    const uint64_t *p_stride;
    const unsigned char *table;
    uint64_t type_off, field_off, off_off, static_off, stride;
    int i;

    table_ptr = (const unsigned char *const *)GetProcAddress(h_jvm, "gHotSpotVMStructs");
    p_type_off = (const uint64_t *)GetProcAddress(h_jvm, "gHotSpotVMStructEntryTypeNameOffset");
    p_field_off = (const uint64_t *)GetProcAddress(h_jvm, "gHotSpotVMStructEntryFieldNameOffset");
    p_off_off = (const uint64_t *)GetProcAddress(h_jvm, "gHotSpotVMStructEntryOffsetOffset");
    p_static_off = (const uint64_t *)GetProcAddress(h_jvm, "gHotSpotVMStructEntryIsStaticOffset");
    p_stride = (const uint64_t *)GetProcAddress(h_jvm, "gHotSpotVMStructEntryArrayStride");
    if (table_ptr == NULL || *table_ptr == NULL
        || p_type_off == NULL || p_field_off == NULL || p_off_off == NULL
        || p_static_off == NULL || p_stride == NULL)
    {
        return 0;
    }
    table = *table_ptr;
    type_off = *p_type_off;
    field_off = *p_field_off;
    off_off = *p_off_off;
    static_off = *p_static_off;
    stride = *p_stride;
    if (stride < 24u || stride > 128u)
    {
        return 0;
    }

    for (i = 0; i < 20000; ++i)
    {
        const unsigned char *e = table + (size_t)i * (size_t)stride;
        const char *tn = *(const char *const *)(e + type_off);
        const char *fn = *(const char *const *)(e + field_off);
        if (tn == NULL && fn == NULL)
        {
            break;
        }
        if (tn != NULL && fn != NULL
            && strcmp(tn, wanted_type) == 0
            && strcmp(fn, wanted_field) == 0)
        {
            int32_t is_static = *(const int32_t *)(e + static_off);
            uint64_t off = *(const uint64_t *)(e + off_off);
            if (!is_static && off > 0u && off < 0x4000u)
            {
                *out_offset = (uint32_t)off;
                return 1;
            }
        }
    }
    return 0;
}

/* ------------------------------------------------------------------------- */
/* Anchor Discovery & Verification                                           */
/* ------------------------------------------------------------------------- */

static int discover_vm_redefine_vtable(const SporeDiskPe *pe,
                                       DWORD *out_vt_rva,
                                       DWORD out_slot_rvas[SPORE_VM_REDEF_VTABLE_SLOTS])
{
    static const char k_anchor[] = ", redefining class %s";
    const size_t anchor_len = sizeof(k_anchor) - 1u;
    const unsigned char *rdata = pe->raw + pe->rdata_raw_off;
    const unsigned char *text = pe->raw + pe->text_raw_off;
    DWORD str_rva = 0;
    DWORD ref_rvas[4];
    int n_refs;
    DWORD i;

    for (i = 0; i + anchor_len <= pe->rdata_raw_sz; ++i)
    {
        if (memcmp(rdata + i, k_anchor, anchor_len) == 0)
        {
            str_rva = pe->rdata_rva + i;
            break;
        }
    }
    if (str_rva == 0)
    {
        return 0;
    }

    n_refs = find_text_lea_refs(pe, str_rva, ref_rvas, 4);
    if (n_refs <= 0)
    {
        return 0;
    }

    /* Locate pointer to print_on_error (within [ref - 0x200, ref]) in .rdata -> vtable[7]. */
    for (i = 0; i + 8u <= pe->rdata_raw_sz; i += 8u)
    {
        uint64_t val = 0;
        memcpy(&val, rdata + i, sizeof(val));
        if (val < pe->pref_image_base + pe->text_rva
            || val >= pe->pref_image_base + pe->text_rva + pe->text_raw_sz)
        {
            continue;
        }
        {
            DWORD ptr_rva = (DWORD)(val - pe->pref_image_base);
            int matched_ref = 0;
            int r;
            for (r = 0; r < n_refs && r < 4; ++r)
            {
                if (ptr_rva <= ref_rvas[r] && ref_rvas[r] - ptr_rva <= 0x200u)
                {
                    matched_ref = 1;
                    break;
                }
            }
            if (!matched_ref)
            {
                continue;
            }
        }

        /* Expect print_on_error at vtable[7] (7 slots before, 1 slot after). */
        if (i < 7u * 8u || i + 2u * 8u > pe->rdata_raw_sz)
        {
            continue;
        }
        {
            const unsigned char *vt_raw = rdata + (i - 7u * 8u);
            DWORD slots[SPORE_VM_REDEF_VTABLE_SLOTS];
            int k;
            int all_in_text = 1;

            for (k = 0; k < SPORE_VM_REDEF_VTABLE_SLOTS; ++k)
            {
                uint64_t sv = 0;
                memcpy(&sv, vt_raw + (size_t)k * 8u, sizeof(sv));
                if (sv < pe->pref_image_base + pe->text_rva
                    || sv >= pe->pref_image_base + pe->text_rva + pe->text_raw_sz)
                {
                    all_in_text = 0;
                    break;
                }
                slots[k] = (DWORD)(sv - pe->pref_image_base);
            }
            if (!all_in_text)
            {
                continue;
            }

            /* Structural verification of VM_RedefineClasses vtable slots:
             *   vtable[3] type():                    B8 xx 00 00 00 C3  (mov eax, VMOp_RedefineClasses; ret)
             *   vtable[4] evaluate_at_safepoint():   B0 01 C3           (return true)
             *   vtable[5] allow_nested_vm_ops():     32 C0 C3 / 33 C0 C3 (return false)
             *   vtable[6] skip_thread_oop_barriers(): B0 01 C3          (return true)
             */
            {
                const unsigned char *s3 = text + (slots[3] - pe->text_rva);
                const unsigned char *s4 = text + (slots[4] - pe->text_rva);
                const unsigned char *s5 = text + (slots[5] - pe->text_rva);
                const unsigned char *s6 = text + (slots[6] - pe->text_rva);

                if (slots[3] - pe->text_rva + 6u > pe->text_raw_sz
                    || slots[4] - pe->text_rva + 3u > pe->text_raw_sz
                    || slots[5] - pe->text_rva + 3u > pe->text_raw_sz
                    || slots[6] - pe->text_rva + 3u > pe->text_raw_sz)
                {
                    continue;
                }
                if (s3[0] != 0xB8u || s3[2] != 0x00u || s3[3] != 0x00u || s3[4] != 0x00u || s3[5] != 0xC3u)
                {
                    continue;
                }
                if (s4[0] != 0xB0u || s4[1] != 0x01u || s4[2] != 0xC3u)
                {
                    continue;
                }
                if (!((s5[0] == 0x32u || s5[0] == 0x33u) && s5[1] == 0xC0u && s5[2] == 0xC3u))
                {
                    continue;
                }
                if (s6[0] != 0xB0u || s6[1] != 0x01u || s6[2] != 0xC3u)
                {
                    continue;
                }
            }

            *out_vt_rva = pe->rdata_rva + (i - 7u * 8u);
            memcpy(out_slot_rvas, slots, sizeof(slots));
            return 1;
        }
    }
    return 0;
}

static int verify_vm_redefine_offsets(const SporeDiskPe *pe,
                                      DWORD ctor_rva,
                                      DWORD prologue_rva,
                                      size_t *out_off_count,
                                      size_t *out_off_defs,
                                      size_t *out_off_res)
{
    const unsigned char *ctor = disk_rva_ptr(pe, ctor_rva, 96u);
    const unsigned char *prol = disk_rva_ptr(pe, prologue_rva, 64u);
    size_t off_count = 0u, off_defs = 0u, off_res = 0u;
    size_t i;

    if (ctor == NULL || prol == NULL)
    {
        return 0;
    }

    /* Inspect VM_RedefineClasses::VM_RedefineClasses(this=rcx, count=edx, defs=r8, kind=r9d)
     * Typical MSVC x64 codegen:
     *   41 89 52 <off>  -> mov [r10+off], edx
     *   4D 89 42 <off>  -> mov [r10+off], r8
     *   41 89 4A <off>  -> mov [r10+off], ecx (where ecx == 0 -> _res = JVMTI_ERROR_NONE)
     */
    for (i = 0; i + 4u <= 96u; ++i)
    {
        if (off_count == 0u && ctor[i] == 0x41u && ctor[i + 1u] == 0x89u && ctor[i + 2u] == 0x52u)
        {
            off_count = ctor[i + 3u];
        }
        else if (off_count == 0u && ctor[i] == 0x89u && ctor[i + 1u] == 0x51u)
        {
            off_count = ctor[i + 2u];
        }
        if (off_defs == 0u && ctor[i] == 0x4Du && ctor[i + 1u] == 0x89u && ctor[i + 2u] == 0x42u)
        {
            off_defs = ctor[i + 3u];
        }
        else if (off_defs == 0u && ctor[i] == 0x4Cu && ctor[i + 1u] == 0x89u && ctor[i + 2u] == 0x41u)
        {
            off_defs = ctor[i + 3u];
        }
    }

    /* Inspect VM_RedefineClasses::doit_prologue() early checks:
     *   8B 41 <off_count>      -> mov eax, [rcx+off_count]
     *   44 89 61 <off_res>     -> mov [rcx+off_res], r12d  (when count == 0)
     *   48 83 79 <off_defs> 00 -> cmp qword ptr [rcx+off_defs], 0
     */
    for (i = 0; i + 5u <= 64u; ++i)
    {
        if (off_count == 0u && prol[i] == 0x8Bu && prol[i + 1u] == 0x41u)
        {
            off_count = prol[i + 2u];
        }
        if (off_res == 0u && prol[i] == 0x44u && prol[i + 1u] == 0x89u && prol[i + 2u] == 0x61u)
        {
            off_res = prol[i + 3u];
        }
        else if (off_res == 0u && prol[i] == 0x89u && (prol[i + 1u] & 0xC7u) == 0x41u && i >= 14u && i <= 32u)
        {
            off_res = prol[i + 2u];
        }
        if (off_defs == 0u && prol[i] == 0x48u && prol[i + 1u] == 0x83u && prol[i + 2u] == 0x79u && prol[i + 4u] == 0x00u)
        {
            off_defs = prol[i + 3u];
        }
    }

    if (off_count < 0x10u || off_count > 0x60u
        || off_defs < 0x10u || off_defs > 0x68u
        || off_res < 0x28u || off_res > 0x80u
        || off_count == off_defs || off_defs == off_res)
    {
        return 0;
    }
    *out_off_count = off_count;
    *out_off_defs = off_defs;
    *out_off_res = off_res;
    return 1;
}

static int find_next_e8_target(const SporeDiskPe *pe, DWORD start_rva, DWORD max_scan, DWORD *out_target_rva)
{
    const unsigned char *p = disk_rva_ptr(pe, start_rva, max_scan);
    DWORD i;
    if (p == NULL)
    {
        return 0;
    }
    for (i = 0; i + 5u <= max_scan; ++i)
    {
        if (p[i] == 0xE8u)
        {
            int32_t disp = 0;
            DWORD target;
            memcpy(&disp, p + i + 1u, sizeof(disp));
            target = (DWORD)((int64_t)start_rva + (int64_t)i + 5 + (int64_t)disp);
            if (target >= pe->text_rva && target < pe->text_rva + pe->text_raw_sz)
            {
                *out_target_rva = target;
                return 1;
            }
        }
    }
    return 0;
}

static int discover_thread_transition_helpers(const SporeDiskPe *pe,
                                              DWORD redefine_member_rva,
                                              uint32_t off_thread_state,
                                              uint32_t *out_off_poll_word,
                                              DWORD *out_safepoint_slow_rva,
                                              DWORD *out_check_special_rva)
{
    DWORD callers[8];
    int n_callers = find_text_call_refs(pe, redefine_member_rva, callers, 8);
    int c;

    for (c = 0; c < n_callers && c < 8; ++c)
    {
        DWORD call_rva = callers[c];
        DWORD scan_back = (call_rva > pe->text_rva + 0x260u) ? 0x260u : (call_rva - pe->text_rva);
        DWORD base_rva = call_rva - scan_back;
        const unsigned char *buf = disk_rva_ptr(pe, base_rva, scan_back);
        DWORD i;

        if (buf == NULL || scan_back < 64u)
        {
            continue;
        }

        /* Find: <off_thread_state:u32> 05 00 00 00 (_thread_in_native_trans = 5) */
        for (i = 0; i + 8u <= scan_back; ++i)
        {
            uint32_t d1 = 0, d2 = 0;
            DWORD poll_test_pos = 0;
            DWORD susp_test_pos = 0;
            DWORD j;
            uint32_t poll_off = 0;
            DWORD sp_rva = 0, sc_rva = 0;

            memcpy(&d1, buf + i, 4u);
            memcpy(&d2, buf + i + 4u, 4u);
            if (d1 != off_thread_state || d2 != 5u)
            {
                continue;
            }

            /* Scan forward for A8 01 (test al, 1 -> local poll bit) */
            for (j = i + 8u; j + 16u <= scan_back && j <= i + 48u; ++j)
            {
                if (buf[j] == 0xA8u && buf[j + 1u] == 0x01u)
                {
                    poll_test_pos = j;
                    break;
                }
            }
            if (poll_test_pos == 0 || poll_test_pos < 7u)
            {
                continue;
            }

            /* Preceding instruction loads poll word: 48/49 8B 8x <disp32> */
            if ((buf[poll_test_pos - 7u] == 0x48u || buf[poll_test_pos - 7u] == 0x49u)
                && buf[poll_test_pos - 6u] == 0x8Bu
                && (buf[poll_test_pos - 5u] & 0xF8u) == 0x80u)
            {
                memcpy(&poll_off, buf + poll_test_pos - 4u, 4u);
            }
            if (poll_off <= off_thread_state || poll_off > off_thread_state + 0x40u || (poll_off & 7u) != 0u)
            {
                continue;
            }

            if (!find_next_e8_target(pe, base_rva + poll_test_pos + 2u, 16u, &sp_rva))
            {
                continue;
            }

            /* Scan forward for A8 0C (test al, 0x0C -> suspend flags) */
            for (j = poll_test_pos + 7u; j + 16u <= scan_back && j <= poll_test_pos + 64u; ++j)
            {
                if (buf[j] == 0xA8u && buf[j + 1u] == 0x0Cu)
                {
                    susp_test_pos = j;
                    break;
                }
            }
            if (susp_test_pos == 0)
            {
                continue;
            }
            if (!find_next_e8_target(pe, base_rva + susp_test_pos + 2u, 16u, &sc_rva))
            {
                continue;
            }

            *out_off_poll_word = poll_off;
            *out_safepoint_slow_rva = sp_rva;
            *out_check_special_rva = sc_rva;
            return 1;
        }
    }
    return 0;
}

/* ------------------------------------------------------------------------- */
/* VM_RedefineClasses::vtable[1] (doit_prologue) Capture Hook                */
/* ------------------------------------------------------------------------- */

static void free_capture_ctx(SporeCaptureCtx *ctx)
{
    jint i;
    if (ctx == NULL || ctx->items == NULL)
    {
        return;
    }
    for (i = 0; i < ctx->count; ++i)
    {
        if (ctx->items[i].bytes != NULL)
        {
            free(ctx->items[i].bytes);
            ctx->items[i].bytes = NULL;
        }
    }
    free(ctx->items);
    ctx->items = NULL;
    ctx->count = 0;
}

static unsigned char spore_vm_redefine_doit_prologue(void *self)
{
    SporeCaptureCtx *ctx = g_tls_capture_ctx;
    if (ctx != NULL && self != NULL)
    {
        jint count = *(const jint *)((const unsigned char *)self + g_off_class_count);
        const jvmtiClassDefinition *defs =
            *(const jvmtiClassDefinition *const *)((const unsigned char *)self + g_off_class_defs);
        ctx->hook_invoked = 1;
        if (count > 0 && defs != NULL)
        {
            SporeCapturedClass *arr = (SporeCapturedClass *)calloc((size_t)count, sizeof(SporeCapturedClass));
            if (arr == NULL)
            {
                ctx->oom = 1;
            }
            else
            {
                jint i;
                for (i = 0; i < count; ++i)
                {
                    arr[i].klass = defs[i].klass;
                    arr[i].length = defs[i].class_byte_count;
                    if (defs[i].class_byte_count > 0 && defs[i].class_bytes != NULL)
                    {
                        arr[i].bytes = (unsigned char *)malloc((size_t)defs[i].class_byte_count);
                        if (arr[i].bytes == NULL)
                        {
                            ctx->oom = 1;
                            break;
                        }
                        memcpy(arr[i].bytes, defs[i].class_bytes, (size_t)defs[i].class_byte_count);
                    }
                }
                ctx->items = arr;
                ctx->count = count;
                if (ctx->oom)
                {
                    free_capture_ctx(ctx);
                }
            }
        }
        /* Abort before Safepoint: VMThread::execute sees false and returns immediately! */
        *(jint *)((unsigned char *)self + g_off_res) = ctx->oom ? JVMTI_ERROR_OUT_OF_MEMORY : JVMTI_ERROR_NONE;
        return 0;
    }

    if (g_orig_doit_prologue != NULL)
    {
        return g_orig_doit_prologue(self);
    }
    return 0;
}

static int install_vtable1_hook(void)
{
    DWORD old_prot = 0;
    uintptr_t current_slot;

    if (g_vtable1_hooked)
    {
        return 1;
    }
    if (g_live_vtable == NULL)
    {
        return 0;
    }
    current_slot = __atomic_load_n(&g_live_vtable[1], __ATOMIC_ACQUIRE);
    if (current_slot == (uintptr_t)&spore_vm_redefine_doit_prologue)
    {
        g_vtable1_hooked = 1;
        return 1;
    }
    /* Chain to whatever is currently in vtable[1] (handles multi-ClassLoader DLL copies cleanly). */
    g_orig_doit_prologue = (vm_doit_prologue_fn)current_slot;

    if (!VirtualProtect((LPVOID)&g_live_vtable[1], sizeof(uintptr_t), PAGE_READWRITE, &old_prot))
    {
        return 0;
    }
    __atomic_store_n(&g_live_vtable[1], (uintptr_t)&spore_vm_redefine_doit_prologue, __ATOMIC_RELEASE);
    VirtualProtect((LPVOID)&g_live_vtable[1], sizeof(uintptr_t), old_prot, &old_prot);
    g_vtable1_hooked = 1;
    return 1;
}

/* ------------------------------------------------------------------------- */
/* HotSpot ThreadInVMfromNative Guard (Works on eetop==0 Worker Threads!)    */
/* ------------------------------------------------------------------------- */

static void *resolve_java_thread(JNIEnv *env)
{
    unsigned char *jt;
    int32_t state;
    if (!g_thread_trans_ready || env == NULL || g_jni_env_offset == 0u)
    {
        return NULL;
    }
    jt = (unsigned char *)env - g_jni_env_offset;
    state = __atomic_load_n((volatile int32_t *)(jt + g_off_thread_state), __ATOMIC_ACQUIRE);
    if (state != 4) /* _thread_in_native */
    {
        return NULL;
    }
    return (void *)jt;
}

static void enter_vm_from_native(void *jt)
{
    unsigned char *t = (unsigned char *)jt;
    uintptr_t poll;
    int32_t async_exc;
    int32_t susp;

    /* 1. _thread_in_native (4) -> _thread_in_native_trans (5) with full fence */
    __atomic_store_n((volatile int32_t *)(t + g_off_thread_state), 5, __ATOMIC_SEQ_CST);

    /* 2. Safepoint local poll check */
    poll = __atomic_load_n((volatile uintptr_t *)(t + g_off_poll_word), __ATOMIC_ACQUIRE);
    if ((poll & 1u) != 0u && g_safepoint_process_slow != NULL)
    {
        g_safepoint_process_slow(jt, 1u);
    }

    /* 3. Suspend / async exception check */
    async_exc = *(volatile int32_t *)(t + g_off_async_exc);
    susp = *(volatile int32_t *)(t + g_off_suspend_flags);
    if ((async_exc != 0 || (susp & 0x0C) != 0) && g_check_special_cond != NULL)
    {
        g_check_special_cond(jt, 0u);
    }

    /* 4. -> _thread_in_vm (6) */
    __atomic_store_n((volatile int32_t *)(t + g_off_thread_state), 6, __ATOMIC_RELEASE);
}

static void exit_vm_to_native(void *jt)
{
    unsigned char *t = (unsigned char *)jt;
    __atomic_store_n((volatile int32_t *)(t + g_off_thread_state), 4, __ATOMIC_SEQ_CST);
}

/* ------------------------------------------------------------------------- */
/* Initialization                                                            */
/* ------------------------------------------------------------------------- */

int spore_vm_redefine_init(JNIEnv *env, jlong current_thread_eetop)
{
    HMODULE h_jvm;
    uintptr_t live_base;
    SporeDiskPe pe;
    DWORD vt_rva = 0;
    DWORD slot_rvas[SPORE_VM_REDEF_VTABLE_SLOTS];
    DWORD ctor_lea_rvas[4];
    DWORD ctor_rva = 0;
    DWORD ctor_callers[8];
    int n_ctor_callers;
    DWORD redef_member_rva = 0, retr_member_rva = 0;
    DWORD vm_exec_rva_1 = 0, vm_exec_rva_2 = 0;
    int i;
    int tier = SPORE_VM_REDEF_TIER_NONE;

    if (__atomic_load_n(&g_ready_tier, __ATOMIC_ACQUIRE) >= SPORE_VM_REDEF_TIER_B)
    {
        return SPORE_VM_REDEF_TIER_B;
    }

    AcquireSRWLockExclusive(&g_init_lock);
    if (g_ready_tier >= SPORE_VM_REDEF_TIER_B)
    {
        tier = g_ready_tier;
        ReleaseSRWLockExclusive(&g_init_lock);
        return tier;
    }
    if (g_init_attempted && g_ready_tier >= SPORE_VM_REDEF_TIER_POINT1 && current_thread_eetop == 0)
    {
        tier = g_ready_tier;
        ReleaseSRWLockExclusive(&g_init_lock);
        return tier;
    }

    h_jvm = GetModuleHandleA("jvm.dll");
    if (h_jvm == NULL)
    {
        g_init_attempted = 1;
        ReleaseSRWLockExclusive(&g_init_lock);
        return SPORE_VM_REDEF_TIER_NONE;
    }
    live_base = (uintptr_t)h_jvm;

    if (!load_module_disk_pe(h_jvm, &pe))
    {
        g_init_attempted = 1;
        ReleaseSRWLockExclusive(&g_init_lock);
        return SPORE_VM_REDEF_TIER_NONE;
    }

    if (!discover_vm_redefine_vtable(&pe, &vt_rva, slot_rvas))
    {
        free_disk_pe(&pe);
        g_init_attempted = 1;
        ReleaseSRWLockExclusive(&g_init_lock);
        return SPORE_VM_REDEF_TIER_NONE;
    }

    g_live_vtable = (uintptr_t *)(live_base + vt_rva);
    for (i = 0; i < SPORE_VM_REDEF_VTABLE_SLOTS; ++i)
    {
        g_disk_vtable_live[i] = live_base + slot_rvas[i];
        g_shadow_vtable[i] = g_disk_vtable_live[i];
    }
    {
        const unsigned char *doit_disk = disk_rva_ptr(&pe, slot_rvas[0], SPORE_VM_REDEF_PROLOGUE_LEN);
        if (doit_disk != NULL)
        {
            memcpy(g_disk_doit_bytes, doit_disk, SPORE_VM_REDEF_PROLOGUE_LEN);
            g_disk_doit_captured = 1;
        }
    }

    /* Locate VM_RedefineClasses::VM_RedefineClasses constructor from unique vtable LEA ref. */
    if (find_text_lea_refs(&pe, vt_rva, ctor_lea_rvas, 4) >= 1)
    {
        ctor_rva = find_leaf_or_pdata_func_start(&pe, ctor_lea_rvas[0]);
    }
    if (ctor_rva != 0)
    {
        size_t oc = 0, od = 0, or_ = 0;
        if (!verify_vm_redefine_offsets(&pe, ctor_rva, slot_rvas[1], &oc, &od, &or_))
        {
            free_disk_pe(&pe);
            g_init_attempted = 1;
            ReleaseSRWLockExclusive(&g_init_lock);
            return SPORE_VM_REDEF_TIER_NONE;
        }
        g_off_class_count = oc;
        g_off_class_defs = od;
        g_off_res = or_;
        g_vm_redefine_ctor = (vm_redefine_ctor_fn)(live_base + ctor_rva);
    }

    /* Point 1: Hook VM_RedefineClasses::vtable[1] (doit_prologue). */
    if (!install_vtable1_hook())
    {
        free_disk_pe(&pe);
        g_init_attempted = 1;
        ReleaseSRWLockExclusive(&g_init_lock);
        return SPORE_VM_REDEF_TIER_NONE;
    }
    tier = SPORE_VM_REDEF_TIER_POINT1;

    /* Locate JvmtiEnv::RedefineClasses (0x66), JvmtiEnv::RetransformClasses (0x65), and VMThread::execute. */
    if (ctor_rva != 0)
    {
        n_ctor_callers = find_text_call_refs(&pe, ctor_rva, ctor_callers, 8);
        for (i = 0; i < n_ctor_callers && i < 8; ++i)
        {
            DWORD cr = ctor_callers[i];
            const unsigned char *before = (cr >= pe.text_rva + 32u) ? disk_rva_ptr(&pe, cr - 32u, 32u) : NULL;
            DWORD j;
            int is_redef = 0, is_retr = 0;
            if (before == NULL)
            {
                continue;
            }
            for (j = 0; j + 6u <= 32u; ++j)
            {
                if (before[j] == 0x41u && before[j + 1u] == 0xB9u
                    && before[j + 3u] == 0x00u && before[j + 4u] == 0x00u && before[j + 5u] == 0x00u)
                {
                    if (before[j + 2u] == 0x66u) is_redef = 1;
                    else if (before[j + 2u] == 0x65u) is_retr = 1;
                }
            }
            if (is_redef && redef_member_rva == 0)
            {
                redef_member_rva = find_func_start_pdata(&pe, cr);
                find_next_e8_target(&pe, cr + 5u, 24u, &vm_exec_rva_1);
            }
            else if (is_retr && retr_member_rva == 0)
            {
                retr_member_rva = find_func_start_pdata(&pe, cr);
                find_next_e8_target(&pe, cr + 5u, 24u, &vm_exec_rva_2);
            }
        }
    }

    if (redef_member_rva != 0 && retr_member_rva != 0
        && vm_exec_rva_1 != 0 && vm_exec_rva_1 == vm_exec_rva_2)
    {
        g_jvmti_retransform_member = (jvmti_retransform_member_fn)(live_base + retr_member_rva);
        g_vm_thread_execute = (vm_thread_execute_fn)(live_base + vm_exec_rva_1);

        /* Discover ThreadInVMfromNative offsets and helpers for safe zero-JVMTI execution. */
        if (env != NULL && current_thread_eetop != 0)
        {
            uint32_t off_state = 0, off_susp = 0, off_async = 0, off_poll = 0;
            DWORD sp_rva = 0, sc_rva = 0;
            if (lookup_vmstruct_offset(h_jvm, "JavaThread", "_thread_state", &off_state)
                && lookup_vmstruct_offset(h_jvm, "JavaThread", "_suspend_flags", &off_susp)
                && lookup_vmstruct_offset(h_jvm, "JavaThread", "_async_exception_condition", &off_async)
                && discover_thread_transition_helpers(&pe, redef_member_rva, off_state, &off_poll, &sp_rva, &sc_rva))
            {
                uintptr_t jt_va = (uintptr_t)current_thread_eetop;
                uintptr_t env_va = (uintptr_t)env;
                if (env_va > jt_va && (env_va - jt_va) >= 0x100u && (env_va - jt_va) <= 0x1000u
                    && ((env_va - jt_va) & 7u) == 0u)
                {
                    int32_t cur_state = *(volatile int32_t *)(jt_va + off_state);
                    if (cur_state == 4) /* _thread_in_native */
                    {
                        g_jni_env_offset = env_va - jt_va;
                        g_off_thread_state = off_state;
                        g_off_suspend_flags = off_susp;
                        g_off_async_exc = off_async;
                        g_off_poll_word = off_poll;
                        g_safepoint_process_slow = (safepoint_slow_fn)(live_base + sp_rva);
                        g_check_special_cond = (check_special_cond_fn)(live_base + sc_rva);
                        g_thread_trans_ready = 1;
                        tier = SPORE_VM_REDEF_TIER_A;
                    }
                }
            }
        }

        /* Tier B: Build disk-backed Clean Bypass Trampolines (bypass inline hooks on
         * JvmtiEnv::RetransformClasses, VM_RedefineClasses ctor, VMThread::execute, and doit). */
        if (tier >= SPORE_VM_REDEF_TIER_A)
        {
            const unsigned char *d_retr = disk_rva_ptr(&pe, retr_member_rva, SPORE_VM_REDEF_PROLOGUE_LEN);
            const unsigned char *d_ctor = disk_rva_ptr(&pe, ctor_rva, SPORE_VM_REDEF_PROLOGUE_LEN);
            const unsigned char *d_exec = disk_rva_ptr(&pe, vm_exec_rva_1, SPORE_VM_REDEF_PROLOGUE_LEN);
            const unsigned char *d_doit = disk_rva_ptr(&pe, slot_rvas[0], SPORE_VM_REDEF_PROLOGUE_LEN);
            if (d_retr != NULL && d_ctor != NULL && d_exec != NULL && d_doit != NULL)
            {
                void *page = spore_alloc_trampoline_page_near(live_base + pe.text_rva);
                if (page != NULL)
                {
                    unsigned char *s0 = (unsigned char *)page + 0u * SPORE_VM_REDEF_TRAMP_STRIDE;
                    unsigned char *s1 = (unsigned char *)page + 1u * SPORE_VM_REDEF_TRAMP_STRIDE;
                    unsigned char *s2 = (unsigned char *)page + 2u * SPORE_VM_REDEF_TRAMP_STRIDE;
                    unsigned char *s3 = (unsigned char *)page + 3u * SPORE_VM_REDEF_TRAMP_STRIDE;
                    int ok0 = spore_build_clean_bypass_trampoline(live_base + retr_member_rva, d_retr, s0, SPORE_VM_REDEF_TRAMP_STRIDE);
                    int ok1 = spore_build_clean_bypass_trampoline(live_base + ctor_rva, d_ctor, s1, SPORE_VM_REDEF_TRAMP_STRIDE);
                    int ok2 = spore_build_clean_bypass_trampoline(live_base + vm_exec_rva_1, d_exec, s2, SPORE_VM_REDEF_TRAMP_STRIDE);
                    int ok3 = spore_build_clean_bypass_trampoline(live_base + slot_rvas[0], d_doit, s3, SPORE_VM_REDEF_TRAMP_STRIDE);
                    DWORD old_p = 0;
                    if (ok0 && ok1 && ok2
                        && VirtualProtect(page, 4096u, PAGE_EXECUTE_READ, &old_p))
                    {
                        FlushInstructionCache(GetCurrentProcess(), page, 4096u);
                        g_clean_retransform_member = (jvmti_retransform_member_fn)(uintptr_t)s0;
                        g_clean_vm_redefine_ctor = (vm_redefine_ctor_fn)(uintptr_t)s1;
                        g_clean_vm_thread_execute = (vm_thread_execute_fn)(uintptr_t)s2;
                        if (ok3)
                        {
                            g_clean_doit_va = (uintptr_t)s3;
                            g_shadow_vtable[0] = g_clean_doit_va;
                        }
                        tier = SPORE_VM_REDEF_TIER_B;
                    }
                    else
                    {
                        VirtualFree(page, 0, MEM_RELEASE);
                    }
                }
            }
        }
    }

    free_disk_pe(&pe);
    if (tier >= SPORE_VM_REDEF_TIER_A)
    {
        /* Ensure DR0+VEH ClassFileParser bypass is also armed for Phase 3 doit_prologue. */
        spore_cfp_bypass_init();
    }
    g_init_attempted = 1;
    __atomic_store_n(&g_ready_tier, tier, __ATOMIC_RELEASE);
    ReleaseSRWLockExclusive(&g_init_lock);
    return tier;
}

int spore_vm_redefine_tier(void)
{
    return __atomic_load_n(&g_ready_tier, __ATOMIC_ACQUIRE);
}

int spore_vm_redefine_last_used_tier(void)
{
    return g_tls_last_used_tier;
}

int spore_vm_redefine_is_doit_hooked(void)
{
    const unsigned char *live_doit;
    if (!g_disk_doit_captured || g_disk_vtable_live[0] == 0u)
    {
        return 0;
    }
    if (g_live_vtable != NULL && g_live_vtable[0] != g_disk_vtable_live[0])
    {
        return 1;
    }
    live_doit = (const unsigned char *)g_disk_vtable_live[0];
    return memcmp(live_doit, g_disk_doit_bytes, 16u) != 0 ? 1 : 0;
}

/* ------------------------------------------------------------------------- */
/* Phase 1 (Capture) & Phase 3 (Apply) with Tier B -> Tier A -> Point 1      */
/* ------------------------------------------------------------------------- */

static int normalize_max_tier(jint requested_max_tier)
{
    int ready = spore_vm_redefine_tier();
    int cap = (requested_max_tier <= 0 || requested_max_tier >= SPORE_VM_REDEF_TIER_B)
                  ? SPORE_VM_REDEF_TIER_B
                  : (int)requested_max_tier;
    return ready < cap ? ready : cap;
}

static jvmtiError run_phase1_capture(JNIEnv *env,
                                     jvmtiEnv *fallback_jvmti,
                                     jint count,
                                     const jclass *targets,
                                     int max_tier,
                                     SporeCaptureCtx *ctx,
                                     int *out_tier_used)
{
    void *jt = resolve_java_thread(env);
    jvmtiError err = JVMTI_ERROR_INTERNAL;
    int t;

    for (t = max_tier; t >= SPORE_VM_REDEF_TIER_POINT1; --t)
    {
        free_capture_ctx(ctx);
        memset(ctx, 0, sizeof(*ctx));

        if (t == SPORE_VM_REDEF_TIER_B)
        {
            int cfp_tok;
            if (jt == NULL || g_clean_retransform_member == NULL)
            {
                continue;
            }
            cfp_tok = spore_cfp_bypass_enter_all();
            g_tls_capture_ctx = ctx;
            enter_vm_from_native(jt);
            err = g_clean_retransform_member(NULL, count, targets);
            exit_vm_to_native(jt);
            g_tls_capture_ctx = NULL;
            spore_cfp_bypass_leave(cfp_tok);
            if (ctx->hook_invoked)
            {
                *out_tier_used = SPORE_VM_REDEF_TIER_B;
                return ctx->oom ? JVMTI_ERROR_OUT_OF_MEMORY : err;
            }
            /* Tier B bypassed inline hooks, so an unmodifiable-class error here is genuine. */
            if (err == JVMTI_ERROR_UNMODIFIABLE_CLASS || err == JVMTI_ERROR_INVALID_CLASS
                || err == JVMTI_ERROR_NULL_POINTER || err == JVMTI_ERROR_OUT_OF_MEMORY)
            {
                *out_tier_used = SPORE_VM_REDEF_TIER_B;
                return err;
            }
            continue;
        }
        if (t == SPORE_VM_REDEF_TIER_A)
        {
            int cfp_tok;
            if (jt == NULL || g_jvmti_retransform_member == NULL)
            {
                continue;
            }
            cfp_tok = spore_cfp_bypass_enter_all();
            g_tls_capture_ctx = ctx;
            enter_vm_from_native(jt);
            err = g_jvmti_retransform_member(NULL, count, targets);
            exit_vm_to_native(jt);
            g_tls_capture_ctx = NULL;
            spore_cfp_bypass_leave(cfp_tok);
            if (ctx->hook_invoked)
            {
                *out_tier_used = SPORE_VM_REDEF_TIER_A;
                return ctx->oom ? JVMTI_ERROR_OUT_OF_MEMORY : err;
            }
            /* If member function was Detoured by an external killer, try Point 1 only if JVMTI available;
             * otherwise return the error so bisection can isolate unmodifiable classes. */
            if (fallback_jvmti == NULL)
            {
                *out_tier_used = SPORE_VM_REDEF_TIER_A;
                return err;
            }
            continue;
        }
        if (t == SPORE_VM_REDEF_TIER_POINT1)
        {
            int cfp_tok;
            if (fallback_jvmti == NULL || (*fallback_jvmti)->RetransformClasses == NULL)
            {
                continue;
            }
            cfp_tok = spore_cfp_bypass_enter_all();
            g_tls_capture_ctx = ctx;
            err = (*fallback_jvmti)->RetransformClasses(fallback_jvmti, count, targets);
            g_tls_capture_ctx = NULL;
            spore_cfp_bypass_leave(cfp_tok);
            *out_tier_used = SPORE_VM_REDEF_TIER_POINT1;
            return ctx->oom ? JVMTI_ERROR_OUT_OF_MEMORY : err;
        }
    }
    return err;
}

static jvmtiError run_phase3_apply(JNIEnv *env,
                                   jvmtiEnv *fallback_jvmti,
                                   jint count,
                                   const jvmtiClassDefinition *defs,
                                   int max_tier,
                                   int *out_tier_used)
{
    void *jt = resolve_java_thread(env);
    int t;

    for (t = max_tier; t >= SPORE_VM_REDEF_TIER_POINT1; --t)
    {
        if (t == SPORE_VM_REDEF_TIER_B)
        {
            unsigned char op_buf[SPORE_VM_REDEF_OP_BUF_SIZE];
            jvmtiError err;
            if (jt == NULL || g_clean_vm_redefine_ctor == NULL || g_clean_vm_thread_execute == NULL)
            {
                continue;
            }
            memset(op_buf, 0, sizeof(op_buf));
            {
                int cfp_tok = spore_cfp_bypass_enter_all();
                enter_vm_from_native(jt);
                g_clean_vm_redefine_ctor(op_buf, count, defs, SPORE_VM_LOAD_KIND_REDEFINE);
                /* Always use g_shadow_vtable: slot 0 = clean_doit (if built), slot 1 = pristine doit_prologue. */
                *(void **)op_buf = (void *)g_shadow_vtable;
                g_clean_vm_thread_execute(op_buf);
                err = (jvmtiError)(*(const jint *)(op_buf + g_off_res));
                exit_vm_to_native(jt);
                spore_cfp_bypass_leave(cfp_tok);
            }
            *out_tier_used = SPORE_VM_REDEF_TIER_B;
            return err;
        }
        if (t == SPORE_VM_REDEF_TIER_A)
        {
            unsigned char op_buf[SPORE_VM_REDEF_OP_BUF_SIZE];
            jvmtiError err;
            if (jt == NULL || g_vm_redefine_ctor == NULL || g_vm_thread_execute == NULL)
            {
                continue;
            }
            memset(op_buf, 0, sizeof(op_buf));
            {
                int cfp_tok = spore_cfp_bypass_enter_all();
                enter_vm_from_native(jt);
                g_vm_redefine_ctor(op_buf, count, defs, SPORE_VM_LOAD_KIND_REDEFINE);
                g_vm_thread_execute(op_buf);
                err = (jvmtiError)(*(const jint *)(op_buf + g_off_res));
                exit_vm_to_native(jt);
                spore_cfp_bypass_leave(cfp_tok);
            }
            *out_tier_used = SPORE_VM_REDEF_TIER_A;
            return err;
        }
        if (t == SPORE_VM_REDEF_TIER_POINT1)
        {
            int cfp_tok;
            jvmtiError err;
            if (fallback_jvmti == NULL || (*fallback_jvmti)->RedefineClasses == NULL)
            {
                continue;
            }
            *out_tier_used = SPORE_VM_REDEF_TIER_POINT1;
            cfp_tok = spore_cfp_bypass_enter_all();
            err = (*fallback_jvmti)->RedefineClasses(fallback_jvmti, count, defs);
            spore_cfp_bypass_leave(cfp_tok);
            return err;
        }
    }
    return JVMTI_ERROR_NOT_AVAILABLE;
}

/* ------------------------------------------------------------------------- */
/* Public Entry Points                                                       */
/* ------------------------------------------------------------------------- */

jint spore_vm_redefine_batch(JNIEnv *env,
                             const struct JNINativeInterface_ *fn,
                             jvmtiEnv *fallback_jvmti,
                             jobjectArray class_array,
                             jobject callback_obj,
                             jmethodID callback_mid,
                             jint requested_max_tier)
{
    int max_tier = normalize_max_tier(requested_max_tier);
    jsize length;
    jclass *targets = NULL;
    jsize count = 0;
    jsize i;
    SporeCaptureCtx ctx;
    int tier_used = SPORE_VM_REDEF_TIER_NONE;
    jvmtiError err;
    jvmtiClassDefinition *mod_defs = NULL;
    unsigned char **mod_bufs = NULL;
    jint mod_count = 0;
    int transform_failed = 0;

    if (max_tier <= SPORE_VM_REDEF_TIER_NONE)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    if (env == NULL || fn == NULL || class_array == NULL || callback_obj == NULL || callback_mid == NULL)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    length = fn->GetArrayLength(env, class_array);
    if (length <= 0)
    {
        return JVMTI_ERROR_NONE;
    }

    targets = (jclass *)malloc(sizeof(jclass) * (size_t)length);
    if (targets == NULL)
    {
        return JVMTI_ERROR_OUT_OF_MEMORY;
    }
    for (i = 0; i < length; ++i)
    {
        jobject obj = fn->GetObjectArrayElement(env, class_array, i);
        if (obj != NULL)
        {
            targets[count++] = (jclass)obj;
        }
    }
    if (count <= 0)
    {
        free(targets);
        return JVMTI_ERROR_NONE;
    }

    memset(&ctx, 0, sizeof(ctx));
    err = run_phase1_capture(env, fallback_jvmti, count, targets, max_tier, &ctx, &tier_used);
    g_tls_last_used_tier = tier_used;
    if (err != JVMTI_ERROR_NONE || !ctx.hook_invoked || ctx.count != count)
    {
        jint rc = (err != JVMTI_ERROR_NONE) ? (jint)err : SPORE_VM_REDEF_ERR_CAPTURE_MISSED;
        free_capture_ctx(&ctx);
        for (i = 0; i < count; ++i) fn->DeleteLocalRef(env, targets[i]);
        free(targets);
        return rc;
    }

    /* Phase 2: Invoke Java transformer in clean _thread_in_native state. */
    mod_defs = (jvmtiClassDefinition *)calloc((size_t)count, sizeof(jvmtiClassDefinition));
    mod_bufs = (unsigned char **)calloc((size_t)count, sizeof(unsigned char *));
    if (mod_defs == NULL || mod_bufs == NULL)
    {
        free(mod_defs);
        free(mod_bufs);
        free_capture_ctx(&ctx);
        for (i = 0; i < count; ++i) fn->DeleteLocalRef(env, targets[i]);
        free(targets);
        return JVMTI_ERROR_OUT_OF_MEMORY;
    }

    for (i = 0; i < count; ++i)
    {
        jbyteArray input_arr;
        jbyteArray output_arr;
        if (ctx.items[i].bytes == NULL || ctx.items[i].length <= 0)
        {
            continue;
        }
        input_arr = fn->NewByteArray(env, ctx.items[i].length);
        if (input_arr == NULL)
        {
            if (fn->ExceptionCheck(env)) fn->ExceptionClear(env);
            transform_failed = 1;
            break;
        }
        fn->SetByteArrayRegion(env, input_arr, 0, ctx.items[i].length, (const jbyte *)ctx.items[i].bytes);
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
            fn->DeleteLocalRef(env, input_arr);
            transform_failed = 1;
            break;
        }

        output_arr = (jbyteArray)fn->CallObjectMethod(
            env, callback_obj, callback_mid, targets[i], input_arr);
        fn->DeleteLocalRef(env, input_arr);
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
            transform_failed = 1;
            break;
        }
        if (output_arr != NULL)
        {
            jsize out_len = fn->GetArrayLength(env, output_arr);
            if (out_len > 0)
            {
                unsigned char *copy = (unsigned char *)malloc((size_t)out_len);
                if (copy == NULL)
                {
                    fn->DeleteLocalRef(env, output_arr);
                    transform_failed = 1;
                    err = JVMTI_ERROR_OUT_OF_MEMORY;
                    break;
                }
                fn->GetByteArrayRegion(env, output_arr, 0, out_len, (jbyte *)copy);
                if (fn->ExceptionCheck(env))
                {
                    fn->ExceptionClear(env);
                    free(copy);
                    fn->DeleteLocalRef(env, output_arr);
                    transform_failed = 1;
                    break;
                }
                mod_bufs[mod_count] = copy;
                mod_defs[mod_count].klass = targets[i];
                mod_defs[mod_count].class_byte_count = (jint)out_len;
                mod_defs[mod_count].class_bytes = copy;
                mod_count++;
            }
            fn->DeleteLocalRef(env, output_arr);
        }
    }

    free_capture_ctx(&ctx);

    if (transform_failed)
    {
        jint rc = (err == JVMTI_ERROR_OUT_OF_MEMORY) ? (jint)err : SPORE_VM_REDEF_ERR_TRANSFORM_EX;
        for (i = 0; i < mod_count; ++i) free(mod_bufs[i]);
        free(mod_bufs);
        free(mod_defs);
        for (i = 0; i < count; ++i) fn->DeleteLocalRef(env, targets[i]);
        free(targets);
        return rc;
    }

    /* Phase 3: Apply only modified classes directly via VM_RedefineClasses! */
    if (mod_count > 0)
    {
        int apply_tier = SPORE_VM_REDEF_TIER_NONE;
        err = run_phase3_apply(env, fallback_jvmti, mod_count, mod_defs, max_tier, &apply_tier);
        if (apply_tier > 0)
        {
            g_tls_last_used_tier = apply_tier;
        }
    }
    else
    {
        err = JVMTI_ERROR_NONE;
    }

    for (i = 0; i < mod_count; ++i) free(mod_bufs[i]);
    free(mod_bufs);
    free(mod_defs);
    for (i = 0; i < count; ++i) fn->DeleteLocalRef(env, targets[i]);
    free(targets);
    return (jint)err;
}

jint spore_vm_redefine_capture_and_transform_single(JNIEnv *env,
                                                    const struct JNINativeInterface_ *fn,
                                                    jvmtiEnv *fallback_jvmti,
                                                    jclass target,
                                                    jobject callback_obj,
                                                    jmethodID callback_mid,
                                                    jint requested_max_tier,
                                                    unsigned char **out_bytes,
                                                    jint *out_len,
                                                    int *out_changed,
                                                    int *out_tier_used)
{
    int max_tier = normalize_max_tier(requested_max_tier);
    SporeCaptureCtx ctx;
    jvmtiError err;
    int tier_used = SPORE_VM_REDEF_TIER_NONE;
    jbyteArray input_arr;
    jbyteArray output_arr;

    *out_bytes = NULL;
    *out_len = 0;
    *out_changed = 0;
    if (out_tier_used != NULL) *out_tier_used = SPORE_VM_REDEF_TIER_NONE;

    if (max_tier <= SPORE_VM_REDEF_TIER_NONE)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    if (env == NULL || fn == NULL || target == NULL || callback_obj == NULL || callback_mid == NULL)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }

    memset(&ctx, 0, sizeof(ctx));
    err = run_phase1_capture(env, fallback_jvmti, 1, &target, max_tier, &ctx, &tier_used);
    g_tls_last_used_tier = tier_used;
    if (out_tier_used != NULL) *out_tier_used = tier_used;
    if (err != JVMTI_ERROR_NONE || !ctx.hook_invoked || ctx.count != 1
        || ctx.items[0].bytes == NULL || ctx.items[0].length <= 0)
    {
        jint rc = (err != JVMTI_ERROR_NONE) ? (jint)err : SPORE_VM_REDEF_ERR_CAPTURE_MISSED;
        free_capture_ctx(&ctx);
        return rc;
    }

    input_arr = fn->NewByteArray(env, ctx.items[0].length);
    if (input_arr == NULL)
    {
        if (fn->ExceptionCheck(env)) fn->ExceptionClear(env);
        free_capture_ctx(&ctx);
        return JVMTI_ERROR_OUT_OF_MEMORY;
    }
    fn->SetByteArrayRegion(env, input_arr, 0, ctx.items[0].length, (const jbyte *)ctx.items[0].bytes);
    free_capture_ctx(&ctx);
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        fn->DeleteLocalRef(env, input_arr);
        return SPORE_VM_REDEF_ERR_TRANSFORM_EX;
    }

    output_arr = (jbyteArray)fn->CallObjectMethod(env, callback_obj, callback_mid, target, input_arr);
    fn->DeleteLocalRef(env, input_arr);
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        return SPORE_VM_REDEF_ERR_TRANSFORM_EX;
    }
    if (output_arr != NULL)
    {
        jsize len = fn->GetArrayLength(env, output_arr);
        if (len > 0)
        {
            unsigned char *copy = (unsigned char *)malloc((size_t)len);
            if (copy == NULL)
            {
                fn->DeleteLocalRef(env, output_arr);
                return JVMTI_ERROR_OUT_OF_MEMORY;
            }
            fn->GetByteArrayRegion(env, output_arr, 0, len, (jbyte *)copy);
            if (fn->ExceptionCheck(env))
            {
                fn->ExceptionClear(env);
                free(copy);
                fn->DeleteLocalRef(env, output_arr);
                return SPORE_VM_REDEF_ERR_TRANSFORM_EX;
            }
            *out_bytes = copy;
            *out_len = (jint)len;
            *out_changed = 1;
        }
        fn->DeleteLocalRef(env, output_arr);
    }
    return JVMTI_ERROR_NONE;
}

jint spore_vm_redefine_apply_single(JNIEnv *env,
                                    jvmtiEnv *fallback_jvmti,
                                    jclass target,
                                    const unsigned char *bytes,
                                    jint byte_len,
                                    jint requested_max_tier)
{
    int max_tier = normalize_max_tier(requested_max_tier);
    jvmtiClassDefinition def;
    int apply_tier = SPORE_VM_REDEF_TIER_NONE;
    jvmtiError err;

    if (max_tier <= SPORE_VM_REDEF_TIER_NONE)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    def.klass = target;
    def.class_byte_count = byte_len;
    def.class_bytes = bytes;
    err = run_phase3_apply(env, fallback_jvmti, 1, &def, max_tier, &apply_tier);
    if (apply_tier > 0)
    {
        g_tls_last_used_tier = apply_tier;
    }
    return (jint)err;
}

#else

/* Non-Win64 stub: cleanly reports unavailable so Java falls back to standard JVMTI CFLH. */
int spore_vm_redefine_init(JNIEnv *env, jlong current_thread_eetop)
{
    (void)env; (void)current_thread_eetop;
    return SPORE_VM_REDEF_TIER_NONE;
}

int spore_vm_redefine_tier(void)
{
    return SPORE_VM_REDEF_TIER_NONE;
}

int spore_vm_redefine_last_used_tier(void)
{
    return SPORE_VM_REDEF_TIER_NONE;
}

int spore_vm_redefine_is_doit_hooked(void)
{
    return 0;
}

jint spore_vm_redefine_batch(JNIEnv *env,
                             const struct JNINativeInterface_ *fn,
                             jvmtiEnv *fallback_jvmti,
                             jobjectArray class_array,
                             jobject callback_obj,
                             jmethodID callback_mid,
                             jint requested_max_tier)
{
    (void)env; (void)fn; (void)fallback_jvmti; (void)class_array;
    (void)callback_obj; (void)callback_mid; (void)requested_max_tier;
    return SPORE_VM_REDEF_ERR_UNAVAILABLE;
}

jint spore_vm_redefine_capture_and_transform_single(JNIEnv *env,
                                                    const struct JNINativeInterface_ *fn,
                                                    jvmtiEnv *fallback_jvmti,
                                                    jclass target,
                                                    jobject callback_obj,
                                                    jmethodID callback_mid,
                                                    jint requested_max_tier,
                                                    unsigned char **out_bytes,
                                                    jint *out_len,
                                                    int *out_changed,
                                                    int *out_tier_used)
{
    (void)env; (void)fn; (void)fallback_jvmti; (void)target;
    (void)callback_obj; (void)callback_mid; (void)requested_max_tier;
    if (out_bytes) *out_bytes = NULL;
    if (out_len) *out_len = 0;
    if (out_changed) *out_changed = 0;
    if (out_tier_used) *out_tier_used = SPORE_VM_REDEF_TIER_NONE;
    return SPORE_VM_REDEF_ERR_UNAVAILABLE;
}

jint spore_vm_redefine_apply_single(JNIEnv *env,
                                    jvmtiEnv *fallback_jvmti,
                                    jclass target,
                                    const unsigned char *bytes,
                                    jint byte_len,
                                    jint requested_max_tier)
{
    (void)env; (void)fallback_jvmti; (void)target; (void)bytes; (void)byte_len; (void)requested_max_tier;
    return SPORE_VM_REDEF_ERR_UNAVAILABLE;
}

#endif
