package com.fpsgogogo.asyncwarp.probe;

import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.EXTSemaphoreWin32;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.Configuration;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.WinBase;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.EXTGlobalPriority;
import org.lwjgl.vulkan.EXTGlobalPriorityQuery;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRWin32Surface;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueGlobalPriorityCreateInfoEXT;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkExportSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryRequirementsInfo2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedRequirements;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkMemoryRequirements2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyGlobalPriorityPropertiesEXT;
import org.lwjgl.vulkan.VkQueueFamilyProperties2;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 0 hardware & API interoperability probe.
 * Verifies:
 *  1. Active OpenGL GPU, UUID/LUID, and GL_EXT_memory_object_win32 / GL_EXT_semaphore_win32 availability.
 *  2. Vulkan device enumeration with UUID deduplication and exact match against the active GL device.
 *  3. Dedicated Compute queue + VK_EXT_global_priority + VK_NV_low_latency2 + VK_KHR_present_wait availability.
 *  4. Runtime GLSL->SPIR-V compilation via lwjgl-shaderc.
 *  5. Real GPU zero-copy roundtrip: Vulkan exportable Color (RGBA8) + Depth (D32F and D24S8) images & semaphore
 *     imported into OpenGL, cleared by OpenGL, synced via external semaphore, sampled by Vulkan Compute shader,
 *     and read back for exact pixel verification.
 */
public final class GlVkInteropProbe {

    private static final int TEST_WIDTH = 256;
    private static final int TEST_HEIGHT = 256;

    private static final String TEST_COMPUTE_SHADER = """
            #version 450
            layout(local_size_x = 1, local_size_y = 1, local_size_z = 1) in;
            layout(set = 0, binding = 0) uniform sampler2D uColor;
            layout(set = 0, binding = 1) uniform sampler2D uDepth;
            layout(set = 0, binding = 2, std430) writeonly buffer OutBuf {
                vec4 sampledColor;
                vec4 sampledDepth;
            };
            void main() {
                vec2 uv = vec2(0.5, 0.5);
                sampledColor = texture(uColor, uv);
                sampledDepth = vec4(texture(uDepth, uv).r, 0.0, 0.0, 1.0);
            }
            """;

    private static final long KERNEL32_CLOSE_HANDLE = resolveCloseHandle();

    static {
        // NVIDIA 581+ exposes 250+ Vulkan device extensions; LWJGL's VkInstance.<init> enumerates them on MemoryStack
        // which overflows the default 64 KB stack. Raise STACK_SIZE so newly spawned threads get 512 KB.
        Integer cur = Configuration.STACK_SIZE.get();
        if (cur == null || cur < 512) {
            Configuration.STACK_SIZE.set(512);
        }
    }

    private GlVkInteropProbe() {
    }

    public record ProbeResult(
            String glRenderer,
            String glUuid,
            String vkMatchedDevice,
            boolean glExtensionsOk,
            boolean vkExtensionsOk,
            boolean shadercOk,
            boolean highPriorityComputeOk,
            boolean d32fRoundtripOk,
            boolean d24s8RoundtripOk
    ) {
        public boolean allPassed() {
            return glExtensionsOk && vkExtensionsOk && shadercOk && d32fRoundtripOk;
        }

        public String summary() {
            return String.format(
                    "PASSED=%s | GL='%s' (UUID=%s) | VK='%s' | glExt=%s vkExt=%s shaderc=%s highPrioCompute=%s d32f=%s d24s8=%s",
                    allPassed(), glRenderer, glUuid, vkMatchedDevice,
                    glExtensionsOk, vkExtensionsOk, shadercOk, highPriorityComputeOk,
                    d32fRoundtripOk, d24s8RoundtripOk
            );
        }
    }

    public static ProbeResult runOnCurrentGlContext(Logger log) {
        log.info("==================================================================");
        log.info("[Probe] Starting OpenGL <-> Vulkan Zero-Copy Interop Probe");
        log.info("==================================================================");

        logGlfwMonitors(log);

        GLCapabilities caps = GL.getCapabilities();
        String glVendor = GL11.glGetString(GL11.GL_VENDOR);
        String glRenderer = GL11.glGetString(GL11.GL_RENDERER);
        String glVersion = GL11.glGetString(GL11.GL_VERSION);
        log.info("[Probe][GL] Vendor  : {}", glVendor);
        log.info("[Probe][GL] Renderer: {}", glRenderer);
        log.info("[Probe][GL] Version : {}", glVersion);

        boolean hasMemObj = caps.GL_EXT_memory_object;
        boolean hasMemWin32 = caps.GL_EXT_memory_object_win32;
        boolean hasSem = caps.GL_EXT_semaphore;
        boolean hasSemWin32 = caps.GL_EXT_semaphore_win32;
        boolean hasNvTimeline = caps.GL_NV_timeline_semaphore;

        log.info("[Probe][GL] Extensions: EXT_memory_object={}, EXT_memory_object_win32={}, EXT_semaphore={}, EXT_semaphore_win32={}, NV_timeline_semaphore={}",
                hasMemObj, hasMemWin32, hasSem, hasSemWin32, hasNvTimeline);

        boolean glExtOk = hasMemObj && hasMemWin32 && hasSem && hasSemWin32;
        byte[] glDeviceUuid = null;
        byte[] glDriverUuid = null;
        byte[] glLuid = null;

        if (hasMemObj) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                int numUuids = GL11.glGetInteger(EXTMemoryObject.GL_NUM_DEVICE_UUIDS_EXT);
                log.info("[Probe][GL] GL_NUM_DEVICE_UUIDS_EXT = {}", numUuids);
                if (numUuids > 0) {
                    ByteBuffer uuidBuf = stack.malloc(EXTMemoryObject.GL_UUID_SIZE_EXT);
                    EXTMemoryObject.glGetUnsignedBytei_vEXT(EXTMemoryObject.GL_DEVICE_UUID_EXT, 0, uuidBuf);
                    glDeviceUuid = toBytes(uuidBuf);
                    log.info("[Probe][GL] GL_DEVICE_UUID_EXT[0] = {}", formatUuid(glDeviceUuid));
                }
                ByteBuffer drvBuf = stack.malloc(EXTMemoryObject.GL_UUID_SIZE_EXT);
                EXTMemoryObject.glGetUnsignedBytevEXT(EXTMemoryObject.GL_DRIVER_UUID_EXT, drvBuf);
                glDriverUuid = toBytes(drvBuf);
                log.info("[Probe][GL] GL_DRIVER_UUID_EXT    = {}", formatUuid(glDriverUuid));

                if (hasMemWin32) {
                    ByteBuffer luidBuf = stack.malloc(EXTMemoryObjectWin32.GL_LUID_SIZE_EXT);
                    EXTMemoryObject.glGetUnsignedBytevEXT(EXTMemoryObjectWin32.GL_DEVICE_LUID_EXT, luidBuf);
                    glLuid = toBytes(luidBuf);
                    int nodeMask = GL11.glGetInteger(EXTMemoryObjectWin32.GL_DEVICE_NODE_MASK_EXT);
                    log.info("[Probe][GL] GL_DEVICE_LUID_EXT    = {} (nodeMask={})", formatHex(glLuid), nodeMask);
                }
            }
        }

        // Test Shaderc independently
        ByteBuffer spirvBytes = compileComputeShader(TEST_COMPUTE_SHADER, log);
        boolean shadercOk = spirvBytes != null;

        // Vulkan probe
        String vkMatchedName = "NONE";
        boolean vkExtOk = false;
        boolean highPrioOk = false;
        boolean d32fOk = false;
        boolean d24s8Ok = false;

        VkInstance instance = null;
        try {
            instance = createVkInstance(log);
            MatchedDevice matched = findAndLogVulkanDevices(instance, glDeviceUuid, log);
            if (matched != null) {
                vkMatchedName = matched.deviceName;
                vkExtOk = matched.hasRequiredInteropExtensions;

                if (glExtOk && vkExtOk && shadercOk) {
                    // Preserve caller GL state (critical when running inside Minecraft!)
                    int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
                    int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                    int[] prevViewport = new int[4];
                    GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
                    float[] prevClearColor = new float[4];
                    GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, prevClearColor);
                    float prevClearDepth = GL11.glGetFloat(GL11.GL_DEPTH_CLEAR_VALUE);
                    boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
                    boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
                    try {
                        GL11.glDisable(GL11.GL_SCISSOR_TEST);
                        RoundtripOutcome outcome = runZeroCopyRoundtrip(matched, spirvBytes, log);
                        highPrioOk = outcome.highPriorityComputeCreated;
                        d32fOk = outcome.d32fPassed;
                        d24s8Ok = outcome.d24s8Passed;
                    } finally {
                        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
                        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
                        GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
                        GL11.glClearColor(prevClearColor[0], prevClearColor[1], prevClearColor[2], prevClearColor[3]);
                        GL11.glClearDepth(prevClearDepth);
                        GL11.glDepthMask(prevDepthMask);
                        if (prevScissor) {
                            GL11.glEnable(GL11.GL_SCISSOR_TEST);
                        }
                    }
                } else {
                    log.warn("[Probe] Skipping zero-copy roundtrip: glExtOk={}, vkExtOk={}, shadercOk={}",
                            glExtOk, vkExtOk, shadercOk);
                }
            } else {
                log.error("[Probe][VK] Could not match any Vulkan physical device to OpenGL UUID!");
            }
        } finally {
            if (spirvBytes != null) {
                MemoryUtil.memFree(spirvBytes);
            }
            if (instance != null) {
                VK10.vkDestroyInstance(instance, null);
            }
        }

        ProbeResult result = new ProbeResult(
                glRenderer,
                glDeviceUuid != null ? formatUuid(glDeviceUuid) : "N/A",
                vkMatchedName,
                glExtOk,
                vkExtOk,
                shadercOk,
                highPrioOk,
                d32fOk,
                d24s8Ok
        );
        log.info("==================================================================");
        log.info("[Probe] RESULT: {}", result.summary());
        log.info("==================================================================");
        return result;
    }

    private static void logGlfwMonitors(Logger log) {
        try {
            PointerBuffer monitors = GLFW.glfwGetMonitors();
            if (monitors == null || monitors.limit() == 0) {
                log.warn("[Probe][GLFW] No monitors reported (GLFW may not be initialized in this context).");
                return;
            }
            long primary = GLFW.glfwGetPrimaryMonitor();
            log.info("[Probe][GLFW] Detected {} monitor(s):", monitors.limit());
            for (int i = 0; i < monitors.limit(); i++) {
                long mon = monitors.get(i);
                String name = GLFW.glfwGetMonitorName(mon);
                GLFWVidMode mode = GLFW.glfwGetVideoMode(mon);
                float[] sx = new float[1];
                float[] sy = new float[1];
                GLFW.glfwGetMonitorContentScale(mon, sx, sy);
                int[] px = new int[1];
                int[] py = new int[1];
                GLFW.glfwGetMonitorPos(mon, px, py);
                if (mode != null) {
                    log.info("[Probe][GLFW]   [{}]{} '{}' {}x{} @{}Hz pos=({},{}) scale=({}x,{})",
                            i, mon == primary ? " (PRIMARY)" : "",
                            name, mode.width(), mode.height(), mode.refreshRate(),
                            px[0], py[0], sx[0], sy[0]);
                }
            }
        } catch (Throwable t) {
            log.warn("[Probe][GLFW] Unable to query monitors: {}", t.getMessage());
        }
    }

    private static VkInstance createVkInstance(Logger log) {
        // Run VkInstance creation on a fresh thread so its thread-local MemoryStack picks up the 512 KB STACK_SIZE
        // even if the caller (e.g. Minecraft's RenderThread) already initialized a 64 KB MemoryStack.
        final VkInstance[] holder = new VkInstance[1];
        final Throwable[] err = new Throwable[1];
        Thread t = new Thread(() -> {
            try {
                holder[0] = createVkInstanceOnCurrentThread(log);
            } catch (Throwable ex) {
                err[0] = ex;
            }
        }, "AsyncWarp-VkInit");
        t.setDaemon(true);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating VkInstance", e);
        }
        if (err[0] != null) {
            if (err[0] instanceof RuntimeException re) throw re;
            throw new RuntimeException("Failed to create VkInstance", err[0]);
        }
        return holder[0];
    }

    private static VkInstance createVkInstanceOnCurrentThread(Logger log) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer extCount = stack.mallocInt(1);
            checkVk(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, extCount, null),
                    "vkEnumerateInstanceExtensionProperties(count)");
            Set<String> availSet = new HashSet<>();
            VkExtensionProperties.Buffer available = VkExtensionProperties.malloc(extCount.get(0));
            try {
                checkVk(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, extCount, available),
                        "vkEnumerateInstanceExtensionProperties(list)");
                for (int i = 0; i < available.capacity(); i++) {
                    availSet.add(available.get(i).extensionNameString());
                }
            } finally {
                available.free();
            }

            List<String> enabled = new ArrayList<>();
            if (availSet.contains(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME)) {
                enabled.add(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME);
            }
            if (availSet.contains(KHRWin32Surface.VK_KHR_WIN32_SURFACE_EXTENSION_NAME)) {
                enabled.add(KHRWin32Surface.VK_KHR_WIN32_SURFACE_EXTENSION_NAME);
            }

            PointerBuffer ppExts = stack.mallocPointer(enabled.size());
            for (String e : enabled) {
                ppExts.put(stack.UTF8(e));
            }
            ppExts.flip();

            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .pApplicationName(stack.UTF8("AsyncWarpProbe"))
                    .applicationVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .pEngineName(stack.UTF8("AsyncWarp"))
                    .engineVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .apiVersion(VK13.VK_API_VERSION_1_3);

            VkInstanceCreateInfo ci = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo)
                    .ppEnabledExtensionNames(ppExts);

            PointerBuffer pInst = stack.mallocPointer(1);
            checkVk(VK10.vkCreateInstance(ci, null, pInst), "vkCreateInstance");
            log.info("[Probe][VK] Created VkInstance (API 1.3), enabled extensions: {}", enabled);
            return new VkInstance(pInst.get(0), ci);
        }
    }

    private record MatchedDevice(
            VkPhysicalDevice physicalDevice,
            String deviceName,
            int graphicsQueueFamily,
            int computeQueueFamily,
            boolean dedicatedComputeQueue,
            boolean hasRequiredInteropExtensions,
            boolean hasSwapchain,
            boolean hasPresentWait,
            boolean hasLowLatency2,
            boolean hasGlobalPriority,
            boolean supportsHighGlobalPriority,
            boolean supportsRealtimeGlobalPriority
    ) {
    }

    private static MatchedDevice findAndLogVulkanDevices(VkInstance instance, byte[] targetGlUuid, Logger log) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer countBuf = stack.mallocInt(1);
            checkVk(VK10.vkEnumeratePhysicalDevices(instance, countBuf, null), "vkEnumeratePhysicalDevices(count)");
            int rawCount = countBuf.get(0);
            PointerBuffer devs = stack.mallocPointer(rawCount);
            checkVk(VK10.vkEnumeratePhysicalDevices(instance, countBuf, devs), "vkEnumeratePhysicalDevices(list)");
            log.info("[Probe][VK] Raw enumerated physical devices: {} (deduplicating by deviceUUID...)", rawCount);

            Map<String, VkPhysicalDevice> uniqueByUuid = new LinkedHashMap<>();
            Map<String, String> nameByUuid = new LinkedHashMap<>();

            for (int i = 0; i < rawCount; i++) {
                VkPhysicalDevice pd = new VkPhysicalDevice(devs.get(i), instance);
                VkPhysicalDeviceIDProperties idProps = VkPhysicalDeviceIDProperties.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES);
                VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                        .pNext(idProps.address());
                VK11.vkGetPhysicalDeviceProperties2(pd, props2);

                VkPhysicalDeviceProperties p = props2.properties();
                byte[] uuid = toBytes(idProps.deviceUUID());
                String uuidStr = formatUuid(uuid);
                String name = p.deviceNameString();

                if (uniqueByUuid.containsKey(uuidStr)) {
                    log.info("[Probe][VK]   [raw {}] DUPLICATE ICD entry skipped: '{}' (UUID={})", i, name, uuidStr);
                    continue;
                }
                uniqueByUuid.put(uuidStr, pd);
                nameByUuid.put(uuidStr, name);

                int apiVer = p.apiVersion();
                String luidStr = idProps.deviceLUIDValid() ? formatHex(toBytes(idProps.deviceLUID())) : "invalid";
                log.info("[Probe][VK]   [unique] '{}' vendor=0x{} dev=0x{} api={}.{}.{} UUID={} LUID={}",
                        name,
                        Integer.toHexString(p.vendorID()),
                        Integer.toHexString(p.deviceID()),
                        VK10.VK_API_VERSION_MAJOR(apiVer),
                        VK10.VK_API_VERSION_MINOR(apiVer),
                        VK10.VK_API_VERSION_PATCH(apiVer),
                        uuidStr,
                        luidStr);
            }

            String targetUuidStr = targetGlUuid != null ? formatUuid(targetGlUuid) : null;
            VkPhysicalDevice chosen = null;
            String chosenName = null;

            if (targetUuidStr != null && uniqueByUuid.containsKey(targetUuidStr)) {
                chosen = uniqueByUuid.get(targetUuidStr);
                chosenName = nameByUuid.get(targetUuidStr);
                log.info("[Probe][VK] >>> Exact GL<->VK UUID match: '{}' ({})", chosenName, targetUuidStr);
            } else if (!uniqueByUuid.isEmpty()) {
                var first = uniqueByUuid.entrySet().iterator().next();
                chosen = first.getValue();
                chosenName = nameByUuid.get(first.getKey());
                log.warn("[Probe][VK] No exact GL UUID match (target={}); inspecting first unique device '{}'", targetUuidStr, chosenName);
            } else {
                return null;
            }

            // Query device extensions (allocate on heap; NVIDIA 581+ has 250+ extensions > 64 KB stack)
            IntBuffer extCount = stack.mallocInt(1);
            checkVk(VK10.vkEnumerateDeviceExtensionProperties(chosen, (ByteBuffer) null, extCount, null),
                    "vkEnumerateDeviceExtensionProperties(count)");
            Set<String> devExts = new HashSet<>();
            VkExtensionProperties.Buffer exts = VkExtensionProperties.malloc(extCount.get(0));
            try {
                checkVk(VK10.vkEnumerateDeviceExtensionProperties(chosen, (ByteBuffer) null, extCount, exts),
                        "vkEnumerateDeviceExtensionProperties(list)");
                for (int i = 0; i < exts.capacity(); i++) {
                    devExts.add(exts.get(i).extensionNameString());
                }
            } finally {
                exts.free();
            }

            boolean hasExtMem = devExts.contains(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
            boolean hasExtSem = devExts.contains(KHRExternalSemaphoreWin32.VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME);
            boolean hasSwapchain = devExts.contains(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME);
            boolean hasPresentId = devExts.contains(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
            boolean hasPresentWait = devExts.contains(KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME);
            boolean hasLowLatency2 = devExts.contains("VK_NV_low_latency2");
            boolean hasGlobalPrio = devExts.contains(EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME);
            boolean hasGlobalPrioQuery = devExts.contains(EXTGlobalPriorityQuery.VK_EXT_GLOBAL_PRIORITY_QUERY_EXTENSION_NAME);

            log.info("[Probe][VK] Matched device '{}' extensions:", chosenName);
            log.info("[Probe][VK]   external_memory_win32={}, external_semaphore_win32={}, swapchain={}", hasExtMem, hasExtSem, hasSwapchain);
            log.info("[Probe][VK]   present_id={}, present_wait={}, nv_low_latency2={}, global_priority={}, global_priority_query={}",
                    hasPresentId, hasPresentWait, hasLowLatency2, hasGlobalPrio, hasGlobalPrioQuery);

            // Inspect queue families & global priorities
            IntBuffer qCount = stack.mallocInt(1);
            VK11.vkGetPhysicalDeviceQueueFamilyProperties2(chosen, qCount, null);
            int numFamilies = qCount.get(0);
            VkQueueFamilyProperties2.Buffer qProps = VkQueueFamilyProperties2.calloc(numFamilies, stack);
            VkQueueFamilyGlobalPriorityPropertiesEXT.Buffer prioProps = null;
            if (hasGlobalPrioQuery) {
                prioProps = VkQueueFamilyGlobalPriorityPropertiesEXT.calloc(numFamilies, stack);
            }
            for (int i = 0; i < numFamilies; i++) {
                qProps.get(i).sType(VK11.VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2);
                if (prioProps != null) {
                    prioProps.get(i).sType(EXTGlobalPriorityQuery.VK_STRUCTURE_TYPE_QUEUE_FAMILY_GLOBAL_PRIORITY_PROPERTIES_EXT);
                    qProps.get(i).pNext(prioProps.get(i).address());
                }
            }
            VK11.vkGetPhysicalDeviceQueueFamilyProperties2(chosen, qCount, qProps);

            int graphicsFamily = -1;
            int dedicatedComputeFamily = -1;
            int anyComputeFamily = -1;
            boolean computeSupportsHigh = false;
            boolean computeSupportsRealtime = false;

            for (int i = 0; i < numFamilies; i++) {
                int flags = qProps.get(i).queueFamilyProperties().queueFlags();
                int count = qProps.get(i).queueFamilyProperties().queueCount();
                boolean g = (flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0;
                boolean c = (flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0;
                boolean t = (flags & VK10.VK_QUEUE_TRANSFER_BIT) != 0;

                StringBuilder prioStr = new StringBuilder();
                boolean hasHigh = false;
                boolean hasRt = false;
                if (prioProps != null) {
                    int pCount = prioProps.get(i).priorityCount();
                    for (int p = 0; p < pCount; p++) {
                        int val = prioProps.get(i).priorities(p);
                        if (p > 0) prioStr.append(',');
                        prioStr.append(priorityName(val));
                        if (val == EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT) hasHigh = true;
                        if (val == EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_EXT) hasRt = true;
                    }
                }

                log.info("[Probe][VK]   QueueFamily[{}]: count={} flags=[{}{}{}] priorities=[{}]",
                        i, count, g ? "G" : "", c ? "C" : "", t ? "T" : "", prioStr);

                if (g && graphicsFamily < 0) graphicsFamily = i;
                if (c && !g && dedicatedComputeFamily < 0) {
                    dedicatedComputeFamily = i;
                    computeSupportsHigh = hasHigh;
                    computeSupportsRealtime = hasRt;
                }
                if (c && anyComputeFamily < 0) {
                    anyComputeFamily = i;
                    if (dedicatedComputeFamily < 0) {
                        computeSupportsHigh = hasHigh;
                        computeSupportsRealtime = hasRt;
                    }
                }
            }

            int chosenCompute = dedicatedComputeFamily >= 0 ? dedicatedComputeFamily : anyComputeFamily;
            return new MatchedDevice(
                    chosen,
                    chosenName,
                    graphicsFamily,
                    chosenCompute,
                    dedicatedComputeFamily >= 0,
                    hasExtMem && hasExtSem,
                    hasSwapchain,
                    hasPresentWait,
                    hasLowLatency2,
                    hasGlobalPrio,
                    computeSupportsHigh,
                    computeSupportsRealtime
            );
        }
    }

    private static ByteBuffer compileComputeShader(String glsl, Logger log) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        if (compiler == 0 || options == 0) {
            log.error("[Probe][Shaderc] Failed to initialize shaderc compiler!");
            if (options != 0) Shaderc.shaderc_compile_options_release(options);
            if (compiler != 0) Shaderc.shaderc_compiler_release(compiler);
            return null;
        }
        try {
            Shaderc.shaderc_compile_options_set_target_env(
                    options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_3);
            Shaderc.shaderc_compile_options_set_optimization_level(
                    options, Shaderc.shaderc_optimization_level_performance);
            long res = Shaderc.shaderc_compile_into_spv(
                    compiler, glsl, Shaderc.shaderc_compute_shader, "interop_probe.comp", "main", options);
            try {
                int status = Shaderc.shaderc_result_get_compilation_status(res);
                if (status != Shaderc.shaderc_compilation_status_success) {
                    log.error("[Probe][Shaderc] Compilation FAILED (status={}): {}",
                            status, Shaderc.shaderc_result_get_error_message(res));
                    return null;
                }
                ByteBuffer src = Shaderc.shaderc_result_get_bytes(res);
                if (src == null || src.remaining() == 0) {
                    log.error("[Probe][Shaderc] Compilation returned empty SPIR-V!");
                    return null;
                }
                ByteBuffer copy = MemoryUtil.memAlloc(src.remaining());
                copy.put(src);
                copy.flip();
                log.info("[Probe][Shaderc] Compiled compute shader to SPIR-V OK ({} bytes).", copy.remaining());
                return copy;
            } finally {
                Shaderc.shaderc_result_release(res);
            }
        } finally {
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private record RoundtripOutcome(boolean highPriorityComputeCreated, boolean d32fPassed, boolean d24s8Passed) {
    }

    private static RoundtripOutcome runZeroCopyRoundtrip(MatchedDevice dev, ByteBuffer spirv, Logger log) {
        VkDevice vkDevice = null;
        boolean highPrioUsed = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Create logical device on compute queue (prefer HIGH global priority)
            VkDeviceQueueGlobalPriorityCreateInfoEXT prioCi = null;
            List<String> enabledExts = new ArrayList<>();
            enabledExts.add(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
            enabledExts.add(KHRExternalSemaphoreWin32.VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME);

            if (dev.hasGlobalPriority && dev.supportsHighGlobalPriority) {
                enabledExts.add(EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME);
                prioCi = VkDeviceQueueGlobalPriorityCreateInfoEXT.calloc(stack)
                        .sType(EXTGlobalPriority.VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_EXT)
                        .globalPriority(EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT);
                highPrioUsed = true;
            }

            VkDeviceQueueCreateInfo.Buffer queueCis = VkDeviceQueueCreateInfo.calloc(1, stack);
            queueCis.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .pNext(prioCi != null ? prioCi.address() : 0L)
                    .queueFamilyIndex(dev.computeQueueFamily)
                    .pQueuePriorities(stack.floats(1.0f));

            PointerBuffer ppExts = stack.mallocPointer(enabledExts.size());
            for (String e : enabledExts) {
                ppExts.put(stack.UTF8(e));
            }
            ppExts.flip();

            VkDeviceCreateInfo devCi = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pQueueCreateInfos(queueCis)
                    .ppEnabledExtensionNames(ppExts);

            PointerBuffer pDev = stack.mallocPointer(1);
            int res = VK10.vkCreateDevice(dev.physicalDevice, devCi, null, pDev);
            if (res != VK10.VK_SUCCESS && highPrioUsed) {
                log.warn("[Probe][VK] vkCreateDevice with HIGH global priority returned {}; retrying with MEDIUM priority.", res);
                highPrioUsed = false;
                queueCis.get(0).pNext(0L);
                res = VK10.vkCreateDevice(dev.physicalDevice, devCi, null, pDev);
            }
            checkVk(res, "vkCreateDevice");
            vkDevice = new VkDevice(pDev.get(0), dev.physicalDevice, devCi);
            log.info("[Probe][VK] Created VkDevice on compute queueFamily={} (dedicated={}, highGlobalPriority={})",
                    dev.computeQueueFamily, dev.dedicatedComputeQueue, highPrioUsed);

            PointerBuffer pQueue = stack.mallocPointer(1);
            VK10.vkGetDeviceQueue(vkDevice, dev.computeQueueFamily, 0, pQueue);
            VkQueue computeQueue = new VkQueue(pQueue.get(0), vkDevice);

            boolean d32fOk = testColorAndDepthFormat(
                    dev.physicalDevice, vkDevice, computeQueue, dev.computeQueueFamily, spirv,
                    "D32_SFLOAT", VK10.VK_FORMAT_D32_SFLOAT, GL30.GL_DEPTH_COMPONENT32F, GL30.GL_DEPTH_ATTACHMENT,
                    log
            );
            boolean d24s8Ok = testColorAndDepthFormat(
                    dev.physicalDevice, vkDevice, computeQueue, dev.computeQueueFamily, spirv,
                    "D24_UNORM_S8_UINT", VK10.VK_FORMAT_D24_UNORM_S8_UINT, GL30.GL_DEPTH24_STENCIL8, GL30.GL_DEPTH_STENCIL_ATTACHMENT,
                    log
            );
            return new RoundtripOutcome(highPrioUsed, d32fOk, d24s8Ok);
        } finally {
            if (vkDevice != null) {
                VK10.vkDeviceWaitIdle(vkDevice);
                VK10.vkDestroyDevice(vkDevice, null);
            }
        }
    }

    private record SharedImage(
            long vkImage,
            long vkMemory,
            long vkImageView,
            long win32Handle,
            int glMemObj,
            int glTex
    ) {
        void destroy(VkDevice device) {
            if (glTex != 0) GL11.glDeleteTextures(glTex);
            if (glMemObj != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemObj);
            if (win32Handle != 0) closeWin32Handle(win32Handle);
            if (vkImageView != 0) VK10.vkDestroyImageView(device, vkImageView, null);
            if (vkImage != 0) VK10.vkDestroyImage(device, vkImage, null);
            if (vkMemory != 0) VK10.vkFreeMemory(device, vkMemory, null);
        }
    }

    private static boolean testColorAndDepthFormat(
            VkPhysicalDevice physDev,
            VkDevice device,
            VkQueue computeQueue,
            int computeQueueFamily,
            ByteBuffer spirv,
            String label,
            int vkDepthFormat,
            int glDepthInternalFormat,
            int glDepthAttachment,
            Logger log
    ) {
        log.info("[Probe][Roundtrip-{}] Testing RGBA8 color + {} depth zero-copy GL->VK Compute...", label, label);
        SharedImage colorImg = null;
        SharedImage depthImg = null;
        long vkSem = 0;
        long semHandle = 0;
        int glSem = 0;
        int glFbo = 0;
        long outBuf = 0;
        long outMem = 0;
        long sampler = 0;
        long dsLayout = 0;
        long pipeLayout = 0;
        long shaderMod = 0;
        long pipeline = 0;
        long descPool = 0;
        long cmdPool = 0;
        long fence = 0;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Drain any stale GL error
            while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                // clear
            }

            colorImg = createSharedImage(
                    physDev, device,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    GL11.GL_RGBA8,
                    log
            );
            depthImg = createSharedImage(
                    physDev, device,
                    vkDepthFormat,
                    VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                    glDepthInternalFormat,
                    log
            );

            // External semaphore
            VkExportSemaphoreCreateInfo exportSemCi = VkExportSemaphoreCreateInfo.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO)
                    .handleTypes(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
                    .pNext(exportSemCi.address());
            LongBuffer pSem = stack.mallocLong(1);
            checkVk(VK10.vkCreateSemaphore(device, semCi, null, pSem), "vkCreateSemaphore(export)");
            vkSem = pSem.get(0);

            VkSemaphoreGetWin32HandleInfoKHR getSemHandle = VkSemaphoreGetWin32HandleInfoKHR.calloc(stack)
                    .sType(KHRExternalSemaphoreWin32.VK_STRUCTURE_TYPE_SEMAPHORE_GET_WIN32_HANDLE_INFO_KHR)
                    .semaphore(vkSem)
                    .handleType(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pSemHandle = stack.mallocPointer(1);
            checkVk(KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(device, getSemHandle, pSemHandle),
                    "vkGetSemaphoreWin32HandleKHR");
            semHandle = pSemHandle.get(0);

            glSem = EXTSemaphore.glGenSemaphoresEXT();
            EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
                    glSem, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, semHandle);
            checkGl("glImportSemaphoreWin32HandleEXT");

            // Attach shared color + depth textures to OpenGL FBO
            glFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, glFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorImg.glTex, 0);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, glDepthAttachment, GL11.GL_TEXTURE_2D, depthImg.glTex, 0);
            int fboStatus = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (fboStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
                log.error("[Probe][Roundtrip-{}] GL FBO INCOMPLETE: 0x{}", label, Integer.toHexString(fboStatus));
                return false;
            }
            checkGl("FBO setup");

            // Clear color=(0.25, 0.50, 0.75, 1.0), depth=0.375
            final float expR = 0.25f;
            final float expG = 0.50f;
            final float expB = 0.75f;
            final float expD = 0.375f;

            GL11.glViewport(0, 0, TEST_WIDTH, TEST_HEIGHT);
            GL11.glColorMask(true, true, true, true);
            GL11.glDepthMask(true);
            GL11.glClearColor(expR, expG, expB, 1.0f);
            GL11.glClearDepth(expD);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
            checkGl("glClear");

            // Signal external semaphore and transition layouts to SHADER_READ_ONLY_OPTIMAL
            EXTSemaphore.glSignalSemaphoreEXT(
                    glSem,
                    new int[0],
                    new int[]{colorImg.glTex, depthImg.glTex},
                    new int[]{EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT, EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT}
            );
            GL11.glFlush();
            checkGl("glSignalSemaphoreEXT");

            // Output SSBO (32 bytes = 2x vec4)
            VkBufferCreateInfo bufCi = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(32)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            checkVk(VK10.vkCreateBuffer(device, bufCi, null, pBuf), "vkCreateBuffer");
            outBuf = pBuf.get(0);

            VkMemoryRequirements bufReq = VkMemoryRequirements.malloc(stack);
            VK10.vkGetBufferMemoryRequirements(device, outBuf, bufReq);
            int hostMemType = findMemoryType(physDev, bufReq.memoryTypeBits(),
                    VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            VkMemoryAllocateInfo bufAlloc = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(bufReq.size())
                    .memoryTypeIndex(hostMemType);
            LongBuffer pMem = stack.mallocLong(1);
            checkVk(VK10.vkAllocateMemory(device, bufAlloc, null, pMem), "vkAllocateMemory(outBuf)");
            outMem = pMem.get(0);
            checkVk(VK10.vkBindBufferMemory(device, outBuf, outMem, 0), "vkBindBufferMemory");

            // Sampler
            VkSamplerCreateInfo sampCi = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(VK10.VK_FILTER_NEAREST)
                    .minFilter(VK10.VK_FILTER_NEAREST)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            LongBuffer pSamp = stack.mallocLong(1);
            checkVk(VK10.vkCreateSampler(device, sampCi, null, pSamp), "vkCreateSampler");
            sampler = pSamp.get(0);

            // Descriptor set layout
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
            bindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo dslCi = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(bindings);
            LongBuffer pDsl = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorSetLayout(device, dslCi, null, pDsl), "vkCreateDescriptorSetLayout");
            dsLayout = pDsl.get(0);

            // Pipeline layout & compute pipeline
            VkPipelineLayoutCreateInfo plCi = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(dsLayout));
            LongBuffer pPl = stack.mallocLong(1);
            checkVk(VK10.vkCreatePipelineLayout(device, plCi, null, pPl), "vkCreatePipelineLayout");
            pipeLayout = pPl.get(0);

            VkShaderModuleCreateInfo smCi = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(spirv);
            LongBuffer pSm = stack.mallocLong(1);
            checkVk(VK10.vkCreateShaderModule(device, smCi, null, pSm), "vkCreateShaderModule");
            shaderMod = pSm.get(0);

            VkPipelineShaderStageCreateInfo stageCi = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(shaderMod)
                    .pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer cpCi = VkComputePipelineCreateInfo.calloc(1, stack);
            cpCi.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                    .stage(stageCi)
                    .layout(pipeLayout);
            LongBuffer pPipe = stack.mallocLong(1);
            checkVk(VK10.vkCreateComputePipelines(device, VK10.VK_NULL_HANDLE, cpCi, null, pPipe), "vkCreateComputePipelines");
            pipeline = pPipe.get(0);

            // Descriptor pool & set
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            VkDescriptorPoolCreateInfo dpCi = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(1)
                    .pPoolSizes(poolSizes);
            LongBuffer pDp = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(device, dpCi, null, pDp), "vkCreateDescriptorPool");
            descPool = pDp.get(0);

            VkDescriptorSetAllocateInfo dsAi = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descPool)
                    .pSetLayouts(stack.longs(dsLayout));
            LongBuffer pDs = stack.mallocLong(1);
            checkVk(VK10.vkAllocateDescriptorSets(device, dsAi, pDs), "vkAllocateDescriptorSets");
            long descSet = pDs.get(0);

            VkDescriptorImageInfo.Buffer colorInfo = VkDescriptorImageInfo.calloc(1, stack);
            colorInfo.get(0).sampler(sampler).imageView(colorImg.vkImageView).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkDescriptorImageInfo.Buffer depthInfo = VkDescriptorImageInfo.calloc(1, stack);
            depthInfo.get(0).sampler(sampler).imageView(depthImg.vkImageView).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkDescriptorBufferInfo.Buffer bufInfo = VkDescriptorBufferInfo.calloc(1, stack);
            bufInfo.get(0).buffer(outBuf).offset(0).range(32);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);
            writes.get(0).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet).dstBinding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(colorInfo);
            writes.get(1).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet).dstBinding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(depthInfo);
            writes.get(2).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet).dstBinding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(bufInfo);
            VK10.vkUpdateDescriptorSets(device, writes, null);

            // Command pool & buffer
            VkCommandPoolCreateInfo cpPoolCi = VkCommandPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(computeQueueFamily);
            LongBuffer pCmdPool = stack.mallocLong(1);
            checkVk(VK10.vkCreateCommandPool(device, cpPoolCi, null, pCmdPool), "vkCreateCommandPool");
            cmdPool = pCmdPool.get(0);

            VkCommandBufferAllocateInfo cbAi = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(cmdPool)
                    .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1);
            PointerBuffer pCb = stack.mallocPointer(1);
            checkVk(VK10.vkAllocateCommandBuffers(device, cbAi, pCb), "vkAllocateCommandBuffers");
            VkCommandBuffer cmd = new VkCommandBuffer(pCb.get(0), device);

            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkVk(VK10.vkBeginCommandBuffer(cmd, beginInfo), "vkBeginCommandBuffer");
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(descSet), null);
            VK10.vkCmdDispatch(cmd, 1, 1, 1);
            checkVk(VK10.vkEndCommandBuffer(cmd), "vkEndCommandBuffer");

            VkFenceCreateInfo fenceCi = VkFenceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            LongBuffer pFence = stack.mallocLong(1);
            checkVk(VK10.vkCreateFence(device, fenceCi, null, pFence), "vkCreateFence");
            fence = pFence.get(0);

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(stack.longs(vkSem))
                    .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT))
                    .pCommandBuffers(stack.pointers(cmd));
            long t0 = System.nanoTime();
            checkVk(VK10.vkQueueSubmit(computeQueue, submit, fence), "vkQueueSubmit");
            int waitRes = VK10.vkWaitForFences(device, fence, true, 2_000_000_000L);
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            if (waitRes != VK10.VK_SUCCESS) {
                log.error("[Probe][Roundtrip-{}] vkWaitForFences FAILED/TIMEOUT: {}", label, waitRes);
                return false;
            }

            PointerBuffer pMapped = stack.mallocPointer(1);
            checkVk(VK10.vkMapMemory(device, outMem, 0, 32, 0, pMapped), "vkMapMemory");
            FloatBuffer fb = MemoryUtil.memFloatBuffer(pMapped.get(0), 8);
            float r = fb.get(0), g = fb.get(1), b = fb.get(2), a = fb.get(3);
            float d = fb.get(4);
            VK10.vkUnmapMemory(device, outMem);

            boolean ok = Math.abs(r - expR) < 0.01f
                    && Math.abs(g - expG) < 0.01f
                    && Math.abs(b - expB) < 0.01f
                    && Math.abs(a - 1.0f) < 0.01f
                    && Math.abs(d - expD) < 0.01f;

            log.info("[Probe][Roundtrip-{}] {} in {} ms | sampledColor=({},{},{},{}) sampledDepth={} (expected RGBA=({},{},{},1.0), D={})",
                    label, ok ? "PASS" : "MISMATCH", String.format("%.3f", elapsedMs),
                    String.format("%.4f", r), String.format("%.4f", g), String.format("%.4f", b), String.format("%.4f", a),
                    String.format("%.4f", d), expR, expG, expB, expD);
            return ok;
        } catch (Throwable t) {
            log.error("[Probe][Roundtrip-{}] Exception: {}", label, t.getMessage(), t);
            return false;
        } finally {
            VK10.vkDeviceWaitIdle(device);
            if (glFbo != 0) GL30.glDeleteFramebuffers(glFbo);
            if (glSem != 0) EXTSemaphore.glDeleteSemaphoresEXT(glSem);
            if (semHandle != 0) closeWin32Handle(semHandle);
            if (vkSem != 0) VK10.vkDestroySemaphore(device, vkSem, null);
            if (fence != 0) VK10.vkDestroyFence(device, fence, null);
            if (cmdPool != 0) VK10.vkDestroyCommandPool(device, cmdPool, null);
            if (descPool != 0) VK10.vkDestroyDescriptorPool(device, descPool, null);
            if (pipeline != 0) VK10.vkDestroyPipeline(device, pipeline, null);
            if (shaderMod != 0) VK10.vkDestroyShaderModule(device, shaderMod, null);
            if (pipeLayout != 0) VK10.vkDestroyPipelineLayout(device, pipeLayout, null);
            if (dsLayout != 0) VK10.vkDestroyDescriptorSetLayout(device, dsLayout, null);
            if (sampler != 0) VK10.vkDestroySampler(device, sampler, null);
            if (outBuf != 0) VK10.vkDestroyBuffer(device, outBuf, null);
            if (outMem != 0) VK10.vkFreeMemory(device, outMem, null);
            if (depthImg != null) depthImg.destroy(device);
            if (colorImg != null) colorImg.destroy(device);
        }
    }

    private static SharedImage createSharedImage(
            VkPhysicalDevice physDev,
            VkDevice device,
            int vkFormat,
            int vkUsage,
            int aspectMask,
            int glInternalFormat,
            Logger log
    ) {
        long vkImage = 0;
        long vkMemory = 0;
        long vkView = 0;
        long win32Handle = 0;
        int glMemObj = 0;
        int glTex = 0;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkExternalMemoryImageCreateInfo extMemCi = VkExternalMemoryImageCreateInfo.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
                    .handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);

            VkImageCreateInfo imgCi = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .pNext(extMemCi.address())
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(vkFormat)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(vkUsage)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            imgCi.extent().set(TEST_WIDTH, TEST_HEIGHT, 1);

            LongBuffer pImg = stack.mallocLong(1);
            checkVk(VK10.vkCreateImage(device, imgCi, null, pImg), "vkCreateImage");
            vkImage = pImg.get(0);

            // Query memory & dedicated allocation requirements
            VkImageMemoryRequirementsInfo2 reqInfo = VkImageMemoryRequirementsInfo2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2)
                    .image(vkImage);
            VkMemoryDedicatedRequirements dedReq = VkMemoryDedicatedRequirements.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS);
            VkMemoryRequirements2 req2 = VkMemoryRequirements2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2)
                    .pNext(dedReq.address());
            VK11.vkGetImageMemoryRequirements2(device, reqInfo, req2);

            long allocSize = req2.memoryRequirements().size();
            int memTypeBits = req2.memoryRequirements().memoryTypeBits();
            int memTypeIdx = findMemoryType(physDev, memTypeBits, VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);

            // Always use dedicated allocation for optimal-tiling GL<->VK interop on NVIDIA/Windows
            VkMemoryDedicatedAllocateInfo dedAlloc = VkMemoryDedicatedAllocateInfo.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                    .image(vkImage);
            VkExportMemoryAllocateInfo exportAlloc = VkExportMemoryAllocateInfo.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO)
                    .pNext(dedAlloc.address())
                    .handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .pNext(exportAlloc.address())
                    .allocationSize(allocSize)
                    .memoryTypeIndex(memTypeIdx);

            LongBuffer pMem = stack.mallocLong(1);
            checkVk(VK10.vkAllocateMemory(device, allocInfo, null, pMem), "vkAllocateMemory(image)");
            vkMemory = pMem.get(0);
            checkVk(VK10.vkBindImageMemory(device, vkImage, vkMemory, 0), "vkBindImageMemory");

            VkMemoryGetWin32HandleInfoKHR getHandle = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
                    .sType(KHRExternalMemoryWin32.VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR)
                    .memory(vkMemory)
                    .handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pHandle = stack.mallocPointer(1);
            checkVk(KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(device, getHandle, pHandle), "vkGetMemoryWin32HandleKHR");
            win32Handle = pHandle.get(0);

            VkImageViewCreateInfo ivCi = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(vkImage)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                    .format(vkFormat);
            ivCi.subresourceRange()
                    .aspectMask(aspectMask)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);
            LongBuffer pView = stack.mallocLong(1);
            checkVk(VK10.vkCreateImageView(device, ivCi, null, pView), "vkCreateImageView");
            vkView = pView.get(0);

            // Import into OpenGL
            glMemObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
            EXTMemoryObject.glMemoryObjectParameteriEXT(glMemObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                    glMemObj, allocSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, win32Handle);
            checkGl("glImportMemoryWin32HandleEXT");

            glTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            EXTMemoryObject.glTexStorageMem2DEXT(
                    GL11.GL_TEXTURE_2D, 1, glInternalFormat, TEST_WIDTH, TEST_HEIGHT, glMemObj, 0L);
            checkGl("glTexStorageMem2DEXT");

            log.debug("[Probe] Shared image vkFmt={} glFmt=0x{} allocSize={} (prefersDed={}, requiresDed={}) imported OK",
                    vkFormat, Integer.toHexString(glInternalFormat), allocSize,
                    dedReq.prefersDedicatedAllocation(), dedReq.requiresDedicatedAllocation());

            return new SharedImage(vkImage, vkMemory, vkView, win32Handle, glMemObj, glTex);
        } catch (RuntimeException e) {
            if (glTex != 0) GL11.glDeleteTextures(glTex);
            if (glMemObj != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemObj);
            if (win32Handle != 0) closeWin32Handle(win32Handle);
            if (vkView != 0) VK10.vkDestroyImageView(device, vkView, null);
            if (vkImage != 0) VK10.vkDestroyImage(device, vkImage, null);
            if (vkMemory != 0) VK10.vkFreeMemory(device, vkMemory, null);
            throw e;
        }
    }

    private static int findMemoryType(VkPhysicalDevice physDev, int typeFilter, int requiredProps) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.malloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physDev, memProps);
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((typeFilter & (1 << i)) != 0
                        && (memProps.memoryTypes(i).propertyFlags() & requiredProps) == requiredProps) {
                    return i;
                }
            }
            throw new IllegalStateException("No matching Vulkan memory type for filter=0x"
                    + Integer.toHexString(typeFilter) + " props=0x" + Integer.toHexString(requiredProps));
        }
    }

    private static void checkVk(int res, String op) {
        if (res != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + res);
        }
    }

    private static void checkGl(String op) {
        int err = GL11.glGetError();
        if (err != GL11.GL_NO_ERROR) {
            throw new IllegalStateException(op + " generated GL error 0x" + Integer.toHexString(err));
        }
    }

    private static String priorityName(int val) {
        return switch (val) {
            case EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_EXT -> "LOW";
            case EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT -> "MEDIUM";
            case EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT -> "HIGH";
            case EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_EXT -> "REALTIME";
            default -> "UNKNOWN(" + val + ")";
        };
    }

    private static byte[] toBytes(ByteBuffer buf) {
        byte[] out = new byte[buf.remaining()];
        int pos = buf.position();
        buf.get(out);
        buf.position(pos);
        return out;
    }

    private static String formatUuid(byte[] u) {
        if (u.length != 16) return formatHex(u);
        return String.format(
                "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
                u[0], u[1], u[2], u[3], u[4], u[5], u[6], u[7],
                u[8], u[9], u[10], u[11], u[12], u[13], u[14], u[15]
        );
    }

    private static String formatHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) {
            sb.append(String.format("%02x", v));
        }
        return sb.toString();
    }

    private static long resolveCloseHandle() {
        try {
            long kernel32 = WinBase.GetModuleHandle("kernel32.dll");
            if (kernel32 == 0) return 0L;
            return WinBase.GetProcAddress(kernel32, "CloseHandle");
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void closeWin32Handle(long handle) {
        if (handle != 0 && KERNEL32_CLOSE_HANDLE != 0) {
            JNI.callPI(handle, KERNEL32_CLOSE_HANDLE);
        }
    }
}
