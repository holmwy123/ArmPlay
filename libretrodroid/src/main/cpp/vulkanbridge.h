/*
 * ArmPlay: Vulkan for libretro cores that draw with Vulkan (Azahar's 3DS, and later others).
 *
 * The core renders with Vulkan as it would in RetroArch: LibretroDroid makes the Vulkan instance and device
 * (letting the core add what it needs through its negotiation interface) and hands it the
 * retro_hw_render_interface_vulkan. Each finished frame is then copied into a buffer that Vulkan and
 * OpenGL ES share (an AHardwareBuffer), and from there into LibretroDroid's usual OpenGL framebuffer.
 * So everything after that point (shaders, layouts, the bottom-screen copy, Cast) works unchanged.
 */

#ifndef LIBRETRODROID_VULKANBRIDGE_H
#define LIBRETRODROID_VULKANBRIDGE_H

#include <vulkan/vulkan.h>
#include <android/hardware_buffer.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <mutex>
#include <vector>

#include "libretro.h"
#include "libretro_vulkan.h"

namespace libretrodroid {

class VulkanBridge {
public:
    static VulkanBridge& get();

    /** the core's RETRO_ENVIRONMENT_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE (may be null) */
    void setNegotiation(const struct retro_hw_render_context_negotiation_interface_vulkan* n) { negotiation = n; }
    /** makes the instance and device (on the GL thread, before the core's context_reset): false if Vulkan can't be used */
    bool init();
    /** frees everything (after the core's context_destroy and unload) */
    void destroy();
    bool active() const { return device != VK_NULL_HANDLE; }
    const struct retro_hw_render_interface_vulkan* interface() const { return &iface; }

    /** from the video callback, on the GL thread: the core's last image, width x height, into the OpenGL framebuffer targetFbo */
    bool present(unsigned width, unsigned height, unsigned targetFbo);

private:
    VulkanBridge() = default;

    // the core's interface calls
    static void cbSetImage(void* h, const struct retro_vulkan_image* image, uint32_t numSemaphores, const VkSemaphore* semaphores, uint32_t srcQueueFamily);
    static uint32_t cbGetSyncIndex(void* h);
    static uint32_t cbGetSyncIndexMask(void* h);
    static void cbSetCommandBuffers(void* h, uint32_t num, const VkCommandBuffer* cmd);
    static void cbWaitSyncIndex(void* h);
    static void cbLockQueue(void* h);
    static void cbUnlockQueue(void* h);
    static void cbSetSignalSemaphore(void* h, VkSemaphore semaphore);

    bool createOwnDevice(const std::vector<const char*>& exts);
    bool ensureTarget(unsigned width, unsigned height);
    void freeTarget();
    uint32_t memoryType(uint32_t bits, VkMemoryPropertyFlags want) const;

    const struct retro_hw_render_context_negotiation_interface_vulkan* negotiation = nullptr;
    struct retro_hw_render_interface_vulkan iface {};

    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice gpu = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    bool foreign = false;          // VK_EXT_queue_family_foreign: the shared buffer is formally handed to and from OpenGL
    VkCommandPool pool = VK_NULL_HANDLE;
    // two of each, used in turn: a frame's copy can still be on the GPU while the next frame is recorded
    static const int RING = 2;
    VkCommandBuffer cmds[RING] {};
    VkFence fences[RING] {};
    bool fenceUsed[RING] {};
    int ringAt = 0;
    // the GPU-side hand-over to OpenGL: Vulkan signals a semaphore exported as a sync fd, OpenGL's GPU waits on it
    // (the CPU never waits for the frame to finish, so the next frame's emulation overlaps this one's drawing)
    VkSemaphore doneSem = VK_NULL_HANDLE;
    bool gpuHandover = false;
    PFN_vkGetSemaphoreFdKHR getSemaphoreFd = nullptr;
    unsigned clearedFbo = 0, clearedW = 0, clearedH = 0;
    std::recursive_mutex queueLock;

    // what the core handed over for the frame
    bool haveImage = false;
    struct retro_vulkan_image image {};
    std::vector<VkSemaphore> waitSemaphores;
    std::vector<VkCommandBuffer> coreCommands;
    VkSemaphore signalSemaphore = VK_NULL_HANDLE;

    // the shared buffer: an AHardwareBuffer seen by Vulkan as an image and by OpenGL ES as a texture
    AHardwareBuffer* ahb = nullptr;
    VkImage target = VK_NULL_HANDLE;
    VkDeviceMemory targetMemory = VK_NULL_HANDLE;
    unsigned targetW = 0, targetH = 0;
    bool targetFresh = true;
    EGLImageKHR eglImage = EGL_NO_IMAGE_KHR;
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLContext glContext = EGL_NO_CONTEXT;
    GLuint glTexture = 0;
    GLuint readFbo = 0;
    GLsync glDone = nullptr;

    PFN_vkGetAndroidHardwareBufferPropertiesANDROID getAhbProperties = nullptr;
};

}

#endif //LIBRETRODROID_VULKANBRIDGE_H
