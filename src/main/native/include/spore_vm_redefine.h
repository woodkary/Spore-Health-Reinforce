#ifndef SPORE_VM_REDEFINE_H
#define SPORE_VM_REDEFINE_H

#include <jni.h>
#include <jvmti.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Tier levels returned by spore_vm_redefine_init / spore_vm_redefine_tier:
 *   0 = unavailable (non-Win64 or anchor verification failed)
 *   1 = Point 1 (JVMTI RetransformClasses capture + VM_RedefineClasses::vtable[1] + JVMTI RedefineClasses apply)
 *   2 = Tier A  (Zero-JVMTI unwrapped member capture + direct VM_RedefineClasses/VMThread::execute apply)
 *   3 = Tier B  (Zero-JVMTI Clean-Bypass-Trampoline capture + shadow vtable clean_doit + direct VM_RedefineClasses apply)
 */
#define SPORE_VM_REDEF_TIER_NONE    0
#define SPORE_VM_REDEF_TIER_POINT1  1
#define SPORE_VM_REDEF_TIER_A       2
#define SPORE_VM_REDEF_TIER_B       3

/* Custom negative error codes returned to Java (distinct from positive jvmtiError codes). */
#define SPORE_VM_REDEF_ERR_UNAVAILABLE     (-1)
#define SPORE_VM_REDEF_ERR_INVALID_ARGS    (-2)
#define SPORE_VM_REDEF_ERR_REPAIR_FAILED   (-3)
#define SPORE_VM_REDEF_ERR_TRANSFORM_EX    (-10)
#define SPORE_VM_REDEF_ERR_CAPTURE_MISSED  (-11)

/* Initializes VM_RedefineClasses vtable[1] interception and zero-JVMTI primitives.
 * current_thread_eetop may be 0 if unavailable (limits max tier to Point 1).
 * Safe to call repeatedly; returns highest ready tier (0..3).
 */
int spore_vm_redefine_init(JNIEnv *env, jlong current_thread_eetop);

/* Returns highest ready tier (0..3). */
int spore_vm_redefine_tier(void);

/* Returns the tier actually used by the most recent execution on this thread (0..3). */
int spore_vm_redefine_last_used_tier(void);

/* Diagnostic: returns 1 if VM_RedefineClasses::doit (vtable[0]) differs from on-disk jvm.dll. */
int spore_vm_redefine_is_doit_hooked(void);

/* Executes two-phase Capture -> Java Transform -> Apply for a batch of ordinary classes.
 * Does NOT require any JVMTI ClassFileLoadHook registration.
 * fallback_jvmti may be NULL when Tier A or Tier B succeeds.
 * callback_mid must have signature (Ljava/lang/Class;[B)[B on callback_obj.
 * requested_max_tier: <=0 or >=3 means automatic Tier B -> A -> Point 1; 2 means A -> Point 1; 1 means Point 1 only.
 */
jint spore_vm_redefine_batch(JNIEnv *env,
                             const struct JNINativeInterface_ *fn,
                             jvmtiEnv *fallback_jvmti,
                             jobjectArray class_array,
                             jobject callback_obj,
                             jmethodID callback_mid,
                             jint requested_max_tier);

/* Captures current reconstituted classfile bytes for a single target class (Phase 1)
 * and transforms them via callback_obj.callback_mid (Phase 2), without yet applying Phase 3.
 * On return == JVMTI_ERROR_NONE:
 *   - If *out_changed == 0, no transformation is needed (caller skips Phase 3).
 *   - If *out_changed != 0, caller must pass (*out_bytes, *out_len) to spore_vm_redefine_apply_single
 *     and then free(*out_bytes).
 */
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
                                                    int *out_tier_used);

/* Applies pre-transformed bytecode for a single target class (Phase 3 ONLY, zero JNI calls!).
 * Designed for hidden-class constant-pool snapshot + apply + repair atomic windows.
 */
jint spore_vm_redefine_apply_single(JNIEnv *env,
                                    jvmtiEnv *fallback_jvmti,
                                    jclass target,
                                    const unsigned char *bytes,
                                    jint byte_len,
                                    jint requested_max_tier);

#ifdef __cplusplus
}
#endif

#endif /* SPORE_VM_REDEFINE_H */
