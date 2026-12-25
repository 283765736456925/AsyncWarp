package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.win32.Win32Util;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.EXTSemaphoreWin32;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkExportSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryRequirementsInfo2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedRequirements;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreGetWin32HandleInfoKHR;

import java.nio.LongBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One zero-copy GL<->Vulkan shared frame slot (RGBA8 color + optional depth + external semaphore).
 *
 * Vulkan allocates optimal-tiling dedicated GPU memory on CMP 40HX and exports OPAQUE_WIN32 handles;
 * OpenGL imports the exact same VRAM allocation via GL_EXT_memory_object_win32 and attaches it to an FBO.
 * Synchronization uses a shared binary semaphore (GL_EXT_semaphore_win32 <-> VK_KHR_external_semaphore_win32).
 */
public final class SharedFrameSlot {
    public final int slotIndex;
    public final int width;
    public final int height;
    public final boolean hasDepth;

    // Vulkan objects
    public final long vkColorImage;
    public final long vkColorMemory;
    public final long vkColorView;
    private final long colorWin32Handle;
    private final long colorAllocSize;

    public final long vkDepthImage;
    public final long vkDepthMemory;
    public final long vkDepthView;
    private final long depthWin32Handle;
    private final long depthAllocSize;

    public final long vkGlDoneSem;
    private final long semWin32Handle;

    // OpenGL imported objects (valid only after importIntoOpenGL on RenderThread)
    private int glColorMemObj;
    private int glColorTex;
    private int glDepthMemObj;
    private int glDepthTex;
    private int glSignalSem;
    private int glBlitFbo;
    private boolean glImported;

    // Synchronization & metadata
    public final AtomicBoolean glDoneSemPending = new AtomicBoolean(false);
    public volatile FramePose pose = FramePose.passthrough(0);
    public volatile long exportTimeNanos = 0L;

    private SharedFrameSlot(
            int slotIndex, int width, int height, boolean hasDepth,
            long vkColorImage, long vkColorMemory, long vkColorView, long colorWin32Handle, long colorAllocSize,
            long vkDepthImage, long vkDepthMemory, long vkDepthView, long depthWin32Handle, long depthAllocSize,
            long vkGlDoneSem, long semWin32Handle
    ) {
        this.slotIndex = slotIndex;
        this.width = width;
        this.height = height;
        this.hasDepth = hasDepth;
        this.vkColorImage = vkColorImage;
        this.vkColorMemory = vkColorMemory;
        this.vkColorView = vkColorView;
        this.colorWin32Handle = colorWin32Handle;
        this.colorAllocSize = colorAllocSize;
        this.vkDepthImage = vkDepthImage;
        this.vkDepthMemory = vkDepthMemory;
        this.vkDepthView = vkDepthView;
        this.depthWin32Handle = depthWin32Handle;
        this.depthAllocSize = depthAllocSize;
        this.vkGlDoneSem = vkGlDoneSem;
        this.semWin32Handle = semWin32Handle;
    }

    public static SharedFrameSlot createVulkanSide(
            VkPhysicalDevice physDev,
            VkDevice device,
            int slotIndex,
            int width,
            int height,
            int vkDepthFormat
    ) {
        long colorImg = 0, colorMem = 0, colorView = 0, colorHandle = 0, colorSize = 0;
        long depthImg = 0, depthMem = 0, depthView = 0, depthHandle = 0, depthSize = 0;
        long sem = 0, semHandle = 0;
        boolean allocateDepth = vkDepthFormat != VK10.VK_FORMAT_UNDEFINED;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Color RGBA8
            long[] colorRes = createExportableImage(
                    physDev, device, width, height,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    stack
            );
            colorImg = colorRes[0];
            colorMem = colorRes[1];
            colorView = colorRes[2];
            colorHandle = colorRes[3];
            colorSize = colorRes[4];

            // Optional depth (for Phase 2 6DoF; allocated & verified cleanly)
            if (allocateDepth) {
                long[] depthRes = createExportableImage(
                        physDev, device, width, height,
                        vkDepthFormat,
                        VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                        VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                        stack
                );
                depthImg = depthRes[0];
                depthMem = depthRes[1];
                depthView = depthRes[2];
                depthHandle = depthRes[3];
                depthSize = depthRes[4];
            }

            // Exportable binary semaphore (GL signals -> VK waits)
            VkExportSemaphoreCreateInfo exportSemCi = VkExportSemaphoreCreateInfo.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO)
                    .handleTypes(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
                    .pNext(exportSemCi.address());
            LongBuffer pSem = stack.mallocLong(1);
            checkVk(VK10.vkCreateSemaphore(device, semCi, null, pSem), "vkCreateSemaphore(slot)");
            sem = pSem.get(0);

            VkSemaphoreGetWin32HandleInfoKHR getSem = VkSemaphoreGetWin32HandleInfoKHR.calloc(stack)
                    .sType(KHRExternalSemaphoreWin32.VK_STRUCTURE_TYPE_SEMAPHORE_GET_WIN32_HANDLE_INFO_KHR)
                    .semaphore(sem)
                    .handleType(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pSemHandle = stack.mallocPointer(1);
            checkVk(KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(device, getSem, pSemHandle),
                    "vkGetSemaphoreWin32HandleKHR(slot)");
            semHandle = pSemHandle.get(0);

            return new SharedFrameSlot(
                    slotIndex, width, height, allocateDepth,
                    colorImg, colorMem, colorView, colorHandle, colorSize,
                    depthImg, depthMem, depthView, depthHandle, depthSize,
                    sem, semHandle
            );
        } catch (RuntimeException e) {
            if (semHandle != 0) Win32Util.closeHandle(semHandle);
            if (sem != 0) VK10.vkDestroySemaphore(device, sem, null);
            if (depthHandle != 0) Win32Util.closeHandle(depthHandle);
            if (depthView != 0) VK10.vkDestroyImageView(device, depthView, null);
            if (depthImg != 0) VK10.vkDestroyImage(device, depthImg, null);
            if (depthMem != 0) VK10.vkFreeMemory(device, depthMem, null);
            if (colorHandle != 0) Win32Util.closeHandle(colorHandle);
            if (colorView != 0) VK10.vkDestroyImageView(device, colorView, null);
            if (colorImg != 0) VK10.vkDestroyImage(device, colorImg, null);
            if (colorMem != 0) VK10.vkFreeMemory(device, colorMem, null);
            throw e;
        }
    }

    /** Must be called on Minecraft's OpenGL RenderThread. */
    public void importIntoOpenGL(int glDepthInternalFormat, int glDepthAttachment) {
        if (glImported) return;
        int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                // drain stale GL errors
            }

            glColorMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
            EXTMemoryObject.glMemoryObjectParameteriEXT(
                    glColorMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                    glColorMemObj, colorAllocSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, colorWin32Handle);
            checkGl("glImportMemoryWin32HandleEXT(color)");

            glColorTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glColorTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            EXTMemoryObject.glTexStorageMem2DEXT(GL11.GL_TEXTURE_2D, 1, GL11.GL_RGBA8, width, height, glColorMemObj, 0L);
            checkGl("glTexStorageMem2DEXT(color)");

            if (hasDepth && depthWin32Handle != 0L) {
                glDepthMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
                EXTMemoryObject.glMemoryObjectParameteriEXT(
                        glDepthMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
                EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                        glDepthMemObj, depthAllocSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, depthWin32Handle);
                checkGl("glImportMemoryWin32HandleEXT(depth)");

                glDepthTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, glDepthTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                EXTMemoryObject.glTexStorageMem2DEXT(
                        GL11.GL_TEXTURE_2D, 1, glDepthInternalFormat, width, height, glDepthMemObj, 0L);
                checkGl("glTexStorageMem2DEXT(depth)");
            }

            glSignalSem = EXTSemaphore.glGenSemaphoresEXT();
            EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
                    glSignalSem, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, semWin32Handle);
            checkGl("glImportSemaphoreWin32HandleEXT(slot)");

            glBlitFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, glBlitFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, glColorTex, 0);
            if (glDepthTex != 0) {
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, glDepthAttachment, GL11.GL_TEXTURE_2D, glDepthTex, 0);
            }
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("SharedFrameSlot FBO incomplete: 0x" + Integer.toHexString(status));
            }
            glImported = true;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    public int getGlBlitFbo() {
        return glBlitFbo;
    }

    public int getGlColorTex() {
        return glColorTex;
    }

    public int getGlDepthTex() {
        return glDepthTex;
    }

    public int getGlSignalSem() {
        return glSignalSem;
    }

    public boolean isGlImported() {
        return glImported;
    }

    /** Must be called on OpenGL RenderThread BEFORE destroyVulkanSide. */
    public void destroyOpenGLSide() {
        if (!glImported) return;
        if (glBlitFbo != 0) {
            GL30.glDeleteFramebuffers(glBlitFbo);
            glBlitFbo = 0;
        }
        if (glSignalSem != 0) {
            EXTSemaphore.glDeleteSemaphoresEXT(glSignalSem);
            glSignalSem = 0;
        }
        if (glDepthTex != 0) {
            GL11.glDeleteTextures(glDepthTex);
            glDepthTex = 0;
        }
        if (glDepthMemObj != 0) {
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glDepthMemObj);
            glDepthMemObj = 0;
        }
        if (glColorTex != 0) {
            GL11.glDeleteTextures(glColorTex);
            glColorTex = 0;
        }
        if (glColorMemObj != 0) {
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glColorMemObj);
            glColorMemObj = 0;
        }
        glImported = false;
    }

    /** Must be called only after Vulkan device idle / no command buffer references this slot. */
    public void destroyVulkanSide(VkDevice device) {
        Win32Util.closeHandle(semWin32Handle);
        if (vkGlDoneSem != 0) VK10.vkDestroySemaphore(device, vkGlDoneSem, null);

        Win32Util.closeHandle(depthWin32Handle);
        if (vkDepthView != 0) VK10.vkDestroyImageView(device, vkDepthView, null);
        if (vkDepthImage != 0) VK10.vkDestroyImage(device, vkDepthImage, null);
        if (vkDepthMemory != 0) VK10.vkFreeMemory(device, vkDepthMemory, null);

        Win32Util.closeHandle(colorWin32Handle);
        if (vkColorView != 0) VK10.vkDestroyImageView(device, vkColorView, null);
        if (vkColorImage != 0) VK10.vkDestroyImage(device, vkColorImage, null);
        if (vkColorMemory != 0) VK10.vkFreeMemory(device, vkColorMemory, null);
    }

    private static long[] createExportableImage(
            VkPhysicalDevice physDev,
            VkDevice device,
            int width,
            int height,
            int vkFormat,
            int vkUsage,
            int aspectMask,
            MemoryStack stack
    ) {
        VkExternalMemoryImageCreateInfo extCi = VkExternalMemoryImageCreateInfo.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
                .handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);

        VkImageCreateInfo imgCi = VkImageCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .pNext(extCi.address())
                .imageType(VK10.VK_IMAGE_TYPE_2D)
                .format(vkFormat)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                .usage(vkUsage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        imgCi.extent().set(width, height, 1);

        LongBuffer pImg = stack.mallocLong(1);
        checkVk(VK10.vkCreateImage(device, imgCi, null, pImg), "vkCreateImage(slot)");
        long img = pImg.get(0);

        VkImageMemoryRequirementsInfo2 reqInfo = VkImageMemoryRequirementsInfo2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2)
                .image(img);
        VkMemoryDedicatedRequirements dedReq = VkMemoryDedicatedRequirements.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS);
        VkMemoryRequirements2 req2 = VkMemoryRequirements2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2)
                .pNext(dedReq.address());
        VK11.vkGetImageMemoryRequirements2(device, reqInfo, req2);

        long allocSize = req2.memoryRequirements().size();
        int memType = findMemoryType(physDev, req2.memoryRequirements().memoryTypeBits(),
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack);

        VkMemoryDedicatedAllocateInfo dedAlloc = VkMemoryDedicatedAllocateInfo.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                .image(img);
        VkExportMemoryAllocateInfo expAlloc = VkExportMemoryAllocateInfo.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO)
                .pNext(dedAlloc.address())
                .handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .pNext(expAlloc.address())
                .allocationSize(allocSize)
                .memoryTypeIndex(memType);

        LongBuffer pMem = stack.mallocLong(1);
        checkVk(VK10.vkAllocateMemory(device, allocInfo, null, pMem), "vkAllocateMemory(slot)");
        long mem = pMem.get(0);
        checkVk(VK10.vkBindImageMemory(device, img, mem, 0L), "vkBindImageMemory(slot)");

        VkMemoryGetWin32HandleInfoKHR getHandle = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
                .sType(KHRExternalMemoryWin32.VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR)
                .memory(mem)
                .handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        PointerBuffer pHandle = stack.mallocPointer(1);
        checkVk(KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(device, getHandle, pHandle),
                "vkGetMemoryWin32HandleKHR(slot)");
        long handle = pHandle.get(0);

        VkImageViewCreateInfo ivCi = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(img)
                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                .format(vkFormat);
        ivCi.subresourceRange()
                .aspectMask(aspectMask)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        LongBuffer pView = stack.mallocLong(1);
        checkVk(VK10.vkCreateImageView(device, ivCi, null, pView), "vkCreateImageView(slot)");
        long view = pView.get(0);

        return new long[]{img, mem, view, handle, allocSize};
    }

    private static int findMemoryType(VkPhysicalDevice physDev, int typeFilter, int props, MemoryStack stack) {
        VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.malloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(physDev, memProps);
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((typeFilter & (1 << i)) != 0
                    && (memProps.memoryTypes(i).propertyFlags() & props) == props) {
                return i;
            }
        }
        throw new IllegalStateException("No Vulkan memory type matching filter=0x"
                + Integer.toHexString(typeFilter) + " props=0x" + Integer.toHexString(props));
    }

    private static void checkVk(int res, String op) {
        if (res != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + res);
        }
    }

    private static void checkGl(String op) {
        int err = GL11.glGetError();
        if (err != GL11.GL_NO_ERROR) {
            throw new IllegalStateException(op + " failed with GL error 0x" + Integer.toHexString(err));
        }
    }
}
