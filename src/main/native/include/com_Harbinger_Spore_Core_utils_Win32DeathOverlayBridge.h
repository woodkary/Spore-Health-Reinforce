/* Header for class com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge */
#include <jni.h>

#ifndef _Included_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge
#define _Included_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge
#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_isNativeOverlayAvailable0
  (JNIEnv *, jclass);

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_armPermanentDeathOverlay0
  (JNIEnv *, jclass, jlong, jint, jint, jboolean, jstring, jstring, jstring, jstring, jstring, jstring, jintArray, jint, jint);

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_isPermanentDeathArmed0
  (JNIEnv *, jclass);

JNIEXPORT jlong JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_getOverlayHwnd0
  (JNIEnv *, jclass);

JNIEXPORT jint JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_getOverlayStateSnapshot0
  (JNIEnv *, jclass, jintArray);

#ifdef __cplusplus
}
#endif
#endif
