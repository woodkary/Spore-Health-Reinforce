#ifndef SPORE_JVMTI_FILTER_H
#define SPORE_JVMTI_FILTER_H

#include <jni.h>
#include <jvmti.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Opens a JVMTI environment directly through the original JavaVM::GetEnv
 * function table (bypassing any installed Spore GetEnv wrapper).
 *
 * When persistent_whitelist != 0, the returned environment is recorded in the
 * process-wide shared whitelist so Spore's own long-lived JVMTI environments
 * across all ClassLoader/DLL copies are never wrapped or filtered.
 *
 * When persistent_whitelist == 0 (for short-lived internal environments such as
 * heap reference scans), the environment is NOT added to the persistent
 * whitelist and consumes no wrapped-env table slot.
 */
jint spore_jvmti_open_internal_env(JavaVM *vm,
                                   jvmtiEnv **out,
                                   jint version,
                                   int persistent_whitelist);

/*
 * Safely disposes an internal JVMTI environment opened via
 * spore_jvmti_open_internal_env (or any Spore-internal env), removing any
 * whitelist/wrapper bookkeeping before invoking the underlying
 * DisposeEnvironment without holding internal locks.
 */
jvmtiError spore_jvmti_dispose_internal_env(jvmtiEnv *env);

/*
 * Publishes (or clears when handler == 0) the address of Spore's own
 * RegisterNatives ClassLoader.defineClass0 hook into the process-wide shared
 * state and shared mapping header so both native and pure-Java integrity
 * probes recognize Spore's own hook without false positives.
 */
void spore_jvmti_publish_define_class0_handler(uintptr_t handler);

/*
 * Shared Win64 Clean Bypass Trampoline builders implemented in jvmti_filter.c
 * and reused by vm_redefine_hook.c for disk-backed prologue bypasses.
 */
void *spore_alloc_trampoline_page_near(uintptr_t anchor);
int spore_build_clean_bypass_trampoline(uintptr_t func_va,
                                        const unsigned char disk_bytes[64],
                                        unsigned char *tramp_slot,
                                        size_t slot_capacity);

#ifdef __cplusplus
}
#endif

#endif /* SPORE_JVMTI_FILTER_H */
