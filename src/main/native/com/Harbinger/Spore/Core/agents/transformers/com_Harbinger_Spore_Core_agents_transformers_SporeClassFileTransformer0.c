#include "com_Harbinger_Spore_Core_agents_transformers_SporeClassFileTransformer0.h"
#include "com_Harbinger_Spore_Core_agents_JVMTIPointerUtil.h"
#include "spore_jvmti_filter.h"
#include <jvmti.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#if defined(_MSC_VER)
#include <intrin.h>
#define SPORE_RELEASE_PTR(address, value) _InterlockedExchange64((volatile __int64 *)(address), (__int64)(value))
#define SPORE_RELEASE_BYTE(address, value) _InterlockedExchange8((volatile char *)(address), (char)(value))
#else
#define SPORE_RELEASE_PTR(address, value) __atomic_store_n((uintptr_t *)(address), (uintptr_t)(value), __ATOMIC_RELEASE)
#define SPORE_RELEASE_BYTE(address, value) __atomic_store_n((unsigned char *)(address), (unsigned char)(value), __ATOMIC_RELEASE)
#endif

static jvmtiEnv *g_jvmti = 0;
static jobject g_transformer_owner = 0;
static jmethodID g_transform_from_native = 0;

static jvmtiEnv *get_jvmti(JNIEnv *env)
{
    JavaVM *vm = 0;
    jvmtiEnv *jvmti = 0;
    jvmtiEnv *existing;

#if defined(_MSC_VER)
    existing = g_jvmti;
#else
    existing = __atomic_load_n(&g_jvmti, __ATOMIC_ACQUIRE);
#endif
    if (existing != 0)
    {
        return existing;
    }
    if (env == 0)
    {
        return 0;
    }
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK || vm == 0)
    {
        return 0;
    }
    if (spore_jvmti_open_internal_env(vm, &jvmti, JVMTI_VERSION_1_2, 1) != JNI_OK || jvmti == 0)
    {
        return 0;
    }
#if defined(_MSC_VER)
    g_jvmti = jvmti;
    return g_jvmti;
#else
    {
        jvmtiEnv *expected = 0;
        if (!__atomic_compare_exchange_n(&g_jvmti, &expected, jvmti, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE))
        {
            spore_jvmti_dispose_internal_env(jvmti);
            return expected;
        }
    }
    return jvmti;
#endif
}

static jboolean add_jvmti_capabilities(jvmtiEnv *jvmti)
{
    jvmtiCapabilities capabilities;
    jvmtiError error;

    if (jvmti == 0)
    {
        return JNI_FALSE;
    }

    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_redefine_classes = 1;
    capabilities.can_redefine_any_class = 1;
    capabilities.can_retransform_classes = 1;
    capabilities.can_retransform_any_class = 1;
    capabilities.can_generate_all_class_hook_events = 1;
    error = (*jvmti)->AddCapabilities(jvmti, &capabilities);
    if (error == JVMTI_ERROR_NONE)
    {
        return JNI_TRUE;
    }

    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_retransform_classes = 1;
    capabilities.can_generate_all_class_hook_events = 1;
    error = (*jvmti)->AddCapabilities(jvmti, &capabilities);
    if (error == JVMTI_ERROR_NONE)
    {
        return JNI_TRUE;
    }

    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_retransform_classes = 1;
    error = (*jvmti)->AddCapabilities(jvmti, &capabilities);
    return error == JVMTI_ERROR_NONE ? JNI_TRUE : JNI_FALSE;
}

static jstring class_name_from_redefined(jvmtiEnv *jvmti, JNIEnv *env, jclass class_being_redefined)
{
    char *signature = 0;
    char *generic = 0;
    const char *start;
    size_t length;
    char *buffer;
    jstring result;

    if (jvmti == 0 || env == 0 || class_being_redefined == 0)
    {
        return 0;
    }
    if ((*jvmti)->GetClassSignature(jvmti, class_being_redefined, &signature, &generic) != JVMTI_ERROR_NONE || signature == 0)
    {
        if (signature != 0)
        {
            (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
        }
        if (generic != 0)
        {
            (*jvmti)->Deallocate(jvmti, (unsigned char *)generic);
        }
        return 0;
    }

    start = signature;
    length = strlen(signature);
    if (length > 2 && signature[0] == 'L' && signature[length - 1] == ';')
    {
        start = signature + 1;
        length -= 2;
    }
    buffer = (char *)malloc(length + 1);
    if (buffer == 0)
    {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
        if (generic != 0)
        {
            (*jvmti)->Deallocate(jvmti, (unsigned char *)generic);
        }
        return 0;
    }
    memcpy(buffer, start, length);
    buffer[length] = '\0';
    result = (*env)->NewStringUTF(env, buffer);
    free(buffer);
    (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
    if (generic != 0)
    {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)generic);
    }
    return result;
}

static void JNICALL spore_class_file_load_hook(jvmtiEnv *jvmti_env,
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
    jstring class_name = 0;
    jbyteArray input = 0;
    jbyteArray output = 0;
    jsize output_length;
    unsigned char *output_bytes = 0;

    (void)protection_domain;

    if (jni_env == 0 || jvmti_env == 0 || g_transformer_owner == 0 || g_transform_from_native == 0
        || class_data == 0 || class_data_len <= 0 || new_class_data_len == 0 || new_class_data == 0)
    {
        return;
    }

    if (name != 0)
    {
        class_name = (*jni_env)->NewStringUTF(jni_env, name);
    }
    else
    {
        class_name = class_name_from_redefined(jvmti_env, jni_env, class_being_redefined);
    }
    input = (*jni_env)->NewByteArray(jni_env, class_data_len);
    if (input == 0)
    {
        if (class_name != 0)
        {
            (*jni_env)->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }
    (*jni_env)->SetByteArrayRegion(jni_env, input, 0, class_data_len, (const jbyte *)class_data);
    if ((*jni_env)->ExceptionCheck(jni_env))
    {
        (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, input);
        if (class_name != 0)
        {
            (*jni_env)->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }

    output = (jbyteArray)(*jni_env)->CallObjectMethod(
        jni_env,
        g_transformer_owner,
        g_transform_from_native,
        loader,
        class_name,
        input);
    if ((*jni_env)->ExceptionCheck(jni_env))
    {
        (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, input);
        if (class_name != 0)
        {
            (*jni_env)->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }

    if (output != 0)
    {
        output_length = (*jni_env)->GetArrayLength(jni_env, output);
        if (output_length > 0
            && (*jvmti_env)->Allocate(jvmti_env, output_length, &output_bytes) == JVMTI_ERROR_NONE
            && output_bytes != 0)
        {
            (*jni_env)->GetByteArrayRegion(jni_env, output, 0, output_length, (jbyte *)output_bytes);
            if ((*jni_env)->ExceptionCheck(jni_env))
            {
                (*jni_env)->ExceptionClear(jni_env);
                (*jvmti_env)->Deallocate(jvmti_env, output_bytes);
            }
            else
            {
                *new_class_data_len = output_length;
                *new_class_data = output_bytes;
            }
        }
        (*jni_env)->DeleteLocalRef(jni_env, output);
    }

    (*jni_env)->DeleteLocalRef(jni_env, input);
    if (class_name != 0)
    {
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
    }
}

static jbyteArray call_transform_internal(JNIEnv *env,
                                          jobject self,
                                          jobject loader,
                                          jstring className,
                                          jbyteArray classfileBuffer)
{
    jclass selfClass;
    jmethodID transformInternal;

    if (env == 0 || self == 0 || classfileBuffer == 0)
    {
        return 0;
    }

    selfClass = (*env)->GetObjectClass(env, self);
    if (selfClass == 0)
    {
        return 0;
    }

    transformInternal = (*env)->GetMethodID(
        env,
        selfClass,
        "transformInternal",
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B");
    (*env)->DeleteLocalRef(env, selfClass);

    if (transformInternal == 0)
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        return 0;
    }

    return (jbyteArray)(*env)->CallObjectMethod(
        env,
        self,
        transformInternal,
        loader,
        className,
        classfileBuffer);
}

JNIEXPORT jbyteArray JNICALL Java_com_Harbinger_Spore_Core_agents_transformers_SporeClassFileTransformer0_transform__Ljava_lang_Module_2Ljava_lang_ClassLoader_2Ljava_lang_String_2Ljava_lang_Class_2Ljava_security_ProtectionDomain_2_3B
  (JNIEnv *env, jobject self, jobject module, jobject loader, jstring className, jclass classBeingRedefined, jobject protectionDomain, jbyteArray classfileBuffer)
{
    (void)module;
    (void)classBeingRedefined;
    (void)protectionDomain;
    return call_transform_internal(env, self, loader, className, classfileBuffer);
}

JNIEXPORT jbyteArray JNICALL Java_com_Harbinger_Spore_Core_agents_transformers_SporeClassFileTransformer0_transform__Ljava_lang_ClassLoader_2Ljava_lang_String_2Ljava_lang_Class_2Ljava_security_ProtectionDomain_2_3B
  (JNIEnv *env, jobject self, jobject loader, jstring className, jclass classBeingRedefined, jobject protectionDomain, jbyteArray classfileBuffer)
{
    (void)classBeingRedefined;
    (void)protectionDomain;
    return call_transform_internal(env, self, loader, className, classfileBuffer);
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isNativeJvmtiAvailable0
  (JNIEnv *env, jclass owner)
{
    (void)owner;
    return get_jvmti(env) == 0 ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_addCapabilities0
  (JNIEnv *env, jclass owner)
{
    (void)owner;
    return add_jvmti_capabilities(get_jvmti(env));
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_canRetransformClasses0
  (JNIEnv *env, jclass owner)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jvmtiCapabilities capabilities;
    jvmtiError error;

    (void)owner;

    if (jvmti == 0)
    {
        return JNI_FALSE;
    }
    memset(&capabilities, 0, sizeof(capabilities));
    error = (*jvmti)->GetCapabilities(jvmti, &capabilities);
    if (error != JVMTI_ERROR_NONE)
    {
        return JNI_FALSE;
    }
    return capabilities.can_retransform_classes ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_getAllLoadedClasses0
  (JNIEnv *env, jclass owner)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jint count = 0;
    jclass *classes = 0;
    jclass class_class;
    jobjectArray result;
    jint i;

    (void)owner;

    if (jvmti == 0)
    {
        return 0;
    }
    if ((*jvmti)->GetLoadedClasses(jvmti, &count, &classes) != JVMTI_ERROR_NONE || classes == 0)
    {
        return 0;
    }
    class_class = (*env)->FindClass(env, "java/lang/Class");
    if (class_class == 0)
    {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
        return 0;
    }
    result = (*env)->NewObjectArray(env, count, class_class, 0);
    if (result == 0)
    {
        (*env)->DeleteLocalRef(env, class_class);
        (*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
        return 0;
    }
    for (i = 0; i < count; ++i)
    {
        if (classes[i] != 0)
        {
            (*env)->SetObjectArrayElement(env, result, i, classes[i]);
            (*env)->DeleteLocalRef(env, classes[i]);
            if ((*env)->ExceptionCheck(env))
            {
                (*env)->ExceptionClear(env);
                break;
            }
        }
    }
    (*env)->DeleteLocalRef(env, class_class);
    (*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
    return result;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isModifiableClass0
  (JNIEnv *env, jclass owner, jclass target)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jboolean result = JNI_FALSE;
    jvmtiError error;

    (void)owner;

    if (jvmti == 0 || target == 0)
    {
        return JNI_FALSE;
    }
    error = (*jvmti)->IsModifiableClass(jvmti, target, &result);
    return error == JVMTI_ERROR_NONE && result ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installTransformerHook0
  (JNIEnv *env, jclass owner_class, jobject owner)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jclass actual_owner_class;
    jmethodID transform_from_native;
    jobject global_owner;
    jvmtiEventCallbacks callbacks;
    jvmtiError error;

    (void)owner_class;

    if (jvmti == 0 || owner == 0)
    {
        return JNI_FALSE;
    }
    if (!add_jvmti_capabilities(jvmti))
    {
        return JNI_FALSE;
    }
    actual_owner_class = (*env)->GetObjectClass(env, owner);
    if (actual_owner_class == 0)
    {
        return JNI_FALSE;
    }
    transform_from_native = (*env)->GetMethodID(
        env,
        actual_owner_class,
        "transformFromNative",
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B");
    (*env)->DeleteLocalRef(env, actual_owner_class);
    if (transform_from_native == 0)
    {
        if ((*env)->ExceptionCheck(env))
        {
            (*env)->ExceptionClear(env);
        }
        return JNI_FALSE;
    }
    global_owner = (*env)->NewGlobalRef(env, owner);
    if (global_owner == 0)
    {
        return JNI_FALSE;
    }

    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassFileLoadHook = &spore_class_file_load_hook;
    error = (*jvmti)->SetEventCallbacks(jvmti, &callbacks, sizeof(callbacks));
    if (error != JVMTI_ERROR_NONE)
    {
        (*env)->DeleteGlobalRef(env, global_owner);
        return JNI_FALSE;
    }
    error = (*jvmti)->SetEventNotificationMode(
        jvmti,
        JVMTI_ENABLE,
        JVMTI_EVENT_CLASS_FILE_LOAD_HOOK,
        0);
    if (error != JVMTI_ERROR_NONE)
    {
        (*env)->DeleteGlobalRef(env, global_owner);
        return JNI_FALSE;
    }

    if (g_transformer_owner != 0)
    {
        (*env)->DeleteGlobalRef(env, g_transformer_owner);
    }
    g_transformer_owner = global_owner;
    g_transform_from_native = transform_from_native;
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformClasses0
  (JNIEnv *env, jclass owner, jobjectArray class_array)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jsize length;
    jclass *targets;
    jsize count = 0;
    jsize i;
    jvmtiError error;

    (void)owner;

    if (jvmti == 0 || class_array == 0)
    {
        return jvmti == 0 ? -1 : JVMTI_ERROR_NULL_POINTER;
    }
    length = (*env)->GetArrayLength(env, class_array);
    if (length <= 0)
    {
        return JVMTI_ERROR_NONE;
    }
    targets = (jclass *)malloc(sizeof(jclass) * (size_t)length);
    if (targets == 0)
    {
        return JVMTI_ERROR_OUT_OF_MEMORY;
    }
    for (i = 0; i < length; ++i)
    {
        jobject target = (*env)->GetObjectArrayElement(env, class_array, i);
        if (target != 0)
        {
            targets[count++] = (jclass)target;
        }
    }
    if (count <= 0)
    {
        free(targets);
        return JVMTI_ERROR_NONE;
    }
    error = (*jvmti)->RetransformClasses(jvmti, count, targets);
    for (i = 0; i < count; ++i)
    {
        (*env)->DeleteLocalRef(env, targets[i]);
    }
    free(targets);
    return error;
}

/*
 * HotSpot's redefine constant-pool merge deliberately turns every resolved
 * Class entry into an unresolved entry. A hidden class's own name cannot be
 * looked up through SystemDictionary. Repeat ConstantPool::klass_at_put for
 * that exact Symbol/Klass identity before returning to Java.
 *
 * Offsets and sizeof(ConstantPool) come from this VM's exported VMStructs and
 * VMTypes tables, prepared outside the coordinator's flag window. No pointer
 * to a Java heap object is retained here; target is a live JNI local reference.
 *
 * This is not a VM safepoint. Other Java threads can resume between JVMTI's
 * safepoint and this repair. Keeping the repair in this native frame avoids
 * class loading, allocations and Java callbacks in that interval, but cannot
 * remove that concurrency limitation.
 */
static uintptr_t spore_pointer_at(uintptr_t base, jlong offset)
{
    return *(volatile uintptr_t *)(base + (uintptr_t)offset);
}

static int spore_valid_pointer(uintptr_t value)
{
    return value >= 65536 && (value & 7) == 0;
}

static int spore_hidden_self_entries(uintptr_t klass, const jlong *layout, int repair)
{
    uintptr_t cp = spore_pointer_at(klass, layout[3]);
    uintptr_t name = spore_pointer_at(klass, layout[2]);
    uintptr_t tags, resolved, base;
    int length, resolved_length, count = 0, i;
    if (!spore_valid_pointer(cp) || !spore_valid_pointer(name)) return 0;
    if (spore_pointer_at(cp, layout[7]) != klass) return 0;
    length = *(int *)(cp + (uintptr_t)layout[6]);
    tags = spore_pointer_at(cp, layout[4]);
    resolved = spore_pointer_at(cp, layout[5]);
    if (length < 2 || length > 65535 || !spore_valid_pointer(tags) || !spore_valid_pointer(resolved)) return 0;
    if (*(int *)(tags + (uintptr_t)layout[10]) != length) return 0;
    resolved_length = *(int *)(resolved + (uintptr_t)layout[10]);
    if (resolved_length < 1 || resolved_length > length) return 0;
    if (*(unsigned short *)(name + (uintptr_t)layout[12]) == 0) return 0;
    base = cp + (uintptr_t)layout[8];
    for (i = 1; i < length; ++i)
    {
        unsigned char *tag_address = (unsigned char *)(tags + (uintptr_t)layout[9] + (uintptr_t)i);
        unsigned char tag = *(volatile unsigned char *)tag_address;
        unsigned int slot, name_index, resolved_index;
        uintptr_t symbol, *resolved_address, current;
        if (tag != 7 && tag != 100 && tag != 103) continue;
        slot = *(unsigned int *)(base + (uintptr_t)i * sizeof(uintptr_t));
        name_index = slot >> 16;
        resolved_index = slot & 0xffff;
        if (name_index < 1 || name_index >= (unsigned int)length || resolved_index >= (unsigned int)resolved_length) return 0;
        if (*(unsigned char *)(tags + (uintptr_t)layout[9] + name_index) != 1) return 0;
        symbol = *(uintptr_t *)(base + name_index * sizeof(uintptr_t));
        if (symbol != name) continue;
        resolved_address = (uintptr_t *)(resolved + (uintptr_t)layout[11] + resolved_index * sizeof(uintptr_t));
        current = *(volatile uintptr_t *)resolved_address;
        if (current != 0 && current != klass) return 0;
        if (!repair && (tag != 7 || current != klass)) return 0;
        if (repair)
        {
            /* Match HotSpot's required ordering: publish Klass before Class tag. */
            SPORE_RELEASE_PTR(resolved_address, klass);
            SPORE_RELEASE_BYTE(tag_address, 7);
            if (*(volatile uintptr_t *)resolved_address != klass || *(volatile unsigned char *)tag_address != 7) return 0;
        }
        ++count;
    }
    return count;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_hiddenClassRepairVersion0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return sizeof(uintptr_t) == 8 ? 1 : 0;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformHiddenClass0
  (JNIEnv *env, jclass owner, jclass target, jlong klass_address, jlongArray metadata)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    jlong layout[14];
    uintptr_t klass = (uintptr_t)klass_address;
    jvmtiError error;
    int i, before, after;
    (void)owner;
    if (env == 0 || jvmti == 0 || target == 0 || metadata == 0 || sizeof(uintptr_t) != 8) return -2;
    if ((*env)->GetArrayLength(env, metadata) != 14 || !spore_valid_pointer(klass)) return -2;
    (*env)->GetLongArrayRegion(env, metadata, 0, 14, layout);
    if ((*env)->ExceptionCheck(env)) return -2;
    for (i = 0; i < 14; ++i) if (layout[i] < 0 || layout[i] > 8192) return -2;
    if (layout[0] != 16 || layout[1] != 164 || layout[8] < 48 || (layout[8] & 7) != 0
            || layout[9] != 4 || layout[10] != 0 || layout[11] != 8) return -2;
    if ((*(unsigned int *)(klass + (uintptr_t)layout[1]) & 0x04100000) != 0) return -2;
    before = spore_hidden_self_entries(klass, layout, 0);
    if (before < 1) return -2;
    error = (*jvmti)->RetransformClasses(jvmti, 1, &target);
    if (error != JVMTI_ERROR_NONE) return error;
    /* No JNI call or Java transition between successful submission and repair. */
    after = spore_hidden_self_entries(klass, layout, 1);
    if (after < before || spore_hidden_self_entries(klass, layout, 0) != after) return -3;
    return JVMTI_ERROR_NONE;
}

JNIEXPORT jstring JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_getJvmtiErrorName0
  (JNIEnv *env, jclass owner, jint error_code)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    char *name = 0;
    jvmtiError error;
    jstring result;

    (void)owner;

    if (env == 0)
    {
        return 0;
    }
    if (error_code == -1)
    {
        return (*env)->NewStringUTF(env, "SPORE_JVMTI_UNAVAILABLE");
    }
    if (jvmti == 0)
    {
        return 0;
    }
    error = (*jvmti)->GetErrorName(jvmti, (jvmtiError)error_code, &name);
    if (error != JVMTI_ERROR_NONE || name == 0)
    {
        if (name != 0)
        {
            (*jvmti)->Deallocate(jvmti, (unsigned char *)name);
        }
        return 0;
    }
    result = (*env)->NewStringUTF(env, name);
    (*jvmti)->Deallocate(jvmti, (unsigned char *)name);
    return result;
}
