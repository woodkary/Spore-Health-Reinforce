#ifndef SPORE_JVMTI_FILTER_H
#define SPORE_JVMTI_FILTER_H

#include <jni.h>
#include <jvmti.h>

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

#ifdef __cplusplus
}
#endif

#endif /* SPORE_JVMTI_FILTER_H */
