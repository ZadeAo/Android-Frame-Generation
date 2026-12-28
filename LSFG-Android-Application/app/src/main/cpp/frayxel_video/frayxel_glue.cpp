// 把 Frayxel 需要的 Vulkan 入口按名字绑定到当前线程自己的设备表。
// Frayxel 的 vk.cpp 以 VK_NO_PROTOTYPES 编译，内部只调用线程本地的 fx_vk_host。
// 每个管线/线程各自绑定自己的 VkDevice，避免不同设备（以及 probe 临时设备）间复用
// 只对特定设备有效的 vkGetDeviceProcAddr 指针。
#include "vk_loader.h"
#define FX_VK_HOST_NO_MACROS
#include "vk_host.h"
#include <string.h>

thread_local FxVkHost fx_vk_host;

namespace {
void* lookup(VkDevice dev, VkInstance instance, PFN_vkGetInstanceProcAddr gipa,
             PFN_vkGetDeviceProcAddr gdpa, const char* name) {
    if (gdpa && dev) {
        void* p = (void*)gdpa(dev, name);
        if (p) return p;
    }
    if (gipa && instance) return (void*)gipa(instance, name);
    return nullptr;
}
}  // namespace

int frayxel_vk_host_bind(VkDevice dev, VkInstance instance,
                         PFN_vkGetInstanceProcAddr gipa,
                         PFN_vkGetDeviceProcAddr gdpa) {
    if (!dev || !instance || !gipa) return 0;
    FxVkHost h;
    memset(&h, 0, sizeof h);

    auto iproc = [&](const char* name) -> void* { return (void*)gipa(instance, name); };
    auto dproc = [&](const char* name) -> void* {
        return lookup(dev, instance, gipa, gdpa, name);
    };

    h.vkGetPhysicalDeviceFeatures =
        (PFN_vkGetPhysicalDeviceFeatures)iproc("vkGetPhysicalDeviceFeatures");
    h.vkGetPhysicalDeviceFormatProperties =
        (PFN_vkGetPhysicalDeviceFormatProperties)iproc("vkGetPhysicalDeviceFormatProperties");
    h.vkGetPhysicalDeviceMemoryProperties =
        (PFN_vkGetPhysicalDeviceMemoryProperties)iproc("vkGetPhysicalDeviceMemoryProperties");
    h.vkGetPhysicalDeviceProperties =
        (PFN_vkGetPhysicalDeviceProperties)iproc("vkGetPhysicalDeviceProperties");
    h.vkGetPhysicalDeviceQueueFamilyProperties =
        (PFN_vkGetPhysicalDeviceQueueFamilyProperties)iproc(
            "vkGetPhysicalDeviceQueueFamilyProperties");
    if (!h.vkGetPhysicalDeviceFeatures || !h.vkGetPhysicalDeviceFormatProperties ||
        !h.vkGetPhysicalDeviceMemoryProperties || !h.vkGetPhysicalDeviceProperties ||
        !h.vkGetPhysicalDeviceQueueFamilyProperties)
        return 0;

#define DEV(x)                                             \
    h.x = (PFN_##x)dproc(#x);                              \
    if (!h.x) return 0

    DEV(vkAllocateDescriptorSets);
    DEV(vkAllocateMemory);
    DEV(vkBindBufferMemory);
    DEV(vkBindImageMemory);
    DEV(vkCmdBindDescriptorSets);
    DEV(vkCmdBindPipeline);
    DEV(vkCmdCopyImage);
    DEV(vkCmdDispatch);
    DEV(vkCmdPipelineBarrier);
    DEV(vkCmdResetQueryPool);
    DEV(vkCmdWriteTimestamp);
    DEV(vkCreateBuffer);
    DEV(vkCreateComputePipelines);
    DEV(vkCreateDescriptorPool);
    DEV(vkCreateDescriptorSetLayout);
    DEV(vkCreateImage);
    DEV(vkCreateImageView);
    DEV(vkCreatePipelineLayout);
    DEV(vkCreateQueryPool);
    DEV(vkCreateSampler);
    DEV(vkCreateShaderModule);
    DEV(vkDestroyBuffer);
    DEV(vkDestroyDescriptorPool);
    DEV(vkDestroyDescriptorSetLayout);
    DEV(vkDestroyImage);
    DEV(vkDestroyImageView);
    DEV(vkDestroyPipeline);
    DEV(vkDestroyPipelineLayout);
    DEV(vkDestroyQueryPool);
    DEV(vkDestroySampler);
    DEV(vkDestroyShaderModule);
    DEV(vkFreeMemory);
    DEV(vkGetBufferMemoryRequirements);
    DEV(vkGetFenceStatus);
    DEV(vkGetImageMemoryRequirements);
    DEV(vkGetImageMemoryRequirements2);
    DEV(vkGetQueryPoolResults);
    DEV(vkMapMemory);
    DEV(vkUnmapMemory);
    DEV(vkUpdateDescriptorSets);
#undef DEV
    fx_vk_host = h;
    return 1;
}
