#include "frayxel_pipeline.h"
#include "vk_loader.h"
#include "frayxel_rt_vk.h"
#include "present_spv.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "FrayxelVideo"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" int frayxel_vk_host_bind(VkDevice dev, VkInstance instance,
                                    PFN_vkGetInstanceProcAddr gipa,
                                    PFN_vkGetDeviceProcAddr gdpa);
extern JavaVM* g_fx_jvm;

namespace {

constexpr int kCapCount = 3;
constexpr int kOutCount = 5;
constexpr int kDescCount = kCapCount + kOutCount;
constexpr int kAcquireSemCount = 4;

std::atomic<bool> g_enabled{false};
std::atomic<int> g_mult{2};
std::atomic<int> g_mode{0};
std::atomic<float> g_refresh{60.f};

using FnReaderNewWithUsage = media_status_t (*)(int32_t, int32_t, int32_t, uint64_t,
                                                int32_t, AImageReader**);
using FnReaderSetImageListener = media_status_t (*)(AImageReader*,
                                                    AImageReader_ImageListener*);
using FnReaderGetWindow = media_status_t (*)(AImageReader*, ANativeWindow**);
using FnReaderAcquireLatest = media_status_t (*)(AImageReader*, AImage**);
using FnReaderAcquireNext = media_status_t (*)(AImageReader*, AImage**);
using FnReaderDelete = void (*)(AImageReader*);
using FnImageGetHardwareBuffer = media_status_t (*)(const AImage*, AHardwareBuffer**);
using FnImageGetSize = media_status_t (*)(const AImage*, int32_t*);
using FnImageGetTimestamp = media_status_t (*)(const AImage*, int64_t*);
using FnImageDelete = void (*)(AImage*);
using FnAhbGetId = int (*)(const AHardwareBuffer*, uint64_t*);
using FnWindowFromSurface = ANativeWindow* (*)(JNIEnv*, jobject);
using FnWindowRelease = void (*)(ANativeWindow*);
using FnWindowToSurface = jobject (*)(JNIEnv*, ANativeWindow*);

struct AndroidApi {
    FnReaderNewWithUsage newWithUsage = nullptr;
    FnReaderSetImageListener setImageListener = nullptr;
    FnReaderGetWindow getWindow = nullptr;
    FnReaderAcquireLatest acquireLatestImage = nullptr;
    FnReaderAcquireNext acquireNextImage = nullptr;
    FnReaderDelete deleteReader = nullptr;
    FnImageGetHardwareBuffer getHardwareBuffer = nullptr;
    FnImageGetSize getWidth = nullptr;
    FnImageGetSize getHeight = nullptr;
    FnImageGetTimestamp getTimestamp = nullptr;
    FnImageDelete deleteImage = nullptr;
    FnAhbGetId ahbGetId = nullptr;
    FnWindowFromSurface windowFromSurface = nullptr;
    FnWindowRelease windowRelease = nullptr;
    FnWindowToSurface windowToSurface = nullptr;
    bool ok = false;
};

const AndroidApi& android_api() {
    static AndroidApi api;
    static std::once_flag once;
    std::call_once(once, [] {
        void* md = dlopen("libmediandk.so", RTLD_NOW | RTLD_LOCAL);
        void* an = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!md || !an) {
            LOGE("dlopen libmediandk/libandroid failed");
            return;
        }
        auto load = [](void* h, const char* n) -> void* { return dlsym(h, n); };
        api.newWithUsage =
            reinterpret_cast<FnReaderNewWithUsage>(load(md, "AImageReader_newWithUsage"));
        api.setImageListener = reinterpret_cast<FnReaderSetImageListener>(
            load(md, "AImageReader_setImageListener"));
        api.getWindow =
            reinterpret_cast<FnReaderGetWindow>(load(md, "AImageReader_getWindow"));
        api.acquireLatestImage = reinterpret_cast<FnReaderAcquireLatest>(
            load(md, "AImageReader_acquireLatestImage"));
        api.acquireNextImage = reinterpret_cast<FnReaderAcquireNext>(
            load(md, "AImageReader_acquireNextImage"));
        api.deleteReader =
            reinterpret_cast<FnReaderDelete>(load(md, "AImageReader_delete"));
        api.getHardwareBuffer = reinterpret_cast<FnImageGetHardwareBuffer>(
            load(md, "AImage_getHardwareBuffer"));
        api.getWidth = reinterpret_cast<FnImageGetSize>(load(md, "AImage_getWidth"));
        api.getHeight = reinterpret_cast<FnImageGetSize>(load(md, "AImage_getHeight"));
        api.getTimestamp = reinterpret_cast<FnImageGetTimestamp>(
            load(md, "AImage_getTimestamp"));
        api.deleteImage = reinterpret_cast<FnImageDelete>(load(md, "AImage_delete"));
        // AHardwareBuffer_getId is API 31+; optional, pointer fallback below.
        api.ahbGetId = reinterpret_cast<FnAhbGetId>(load(an, "AHardwareBuffer_getId"));
        api.windowFromSurface =
            reinterpret_cast<FnWindowFromSurface>(load(an, "ANativeWindow_fromSurface"));
        api.windowRelease =
            reinterpret_cast<FnWindowRelease>(load(an, "ANativeWindow_release"));
        api.windowToSurface =
            reinterpret_cast<FnWindowToSurface>(load(an, "ANativeWindow_toSurface"));
        api.ok = api.newWithUsage && api.setImageListener && api.getWindow &&
                 api.acquireNextImage && api.deleteReader && api.getHardwareBuffer &&
                 api.getWidth && api.getHeight && api.deleteImage &&
                 api.windowFromSurface && api.windowRelease && api.windowToSurface;
        if (!api.ok) LOGE("libmediandk/libandroid lacks required symbols (API < 26?)");
    });
    return api;
}

uint64_t mono_ns() {
    using namespace std::chrono;
    return (uint64_t)duration_cast<nanoseconds>(steady_clock::now().time_since_epoch())
        .count();
}

bool sleep_until_ns(uint64_t deadline, const std::atomic<bool>& running) {
    for (;;) {
        if (!running.load(std::memory_order_relaxed)) return false;
        uint64_t now = mono_ns();
        if (now >= deadline) return true;
        uint64_t diff = deadline - now;
        if (diff > 2000000ull) diff = 2000000ull;
        std::this_thread::sleep_for(std::chrono::nanoseconds(diff));
    }
}

JNIEnv* fx_attach_env(bool& attached) {
    attached = false;
    if (!g_fx_jvm) return nullptr;
    JNIEnv* env = nullptr;
    jint rc = g_fx_jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if (g_fx_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        attached = true;
    } else if (rc != JNI_OK) {
        return nullptr;
    }
    return env;
}

void fx_delete_global_ref(jobject& ref) {
    if (!ref) return;
    bool attached = false;
    JNIEnv* env = fx_attach_env(attached);
    if (env) env->DeleteGlobalRef(ref);
    if (attached && g_fx_jvm) g_fx_jvm->DetachCurrentThread();
    ref = nullptr;
}

bool is_srgb_format(VkFormat f) {
    return f == VK_FORMAT_R8G8B8A8_SRGB || f == VK_FORMAT_B8G8R8A8_SRGB ||
           f == VK_FORMAT_A8B8G8R8_SRGB_PACK32;
}

// Cheap 32x48 pixel-grid hash used to drop duplicate virtual-display compositions.
// A virtual display can compose at its own refresh cadence while the target app renders
// slower (or presents identical buffers); feeding those duplicates to Frayxel makes the
// measured frame interval and generated-frame count wrong. Mirrors the LSFG path's
// duplicate filter. Returns 0 when the buffer cannot be CPU-locked (dedupe disabled).
uint32_t hash_ahb(AHardwareBuffer* ahb, bool& lockOk) {
    lockOk = false;
    if (!ahb) return 0;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(ahb, &desc);
    if (desc.width == 0 || desc.height == 0) return 0;
    void* ptr = nullptr;
    if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &ptr) != 0 ||
        !ptr) {
        return 0;
    }
    lockOk = true;
    const uint8_t* base = static_cast<const uint8_t*>(ptr);
    constexpr int kGridW = 32, kGridH = 48;
    uint32_t hash = 2166136261u;
    for (int sy = 0; sy < kGridH; ++sy) {
        const uint32_t y = kGridH > 1 ? (uint32_t)sy * (desc.height - 1) / (kGridH - 1) : 0;
        const uint8_t* row = base + (size_t)y * desc.stride * 4;
        for (int sx = 0; sx < kGridW; ++sx) {
            const uint32_t x = kGridW > 1 ? (uint32_t)sx * (desc.width - 1) / (kGridW - 1) : 0;
            const uint8_t* p = row + (size_t)x * 4;
            const uint32_t v = (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16);
            hash ^= v;
            hash *= 16777619u;
        }
    }
    AHardwareBuffer_unlock(ahb, nullptr);
    return hash ? hash : 1u;
}

uint64_t ahb_cache_key(AHardwareBuffer* ahb) {
    const auto& aa = android_api();
    if (aa.ahbGetId && ahb) {
        uint64_t id = 0;
        if (aa.ahbGetId(ahb, &id) == 0 && id != 0) return id;
    }
    return reinterpret_cast<uint64_t>(ahb);
}

}  // namespace

struct FxPipeline {
    // Vulkan 基础
    VkFuncs vk;
    VkInstance instance = VK_NULL_HANDLE;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    VkDevice dev = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t qf = 0;
    ANativeWindow* out_window = nullptr;
    int width = 0;
    int height = 0;
    bool configured = false;

    // 交换链与呈现
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkFormat sc_format = VK_FORMAT_UNDEFINED;
    bool sc_srgb = false;
    VkExtent2D sc_extent{0, 0};
    std::vector<VkImage> sc_images;
    std::vector<VkImageView> sc_views;
    std::vector<VkFramebuffer> framebuffers;
    VkRenderPass render_pass = VK_NULL_HANDLE;
    VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
    VkPipelineLayout pl = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkDescriptorPool desc_pool = VK_NULL_HANDLE;
    VkDescriptorSet desc_sets[kDescCount]{};
    VkSampler sampler = VK_NULL_HANDLE;
    VkSemaphore sem_acquire[kAcquireSemCount]{};
    std::vector<VkSemaphore> sem_present;
    int acquire_idx = 0;

    // 内部图像
    VkImage cap_img[kCapCount]{};
    VkDeviceMemory cap_mem[kCapCount]{};
    VkImageView cap_view[kCapCount]{};
    VkImage out_img[kOutCount]{};
    VkDeviceMemory out_mem[kOutCount]{};
    VkImageView out_view[kOutCount]{};

    // 命令
    VkCommandPool cmd_pool = VK_NULL_HANDLE;
    VkCommandBuffer cap_cmd = VK_NULL_HANDLE;
    VkCommandBuffer present_cmd = VK_NULL_HANDLE;
    VkFence cap_fence = VK_NULL_HANDLE;

    // 输入采集
    AImageReader* reader = nullptr;
    ANativeWindow* in_window = nullptr;
    // 重建时旧 ImageReader 延迟到新管线收到第一帧（说明 mpv 已切到新 wid）或超时后再删，
    // 避免 mpv 在 Dart 异步切 wid 的窗口内仍向已销毁的窗口出帧。
    AImageReader* retired_reader = nullptr;
    uint64_t retired_at = 0;
    AImageReader_ImageListener listener_{};
    std::mutex image_mu;
    std::condition_variable image_cv;
    int images_ready = 0;

    // 线程
    std::mutex control_mu;
    std::thread thread;
    std::atomic<bool> running{false};

    // Frayxel
    bool fx_api_ready = false;
    FxRtApiVk fx_api{};
    uint32_t fx_caps_flags = 0;
    FxRtStreamVk* fx_stream = nullptr;
    int fx_stream_req_mode = -1;
    int fx_stream_w = 0;
    int fx_stream_h = 0;
    bool fx_failed = false;
    int fx_fail_w = 0;
    int fx_fail_h = 0;
    int fx_fail_mode = -1;
    int fx_err_logs = 0;
    uint64_t fx_last_ts = 0;
    uint32_t last_frame_hash = 0;
    bool dedupe_warned = false;

    // AHardwareBuffer -> VkImage 导入缓存：ImageReader 只循环复用少量 buffer，
    // 缓存后无需每帧 vkCreateImage/AllocateMemory/DestroyImage。
    struct ImportedAhb {
        uint64_t key = 0;
        int32_t width = 0;
        int32_t height = 0;
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory mem = VK_NULL_HANDLE;
        VkFormat format = VK_FORMAT_UNDEFINED;
        uint64_t lastUse = 0;
        AHardwareBuffer* ahb = nullptr;  // cache owns one AHardwareBuffer reference
    };
    static constexpr size_t kImportCacheCap = 10;
    std::vector<ImportedAhb> import_cache;
    uint64_t import_tick = 0;

    // Java 侧失败回调：渲染线程无法继续采集/呈现时通知 Java 回退直连输出
    jobject failure_cb = nullptr;
    bool failure_notified = false;
    std::mutex cb_mu;

    ~FxPipeline() { release_resources(); }

    uint32_t find_mem_type(uint32_t bits, VkMemoryPropertyFlags need) const {
        VkPhysicalDeviceMemoryProperties mp{};
        vk.GetPhysicalDeviceMemoryProperties(pd, &mp);
        for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
            if ((bits & (1u << i)) &&
                (mp.memoryTypes[i].propertyFlags & need) == need)
                return i;
        }
        return UINT32_MAX;
    }

    uint32_t find_mem_type_any(uint32_t bits) const {
        VkPhysicalDeviceMemoryProperties mp{};
        vk.GetPhysicalDeviceMemoryProperties(pd, &mp);
        uint32_t fallback = UINT32_MAX;
        for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
            if (!(bits & (1u << i))) continue;
            if (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                return i;
            if (fallback == UINT32_MAX) fallback = i;
        }
        return fallback;
    }

    bool create_image(uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags usage,
                      VkImage& img, VkDeviceMemory& mem, VkImageView* view) {
        VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = fmt;
        ci.extent = {w, h, 1};
        ci.mipLevels = 1;
        ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = usage;
        ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vk.CreateImage(dev, &ci, nullptr, &img) != VK_SUCCESS) return false;
        VkMemoryRequirements mr{};
        vk.GetImageMemoryRequirements(dev, img, &mr);
        uint32_t type = find_mem_type(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (type == UINT32_MAX) return false;
        VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        ai.allocationSize = mr.size;
        ai.memoryTypeIndex = type;
        if (vk.AllocateMemory(dev, &ai, nullptr, &mem) != VK_SUCCESS) return false;
        if (vk.BindImageMemory(dev, img, mem, 0) != VK_SUCCESS) return false;
        if (view) {
            VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
            vi.image = img;
            vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
            vi.format = fmt;
            vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            if (vk.CreateImageView(dev, &vi, nullptr, view) != VK_SUCCESS) return false;
        }
        return true;
    }

    void destroy_image(VkImage& img, VkDeviceMemory& mem, VkImageView& view) {
        if (view) {
            vk.DestroyImageView(dev, view, nullptr);
            view = VK_NULL_HANDLE;
        }
        if (img) {
            vk.DestroyImage(dev, img, nullptr);
            img = VK_NULL_HANDLE;
        }
        if (mem) {
            vk.FreeMemory(dev, mem, nullptr);
            mem = VK_NULL_HANDLE;
        }
    }

    void image_barrier(VkCommandBuffer cb, VkImage image, VkImageLayout oldL,
                       VkImageLayout newL, VkPipelineStageFlags srcStage,
                       VkAccessFlags srcAccess, VkPipelineStageFlags dstStage,
                       VkAccessFlags dstAccess) {
        VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.srcAccessMask = srcAccess;
        b.dstAccessMask = dstAccess;
        b.oldLayout = oldL;
        b.newLayout = newL;
        b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.image = image;
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        vk.CmdPipelineBarrier(cb, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &b);
    }

    bool init_vulkan(ANativeWindow* outWin) {
        out_window = outWin;
        if (!vk_funcs_load(vk)) {
            LOGE("load libvulkan failed");
            return false;
        }
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
        app.pApplicationName = "moumiao-frayxel";
        app.applicationVersion = 1;
        app.pEngineName = "moumiao";
        app.engineVersion = 1;
        app.apiVersion = vk.api_version;
        const char* instExts[] = {VK_KHR_SURFACE_EXTENSION_NAME,
                                  VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
        VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        ici.pApplicationInfo = &app;
        ici.enabledExtensionCount = 2;
        ici.ppEnabledExtensionNames = instExts;
        if (vk.CreateInstance(&ici, nullptr, &instance) != VK_SUCCESS) {
            LOGE("vkCreateInstance failed");
            return false;
        }
        if (!vk_funcs_load_instance(vk, instance)) {
            LOGE("load instance functions failed");
            return false;
        }
        if (out_window) {
            if (!vk.CreateAndroidSurfaceKHR) {
                LOGE("vkCreateAndroidSurfaceKHR unavailable");
                return false;
            }
            VkAndroidSurfaceCreateInfoKHR sci{
                VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
            sci.window = out_window;
            if (vk.CreateAndroidSurfaceKHR(instance, &sci, nullptr, &surface) != VK_SUCCESS) {
                LOGE("vkCreateAndroidSurfaceKHR failed");
                return false;
            }
        }
        if (!pick_and_create_device(out_window != nullptr)) return false;
        if (!vk_funcs_load_device_ext(vk, dev)) {
            LOGE("load device extension functions failed");
            return false;
        }
        VkCommandPoolCreateInfo cpci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        cpci.queueFamilyIndex = qf;
        if (vk.CreateCommandPool(dev, &cpci, nullptr, &cmd_pool) != VK_SUCCESS) {
            LOGE("vkCreateCommandPool failed");
            return false;
        }
        VkCommandBufferAllocateInfo cbai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        cbai.commandPool = cmd_pool;
        cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cbai.commandBufferCount = 1;
        if (vk.AllocateCommandBuffers(dev, &cbai, &cap_cmd) != VK_SUCCESS) return false;
        if (vk.AllocateCommandBuffers(dev, &cbai, &present_cmd) != VK_SUCCESS) return false;
        VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        if (vk.CreateFence(dev, &fci, nullptr, &cap_fence) != VK_SUCCESS) return false;
        return true;
    }

    bool pick_and_create_device(bool require_present) {
        uint32_t count = 0;
        if (vk.EnumeratePhysicalDevices(instance, &count, nullptr) != VK_SUCCESS || !count)
            return false;
        std::vector<VkPhysicalDevice> pds(count);
        vk.EnumeratePhysicalDevices(instance, &count, pds.data());
        VkPhysicalDevice chosenPd = VK_NULL_HANDLE;
        uint32_t chosenQf = 0;
        bool chosenUse12 = false;
        bool chosenF16Ext = false;
        for (VkPhysicalDevice cand : pds) {
            VkPhysicalDeviceProperties props{};
            vk.GetPhysicalDeviceProperties(cand, &props);
            if (props.apiVersion < VK_API_VERSION_1_1) continue;
            uint32_t ec = 0;
            if (vk.EnumerateDeviceExtensionProperties(cand, nullptr, &ec, nullptr) != VK_SUCCESS)
                continue;
            std::vector<VkExtensionProperties> exts(ec);
            if (vk.EnumerateDeviceExtensionProperties(cand, nullptr, &ec, exts.data()) !=
                VK_SUCCESS)
                continue;
            bool hasSwap = false, hasAhb = false, hasF16Ext = false;
            for (const auto& e : exts) {
                if (!strcmp(e.extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME)) hasSwap = true;
                if (!strcmp(e.extensionName,
                            VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME))
                    hasAhb = true;
                if (!strcmp(e.extensionName, VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME))
                    hasF16Ext = true;
            }
            if (!hasSwap || !hasAhb) continue;
            uint32_t qc = 0;
            vk.GetPhysicalDeviceQueueFamilyProperties(cand, &qc, nullptr);
            if (!qc) continue;
            std::vector<VkQueueFamilyProperties> qfs(qc);
            vk.GetPhysicalDeviceQueueFamilyProperties(cand, &qc, qfs.data());
            uint32_t family = UINT32_MAX;
            for (uint32_t i = 0; i < qc; ++i) {
                const auto flags = qfs[i].queueFlags;
                if ((flags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) !=
                    (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT))
                    continue;
                if (require_present) {
                    VkBool32 present = VK_FALSE;
                    if (vk.GetPhysicalDeviceSurfaceSupportKHR(cand, i, surface, &present) !=
                            VK_SUCCESS ||
                        !present)
                        continue;
                }
                family = i;
                break;
            }
            if (family == UINT32_MAX) continue;

            VkPhysicalDeviceFeatures2 f2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
            VkPhysicalDeviceVulkan12Features f12{
                VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
            VkPhysicalDeviceShaderFloat16Int8Features f16{
                VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
            bool use12 = props.apiVersion >= VK_API_VERSION_1_2 &&
                         vk.api_version >= VK_API_VERSION_1_2;
            if (use12) {
                f2.pNext = &f12;
            } else if (hasF16Ext) {
                f2.pNext = &f16;
            }
            vk.GetPhysicalDeviceFeatures2(cand, &f2);
            VkBool32 f16ok = use12 ? f12.shaderFloat16
                                   : (hasF16Ext ? f16.shaderFloat16 : VK_FALSE);
            if (!f2.features.shaderStorageImageWriteWithoutFormat ||
                !f2.features.shaderStorageImageExtendedFormats || !f16ok) {
                LOGW("device lacks Frayxel features (storageWrite=%d extFmt=%d f16=%d)",
                     f2.features.shaderStorageImageWriteWithoutFormat,
                     f2.features.shaderStorageImageExtendedFormats, f16ok);
                continue;
            }
            auto fmt_has = [&](VkFormat fmt, VkFormatFeatureFlags need) {
                VkFormatProperties fp{};
                vk.GetPhysicalDeviceFormatProperties(cand, fmt, &fp);
                return (fp.optimalTilingFeatures & need) == need;
            };
            const VkFormatFeatureFlags storageNeed =
                VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            const VkFormatFeatureFlags ioNeed =
                VK_FORMAT_FEATURE_TRANSFER_DST_BIT | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT |
                VK_FORMAT_FEATURE_BLIT_DST_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT |
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
            if (!fmt_has(VK_FORMAT_R8G8B8A8_UNORM, storageNeed) ||
                !fmt_has(VK_FORMAT_R16G16_SFLOAT, storageNeed) ||
                !fmt_has(VK_FORMAT_R16G16B16A16_SFLOAT, storageNeed)) {
                LOGW("device lacks storage image format support");
                continue;
            }
            if (!fmt_has(VK_FORMAT_R8G8B8A8_UNORM, ioNeed)) {
                LOGW("device lacks RGBA8 blit/transfer support");
                continue;
            }
            chosenPd = cand;
            chosenQf = family;
            chosenUse12 = use12;
            chosenF16Ext = !use12 && hasF16Ext;
            break;
        }
        if (!chosenPd) {
            LOGE("no suitable Vulkan device");
            return false;
        }
        const char* exts[3];
        uint32_t extCount = 0;
        exts[extCount++] = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
        exts[extCount++] =
            VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME;
        if (chosenF16Ext) exts[extCount++] = VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME;

        VkPhysicalDeviceVulkan12Features en12{
            VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
        VkPhysicalDeviceShaderFloat16Int8Features en16{
            VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
        VkPhysicalDeviceFeatures2 feat2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        feat2.features.shaderStorageImageWriteWithoutFormat = VK_TRUE;
        feat2.features.shaderStorageImageExtendedFormats = VK_TRUE;
        if (chosenUse12) {
            en12.shaderFloat16 = VK_TRUE;
            feat2.pNext = &en12;
        } else if (chosenF16Ext) {
            en16.shaderFloat16 = VK_TRUE;
            feat2.pNext = &en16;
        }
        float qprio = 1.0f;
        VkDeviceQueueCreateInfo qci{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
        qci.queueFamilyIndex = chosenQf;
        qci.queueCount = 1;
        qci.pQueuePriorities = &qprio;
        VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
        dci.pNext = &feat2;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;
        dci.enabledExtensionCount = extCount;
        dci.ppEnabledExtensionNames = exts;
        if (vk.CreateDevice(chosenPd, &dci, nullptr, &dev) != VK_SUCCESS) {
            LOGE("vkCreateDevice failed");
            return false;
        }
        pd = chosenPd;
        qf = chosenQf;
        vk.GetDeviceQueue(dev, qf, 0, &queue);
        return queue != VK_NULL_HANDLE;
    }

    bool bind_fx_host() {
        if (!dev || !instance || !vk.GetInstanceProcAddr) return false;
        return frayxel_vk_host_bind(dev, instance, vk.GetInstanceProcAddr,
                                    vk.GetDeviceProcAddr) != 0;
    }

    bool init_frayxel() {
        if (!bind_fx_host()) {
            LOGW("Frayxel host bind failed");
            return false;
        }
        FxRtApiVk api{};
        api.structSize = sizeof(api);
        int rc = fxGetRealtimeApiVulkan(FXRT_ABI_V2, &api);
        if (rc != FXRT_OK || !api.getCaps || !api.create || !api.queryFormat ||
            !api.record || !api.submitted || !api.cancel || !api.retire ||
            !api.destroy || !api.lastError) {
            LOGW("Frayxel realtime API unavailable (rc=%d)", rc);
            return false;
        }
        FxRtCaps caps{};
        caps.structSize = sizeof(caps);
        rc = api.getCaps(pd, dev, qf, &caps);
        if (rc != FXRT_OK || !(caps.flags & FXRT_CAP_FLOW) || caps.maxFlowMultiplier < 2) {
            LOGW("Frayxel caps unsupported (rc=%d flags=%#x maxMult=%u)", rc, caps.flags,
                 caps.maxFlowMultiplier);
            return false;
        }
        fx_api = api;
        fx_caps_flags = caps.flags;
        fx_api_ready = true;
        LOGI("Frayxel ready: flow up to x%u%s", caps.maxFlowMultiplier,
             (caps.flags & FXRT_CAP_BALANCED) ? ", balanced" : "");
        return true;
    }

    bool create_images() {
        for (int i = 0; i < kCapCount; ++i) {
            if (!create_image(width, height, VK_FORMAT_R8G8B8A8_UNORM,
                              VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                                  VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                                  VK_IMAGE_USAGE_SAMPLED_BIT,
                              cap_img[i], cap_mem[i], &cap_view[i]))
                return false;
        }
        for (int i = 0; i < kOutCount; ++i) {
            if (!create_image(width, height, VK_FORMAT_R8G8B8A8_UNORM,
                              VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                                  VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                              out_img[i], out_mem[i], &out_view[i]))
                return false;
        }
        return true;
    }

    bool setup_swapchain() {
        VkSurfaceCapabilitiesKHR caps{};
        if (vk.GetPhysicalDeviceSurfaceCapabilitiesKHR(pd, surface, &caps) != VK_SUCCESS)
            return false;
        uint32_t fc = 0;
        if (vk.GetPhysicalDeviceSurfaceFormatsKHR(pd, surface, &fc, nullptr) != VK_SUCCESS ||
            !fc)
            return false;
        std::vector<VkSurfaceFormatKHR> fmts(fc);
        if (vk.GetPhysicalDeviceSurfaceFormatsKHR(pd, surface, &fc, fmts.data()) != VK_SUCCESS)
            return false;
        auto score = [](VkFormat f) -> int {
            switch (f) {
                case VK_FORMAT_R8G8B8A8_UNORM:
                    return 100;
                case VK_FORMAT_B8G8R8A8_UNORM:
                    return 90;
                case VK_FORMAT_R8G8B8A8_SRGB:
                    return 80;
                case VK_FORMAT_B8G8R8A8_SRGB:
                    return 70;
                case VK_FORMAT_A8B8G8R8_UNORM_PACK32:
                    return 60;
                case VK_FORMAT_A8B8G8R8_SRGB_PACK32:
                    return 50;
                default:
                    return 0;
            }
        };
        VkSurfaceFormatKHR chosen = fmts[0];
        int best = -1;
        if (fmts.size() == 1 && fmts[0].format == VK_FORMAT_UNDEFINED) {
            chosen.format = VK_FORMAT_R8G8B8A8_UNORM;
            best = 1;
        } else {
            for (auto& f : fmts) {
                int s = score(f.format);
                if (s > best) {
                    best = s;
                    chosen = f;
                }
            }
        }
        if (best <= 0) {
            LOGE("surface has no usable format");
            return false;
        }
        sc_format = chosen.format;
        sc_srgb = is_srgb_format(sc_format);
        VkExtent2D ext{};
        if (caps.currentExtent.width != 0xFFFFFFFFu) {
            ext = caps.currentExtent;
        } else {
            ext = {(uint32_t)width, (uint32_t)height};
        }
        ext.width = std::clamp(ext.width, caps.minImageExtent.width, caps.maxImageExtent.width);
        ext.height =
            std::clamp(ext.height, caps.minImageExtent.height, caps.maxImageExtent.height);
        sc_extent = ext;
        uint32_t imgCount = caps.minImageCount + 1;
        if (caps.maxImageCount > 0 && imgCount > caps.maxImageCount)
            imgCount = caps.maxImageCount;
        if (imgCount < 2) imgCount = 2;
        VkCompositeAlphaFlagBitsKHR alpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        if (!(caps.supportedCompositeAlpha & alpha)) {
            if (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR)
                alpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
            else if (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR)
                alpha = VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR;
            else
                alpha = VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR;
        }
        const VkImageUsageFlags usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        if ((caps.supportedUsageFlags & usage) != usage) {
            LOGE("swapchain lacks color attachment usage");
            return false;
        }
        VkSwapchainCreateInfoKHR sci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
        sci.surface = surface;
        sci.minImageCount = imgCount;
        sci.imageFormat = sc_format;
        sci.imageColorSpace = chosen.colorSpace;
        sci.imageExtent = sc_extent;
        sci.imageArrayLayers = 1;
        sci.imageUsage = usage;
        sci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
        sci.preTransform = caps.currentTransform;
        sci.compositeAlpha = alpha;
        sci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
        sci.clipped = VK_TRUE;
        if (vk.CreateSwapchainKHR(dev, &sci, nullptr, &swapchain) != VK_SUCCESS) {
            LOGE("vkCreateSwapchainKHR failed");
            return false;
        }
        uint32_t n = 0;
        if (vk.GetSwapchainImagesKHR(dev, swapchain, &n, nullptr) != VK_SUCCESS || !n)
            return false;
        sc_images.resize(n);
        if (vk.GetSwapchainImagesKHR(dev, swapchain, &n, sc_images.data()) != VK_SUCCESS)
            return false;
        sc_views.resize(n, VK_NULL_HANDLE);
        for (uint32_t i = 0; i < n; ++i) {
            VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
            vi.image = sc_images[i];
            vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
            vi.format = sc_format;
            vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            if (vk.CreateImageView(dev, &vi, nullptr, &sc_views[i]) != VK_SUCCESS)
                return false;
        }
        return true;
    }

    VkShaderModule make_shader(const uint32_t* code, size_t bytes) {
        VkShaderModuleCreateInfo ci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        ci.codeSize = bytes;
        ci.pCode = code;
        VkShaderModule m = VK_NULL_HANDLE;
        if (vk.CreateShaderModule(dev, &ci, nullptr, &m) != VK_SUCCESS) return VK_NULL_HANDLE;
        return m;
    }

    bool setup_present() {
        VkSamplerCreateInfo sci{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
        sci.magFilter = VK_FILTER_LINEAR;
        sci.minFilter = VK_FILTER_LINEAR;
        sci.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sci.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.maxLod = 0.0f;
        if (vk.CreateSampler(dev, &sci, nullptr, &sampler) != VK_SUCCESS) return false;

        VkDescriptorSetLayoutBinding binding{};
        binding.binding = 0;
        binding.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        binding.descriptorCount = 1;
        binding.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
        VkDescriptorSetLayoutCreateInfo dli{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        dli.bindingCount = 1;
        dli.pBindings = &binding;
        if (vk.CreateDescriptorSetLayout(dev, &dli, nullptr, &dsl) != VK_SUCCESS) return false;

        VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        pli.setLayoutCount = 1;
        pli.pSetLayouts = &dsl;
        if (vk.CreatePipelineLayout(dev, &pli, nullptr, &pl) != VK_SUCCESS) return false;

        VkAttachmentDescription att{};
        att.format = sc_format;
        att.samples = VK_SAMPLE_COUNT_1_BIT;
        att.loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        att.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        att.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        att.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        att.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        att.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
        VkAttachmentReference ref{};
        ref.attachment = 0;
        ref.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        VkSubpassDescription sub{};
        sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        sub.colorAttachmentCount = 1;
        sub.pColorAttachments = &ref;
        VkSubpassDependency dep{};
        dep.srcSubpass = VK_SUBPASS_EXTERNAL;
        dep.dstSubpass = 0;
        dep.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dep.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dep.srcAccessMask = 0;
        dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        VkRenderPassCreateInfo rpci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        rpci.attachmentCount = 1;
        rpci.pAttachments = &att;
        rpci.subpassCount = 1;
        rpci.pSubpasses = &sub;
        rpci.dependencyCount = 1;
        rpci.pDependencies = &dep;
        if (vk.CreateRenderPass(dev, &rpci, nullptr, &render_pass) != VK_SUCCESS)
            return false;

        VkShaderModule vert =
            make_shader(kPresentVertSpv, sizeof(kPresentVertSpv));
        VkShaderModule frag = make_shader(sc_srgb ? kPresentFragSrgbSpv : kPresentFragSpv,
                                          sc_srgb ? sizeof(kPresentFragSrgbSpv)
                                                  : sizeof(kPresentFragSpv));
        if (!vert || !frag) return false;
        VkPipelineShaderStageCreateInfo stages[2]{};
        stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
        stages[0].module = vert;
        stages[0].pName = "main";
        stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
        stages[1].module = frag;
        stages[1].pName = "main";
        VkPipelineVertexInputStateCreateInfo vi{
            VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
        VkPipelineInputAssemblyStateCreateInfo ia{
            VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
        ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        VkPipelineViewportStateCreateInfo vp{
            VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
        vp.viewportCount = 1;
        vp.scissorCount = 1;
        VkPipelineRasterizationStateCreateInfo rs{
            VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
        rs.polygonMode = VK_POLYGON_MODE_FILL;
        rs.cullMode = VK_CULL_MODE_NONE;
        rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
        rs.lineWidth = 1.0f;
        VkPipelineMultisampleStateCreateInfo ms{
            VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
        VkPipelineColorBlendAttachmentState cba{};
        cba.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                             VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
        VkPipelineColorBlendStateCreateInfo cb{
            VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
        cb.attachmentCount = 1;
        cb.pAttachments = &cba;
        VkDynamicState dynStates[] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
        VkPipelineDynamicStateCreateInfo ds{
            VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
        ds.dynamicStateCount = 2;
        ds.pDynamicStates = dynStates;
        VkGraphicsPipelineCreateInfo gp{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
        gp.stageCount = 2;
        gp.pStages = stages;
        gp.pVertexInputState = &vi;
        gp.pInputAssemblyState = &ia;
        gp.pViewportState = &vp;
        gp.pRasterizationState = &rs;
        gp.pMultisampleState = &ms;
        gp.pColorBlendState = &cb;
        gp.pDynamicState = &ds;
        gp.layout = pl;
        gp.renderPass = render_pass;
        gp.subpass = 0;
        VkResult pr = vk.CreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &gp, nullptr,
                                                 &pipeline);
        vk.DestroyShaderModule(dev, vert, nullptr);
        vk.DestroyShaderModule(dev, frag, nullptr);
        if (pr != VK_SUCCESS) return false;

        framebuffers.resize(sc_images.size(), VK_NULL_HANDLE);
        for (size_t i = 0; i < sc_images.size(); ++i) {
            VkFramebufferCreateInfo fci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
            fci.renderPass = render_pass;
            fci.attachmentCount = 1;
            fci.pAttachments = &sc_views[i];
            fci.width = sc_extent.width;
            fci.height = sc_extent.height;
            fci.layers = 1;
            if (vk.CreateFramebuffer(dev, &fci, nullptr, &framebuffers[i]) != VK_SUCCESS)
                return false;
        }

        VkDescriptorPoolSize poolSize{};
        poolSize.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        poolSize.descriptorCount = kDescCount;
        VkDescriptorPoolCreateInfo dpci{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
        dpci.maxSets = kDescCount;
        dpci.poolSizeCount = 1;
        dpci.pPoolSizes = &poolSize;
        if (vk.CreateDescriptorPool(dev, &dpci, nullptr, &desc_pool) != VK_SUCCESS)
            return false;
        for (int i = 0; i < kDescCount; ++i) {
            VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
            ai.descriptorPool = desc_pool;
            ai.descriptorSetCount = 1;
            ai.pSetLayouts = &dsl;
            if (vk.AllocateDescriptorSets(dev, &ai, &desc_sets[i]) != VK_SUCCESS)
                return false;
            VkDescriptorImageInfo ii{};
            ii.sampler = sampler;
            ii.imageView = i < kCapCount ? cap_view[i] : out_view[i - kCapCount];
            ii.imageLayout = i < kCapCount ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                                           : VK_IMAGE_LAYOUT_GENERAL;
            VkWriteDescriptorSet w{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
            w.dstSet = desc_sets[i];
            w.dstBinding = 0;
            w.descriptorCount = 1;
            w.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            w.pImageInfo = &ii;
            vk.UpdateDescriptorSets(dev, 1, &w, 0, nullptr);
        }

        for (int i = 0; i < kAcquireSemCount; ++i) {
            VkSemaphoreCreateInfo sci2{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            if (vk.CreateSemaphore(dev, &sci2, nullptr, &sem_acquire[i]) != VK_SUCCESS)
                return false;
        }
        sem_present.resize(sc_images.size(), VK_NULL_HANDLE);
        for (size_t i = 0; i < sc_images.size(); ++i) {
            VkSemaphoreCreateInfo sci2{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            if (vk.CreateSemaphore(dev, &sci2, nullptr, &sem_present[i]) != VK_SUCCESS)
                return false;
        }
        return true;
    }

    bool create_reader() {
        const auto& aa = android_api();
        if (!aa.ok) return false;
        const uint32_t maxImages = 5;
        media_status_t st = aa.newWithUsage(
            (int32_t)width, (int32_t)height, AIMAGE_FORMAT_RGBA_8888,
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
            (int32_t)maxImages, &reader);
        if (st != AMEDIA_OK || !reader) {
            LOGE("AImageReader_newWithUsage failed: %d", (int)st);
            reader = nullptr;
            return false;
        }
        if (aa.getWindow(reader, &in_window) != AMEDIA_OK || !in_window) {
            LOGE("AImageReader_getWindow failed");
            aa.deleteReader(reader);
            reader = nullptr;
            in_window = nullptr;
            return false;
        }
        listener_.context = this;
        listener_.onImageAvailable = +[](void* ctx, AImageReader*) {
            auto* p = static_cast<FxPipeline*>(ctx);
            {
                std::lock_guard<std::mutex> lk(p->image_mu);
                if (p->images_ready < 16) ++p->images_ready;
            }
            p->image_cv.notify_all();
        };
        if (aa.setImageListener(reader, &listener_) != AMEDIA_OK) {
            LOGE("AImageReader_setImageListener failed");
            aa.deleteReader(reader);
            reader = nullptr;
            in_window = nullptr;
            return false;
        }
        return true;
    }

    bool init_all_resources() {
        if (!setup_swapchain()) {
            LOGE("setup_swapchain failed");
            return false;
        }
        if (!create_images()) {
            LOGE("create_images failed");
            return false;
        }
        if (!setup_present()) {
            LOGE("setup_present failed");
            return false;
        }
        init_frayxel();  // 失败不阻断直通呈现
        if (!create_reader()) {
            LOGE("create_reader failed");
            return false;
        }
        return true;
    }

    // 是否具备完整可运行条件（布局、framebuffer、reader 都已建立）
    bool ready_for_render() const {
        return swapchain && render_pass && pipeline && reader && in_window &&
               sc_images.size() == framebuffers.size() && !framebuffers.empty();
    }

    bool ensure_fx_stream(int mode) {
        if (!fx_api_ready) return false;
        if (fx_stream && fx_stream_req_mode == mode && fx_stream_w == width &&
            fx_stream_h == height)
            return true;
        destroy_fx_stream();
        if (fx_failed && fx_fail_w == width && fx_fail_h == height &&
            fx_fail_mode == mode)
            return false;
        if (width < 32 || height < 32) return false;
        int eff = mode;
        if (eff == 1 && !(fx_caps_flags & FXRT_CAP_BALANCED)) {
            LOGW("Frayxel balanced unsupported on this device, fallback standard");
            eff = 0;
        }
        FxRtConfig cfg{};
        cfg.structSize = sizeof(cfg);
        cfg.algorithm = FXRT_FLOW;
        cfg.lumaMode = FX_LUMA_FLOAT16;
        cfg.weights = nullptr;
        cfg.weightCount = 0;
        int rc = FXRT_FAILED;
        for (;;) {
            cfg.shaderVariant = eff == 2 ? FXRT_PERFORMANCE
                                         : eff == 1 ? FXRT_BALANCED : FXRT_STANDARD;
            cfg.options = eff == 2 ? FXRT_HALF_FLOW : 0;
            rc = fx_api.create(pd, dev, qf, &cfg, 0, &fx_stream);
            if (eff == 1 && (rc == FXRT_INVALID || rc == FXRT_UNSUPPORTED)) {
                LOGW("Frayxel balanced stream refused (%d), fallback standard", rc);
                fx_stream = nullptr;
                eff = 0;
                continue;
            }
            break;
        }
        if (rc != FXRT_OK || !fx_stream) {
            LOGE("Frayxel create stream failed rc=%d err=%s", rc,
                 fx_api.lastError ? fx_api.lastError() : "");
            fx_stream = nullptr;
            mark_fx_failed(width, height, mode);
            return false;
        }
        uint32_t flags = 0;
        int qrc = fx_api.queryFormat(fx_stream, VK_FORMAT_R8G8B8A8_UNORM, &flags);
        if (qrc != FXRT_OK ||
            (flags & (FX_FORMAT_INPUT | FX_FORMAT_OUTPUT)) !=
                (FX_FORMAT_INPUT | FX_FORMAT_OUTPUT)) {
            LOGE("Frayxel does not accept RGBA8 (rc=%d flags=%#x)", qrc, flags);
            fx_api.destroy(fx_stream);
            fx_stream = nullptr;
            mark_fx_failed(width, height, mode);
            return false;
        }
        fx_stream_req_mode = mode;
        fx_stream_w = width;
        fx_stream_h = height;
        LOGI("Frayxel stream ready %s %dx%d", eff == 2 ? "performance"
                                                    : eff == 1 ? "balanced" : "standard",
             width, height);
        return true;
    }

    void mark_fx_failed(int w, int h, int mode) {
        fx_failed = true;
        fx_fail_w = w;
        fx_fail_h = h;
        fx_fail_mode = mode;
    }

    void destroy_fx_stream() {
        if (fx_stream && fx_api.destroy) {
            bind_fx_host();  // destroy 走当前线程的 Vulkan 入口表
            fx_api.destroy(fx_stream);
        }
        fx_stream = nullptr;
        fx_stream_req_mode = -1;
        fx_stream_w = fx_stream_h = 0;
    }

    void notify_failure() {
        std::lock_guard<std::mutex> lk(cb_mu);
        if (failure_notified || !failure_cb) return;
        failure_notified = true;
        bool attached = false;
        JNIEnv* env = fx_attach_env(attached);
        if (env) {
            jclass cls = env->GetObjectClass(failure_cb);
            if (cls) {
                jmethodID mid = env->GetMethodID(cls, "run", "()V");
                if (mid) env->CallVoidMethod(failure_cb, mid);
                env->DeleteLocalRef(cls);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
        }
        if (attached && g_fx_jvm) g_fx_jvm->DetachCurrentThread();
    }

    void cleanup_retired_reader(bool force) {
        if (!retired_reader) return;
        if (!force && retired_at != 0 && mono_ns() - retired_at < 2000000000ull) return;
        const auto& aa = android_api();
        if (aa.ok && aa.deleteReader) aa.deleteReader(retired_reader);
        retired_reader = nullptr;
        retired_at = 0;
    }

    bool import_ahb(AHardwareBuffer* ahb, VkImage& img, VkDeviceMemory& mem,
                    VkFormat& outFmt, int32_t srcW, int32_t srcH) {
        VkAndroidHardwareBufferFormatPropertiesANDROID fmtProps{
            VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
        VkAndroidHardwareBufferPropertiesANDROID props{
            VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID};
        props.pNext = &fmtProps;
        if (vk.GetAndroidHardwareBufferPropertiesANDROID(dev, ahb, &props) != VK_SUCCESS) {
            return false;
        }
        if (fmtProps.format == VK_FORMAT_UNDEFINED && fmtProps.externalFormat != 0) {
            LOGW("AHB external format %#llx unsupported",
                 (unsigned long long)fmtProps.externalFormat);
            return false;
        }
        const auto need =
            VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT;
        if ((fmtProps.formatFeatures & need) != need) {
            LOGW("AHB format %d lacks BLIT/TRANSFER_SRC (%#x)", (int)fmtProps.format,
                 fmtProps.formatFeatures);
            return false;
        }
        VkExternalMemoryImageCreateInfo ext{
            VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
        ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
        VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ci.pNext = &ext;
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = fmtProps.format;
        ci.extent = {(uint32_t)srcW, (uint32_t)srcH, 1};
        ci.mipLevels = 1;
        ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vk.CreateImage(dev, &ci, nullptr, &img) != VK_SUCCESS) return false;
        VkImportAndroidHardwareBufferInfoANDROID imp{
            VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID};
        imp.buffer = ahb;
        VkMemoryDedicatedAllocateInfo ded{
            VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
        ded.image = img;
        imp.pNext = &ded;
        VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        ai.pNext = &imp;
        ai.allocationSize = props.allocationSize;
        ai.memoryTypeIndex = find_mem_type_any(props.memoryTypeBits);
        if (ai.memoryTypeIndex == UINT32_MAX ||
            vk.AllocateMemory(dev, &ai, nullptr, &mem) != VK_SUCCESS) {
            vk.DestroyImage(dev, img, nullptr);
            img = VK_NULL_HANDLE;
            return false;
        }
        if (vk.BindImageMemory(dev, img, mem, 0) != VK_SUCCESS) {
            vk.FreeMemory(dev, mem, nullptr);
            vk.DestroyImage(dev, img, nullptr);
            img = VK_NULL_HANDLE;
            mem = VK_NULL_HANDLE;
            return false;
        }
        outFmt = fmtProps.format;
        (void)srcW;
        (void)srcH;
        return true;
    }

    void destroy_imported(ImportedAhb& e) {
        if (dev) {
            if (e.image) vk.DestroyImage(dev, e.image, nullptr);
            if (e.mem) vk.FreeMemory(dev, e.mem, nullptr);
        }
        if (e.ahb) {
            AHardwareBuffer_release(e.ahb);
            e.ahb = nullptr;
        }
        e.image = VK_NULL_HANDLE;
        e.mem = VK_NULL_HANDLE;
    }

    void flush_import_cache() {
        for (auto& e : import_cache) destroy_imported(e);
        import_cache.clear();
        import_tick = 0;
    }

    bool acquire_import_ahb(AHardwareBuffer* ahb, int32_t w, int32_t h,
                            VkImage& outImg, VkFormat& outFmt) {
        const uint64_t key = ahb_cache_key(ahb);
        for (size_t i = 0; i < import_cache.size(); ++i) {
            auto& e = import_cache[i];
            if (e.key != key) continue;
            if (e.width == w && e.height == h && e.image != VK_NULL_HANDLE) {
                e.lastUse = ++import_tick;
                outImg = e.image;
                outFmt = e.format;
                return true;
            }
            // Same AHB id but different geometry (should not happen): rebuild.
            destroy_imported(e);
            import_cache.erase(import_cache.begin() + (std::ptrdiff_t)i);
            break;
        }
        ImportedAhb fresh{};
        fresh.key = key;
        fresh.width = w;
        fresh.height = h;
        if (!import_ahb(ahb, fresh.image, fresh.mem, fresh.format, w, h)) {
            return false;
        }
        AHardwareBuffer_acquire(ahb);
        fresh.ahb = ahb;
        fresh.lastUse = ++import_tick;
        if (import_cache.size() >= kImportCacheCap) {
            size_t lru = 0;
            for (size_t i = 1; i < import_cache.size(); ++i) {
                if (import_cache[i].lastUse < import_cache[lru].lastUse) lru = i;
            }
            destroy_imported(import_cache[lru]);
            import_cache.erase(import_cache.begin() + (std::ptrdiff_t)lru);
        }
        import_cache.push_back(fresh);
        outImg = fresh.image;
        outFmt = fresh.format;
        return true;
    }

    bool present_frame(int desc_index, double* acquire_wait_s = nullptr) {
        if (!swapchain || desc_index < 0 || desc_index >= kDescCount) return false;
        VkSemaphore sem_acq = sem_acquire[acquire_idx % kAcquireSemCount];
        acquire_idx = (acquire_idx + 1) % 1000000;
        uint32_t idx = 0;
        const uint64_t acq_t0 = mono_ns();
        VkResult ar = vk.AcquireNextImageKHR(dev, swapchain, 500000000ull, sem_acq,
                                             VK_NULL_HANDLE, &idx);
        if (acquire_wait_s) {
            *acquire_wait_s = (double)(mono_ns() - acq_t0) * 1e-9;
        }
        if (ar != VK_SUCCESS && ar != VK_SUBOPTIMAL_KHR) {
            if (ar != VK_ERROR_OUT_OF_DATE_KHR) LOGE("AcquireNextImage failed %d", ar);
            return false;
        }
        if (idx >= framebuffers.size()) return false;
        vk.ResetCommandBuffer(present_cmd, 0);
        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vk.BeginCommandBuffer(present_cmd, &bi);
        VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
        mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
        mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        vk.CmdPipelineBarrier(present_cmd,
                              VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
                                  VK_PIPELINE_STAGE_TRANSFER_BIT,
                              VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 1, &mb, 0, nullptr,
                              0, nullptr);
        VkRenderPassBeginInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
        rp.renderPass = render_pass;
        rp.framebuffer = framebuffers[idx];
        rp.renderArea.offset = {0, 0};
        rp.renderArea.extent = sc_extent;
        vk.CmdBeginRenderPass(present_cmd, &rp, VK_SUBPASS_CONTENTS_INLINE);
        vk.CmdBindPipeline(present_cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        vk.CmdBindDescriptorSets(present_cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pl, 0, 1,
                                 &desc_sets[desc_index], 0, nullptr);
        VkViewport vp{0.f, 0.f, (float)sc_extent.width, (float)sc_extent.height, 0.f, 1.f};
        VkRect2D sc{{0, 0}, sc_extent};
        vk.CmdSetViewport(present_cmd, 0, 1, &vp);
        vk.CmdSetScissor(present_cmd, 0, 1, &sc);
        vk.CmdDraw(present_cmd, 3, 1, 0, 0);
        vk.CmdEndRenderPass(present_cmd);
        vk.EndCommandBuffer(present_cmd);
        VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        VkSemaphore sem_present_done = sem_present[idx];
        VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.waitSemaphoreCount = 1;
        si.pWaitSemaphores = &sem_acq;
        si.pWaitDstStageMask = &waitStage;
        si.commandBufferCount = 1;
        si.pCommandBuffers = &present_cmd;
        si.signalSemaphoreCount = 1;
        si.pSignalSemaphores = &sem_present_done;
        VkResult sr = vk.QueueSubmit(queue, 1, &si, VK_NULL_HANDLE);
        if (sr != VK_SUCCESS) {
            LOGE("present submit failed %d", sr);
            return false;
        }
        VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
        pi.waitSemaphoreCount = 1;
        pi.pWaitSemaphores = &sem_present_done;
        pi.swapchainCount = 1;
        pi.pSwapchains = &swapchain;
        pi.pImageIndices = &idx;
        VkResult pr = vk.QueuePresentKHR(queue, &pi);
        if (pr != VK_SUCCESS && pr != VK_SUBOPTIMAL_KHR) {
            if (pr != VK_ERROR_OUT_OF_DATE_KHR) LOGW("QueuePresent failed %d", pr);
            return false;
        }
        return true;
    }

    void render_loop() {
        double interval = 0.0;
        double base_time = 0.0;
        uint64_t last_arrival = 0;
        bool prev_enabled = false;
        int prev_mode = -1;
        bool need_reset = true;
        bool first_frame = true;
        int cap_k = 0;
        int fx_slot = 0;
        uint64_t frame_id = 0;
        int capture_fail_streak = 0;
        int present_fail_streak = 0;
        // acquireNextImage queue control: drop frames that waited too long in the reader queue.
        bool ts_clock_mismatch = false;
        uint32_t stale_logs = 0;
        // Display backpressure adaptive pacing (vka_fg_pace_step 思路):
        //  - 用 AcquireNextImageKHR 阻塞时长判断显示侧队列已满；
        //  - 从到达间隔中扣除 acquire 阻塞时间，避免 EMA 被延迟污染形成正反馈；
        //  - 用 AIMD 上限 ng_limit 逐步减少生成帧，稳定后再缓慢恢复。
        int bp_limit = kOutCount;        // max generated frames per source frame
        double last_cycle_acq_s = 0.0;   // accumulated present acquire block in previous cycle
        int last_cycle_ng = 0;           // generated frames actually presented in previous cycle
        uint64_t bp_stable_since = 0;
        uint64_t bp_last_log_ns = 0;
        const auto& aa = android_api();
        // 渲染线程绑定自己的 Frayxel Vulkan 入口表（thread_local，按本管线设备解析）
        bind_fx_host();

        while (running.load(std::memory_order_relaxed)) {
            cleanup_retired_reader(false);
            AImage* image = nullptr;
            {
                std::unique_lock<std::mutex> lk(image_mu);
                image_cv.wait_for(lk, std::chrono::milliseconds(20), [&] {
                    return !running.load(std::memory_order_relaxed) || images_ready > 0;
                });
                if (!running.load(std::memory_order_relaxed)) break;
                if (!reader) break;
                if (images_ready > 0) --images_ready;
                // 顺序取最旧的排队帧以保证插帧时序连续；队列阻塞由时间戳丢旧帧控制。
                media_status_t st = aa.acquireNextImage(reader, &image);
                if (st != AMEDIA_OK || !image) {
                    images_ready = 0;
                    continue;
                }
            }
            // 新输入 reader 已出帧，说明 mpv 已切到新 wid，可立即回收旧 reader
            cleanup_retired_reader(true);
            AHardwareBuffer* ahb = nullptr;
            if (aa.getHardwareBuffer(image, &ahb) != AMEDIA_OK || !ahb) {
                aa.deleteImage(image);
                if (++capture_fail_streak >= 3) {
                    notify_failure();
                    break;
                }
                continue;
            }
            int32_t imgW = width, imgH = height;
            aa.getWidth(image, &imgW);
            aa.getHeight(image, &imgH);
            if (imgW <= 0 || imgH <= 0) {
                imgW = width;
                imgH = height;
            }
            // Bound input queue latency when the render thread falls behind.
            if (!ts_clock_mismatch && aa.getTimestamp) {
                int64_t ts = 0;
                if (aa.getTimestamp(image, &ts) == AMEDIA_OK && ts > 0) {
                    const int64_t age = (int64_t)mono_ns() - ts;
                    if (age > 5000000000LL || age < -5000000000LL) {
                        ts_clock_mismatch = true;
                        LOGW("Image timestamp clock mismatch (age %.1f ms); stale-frame drop disabled",
                             age * 1e-6);
                    } else {
                        const double max_age = std::max(0.10, interval * 3.0);
                        if ((double)age * 1e-9 > max_age) {
                            aa.deleteImage(image);
                            if (stale_logs++ < 5) {
                                LOGW("dropped stale queued frame (age %.1f ms, budget %.1f ms)",
                                     age * 1e-6, max_age * 1e3);
                            }
                            continue;
                        }
                    }
                }
            }
            const bool enabled = g_enabled.load(std::memory_order_relaxed);
            const int mult = std::clamp(g_mult.load(std::memory_order_relaxed), 2, 6);
            const int mode = std::clamp(g_mode.load(std::memory_order_relaxed), 0, 2);
            float refresh = g_refresh.load(std::memory_order_relaxed);
            if (!(refresh > 1.0f)) refresh = 60.f;

            if (enabled != prev_enabled) {
                interval = 0.0;
                last_arrival = 0;
                need_reset = true;
                first_frame = true;
                last_frame_hash = 0;
                bp_limit = kOutCount;
                last_cycle_acq_s = 0.0;
                last_cycle_ng = 0;
                bp_stable_since = 0;
                if (!enabled) destroy_fx_stream();
                prev_enabled = enabled;
            }
            if (mode != prev_mode) {
                prev_mode = mode;
                bp_limit = kOutCount;
                bp_stable_since = 0;
            }
            // Drop duplicate compositions before they advance the arrival clock or Frayxel history.
            if (enabled) {
                bool lockOk = false;
                const uint32_t hash = hash_ahb(ahb, lockOk);
                if (!lockOk && !dedupe_warned) {
                    dedupe_warned = true;
                    LOGW("capture buffers are not CPU-lockable; duplicate filtering disabled");
                }
                if (lockOk && hash != 0) {
                    if (hash == last_frame_hash) {
                        aa.deleteImage(image);
                        continue;
                    }
                    last_frame_hash = hash;
                }
            }
            const uint64_t now = mono_ns();
            const double arrival = (double)now * 1e-9;
            if (enabled && last_arrival) {
                const double raw_dt = (double)(now - last_arrival) * 1e-9;
                const double acq_thresh = 0.5 / (double)refresh;
                const bool throttled = last_cycle_acq_s >= acq_thresh;
                double dt = raw_dt;
                if (throttled) {
                    // 显示侧 FIFO 满导致 Acquire 阻塞，到达间隔被延迟污染：
                    // 扣除阻塞时间恢复真实源帧间隔，避免 EMA 膨胀造成错误降速。
                    const double block = std::min(last_cycle_acq_s, raw_dt * 0.8);
                    dt = std::max(0.0005, raw_dt - block);
                    if (last_cycle_ng > 0 && bp_limit > last_cycle_ng - 1) {
                        bp_limit = std::max(0, last_cycle_ng - 1);
                        if (now - bp_last_log_ns > 500000000ull) {
                            bp_last_log_ns = now;
                            LOGI("Frayxel backpressure: acq %.1f ms, interval %.1f -> %.1f ms, ng_limit %d",
                                 last_cycle_acq_s * 1e3, raw_dt * 1e3, dt * 1e3, bp_limit);
                        }
                    }
                    bp_stable_since = 0;
                } else if (enabled) {
                    if (bp_stable_since == 0) {
                        bp_stable_since = now;
                    } else if (bp_limit < kOutCount && now - bp_stable_since >= 2000000000ull) {
                        ++bp_limit;
                        bp_stable_since = now;
                        LOGI("Frayxel pacing recovered: ng_limit -> %d", bp_limit);
                    }
                }
                if (dt > 0.0005) {
                    if (interval > 0 && dt > std::max(0.25, interval * 2.5)) {
                        need_reset = true;
                    } else if (interval <= 0) {
                        interval = dt;
                    } else {
                        interval = interval * 0.8 + dt * 0.2;
                    }
                    if (interval > 0.25) interval = 0.25;
                }
            } else if (enabled) {
                bp_stable_since = now;
            }
            last_arrival = now;

            int ng_req = 0;
            if (enabled && fx_api_ready && ensure_fx_stream(mode) && !need_reset &&
                interval > 0) {
                double n = interval * (double)refresh;
                int fit = n < 1.9 ? 0 : (int)(n + 0.1) - 1;
                if (fit < 0) fit = 0;
                ng_req = std::min({mult - 1, fit, kOutCount, bp_limit});
                if (ng_req < 0) ng_req = 0;
            }
            const bool use_record = enabled && fx_stream != nullptr;
            const int k = cap_k;
            cap_k = (cap_k + 1) % kCapCount;

            VkImage ext_img = VK_NULL_HANDLE;
            VkFormat ext_fmt = VK_FORMAT_UNDEFINED;
            if (!acquire_import_ahb(ahb, imgW, imgH, ext_img, ext_fmt)) {
                aa.deleteImage(image);
                if (++capture_fail_streak >= 3) {
                    LOGE("capture failed %d times, asking Java to fall back", capture_fail_streak);
                    notify_failure();
                    break;
                }
                continue;
            }
            capture_fail_streak = 0;

            vk.ResetCommandBuffer(cap_cmd, 0);
            VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            vk.BeginCommandBuffer(cap_cmd, &bi);
            image_barrier(cap_cmd, ext_img, VK_IMAGE_LAYOUT_UNDEFINED,
                          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                          VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            image_barrier(cap_cmd, cap_img[k], VK_IMAGE_LAYOUT_UNDEFINED,
                          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT |
                              VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                          VK_ACCESS_SHADER_READ_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                          VK_ACCESS_TRANSFER_WRITE_BIT);
            VkImageBlit blit{};
            blit.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            blit.srcOffsets[0] = {0, 0, 0};
            blit.srcOffsets[1] = {(int32_t)imgW, (int32_t)imgH, 1};
            blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            blit.dstOffsets[0] = {0, 0, 0};
            blit.dstOffsets[1] = {width, height, 1};
            vk.CmdBlitImage(cap_cmd, ext_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, cap_img[k],
                            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit,
                            (imgW == width && imgH == height) ? VK_FILTER_NEAREST
                                                             : VK_FILTER_LINEAR);
            image_barrier(cap_cmd, cap_img[k], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                          VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
                              VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                          VK_ACCESS_SHADER_READ_BIT);

            bool staged = false;
            uint32_t valid_mask = 0;
            int ng_actual = 0;
            if (use_record) {
                const uint32_t mask =
                    ng_req > 0 ? ((1u << ng_req) - 1u) : 0u;
                if (mask) {
                    for (int i = 0; i < ng_req; ++i) {
                        image_barrier(cap_cmd, out_img[i], VK_IMAGE_LAYOUT_UNDEFINED,
                                      VK_IMAGE_LAYOUT_GENERAL,
                                      VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                                      VK_ACCESS_SHADER_READ_BIT,
                                      VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                      VK_ACCESS_SHADER_WRITE_BIT);
                    }
                }
                FxRtInputVk fin{};
                fin.structSize = sizeof(fin);
                fin.flags = need_reset ? FXRT_RESET_BEFORE : 0u;
                fin.multiplier = mask ? (uint32_t)(ng_req + 1) : 2u;
                fin.outputMask = mask;
                fin.frameId = ++frame_id;
                fx_last_ts = now > fx_last_ts ? now : fx_last_ts + 1;
                fin.timestampNs = fx_last_ts;
                fin.slot = (uint32_t)fx_slot;
                fin.width = (uint32_t)width;
                fin.height = (uint32_t)height;
                fin.format = VK_FORMAT_R8G8B8A8_UNORM;
                fin.commands = cap_cmd;
                fin.current = cap_img[k];
                for (int i = 0; i < ng_req && i < kOutCount; ++i) fin.outputs[i] = out_img[i];
                FxRtResult res{};
                res.structSize = sizeof(res);
                int rc = fx_api.record(fx_stream, &fin, &res);
                if (rc == FXRT_OK || rc == FXRT_WARMUP || rc == FXRT_HISTORY_ONLY) {
                    staged = true;
                    if (rc == FXRT_OK) {
                        valid_mask = res.validMask & mask;
                        ng_actual = __builtin_popcount(valid_mask);
                    }
                } else {
                    if (fx_err_logs++ < 8) {
                        LOGE("Frayxel record failed rc=%d err=%s", rc,
                             fx_api.lastError ? fx_api.lastError() : "");
                    }
                    if (rc == FXRT_INVALID || rc == FXRT_UNSUPPORTED) {
                        mark_fx_failed(width, height, mode);
                        destroy_fx_stream();
                        need_reset = true;
                    }
                }
            }
            vk.EndCommandBuffer(cap_cmd);
            vk.ResetFences(dev, 1, &cap_fence);
            VkSubmitInfo csi{VK_STRUCTURE_TYPE_SUBMIT_INFO};
            csi.commandBufferCount = 1;
            csi.pCommandBuffers = &cap_cmd;
            bool fatal_error = false;
            bool fence_wait_ok = false;
            VkResult sr = vk.QueueSubmit(queue, 1, &csi, cap_fence);
            if (sr != VK_SUCCESS) {
                LOGE("capture submit failed %d", sr);
                if (staged && fx_api.cancel) fx_api.cancel(fx_stream, fx_slot);
                staged = false;
                if (++capture_fail_streak >= 3) {
                    notify_failure();
                    fatal_error = true;
                }
            } else {
                if (staged) {
                    int sres = fx_api.submitted(fx_stream, fx_slot, cap_fence);
                    if (sres != FXRT_OK) {
                        if (fx_err_logs++ < 8) {
                            LOGE("Frayxel submitted failed rc=%d err=%s", sres,
                                 fx_api.lastError ? fx_api.lastError() : "");
                        }
                        staged = false;
                        notify_failure();
                        fatal_error = true;
                    }
                }
                VkResult wr = vk.WaitForFences(dev, 1, &cap_fence, VK_TRUE, 2000000000ull);
                if (wr != VK_SUCCESS) {
                    LOGE("capture fence wait failed %d", wr);
                    notify_failure();
                    fatal_error = true;
                } else {
                    fence_wait_ok = true;
                    if (staged) {
                        int rrc = fx_api.retire(fx_stream, fx_slot);
                        if (rrc != FXRT_OK && fx_err_logs++ < 8) {
                            LOGE("Frayxel retire failed rc=%d err=%s", rrc,
                                 fx_api.lastError ? fx_api.lastError() : "");
                        }
                        fx_slot = (fx_slot + 1) % FXRT_SLOT_COUNT;
                    }
                }
            }
            aa.deleteImage(image);
            if (fatal_error) break;
            if (!fence_wait_ok) continue;

            double cycle_acq_s = 0.0;
            int presented_ng = 0;
            if (!enabled) {
                double acq = 0.0;
                if (present_frame(k, &acq)) {
                    present_fail_streak = 0;
                } else if (++present_fail_streak >= 15) {
                    LOGE("present failed %d times, asking Java to fall back",
                         present_fail_streak);
                    notify_failure();
                    break;
                }
                cycle_acq_s += acq;
                base_time = 0.0;
                last_cycle_ng = 0;
                last_cycle_acq_s = cycle_acq_s;
            } else {
                const double hold = interval > 0 ? interval / (double)(ng_actual + 1) : 0.0;
                // 时间轴以「到达时刻」为锚：上一批的排定结束时间 ≈ 本帧到达时刻；
                // 启动/暂停后与到达时刻差距过大就重新锚定，避免追帧连发。
                if (first_frame || base_time <= 0.0 || base_time < arrival - 0.01 ||
                    base_time > arrival + 0.10) {
                    base_time = arrival;
                }
                int step = 0;
                for (int i = 0; i < kOutCount && i < ng_req; ++i) {
                    if (!(valid_mask & (1u << i))) continue;
                    ++step;
                    uint64_t due = (uint64_t)((base_time + step * hold) * 1e9);
                    if (!sleep_until_ns(due, running)) break;
                    double acq = 0.0;
                    if (present_frame(kCapCount + i, &acq)) {
                        present_fail_streak = 0;
                        ++presented_ng;
                    } else if (++present_fail_streak >= 15) {
                        cycle_acq_s += acq;
                        LOGE("present failed %d times, asking Java to fall back",
                             present_fail_streak);
                        notify_failure();
                        break;
                    }
                    cycle_acq_s += acq;
                }
                if (present_fail_streak >= 15) break;
                if (running.load(std::memory_order_relaxed)) {
                    uint64_t due =
                        (uint64_t)((base_time + (ng_actual + 1) * hold) * 1e9);
                    if (sleep_until_ns(due, running)) {
                        double acq = 0.0;
                        if (present_frame(k, &acq)) {
                            present_fail_streak = 0;
                        } else if (++present_fail_streak >= 15) {
                            cycle_acq_s += acq;
                            LOGE("present failed %d times, asking Java to fall back",
                                 present_fail_streak);
                            notify_failure();
                            break;
                        }
                        cycle_acq_s += acq;
                    }
                }
                if (present_fail_streak >= 15) break;
                const double sched_end = base_time + (ng_actual + 1) * hold;
                const double after = (double)mono_ns() * 1e-9;
                base_time = sched_end;
                if (base_time < after - 0.015) base_time = after;
                last_cycle_ng = presented_ng;
                last_cycle_acq_s = cycle_acq_s;
            }
            first_frame = false;
            if (use_record && staged) need_reset = false;
        }
    }

    void stop_thread() {
        running.store(false, std::memory_order_relaxed);
        image_cv.notify_all();
        if (thread.joinable()) thread.join();
    }

    void release_resources(bool keep_retired_reader = false) {
        stop_thread();
        const auto& aa = android_api();
        if (dev && vk.DeviceWaitIdle) vk.DeviceWaitIdle(dev);
        destroy_fx_stream();
        flush_import_cache();
        if (reader) {
            if (aa.ok && aa.setImageListener) aa.setImageListener(reader, nullptr);
            if (keep_retired_reader) {
                if (retired_reader && aa.ok && aa.deleteReader)
                    aa.deleteReader(retired_reader);
                retired_reader = reader;
                retired_at = mono_ns();
            } else if (aa.ok && aa.deleteReader) {
                aa.deleteReader(reader);
            }
            reader = nullptr;
            in_window = nullptr;
        }
        if (!keep_retired_reader) cleanup_retired_reader(true);
        if (dev) {
            for (auto& fb : framebuffers) {
                if (fb) vk.DestroyFramebuffer(dev, fb, nullptr);
            }
            framebuffers.clear();
            for (auto& s : sem_acquire) {
                if (s) vk.DestroySemaphore(dev, s, nullptr);
                s = VK_NULL_HANDLE;
            }
            for (auto& s : sem_present) {
                if (s) vk.DestroySemaphore(dev, s, nullptr);
            }
            sem_present.clear();
            if (desc_pool) vk.DestroyDescriptorPool(dev, desc_pool, nullptr);
            desc_pool = VK_NULL_HANDLE;
            if (pipeline) vk.DestroyPipeline(dev, pipeline, nullptr);
            pipeline = VK_NULL_HANDLE;
            if (pl) vk.DestroyPipelineLayout(dev, pl, nullptr);
            pl = VK_NULL_HANDLE;
            if (dsl) vk.DestroyDescriptorSetLayout(dev, dsl, nullptr);
            dsl = VK_NULL_HANDLE;
            if (render_pass) vk.DestroyRenderPass(dev, render_pass, nullptr);
            render_pass = VK_NULL_HANDLE;
            if (sampler) vk.DestroySampler(dev, sampler, nullptr);
            sampler = VK_NULL_HANDLE;
            for (auto& v : sc_views) {
                if (v) vk.DestroyImageView(dev, v, nullptr);
            }
            sc_views.clear();
            sc_images.clear();
            if (swapchain) vk.DestroySwapchainKHR(dev, swapchain, nullptr);
            swapchain = VK_NULL_HANDLE;
            for (int i = 0; i < kCapCount; ++i)
                destroy_image(cap_img[i], cap_mem[i], cap_view[i]);
            for (int i = 0; i < kOutCount; ++i)
                destroy_image(out_img[i], out_mem[i], out_view[i]);
            if (cap_cmd) vk.FreeCommandBuffers(dev, cmd_pool, 1, &cap_cmd);
            cap_cmd = VK_NULL_HANDLE;
            if (present_cmd) vk.FreeCommandBuffers(dev, cmd_pool, 1, &present_cmd);
            present_cmd = VK_NULL_HANDLE;
            if (cap_fence) vk.DestroyFence(dev, cap_fence, nullptr);
            cap_fence = VK_NULL_HANDLE;
            if (cmd_pool) vk.DestroyCommandPool(dev, cmd_pool, nullptr);
            cmd_pool = VK_NULL_HANDLE;
        }
        if (surface && instance) vk.DestroySurfaceKHR(instance, surface, nullptr);
        surface = VK_NULL_HANDLE;
        if (dev) vk.DestroyDevice(dev, nullptr);
        dev = VK_NULL_HANDLE;
        if (instance) vk.DestroyInstance(instance, nullptr);
        instance = VK_NULL_HANDLE;
        if (out_window && aa.ok && aa.windowRelease) aa.windowRelease(out_window);
        out_window = nullptr;
        fx_delete_global_ref(failure_cb);
        pd = VK_NULL_HANDLE;
        queue = VK_NULL_HANDLE;
        configured = false;
        fx_api_ready = false;
        fx_failed = false;
        fx_fail_w = fx_fail_h = 0;
        fx_fail_mode = -1;
        fx_err_logs = 0;
        images_ready = 0;
        fx_last_ts = 0;
        last_frame_hash = 0;
        dedupe_warned = false;
        failure_notified = false;
    }
};

void fx_config_set(bool enabled, int multiplier, int mode, float refresh_hz) {
    if (multiplier < 2) multiplier = 2;
    if (multiplier > 6) multiplier = 6;
    if (mode < 0) mode = 0;
    if (mode > 2) mode = 2;
    if (!(refresh_hz > 1.0f)) refresh_hz = 60.0f;
    g_enabled.store(enabled, std::memory_order_relaxed);
    g_mult.store(multiplier, std::memory_order_relaxed);
    g_mode.store(mode, std::memory_order_relaxed);
    g_refresh.store(refresh_hz, std::memory_order_relaxed);
}

bool fx_probe_supported() {
    static std::atomic<int> state{-1};
    int s = state.load(std::memory_order_acquire);
    if (s >= 0) return s == 1;
    bool ok = false;
    if (!android_api().ok) {
        state.store(0, std::memory_order_release);
        LOGE("probe: Android API < 26 or libmediandk missing");
        return false;
    }
    {
        FxPipeline tmp;
        if (tmp.init_vulkan(nullptr) && tmp.init_frayxel()) ok = true;
    }
    state.store(ok ? 1 : 0, std::memory_order_release);
    LOGI("probe: %s", ok ? "supported" : "unsupported");
    return ok;
}

FxPipeline* fx_pipeline_new() {
    if (!fx_probe_supported()) return nullptr;
    return new FxPipeline();
}

void fx_pipeline_free(FxPipeline* p) {
    if (!p) return;
    {
        std::lock_guard<std::mutex> lk(p->control_mu);
        p->release_resources();
    }
    delete p;
}

jobject fx_pipeline_configure(FxPipeline* p, JNIEnv* env, jobject output_surface,
                              int width, int height, jobject failure_callback) {
    if (!p || !env || !output_surface || width <= 0 || height <= 0) return nullptr;
    const auto& aa = android_api();
    if (!aa.ok) return nullptr;
    ANativeWindow* outWin = aa.windowFromSurface(env, output_surface);
    if (!outWin) return nullptr;
    {
        std::lock_guard<std::mutex> lk(p->control_mu);
        // 保留旧 ImageReader 到新管线收到第一帧（或 2s 超时）再销毁，避免 mpv 在
        // Dart 异步切换 wid 的窗口内仍向已销毁窗口出帧。
        p->release_resources(true);
        p->width = width;
        p->height = height;
        if (!p->init_vulkan(outWin)) {  // 失败时 release_resources 会释放 out_window
            p->release_resources(false);
            return nullptr;
        }
        if (!p->init_all_resources()) {
            p->release_resources(false);
            return nullptr;
        }
        if (!aa.windowToSurface) {
            p->release_resources(false);
            return nullptr;
        }
        jobject inputSurface = aa.windowToSurface(env, p->in_window);
        if (!inputSurface) {
            p->release_resources(false);
            return nullptr;
        }
        p->failure_cb = failure_callback ? env->NewGlobalRef(failure_callback) : nullptr;
        p->failure_notified = false;
        p->configured = true;
        p->running.store(true, std::memory_order_relaxed);
        p->thread = std::thread([p] { p->render_loop(); });
        return inputSurface;
    }
}

void fx_pipeline_release(FxPipeline* p) {
    if (!p) return;
    std::lock_guard<std::mutex> lk(p->control_mu);
    p->release_resources();
}
