/*
 * ArmPlay: Vulkan for libretro cores (see vulkanbridge.h).
 */

#include "vulkanbridge.h"

#include <cstring>
#include <unistd.h>
#include <GLES2/gl2ext.h>

#include "log.h"

namespace libretrodroid {

// EGL / GL extension entry points (looked up once)
static PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC pGetNativeClientBuffer = nullptr;
static PFNEGLCREATEIMAGEKHRPROC pCreateImage = nullptr;
static PFNEGLDESTROYIMAGEKHRPROC pDestroyImage = nullptr;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC pImageTargetTexture = nullptr;
static PFNEGLCREATESYNCKHRPROC pCreateSync = nullptr;
static PFNEGLWAITSYNCKHRPROC pWaitSync = nullptr;
static PFNEGLDESTROYSYNCKHRPROC pDestroySync = nullptr;

VulkanBridge& VulkanBridge::get() {
    static VulkanBridge instance;
    return instance;
}

static bool hasExtension(const std::vector<VkExtensionProperties>& list, const char* name) {
    for (auto& e : list) if (strcmp(e.extensionName, name) == 0) return true;
    return false;
}

bool VulkanBridge::init() {
    if (device != VK_NULL_HANDLE) return true;

    pGetNativeClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC) eglGetProcAddress("eglGetNativeClientBufferANDROID");
    pCreateImage = (PFNEGLCREATEIMAGEKHRPROC) eglGetProcAddress("eglCreateImageKHR");
    pDestroyImage = (PFNEGLDESTROYIMAGEKHRPROC) eglGetProcAddress("eglDestroyImageKHR");
    pImageTargetTexture = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC) eglGetProcAddress("glEGLImageTargetTexture2DOES");
    pCreateSync = (PFNEGLCREATESYNCKHRPROC) eglGetProcAddress("eglCreateSyncKHR");
    pWaitSync = (PFNEGLWAITSYNCKHRPROC) eglGetProcAddress("eglWaitSyncKHR");
    pDestroySync = (PFNEGLDESTROYSYNCKHRPROC) eglGetProcAddress("eglDestroySyncKHR");
    if (!pGetNativeClientBuffer || !pCreateImage || !pDestroyImage || !pImageTargetTexture) {
        LOGE("Vulkan bridge: the EGL image extensions are missing");
        return false;
    }

    // the instance (the core says which Vulkan version it wants)
    VkApplicationInfo app {VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "ArmPlay";
    app.pEngineName = "LibretroDroid";
    app.apiVersion = VK_API_VERSION_1_1;
    if (negotiation && negotiation->get_application_info) {
        const VkApplicationInfo* c = negotiation->get_application_info();
        if (c) app = *c;
    }
    if (app.apiVersion < VK_API_VERSION_1_1) app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici {VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app;
    if (vkCreateInstance(&ici, nullptr, &instance) != VK_SUCCESS) { LOGE("Vulkan bridge: no instance"); instance = VK_NULL_HANDLE; return false; }

    uint32_t n = 0;
    vkEnumeratePhysicalDevices(instance, &n, nullptr);
    if (n == 0) { LOGE("Vulkan bridge: no GPU"); destroy(); return false; }
    std::vector<VkPhysicalDevice> gpus(n);
    vkEnumeratePhysicalDevices(instance, &n, gpus.data());
    gpu = gpus[0];

    // what we need on top of the core's needs: sharing pictures with OpenGL through an AHardwareBuffer
    uint32_t en = 0;
    vkEnumerateDeviceExtensionProperties(gpu, nullptr, &en, nullptr);
    std::vector<VkExtensionProperties> avail(en);
    vkEnumerateDeviceExtensionProperties(gpu, nullptr, &en, avail.data());
    if (!hasExtension(avail, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)) {
        LOGE("Vulkan bridge: the GPU can't share buffers with OpenGL");
        destroy(); return false;
    }
    std::vector<const char*> exts;
    for (const char* e : { VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
                           VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME, VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
                           VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME, VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME,
                           VK_KHR_BIND_MEMORY_2_EXTENSION_NAME, VK_KHR_MAINTENANCE1_EXTENSION_NAME,
                           VK_KHR_EXTERNAL_SEMAPHORE_EXTENSION_NAME, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME })
        if (hasExtension(avail, e)) exts.push_back(e);
    foreign = hasExtension(avail, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);

    // the device: the core makes it when it offers to (it knows the extensions and features it wants), else we do
    bool made = false;
    if (negotiation && negotiation->interface_type == RETRO_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_VULKAN && negotiation->create_device) {
        struct retro_vulkan_context ctx {};
        VkPhysicalDeviceFeatures none {};
        made = negotiation->create_device(&ctx, instance, gpu, VK_NULL_HANDLE, vkGetInstanceProcAddr,
                                          exts.data(), (unsigned) exts.size(), nullptr, 0, &none);
        if (made && ctx.device != VK_NULL_HANDLE) {
            device = ctx.device; queue = ctx.queue; queueFamily = ctx.queue_family_index;
            if (ctx.gpu != VK_NULL_HANDLE) gpu = ctx.gpu;
        } else made = false;
        if (!made) LOGE("Vulkan bridge: the core couldn't make its device; making a plain one");
    }
    if (!made && !createOwnDevice(exts)) { destroy(); return false; }

    getAhbProperties = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID) vkGetDeviceProcAddr(device, "vkGetAndroidHardwareBufferPropertiesANDROID");
    if (!getAhbProperties) { LOGE("Vulkan bridge: buffer sharing isn't on"); destroy(); return false; }

    VkCommandPoolCreateInfo pci {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pci.queueFamilyIndex = queueFamily;
    vkCreateCommandPool(device, &pci, nullptr, &pool);
    VkCommandBufferAllocateInfo cai {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool = pool; cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount = RING;
    vkAllocateCommandBuffers(device, &cai, cmds);
    VkFenceCreateInfo fci {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    for (int i = 0; i < RING; i++) { vkCreateFence(device, &fci, nullptr, &fences[i]); fenceUsed[i] = false; }
    ringAt = 0;

    // the GPU-side hand-over (when the phone has it: Android's sync fds, on both sides)
    getSemaphoreFd = (PFN_vkGetSemaphoreFdKHR) vkGetDeviceProcAddr(device, "vkGetSemaphoreFdKHR");
    const char* eglExts = eglQueryString(eglGetCurrentDisplay(), EGL_EXTENSIONS);
    bool eglFence = eglExts && strstr(eglExts, "EGL_ANDROID_native_fence_sync") && strstr(eglExts, "EGL_KHR_wait_sync") && pCreateSync && pWaitSync && pDestroySync;
    if (getSemaphoreFd && eglFence) {
        VkExportSemaphoreCreateInfo esci {VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO};
        esci.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        VkSemaphoreCreateInfo sci {VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        sci.pNext = &esci;
        gpuHandover = vkCreateSemaphore(device, &sci, nullptr, &doneSem) == VK_SUCCESS;
    }
    LOGI("Vulkan bridge: GPU-side hand-over %s", gpuHandover ? "on" : "off (the CPU waits for each frame)");

    iface = {};
    iface.interface_type = RETRO_HW_RENDER_INTERFACE_VULKAN;
    iface.interface_version = RETRO_HW_RENDER_INTERFACE_VULKAN_VERSION;
    iface.handle = this;
    iface.instance = instance;
    iface.gpu = gpu;
    iface.device = device;
    iface.get_device_proc_addr = vkGetDeviceProcAddr;
    iface.get_instance_proc_addr = vkGetInstanceProcAddr;
    iface.queue = queue;
    iface.queue_index = queueFamily;
    iface.set_image = cbSetImage;
    iface.get_sync_index = cbGetSyncIndex;
    iface.get_sync_index_mask = cbGetSyncIndexMask;
    iface.set_command_buffers = cbSetCommandBuffers;
    iface.wait_sync_index = cbWaitSyncIndex;
    iface.lock_queue = cbLockQueue;
    iface.unlock_queue = cbUnlockQueue;
    iface.set_signal_semaphore = cbSetSignalSemaphore;

    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu, &props);
    LOGI("Vulkan bridge: ready on %s (Vulkan %u.%u)", props.deviceName, VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion));
    return true;
}

bool VulkanBridge::createOwnDevice(const std::vector<const char*>& exts) {
    uint32_t qn = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qn, nullptr);
    std::vector<VkQueueFamilyProperties> qf(qn);
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qn, qf.data());
    int family = -1;
    for (uint32_t i = 0; i < qn; i++) if (qf[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) { family = (int) i; break; }
    if (family < 0) { LOGE("Vulkan bridge: no graphics queue"); return false; }
    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci {VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qci.queueFamilyIndex = (uint32_t) family; qci.queueCount = 1; qci.pQueuePriorities = &prio;
    VkPhysicalDeviceFeatures feats {};
    vkGetPhysicalDeviceFeatures(gpu, &feats);
    VkDeviceCreateInfo dci {VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.queueCreateInfoCount = 1; dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = (uint32_t) exts.size(); dci.ppEnabledExtensionNames = exts.data();
    dci.pEnabledFeatures = &feats;
    if (vkCreateDevice(gpu, &dci, nullptr, &device) != VK_SUCCESS) { LOGE("Vulkan bridge: no device"); device = VK_NULL_HANDLE; return false; }
    queueFamily = (uint32_t) family;
    vkGetDeviceQueue(device, queueFamily, 0, &queue);
    return true;
}

uint32_t VulkanBridge::memoryType(uint32_t bits, VkMemoryPropertyFlags want) const {
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(gpu, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) if (bits & (1u << i)) return i;
    return 0;
}

// the shared buffer, as big as the frame (made again when the frame grows, or when OpenGL's context is new)
bool VulkanBridge::ensureTarget(unsigned width, unsigned height) {
    EGLContext cur = eglGetCurrentContext();
    if (target != VK_NULL_HANDLE && width <= targetW && height <= targetH && cur == glContext) return true;
    freeTarget();

    AHardwareBuffer_Desc desc {};
    desc.width = width; desc.height = height; desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT;
    if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) { LOGE("Vulkan bridge: no shared buffer"); ahb = nullptr; return false; }

    VkAndroidHardwareBufferFormatPropertiesANDROID fmt {VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID ap {VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID};
    ap.pNext = &fmt;
    if (getAhbProperties(device, ahb, &ap) != VK_SUCCESS) { LOGE("Vulkan bridge: buffer properties"); freeTarget(); return false; }

    VkExternalMemoryImageCreateInfo ext {VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkImageCreateInfo ici {VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ici.pNext = &ext;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = VK_FORMAT_R8G8B8A8_UNORM;
    ici.extent = { width, height, 1 };
    ici.mipLevels = 1; ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(device, &ici, nullptr, &target) != VK_SUCCESS) { LOGE("Vulkan bridge: shared image"); target = VK_NULL_HANDLE; freeTarget(); return false; }

    VkImportAndroidHardwareBufferInfoANDROID imp {VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID};
    imp.buffer = ahb;
    VkMemoryDedicatedAllocateInfo ded {VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
    ded.pNext = &imp; ded.image = target;
    VkMemoryAllocateInfo mai {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    mai.pNext = &ded;
    mai.allocationSize = ap.allocationSize;
    mai.memoryTypeIndex = memoryType(ap.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (vkAllocateMemory(device, &mai, nullptr, &targetMemory) != VK_SUCCESS) { LOGE("Vulkan bridge: shared memory"); targetMemory = VK_NULL_HANDLE; freeTarget(); return false; }
    vkBindImageMemory(device, target, targetMemory, 0);

    // the same buffer as an OpenGL texture, in a framebuffer to copy from
    eglDisplay = eglGetCurrentDisplay();
    EGLClientBuffer cb = pGetNativeClientBuffer(ahb);
    EGLint attrs[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
    eglImage = pCreateImage(eglDisplay, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, attrs);
    if (eglImage == EGL_NO_IMAGE_KHR) { LOGE("Vulkan bridge: EGL image"); freeTarget(); return false; }
    glGenTextures(1, &glTexture);
    glBindTexture(GL_TEXTURE_2D, glTexture);
    pImageTargetTexture(GL_TEXTURE_2D, (GLeglImageOES) eglImage);
    glBindTexture(GL_TEXTURE_2D, 0);
    glGenFramebuffers(1, &readFbo);
    glBindFramebuffer(GL_FRAMEBUFFER, readFbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glTexture, 0);
    GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (st != GL_FRAMEBUFFER_COMPLETE) { LOGE("Vulkan bridge: framebuffer 0x%x", st); freeTarget(); return false; }

    glContext = cur;
    targetW = width; targetH = height; targetFresh = true;
    LOGI("Vulkan bridge: shared buffer %ux%u", width, height);
    return true;
}

void VulkanBridge::freeTarget() {
    bool sameContext = glContext != EGL_NO_CONTEXT && eglGetCurrentContext() == glContext;
    if (glDone) { if (sameContext) glDeleteSync(glDone); glDone = nullptr; }
    if (sameContext) {
        if (readFbo) glDeleteFramebuffers(1, &readFbo);
        if (glTexture) glDeleteTextures(1, &glTexture);
    }
    readFbo = 0; glTexture = 0;
    if (eglImage != EGL_NO_IMAGE_KHR && pDestroyImage) pDestroyImage(eglDisplay, eglImage);
    eglImage = EGL_NO_IMAGE_KHR;
    if (device != VK_NULL_HANDLE) {
        if (target != VK_NULL_HANDLE) vkDestroyImage(device, target, nullptr);
        if (targetMemory != VK_NULL_HANDLE) vkFreeMemory(device, targetMemory, nullptr);
    }
    target = VK_NULL_HANDLE; targetMemory = VK_NULL_HANDLE;
    if (ahb) { AHardwareBuffer_release(ahb); ahb = nullptr; }
    targetW = targetH = 0; glContext = EGL_NO_CONTEXT;
}

bool VulkanBridge::present(unsigned width, unsigned height, unsigned targetFbo) {
    if (device == VK_NULL_HANDLE || !haveImage || width == 0 || height == 0) return false;
    if (!ensureTarget(width, height)) return false;

    // OpenGL must be done reading the shared buffer (last frame's copy) before Vulkan writes it again
    if (glDone) { glClientWaitSync(glDone, GL_SYNC_FLUSH_COMMANDS_BIT, 100000000); glDeleteSync(glDone); glDone = nullptr; }

    VkCommandBuffer cmd = cmds[ringAt];
    VkFence fence = fences[ringAt];
    if (fenceUsed[ringAt]) { vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull); vkResetFences(device, 1, &fence); fenceUsed[ringAt] = false; }          // (two frames ago: long done)

    VkImage src = image.create_info.image;
    VkImageLayout srcLayout = image.image_layout == VK_IMAGE_LAYOUT_UNDEFINED ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : image.image_layout;
    VkImageSubresourceRange range { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

    vkResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &bi);

    VkImageMemoryBarrier toCopy[2] {};
    toCopy[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    toCopy[0].srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    toCopy[0].dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    toCopy[0].oldLayout = srcLayout;
    toCopy[0].newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    toCopy[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toCopy[0].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toCopy[0].image = src;
    toCopy[0].subresourceRange = range;
    toCopy[1].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    toCopy[1].srcAccessMask = 0;
    toCopy[1].dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    toCopy[1].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;          // (the whole copy area is written, so what was there doesn't matter)
    toCopy[1].newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    toCopy[1].srcQueueFamilyIndex = (targetFresh || !foreign) ? VK_QUEUE_FAMILY_IGNORED : VK_QUEUE_FAMILY_FOREIGN_EXT;          // (back from OpenGL)
    toCopy[1].dstQueueFamilyIndex = (targetFresh || !foreign) ? VK_QUEUE_FAMILY_IGNORED : queueFamily;
    toCopy[1].image = target;
    toCopy[1].subresourceRange = range;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, toCopy);

    VkImageBlit blit {};
    blit.srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
    blit.srcOffsets[1] = { (int32_t) width, (int32_t) height, 1 };
    blit.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
    blit.dstOffsets[1] = { (int32_t) width, (int32_t) height, 1 };
    vkCmdBlitImage(cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, VK_FILTER_NEAREST);

    VkImageMemoryBarrier back[2] {};
    back[0] = toCopy[0];
    back[0].srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    back[0].dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    back[0].oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    back[0].newLayout = srcLayout;
    back[1] = toCopy[1];
    back[1].srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    back[1].dstAccessMask = 0;
    back[1].oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    back[1].newLayout = VK_IMAGE_LAYOUT_GENERAL;
    back[1].srcQueueFamilyIndex = foreign ? queueFamily : VK_QUEUE_FAMILY_IGNORED;          // handed over to OpenGL
    back[1].dstQueueFamilyIndex = foreign ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_IGNORED;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 2, back);
    vkEndCommandBuffer(cmd);
    targetFresh = false;

    std::vector<VkCommandBuffer> all(coreCommands);
    all.push_back(cmd);
    std::vector<VkPipelineStageFlags> stages(waitSemaphores.size(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
    VkSubmitInfo si {VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = (uint32_t) waitSemaphores.size();
    si.pWaitSemaphores = waitSemaphores.data();
    si.pWaitDstStageMask = stages.data();
    si.commandBufferCount = (uint32_t) all.size();
    si.pCommandBuffers = all.data();
    VkSemaphore signals[2]; uint32_t ns = 0;
    if (signalSemaphore != VK_NULL_HANDLE) signals[ns++] = signalSemaphore;
    if (gpuHandover) signals[ns++] = doneSem;
    si.signalSemaphoreCount = ns; si.pSignalSemaphores = ns ? signals : nullptr;
    VkResult r;
    {
        std::lock_guard<std::recursive_mutex> l(queueLock);
        r = vkQueueSubmit(queue, 1, &si, fence);
    }
    waitSemaphores.clear(); coreCommands.clear(); signalSemaphore = VK_NULL_HANDLE;
    if (r != VK_SUCCESS) { LOGE("Vulkan bridge: submit failed %d", r); return false; }
    fenceUsed[ringAt] = true; ringAt = (ringAt + 1) % RING;

    // OpenGL's GPU waits for the copy to land (not the CPU); without the hand-over, the CPU waits instead
    bool waited = false;
    if (gpuHandover) {
        VkSemaphoreGetFdInfoKHR gi {VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR};
        gi.semaphore = doneSem; gi.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        int fd = -1;
        if (getSemaphoreFd(device, &gi, &fd) == VK_SUCCESS) {
            if (fd < 0) waited = true;          // (already signalled)
            else {
                EGLint attrs[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, fd, EGL_NONE };
                EGLSyncKHR sync = pCreateSync(eglGetCurrentDisplay(), EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);          // (EGL owns the fd now)
                if (sync != EGL_NO_SYNC_KHR) { pWaitSync(eglGetCurrentDisplay(), sync, 0); pDestroySync(eglGetCurrentDisplay(), sync); waited = true; }
                else close(fd);
            }
        }
        if (!waited) { gpuHandover = false; LOGE("Vulkan bridge: GPU-side hand-over failed; the CPU waits from now on"); }
    }
    if (!waited) { vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull); vkResetFences(device, 1, &fence); fenceUsed[(ringAt + RING - 1) % RING] = false; }

    // into LibretroDroid's own framebuffer, where the rest of the picture's path takes over as for any OpenGL core
    glBindFramebuffer(GL_READ_FRAMEBUFFER, readFbo);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
    // black around the frame first: the framebuffer can be bigger than the frame, and smoothing the picture as it's scaled up reaches a
    // pixel past the frame's edge (whatever was left there showed as a pale fringe along the edges)
    // (only when the framebuffer or the frame's size changes: clearing a big framebuffer every frame costs time at high resolutions)
    if (targetFbo != clearedFbo || width != clearedW || height != clearedH) {
        GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        if (scissor) glDisable(GL_SCISSOR_TEST);
        GLfloat cc[4]; glGetFloatv(GL_COLOR_CLEAR_VALUE, cc);
        glClearColor(0.f, 0.f, 0.f, 1.f);
        glClear(GL_COLOR_BUFFER_BIT);
        glClearColor(cc[0], cc[1], cc[2], cc[3]);
        if (scissor) glEnable(GL_SCISSOR_TEST);
        clearedFbo = targetFbo; clearedW = width; clearedH = height;
    }
    glBlitFramebuffer(0, 0, (GLint) width, (GLint) height, 0, 0, (GLint) width, (GLint) height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    glDone = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    return true;
}

void VulkanBridge::destroy() {
    if (device != VK_NULL_HANDLE) vkDeviceWaitIdle(device);
    freeTarget();
    if (device != VK_NULL_HANDLE) {
        for (int i = 0; i < RING; i++) if (fences[i] != VK_NULL_HANDLE) vkDestroyFence(device, fences[i], nullptr);
        if (doneSem != VK_NULL_HANDLE) vkDestroySemaphore(device, doneSem, nullptr);
        if (pool != VK_NULL_HANDLE) vkDestroyCommandPool(device, pool, nullptr);
        if (negotiation && negotiation->destroy_device) negotiation->destroy_device();
        vkDestroyDevice(device, nullptr);          // (the frontend owns the device, even when the core made it)
    }
    for (int i = 0; i < RING; i++) { fences[i] = VK_NULL_HANDLE; cmds[i] = VK_NULL_HANDLE; fenceUsed[i] = false; }
    doneSem = VK_NULL_HANDLE; gpuHandover = false; getSemaphoreFd = nullptr; clearedFbo = clearedW = clearedH = 0;
    pool = VK_NULL_HANDLE; device = VK_NULL_HANDLE; queue = VK_NULL_HANDLE;
    if (instance != VK_NULL_HANDLE) vkDestroyInstance(instance, nullptr);
    instance = VK_NULL_HANDLE; gpu = VK_NULL_HANDLE;
    haveImage = false; waitSemaphores.clear(); coreCommands.clear(); signalSemaphore = VK_NULL_HANDLE;
    negotiation = nullptr;
    iface = {};
}

// ---------- the core's calls ----------
void VulkanBridge::cbSetImage(void* h, const struct retro_vulkan_image* img, uint32_t numSemaphores, const VkSemaphore* semaphores, uint32_t) {
    auto* b = static_cast<VulkanBridge*>(h);
    if (!img) { b->haveImage = false; return; }
    b->image = *img; b->haveImage = true;
    b->waitSemaphores.assign(semaphores, semaphores + numSemaphores);
}
uint32_t VulkanBridge::cbGetSyncIndex(void*) { return 0; }
uint32_t VulkanBridge::cbGetSyncIndexMask(void*) { return 1; }          // (each frame is finished before the next starts: one is enough)
void VulkanBridge::cbSetCommandBuffers(void* h, uint32_t num, const VkCommandBuffer* c) {
    auto* b = static_cast<VulkanBridge*>(h);
    b->coreCommands.assign(c, c + num);
}
void VulkanBridge::cbWaitSyncIndex(void*) { }          // (present() already waited for the frame)
void VulkanBridge::cbLockQueue(void* h) { static_cast<VulkanBridge*>(h)->queueLock.lock(); }
void VulkanBridge::cbUnlockQueue(void* h) { static_cast<VulkanBridge*>(h)->queueLock.unlock(); }
void VulkanBridge::cbSetSignalSemaphore(void* h, VkSemaphore s) { static_cast<VulkanBridge*>(h)->signalSemaphore = s; }

}
