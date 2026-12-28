#include "vk_loader.h"
#include <dlfcn.h>

bool vk_funcs_load(VkFuncs& f) {
    if (f.loaded && f.lib) return true;
    const char* names[] = {"libvulkan.so.1", "libvulkan.so"};
    for (const char* name : names) {
        f.lib = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        if (f.lib) break;
    }
    if (!f.lib) return false;
    f.GetInstanceProcAddr =
        (PFN_vkGetInstanceProcAddr)dlsym(f.lib, "vkGetInstanceProcAddr");
    f.CreateInstance = (PFN_vkCreateInstance)dlsym(f.lib, "vkCreateInstance");
    if (!f.GetInstanceProcAddr || !f.CreateInstance) return false;
    auto enumerate_version = (PFN_vkEnumerateInstanceVersion)dlsym(
        f.lib, "vkEnumerateInstanceVersion");
    uint32_t ver = VK_API_VERSION_1_0;
    if (enumerate_version && enumerate_version(&ver) == VK_SUCCESS &&
        ver >= VK_API_VERSION_1_2) {
        f.api_version = VK_API_VERSION_1_2;
    } else if (enumerate_version && ver >= VK_API_VERSION_1_1) {
        f.api_version = VK_API_VERSION_1_1;
    } else {
        f.api_version = VK_API_VERSION_1_1;
    }
    f.loaded = true;
    return true;
}

#define LOAD_REQUIRED(f, fn)                                            \
    f.fn = (PFN_vk##fn)f.GetInstanceProcAddr(instance, "vk" #fn);       \
    if (!f.fn) return false

#define LOAD_OPTIONAL(f, fn)                                            \
    f.fn = (PFN_vk##fn)f.GetInstanceProcAddr(instance, "vk" #fn)

bool vk_funcs_load_instance(VkFuncs& f, VkInstance instance) {
    LOAD_REQUIRED(f, DestroyInstance);
    LOAD_REQUIRED(f, EnumeratePhysicalDevices);
    LOAD_REQUIRED(f, GetPhysicalDeviceProperties);
    LOAD_REQUIRED(f, GetPhysicalDeviceFeatures);
    LOAD_REQUIRED(f, GetPhysicalDeviceFeatures2);
    LOAD_REQUIRED(f, GetPhysicalDeviceFormatProperties);
    LOAD_REQUIRED(f, GetPhysicalDeviceMemoryProperties);
    LOAD_REQUIRED(f, GetPhysicalDeviceQueueFamilyProperties);
    LOAD_REQUIRED(f, EnumerateDeviceExtensionProperties);
    LOAD_REQUIRED(f, CreateDevice);
    LOAD_REQUIRED(f, GetDeviceProcAddr);
    LOAD_REQUIRED(f, DestroySurfaceKHR);
    LOAD_REQUIRED(f, GetPhysicalDeviceSurfaceSupportKHR);
    LOAD_REQUIRED(f, GetPhysicalDeviceSurfaceCapabilitiesKHR);
    LOAD_REQUIRED(f, GetPhysicalDeviceSurfaceFormatsKHR);
    LOAD_REQUIRED(f, GetPhysicalDeviceSurfacePresentModesKHR);
    LOAD_OPTIONAL(f, CreateAndroidSurfaceKHR);

    LOAD_REQUIRED(f, DestroyDevice);
    LOAD_REQUIRED(f, GetDeviceQueue);
    LOAD_REQUIRED(f, QueueSubmit);
    LOAD_REQUIRED(f, QueueWaitIdle);
    LOAD_REQUIRED(f, DeviceWaitIdle);
    LOAD_REQUIRED(f, CreateCommandPool);
    LOAD_REQUIRED(f, DestroyCommandPool);
    LOAD_REQUIRED(f, AllocateCommandBuffers);
    LOAD_REQUIRED(f, FreeCommandBuffers);
    LOAD_REQUIRED(f, ResetCommandBuffer);
    LOAD_REQUIRED(f, BeginCommandBuffer);
    LOAD_REQUIRED(f, EndCommandBuffer);
    LOAD_REQUIRED(f, CreateFence);
    LOAD_REQUIRED(f, DestroyFence);
    LOAD_REQUIRED(f, ResetFences);
    LOAD_REQUIRED(f, WaitForFences);
    LOAD_REQUIRED(f, GetFenceStatus);
    LOAD_REQUIRED(f, CreateSemaphore);
    LOAD_REQUIRED(f, DestroySemaphore);
    LOAD_REQUIRED(f, CreateImage);
    LOAD_REQUIRED(f, DestroyImage);
    LOAD_REQUIRED(f, GetImageMemoryRequirements);
    LOAD_REQUIRED(f, BindImageMemory);
    LOAD_REQUIRED(f, AllocateMemory);
    LOAD_REQUIRED(f, FreeMemory);
    LOAD_REQUIRED(f, CreateImageView);
    LOAD_REQUIRED(f, DestroyImageView);
    LOAD_REQUIRED(f, CreateSampler);
    LOAD_REQUIRED(f, DestroySampler);
    LOAD_REQUIRED(f, CreateDescriptorSetLayout);
    LOAD_REQUIRED(f, DestroyDescriptorSetLayout);
    LOAD_REQUIRED(f, CreateDescriptorPool);
    LOAD_REQUIRED(f, DestroyDescriptorPool);
    LOAD_REQUIRED(f, AllocateDescriptorSets);
    LOAD_REQUIRED(f, UpdateDescriptorSets);
    LOAD_REQUIRED(f, CreatePipelineLayout);
    LOAD_REQUIRED(f, DestroyPipelineLayout);
    LOAD_REQUIRED(f, CreateShaderModule);
    LOAD_REQUIRED(f, DestroyShaderModule);
    LOAD_REQUIRED(f, CreateRenderPass);
    LOAD_REQUIRED(f, DestroyRenderPass);
    LOAD_REQUIRED(f, CreateFramebuffer);
    LOAD_REQUIRED(f, DestroyFramebuffer);
    LOAD_REQUIRED(f, CreateGraphicsPipelines);
    LOAD_REQUIRED(f, DestroyPipeline);
    LOAD_REQUIRED(f, CmdPipelineBarrier);
    LOAD_REQUIRED(f, CmdBlitImage);
    LOAD_REQUIRED(f, CmdBeginRenderPass);
    LOAD_REQUIRED(f, CmdEndRenderPass);
    LOAD_REQUIRED(f, CmdBindPipeline);
    LOAD_REQUIRED(f, CmdBindDescriptorSets);
    LOAD_REQUIRED(f, CmdSetViewport);
    LOAD_REQUIRED(f, CmdSetScissor);
    LOAD_REQUIRED(f, CmdDraw);
    return true;
}
#undef LOAD_REQUIRED
#undef LOAD_OPTIONAL

bool vk_funcs_load_device_ext(VkFuncs& f, VkDevice device) {
    auto resolve = [&](const char* name) -> void* {
        if (f.GetDeviceProcAddr && device) {
            void* p = (void*)f.GetDeviceProcAddr(device, name);
            if (p) return p;
        }
        return nullptr;
    };
    f.CreateSwapchainKHR = (PFN_vkCreateSwapchainKHR)resolve("vkCreateSwapchainKHR");
    f.DestroySwapchainKHR = (PFN_vkDestroySwapchainKHR)resolve("vkDestroySwapchainKHR");
    f.GetSwapchainImagesKHR = (PFN_vkGetSwapchainImagesKHR)resolve("vkGetSwapchainImagesKHR");
    f.AcquireNextImageKHR = (PFN_vkAcquireNextImageKHR)resolve("vkAcquireNextImageKHR");
    f.QueuePresentKHR = (PFN_vkQueuePresentKHR)resolve("vkQueuePresentKHR");
    f.GetAndroidHardwareBufferPropertiesANDROID =
        (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)resolve(
            "vkGetAndroidHardwareBufferPropertiesANDROID");
    return f.CreateSwapchainKHR && f.DestroySwapchainKHR && f.GetSwapchainImagesKHR &&
           f.AcquireNextImageKHR && f.QueuePresentKHR &&
           f.GetAndroidHardwareBufferPropertiesANDROID;
}
