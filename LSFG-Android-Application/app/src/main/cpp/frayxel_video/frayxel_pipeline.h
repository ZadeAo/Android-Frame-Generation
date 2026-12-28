// Frayxel 视频帧生成管线（Android）：采集 mpv 渲染到 ImageReader 的输出帧，
// 用 Frayxel Vulkan 实时接口插帧，再以独立 Vulkan 交换链呈现到 Flutter 纹理的 Surface。
#pragma once
#include <jni.h>
#include <stdbool.h>

struct FxPipeline;

// 全局配置（由 Dart/MethodChannel 写入，渲染线程逐帧读取）。
// mode: 0 标准，1 平衡，2 性能。
void fx_config_set(bool enabled, int multiplier, int mode, float refresh_hz);

// 探测当前设备是否具备 Vulkan 1.1 + Frayxel 所需能力（结果缓存）。
bool fx_probe_supported();

FxPipeline* fx_pipeline_new();
void fx_pipeline_free(FxPipeline* p);

// 绑定输出 Surface 与尺寸，创建/重建交换链与输入 ImageReader。
// [failure_callback] 为 Java Runnable：渲染线程遇到不可恢复的采集/呈现失败时回调一次，
// 由 Java 侧回退到原有直连输出。
// 返回 mpv 应渲染到的输入 Surface（局部引用，失败返回 nullptr）。
jobject fx_pipeline_configure(FxPipeline* p, JNIEnv* env, jobject output_surface,
                              int width, int height, jobject failure_callback);

// 输出 Surface 失效时调用：停止线程并释放尺寸相关资源。
void fx_pipeline_release(FxPipeline* p);
