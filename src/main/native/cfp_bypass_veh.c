#include "spore_cfp_bypass.h"
#include "spore_jvmti_filter.h"

#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#if defined(_WIN32) && (defined(_M_X64) || defined(__x86_64__))

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#if defined(_MSC_VER)
#define SPORE_CFP_NOINLINE __declspec(noinline)
#define SPORE_CFP_ALIGN16  __declspec(align(16))
#else
#define SPORE_CFP_NOINLINE __attribute__((noinline))
#define SPORE_CFP_ALIGN16  __attribute__((aligned(16)))
#endif

#define SPORE_CFP_SHM_MAGIC        0x53504F5245434650ULL /* "SPORECFP" */
#define SPORE_CFP_SHM_VERSION      1u
#define SPORE_CFP_PROLOGUE_LEN     64u
#define SPORE_CFP_TRAMP_CAPACITY   128u
#define SPORE_CFP_MAX_DEPTH        16
#define SPORE_CFP_MODE_HASH        1
#define SPORE_CFP_MODE_ALL         2
#define SPORE_CFP_EFLAGS_RF        0x00010000u

typedef struct SporeCfpSharedState {
    uint64_t magic;
    uint32_t version;
    uint32_t ready;
    uint64_t live_cfp_entry;
    uint64_t clean_cfp_ctor;
    uint32_t tls_slot;
    uint32_t reserved0;
    uint64_t probe_entry;
    uint64_t probe_redirect;
    volatile LONG64 bypass_hits;
    volatile LONG64 passthrough_hits;
    unsigned char disk_cfp_bytes[SPORE_CFP_PROLOGUE_LEN];
} SporeCfpSharedState;

typedef struct SporeCfpFrame {
    int mode;
    uint32_t expected_len;
    uint64_t expected_hash;
} SporeCfpFrame;

typedef struct SporeCfpTlsState {
    int depth;
    int overflow_depth;
    int dr_slot;
    int dr_armed;
    uint64_t prev_dr_val;
    uint64_t prev_dr7;
    uint32_t transformed_len;
    uint64_t transformed_hash;
    SporeCfpFrame stack[SPORE_CFP_MAX_DEPTH];
} SporeCfpTlsState;

static SporeCfpSharedState *g_shared = NULL;
static int g_is_veh_owner = 0;

/* ------------------------------------------------------------------------- */
/* FNV-1a 64-bit hash (must stay identical to Java helper)                   */
/* ------------------------------------------------------------------------- */

uint64_t spore_cfp_fnv1a64(const unsigned char *data, size_t len)
{
    uint64_t h = 0xcbf29ce484222325ULL;
    size_t i;
    if (data == NULL)
    {
        return 0ULL;
    }
    for (i = 0u; i < len; ++i)
    {
        h ^= (uint64_t)data[i];
        h *= 0x100000001b3ULL;
    }
    return h;
}

/* ------------------------------------------------------------------------- */
/* Win32 process-wide synchronization & shared memory helpers                */
/* ------------------------------------------------------------------------- */

static int format_pid_name(char *buf, size_t cap, const char *prefix, DWORD pid)
{
    size_t plen = strlen(prefix);
    char digits[16];
    size_t dlen = 0u;
    DWORD v = pid;
    size_t i;

    if (buf == NULL || cap < plen + 12u)
    {
        return 0;
    }
    memcpy(buf, prefix, plen);
    if (v == 0u)
    {
        digits[dlen++] = '0';
    }
    else
    {
        while (v > 0u && dlen < sizeof(digits))
        {
            digits[dlen++] = (char)('0' + (v % 10u));
            v /= 10u;
        }
    }
    if (plen + dlen + 1u > cap)
    {
        return 0;
    }
    for (i = 0u; i < dlen; ++i)
    {
        buf[plen + i] = digits[dlen - 1u - i];
    }
    buf[plen + dlen] = '\0';
    return 1;
}

/* ------------------------------------------------------------------------- */
/* Safe memory readability check (no heap allocations, safe inside VEH)      */
/* ------------------------------------------------------------------------- */

static int is_user_readable_range(uintptr_t addr, size_t len)
{
    MEMORY_BASIC_INFORMATION mbi;
    uintptr_t cur = addr;
    size_t rem = len;

    if (addr < 0x10000u || addr >= 0x00007FFFFFFFFFFFULL || len == 0u)
    {
        return 0;
    }
    if (addr + len < addr)
    {
        return 0;
    }
    while (rem > 0u)
    {
        uintptr_t region_end;
        size_t avail;
        DWORD prot;

        if (VirtualQuery((LPCVOID)cur, &mbi, sizeof(mbi)) != sizeof(mbi))
        {
            return 0;
        }
        if (mbi.State != MEM_COMMIT)
        {
            return 0;
        }
        prot = mbi.Protect;
        if ((prot & (PAGE_GUARD | PAGE_NOACCESS)) != 0u)
        {
            return 0;
        }
        if ((prot & (PAGE_READONLY | PAGE_READWRITE | PAGE_WRITECOPY
                     | PAGE_EXECUTE_READ | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY)) == 0u)
        {
            return 0;
        }
        region_end = (uintptr_t)mbi.BaseAddress + (uintptr_t)mbi.RegionSize;
        if (region_end <= cur)
        {
            return 0;
        }
        avail = (size_t)(region_end - cur);
        if (avail >= rem)
        {
            return 1;
        }
        cur = region_end;
        rem -= avail;
    }
    return 1;
}

/* ------------------------------------------------------------------------- */
/* On-disk PE parser for jvm.dll (locates ClassFileParser::ClassFileParser)  */
/* ------------------------------------------------------------------------- */

typedef struct SporeCfpDiskPe {
    unsigned char *raw;
    DWORD raw_size;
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
} SporeCfpDiskPe;

static int load_jvm_disk_pe(HMODULE h_jvm, SporeCfpDiskPe *out)
{
    WCHAR path[MAX_PATH * 2];
    DWORD path_len;
    HANDLE hf;
    LARGE_INTEGER li;
    DWORD rd = 0;
    const IMAGE_DOS_HEADER *dos;
    const IMAGE_NT_HEADERS64 *nt;
    const IMAGE_SECTION_HEADER *sec;
    WORD i;

    memset(out, 0, sizeof(*out));
    path_len = GetModuleFileNameW(h_jvm, path, (DWORD)(sizeof(path) / sizeof(path[0])));
    if (path_len == 0u || path_len >= (DWORD)(sizeof(path) / sizeof(path[0])))
    {
        return 0;
    }
    hf = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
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

    for (i = 0u; i < out->num_sections; ++i)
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
    if (out->text_raw_sz == 0u || out->rdata_raw_sz == 0u || out->pdata_rva == 0u
        || (uint64_t)out->text_raw_off + out->text_raw_sz > out->raw_size
        || (uint64_t)out->rdata_raw_off + out->rdata_raw_sz > out->raw_size)
    {
        free(out->raw);
        out->raw = NULL;
        return 0;
    }
    return 1;
}

static void free_jvm_disk_pe(SporeCfpDiskPe *pe)
{
    if (pe != NULL && pe->raw != NULL)
    {
        free(pe->raw);
        pe->raw = NULL;
    }
}

static const unsigned char *cfp_disk_rva_ptr(const SporeCfpDiskPe *pe, DWORD rva, size_t min_bytes)
{
    WORD i;
    for (i = 0u; i < pe->num_sections; ++i)
    {
        DWORD va = pe->sections[i].VirtualAddress;
        DWORD raw_sz = pe->sections[i].SizeOfRawData;
        DWORD raw_off = pe->sections[i].PointerToRawData;
        if (rva >= va && (uint64_t)(rva - va) + min_bytes <= (uint64_t)raw_sz)
        {
            uint64_t foff = (uint64_t)raw_off + (uint64_t)(rva - va);
            if (foff + min_bytes <= (uint64_t)pe->raw_size)
            {
                return pe->raw + foff;
            }
        }
    }
    return NULL;
}

/* Resolves the .pdata root function (following UNW_FLAG_CHAININFO) containing rva. */
static int find_func_bounds_pdata(const SporeCfpDiskPe *pe, DWORD rva, DWORD *out_begin, DWORD *out_end)
{
    const RUNTIME_FUNCTION *tbl;
    DWORD n, lo, hi;
    const RUNTIME_FUNCTION *rf = NULL;
    int hops;

    tbl = (const RUNTIME_FUNCTION *)cfp_disk_rva_ptr(pe, pe->pdata_rva, pe->pdata_sz);
    if (tbl == NULL || pe->pdata_sz < sizeof(RUNTIME_FUNCTION))
    {
        return 0;
    }
    n = pe->pdata_sz / (DWORD)sizeof(RUNTIME_FUNCTION);
    lo = 0u;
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
    for (hops = 0; hops < 8; ++hops)
    {
        const unsigned char *uw = cfp_disk_rva_ptr(pe, rf->UnwindData, 4u);
        unsigned char flags;
        unsigned char count;
        size_t chain_off;
        const RUNTIME_FUNCTION *chained;
        if (uw == NULL)
        {
            break;
        }
        flags = (unsigned char)(uw[0] >> 3u);
        if ((flags & 4u) == 0u) /* UNW_FLAG_CHAININFO == 4 */
        {
            break;
        }
        count = uw[2];
        chain_off = 4u + (size_t)((count + 1u) & ~1u) * 2u;
        chained = (const RUNTIME_FUNCTION *)cfp_disk_rva_ptr(pe, rf->UnwindData + (DWORD)chain_off,
                                                             sizeof(RUNTIME_FUNCTION));
        if (chained == NULL || chained->BeginAddress == 0u || chained->BeginAddress == rf->BeginAddress)
        {
            break;
        }
        rf = chained;
    }
    *out_begin = rf->BeginAddress;
    *out_end = rf->EndAddress;
    return 1;
}

/* Locates ClassFileParser::ClassFileParser RVA in on-disk jvm.dll. */
static DWORD locate_classfile_parser_ctor_rva(const SporeCfpDiskPe *pe)
{
    static const char kMagicPat[] = "Incompatible magic value %u in class file %s";
    const size_t pat_len = sizeof(kMagicPat) - 1u;
    const unsigned char *rdata = pe->raw + pe->rdata_raw_off;
    const unsigned char *text = pe->raw + pe->text_raw_off;
    DWORD magic_str_rva = 0u;
    DWORD parse_stream_rva = 0u;
    DWORD cfp_rva = 0u;
    DWORD cfp_end = 0u;
    size_t i;

    /* 1. Find magic error string in .rdata. */
    for (i = 0u; i + pat_len <= (size_t)pe->rdata_raw_sz; ++i)
    {
        if (memcmp(rdata + i, kMagicPat, pat_len) == 0)
        {
            magic_str_rva = pe->rdata_rva + (DWORD)i;
            break;
        }
    }
    if (magic_str_rva == 0u)
    {
        return 0u;
    }

    /* 2. Find LEA [rip+disp32] referencing magic_str_rva -> parse_stream entry. */
    for (i = 0u; i + 7u <= (size_t)pe->text_raw_sz; ++i)
    {
        if ((text[i] == 0x48u || text[i] == 0x4Cu) && text[i + 1u] == 0x8Du && (text[i + 2u] & 0xC7u) == 0x05u)
        {
            int32_t disp = 0;
            DWORD target;
            memcpy(&disp, text + i + 3u, sizeof(disp));
            target = (DWORD)((int64_t)(pe->text_rva + (DWORD)i + 7u) + (int64_t)disp);
            if (target == magic_str_rva)
            {
                DWORD b = 0u, e = 0u;
                if (find_func_bounds_pdata(pe, pe->text_rva + (DWORD)i, &b, &e))
                {
                    parse_stream_rva = b;
                    break;
                }
            }
        }
    }
    if (parse_stream_rva == 0u)
    {
        return 0u;
    }

    /* 3. Find unique caller of parse_stream_rva -> ClassFileParser::ClassFileParser. */
    for (i = 0u; i + 5u <= (size_t)pe->text_raw_sz; ++i)
    {
        if (text[i] == 0xE8u || text[i] == 0xE9u)
        {
            int32_t disp = 0;
            DWORD target;
            memcpy(&disp, text + i + 1u, sizeof(disp));
            target = (DWORD)((int64_t)(pe->text_rva + (DWORD)i + 5u) + (int64_t)disp);
            if (target == parse_stream_rva)
            {
                DWORD b = 0u, e = 0u;
                if (find_func_bounds_pdata(pe, pe->text_rva + (DWORD)i, &b, &e) && b != parse_stream_rva)
                {
                    if (cfp_rva == 0u)
                    {
                        cfp_rva = b;
                        cfp_end = e;
                    }
                    else if (cfp_rva != b)
                    {
                        /* Multiple distinct callers -> pick one matching constructor signature below. */
                        const unsigned char *p = cfp_disk_rva_ptr(pe, b, 64u);
                        if (p != NULL && (e - b) >= 128u && (e - b) <= 2048u)
                        {
                            size_t j;
                            for (j = 0u; j + 3u <= 64u; ++j)
                            {
                                if (p[j] == 0x48u && p[j + 1u] == 0x89u && p[j + 2u] == 0x11u)
                                {
                                    cfp_rva = b;
                                    cfp_end = e;
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (cfp_rva == 0u)
    {
        return 0u;
    }

    /* 4. Structural verification: size in [128, 2048] and stores _stream via mov [rcx], rdx (48 89 11). */
    {
        DWORD fsz = (cfp_end > cfp_rva) ? (cfp_end - cfp_rva) : 0u;
        const unsigned char *fn = cfp_disk_rva_ptr(pe, cfp_rva, 64u);
        int has_store_stream = 0;
        if (fn == NULL || fsz < 128u || fsz > 2048u)
        {
            return 0u;
        }
        for (i = 0u; i + 3u <= 64u; ++i)
        {
            if (fn[i] == 0x48u && fn[i + 1u] == 0x89u && fn[i + 2u] == 0x11u)
            {
                has_store_stream = 1;
                break;
            }
        }
        if (!has_store_stream)
        {
            return 0u;
        }
    }
    return cfp_rva;
}

/* ------------------------------------------------------------------------- */
/* Zero-allocation classfile this_class prefix check (VEH-safe)              */
/* ------------------------------------------------------------------------- */

static uint16_t read_u2_be(const unsigned char *p)
{
    return (uint16_t)(((uint16_t)p[0] << 8u) | (uint16_t)p[1]);
}

static int skip_cp_entry(const unsigned char *buf, size_t len, size_t *pos, int *slots)
{
    unsigned char tag;
    if (*pos >= len)
    {
        return 0;
    }
    tag = buf[(*pos)++];
    *slots = 1;
    switch (tag)
    {
        case 1: /* Utf8 */
        {
            uint16_t ulen;
            if (*pos + 2u > len) return 0;
            ulen = read_u2_be(buf + *pos);
            *pos += 2u;
            if (*pos + ulen > len) return 0;
            *pos += ulen;
            return 1;
        }
        case 3: /* Integer */
        case 4: /* Float */
        case 9: /* Fieldref */
        case 10: /* Methodref */
        case 11: /* InterfaceMethodref */
        case 12: /* NameAndType */
        case 17: /* Dynamic */
        case 18: /* InvokeDynamic */
            if (*pos + 4u > len) return 0;
            *pos += 4u;
            return 1;
        case 5: /* Long */
        case 6: /* Double */
            if (*pos + 8u > len) return 0;
            *pos += 8u;
            *slots = 2;
            return 1;
        case 7: /* Class */
        case 8: /* String */
        case 16: /* MethodType */
        case 19: /* Module */
        case 20: /* Package */
            if (*pos + 2u > len) return 0;
            *pos += 2u;
            return 1;
        case 15: /* MethodHandle */
            if (*pos + 3u > len) return 0;
            *pos += 3u;
            return 1;
        default:
            return 0;
    }
}

static int classfile_has_spore_prefix(const unsigned char *buf, size_t len)
{
    static const char kSporePrefix[] = "com/Harbinger/Spore/";
    const size_t prefix_len = sizeof(kSporePrefix) - 1u;
    uint16_t cp_count;
    size_t pos;
    uint16_t idx;
    uint16_t this_class_idx;
    uint16_t name_idx = 0u;

    if (buf == NULL || len < 16u)
    {
        return 0;
    }
    if (buf[0] != 0xCAu || buf[1] != 0xFEu || buf[2] != 0xBAu || buf[3] != 0xBEu)
    {
        return 0;
    }
    cp_count = read_u2_be(buf + 8u);
    if (cp_count < 2u)
    {
        return 0;
    }

    /* Pass 1: skip constant pool to read this_class index. */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        int slots = 1;
        if (!skip_cp_entry(buf, len, &pos, &slots))
        {
            return 0;
        }
        idx = (uint16_t)(idx + (uint16_t)slots);
    }
    if (pos + 4u > len)
    {
        return 0;
    }
    /* pos+0..1 = access_flags, pos+2..3 = this_class */
    this_class_idx = read_u2_be(buf + pos + 2u);
    if (this_class_idx == 0u || this_class_idx >= cp_count)
    {
        return 0;
    }

    /* Pass 2: locate CONSTANT_Class[this_class_idx] -> name_idx. */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        size_t entry_off = pos;
        int slots = 1;
        if (!skip_cp_entry(buf, len, &pos, &slots))
        {
            return 0;
        }
        if (idx == this_class_idx)
        {
            if (buf[entry_off] != 7u || entry_off + 3u > len)
            {
                return 0;
            }
            name_idx = read_u2_be(buf + entry_off + 1u);
            break;
        }
        idx = (uint16_t)(idx + (uint16_t)slots);
    }
    if (name_idx == 0u || name_idx >= cp_count)
    {
        return 0;
    }

    /* Pass 3: locate CONSTANT_Utf8[name_idx] and check prefix. */
    pos = 10u;
    idx = 1u;
    while (idx < cp_count)
    {
        size_t entry_off = pos;
        int slots = 1;
        if (!skip_cp_entry(buf, len, &pos, &slots))
        {
            return 0;
        }
        if (idx == name_idx)
        {
            uint16_t ulen;
            if (buf[entry_off] != 1u || entry_off + 3u > len)
            {
                return 0;
            }
            ulen = read_u2_be(buf + entry_off + 1u);
            if ((size_t)ulen < prefix_len || entry_off + 3u + (size_t)ulen > len)
            {
                return 0;
            }
            return memcmp(buf + entry_off + 3u, kSporePrefix, prefix_len) == 0;
        }
        idx = (uint16_t)(idx + (uint16_t)slots);
    }
    return 0;
}

static int match_stream_in_veh(DWORD64 rdx_stream, const SporeCfpTlsState *st)
{
    uintptr_t stream_addr = (uintptr_t)rdx_stream;
    const uintptr_t *fields;
    uintptr_t start, end, cur;
    size_t len;
    int i;
    int need_hash = 0;
    uint64_t computed_hash = 0ULL;

    /* Fast path: if any active frame is BYPASS_ALL, skip stream inspection. */
    for (i = st->depth - 1; i >= 0; --i)
    {
        if (st->stack[i].mode == SPORE_CFP_MODE_ALL)
        {
            return 1;
        }
        if (st->stack[i].mode == SPORE_CFP_MODE_HASH)
        {
            need_hash = 1;
        }
    }

    if ((stream_addr & 7u) != 0u || !is_user_readable_range(stream_addr, 32u))
    {
        return 0;
    }
    fields = (const uintptr_t *)stream_addr;
    /* ClassFileStream layout (JDK 17+): [0]=vptr, [1]=_buffer_start, [2]=_buffer_end, [3]=_current */
    start = fields[1];
    end = fields[2];
    cur = fields[3];
    if (start == 0u || end <= start || cur != start)
    {
        return 0;
    }
    len = (size_t)(end - start);
    if (len < 16u || len > (16u << 20))
    {
        return 0;
    }
    if (!is_user_readable_range(start, len))
    {
        return 0;
    }

    if (need_hash)
    {
        for (i = st->depth - 1; i >= 0; --i)
        {
            if (st->stack[i].mode == SPORE_CFP_MODE_HASH && st->stack[i].expected_len == (uint32_t)len)
            {
                if (computed_hash == 0ULL)
                {
                    computed_hash = spore_cfp_fnv1a64((const unsigned char *)start, len);
                }
                if (computed_hash == st->stack[i].expected_hash)
                {
                    return 1;
                }
            }
        }
        if (st->transformed_len == (uint32_t)len && st->transformed_hash != 0ULL)
        {
            if (computed_hash == 0ULL)
            {
                computed_hash = spore_cfp_fnv1a64((const unsigned char *)start, len);
            }
            if (computed_hash == st->transformed_hash)
            {
                return 1;
            }
        }
    }

    /* Also protect transitive Spore superclasses/interfaces loaded inside the armed window. */
    if (classfile_has_spore_prefix((const unsigned char *)start, len))
    {
        return 1;
    }
    return 0;
}

/* ------------------------------------------------------------------------- */
/* First-chance Vectored Exception Handler                                   */
/* ------------------------------------------------------------------------- */

static LONG CALLBACK spore_cfp_veh(PEXCEPTION_POINTERS ep)
{
    SporeCfpSharedState *sh = __atomic_load_n(&g_shared, __ATOMIC_ACQUIRE);
    DWORD64 rip;
    SporeCfpTlsState *st;
    int should_bypass;

    if (sh == NULL || ep == NULL || ep->ExceptionRecord == NULL || ep->ContextRecord == NULL)
    {
        return EXCEPTION_CONTINUE_SEARCH;
    }
    if (ep->ExceptionRecord->ExceptionCode != STATUS_SINGLE_STEP)
    {
        return EXCEPTION_CONTINUE_SEARCH;
    }

    rip = ep->ContextRecord->Rip;

    /* 1. Startup self-test probe. */
    if (sh->probe_entry != 0u && rip == sh->probe_entry)
    {
        ep->ContextRecord->Dr6 &= ~0xFULL;
        ep->ContextRecord->Rip = sh->probe_redirect;
        return EXCEPTION_CONTINUE_EXECUTION;
    }

    /* 2. Active ClassFileParser::ClassFileParser intercept. */
    if (!sh->ready || rip != sh->live_cfp_entry)
    {
        return EXCEPTION_CONTINUE_SEARCH;
    }

    st = (SporeCfpTlsState *)TlsGetValue(sh->tls_slot);
    if (st == NULL || st->depth <= 0 || !st->dr_armed)
    {
        return EXCEPTION_CONTINUE_SEARCH;
    }

    ep->ContextRecord->Dr6 &= ~(1ULL << (unsigned)st->dr_slot);

    should_bypass = match_stream_in_veh(ep->ContextRecord->Rdx, st);
    if (should_bypass)
    {
        /* Jump directly to disk-backed Clean Bypass Trampoline (different RIP, no re-trigger). */
        ep->ContextRecord->Rip = sh->clean_cfp_ctor;
        InterlockedIncrement64(&sh->bypass_hits);
    }
    else
    {
        /* Unrelated class (e.g. transitive JDK/MC superclass): set Resume Flag (RF)
         * to execute the single instruction at live_cfp_entry without disarming DRx. */
        ep->ContextRecord->EFlags |= SPORE_CFP_EFLAGS_RF;
        InterlockedIncrement64(&sh->passthrough_hits);
    }
    return EXCEPTION_CONTINUE_EXECUTION;
}

/* ------------------------------------------------------------------------- */
/* Self-test probe (verifies SetThreadContext + DRx + VEH on this OS/JVM)    */
/* ------------------------------------------------------------------------- */

static volatile int g_probe_zero = 0;

static SPORE_CFP_NOINLINE int spore_cfp_probe_target(void)
{
    return g_probe_zero;
}

static SPORE_CFP_NOINLINE int spore_cfp_probe_redirect(void)
{
    return 42;
}

static DWORD64 *dr_slot_ptr(CONTEXT *ctx, int slot)
{
    switch (slot)
    {
        case 0: return &ctx->Dr0;
        case 1: return &ctx->Dr1;
        case 2: return &ctx->Dr2;
        case 3: return &ctx->Dr3;
        default: return NULL;
    }
}

static int arm_current_thread_dr(uint64_t target_va, int *out_slot, uint64_t *out_prev_dr, uint64_t *out_prev_dr7)
{
    SPORE_CFP_ALIGN16 CONTEXT ctx;
    HANDLE h_cur = GetCurrentThread();
    int slot = -1;
    int s;
    DWORD64 *drp;

    memset(&ctx, 0, sizeof(ctx));
    ctx.ContextFlags = CONTEXT_DEBUG_REGISTERS;
    if (!GetThreadContext(h_cur, &ctx))
    {
        return 0;
    }

    for (s = 0; s < 4; ++s)
    {
        /* Check both local (L_s) and global (G_s) enable bits in DR7. */
        if ((ctx.Dr7 & (3ULL << (unsigned)(s * 2))) == 0ULL)
        {
            slot = s;
            break;
        }
    }
    if (slot < 0)
    {
        return 0;
    }
    drp = dr_slot_ptr(&ctx, slot);
    if (drp == NULL)
    {
        return 0;
    }

    *out_slot = slot;
    *out_prev_dr = (uint64_t)(*drp);
    *out_prev_dr7 = (uint64_t)ctx.Dr7;

    *drp = (DWORD64)target_va;
    /* Clear RW_s (bits 16+4s..17+4s) and LEN_s (bits 18+4s..19+4s) -> 00 (execute, 1B); enable L_s. */
    ctx.Dr7 &= ~(0xFULL << (unsigned)(16 + slot * 4));
    ctx.Dr7 &= ~(3ULL << (unsigned)(slot * 2));
    ctx.Dr7 |= (1ULL << (unsigned)(slot * 2));
    ctx.Dr6 = 0ULL;
    ctx.ContextFlags = CONTEXT_DEBUG_REGISTERS;
    return SetThreadContext(h_cur, &ctx) ? 1 : 0;
}

static void restore_current_thread_dr(int slot, uint64_t prev_dr, uint64_t prev_dr7)
{
    SPORE_CFP_ALIGN16 CONTEXT ctx;
    HANDLE h_cur = GetCurrentThread();
    DWORD64 *drp;

    if (slot < 0 || slot > 3)
    {
        return;
    }
    memset(&ctx, 0, sizeof(ctx));
    ctx.ContextFlags = CONTEXT_DEBUG_REGISTERS;
    if (!GetThreadContext(h_cur, &ctx))
    {
        return;
    }
    drp = dr_slot_ptr(&ctx, slot);
    if (drp != NULL)
    {
        *drp = (DWORD64)prev_dr;
    }
    ctx.Dr7 = (DWORD64)prev_dr7;
    ctx.Dr6 = 0ULL;
    ctx.ContextFlags = CONTEXT_DEBUG_REGISTERS;
    SetThreadContext(h_cur, &ctx);
}

static int run_veh_dr_selftest(SporeCfpSharedState *sh)
{
    int (*volatile probe_fn)(void) = spore_cfp_probe_target;
    int slot = -1;
    uint64_t prev_dr = 0ULL;
    uint64_t prev_dr7 = 0ULL;
    int result = 0;

    sh->probe_redirect = (uint64_t)(uintptr_t)spore_cfp_probe_redirect;
    __atomic_store_n(&sh->probe_entry, (uint64_t)(uintptr_t)spore_cfp_probe_target, __ATOMIC_RELEASE);

    if (arm_current_thread_dr(sh->probe_entry, &slot, &prev_dr, &prev_dr7))
    {
        result = probe_fn();
        restore_current_thread_dr(slot, prev_dr, prev_dr7);
    }

    __atomic_store_n(&sh->probe_entry, 0ULL, __ATOMIC_RELEASE);
    sh->probe_redirect = 0ULL;
    return result == 42;
}

/* ------------------------------------------------------------------------- */
/* Process-wide initialization & public API                                  */
/* ------------------------------------------------------------------------- */

int spore_cfp_bypass_init(void)
{
    SporeCfpSharedState *cached = __atomic_load_n(&g_shared, __ATOMIC_ACQUIRE);
    char mux_name[96];
    char map_name[96];
    HANDLE mux = NULL;
    HANDLE hmap = NULL;
    SporeCfpSharedState *sh = NULL;
    DWORD wait_rc;
    DWORD pid;

    if (cached != NULL)
    {
        return __atomic_load_n(&cached->ready, __ATOMIC_ACQUIRE) ? 1 : 0;
    }

    pid = GetCurrentProcessId();
    if (!format_pid_name(mux_name, sizeof(mux_name), "Local\\SporeCfpBypassInit_", pid)
        || !format_pid_name(map_name, sizeof(map_name), "Local\\SporeCfpBypassMap_", pid))
    {
        return 0;
    }

    mux = CreateMutexA(NULL, FALSE, mux_name);
    if (mux == NULL)
    {
        return 0;
    }
    wait_rc = WaitForSingleObject(mux, INFINITE);
    if (wait_rc != WAIT_OBJECT_0 && wait_rc != WAIT_ABANDONED)
    {
        CloseHandle(mux);
        return 0;
    }

    cached = __atomic_load_n(&g_shared, __ATOMIC_ACQUIRE);
    if (cached != NULL)
    {
        int ready = __atomic_load_n(&cached->ready, __ATOMIC_ACQUIRE) ? 1 : 0;
        ReleaseMutex(mux);
        CloseHandle(mux);
        return ready;
    }

    hmap = CreateFileMappingA(INVALID_HANDLE_VALUE, NULL, PAGE_READWRITE,
                              0u, (DWORD)sizeof(SporeCfpSharedState), map_name);
    if (hmap == NULL)
    {
        ReleaseMutex(mux);
        CloseHandle(mux);
        return 0;
    }
    sh = (SporeCfpSharedState *)MapViewOfFile(hmap, FILE_MAP_ALL_ACCESS,
                                              0u, 0u, sizeof(SporeCfpSharedState));
    if (sh == NULL)
    {
        CloseHandle(hmap);
        ReleaseMutex(mux);
        CloseHandle(mux);
        return 0;
    }
    /* Intentionally keep hmap open for the process lifetime so the shared view persists. */

    if (sh->magic == SPORE_CFP_SHM_MAGIC && sh->version == SPORE_CFP_SHM_VERSION)
    {
        /* Another DLL copy (e.g. MC-BOOTSTRAP) already initialized the singleton! Attach to it. */
        __atomic_store_n(&g_shared, sh, __ATOMIC_RELEASE);
        {
            int ready = __atomic_load_n(&sh->ready, __ATOMIC_ACQUIRE) ? 1 : 0;
            ReleaseMutex(mux);
            CloseHandle(mux);
            return ready;
        }
    }

    /* First DLL copy in this process: discover ClassFileParser::ClassFileParser, build clean trampoline,
     * pin this module, register first-chance VEH, and run live DRx self-test. */
    memset(sh, 0, sizeof(*sh));
    sh->magic = SPORE_CFP_SHM_MAGIC;
    sh->version = SPORE_CFP_SHM_VERSION;
    sh->tls_slot = TLS_OUT_OF_INDEXES;

    {
        HMODULE h_jvm = GetModuleHandleA("jvm.dll");
        SporeCfpDiskPe pe;
        DWORD cfp_rva = 0u;
        const unsigned char *disk_cfp = NULL;
        uintptr_t live_cfp_entry = 0u;
        void *tramp_page = NULL;
        DWORD old_prot = 0u;
        DWORD tls = TLS_OUT_OF_INDEXES;
        HMODULE self_mod = NULL;
        PVOID veh = NULL;

        if (h_jvm != NULL && load_jvm_disk_pe(h_jvm, &pe))
        {
            cfp_rva = locate_classfile_parser_ctor_rva(&pe);
            if (cfp_rva != 0u)
            {
                disk_cfp = cfp_disk_rva_ptr(&pe, cfp_rva, SPORE_CFP_PROLOGUE_LEN);
                if (disk_cfp != NULL)
                {
                    live_cfp_entry = (uintptr_t)h_jvm + (uintptr_t)cfp_rva;
                    memcpy(sh->disk_cfp_bytes, disk_cfp, SPORE_CFP_PROLOGUE_LEN);
                    tramp_page = spore_alloc_trampoline_page_near(live_cfp_entry);
                    if (tramp_page != NULL
                        && spore_build_clean_bypass_trampoline(
                               live_cfp_entry,
                               sh->disk_cfp_bytes,
                               (unsigned char *)tramp_page,
                               SPORE_CFP_TRAMP_CAPACITY)
                        && VirtualProtect(tramp_page, 4096u, PAGE_EXECUTE_READ, &old_prot))
                    {
                        FlushInstructionCache(GetCurrentProcess(), tramp_page, 4096u);
                        tls = TlsAlloc();
                        if (tls != TLS_OUT_OF_INDEXES)
                        {
                            /* Pin this DLL copy so the VEH callback stays valid for process lifetime. */
                            GetModuleHandleExA(
                                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
                                (LPCSTR)&spore_cfp_veh,
                                &self_mod
                            );
                            sh->live_cfp_entry = (uint64_t)live_cfp_entry;
                            sh->clean_cfp_ctor = (uint64_t)(uintptr_t)tramp_page;
                            sh->tls_slot = (uint32_t)tls;
                            __atomic_store_n(&g_shared, sh, __ATOMIC_RELEASE);

                            veh = AddVectoredExceptionHandler(1u, spore_cfp_veh);
                            if (veh != NULL)
                            {
                                g_is_veh_owner = 1;
                                if (run_veh_dr_selftest(sh))
                                {
                                    __atomic_store_n(&sh->ready, 1u, __ATOMIC_RELEASE);
                                }
                            }
                        }
                    }
                    else if (tramp_page != NULL)
                    {
                        VirtualFree(tramp_page, 0u, MEM_RELEASE);
                    }
                }
            }
            free_jvm_disk_pe(&pe);
        }
    }

    if (__atomic_load_n(&g_shared, __ATOMIC_ACQUIRE) == NULL)
    {
        __atomic_store_n(&g_shared, sh, __ATOMIC_RELEASE);
    }

    {
        int ready = __atomic_load_n(&sh->ready, __ATOMIC_ACQUIRE) ? 1 : 0;
        ReleaseMutex(mux);
        CloseHandle(mux);
        return ready;
    }
}

static SporeCfpSharedState *get_or_attach_shared(void)
{
    SporeCfpSharedState *sh = __atomic_load_n(&g_shared, __ATOMIC_ACQUIRE);
    char map_name[96];
    HANDLE hmap;
    SporeCfpSharedState *mapped;

    if (sh != NULL)
    {
        return sh;
    }
    if (!format_pid_name(map_name, sizeof(map_name), "Local\\SporeCfpBypassMap_", GetCurrentProcessId()))
    {
        return NULL;
    }
    hmap = OpenFileMappingA(FILE_MAP_ALL_ACCESS, FALSE, map_name);
    if (hmap == NULL)
    {
        return NULL;
    }
    mapped = (SporeCfpSharedState *)MapViewOfFile(hmap, FILE_MAP_ALL_ACCESS,
                                                  0u, 0u, sizeof(SporeCfpSharedState));
    if (mapped == NULL)
    {
        CloseHandle(hmap);
        return NULL;
    }
    if (mapped->magic == SPORE_CFP_SHM_MAGIC
        && mapped->version == SPORE_CFP_SHM_VERSION
        && __atomic_load_n(&mapped->ready, __ATOMIC_ACQUIRE))
    {
        SporeCfpSharedState *expected = NULL;
        if (__atomic_compare_exchange_n(&g_shared, &expected, mapped, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE))
        {
            /* Keep hmap open for process lifetime so view remains valid. */
            return mapped;
        }
        UnmapViewOfFile(mapped);
        CloseHandle(hmap);
        return expected;
    }
    UnmapViewOfFile(mapped);
    CloseHandle(hmap);
    return NULL;
}

int spore_cfp_bypass_is_ready(void)
{
    SporeCfpSharedState *sh = get_or_attach_shared();
    if (sh == NULL)
    {
        return 0;
    }
    return __atomic_load_n(&sh->ready, __ATOMIC_ACQUIRE) ? 1 : 0;
}

int spore_cfp_bypass_is_parser_hooked(void)
{
    SporeCfpSharedState *sh = get_or_attach_shared();
    if (sh == NULL || sh->live_cfp_entry == 0u)
    {
        return 0;
    }
    if (!is_user_readable_range((uintptr_t)sh->live_cfp_entry, 16u))
    {
        return 0;
    }
    return memcmp((const void *)(uintptr_t)sh->live_cfp_entry, sh->disk_cfp_bytes, 16u) != 0 ? 1 : 0;
}

static SporeCfpTlsState *get_or_alloc_tls_state(SporeCfpSharedState *sh)
{
    SporeCfpTlsState *st = (SporeCfpTlsState *)TlsGetValue(sh->tls_slot);
    if (st != NULL)
    {
        return st;
    }
    st = (SporeCfpTlsState *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(SporeCfpTlsState));
    if (st == NULL)
    {
        return NULL;
    }
    st->dr_slot = -1;
    if (!TlsSetValue(sh->tls_slot, st))
    {
        HeapFree(GetProcessHeap(), 0u, st);
        return NULL;
    }
    return st;
}

static int enter_scope_internal(int mode, uint32_t expected_len, uint64_t expected_hash)
{
    SporeCfpSharedState *sh = get_or_attach_shared();
    SporeCfpTlsState *st;

    if (sh == NULL || !__atomic_load_n(&sh->ready, __ATOMIC_ACQUIRE))
    {
        return 0;
    }
    st = get_or_alloc_tls_state(sh);
    if (st == NULL)
    {
        return 0;
    }

    if (st->depth == 0)
    {
        int slot = -1;
        uint64_t prev_dr = 0ULL;
        uint64_t prev_dr7 = 0ULL;
        if (!arm_current_thread_dr(sh->live_cfp_entry, &slot, &prev_dr, &prev_dr7))
        {
            return 0;
        }
        st->dr_slot = slot;
        st->prev_dr_val = prev_dr;
        st->prev_dr7 = prev_dr7;
        st->dr_armed = 1;
        st->transformed_len = 0u;
        st->transformed_hash = 0ULL;
        st->stack[0].mode = mode;
        st->stack[0].expected_len = expected_len;
        st->stack[0].expected_hash = expected_hash;
        st->depth = 1;
        return 1;
    }

    if (st->depth < SPORE_CFP_MAX_DEPTH)
    {
        st->stack[st->depth].mode = mode;
        st->stack[st->depth].expected_len = expected_len;
        st->stack[st->depth].expected_hash = expected_hash;
        st->depth++;
        return st->depth;
    }

    st->overflow_depth++;
    return SPORE_CFP_MAX_DEPTH + st->overflow_depth;
}

int spore_cfp_bypass_enter_hash(uint32_t expected_len, uint64_t expected_hash)
{
    if (expected_len < 16u)
    {
        return 0;
    }
    return enter_scope_internal(SPORE_CFP_MODE_HASH, expected_len, expected_hash);
}

int spore_cfp_bypass_enter_bytes(const unsigned char *bytes, size_t len)
{
    if (bytes == NULL || len < 16u || len > (16u << 20))
    {
        return 0;
    }
    return enter_scope_internal(SPORE_CFP_MODE_HASH, (uint32_t)len, spore_cfp_fnv1a64(bytes, len));
}

int spore_cfp_bypass_enter_all(void)
{
    return enter_scope_internal(SPORE_CFP_MODE_ALL, 0u, 0ULL);
}

void spore_cfp_bypass_note_transformed_bytes(const unsigned char *bytes, size_t len)
{
    SporeCfpSharedState *sh;
    SporeCfpTlsState *st;

    if (bytes == NULL || len < 16u || len > (16u << 20))
    {
        return;
    }
    sh = get_or_attach_shared();
    if (sh == NULL || sh->tls_slot == TLS_OUT_OF_INDEXES)
    {
        return;
    }
    st = (SporeCfpTlsState *)TlsGetValue(sh->tls_slot);
    if (st == NULL || st->depth <= 0 || !st->dr_armed)
    {
        return;
    }
    st->transformed_len = (uint32_t)len;
    st->transformed_hash = spore_cfp_fnv1a64(bytes, len);
}

void spore_cfp_bypass_leave(int token)
{
    SporeCfpSharedState *sh;
    SporeCfpTlsState *st;

    if (token <= 0)
    {
        return;
    }
    sh = get_or_attach_shared();
    if (sh == NULL || sh->tls_slot == TLS_OUT_OF_INDEXES)
    {
        return;
    }
    st = (SporeCfpTlsState *)TlsGetValue(sh->tls_slot);
    if (st == NULL)
    {
        return;
    }
    if (st->overflow_depth > 0)
    {
        st->overflow_depth--;
        return;
    }
    if (st->depth <= 0)
    {
        return;
    }
    st->depth--;
    if (st->depth == 0 && st->dr_armed)
    {
        int slot = st->dr_slot;
        uint64_t prev_dr = st->prev_dr_val;
        uint64_t prev_dr7 = st->prev_dr7;
        st->dr_armed = 0;
        st->dr_slot = -1;
        st->transformed_len = 0u;
        st->transformed_hash = 0ULL;
        restore_current_thread_dr(slot, prev_dr, prev_dr7);
    }
}

uint64_t spore_cfp_bypass_hit_count(void)
{
    SporeCfpSharedState *sh = get_or_attach_shared();
    return sh == NULL ? 0ULL : (uint64_t)InterlockedAdd64(&sh->bypass_hits, 0);
}

uint64_t spore_cfp_bypass_passthrough_count(void)
{
    SporeCfpSharedState *sh = get_or_attach_shared();
    return sh == NULL ? 0ULL : (uint64_t)InterlockedAdd64(&sh->passthrough_hits, 0);
}

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID lpvReserved)
{
    (void)hinstDLL;
    (void)lpvReserved;
    if (fdwReason == DLL_THREAD_DETACH && g_is_veh_owner)
    {
        SporeCfpSharedState *sh = __atomic_load_n(&g_shared, __ATOMIC_ACQUIRE);
        if (sh != NULL && sh->tls_slot != TLS_OUT_OF_INDEXES)
        {
            SporeCfpTlsState *st = (SporeCfpTlsState *)TlsGetValue(sh->tls_slot);
            if (st != NULL)
            {
                TlsSetValue(sh->tls_slot, NULL);
                HeapFree(GetProcessHeap(), 0u, st);
            }
        }
    }
    return TRUE;
}

#else /* Non-Win64 stubs */

int spore_cfp_bypass_init(void) { return 0; }
int spore_cfp_bypass_is_ready(void) { return 0; }
int spore_cfp_bypass_is_parser_hooked(void) { return 0; }
uint64_t spore_cfp_fnv1a64(const unsigned char *data, size_t len) { (void)data; (void)len; return 0ULL; }
int spore_cfp_bypass_enter_hash(uint32_t expected_len, uint64_t expected_hash) { (void)expected_len; (void)expected_hash; return 0; }
int spore_cfp_bypass_enter_bytes(const unsigned char *bytes, size_t len) { (void)bytes; (void)len; return 0; }
int spore_cfp_bypass_enter_all(void) { return 0; }
void spore_cfp_bypass_note_transformed_bytes(const unsigned char *bytes, size_t len) { (void)bytes; (void)len; }
void spore_cfp_bypass_leave(int token) { (void)token; }
uint64_t spore_cfp_bypass_hit_count(void) { return 0ULL; }
uint64_t spore_cfp_bypass_passthrough_count(void) { return 0ULL; }

#endif
