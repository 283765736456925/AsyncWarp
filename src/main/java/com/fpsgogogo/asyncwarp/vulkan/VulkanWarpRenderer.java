package com.fpsgogogo.asyncwarp.vulkan;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.FrameMailbox;
import com.fpsgogogo.asyncwarp.core.FramePose;
import com.fpsgogogo.asyncwarp.core.SharedFrameSlot;
import com.fpsgogogo.asyncwarp.input.RawInputMouseTracker;
import com.fpsgogogo.asyncwarp.win32.Win32Util;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.Configuration;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRWin32Surface;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentWaitFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkWin32SurfaceCreateInfoKHR;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Dedicated 165Hz Vulkan AsyncWarp presentation & 3DoF reprojection engine.
 *
 * Runs completely decoupled on its own high-priority thread ("AsyncWarp-Present"):
 *  - Owns VkInstance (512KB MemoryStack), UUID-matched VkPhysicalDevice (CMP 40HX), VkDevice,
 *    dedicated Async Compute queue (QueueFamily[2]) + Present queue (QueueFamily[0]),
 *    Win32 VkSurfaceKHR, VkSwapchainKHR, and hot-reloadable 3DoF compute pipeline.
 *  - Paces presentation via VK_KHR_present_wait + late-latch (in VSync mode) or high-precision
 *    frame timer (custom 1-1000 FPS mode).
 *  - Reads RawInputMouseTracker at the latest possible instant (~1.2ms before VBlank), computes
 *    exact 3DoF rotation delta against the mailbox frame's captured MC camera pose, dispatches
 *    the compute warp (~0.15ms), and presents directly to the child overlay HWND.
 */
public final class VulkanWarpRenderer {
    private static final String SHADER_3DOF_FILE = "reproject_3dof.comp";
    private static final int PUSH_CONSTANT_BYTES = 96; // 6 x vec4

    static {
        Integer cur = Configuration.STACK_SIZE.get();
        if (cur == null || cur < 512) {
            Configuration.STACK_SIZE.set(512);
        }
    }

    private final long hInstance;
    private final long overlayHwnd;
    private final byte[] targetGlUuid;
    private final FrameMailbox mailbox;
    private final RawInputMouseTracker rawInput;
    private final ShaderCompiler shaderCompiler;
    private final Logger log;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private final AtomicBoolean overlayVisible = new AtomicBoolean(false);
    private final AtomicInteger requestedSwapchainGen = new AtomicInteger(1);
    private int appliedSwapchainGen = 0;
    private final AtomicInteger monitorRefreshHz = new AtomicInteger(165);

    private Thread thread;
    private volatile Throwable initFailure;

    // Vulkan core handles (read by RenderThread ONLY after initLatch opens and BEFORE shutdown begins)
    private volatile VkInstance vkInstance;
    private volatile VkPhysicalDevice physicalDevice;
    private volatile VkDevice device;
    private volatile String deviceName = "Unknown";

    private long surface = 0L;
    private int presentQueueFamily = -1;
    private int computeQueueFamily = -1;
    private boolean dedicatedComputeQueue = false;
    private VkQueue presentQueue;
    private VkQueue computeQueue;

    private boolean presentWaitEnabled = false;
    private boolean directSwapchainStorage = false;
    private int swapchainFormat = VK10.VK_FORMAT_B8G8R8A8_UNORM;
    private int swapchainColorSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
    private int activePresentMode = KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
    private int lastConfiguredTargetFps = 0;

    // Swapchain resources
    private long swapchain = 0L;
    private int swapchainWidth = 0;
    private int swapchainHeight = 0;
    private long[] swapchainImages = new long[0];
    private long[] swapchainViews = new long[0];

    // Fallback offscreen compute output (only created if swapchain doesn't support STORAGE_BIT)
    private long fallbackOutImage = 0L;
    private long fallbackOutMemory = 0L;
    private long fallbackOutView = 0L;

    // Compute pipeline & sync objects
    private long linearSampler = 0L;
    private long descriptorSetLayout = 0L;
    private long pipelineLayout = 0L;
    private long computePipeline = 0L;
    private long descriptorPool = 0L;
    private long descriptorSet = 0L;
    private long computeCmdPool = 0L;
    private VkCommandBuffer computeCmdBuf;
    private long imageAvailableSem = 0L;
    private long renderFinishedSem = 0L;
    private long inFlightFence = 0L;

    // Shader hot-reload tracking
    private Path shaderDiskPath;
    private long shaderLastModified = 0L;
    private long lastShaderPollNanos = 0L;

    // Pacing state
    private long presentIdCounter = 0L;
    private long lastPresentId = 0L;
    private long lastVblankNanos = 0L;
    private double ewmaRefreshPeriodNs = 1_000_000_000.0 / 165.0;

    // Telemetry (lock-free volatile reads for F3 overlay & console logs)
    private volatile double warpFps = 0.0;
    private volatile double lastComputeMs = 0.0;
    private volatile double ewmaComputeMs = 0.0;
    private volatile double lastFrameIntervalMs = 0.0;
    private volatile double p99FrameIntervalMs = 0.0;
    private volatile float lastYawDeltaDeg = 0.0f;
    private volatile float lastPitchDeltaDeg = 0.0f;
    private volatile long totalWarpedFrames = 0L;
    private volatile boolean presentingLive = false;

    // Ring buffer for p99 frame-time calculation
    private final double[] intervalWindowMs = new double[256];
    private int intervalCursor = 0;
    private int intervalCount = 0;

    public VulkanWarpRenderer(
            long hInstance,
            long overlayHwnd,
            byte[] targetGlUuid,
            int initialRefreshHz,
            FrameMailbox mailbox,
            RawInputMouseTracker rawInput,
            Path gameDir,
            Logger log
    ) {
        this.hInstance = hInstance;
        this.overlayHwnd = overlayHwnd;
        this.targetGlUuid = targetGlUuid != null ? Arrays.copyOf(targetGlUuid, targetGlUuid.length) : null;
        this.monitorRefreshHz.set(Math.max(30, initialRefreshHz));
        this.ewmaRefreshPeriodNs = 1_000_000_000.0 / Math.max(30, initialRefreshHz);
        this.mailbox = mailbox;
        this.rawInput = rawInput;
        this.shaderCompiler = new ShaderCompiler(gameDir, log);
        this.log = log;
    }

    /**
     * Starts the Vulkan AsyncWarp thread and blocks until VkDevice is initialized (or fails).
     */
    public boolean startAndAwaitDevice() {
        if (!running.compareAndSet(false, true)) return ready.get();
        CountDownLatch initLatch = new CountDownLatch(1);
        thread = new Thread(() -> runLoop(initLatch), "AsyncWarp-Present");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        try {
            if (!initLatch.await(10, TimeUnit.SECONDS)) {
                log.error("[AsyncWarp][VK] Timed out waiting for Vulkan initialization!");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (initFailure != null) {
            log.error("[AsyncWarp][VK] Vulkan initialization failed!", initFailure);
            return false;
        }
        return ready.get();
    }

    /** Stops and joins the 165Hz present loop while keeping VkDevice alive so FrameMailbox can destroy its slots first. */
    public void stopLoopKeepDevice() {
        if (!running.compareAndSet(true, false)) return;
        ready.set(false);
        presentingLive = false;
        Thread t = this.thread;
        if (t != null) {
            try {
                t.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            this.thread = null;
        }
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
        }
    }

    /** Destroys swapchain, pipelines, VkDevice, VkSurfaceKHR, and VkInstance. Call AFTER mailbox.destroyOnRenderThread(). */
    public void destroyVulkanCore() {
        cleanupVulkan();
    }

    public void markSwapchainDirty() {
        requestedSwapchainGen.incrementAndGet();
    }

    public void setOverlayVisible(boolean visible) {
        boolean prev = overlayVisible.getAndSet(visible);
        if (visible && !prev) {
            requestedSwapchainGen.incrementAndGet();
        }
    }

    public void setMonitorRefreshHz(int hz) {
        if (hz >= 24 && hz <= 1000) {
            monitorRefreshHz.set(hz);
        }
    }

    public VkPhysicalDevice getPhysicalDevice() {
        return physicalDevice;
    }

    public VkDevice getDevice() {
        return device;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public boolean isReady() {
        return ready.get();
    }

    public boolean isPresentingLive() {
        return presentingLive;
    }

    public boolean isDedicatedComputeQueue() {
        return dedicatedComputeQueue;
    }

    public boolean isPresentWaitEnabled() {
        return presentWaitEnabled;
    }

    public boolean isDirectSwapchainStorage() {
        return directSwapchainStorage;
    }

    public int getSwapchainWidth() {
        return swapchainWidth;
    }

    public int getSwapchainHeight() {
        return swapchainHeight;
    }

    public String getActivePresentModeName() {
        return presentModeName(activePresentMode);
    }

    public double getWarpFps() {
        return warpFps;
    }

    public double getLastComputeMs() {
        return lastComputeMs;
    }

    public double getEwmaComputeMs() {
        return ewmaComputeMs;
    }

    public double getP99FrameIntervalMs() {
        return p99FrameIntervalMs;
    }

    public float getLastYawDeltaDeg() {
        return lastYawDeltaDeg;
    }

    public float getLastPitchDeltaDeg() {
        return lastPitchDeltaDeg;
    }

    public long getTotalWarpedFrames() {
        return totalWarpedFrames;
    }

    private void runLoop(CountDownLatch initLatch) {
        Win32Util.timeBeginPeriod(1);
        try {
            initVulkanCore();
            initComputePipelineAndResources();
            ready.set(true);
            initLatch.countDown();

            renderLoop();
        } catch (Throwable t) {
            initFailure = t;
            ready.set(false);
            initLatch.countDown();
            log.error("[AsyncWarp][VK] Fatal error on AsyncWarp-Present thread", t);
        } finally {
            presentingLive = false;
            ready.set(false);
            if (device != null) {
                VK10.vkDeviceWaitIdle(device);
            }
            Win32Util.timeEndPeriod(1);
        }
    }

    private void initVulkanCore() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 1. Create VkInstance
            IntBuffer instExtCount = stack.mallocInt(1);
            checkVk(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, instExtCount, null),
                    "vkEnumerateInstanceExtensionProperties(count)");
            Set<String> availInstExts = new HashSet<>();
            VkExtensionProperties.Buffer instExts = VkExtensionProperties.malloc(instExtCount.get(0));
            try {
                checkVk(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, instExtCount, instExts),
                        "vkEnumerateInstanceExtensionProperties(list)");
                for (int i = 0; i < instExts.capacity(); i++) {
                    availInstExts.add(instExts.get(i).extensionNameString());
                }
            } finally {
                instExts.free();
            }

            if (!availInstExts.contains(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME)
                    || !availInstExts.contains(KHRWin32Surface.VK_KHR_WIN32_SURFACE_EXTENSION_NAME)) {
                throw new IllegalStateException("Missing VK_KHR_surface or VK_KHR_win32_surface");
            }

            PointerBuffer ppInstExts = stack.pointers(
                    stack.UTF8(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME),
                    stack.UTF8(KHRWin32Surface.VK_KHR_WIN32_SURFACE_EXTENSION_NAME)
            );
            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .pApplicationName(stack.UTF8("AsyncWarp"))
                    .applicationVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .pEngineName(stack.UTF8("AsyncWarpEngine"))
                    .engineVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .apiVersion(VK13.VK_API_VERSION_1_3);
            VkInstanceCreateInfo instCi = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo)
                    .ppEnabledExtensionNames(ppInstExts);
            PointerBuffer pInst = stack.mallocPointer(1);
            checkVk(VK10.vkCreateInstance(instCi, null, pInst), "vkCreateInstance");
            this.vkInstance = new VkInstance(pInst.get(0), instCi);

            // 2. Create Win32 VkSurfaceKHR on child overlay HWND
            VkWin32SurfaceCreateInfoKHR surfCi = VkWin32SurfaceCreateInfoKHR.calloc(stack)
                    .sType(KHRWin32Surface.VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR)
                    .hinstance(hInstance)
                    .hwnd(overlayHwnd);
            LongBuffer pSurf = stack.mallocLong(1);
            checkVk(KHRWin32Surface.vkCreateWin32SurfaceKHR(vkInstance, surfCi, null, pSurf),
                    "vkCreateWin32SurfaceKHR");
            this.surface = pSurf.get(0);

            // 3. Select physical device deduplicated by UUID, matching OpenGL's active GPU
            selectPhysicalDevice(stack);

            // 4. Inspect device extensions & present_wait features
            IntBuffer devExtCount = stack.mallocInt(1);
            checkVk(VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (ByteBuffer) null, devExtCount, null),
                    "vkEnumerateDeviceExtensionProperties(count)");
            Set<String> devExts = new HashSet<>();
            VkExtensionProperties.Buffer extsBuf = VkExtensionProperties.malloc(devExtCount.get(0));
            try {
                checkVk(VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (ByteBuffer) null, devExtCount, extsBuf),
                        "vkEnumerateDeviceExtensionProperties(list)");
                for (int i = 0; i < extsBuf.capacity(); i++) {
                    devExts.add(extsBuf.get(i).extensionNameString());
                }
            } finally {
                extsBuf.free();
            }

            List<String> enabledDevExts = new ArrayList<>();
            enabledDevExts.add(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME);
            enabledDevExts.add(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
            enabledDevExts.add(KHRExternalSemaphoreWin32.VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME);

            boolean canPresentWait = devExts.contains(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME)
                    && devExts.contains(KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME);

            VkPhysicalDevicePresentIdFeaturesKHR presentIdFeat = null;
            VkPhysicalDevicePresentWaitFeaturesKHR presentWaitFeat = null;
            if (canPresentWait) {
                VkPhysicalDevicePresentWaitFeaturesKHR qWait = VkPhysicalDevicePresentWaitFeaturesKHR.calloc(stack)
                        .sType(KHRPresentWait.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_WAIT_FEATURES_KHR);
                VkPhysicalDevicePresentIdFeaturesKHR qId = VkPhysicalDevicePresentIdFeaturesKHR.calloc(stack)
                        .sType(KHRPresentId.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_ID_FEATURES_KHR)
                        .pNext(qWait.address());
                VkPhysicalDeviceFeatures2 qFeats = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        .pNext(qId.address());
                VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, qFeats);

                if (qId.presentId() && qWait.presentWait()) {
                    enabledDevExts.add(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
                    enabledDevExts.add(KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME);
                    presentWaitFeat = VkPhysicalDevicePresentWaitFeaturesKHR.calloc(stack)
                            .sType(KHRPresentWait.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_WAIT_FEATURES_KHR)
                            .presentWait(true);
                    presentIdFeat = VkPhysicalDevicePresentIdFeaturesKHR.calloc(stack)
                            .sType(KHRPresentId.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_ID_FEATURES_KHR)
                            .pNext(presentWaitFeat.address())
                            .presentId(true);
                    this.presentWaitEnabled = true;
                }
            }

            // 5. Find queue families: Graphics+Present
            findQueueFamilies(stack);

            // Use an offscreen RGBA8 compute target + hardware vkCmdBlitImage onto the WSI swapchain on presentQueueFamily.
            // Why?
            //  1) Avoids SPIR-V rgba8 <-> BGRA8 format mismatch on Windows swapchains.
            //  2) Avoids WDDM cross-adapter / OBS / RTSS layer issues with STORAGE_BIT or non-graphics queues touching WSI images.
            //  3) Already sets up the offscreen RGBA8 output target needed for Phase 2 6DoF multi-pass + HUD compositing!
            chooseSurfaceFormat(stack);
            this.directSwapchainStorage = false;
            this.computeQueueFamily = this.presentQueueFamily;
            this.dedicatedComputeQueue = false;

            boolean separateQueues = (computeQueueFamily != presentQueueFamily);
            VkDeviceQueueCreateInfo.Buffer queueCis = VkDeviceQueueCreateInfo.calloc(separateQueues ? 2 : 1, stack);
            queueCis.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(presentQueueFamily)
                    .pQueuePriorities(stack.floats(1.0f));
            if (separateQueues) {
                queueCis.get(1)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                        .queueFamilyIndex(computeQueueFamily)
                        .pQueuePriorities(stack.floats(1.0f));
            }

            PointerBuffer ppDevExts = stack.mallocPointer(enabledDevExts.size());
            for (String e : enabledDevExts) {
                ppDevExts.put(stack.UTF8(e));
            }
            ppDevExts.flip();

            VkDeviceCreateInfo devCi = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pNext(presentIdFeat != null ? presentIdFeat.address() : 0L)
                    .pQueueCreateInfos(queueCis)
                    .ppEnabledExtensionNames(ppDevExts);

            PointerBuffer pDev = stack.mallocPointer(1);
            checkVk(VK10.vkCreateDevice(physicalDevice, devCi, null, pDev), "vkCreateDevice");
            this.device = new VkDevice(pDev.get(0), physicalDevice, devCi);

            PointerBuffer pQ = stack.mallocPointer(1);
            VK10.vkGetDeviceQueue(device, presentQueueFamily, 0, pQ);
            this.presentQueue = new VkQueue(pQ.get(0), device);
            if (separateQueues) {
                VK10.vkGetDeviceQueue(device, computeQueueFamily, 0, pQ);
                this.computeQueue = new VkQueue(pQ.get(0), device);
            } else {
                this.computeQueue = this.presentQueue;
            }

            log.info("[AsyncWarp][VK] Initialized '{}' | presentQ={} computeQ={} (dedicated={}) | directStorage={} | presentWait={}",
                    deviceName, presentQueueFamily, computeQueueFamily, dedicatedComputeQueue,
                    directSwapchainStorage, presentWaitEnabled);
        }
    }

    private void selectPhysicalDevice(MemoryStack stack) {
        IntBuffer countBuf = stack.mallocInt(1);
        checkVk(VK10.vkEnumeratePhysicalDevices(vkInstance, countBuf, null), "vkEnumeratePhysicalDevices(count)");
        int rawCount = countBuf.get(0);
        if (rawCount <= 0) {
            throw new IllegalStateException("No Vulkan physical devices found");
        }
        PointerBuffer devs = stack.mallocPointer(rawCount);
        checkVk(VK10.vkEnumeratePhysicalDevices(vkInstance, countBuf, devs), "vkEnumeratePhysicalDevices(list)");

        Map<String, VkPhysicalDevice> byUuid = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        String targetHex = targetGlUuid != null ? bytesToHex(targetGlUuid) : null;

        for (int i = 0; i < rawCount; i++) {
            VkPhysicalDevice pd = new VkPhysicalDevice(devs.get(i), vkInstance);
            VkPhysicalDeviceIDProperties idProps = VkPhysicalDeviceIDProperties.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES);
            VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                    .pNext(idProps.address());
            VK11.vkGetPhysicalDeviceProperties2(pd, props2);

            byte[] uuid = new byte[16];
            idProps.deviceUUID().get(uuid);
            String hex = bytesToHex(uuid);
            if (!byUuid.containsKey(hex)) {
                byUuid.put(hex, pd);
                names.put(hex, props2.properties().deviceNameString());
            }
        }

        if (targetHex != null && byUuid.containsKey(targetHex)) {
            this.physicalDevice = byUuid.get(targetHex);
            this.deviceName = names.get(targetHex);
        } else {
            var first = byUuid.entrySet().iterator().next();
            this.physicalDevice = first.getValue();
            this.deviceName = names.get(first.getKey());
            log.warn("[AsyncWarp][VK] GL UUID {} not matched; falling back to '{}'", targetHex, deviceName);
        }
    }

    private void findQueueFamilies(MemoryStack stack) {
        IntBuffer countBuf = stack.mallocInt(1);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, null);
        int count = countBuf.get(0);
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.malloc(count, stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, props);

        IntBuffer supported = stack.mallocInt(1);
        int dedicatedCompute = -1;
        int anyCompute = -1;

        for (int i = 0; i < count; i++) {
            int flags = props.get(i).queueFlags();
            boolean g = (flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0;
            boolean c = (flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0;
            checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(physicalDevice, i, surface, supported),
                    "vkGetPhysicalDeviceSurfaceSupportKHR");
            boolean canPresent = supported.get(0) == VK10.VK_TRUE;

            if (g && canPresent && presentQueueFamily < 0) {
                presentQueueFamily = i;
            }
            if (c && !g && dedicatedCompute < 0) {
                dedicatedCompute = i;
            }
            if (c && anyCompute < 0) {
                anyCompute = i;
            }
        }

        if (presentQueueFamily < 0) {
            throw new IllegalStateException("No Vulkan queue family supports graphics + Win32 present");
        }
        if (dedicatedCompute >= 0) {
            computeQueueFamily = dedicatedCompute;
            dedicatedComputeQueue = true;
        } else {
            computeQueueFamily = anyCompute >= 0 ? anyCompute : presentQueueFamily;
            dedicatedComputeQueue = false;
        }
    }

    private void chooseSurfaceFormat(MemoryStack stack) {
        IntBuffer fmtCount = stack.mallocInt(1);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fmtCount, null),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(count)");
        VkSurfaceFormatKHR.Buffer fmts = VkSurfaceFormatKHR.malloc(fmtCount.get(0), stack);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fmtCount, fmts),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(list)");

        // Prefer non-sRGB UNORM because Minecraft's mainRenderTarget is already gamma-encoded RGBA8
        for (int i = 0; i < fmts.capacity(); i++) {
            int f = fmts.get(i).format();
            int cs = fmts.get(i).colorSpace();
            if ((f == VK10.VK_FORMAT_B8G8R8A8_UNORM || f == VK10.VK_FORMAT_R8G8B8A8_UNORM)
                    && cs == KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                swapchainFormat = f;
                swapchainColorSpace = cs;
                return;
            }
        }
        swapchainFormat = fmts.get(0).format();
        swapchainColorSpace = fmts.get(0).colorSpace();
    }

    private void initComputePipelineAndResources() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Linear sampler with clamp-to-edge
            VkSamplerCreateInfo sampCi = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(VK10.VK_FILTER_LINEAR)
                    .minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            LongBuffer pSamp = stack.mallocLong(1);
            checkVk(VK10.vkCreateSampler(device, sampCi, null, pSamp), "vkCreateSampler");
            linearSampler = pSamp.get(0);

            // Descriptor set layout: binding 0 = srcColor sampler2D, binding 1 = dstImage storage image2D
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            bindings.get(0)
                    .binding(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1)
                    .binding(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo dslCi = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(bindings);
            LongBuffer pDsl = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorSetLayout(device, dslCi, null, pDsl), "vkCreateDescriptorSetLayout");
            descriptorSetLayout = pDsl.get(0);

            // Pipeline layout with 96-byte push constants
            VkPushConstantRange.Buffer pcRange = VkPushConstantRange.calloc(1, stack);
            pcRange.get(0)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0)
                    .size(PUSH_CONSTANT_BYTES);
            VkPipelineLayoutCreateInfo plCi = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(descriptorSetLayout))
                    .pPushConstantRanges(pcRange);
            LongBuffer pPl = stack.mallocLong(1);
            checkVk(VK10.vkCreatePipelineLayout(device, plCi, null, pPl), "vkCreatePipelineLayout");
            pipelineLayout = pPl.get(0);

            // Compile 3DoF shader & create pipeline
            shaderDiskPath = shaderCompiler.ensureDiskShader(SHADER_3DOF_FILE);
            shaderLastModified = shaderCompiler.getLastModifiedMillis(shaderDiskPath);
            if (!buildOrReloadComputePipeline()) {
                throw new IllegalStateException("Initial 3DoF compute shader compilation failed");
            }

            // Descriptor pool & single dynamic descriptor set
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
            VkDescriptorPoolCreateInfo dpCi = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(1)
                    .pPoolSizes(poolSizes);
            LongBuffer pDp = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(device, dpCi, null, pDp), "vkCreateDescriptorPool");
            descriptorPool = pDp.get(0);

            VkDescriptorSetAllocateInfo dsAi = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPool)
                    .pSetLayouts(stack.longs(descriptorSetLayout));
            LongBuffer pDs = stack.mallocLong(1);
            checkVk(VK10.vkAllocateDescriptorSets(device, dsAi, pDs), "vkAllocateDescriptorSets");
            descriptorSet = pDs.get(0);

            // Command pool & reusable command buffer on computeQueueFamily
            VkCommandPoolCreateInfo cpCi = VkCommandPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(computeQueueFamily);
            LongBuffer pCp = stack.mallocLong(1);
            checkVk(VK10.vkCreateCommandPool(device, cpCi, null, pCp), "vkCreateCommandPool");
            computeCmdPool = pCp.get(0);

            VkCommandBufferAllocateInfo cbAi = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(computeCmdPool)
                    .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1);
            PointerBuffer pCb = stack.mallocPointer(1);
            checkVk(VK10.vkAllocateCommandBuffers(device, cbAi, pCb), "vkAllocateCommandBuffers");
            computeCmdBuf = new VkCommandBuffer(pCb.get(0), device);

            // Sync primitives
            VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer pSem = stack.mallocLong(1);
            checkVk(VK10.vkCreateSemaphore(device, semCi, null, pSem), "vkCreateSemaphore(imgAvail)");
            imageAvailableSem = pSem.get(0);
            checkVk(VK10.vkCreateSemaphore(device, semCi, null, pSem), "vkCreateSemaphore(renderDone)");
            renderFinishedSem = pSem.get(0);

            VkFenceCreateInfo fenceCi = VkFenceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                    .flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
            LongBuffer pFence = stack.mallocLong(1);
            checkVk(VK10.vkCreateFence(device, fenceCi, null, pFence), "vkCreateFence");
            inFlightFence = pFence.get(0);
        }
    }

    private boolean buildOrReloadComputePipeline() {
        String src = shaderCompiler.loadShaderSource(SHADER_3DOF_FILE);
        ByteBuffer spirv = shaderCompiler.compileCompute(SHADER_3DOF_FILE, src);
        if (spirv == null) {
            return false;
        }
        long shaderMod = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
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
                    .layout(pipelineLayout);
            LongBuffer pPipe = stack.mallocLong(1);
            checkVk(VK10.vkCreateComputePipelines(device, VK10.VK_NULL_HANDLE, cpCi, null, pPipe),
                    "vkCreateComputePipelines");
            long newPipe = pPipe.get(0);

            if (computePipeline != 0L) {
                VK10.vkDeviceWaitIdle(device);
                VK10.vkDestroyPipeline(device, computePipeline, null);
                log.info("[AsyncWarp][Shader] Hot-reloaded {} compute pipeline cleanly!", SHADER_3DOF_FILE);
            }
            computePipeline = newPipe;
            return true;
        } finally {
            if (shaderMod != 0L) {
                VK10.vkDestroyShaderModule(device, shaderMod, null);
            }
            MemoryUtil.memFree(spirv);
        }
    }

    private boolean recreateSwapchain() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.malloc(stack);
            int capRes = KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, surface, caps);
            if (capRes != VK10.VK_SUCCESS) {
                return false;
            }
            int w = caps.currentExtent().width();
            int h = caps.currentExtent().height();
            if (w == 0 || h == 0 || w == 0xFFFFFFFF || h == 0xFFFFFFFF) {
                // Window minimized or invisible
                return false;
            }

            VK10.vkDeviceWaitIdle(device);
            destroySwapchainOnly();

            int targetFps = AsyncWarpConfig.get().getTargetWarpFps();
            int chosenPresentMode = pickPresentMode(stack, targetFps);
            this.activePresentMode = chosenPresentMode;
            this.lastConfiguredTargetFps = targetFps;

            int minImages = Math.max(3, caps.minImageCount());
            if (caps.maxImageCount() > 0 && minImages > caps.maxImageCount()) {
                minImages = caps.maxImageCount();
            }

            int usage = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            if (directSwapchainStorage) {
                usage |= VK10.VK_IMAGE_USAGE_STORAGE_BIT;
            }

            boolean concurrent = (computeQueueFamily != presentQueueFamily);
            VkSwapchainCreateInfoKHR scCi = VkSwapchainCreateInfoKHR.calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                    .surface(surface)
                    .minImageCount(minImages)
                    .imageFormat(swapchainFormat)
                    .imageColorSpace(swapchainColorSpace)
                    .imageArrayLayers(1)
                    .imageUsage(usage)
                    .preTransform(caps.currentTransform())
                    .compositeAlpha(KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                    .presentMode(chosenPresentMode)
                    .clipped(true)
                    .oldSwapchain(VK10.VK_NULL_HANDLE);
            scCi.imageExtent().set(w, h);

            if (concurrent) {
                scCi.imageSharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                        .pQueueFamilyIndices(stack.ints(presentQueueFamily, computeQueueFamily));
            } else {
                scCi.imageSharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            }

            LongBuffer pSc = stack.mallocLong(1);
            checkVk(KHRSwapchain.vkCreateSwapchainKHR(device, scCi, null, pSc), "vkCreateSwapchainKHR");
            this.swapchain = pSc.get(0);
            this.swapchainWidth = w;
            this.swapchainHeight = h;
            this.lastPresentId = 0L;

            IntBuffer imgCount = stack.mallocInt(1);
            checkVk(KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, imgCount, null),
                    "vkGetSwapchainImagesKHR(count)");
            int n = imgCount.get(0);
            LongBuffer pImgs = stack.mallocLong(n);
            checkVk(KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, imgCount, pImgs),
                    "vkGetSwapchainImagesKHR(list)");

            this.swapchainImages = new long[n];
            this.swapchainViews = new long[n];
            for (int i = 0; i < n; i++) {
                swapchainImages[i] = pImgs.get(i);
                VkImageViewCreateInfo ivCi = VkImageViewCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(swapchainImages[i])
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                        .format(swapchainFormat);
                ivCi.subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1);
                LongBuffer pView = stack.mallocLong(1);
                checkVk(VK10.vkCreateImageView(device, ivCi, null, pView), "vkCreateImageView(swapchain)");
                swapchainViews[i] = pView.get(0);
            }

            if (!directSwapchainStorage) {
                createFallbackOutputImage(stack, w, h);
            }

            log.info("[AsyncWarp][VK] Swapchain ready: {}x{}, {} images, format={}, mode={}, directStorage={}",
                    w, h, n, swapchainFormat, presentModeName(chosenPresentMode), directSwapchainStorage);
            return true;
        }
    }

    private void createFallbackOutputImage(MemoryStack stack, int w, int h) {
        VkImageCreateInfo imgCi = VkImageCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK10.VK_IMAGE_TYPE_2D)
                .format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                .usage(VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        imgCi.extent().set(w, h, 1);
        LongBuffer pImg = stack.mallocLong(1);
        checkVk(VK10.vkCreateImage(device, imgCi, null, pImg), "vkCreateImage(fallback)");
        fallbackOutImage = pImg.get(0);

        VkMemoryRequirements req = VkMemoryRequirements.malloc(stack);
        VK10.vkGetImageMemoryRequirements(device, fallbackOutImage, req);
        VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.malloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
        int memType = -1;
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((req.memoryTypeBits() & (1 << i)) != 0
                    && (memProps.memoryTypes(i).propertyFlags() & VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                memType = i;
                break;
            }
        }
        VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(req.size())
                .memoryTypeIndex(memType);
        LongBuffer pMem = stack.mallocLong(1);
        checkVk(VK10.vkAllocateMemory(device, ai, null, pMem), "vkAllocateMemory(fallback)");
        fallbackOutMemory = pMem.get(0);
        checkVk(VK10.vkBindImageMemory(device, fallbackOutImage, fallbackOutMemory, 0L), "vkBindImageMemory(fallback)");

        VkImageViewCreateInfo ivCi = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(fallbackOutImage)
                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                .format(VK10.VK_FORMAT_R8G8B8A8_UNORM);
        ivCi.subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        LongBuffer pView = stack.mallocLong(1);
        checkVk(VK10.vkCreateImageView(device, ivCi, null, pView), "vkCreateImageView(fallback)");
        fallbackOutView = pView.get(0);
    }

    private int pickPresentMode(MemoryStack stack, int targetFps) {
        IntBuffer cnt = stack.mallocInt(1);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice, surface, cnt, null),
                "vkGetPhysicalDeviceSurfacePresentModesKHR(count)");
        IntBuffer modes = stack.mallocInt(cnt.get(0));
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice, surface, cnt, modes),
                "vkGetPhysicalDeviceSurfacePresentModesKHR(list)");

        StringBuilder modeList = new StringBuilder();
        boolean hasMailbox = false;
        boolean hasImmediate = false;
        for (int i = 0; i < modes.capacity(); i++) {
            int m = modes.get(i);
            if (i > 0) modeList.append(',');
            modeList.append(presentModeName(m));
            if (m == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR) hasMailbox = true;
            if (m == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR) hasImmediate = true;
        }
        log.info("[AsyncWarp][VK] Surface supported present modes: [{}]", modeList);

        // targetFps == -1 => explicit VSync FIFO+PresentWait
        // targetFps == 0  => Auto monitor Hz (prefer MAILBOX paced to monitor Hz so 2560x1440 never halves to 82.5Hz!)
        // targetFps > 0   => Custom 1..1000 FPS (prefer MAILBOX -> IMMEDIATE -> FIFO)
        if (targetFps < 0) {
            return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        }
        if (hasMailbox) return KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR;
        if (targetFps > 0 && hasImmediate) return KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
        return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
    }

    private void renderLoop() {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Quaternionf qCur = new Quaternionf();
        Quaternionf qDelta = new Quaternionf();
        Matrix3f rotCurToSrc = new Matrix3f();
        float[] yawPitchDelta = new float[2];
        ByteBuffer pushBuf = MemoryUtil.memAlloc(PUSH_CONSTANT_BYTES);
        FloatBuffer pushFloats = pushBuf.asFloatBuffer();

        long fpsWindowStart = System.nanoTime();
        long fpsWindowFrames = 0L;
        long lastFrameEndNanos = System.nanoTime();
        long nextCustomPacingNanos = System.nanoTime();

        try {
            while (running.get()) {
                if (!cfg.isEnabled() || !overlayVisible.get() || !mailbox.hasPublishedFrame()) {
                    presentingLive = false;
                    lastPresentId = 0L;
                    sleepMillis(5);
                    lastFrameEndNanos = System.nanoTime();
                    nextCustomPacingNanos = lastFrameEndNanos;
                    continue;
                }

                // Hot-reload shader check at 2Hz
                long nowNs = System.nanoTime();
                if (cfg.isShaderHotReload() && nowNs - lastShaderPollNanos > 500_000_000L) {
                    lastShaderPollNanos = nowNs;
                    long mod = shaderCompiler.getLastModifiedMillis(shaderDiskPath);
                    if (mod != 0L && mod != shaderLastModified) {
                        shaderLastModified = mod;
                        buildOrReloadComputePipeline();
                    }
                }

                // Recreate swapchain on first visible frame, resize, or target FPS mode toggle
                int reqGen = requestedSwapchainGen.get();
                if (swapchain == 0L || reqGen != appliedSwapchainGen || cfg.getTargetWarpFps() != lastConfiguredTargetFps) {
                    if (!recreateSwapchain()) {
                        presentingLive = false;
                        sleepMillis(16);
                        continue;
                    }
                    appliedSwapchainGen = reqGen;
                    nextCustomPacingNanos = System.nanoTime();
                }

                // 1. Frame pacing BEFORE sampling freshest mouse input (late-latch!)
                paceBeforeWarp(cfg, nextCustomPacingNanos);
                int effectiveTargetFps = resolveEffectivePacingFps(cfg);
                if (effectiveTargetFps > 0) {
                    long periodNs = Math.round(1_000_000_000.0 / effectiveTargetFps);
                    long tNow = System.nanoTime();
                    nextCustomPacingNanos = Math.max(tNow, nextCustomPacingNanos + periodNs);
                }

                // 2. Acquire next swapchain image
                int imgIdx;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    IntBuffer pImgIdx = stack.mallocInt(1);
                    int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                            device, swapchain, 100_000_000L, imageAvailableSem, VK10.VK_NULL_HANDLE, pImgIdx);
                    if (acqRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                        markSwapchainDirty();
                        continue;
                    } else if (acqRes != VK10.VK_SUCCESS && acqRes != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                        if (acqRes == VK10.VK_TIMEOUT) {
                            continue;
                        }
                        log.warn("[AsyncWarp][VK] vkAcquireNextImageKHR returned {}", acqRes);
                        markSwapchainDirty();
                        continue;
                    }
                    imgIdx = pImgIdx.get(0);
                }

                // 3. Pin mailbox slot & drain ALL pending GL->VK semaphores atomically
                mailbox.lockConsumerRead();
                boolean submitted = false;
                try {
                    FrameMailbox.SlotSet set = mailbox.getActiveSetLocked();
                    SharedFrameSlot slot = mailbox.acquireLatestForConsumerLocked(set);
                    if (slot == null) {
                        continue;
                    }

                    // 4. Late-latch freshest Raw Input mouse delta right before dispatch!
                    FramePose pose = slot.pose;
                    boolean doWarp = pose.warpEligible
                            && cfg.getReprojectionMode() == AsyncWarpConfig.ReprojectionMode.DOF_3
                            && rawInput.isClaimed();

                    float dYaw = 0.0f;
                    float dPitch = 0.0f;
                    if (doWarp) {
                        double pendingDx = rawInput.getRawTotalDx() - pose.mcTotalDxAtCapture;
                        double pendingDy = rawInput.getRawTotalDy() - pose.mcTotalDyAtCapture;
                        rawInput.computeAngleDeltaDeg(pendingDx, pendingDy, yawPitchDelta);
                        dYaw = yawPitchDelta[0];
                        dPitch = yawPitchDelta[1];
                    }
                    lastYawDeltaDeg = dYaw;
                    lastPitchDeltaDeg = dPitch;

                    boolean actuallyRotating = doWarp && (Math.abs(dYaw) > 1e-4f || Math.abs(dPitch) > 1e-4f);
                    if (actuallyRotating) {
                        float curYaw = pose.yawDeg + dYaw;
                        float curPitch = Math.max(-90.0f, Math.min(90.0f, pose.pitchDeg + dPitch));
                        FramePose.buildMcCameraQuaternion(curYaw, curPitch, pose.rollDeg, qCur);
                        // rotCurToSrc = q_src^-1 * q_cur
                        pose.cameraRotation.conjugate(qDelta).mul(qCur);
                        rotCurToSrc.set(qDelta);
                    } else {
                        rotCurToSrc.identity();
                    }

                    // Pack 96-byte push constants (column-major mat3 as 3 vec4s + dims + proj + flags)
                    pushFloats.clear();
                    pushFloats.put(rotCurToSrc.m00).put(rotCurToSrc.m01).put(rotCurToSrc.m02).put(0.0f);
                    pushFloats.put(rotCurToSrc.m10).put(rotCurToSrc.m11).put(rotCurToSrc.m12).put(0.0f);
                    pushFloats.put(rotCurToSrc.m20).put(rotCurToSrc.m21).put(rotCurToSrc.m22).put(0.0f);
                    pushFloats.put((float) swapchainWidth).put((float) swapchainHeight)
                            .put((float) slot.width).put((float) slot.height);
                    float m00 = pose.projM00 != 0.0f ? pose.projM00 : 1.0f;
                    float m11 = pose.projM11 != 0.0f ? pose.projM11 : 1.0f;
                    pushFloats.put(m00).put(m11).put(1.0f / m00).put(1.0f / m11);
                    pushFloats.put(actuallyRotating ? 1.0f : 0.0f).put(0.0f).put(0.0f).put(0.0f);
                    pushFloats.flip();

                    // Collect pending GL semaphores across the SlotSet (at most wait on ALL pending so none stay signaled)
                    long[] waitSems = new long[1 + FrameMailbox.SLOT_COUNT];
                    int[] waitStages = new int[1 + FrameMailbox.SLOT_COUNT];
                    int waitCount = 0;
                    waitSems[waitCount] = imageAvailableSem;
                    waitStages[waitCount] = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
                    waitCount++;

                    for (SharedFrameSlot s : set.slots) {
                        if (s.glDoneSemPending.compareAndSet(true, false)) {
                            waitSems[waitCount] = s.vkGlDoneSem;
                            waitStages[waitCount] = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
                            waitCount++;
                        }
                    }
                    mailbox.clearPendingFlag();

                    long tGpu0 = System.nanoTime();
                    recordAndSubmitWarp(slot, imgIdx, pushBuf, waitSems, waitStages, waitCount);
                    submitted = true;

                    // Present to swapchain
                    presentSwapchainImage(imgIdx);

                    // Wait on the short compute fence (~0.15-0.3ms) BEFORE releasing mailbox readLock
                    // so GPU has finished reading `slot` and we get exact compute execution telemetry!
                    checkVk(VK10.vkWaitForFences(device, inFlightFence, true, 1_000_000_000L), "vkWaitForFences");
                    double gpuMs = (System.nanoTime() - tGpu0) / 1_000_000.0;
                    lastComputeMs = gpuMs;
                    ewmaComputeMs = ewmaComputeMs == 0.0 ? gpuMs : (ewmaComputeMs * 0.9 + gpuMs * 0.1);

                    presentingLive = true;
                    totalWarpedFrames++;
                    fpsWindowFrames++;

                    long nowEnd = System.nanoTime();
                    double dtMs = (nowEnd - lastFrameEndNanos) / 1_000_000.0;
                    lastFrameEndNanos = nowEnd;
                    lastFrameIntervalMs = dtMs;
                    recordFrameInterval(dtMs);

                    if (nowEnd - fpsWindowStart >= 1_000_000_000L) {
                        double secs = (nowEnd - fpsWindowStart) / 1_000_000_000.0;
                        warpFps = fpsWindowFrames / secs;
                        fpsWindowFrames = 0L;
                        fpsWindowStart = nowEnd;
                    }
                } finally {
                    if (!submitted) {
                        // In case we acquired an image before mailbox had a valid slot (rare resize race)
                        markSwapchainDirty();
                    }
                    mailbox.unlockConsumerRead();
                }
            }
        } finally {
            MemoryUtil.memFree(pushBuf);
        }
    }

    private int resolveEffectivePacingFps(AsyncWarpConfig cfg) {
        int configured = cfg.getTargetWarpFps();
        if (configured > 0) return configured;
        if (configured == 0 && activePresentMode != KHRSurface.VK_PRESENT_MODE_FIFO_KHR) {
            // Auto-pace MAILBOX to monitor refresh rate (e.g. 165Hz) for locked refresh without half-rate FIFO stalls
            return Math.max(60, monitorRefreshHz.get());
        }
        return 0; // FIFO hardware VSync pacing
    }

    private void paceBeforeWarp(AsyncWarpConfig cfg, long nextCustomTargetNanos) {
        int effectiveFps = resolveEffectivePacingFps(cfg);
        if (effectiveFps == 0) {
            // Explicit FIFO VSync mode: wait for previous present to scan out
            if (presentWaitEnabled && lastPresentId > 0L && swapchain != 0L) {
                int wRes = KHRPresentWait.vkWaitForPresentKHR(device, swapchain, lastPresentId, 50_000_000L);
                long vblankNow = System.nanoTime();
                if (wRes == VK10.VK_SUCCESS) {
                    if (lastVblankNanos > 0L) {
                        long dt = vblankNow - lastVblankNanos;
                        if (dt > 2_000_000L && dt < 40_000_000L) {
                            ewmaRefreshPeriodNs = ewmaRefreshPeriodNs * 0.92 + dt * 0.08;
                        }
                    }
                    lastVblankNanos = vblankNow;

                    double leadMs = cfg.getLateLatchLeadMs();
                    if (leadMs > 0.05) {
                        double periodNs = Math.min(ewmaRefreshPeriodNs, 1_000_000_000.0 / Math.max(30, monitorRefreshHz.get()));
                        long leadNs = Math.round(leadMs * 1_000_000.0);
                        long sleepNs = Math.round(periodNs) - leadNs;
                        if (sleepNs > 500_000L && sleepNs < 30_000_000L) {
                            preciseSleepUntil(vblankNow + sleepNs);
                        }
                    }
                }
            }
        } else {
            // MAILBOX / IMMEDIATE precision frame pacing
            preciseSleepUntil(nextCustomTargetNanos);
        }
    }

    private static void preciseSleepUntil(long targetNanos) {
        long rem = targetNanos - System.nanoTime();
        if (rem <= 0L) return;
        // Park until 0.35ms before target, then short spin-yield tail for sub-0.1ms accuracy
        if (rem > 1_500_000L) {
            LockSupport.parkNanos(rem - 1_000_000L);
        }
        while (System.nanoTime() < targetNanos) {
            Thread.onSpinWait();
        }
    }

    private void recordAndSubmitWarp(
            SharedFrameSlot slot,
            int swapchainImgIdx,
            ByteBuffer pushBuf,
            long[] waitSems,
            int[] waitStages,
            int waitCount
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long dstView = directSwapchainStorage ? swapchainViews[swapchainImgIdx] : fallbackOutView;

            // Update descriptor set with current slot's color texture and target storage image
            VkDescriptorImageInfo.Buffer srcInfo = VkDescriptorImageInfo.calloc(1, stack);
            srcInfo.get(0)
                    .sampler(linearSampler)
                    .imageView(slot.vkColorView)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkDescriptorImageInfo.Buffer dstInfo = VkDescriptorImageInfo.calloc(1, stack);
            dstInfo.get(0)
                    .imageView(dstView)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descriptorSet)
                    .dstBinding(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .pImageInfo(srcInfo);
            writes.get(1)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descriptorSet)
                    .dstBinding(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .pImageInfo(dstInfo);
            VK10.vkUpdateDescriptorSets(device, writes, null);

            checkVk(VK10.vkResetFences(device, inFlightFence), "vkResetFences");
            checkVk(VK10.vkResetCommandBuffer(computeCmdBuf, 0), "vkResetCommandBuffer");

            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkVk(VK10.vkBeginCommandBuffer(computeCmdBuf, begin), "vkBeginCommandBuffer");

            long targetImage = directSwapchainStorage ? swapchainImages[swapchainImgIdx] : fallbackOutImage;

            // Transition compute output image UNDEFINED -> GENERAL
            cmdImageBarrier(
                    stack, computeCmdBuf, targetImage,
                    0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
            );

            // Dispatch 3DoF warp compute shader
            VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, computePipeline);
            VK10.vkCmdBindDescriptorSets(
                    computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
            VK10.vkCmdPushConstants(
                    computeCmdBuf, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushBuf);
            int groupsX = (swapchainWidth + 15) / 16;
            int groupsY = (swapchainHeight + 15) / 16;
            VK10.vkCmdDispatch(computeCmdBuf, groupsX, groupsY, 1);

            if (directSwapchainStorage) {
                // Transition swapchain image GENERAL -> PRESENT_SRC_KHR
                cmdImageBarrier(
                        stack, computeCmdBuf, swapchainImages[swapchainImgIdx],
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, 0,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT
                );
            } else {
                // Blit fallback RGBA8 output -> swapchain image (on graphics/present queue)
                cmdImageBarrier(
                        stack, computeCmdBuf, fallbackOutImage,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
                );
                cmdImageBarrier(
                        stack, computeCmdBuf, swapchainImages[swapchainImgIdx],
                        0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
                );

                VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
                blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.get(0).srcOffsets(0).set(0, 0, 0);
                blit.get(0).srcOffsets(1).set(swapchainWidth, swapchainHeight, 1);
                blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.get(0).dstOffsets(0).set(0, 0, 0);
                blit.get(0).dstOffsets(1).set(swapchainWidth, swapchainHeight, 1);
                VK10.vkCmdBlitImage(
                        computeCmdBuf,
                        fallbackOutImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        swapchainImages[swapchainImgIdx], VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        blit, VK10.VK_FILTER_NEAREST
                );

                cmdImageBarrier(
                        stack, computeCmdBuf, swapchainImages[swapchainImgIdx],
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, 0,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT
                );
            }

            checkVk(VK10.vkEndCommandBuffer(computeCmdBuf), "vkEndCommandBuffer");

            LongBuffer pWaitSems = stack.mallocLong(waitCount);
            IntBuffer pWaitStages = stack.mallocInt(waitCount);
            for (int i = 0; i < waitCount; i++) {
                pWaitSems.put(waitSems[i]);
                pWaitStages.put(waitStages[i]);
            }
            pWaitSems.flip();
            pWaitStages.flip();

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(waitCount)
                    .pWaitSemaphores(pWaitSems)
                    .pWaitDstStageMask(pWaitStages)
                    .pCommandBuffers(stack.pointers(computeCmdBuf))
                    .pSignalSemaphores(stack.longs(renderFinishedSem));

            checkVk(VK10.vkQueueSubmit(computeQueue, submit, inFlightFence), "vkQueueSubmit");
        }
    }

    private void presentSwapchainImage(int imgIdx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long nextId = ++presentIdCounter;
            VkPresentIdKHR presentIdStruct = null;
            if (presentWaitEnabled) {
                presentIdStruct = VkPresentIdKHR.calloc(stack)
                        .sType(KHRPresentId.VK_STRUCTURE_TYPE_PRESENT_ID_KHR)
                        .swapchainCount(1)
                        .pPresentIds(stack.longs(nextId));
            }

            VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pNext(presentIdStruct != null ? presentIdStruct.address() : 0L)
                    .pWaitSemaphores(stack.longs(renderFinishedSem))
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain))
                    .pImageIndices(stack.ints(imgIdx));

            int res = KHRSwapchain.vkQueuePresentKHR(presentQueue, presentInfo);
            if (res == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || res == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                markSwapchainDirty();
            } else if (res != VK10.VK_SUCCESS) {
                log.warn("[AsyncWarp][VK] vkQueuePresentKHR returned {}", res);
                markSwapchainDirty();
            } else if (presentWaitEnabled) {
                lastPresentId = nextId;
            }
        }
    }

    private void recordFrameInterval(double dtMs) {
        if (dtMs <= 0.0 || dtMs > 500.0) return;
        intervalWindowMs[intervalCursor] = dtMs;
        intervalCursor = (intervalCursor + 1) % intervalWindowMs.length;
        if (intervalCount < intervalWindowMs.length) {
            intervalCount++;
        }
        if ((intervalCursor & 63) == 0 && intervalCount >= 32) {
            double[] copy = Arrays.copyOf(intervalWindowMs, intervalCount);
            Arrays.sort(copy);
            int p99Idx = Math.min(copy.length - 1, (int) Math.floor(copy.length * 0.99));
            p99FrameIntervalMs = copy[p99Idx];
        }
    }

    private static void cmdImageBarrier(
            MemoryStack stack,
            VkCommandBuffer cmd,
            long image,
            int srcAccess,
            int dstAccess,
            int oldLayout,
            int newLayout,
            int srcStage,
            int dstStage
    ) {
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
        barrier.get(0)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1));
        VK10.vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, barrier);
    }

    private void destroySwapchainOnly() {
        if (device == null) return;
        if (fallbackOutView != 0L) {
            VK10.vkDestroyImageView(device, fallbackOutView, null);
            fallbackOutView = 0L;
        }
        if (fallbackOutImage != 0L) {
            VK10.vkDestroyImage(device, fallbackOutImage, null);
            fallbackOutImage = 0L;
        }
        if (fallbackOutMemory != 0L) {
            VK10.vkFreeMemory(device, fallbackOutMemory, null);
            fallbackOutMemory = 0L;
        }
        for (long v : swapchainViews) {
            if (v != 0L) VK10.vkDestroyImageView(device, v, null);
        }
        swapchainViews = new long[0];
        swapchainImages = new long[0];
        if (swapchain != 0L) {
            KHRSwapchain.vkDestroySwapchainKHR(device, swapchain, null);
            swapchain = 0L;
        }
        swapchainWidth = 0;
        swapchainHeight = 0;
        lastPresentId = 0L;
    }

    private void cleanupVulkan() {
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
            destroySwapchainOnly();
            if (inFlightFence != 0L) VK10.vkDestroyFence(device, inFlightFence, null);
            if (renderFinishedSem != 0L) VK10.vkDestroySemaphore(device, renderFinishedSem, null);
            if (imageAvailableSem != 0L) VK10.vkDestroySemaphore(device, imageAvailableSem, null);
            if (computeCmdPool != 0L) VK10.vkDestroyCommandPool(device, computeCmdPool, null);
            if (descriptorPool != 0L) VK10.vkDestroyDescriptorPool(device, descriptorPool, null);
            if (computePipeline != 0L) VK10.vkDestroyPipeline(device, computePipeline, null);
            if (pipelineLayout != 0L) VK10.vkDestroyPipelineLayout(device, pipelineLayout, null);
            if (descriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
            if (linearSampler != 0L) VK10.vkDestroySampler(device, linearSampler, null);
            VK10.vkDestroyDevice(device, null);
            device = null;
        }
        if (surface != 0L && vkInstance != null) {
            KHRSurface.vkDestroySurfaceKHR(vkInstance, surface, null);
            surface = 0L;
        }
        if (vkInstance != null) {
            VK10.vkDestroyInstance(vkInstance, null);
            vkInstance = null;
        }
        log.info("[AsyncWarp][VK] Vulkan resources destroyed cleanly.");
    }

    private static void sleepMillis(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String presentModeName(int mode) {
        return switch (mode) {
            case KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR -> "IMMEDIATE";
            case KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR -> "MAILBOX";
            case KHRSurface.VK_PRESENT_MODE_FIFO_KHR -> "FIFO";
            case KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR -> "FIFO_RELAXED";
            default -> "MODE_" + mode;
        };
    }

    private static void checkVk(int res, String op) {
        if (res != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + res);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
