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
import org.lwjgl.vulkan.VkFenceCreateInfo;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One zero-copy GL<->Vulkan shared frame slot for Phase 2 (6DoF + Overscan + Hand/HUD separation):
 *  - worldColor   (RGBA8, worldW x worldH)   : overscanned 3D world color
 *  - worldDepth   (D32F / D32F_S8, worldW x worldH) : overscanned 3D world depth
 *  - overlayColor (RGBA8, winW x winH)       : native-resolution premultiplied Hand + 2D HUD (or full menu frame)
 *  - vkGlDoneSem  (external binary semaphore): GL signals after blitting -> VK waits before warp
 */
public final class SharedFrameSlot {
    public static final int STATE_FREE = 0;
    public static final int STATE_GL_PENDING_SUBMIT = 1;
    public static final int STATE_VK_WATCHING = 2;
    public static final int STATE_READY = 3;
    public static final int STATE_GL_WRITING = 4;

    public final int slotIndex;
    public final int worldWidth;
    public final int worldHeight;
    public final int overlayWidth;
    public final int overlayHeight;
    public final boolean hasDepth;
    public final boolean hasStencil;

    // Vulkan objects: World Color (overscan)
    public final long vkWorldColorImage;
    public final long vkWorldColorMemory;
    public final long vkWorldColorView;
    private final long worldColorWin32Handle;
    private final long worldColorAllocSize;

    // Vulkan objects: World Depth (overscan)
    public final long vkWorldDepthImage;
    public final long vkWorldDepthMemory;
    public final long vkWorldDepthView;
    private final long worldDepthWin32Handle;
    private final long worldDepthAllocSize;

    // Vulkan objects: Overlay Color (native window res: Hand + 2D HUD, or full passthrough frame)
    public final long vkOverlayColorImage;
    public final long vkOverlayColorMemory;
    public final long vkOverlayColorView;
    private final long overlayColorWin32Handle;
    private final long overlayColorAllocSize;

    // External GL -> VK sync semaphore & per-slot completion fence
    public final long vkGlDoneSem;
    public final long vkReadyFence;
    private final long semWin32Handle;

    // OpenGL imported objects (valid only after importIntoOpenGL on RenderThread)
    private int glWorldColorMemObj;
    private int glWorldColorTex;
    private int glWorldDepthMemObj;
    private int glWorldDepthTex;
    private int glOverlayColorMemObj;
    private int glOverlayColorTex;
    private int glSignalSem;
    private int glWorldBlitFbo;
    private int glOverlayBlitFbo;
    private boolean glImported;

    // Synchronization & metadata
    public final AtomicInteger state = new AtomicInteger(STATE_FREE);
    public volatile long publishSeq = 0L;
    public volatile boolean presentedAtLeastOnce = false;
    public volatile FramePose pose = FramePose.passthrough(0, 1, 1, 0L);
    public volatile long exportTimeNanos = 0L;

    private SharedFrameSlot(
            int slotIndex,
            int worldWidth, int worldHeight,
            int overlayWidth, int overlayHeight,
            boolean hasDepth, boolean hasStencil,
            long vkWorldColorImage, long vkWorldColorMemory, long vkWorldColorView, long worldColorWin32Handle, long worldColorAllocSize,
            long vkWorldDepthImage, long vkWorldDepthMemory, long vkWorldDepthView, long worldDepthWin32Handle, long worldDepthAllocSize,
            long vkOverlayColorImage, long vkOverlayColorMemory, long vkOverlayColorView, long overlayColorWin32Handle, long overlayColorAllocSize,
            long vkGlDoneSem, long vkReadyFence, long semWin32Handle
    ) {
        this.slotIndex = slotIndex;
        this.worldWidth = worldWidth;
        this.worldHeight = worldHeight;
        this.overlayWidth = overlayWidth;
        this.overlayHeight = overlayHeight;
        this.hasDepth = hasDepth;
        this.hasStencil = hasStencil;
        this.vkWorldColorImage = vkWorldColorImage;
        this.vkWorldColorMemory = vkWorldColorMemory;
        this.vkWorldColorView = vkWorldColorView;
        this.worldColorWin32Handle = worldColorWin32Handle;
        this.worldColorAllocSize = worldColorAllocSize;
        this.vkWorldDepthImage = vkWorldDepthImage;
        this.vkWorldDepthMemory = vkWorldDepthMemory;
        this.vkWorldDepthView = vkWorldDepthView;
        this.worldDepthWin32Handle = worldDepthWin32Handle;
        this.worldDepthAllocSize = worldDepthAllocSize;
        this.vkOverlayColorImage = vkOverlayColorImage;
        this.vkOverlayColorMemory = vkOverlayColorMemory;
        this.vkOverlayColorView = vkOverlayColorView;
        this.overlayColorWin32Handle = overlayColorWin32Handle;
        this.overlayColorAllocSize = overlayColorAllocSize;
        this.vkGlDoneSem = vkGlDoneSem;
        this.vkReadyFence = vkReadyFence;
        this.semWin32Handle = semWin32Handle;
    }

    public static SharedFrameSlot createVulkanSide(
            VkPhysicalDevice physDev,
            VkDevice device,
            int slotIndex,
            int worldWidth,
            int worldHeight,
            int overlayWidth,
            int overlayHeight,
            boolean stencilDepth
    ) {
        long wColorImg = 0, wColorMem = 0, wColorView = 0, wColorHandle = 0, wColorSize = 0;
        long wDepthImg = 0, wDepthMem = 0, wDepthView = 0, wDepthHandle = 0, wDepthSize = 0;
        long oColorImg = 0, oColorMem = 0, oColorView = 0, oColorHandle = 0, oColorSize = 0;
        long sem = 0, readyFence = 0, semHandle = 0;

        int vkDepthFmt = stencilDepth ? VK10.VK_FORMAT_D32_SFLOAT_S8_UINT : VK10.VK_FORMAT_D32_SFLOAT;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 1. Overscanned World Color RGBA8
            long[] wColorRes = createExportableImage(
                    physDev, device, worldWidth, worldHeight,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    stack
            );
            wColorImg = wColorRes[0];
            wColorMem = wColorRes[1];
            wColorView = wColorRes[2];
            wColorHandle = wColorRes[3];
            wColorSize = wColorRes[4];

            // 2. Overscanned World Depth D32F (or D32F_S8)
            long[] wDepthRes = createExportableImage(
                    physDev, device, worldWidth, worldHeight,
                    vkDepthFmt,
                    VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                    stack
            );
            wDepthImg = wDepthRes[0];
            wDepthMem = wDepthRes[1];
            wDepthView = wDepthRes[2];
            wDepthHandle = wDepthRes[3];
            wDepthSize = wDepthRes[4];

            // 3. Native-resolution Overlay Color RGBA8 (Hand + 2D HUD, or full menu frame)
            long[] oColorRes = createExportableImage(
                    physDev, device, overlayWidth, overlayHeight,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    stack
            );
            oColorImg = oColorRes[0];
            oColorMem = oColorRes[1];
            oColorView = oColorRes[2];
            oColorHandle = oColorRes[3];
            oColorSize = oColorRes[4];

            // 4. Exportable binary semaphore (GL signals -> VK waits)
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

            // 5. Per-slot unsignaled fence for non-blocking GL->VK completion promotion
            VkFenceCreateInfo fenceCi = VkFenceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            LongBuffer pFence = stack.mallocLong(1);
            checkVk(VK10.vkCreateFence(device, fenceCi, null, pFence), "vkCreateFence(slot)");
            readyFence = pFence.get(0);

            return new SharedFrameSlot(
                    slotIndex,
                    worldWidth, worldHeight,
                    overlayWidth, overlayHeight,
                    true, stencilDepth,
                    wColorImg, wColorMem, wColorView, wColorHandle, wColorSize,
                    wDepthImg, wDepthMem, wDepthView, wDepthHandle, wDepthSize,
                    oColorImg, oColorMem, oColorView, oColorHandle, oColorSize,
                    sem, readyFence, semHandle
            );
        } catch (RuntimeException e) {
            if (readyFence != 0) VK10.vkDestroyFence(device, readyFence, null);
            if (semHandle != 0) Win32Util.closeHandle(semHandle);
            if (sem != 0) VK10.vkDestroySemaphore(device, sem, null);
            if (oColorHandle != 0) Win32Util.closeHandle(oColorHandle);
            if (oColorView != 0) VK10.vkDestroyImageView(device, oColorView, null);
            if (oColorImg != 0) VK10.vkDestroyImage(device, oColorImg, null);
            if (oColorMem != 0) VK10.vkFreeMemory(device, oColorMem, null);
            if (wDepthHandle != 0) Win32Util.closeHandle(wDepthHandle);
            if (wDepthView != 0) VK10.vkDestroyImageView(device, wDepthView, null);
            if (wDepthImg != 0) VK10.vkDestroyImage(device, wDepthImg, null);
            if (wDepthMem != 0) VK10.vkFreeMemory(device, wDepthMem, null);
            if (wColorHandle != 0) Win32Util.closeHandle(wColorHandle);
            if (wColorView != 0) VK10.vkDestroyImageView(device, wColorView, null);
            if (wColorImg != 0) VK10.vkDestroyImage(device, wColorImg, null);
            if (wColorMem != 0) VK10.vkFreeMemory(device, wColorMem, null);
            throw e;
        }
    }

    /** Must be called on Minecraft's OpenGL RenderThread. */
    public void importIntoOpenGL() {
        if (glImported) return;
        int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                // drain stale GL errors
            }

            // 1. World Color
            glWorldColorMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
            EXTMemoryObject.glMemoryObjectParameteriEXT(
                    glWorldColorMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                    glWorldColorMemObj, worldColorAllocSize,
                    EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, worldColorWin32Handle);
            checkGl("glImportMemoryWin32HandleEXT(worldColor)");

            glWorldColorTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glWorldColorTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            EXTMemoryObject.glTexStorageMem2DEXT(
                    GL11.GL_TEXTURE_2D, 1, GL11.GL_RGBA8, worldWidth, worldHeight, glWorldColorMemObj, 0L);
            checkGl("glTexStorageMem2DEXT(worldColor)");

            // 2. World Depth
            int glDepthInternalFmt = hasStencil ? GL30.GL_DEPTH32F_STENCIL8 : GL30.GL_DEPTH_COMPONENT32F;
            int glDepthAttachment = hasStencil ? GL30.GL_DEPTH_STENCIL_ATTACHMENT : GL30.GL_DEPTH_ATTACHMENT;

            glWorldDepthMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
            EXTMemoryObject.glMemoryObjectParameteriEXT(
                    glWorldDepthMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                    glWorldDepthMemObj, worldDepthAllocSize,
                    EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, worldDepthWin32Handle);
            checkGl("glImportMemoryWin32HandleEXT(worldDepth)");

            glWorldDepthTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glWorldDepthTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            EXTMemoryObject.glTexStorageMem2DEXT(
                    GL11.GL_TEXTURE_2D, 1, glDepthInternalFmt, worldWidth, worldHeight, glWorldDepthMemObj, 0L);
            checkGl("glTexStorageMem2DEXT(worldDepth)");

            // 3. Overlay Color
            glOverlayColorMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
            EXTMemoryObject.glMemoryObjectParameteriEXT(
                    glOverlayColorMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                    glOverlayColorMemObj, overlayColorAllocSize,
                    EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, overlayColorWin32Handle);
            checkGl("glImportMemoryWin32HandleEXT(overlayColor)");

            glOverlayColorTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glOverlayColorTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            EXTMemoryObject.glTexStorageMem2DEXT(
                    GL11.GL_TEXTURE_2D, 1, GL11.GL_RGBA8, overlayWidth, overlayHeight, glOverlayColorMemObj, 0L);
            checkGl("glTexStorageMem2DEXT(overlayColor)");

            // 4. External Semaphore
            glSignalSem = EXTSemaphore.glGenSemaphoresEXT();
            EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
                    glSignalSem, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, semWin32Handle);
            checkGl("glImportSemaphoreWin32HandleEXT(slot)");

            // 5. World Blit FBO (Color + Depth)
            glWorldBlitFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, glWorldBlitFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, glWorldColorTex, 0);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, glDepthAttachment, GL11.GL_TEXTURE_2D, glWorldDepthTex, 0);
            int wStatus = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (wStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("SharedFrameSlot world FBO incomplete: 0x" + Integer.toHexString(wStatus));
            }

            // 6. Overlay Blit FBO (Color)
            glOverlayBlitFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, glOverlayBlitFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, glOverlayColorTex, 0);
            int oStatus = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (oStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("SharedFrameSlot overlay FBO incomplete: 0x" + Integer.toHexString(oStatus));
            }

            glImported = true;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    public int getGlWorldBlitFbo() {
        return glWorldBlitFbo;
    }

    public int getGlOverlayBlitFbo() {
        return glOverlayBlitFbo;
    }

    public int getGlWorldColorTex() {
        return glWorldColorTex;
    }

    public int getGlWorldDepthTex() {
        return glWorldDepthTex;
    }

    public int getGlOverlayColorTex() {
        return glOverlayColorTex;
    }

    public int getGlSignalSem() {
        return glSignalSem;
    }

    /** Must be called on OpenGL RenderThread BEFORE destroyVulkanSide. */
    public void destroyOpenGLSide() {
        if (!glImported) return;
        if (glOverlayBlitFbo != 0) {
            GL30.glDeleteFramebuffers(glOverlayBlitFbo);
            glOverlayBlitFbo = 0;
        }
        if (glWorldBlitFbo != 0) {
            GL30.glDeleteFramebuffers(glWorldBlitFbo);
            glWorldBlitFbo = 0;
        }
        if (glSignalSem != 0) {
            EXTSemaphore.glDeleteSemaphoresEXT(glSignalSem);
            glSignalSem = 0;
        }
        if (glOverlayColorTex != 0) {
            GL11.glDeleteTextures(glOverlayColorTex);
            glOverlayColorTex = 0;
        }
        if (glOverlayColorMemObj != 0) {
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glOverlayColorMemObj);
            glOverlayColorMemObj = 0;
        }
        if (glWorldDepthTex != 0) {
            GL11.glDeleteTextures(glWorldDepthTex);
            glWorldDepthTex = 0;
        }
        if (glWorldDepthMemObj != 0) {
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glWorldDepthMemObj);
            glWorldDepthMemObj = 0;
        }
        if (glWorldColorTex != 0) {
            GL11.glDeleteTextures(glWorldColorTex);
            glWorldColorTex = 0;
        }
        if (glWorldColorMemObj != 0) {
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glWorldColorMemObj);
            glWorldColorMemObj = 0;
        }
        glImported = false;
    }

    /** Must be called only after Vulkan device idle / no command buffer references this slot. */
    public void destroyVulkanSide(VkDevice device) {
        if (vkReadyFence != 0) VK10.vkDestroyFence(device, vkReadyFence, null);
        Win32Util.closeHandle(semWin32Handle);
        if (vkGlDoneSem != 0) VK10.vkDestroySemaphore(device, vkGlDoneSem, null);

        Win32Util.closeHandle(overlayColorWin32Handle);
        if (vkOverlayColorView != 0) VK10.vkDestroyImageView(device, vkOverlayColorView, null);
        if (vkOverlayColorImage != 0) VK10.vkDestroyImage(device, vkOverlayColorImage, null);
        if (vkOverlayColorMemory != 0) VK10.vkFreeMemory(device, vkOverlayColorMemory, null);

        Win32Util.closeHandle(worldDepthWin32Handle);
        if (vkWorldDepthView != 0) VK10.vkDestroyImageView(device, vkWorldDepthView, null);
        if (vkWorldDepthImage != 0) VK10.vkDestroyImage(device, vkWorldDepthImage, null);
        if (vkWorldDepthMemory != 0) VK10.vkFreeMemory(device, vkWorldDepthMemory, null);

        Win32Util.closeHandle(worldColorWin32Handle);
        if (vkWorldColorView != 0) VK10.vkDestroyImageView(device, vkWorldColorView, null);
        if (vkWorldColorImage != 0) VK10.vkDestroyImage(device, vkWorldColorImage, null);
        if (vkWorldColorMemory != 0) VK10.vkFreeMemory(device, vkWorldColorMemory, null);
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
