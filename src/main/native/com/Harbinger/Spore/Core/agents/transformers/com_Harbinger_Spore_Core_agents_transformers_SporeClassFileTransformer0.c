#include "com_Harbinger_Spore_Core_agents_transformers_SporeClassFileTransformer0.h"
#include "com_Harbinger_Spore_Core_agents_JVMTIPointerUtil.h"
#include "spore_jvmti_filter.h"
#include "spore_vm_redefine.h"
#include "spore_cfp_bypass.h"
#include <jvmti.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

#if defined(_MSC_VER)
#include <intrin.h>
#define SPORE_RELEASE_PTR(address, value) _InterlockedExchange64((volatile __int64 *)(address), (__int64)(value))
#define SPORE_RELEASE_BYTE(address, value) _InterlockedExchange8((volatile char *)(address), (char)(value))
#define SPORE_THREAD_LOCAL __declspec(thread)
#else
#define SPORE_RELEASE_PTR(address, value) __atomic_store_n((uintptr_t *)(address), (uintptr_t)(value), __ATOMIC_RELEASE)
#define SPORE_RELEASE_BYTE(address, value) __atomic_store_n((unsigned char *)(address), (unsigned char)(value), __ATOMIC_RELEASE)
#define SPORE_THREAD_LOCAL _Thread_local
#endif

#define SPORE_JVM_ACC_HIDDEN          0x04000000u
#define SPORE_JVM_ACC_BEING_REDEFINED 0x00100000u

static jvmtiEnv *g_jvmti = 0;
static jobject g_transformer_owner = 0;
static jmethodID g_transform_from_native = 0;

/* Snapshot of pristine jvm.dll JNI function table to resist external setJNIFunction hijacking. */
static uintptr_t g_jvm_image_base = 0;
static uintptr_t g_jvm_image_end = 0;
static struct JNINativeInterface_ g_orig_jni_table;
static int g_orig_jni_captured = 0;

/* Per-thread CFLH delivery counter for automatic _should_post_class_file_load_hook self-healing. */
static SPORE_THREAD_LOCAL unsigned long g_tls_cflh_callbacks = 0;

/* Native ClassLoader.defineClass0 RegisterNatives hook state. */
typedef jclass (JNICALL *spore_defineClass0_fn)(
    JNIEnv *env,
    jclass cls,
    jobject loader,
    jclass lookup,
    jstring name,
    jbyteArray data,
    jint offset,
    jint length,
    jobject pd,
    jboolean initialize,
    jint flags,
    jobject classData
);

static spore_defineClass0_fn g_orig_defineClass0 = 0;
static jobject g_define_hook_owner = 0;
static jmethodID g_on_before_define0 = 0;
static jmethodID g_on_after_define0 = 0;
static int g_defineClass0_hook_installed = 0;
static SPORE_THREAD_LOCAL int g_tls_in_defineClass0 = 0;

static void init_jvm_image_range(void)
{
#if defined(_WIN32)
    HMODULE h_jvm;
    const IMAGE_DOS_HEADER *dos;
    const IMAGE_NT_HEADERS *nt;
    uintptr_t base;

    if (__atomic_load_n(&g_jvm_image_base, __ATOMIC_ACQUIRE) != 0)
    {
        return;
    }
    h_jvm = GetModuleHandleA("jvm.dll");
    if (h_jvm == 0)
    {
        return;
    }
    base = (uintptr_t)h_jvm;
    dos = (const IMAGE_DOS_HEADER *)base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew <= 0 || dos->e_lfanew > 0x10000)
    {
        return;
    }
    nt = (const IMAGE_NT_HEADERS *)(base + (uintptr_t)dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE || nt->OptionalHeader.SizeOfImage == 0)
    {
        return;
    }
    __atomic_store_n(&g_jvm_image_end, base + (uintptr_t)nt->OptionalHeader.SizeOfImage, __ATOMIC_RELEASE);
    __atomic_store_n(&g_jvm_image_base, base, __ATOMIC_RELEASE);
#endif
}

static int ptr_in_jvm_image(const void *ptr)
{
    uintptr_t base = __atomic_load_n(&g_jvm_image_base, __ATOMIC_ACQUIRE);
    uintptr_t end = __atomic_load_n(&g_jvm_image_end, __ATOMIC_ACQUIRE);
    uintptr_t addr = (uintptr_t)ptr;
    if (base == 0 || end <= base)
    {
        return 1;
    }
    return addr >= base && addr < end;
}

static void capture_orig_jni_snapshot(JNIEnv *env)
{
    const struct JNINativeInterface_ *cur;
    if (env == 0 || *env == 0)
    {
        return;
    }
    init_jvm_image_range();
    if (__atomic_load_n(&g_orig_jni_captured, __ATOMIC_ACQUIRE))
    {
        return;
    }
    cur = *env;
    /* Only capture when core JNI slots currently reside inside jvm.dll. */
    if (!ptr_in_jvm_image((const void *)(uintptr_t)cur->CallObjectMethod)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->NewByteArray)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->SetByteArrayRegion)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->GetByteArrayRegion))
    {
        return;
    }
    g_orig_jni_table = *cur;
    __atomic_store_n(&g_orig_jni_captured, 1, __ATOMIC_RELEASE);
}

static const struct JNINativeInterface_ *spore_jni_fn(JNIEnv *env)
{
    if (env == 0)
    {
        return 0;
    }
    if (!__atomic_load_n(&g_orig_jni_captured, __ATOMIC_ACQUIRE))
    {
        capture_orig_jni_snapshot(env);
    }
    if (__atomic_load_n(&g_orig_jni_captured, __ATOMIC_ACQUIRE))
    {
        /* Always use the captured jvm.dll function table with the caller's real JNIEnv*. */
        return &g_orig_jni_table;
    }
    return *env;
}

static jboolean is_current_jni_table_intact(JNIEnv *env)
{
    const struct JNINativeInterface_ *cur;
    if (env == 0 || *env == 0)
    {
        return JNI_FALSE;
    }
    init_jvm_image_range();
    cur = *env;
    if (!ptr_in_jvm_image((const void *)(uintptr_t)cur->CallObjectMethod)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->CallVoidMethod)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->GetMethodID)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->NewByteArray)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->SetByteArrayRegion)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->GetByteArrayRegion)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->GetArrayLength)
        || !ptr_in_jvm_image((const void *)(uintptr_t)cur->RegisterNatives))
    {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jvmtiEnv *get_jvmti(JNIEnv *env)
{
    JavaVM *vm = 0;
    jvmtiEnv *jvmti = 0;
    jvmtiEnv *existing;
    const struct JNINativeInterface_ *fn;

    if (env != 0)
    {
        capture_orig_jni_snapshot(env);
    }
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
    fn = spore_jni_fn(env);
    if (fn == 0 || fn->GetJavaVM(env, &vm) != JNI_OK || vm == 0)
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

static jboolean reassert_cflh_notification(jvmtiEnv *jvmti)
{
    jvmtiError error;
    if (jvmti == 0)
    {
        return JNI_FALSE;
    }
    /* Toggle DISABLE -> ENABLE to force HotSpot JvmtiEventControllerPrivate::recompute_enabled()
       to recompute JvmtiExport::_should_post_class_file_load_hook = true. */
    (void)(*jvmti)->SetEventNotificationMode(
        jvmti,
        JVMTI_DISABLE,
        JVMTI_EVENT_CLASS_FILE_LOAD_HOOK,
        0);
    error = (*jvmti)->SetEventNotificationMode(
        jvmti,
        JVMTI_ENABLE,
        JVMTI_EVENT_CLASS_FILE_LOAD_HOOK,
        0);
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
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);

    if (jvmti == 0 || env == 0 || fn == 0 || class_being_redefined == 0)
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
    if (buffer != 0)
    {
        memcpy(buffer, start, length);
        buffer[length] = '\0';
        result = fn->NewStringUTF(env, buffer);
        free(buffer);
    }
    else
    {
        result = 0;
    }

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
    const struct JNINativeInterface_ *fn;
    jobject owner;
    jmethodID mid;

    (void)protection_domain;

    ++g_tls_cflh_callbacks;

    owner = __atomic_load_n(&g_transformer_owner, __ATOMIC_ACQUIRE);
    mid = __atomic_load_n(&g_transform_from_native, __ATOMIC_ACQUIRE);
    fn = spore_jni_fn(jni_env);

    if (jni_env == 0 || fn == 0 || jvmti_env == 0 || owner == 0 || mid == 0
        || class_data == 0 || class_data_len <= 0 || new_class_data_len == 0 || new_class_data == 0)
    {
        return;
    }

    if (name != 0)
    {
        class_name = fn->NewStringUTF(jni_env, name);
    }
    else
    {
        class_name = class_name_from_redefined(jvmti_env, jni_env, class_being_redefined);
    }
    input = fn->NewByteArray(jni_env, class_data_len);
    if (input == 0)
    {
        if (class_name != 0)
        {
            fn->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }
    fn->SetByteArrayRegion(jni_env, input, 0, class_data_len, (const jbyte *)class_data);
    if (fn->ExceptionCheck(jni_env))
    {
        fn->ExceptionClear(jni_env);
        fn->DeleteLocalRef(jni_env, input);
        if (class_name != 0)
        {
            fn->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }

    output = (jbyteArray)fn->CallObjectMethod(
        jni_env,
        owner,
        mid,
        loader,
        class_name,
        input);
    if (fn->ExceptionCheck(jni_env))
    {
        fn->ExceptionClear(jni_env);
        fn->DeleteLocalRef(jni_env, input);
        if (class_name != 0)
        {
            fn->DeleteLocalRef(jni_env, class_name);
        }
        return;
    }

    if (output != 0)
    {
        output_length = fn->GetArrayLength(jni_env, output);
        if (output_length > 0
            && (*jvmti_env)->Allocate(jvmti_env, output_length, &output_bytes) == JVMTI_ERROR_NONE
            && output_bytes != 0)
        {
            fn->GetByteArrayRegion(jni_env, output, 0, output_length, (jbyte *)output_bytes);
            if (fn->ExceptionCheck(jni_env))
            {
                fn->ExceptionClear(jni_env);
                (*jvmti_env)->Deallocate(jvmti_env, output_bytes);
            }
            else
            {
                *new_class_data_len = output_length;
                *new_class_data = output_bytes;
                spore_cfp_bypass_note_transformed_bytes(output_bytes, (size_t)output_length);
            }
        }
        fn->DeleteLocalRef(jni_env, output);
    }

    fn->DeleteLocalRef(jni_env, input);
    if (class_name != 0)
    {
        fn->DeleteLocalRef(jni_env, class_name);
    }
}

/* ------------------------------------------------------------------------- */
/* Native ClassLoader.defineClass0 Interception (RegisterNatives)            */
/* ------------------------------------------------------------------------- */

static int should_fast_skip_define_name(const char *utf)
{
    if (utf == 0 || utf[0] == '\0')
    {
        return 0;
    }
    if (strncmp(utf, "java.", 5) == 0 || strncmp(utf, "java/", 5) == 0
        || strncmp(utf, "jdk.", 4) == 0 || strncmp(utf, "jdk/", 4) == 0
        || strncmp(utf, "sun.", 4) == 0 || strncmp(utf, "sun/", 4) == 0
        || strncmp(utf, "javax.", 6) == 0 || strncmp(utf, "javax/", 6) == 0
        || strncmp(utf, "com.Harbinger.Spore.", 20) == 0
        || strncmp(utf, "com/Harbinger/Spore/", 20) == 0
        || strncmp(utf, "com.maha_fish.sporesrp.", 23) == 0
        || strncmp(utf, "com/maha_fish/sporesrp/", 23) == 0)
    {
        return 1;
    }
    return 0;
}

static jclass JNICALL spore_defineClass0_hook(JNIEnv *env,
                                              jclass cls,
                                              jobject loader,
                                              jclass lookup,
                                              jstring name,
                                              jbyteArray data,
                                              jint offset,
                                              jint length,
                                              jobject pd,
                                              jboolean initialize,
                                              jint flags,
                                              jobject classData)
{
    spore_defineClass0_fn orig = __atomic_load_n(&g_orig_defineClass0, __ATOMIC_ACQUIRE);
    jobject owner;
    jmethodID before_mid;
    jmethodID after_mid;
    const struct JNINativeInterface_ *fn;
    jbyteArray transformed = 0;
    jbyteArray effective_data = data;
    jint effective_off = offset;
    jint effective_len = length;
    jclass defined;

    if (orig == 0)
    {
        return 0;
    }
    if (g_tls_in_defineClass0 != 0 || env == 0 || data == 0 || length <= 0)
    {
        return orig(env, cls, loader, lookup, name, data, offset, length, pd, initialize, flags, classData);
    }

    owner = __atomic_load_n(&g_define_hook_owner, __ATOMIC_ACQUIRE);
    before_mid = __atomic_load_n(&g_on_before_define0, __ATOMIC_ACQUIRE);
    after_mid = __atomic_load_n(&g_on_after_define0, __ATOMIC_ACQUIRE);
    fn = spore_jni_fn(env);
    if (owner == 0 || before_mid == 0 || fn == 0)
    {
        return orig(env, cls, loader, lookup, name, data, offset, length, pd, initialize, flags, classData);
    }

    /* Fast C-level filter for JDK/LambdaForm/Spore hidden definitions before any Java upcall. */
    if (name != 0)
    {
        const char *utf = fn->GetStringUTFChars(env, name, 0);
        if (utf != 0)
        {
            int skip = should_fast_skip_define_name(utf);
            fn->ReleaseStringUTFChars(env, name, utf);
            if (skip)
            {
                return orig(env, cls, loader, lookup, name, data, offset, length, pd, initialize, flags, classData);
            }
        }
        else if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
    }

    g_tls_in_defineClass0 = 1;

    transformed = (jbyteArray)fn->CallObjectMethod(
        env,
        owner,
        before_mid,
        loader,
        lookup,
        name,
        data,
        offset,
        length,
        initialize,
        flags);
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        transformed = 0;
    }
    if (transformed != 0)
    {
        jsize new_len = fn->GetArrayLength(env, transformed);
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
            fn->DeleteLocalRef(env, transformed);
            transformed = 0;
        }
        else if (new_len > 0)
        {
            effective_data = transformed;
            effective_off = 0;
            effective_len = (jint)new_len;
        }
    }

    defined = orig(env, cls, loader, lookup, name,
                   effective_data, effective_off, effective_len,
                   pd, initialize, flags, classData);

    if (defined != 0 && after_mid != 0 && !fn->ExceptionCheck(env))
    {
        fn->CallVoidMethod(
            env,
            owner,
            after_mid,
            defined,
            name,
            effective_data,
            effective_off,
            effective_len);
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
    }

    if (transformed != 0)
    {
        fn->DeleteLocalRef(env, transformed);
    }
    g_tls_in_defineClass0 = 0;
    return defined;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installDefineClass0Hook0
  (JNIEnv *env, jclass owner_class, jobject owner)
{
#if defined(_WIN32)
    const struct JNINativeInterface_ *fn;
    HMODULE h_java;
    FARPROC proc;
    jclass actual_owner_class;
    jmethodID before_mid;
    jmethodID after_mid;
    jobject global_owner;
    jclass cl_class;
    JNINativeMethod method;
    jint reg_rc;

    (void)owner_class;

    if (env == 0 || owner == 0)
    {
        return JNI_FALSE;
    }
    capture_orig_jni_snapshot(env);
    fn = spore_jni_fn(env);
    if (fn == 0)
    {
        return JNI_FALSE;
    }

    h_java = GetModuleHandleA("java.dll");
    if (h_java == 0)
    {
        return JNI_FALSE;
    }
    proc = GetProcAddress(h_java, "Java_java_lang_ClassLoader_defineClass0");
    if (proc == 0)
    {
        return JNI_FALSE;
    }

    actual_owner_class = fn->GetObjectClass(env, owner);
    if (actual_owner_class == 0)
    {
        return JNI_FALSE;
    }
    before_mid = fn->GetMethodID(
        env,
        actual_owner_class,
        "onBeforeDefineClass0",
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIIZI)[B");
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        before_mid = 0;
    }
    after_mid = fn->GetMethodID(
        env,
        actual_owner_class,
        "onAfterDefineClass0",
        "(Ljava/lang/Class;Ljava/lang/String;[BII)V");
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        after_mid = 0;
    }
    fn->DeleteLocalRef(env, actual_owner_class);
    if (before_mid == 0 || after_mid == 0)
    {
        return JNI_FALSE;
    }

    global_owner = fn->NewGlobalRef(env, owner);
    if (global_owner == 0)
    {
        return JNI_FALSE;
    }

    cl_class = fn->FindClass(env, "java/lang/ClassLoader");
    if (cl_class == 0)
    {
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
        fn->DeleteGlobalRef(env, global_owner);
        return JNI_FALSE;
    }

    /* Publish callback metadata BEFORE RegisterNatives so first invocation sees valid pointers. */
    __atomic_store_n(&g_orig_defineClass0, (spore_defineClass0_fn)(uintptr_t)proc, __ATOMIC_RELEASE);
    __atomic_store_n(&g_on_before_define0, before_mid, __ATOMIC_RELEASE);
    __atomic_store_n(&g_on_after_define0, after_mid, __ATOMIC_RELEASE);
    __atomic_store_n(&g_define_hook_owner, global_owner, __ATOMIC_RELEASE);
    spore_jvmti_publish_define_class0_handler((uintptr_t)&spore_defineClass0_hook);

    method.name = (char *)"defineClass0";
    method.signature = (char *)"(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIILjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;";
    method.fnPtr = (void *)&spore_defineClass0_hook;

    reg_rc = fn->RegisterNatives(env, cl_class, &method, 1);
    fn->DeleteLocalRef(env, cl_class);
    if (reg_rc != JNI_OK || fn->ExceptionCheck(env))
    {
        spore_jvmti_publish_define_class0_handler(0u);
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
        return JNI_FALSE;
    }
    __atomic_store_n(&g_defineClass0_hook_installed, 1, __ATOMIC_RELEASE);
    return JNI_TRUE;
#else
    (void)env;
    (void)owner_class;
    (void)owner;
    return JNI_FALSE;
#endif
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isDefineClass0HookInstalled0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return __atomic_load_n(&g_defineClass0_hook_installed, __ATOMIC_ACQUIRE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_reassertClassFileLoadHook0
  (JNIEnv *env, jclass owner)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    (void)owner;
    return reassert_cflh_notification(jvmti);
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isJniTableIntact0
  (JNIEnv *env, jclass owner)
{
    (void)owner;
    capture_orig_jni_snapshot(env);
    return is_current_jni_table_intact(env);
}

/* ------------------------------------------------------------------------- */
/* Existing Transformer Bridge JNI Entry Points                              */
/* ------------------------------------------------------------------------- */

static jbyteArray call_transform_internal(JNIEnv *env,
                                          jobject self,
                                          jobject loader,
                                          jstring className,
                                          jbyteArray classfileBuffer)
{
    jclass selfClass;
    jmethodID transformInternal;
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);

    if (env == 0 || fn == 0 || self == 0 || classfileBuffer == 0)
    {
        return 0;
    }

    selfClass = fn->GetObjectClass(env, self);
    if (selfClass == 0)
    {
        return 0;
    }

    transformInternal = fn->GetMethodID(
        env,
        selfClass,
        "transformInternal",
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B");
    fn->DeleteLocalRef(env, selfClass);

    if (transformInternal == 0)
    {
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
        return 0;
    }

    return (jbyteArray)fn->CallObjectMethod(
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
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);
    jint count = 0;
    jclass *classes = 0;
    jclass class_class;
    jobjectArray result;
    jint i;

    (void)owner;

    if (jvmti == 0 || fn == 0)
    {
        return 0;
    }
    if ((*jvmti)->GetLoadedClasses(jvmti, &count, &classes) != JVMTI_ERROR_NONE || classes == 0)
    {
        return 0;
    }
    class_class = fn->FindClass(env, "java/lang/Class");
    if (class_class == 0)
    {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
        return 0;
    }
    result = fn->NewObjectArray(env, count, class_class, 0);
    if (result == 0)
    {
        fn->DeleteLocalRef(env, class_class);
        (*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
        return 0;
    }
    for (i = 0; i < count; ++i)
    {
        if (classes[i] != 0)
        {
            fn->SetObjectArrayElement(env, result, i, classes[i]);
            fn->DeleteLocalRef(env, classes[i]);
            if (fn->ExceptionCheck(env))
            {
                fn->ExceptionClear(env);
                break;
            }
        }
    }
    fn->DeleteLocalRef(env, class_class);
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
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);
    jclass actual_owner_class;
    jmethodID transform_from_native;
    jobject global_owner;
    jvmtiEventCallbacks callbacks;
    jvmtiError error;

    (void)owner_class;

    if (jvmti == 0 || fn == 0 || owner == 0)
    {
        return JNI_FALSE;
    }
    if (!add_jvmti_capabilities(jvmti))
    {
        return JNI_FALSE;
    }
    actual_owner_class = fn->GetObjectClass(env, owner);
    if (actual_owner_class == 0)
    {
        return JNI_FALSE;
    }
    transform_from_native = fn->GetMethodID(
        env,
        actual_owner_class,
        "transformFromNative",
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B");
    fn->DeleteLocalRef(env, actual_owner_class);
    if (transform_from_native == 0)
    {
        if (fn->ExceptionCheck(env))
        {
            fn->ExceptionClear(env);
        }
        return JNI_FALSE;
    }
    global_owner = fn->NewGlobalRef(env, owner);
    if (global_owner == 0)
    {
        return JNI_FALSE;
    }

    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassFileLoadHook = &spore_class_file_load_hook;
    error = (*jvmti)->SetEventCallbacks(jvmti, &callbacks, sizeof(callbacks));
    if (error != JVMTI_ERROR_NONE)
    {
        fn->DeleteGlobalRef(env, global_owner);
        return JNI_FALSE;
    }
    error = (*jvmti)->SetEventNotificationMode(
        jvmti,
        JVMTI_ENABLE,
        JVMTI_EVENT_CLASS_FILE_LOAD_HOOK,
        0);
    if (error != JVMTI_ERROR_NONE)
    {
        fn->DeleteGlobalRef(env, global_owner);
        return JNI_FALSE;
    }

    if (g_transformer_owner != 0)
    {
        fn->DeleteGlobalRef(env, g_transformer_owner);
    }
    __atomic_store_n(&g_transform_from_native, transform_from_native, __ATOMIC_RELEASE);
    __atomic_store_n(&g_transformer_owner, global_owner, __ATOMIC_RELEASE);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformClasses0
  (JNIEnv *env, jclass owner, jobjectArray class_array)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);
    jsize length;
    jclass *targets;
    jsize count = 0;
    jsize i;
    jvmtiError error;
    unsigned long before_cb;

    (void)owner;

    if (jvmti == 0 || fn == 0 || class_array == 0)
    {
        return jvmti == 0 ? -1 : JVMTI_ERROR_NULL_POINTER;
    }
    length = fn->GetArrayLength(env, class_array);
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
        jobject target = fn->GetObjectArrayElement(env, class_array, i);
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
    {
        int cfp_tok = spore_cfp_bypass_enter_all();
        before_cb = g_tls_cflh_callbacks;
        error = (*jvmti)->RetransformClasses(jvmti, count, targets);
        if (error == JVMTI_ERROR_NONE
            && __atomic_load_n(&g_transformer_owner, __ATOMIC_ACQUIRE) != 0
            && g_tls_cflh_callbacks == before_cb)
        {
            /* Self-heal silenced JvmtiExport::_should_post_class_file_load_hook and retry once. */
            reassert_cflh_notification(jvmti);
            error = (*jvmti)->RetransformClasses(jvmti, count, targets);
        }
        spore_cfp_bypass_leave(cfp_tok);
    }
    for (i = 0; i < count; ++i)
    {
        fn->DeleteLocalRef(env, targets[i]);
    }
    free(targets);
    return error;
}

/* ------------------------------------------------------------------------- */
/* Hidden-Class ConstantPool Snapshot & Full Hidden-Class Repair (v2)        */
/* ------------------------------------------------------------------------- */

static uintptr_t spore_pointer_at(uintptr_t base, jlong offset)
{
    return *(volatile uintptr_t *)(base + (uintptr_t)offset);
}

static int spore_valid_pointer(uintptr_t value)
{
    return value >= 65536u && (value & 7u) == 0u;
}

static int spore_is_readable_u32(uintptr_t addr)
{
#if defined(_WIN32)
    MEMORY_BASIC_INFORMATION mbi;
    if (addr < 65536u)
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
    if ((mbi.Protect & (PAGE_NOACCESS | PAGE_GUARD)) != 0)
    {
        return 0;
    }
    return (mbi.Protect & (PAGE_READONLY | PAGE_READWRITE | PAGE_WRITECOPY
                         | PAGE_EXECUTE_READ | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY)) != 0;
#else
    return addr >= 65536u;
#endif
}

typedef struct SporeHiddenCpEntry {
    uintptr_t symbol;
    uintptr_t target_klass;
    int seen_after;
} SporeHiddenCpEntry;

static int spore_add_hidden_cp_entry(SporeHiddenCpEntry **entries,
                                     int *count,
                                     int *capacity,
                                     SporeHiddenCpEntry *stack_buf,
                                     uintptr_t symbol,
                                     uintptr_t target_klass)
{
    int i;
    for (i = 0; i < *count; ++i)
    {
        if ((*entries)[i].symbol == symbol)
        {
            return (*entries)[i].target_klass == target_klass ? 1 : 0;
        }
    }
    if (*count >= *capacity)
    {
        int new_cap = (*capacity) * 2;
        SporeHiddenCpEntry *grown = (SporeHiddenCpEntry *)malloc(sizeof(SporeHiddenCpEntry) * (size_t)new_cap);
        if (grown == 0)
        {
            return 0;
        }
        memcpy(grown, *entries, sizeof(SporeHiddenCpEntry) * (size_t)(*count));
        if (*entries != stack_buf)
        {
            free(*entries);
        }
        *entries = grown;
        *capacity = new_cap;
    }
    (*entries)[*count].symbol = symbol;
    (*entries)[*count].target_klass = target_klass;
    (*entries)[*count].seen_after = 0;
    ++(*count);
    return 1;
}

static int spore_collect_hidden_cp_entries(uintptr_t klass,
                                           const jlong *layout,
                                           SporeHiddenCpEntry **entries,
                                           int *count,
                                           int *capacity,
                                           SporeHiddenCpEntry *stack_buf)
{
    uintptr_t cp = spore_pointer_at(klass, layout[3]);
    uintptr_t self_name = spore_pointer_at(klass, layout[2]);
    uintptr_t tags, resolved, base;
    int length, resolved_length, i;

    *count = 0;
    if (!spore_valid_pointer(cp) || !spore_valid_pointer(self_name))
    {
        return 0;
    }
    if (spore_pointer_at(cp, layout[7]) != klass)
    {
        return 0;
    }
    length = *(int *)(cp + (uintptr_t)layout[6]);
    tags = spore_pointer_at(cp, layout[4]);
    resolved = spore_pointer_at(cp, layout[5]);
    if (length < 2 || length > 65535 || !spore_valid_pointer(tags) || !spore_valid_pointer(resolved))
    {
        return 0;
    }
    if (*(int *)(tags + (uintptr_t)layout[10]) != length)
    {
        return 0;
    }
    resolved_length = *(int *)(resolved + (uintptr_t)layout[10]);
    if (resolved_length < 1 || resolved_length > length)
    {
        return 0;
    }
    if (*(unsigned short *)(self_name + (uintptr_t)layout[12]) == 0)
    {
        return 0;
    }

    base = cp + (uintptr_t)layout[8];
    for (i = 1; i < length; ++i)
    {
        unsigned char tag = *(volatile unsigned char *)(tags + (uintptr_t)layout[9] + (uintptr_t)i);
        unsigned int slot, name_index, resolved_index;
        uintptr_t symbol, resolved_klass;

        if (tag != 7 && tag != 100 && tag != 103)
        {
            continue;
        }
        slot = *(unsigned int *)(base + (uintptr_t)i * sizeof(uintptr_t));
        name_index = slot >> 16;
        resolved_index = slot & 0xffffu;
        if (name_index < 1u || name_index >= (unsigned int)length || resolved_index >= (unsigned int)resolved_length)
        {
            return 0;
        }
        if (*(unsigned char *)(tags + (uintptr_t)layout[9] + (uintptr_t)name_index) != 1)
        {
            return 0;
        }
        symbol = *(uintptr_t *)(base + (uintptr_t)name_index * sizeof(uintptr_t));
        resolved_klass = *(volatile uintptr_t *)(resolved + (uintptr_t)layout[11] + (uintptr_t)resolved_index * sizeof(uintptr_t));

        if (symbol == self_name)
        {
            if (resolved_klass != 0 && resolved_klass != klass)
            {
                return 0;
            }
            if (!spore_add_hidden_cp_entry(entries, count, capacity, stack_buf, self_name, klass))
            {
                return 0;
            }
        }
        else if (tag == 7 && spore_valid_pointer(resolved_klass))
        {
            /* Also preserve any other resolved hidden class (nestmate / hidden helper) referenced by this CP. */
            uintptr_t acc_addr = resolved_klass + (uintptr_t)layout[1];
            if (spore_is_readable_u32(acc_addr))
            {
                unsigned int acc = *(volatile unsigned int *)acc_addr;
                if ((acc & SPORE_JVM_ACC_HIDDEN) != 0u)
                {
                    if (!spore_add_hidden_cp_entry(entries, count, capacity, stack_buf, symbol, resolved_klass))
                    {
                        return 0;
                    }
                }
            }
        }
    }
    return 1;
}

static int spore_repair_hidden_cp_entries(uintptr_t klass,
                                          const jlong *layout,
                                          SporeHiddenCpEntry *entries,
                                          int entry_count)
{
    uintptr_t cp, tags, resolved, base;
    int length, resolved_length, i, j;

    if (entry_count == 0)
    {
        return 1;
    }

    cp = spore_pointer_at(klass, layout[3]);
    if (!spore_valid_pointer(cp) || spore_pointer_at(cp, layout[7]) != klass)
    {
        return 0;
    }
    length = *(int *)(cp + (uintptr_t)layout[6]);
    tags = spore_pointer_at(cp, layout[4]);
    resolved = spore_pointer_at(cp, layout[5]);
    if (length < 2 || length > 65535 || !spore_valid_pointer(tags) || !spore_valid_pointer(resolved))
    {
        return 0;
    }
    if (*(int *)(tags + (uintptr_t)layout[10]) != length)
    {
        return 0;
    }
    resolved_length = *(int *)(resolved + (uintptr_t)layout[10]);
    if (resolved_length < 1 || resolved_length > length)
    {
        return 0;
    }

    base = cp + (uintptr_t)layout[8];
    for (i = 1; i < length; ++i)
    {
        unsigned char *tag_address = (unsigned char *)(tags + (uintptr_t)layout[9] + (uintptr_t)i);
        unsigned char tag = *(volatile unsigned char *)tag_address;
        unsigned int slot, name_index, resolved_index;
        uintptr_t symbol, *resolved_address, current;

        if (tag != 7 && tag != 100 && tag != 103)
        {
            continue;
        }
        slot = *(unsigned int *)(base + (uintptr_t)i * sizeof(uintptr_t));
        name_index = slot >> 16;
        resolved_index = slot & 0xffffu;
        if (name_index < 1u || name_index >= (unsigned int)length || resolved_index >= (unsigned int)resolved_length)
        {
            return 0;
        }
        if (*(unsigned char *)(tags + (uintptr_t)layout[9] + (uintptr_t)name_index) != 1)
        {
            return 0;
        }
        symbol = *(uintptr_t *)(base + (uintptr_t)name_index * sizeof(uintptr_t));
        for (j = 0; j < entry_count; ++j)
        {
            if (entries[j].symbol != symbol)
            {
                continue;
            }
            resolved_address = (uintptr_t *)(resolved + (uintptr_t)layout[11] + (uintptr_t)resolved_index * sizeof(uintptr_t));
            current = *(volatile uintptr_t *)resolved_address;
            if (current != 0 && current != entries[j].target_klass)
            {
                return 0;
            }
            /* Match HotSpot's required ordering: publish Klass before Class tag. */
            SPORE_RELEASE_PTR(resolved_address, entries[j].target_klass);
            SPORE_RELEASE_BYTE(tag_address, 7);
            if (*(volatile uintptr_t *)resolved_address != entries[j].target_klass
                || *(volatile unsigned char *)tag_address != 7)
            {
                return 0;
            }
            entries[j].seen_after = 1;
            break;
        }
    }

    /* Confirm all snapshotted hidden entries that appeared in the pre-retransform CP were repaired. */
    for (j = 0; j < entry_count; ++j)
    {
        if (!entries[j].seen_after)
        {
            return 0;
        }
    }
    return 1;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_hiddenClassRepairVersion0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return sizeof(uintptr_t) == 8 ? 2 : 0;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformHiddenClass0
  (JNIEnv *env, jclass owner, jclass target, jlong klass_address, jlongArray metadata)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);
    jlong layout[14];
    uintptr_t klass = (uintptr_t)klass_address;
    jvmtiError error;
    int i;
    SporeHiddenCpEntry stack_entries[64];
    SporeHiddenCpEntry *entries = stack_entries;
    int entry_count = 0;
    int entry_capacity = 64;
    unsigned long before_cb;
    int repaired;

    (void)owner;
    if (env == 0 || fn == 0 || jvmti == 0 || target == 0 || metadata == 0 || sizeof(uintptr_t) != 8) return -2;
    if (fn->GetArrayLength(env, metadata) != 14 || !spore_valid_pointer(klass)) return -2;
    fn->GetLongArrayRegion(env, metadata, 0, 14, layout);
    if (fn->ExceptionCheck(env)) return -2;
    for (i = 0; i < 14; ++i)
    {
        if (layout[i] < 0 || layout[i] > 8192) return -2;
    }
    /* Dynamic structural sanity checks (no hardcoded 16/164 offsets; works across +/-UseCompressedOops). */
    if (layout[0] < 8 || layout[0] > 256 || (layout[0] & 7) != 0
        || layout[1] < 8 || layout[1] > 1024 || (layout[1] & 3) != 0
        || layout[8] < 48 || (layout[8] & 7) != 0
        || layout[9] > 64 || layout[10] > 64 || layout[11] > 64)
    {
        return -2;
    }
    if ((*(unsigned int *)(klass + (uintptr_t)layout[1]) & (SPORE_JVM_ACC_HIDDEN | SPORE_JVM_ACC_BEING_REDEFINED)) != 0u)
    {
        return -2;
    }

    if (!spore_collect_hidden_cp_entries(klass, layout, &entries, &entry_count, &entry_capacity, stack_entries))
    {
        if (entries != stack_entries)
        {
            free(entries);
        }
        return -2;
    }

    {
        int cfp_tok = spore_cfp_bypass_enter_all();
        before_cb = g_tls_cflh_callbacks;
        error = (*jvmti)->RetransformClasses(jvmti, 1, &target);
        if (error == JVMTI_ERROR_NONE
            && __atomic_load_n(&g_transformer_owner, __ATOMIC_ACQUIRE) != 0
            && g_tls_cflh_callbacks == before_cb)
        {
            reassert_cflh_notification(jvmti);
            error = (*jvmti)->RetransformClasses(jvmti, 1, &target);
        }
        spore_cfp_bypass_leave(cfp_tok);
    }
    if (error != JVMTI_ERROR_NONE)
    {
        if (entries != stack_entries)
        {
            free(entries);
        }
        return error;
    }

    /* No JNI call or Java transition between successful submission and repair. */
    repaired = spore_repair_hidden_cp_entries(klass, layout, entries, entry_count);
    if (entries != stack_entries)
    {
        free(entries);
    }
    if (!repaired)
    {
        return -3;
    }
    return JVMTI_ERROR_NONE;
}

JNIEXPORT jstring JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_getJvmtiErrorName0
  (JNIEnv *env, jclass owner, jint error_code)
{
    jvmtiEnv *jvmti = get_jvmti(env);
    const struct JNINativeInterface_ *fn = spore_jni_fn(env);
    char *name = 0;
    jvmtiError error;
    jstring result;

    (void)owner;

    if (env == 0 || fn == 0)
    {
        return 0;
    }
    if (error_code == -1)
    {
        return fn->NewStringUTF(env, "SPORE_JVMTI_UNAVAILABLE");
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
    result = fn->NewStringUTF(env, name);
    (*jvmti)->Deallocate(jvmti, (unsigned char *)name);
    return result;
}

/* ------------------------------------------------------------------------- */
/* VM_RedefineClasses Direct Bridge (Tier B -> Tier A -> Point 1)            */
/* ------------------------------------------------------------------------- */

static jmethodID resolve_vm_redefine_callback_mid(JNIEnv *env,
                                                  const struct JNINativeInterface_ *fn,
                                                  jobject callback_obj)
{
    jclass cls;
    jmethodID mid;
    if (env == 0 || fn == 0 || callback_obj == 0)
    {
        return 0;
    }
    cls = fn->GetObjectClass(env, callback_obj);
    if (cls == 0)
    {
        if (fn->ExceptionCheck(env)) fn->ExceptionClear(env);
        return 0;
    }
    mid = fn->GetMethodID(env, cls, "transformForVmRedefine", "(Ljava/lang/Class;[B)[B");
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        mid = 0;
    }
    fn->DeleteLocalRef(env, cls);
    return mid;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_initVmRedefineBridge0
  (JNIEnv *env, jclass owner, jlong current_thread_eetop)
{
    (void)owner;
    if (env != 0)
    {
        capture_orig_jni_snapshot(env);
    }
    return (jint)spore_vm_redefine_init(env, current_thread_eetop);
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_vmRedefineTier0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jint)spore_vm_redefine_tier();
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_vmRedefineLastUsedTier0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jint)spore_vm_redefine_last_used_tier();
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isVmRedefineDoitHooked0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return spore_vm_redefine_is_doit_hooked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformViaVmRedefine0
  (JNIEnv *env, jclass owner, jobjectArray class_array, jobject callback_obj, jint max_tier)
{
    const struct JNINativeInterface_ *fn;
    jmethodID callback_mid;
    jvmtiEnv *fallback_jvmti = 0;
    int ready_tier;

    (void)owner;
    if (env == 0 || class_array == 0 || callback_obj == 0)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    capture_orig_jni_snapshot(env);
    fn = spore_jni_fn(env);
    if (fn == 0)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    ready_tier = spore_vm_redefine_tier();
    if (ready_tier <= SPORE_VM_REDEF_TIER_NONE)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    callback_mid = resolve_vm_redefine_callback_mid(env, fn, callback_obj);
    if (callback_mid == 0)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    /* Zero-JVMTI discipline: only open/touch jvmtiEnv if Point 1 fallback is needed or explicitly requested. */
    if (ready_tier < SPORE_VM_REDEF_TIER_A || max_tier == SPORE_VM_REDEF_TIER_POINT1)
    {
        fallback_jvmti = get_jvmti(env);
        if (fallback_jvmti != 0)
        {
            add_jvmti_capabilities(fallback_jvmti);
        }
    }
    return spore_vm_redefine_batch(env, fn, fallback_jvmti, class_array, callback_obj, callback_mid, max_tier);
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_retransformHiddenClassViaVmRedefine0
  (JNIEnv *env, jclass owner, jclass target, jlong klass_address, jlongArray metadata, jobject callback_obj, jint max_tier)
{
    const struct JNINativeInterface_ *fn;
    jmethodID callback_mid;
    jvmtiEnv *fallback_jvmti = 0;
    jlong layout[14];
    uintptr_t klass = (uintptr_t)klass_address;
    int i;
    int ready_tier;
    unsigned char *transformed_bytes = 0;
    jint transformed_len = 0;
    int changed = 0;
    int capture_tier = SPORE_VM_REDEF_TIER_NONE;
    jint capture_rc;
    SporeHiddenCpEntry stack_entries[64];
    SporeHiddenCpEntry *entries = stack_entries;
    int entry_count = 0;
    int entry_capacity = 64;
    jint apply_rc;
    int repaired;

    (void)owner;
    if (env == 0 || target == 0 || metadata == 0 || callback_obj == 0 || sizeof(uintptr_t) != 8)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    capture_orig_jni_snapshot(env);
    fn = spore_jni_fn(env);
    if (fn == 0)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    ready_tier = spore_vm_redefine_tier();
    if (ready_tier <= SPORE_VM_REDEF_TIER_NONE)
    {
        return SPORE_VM_REDEF_ERR_UNAVAILABLE;
    }
    if (fn->GetArrayLength(env, metadata) != 14 || !spore_valid_pointer(klass))
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    fn->GetLongArrayRegion(env, metadata, 0, 14, layout);
    if (fn->ExceptionCheck(env))
    {
        fn->ExceptionClear(env);
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    for (i = 0; i < 14; ++i)
    {
        if (layout[i] < 0 || layout[i] > 8192) return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    if (layout[0] < 8 || layout[0] > 256 || (layout[0] & 7) != 0
        || layout[1] < 8 || layout[1] > 1024 || (layout[1] & 3) != 0
        || layout[8] < 48 || (layout[8] & 7) != 0
        || layout[9] > 64 || layout[10] > 64 || layout[11] > 64)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    if ((*(unsigned int *)(klass + (uintptr_t)layout[1]) & (SPORE_JVM_ACC_HIDDEN | SPORE_JVM_ACC_BEING_REDEFINED)) != 0u)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }

    callback_mid = resolve_vm_redefine_callback_mid(env, fn, callback_obj);
    if (callback_mid == 0)
    {
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }
    if (ready_tier < SPORE_VM_REDEF_TIER_A || max_tier == SPORE_VM_REDEF_TIER_POINT1)
    {
        fallback_jvmti = get_jvmti(env);
        if (fallback_jvmti != 0)
        {
            add_jvmti_capabilities(fallback_jvmti);
        }
    }

    /* Phase 1 + Phase 2: capture reconstituted bytes and transform in Java. */
    capture_rc = spore_vm_redefine_capture_and_transform_single(
        env, fn, fallback_jvmti, target, callback_obj, callback_mid, max_tier,
        &transformed_bytes, &transformed_len, &changed, &capture_tier);
    if (capture_rc != JVMTI_ERROR_NONE)
    {
        if (transformed_bytes != 0) free(transformed_bytes);
        return capture_rc;
    }
    if (!changed || transformed_bytes == 0 || transformed_len <= 0)
    {
        if (transformed_bytes != 0) free(transformed_bytes);
        return JVMTI_ERROR_NONE;
    }

    /* Atomic hidden-class CP snapshot -> Phase 3 apply -> immediate CP repair (ZERO JNI between!). */
    if (!spore_collect_hidden_cp_entries(klass, layout, &entries, &entry_count, &entry_capacity, stack_entries))
    {
        free(transformed_bytes);
        if (entries != stack_entries) free(entries);
        return SPORE_VM_REDEF_ERR_INVALID_ARGS;
    }

    apply_rc = spore_vm_redefine_apply_single(
        env, fallback_jvmti, target, transformed_bytes, transformed_len, max_tier);
    free(transformed_bytes);
    if (apply_rc != JVMTI_ERROR_NONE)
    {
        if (entries != stack_entries) free(entries);
        return apply_rc;
    }

    repaired = spore_repair_hidden_cp_entries(klass, layout, entries, entry_count);
    if (entries != stack_entries) free(entries);
    if (!repaired)
    {
        return SPORE_VM_REDEF_ERR_REPAIR_FAILED;
    }
    return JVMTI_ERROR_NONE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_installClassFileParserBypass0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return spore_cfp_bypass_init() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isClassFileParserBypassReady0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return spore_cfp_bypass_is_ready() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_isClassFileParserHooked0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return spore_cfp_bypass_is_parser_hooked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_enterClassFileParserBypassHash0
  (JNIEnv *env, jclass owner, jint expected_len, jlong expected_hash)
{
    (void)env;
    (void)owner;
    if (expected_len < 16)
    {
        return 0;
    }
    return (jint)spore_cfp_bypass_enter_hash((uint32_t)expected_len, (uint64_t)expected_hash);
}

JNIEXPORT jint JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_enterClassFileParserBypassAll0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jint)spore_cfp_bypass_enter_all();
}

JNIEXPORT void JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_leaveClassFileParserBypass0
  (JNIEnv *env, jclass owner, jint token)
{
    (void)env;
    (void)owner;
    spore_cfp_bypass_leave((int)token);
}

JNIEXPORT jlong JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_classFileParserBypassHitCount0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jlong)spore_cfp_bypass_hit_count();
}

JNIEXPORT jlong JNICALL Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_classFileParserBypassPassthroughCount0
  (JNIEnv *env, jclass owner)
{
    (void)env;
    (void)owner;
    return (jlong)spore_cfp_bypass_passthrough_count();
}
