// JNI 桥：类 com.lsfg.android.session.FrayxelNative（由 lsfg-android 宿主接入 Frayxel 实时插帧）。
#include "frayxel_pipeline.h"
#include <stdint.h>

JavaVM* g_fx_jvm = nullptr;

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_fx_jvm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeProbe(JNIEnv*, jclass) {
    return fx_probe_supported() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeCreate(JNIEnv*, jclass) {
    FxPipeline* p = fx_pipeline_new();
    return (jlong)(intptr_t)p;
}

JNIEXPORT void JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeDestroy(JNIEnv*, jclass,
                                                                    jlong handle) {
    fx_pipeline_free(reinterpret_cast<FxPipeline*>((intptr_t)handle));
}

JNIEXPORT jobject JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeConfigure(
    JNIEnv* env, jclass, jlong handle, jobject output_surface, jint width, jint height,
    jobject failure_callback) {
    return fx_pipeline_configure(reinterpret_cast<FxPipeline*>((intptr_t)handle), env,
                                 output_surface, width, height, failure_callback);
}

JNIEXPORT void JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeReleaseSurface(JNIEnv*, jclass,
                                                                            jlong handle) {
    fx_pipeline_release(reinterpret_cast<FxPipeline*>((intptr_t)handle));
}

JNIEXPORT void JNICALL
Java_com_lsfg_android_session_FrayxelNative_nativeSetConfig(
    JNIEnv*, jclass, jboolean enabled, jint multiplier, jint mode, jfloat refresh_hz) {
    fx_config_set(enabled == JNI_TRUE, (int)multiplier, (int)mode, (float)refresh_hz);
}

}  // extern "C"
