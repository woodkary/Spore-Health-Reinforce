#ifndef SPORE_CFP_BYPASS_H
#define SPORE_CFP_BYPASS_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Process-wide zero-.text-patch ClassFileParser::ClassFileParser bypass
 * (Per-thread x64 hardware execution breakpoint DR0..DR3 + first-chance VEH
 *  + disk-backed Clean Bypass Trampoline).
 *
 * Multi-DLL-copy safe across ModLauncher's MC-BOOTSTRAP and GAME ClassLoaders
 * via a process-scoped shared mapping ("Local\SporeCfpBypassMap_<pid>").
 */

/* Initializes (or attaches to) the process-wide VEH + disk clean trampoline.
 * Runs a live DRx+VEH self-test on a dummy function before marking ready.
 * Safe to call repeatedly from any ClassLoader/DLL copy.
 * Returns 1 if ready, 0 if unavailable.
 */
int spore_cfp_bypass_init(void);

/* Returns 1 if the process-wide bypass is initialized and self-test passed. */
int spore_cfp_bypass_is_ready(void);

/* Returns 1 if live jvm.dll!ClassFileParser::ClassFileParser entry bytes differ
 * from the on-disk jvm.dll image (indicating an external inline/Detours hook).
 */
int spore_cfp_bypass_is_parser_hooked(void);

/* Computes FNV-1a 64-bit hash over classfile bytes (must match Java helper). */
uint64_t spore_cfp_fnv1a64(const unsigned char *data, size_t len);

/* Enters a per-thread bypass scope matching exact (expected_len, expected_hash)
 * or protected Spore classfile prefixes.
 * Returns a non-zero opaque token if armed/nested, or 0 if unavailable/skipped.
 * Always pair with spore_cfp_bypass_leave(token) on the same thread.
 */
int spore_cfp_bypass_enter_hash(uint32_t expected_len, uint64_t expected_hash);

/* Convenience wrapper computing FNV-1a 64 over (bytes, len) and arming scope. */
int spore_cfp_bypass_enter_bytes(const unsigned char *bytes, size_t len);

/* Enters a per-thread bypass scope that unconditionally redirects all
 * ClassFileParser::ClassFileParser hits on the current thread to the disk clean
 * trampoline (used by VM_RedefineClasses Phase 3 apply).
 */
int spore_cfp_bypass_enter_all(void);

/* Records post-transform bytes (e.g. from Spore's own CFLH or define hook)
 * on the current thread ONLY if the thread is already inside an armed bypass
 * scope, so the parser check still recognizes the transformed classfile.
 */
void spore_cfp_bypass_note_transformed_bytes(const unsigned char *bytes, size_t len);

/* Leaves the most recent bypass scope on the current thread.
 * Restores previous DRx/DR7 on the outermost exit (depth 1 -> 0).
 */
void spore_cfp_bypass_leave(int token);

/* Telemetry counters (process-wide across all DLL copies). */
uint64_t spore_cfp_bypass_hit_count(void);
uint64_t spore_cfp_bypass_passthrough_count(void);

#ifdef __cplusplus
}
#endif

#endif /* SPORE_CFP_BYPASS_H */
