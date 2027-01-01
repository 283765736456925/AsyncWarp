package com.fpsgogogo.asyncwarp.vulkan;

import com.fpsgogogo.asyncwarp.benchmark.VramSnapshot;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.core.CameraTrajectoryTracker;
import com.fpsgogogo.asyncwarp.core.FrameMailbox;
import com.fpsgogogo.asyncwarp.core.FramePose;
import com.fpsgogogo.asyncwarp.core.SharedFrameSlot;
import com.fpsgogogo.asyncwarp.input.MovementInputProbe;
import com.fpsgogogo.asyncwarp.input.RawInputMouseTracker;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import com.fpsgogogo.asyncwarp.win32.Win32Util;
import com.fpsgogogo.asyncwarp.win32.Win32VBlankClock;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.Configuration;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTGlobalPriority;
import org.lwjgl.vulkan.EXTMemoryBudget;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.KHRGlobalPriority;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRWin32Surface;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkClearColorValue;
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
import org.lwjgl.vulkan.VkDeviceQueueGlobalPriorityCreateInfoKHR;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceGlobalPriorityQueryFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryBudgetPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentWaitFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyGlobalPriorityPropertiesKHR;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkQueueFamilyProperties2;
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
 * Dedicated 165Hz Vulkan AsyncWarp presentation & 3DoF/6DoF reprojection engine (Phase 2).
 *
 * Pipeline stages (all hot-reloadable GLSL compute shaders):
 *  - Fast Path (`reproject_3dof.comp`):
 *      1) Menus/non-split: exact 1:1 passthrough from overlayColor
 *      2) In-world stationary: exact 1:1 integer center crop from Overscan world + Hand/HUD composite
 *      3) Pure rotation (3DoF or zero translation): Overscan-aware rotation warp + Hand/HUD composite
 *  - Full 6DoF Path (when translation > 1e-4 blocks and mode == DOF_6):
 *      Pass 1 (`reproject_6dof_splat.comp`): crack-free forward depth splat -> curDepthMin (full-res)
 *                                            + optional half-res history depth splat -> histDepthMin
 *      Pass 2 (`reproject_6dof_resolve.comp`): exact backward 6DoF shading + 3DoF sky separation
 *                                              + Layer 2 history 3D frame backfill
 *      Pass 3a (`reproject_6dof_pull.comp`): 5-level depth-aware background-biased pyramid downsample
 *      Pass 3b+4 (`reproject_6dof_push.comp`): pyramid upsample hole fill + crisp unwarped Hand/2D HUD composite
 */
public final class VulkanWarpRenderer {
    private static final String SHADER_FAST = "reproject_3dof.comp";
    private static final String SHADER_SPLAT = "reproject_6dof_splat.comp";
    private static final String SHADER_RESOLVE = "reproject_6dof_resolve.comp";
    private static final String SHADER_PULL = "reproject_6dof_pull.comp";
    private static final String SHADER_PUSH = "reproject_6dof_push.comp";
    private static final String SHADER_RCAS = "upscale_rcas.comp";

    private static final int UBO_SIZE_BYTES = 752; // 10 x mat4 (640B) + 7 x vec4 (112B)
    private static final int PUSH_16_BYTES = 16;   // ivec4 / 3xi32+f32
    private static final int PUSH_20_BYTES = 20;   // ivec4 + i32 (PullPush)
    private static final int PUSH_32_BYTES = 32;   // RcasPush with previewZoom + motionBlur velocity + frameIndex
    private static final int MAX_PYR_LEVELS = 13;  // Full convergence down to 1x1 up to 8K
    private int activePyrLevels = 11;              // Dynamically sized per swapchain (1080p -> 11 levels -> 1x1)

    static {
        Integer cur = Configuration.STACK_SIZE.get();
        if (cur == null || cur < 512) {
            Configuration.STACK_SIZE.set(512);
        }
    }

    private static final class GpuImage {
        long image;
        long memory;
        long view;
        int width;
        int height;

        void destroy(VkDevice dev) {
            if (view != 0L) {
                VK10.vkDestroyImageView(dev, view, null);
                view = 0L;
            }
            if (image != 0L) {
                VK10.vkDestroyImage(dev, image, null);
                image = 0L;
            }
            if (memory != 0L) {
                VK10.vkFreeMemory(dev, memory, null);
                memory = 0L;
            }
            width = 0;
            height = 0;
        }
    }

    private final long hInstance;
    private final long overlayHwnd;
    private final byte[] targetGlUuid;
    private final FrameMailbox mailbox;
    private final RawInputMouseTracker rawInput;
    private final CameraTrajectoryTracker trajectory;
    private volatile MovementInputProbe movementProbe;
    private final ShaderCompiler shaderCompiler;
    private final Logger log;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private final AtomicBoolean overlayVisible = new AtomicBoolean(false);
    private final AtomicInteger requestedSwapchainGen = new AtomicInteger(1);
    private int appliedSwapchainGen = 0;
    private final AtomicInteger monitorRefreshHz = new AtomicInteger(165);
    private final AtomicBoolean onPrimaryMonitor = new AtomicBoolean(true);

    private Thread thread;
    private volatile Throwable initFailure;

    // Vulkan core handles
    private volatile VkInstance vkInstance;
    private volatile VkPhysicalDevice physicalDevice;
    private volatile VkDevice device;
    private volatile String deviceName = "Unknown";

    private long surface = 0L;
    private int presentQueueFamily = -1;
    private int computeQueueFamily = -1;
    private boolean dedicatedComputeQueue = false;
    private boolean usingAsyncComputeQueue = false;
    private boolean separateWatcherQueue = false;
    private String activeGlobalPriorityName = "default";
    private VkQueue presentQueue;
    private VkQueue computeQueue;
    private VkQueue glSyncWatcherQueue;

    private boolean presentWaitEnabled = false;
    private volatile boolean memoryBudgetSupported = false;
    private volatile double totalDeviceLocalVramMb = 0.0;
    private volatile boolean destroyedCore = false;
    private float timestampPeriodNs = 1.0f;
    private boolean timestampsSupported = false;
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

    // Offscreen output & 6DoF intermediate images (recreated with swapchain size)
    private final GpuImage finalOutImg = new GpuImage();
    private final GpuImage worldSharpenInImg = new GpuImage();
    private final GpuImage curDepthMinImg = new GpuImage();
    private final GpuImage histDepthMinImg = new GpuImage();
    private final GpuImage warpColorImg = new GpuImage();
    private final GpuImage warpDepthImg = new GpuImage();
    private final GpuImage[] pyrColor = new GpuImage[MAX_PYR_LEVELS];
    private final GpuImage[] pyrDepth = new GpuImage[MAX_PYR_LEVELS];

    // Samplers, UBO, descriptor layouts, pipeline layouts, compute pipelines
    private long linearSampler = 0L;
    private long nearestSampler = 0L;

    private long uboBuffer = 0L;
    private long uboMemory = 0L;
    private long uboMappedAddr = 0L;

    private long fastDsl = 0L, fastPipeLayout = 0L, fastPipeline = 0L;
    private long splatDsl = 0L, splatPipeLayout = 0L, splatPipeline = 0L;
    private long resolveDsl = 0L, resolvePipeLayout = 0L, resolvePipeline = 0L;
    private long pullDsl = 0L, pullPipeLayout = 0L, pullPipeline = 0L;
    private long pushDsl = 0L, pushPipeLayout = 0L, pushPipeline = 0L;
    private long rcasDsl = 0L, rcasPipeLayout = 0L, rcasPipeline = 0L;

    private long descriptorPool = 0L;
    private long fastDs = 0L;
    private long fastUpscaleDs = 0L;
    private long splatCurDs = 0L;
    private long splatHistDs = 0L;
    private long resolveDs = 0L;
    private final long[] pullDs = new long[MAX_PYR_LEVELS];
    private final long[] pushDs = new long[MAX_PYR_LEVELS - 1];
    private long finalCompositeDs = 0L;
    private long finalWorldOnlyDs = 0L;
    private long rcasDs = 0L;

    private long computeCmdPool = 0L;
    private VkCommandBuffer computeCmdBuf;
    private long imageAvailableSem = 0L;
    private long renderFinishedSem = 0L;
    private long inFlightFence = 0L;
    private long timestampQueryPool = 0L;

    // Hot-reload tracking for all 6 shaders
    private final String[] shaderNames = {SHADER_FAST, SHADER_SPLAT, SHADER_RESOLVE, SHADER_PULL, SHADER_PUSH, SHADER_RCAS};
    private final Path[] shaderDiskPaths = new Path[6];
    private final long[] shaderLastMod = new long[6];
    private long lastShaderPollNanos = 0L;

    // Pacing state
    private long presentIdCounter = 0L;
    private long lastPresentId = 0L;
    private long lastVblankNanos = 0L;
    private double ewmaRefreshPeriodNs = 1_000_000_000.0 / 165.0;
    private long lastSyncedCompletedCount = -1L;
    private final long[] vblankScratch = new long[2];
    private long lastTargetVBlankNs = 0L;
    private boolean lastCycleUsedVBlank = false;
    private long lastCycleTargetVBlankNs = 0L;
    private boolean loggedVBlankActive = false;
    private volatile boolean warpSubmitBusy = false;
    private double wallWorkEnvelopeMs = 1.6;
    private volatile long missedVBlanks = 0L;
    private volatile double lastLeadMs = 2.0;

    // Telemetry
    private volatile double warpFps = 0.0;
    private volatile double lastComputeMs = 0.0;
    private volatile double ewmaComputeMs = 0.0;
    private volatile double ewmaGpuTimestampMs = 0.0;
    private volatile double p99FrameIntervalMs = 0.0;
    private volatile float lastYawDeltaDeg = 0.0f;
    private volatile float lastPitchDeltaDeg = 0.0f;
    private volatile float lastPosDeltaLen = 0.0f;
    private volatile String lastActivePathName = "INIT";
    private volatile long totalWarpedFrames = 0L;
    private volatile long phase2Test6DoFFrames = 0L;
    private volatile boolean presentingLive = false;
    private volatile float previewZoom = 1.0f;
    private volatile boolean benchmarkSimulate6DoF = false;
    private volatile AsyncWarpController.PreviewCameraState previewCameraState = AsyncWarpController.PreviewCameraState.INACTIVE;
    private final AtomicBoolean debugDumpRequested = new AtomicBoolean(false);
    private final Path debugDumpDir;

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
            CameraTrajectoryTracker trajectory,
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
        this.trajectory = trajectory;
        this.shaderCompiler = new ShaderCompiler(gameDir, log);
        this.debugDumpDir = gameDir.resolve(Boolean.getBoolean("asyncwarp.phase4Atm10Test") ? "phase4_test" : "phase2_test");
        this.log = log;
        for (int i = 0; i < MAX_PYR_LEVELS; i++) {
            pyrColor[i] = new GpuImage();
            pyrDepth[i] = new GpuImage();
        }
    }

    public boolean startAndAwaitDevice() {
        if (!running.compareAndSet(false, true)) return ready.get();
        CountDownLatch initLatch = new CountDownLatch(1);
        thread = new Thread(() -> runLoop(initLatch), "AsyncWarp-Present");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        try {
            if (!initLatch.await(12, TimeUnit.SECONDS)) {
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

    public void setOnPrimaryMonitor(boolean primary) {
        this.onPrimaryMonitor.set(primary);
    }

    public boolean isUsingAsyncComputeQueue() { return usingAsyncComputeQueue; }
    public boolean isSeparateWatcherQueue() { return separateWatcherQueue; }
    public String getActiveGlobalPriorityName() { return activeGlobalPriorityName; }
    public boolean isWarpSubmitBusy() { return warpSubmitBusy; }
    public int getMonitorRefreshHz() { return Math.max(30, monitorRefreshHz.get()); }
    public long getMissedVBlanks() { return missedVBlanks; }
    public double getLastLeadMs() { return lastLeadMs; }

    public VkPhysicalDevice getPhysicalDevice() { return physicalDevice; }
    public VkDevice getDevice() { return device; }
    public String getDeviceName() { return deviceName; }
    public boolean isReady() { return ready.get(); }
    public boolean isPresentingLive() { return presentingLive; }
    public boolean isDedicatedComputeQueue() { return dedicatedComputeQueue; }
    public boolean isPresentWaitEnabled() { return presentWaitEnabled; }
    public boolean isMemoryBudgetSupported() { return memoryBudgetSupported; }
    public double getTotalDeviceLocalVramMb() { return totalDeviceLocalVramMb; }

    /**
     * Thread-safe real VRAM usage/budget query via VK_EXT_memory_budget.
     * Returns null if unsupported or device is unavailable so caller can fall back to GL/estimate.
     */
    public VramSnapshot queryVulkanVramSnapshot() {
        VkPhysicalDevice pd = this.physicalDevice;
        if (pd == null || this.destroyedCore || !this.memoryBudgetSupported) {
            return null;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryBudgetPropertiesEXT budgetProps =
                    VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack)
                            .sType(EXTMemoryBudget.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT);
            VkPhysicalDeviceMemoryProperties2 props2 =
                    VkPhysicalDeviceMemoryProperties2.calloc(stack)
                            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2)
                            .pNext(budgetProps.address());
            VK11.vkGetPhysicalDeviceMemoryProperties2(pd, props2);

            VkPhysicalDeviceMemoryProperties mp = props2.memoryProperties();
            int heapCount = mp.memoryHeapCount();
            double totalBytes = 0.0;
            double budgetBytes = 0.0;
            double usageBytes = 0.0;
            for (int i = 0; i < heapCount; i++) {
                if ((mp.memoryHeaps(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    totalBytes += mp.memoryHeaps(i).size();
                    budgetBytes += budgetProps.heapBudget(i);
                    usageBytes += budgetProps.heapUsage(i);
                }
            }
            if (budgetBytes > 0.0) {
                double mb = 1024.0 * 1024.0;
                return new VramSnapshot(
                        totalBytes / mb,
                        budgetBytes / mb,
                        usageBytes / mb,
                        VramSnapshot.Source.VK_EXT_MEMORY_BUDGET
                );
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }
    public int getSwapchainWidth() { return swapchainWidth; }
    public int getSwapchainHeight() { return swapchainHeight; }
    public int getSwapchainImageCount() { return swapchainImages.length; }
    public String getActivePresentModeName() { return presentModeName(activePresentMode); }
    public double getWarpFps() { return warpFps; }
    public double getLastComputeMs() { return lastComputeMs; }
    public double getEwmaComputeMs() { return ewmaComputeMs; }
    public double getEwmaGpuTimestampMs() { return ewmaGpuTimestampMs; }
    public double getP99FrameIntervalMs() { return p99FrameIntervalMs; }
    public float getLastYawDeltaDeg() { return lastYawDeltaDeg; }
    public float getLastPitchDeltaDeg() { return lastPitchDeltaDeg; }
    public float getLastPosDeltaLen() { return lastPosDeltaLen; }
    public String getLastActivePathName() { return lastActivePathName; }
    public long getTotalWarpedFrames() { return totalWarpedFrames; }
    public long getPhase2Test6DoFFrames() { return phase2Test6DoFFrames; }
    public void requestDebugDumpOnce() { debugDumpRequested.set(true); }

    public void setPreviewZoom(float zoom) {
        if (!Float.isFinite(zoom)) {
            this.previewZoom = 1.0f;
            return;
        }
        this.previewZoom = Math.max(1.0f, Math.min(4.0f, zoom));
    }

    public void setBenchmarkSimulate6DoF(boolean active) {
        this.benchmarkSimulate6DoF = active;
    }

    public void setPreviewCameraState(AsyncWarpController.PreviewCameraState state) {
        this.previewCameraState = state != null ? state : AsyncWarpController.PreviewCameraState.INACTIVE;
    }

    public void setMovementProbe(MovementInputProbe probe) {
        this.movementProbe = probe;
    }

    public static double softClampTranslationDist(double dist, double tickSpeedBlocks) {
        if (dist <= 0.0) {
            return 0.0;
        }
        double speed = Math.max(0.0, tickSpeedBlocks);
        double softStart = Math.max(3.5, Math.min(9.0, speed * 3.2));
        double hardCap = Math.min(12.0, softStart + Math.max(1.5, softStart * 0.35));
        if (dist <= softStart) {
            return dist;
        }
        double span = hardCap - softStart;
        return softStart + span * (1.0 - Math.exp(-(dist - softStart) / span));
    }

    private void runLoop(CountDownLatch initLatch) {
        Win32Util.timeBeginPeriod(1);
        try {
            initVulkanCore();
            initPipelinesAndStaticResources();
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

    // =========================================================================
    // Vulkan Core Initialization
    // =========================================================================

    private void initVulkanCore() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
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
                    .applicationVersion(VK10.VK_MAKE_VERSION(0, 2, 0))
                    .pEngineName(stack.UTF8("AsyncWarpEngine"))
                    .engineVersion(VK10.VK_MAKE_VERSION(0, 2, 0))
                    .apiVersion(VK13.VK_API_VERSION_1_3);
            VkInstanceCreateInfo instCi = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo)
                    .ppEnabledExtensionNames(ppInstExts);
            PointerBuffer pInst = stack.mallocPointer(1);
            checkVk(VK10.vkCreateInstance(instCi, null, pInst), "vkCreateInstance");
            this.vkInstance = new VkInstance(pInst.get(0), instCi);

            VkWin32SurfaceCreateInfoKHR surfCi = VkWin32SurfaceCreateInfoKHR.calloc(stack)
                    .sType(KHRWin32Surface.VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR)
                    .hinstance(hInstance)
                    .hwnd(overlayHwnd);
            LongBuffer pSurf = stack.mallocLong(1);
            checkVk(KHRWin32Surface.vkCreateWin32SurfaceKHR(vkInstance, surfCi, null, pSurf),
                    "vkCreateWin32SurfaceKHR");
            this.surface = pSurf.get(0);

            selectPhysicalDevice(stack);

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

            if (devExts.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME)) {
                enabledDevExts.add(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME);
                this.memoryBudgetSupported = true;
            }
            try {
                VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, mp);
                double localBytes = 0.0;
                for (int i = 0; i < mp.memoryHeapCount(); i++) {
                    if ((mp.memoryHeaps(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                        localBytes += mp.memoryHeaps(i).size();
                    }
                }
                this.totalDeviceLocalVramMb = localBytes / (1024.0 * 1024.0);
            } catch (Throwable t) {
                this.totalDeviceLocalVramMb = 0.0;
            }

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

            // Choose swapchain format first so Tier 1 Async Compute knows if vkCmdCopyImage + BGRA swizzle applies
            chooseSurfaceFormat(stack);
            int warpQueueCount = findQueueFamilies(stack);
            boolean twoQueues = warpQueueCount >= 2;
            this.computeQueueFamily = this.presentQueueFamily;
            this.dedicatedComputeQueue = this.usingAsyncComputeQueue || twoQueues;
            this.separateWatcherQueue = twoQueues;

            // Optional KHR_global_priority: enable HIGH only if extension exists and driver lists HIGH for this queue family
            long queueCreatePNext = 0L;
            this.activeGlobalPriorityName = "default";
            if (devExts.contains(KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME)) {
                VkPhysicalDeviceGlobalPriorityQueryFeaturesKHR qGpFeat =
                        VkPhysicalDeviceGlobalPriorityQueryFeaturesKHR.calloc(stack)
                                .sType(KHRGlobalPriority.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GLOBAL_PRIORITY_QUERY_FEATURES_KHR);
                VkPhysicalDeviceFeatures2 qGpFeats2 = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        .pNext(qGpFeat.address());
                VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, qGpFeats2);
                if (qGpFeat.globalPriorityQuery() && supportsGlobalPriorityHigh(stack, presentQueueFamily)) {
                    enabledDevExts.add(KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME);
                    VkDeviceQueueGlobalPriorityCreateInfoKHR gpCi = VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack)
                            .sType(KHRGlobalPriority.VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR)
                            .globalPriority(EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR);
                    queueCreatePNext = gpCi.address();
                    this.activeGlobalPriorityName = "HIGH";
                }
            }

            VkDeviceQueueCreateInfo.Buffer queueCis = VkDeviceQueueCreateInfo.calloc(1, stack);
            queueCis.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .pNext(queueCreatePNext)
                    .queueFamilyIndex(presentQueueFamily)
                    .pQueuePriorities(twoQueues ? stack.floats(1.0f, 0.0f) : stack.floats(1.0f));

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
            int devRes = VK10.vkCreateDevice(physicalDevice, devCi, null, pDev);
            if ((devRes == KHRGlobalPriority.VK_ERROR_NOT_PERMITTED_KHR
                    || devRes == EXTGlobalPriority.VK_ERROR_NOT_PERMITTED_EXT)
                    && queueCreatePNext != 0L) {
                log.warn("[AsyncWarp][VK] Queue global priority HIGH not permitted by driver/OS ({}); retrying with default priority.", devRes);
                queueCis.get(0).pNext(0L);
                this.activeGlobalPriorityName = "default(not-permitted)";
                devRes = VK10.vkCreateDevice(physicalDevice, devCi, null, pDev);
            }
            checkVk(devRes, "vkCreateDevice");
            this.device = new VkDevice(pDev.get(0), physicalDevice, devCi);

            PointerBuffer pQ = stack.mallocPointer(1);
            VK10.vkGetDeviceQueue(device, presentQueueFamily, 0, pQ);
            this.presentQueue = new VkQueue(pQ.get(0), device);
            this.computeQueue = this.presentQueue;
            if (twoQueues) {
                VK10.vkGetDeviceQueue(device, presentQueueFamily, 1, pQ);
                this.glSyncWatcherQueue = new VkQueue(pQ.get(0), device);
            } else {
                this.glSyncWatcherQueue = this.presentQueue;
            }

            log.info("[AsyncWarp][VK] Initialized '{}' | warpFamily={} (asyncCompute={}) | separateWatcherQueue={} | globalPriority={} | presentWait={} | memBudget={} (vramTotal={}MB) | timestamps={} (period={}ns)",
                    deviceName, presentQueueFamily, usingAsyncComputeQueue, separateWatcherQueue,
                    activeGlobalPriorityName, presentWaitEnabled, memoryBudgetSupported,
                    String.format(java.util.Locale.ROOT, "%.0f", totalDeviceLocalVramMb),
                    timestampsSupported, timestampPeriodNs);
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
        Map<String, Float> tsPeriods = new LinkedHashMap<>();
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
                tsPeriods.put(hex, props2.properties().limits().timestampPeriod());
            }
        }

        String chosenHex = (targetHex != null && byUuid.containsKey(targetHex))
                ? targetHex
                : byUuid.keySet().iterator().next();
        this.physicalDevice = byUuid.get(chosenHex);
        this.deviceName = names.get(chosenHex);
        this.timestampPeriodNs = tsPeriods.getOrDefault(chosenHex, 1.0f);
        if (targetHex != null && !targetHex.equals(chosenHex)) {
            log.warn("[AsyncWarp][VK] GL UUID {} not matched; falling back to '{}'", targetHex, deviceName);
        }
    }

    private boolean supportsGlobalPriorityHigh(MemoryStack stack, int targetFamily) {
        IntBuffer cnt = stack.mallocInt(1);
        VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, cnt, null);
        int count = cnt.get(0);
        if (targetFamily < 0 || targetFamily >= count) return false;
        VkQueueFamilyGlobalPriorityPropertiesKHR gpProps = VkQueueFamilyGlobalPriorityPropertiesKHR.calloc(stack)
                .sType(KHRGlobalPriority.VK_STRUCTURE_TYPE_QUEUE_FAMILY_GLOBAL_PRIORITY_PROPERTIES_KHR);
        VkQueueFamilyProperties2.Buffer props2 = VkQueueFamilyProperties2.calloc(count, stack);
        for (int i = 0; i < count; i++) {
            props2.get(i).sType(VK11.VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2);
        }
        props2.get(targetFamily).pNext(gpProps.address());
        VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, cnt, props2);
        int pCount = gpProps.priorityCount();
        for (int i = 0; i < pCount; i++) {
            if (gpProps.priorities(i) == EXTGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR) {
                return true;
            }
        }
        return false;
    }

    private int findQueueFamilies(MemoryStack stack) {
        IntBuffer countBuf = stack.mallocInt(1);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, null);
        int count = countBuf.get(0);
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.malloc(count, stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, props);

        boolean copyCompatible = (swapchainFormat == VK10.VK_FORMAT_B8G8R8A8_UNORM
                || swapchainFormat == VK10.VK_FORMAT_R8G8B8A8_UNORM);
        int graphicsFamily = -1;
        int graphicsQueueCount = 0;
        boolean graphicsTimestamps = false;

        int asyncFamily = -1;
        int asyncQueueCount = 0;
        boolean asyncTimestamps = false;

        IntBuffer supported = stack.mallocInt(1);
        for (int i = 0; i < count; i++) {
            int flags = props.get(i).queueFlags();
            boolean g = (flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0;
            boolean c = (flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0;
            boolean t = (flags & VK10.VK_QUEUE_TRANSFER_BIT) != 0;
            boolean hasTs = props.get(i).timestampValidBits() > 0 && timestampPeriodNs > 0.0f;
            checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(physicalDevice, i, surface, supported),
                    "vkGetPhysicalDeviceSurfaceSupportKHR");
            if (supported.get(0) != VK10.VK_TRUE) {
                continue;
            }
            if (g && c && graphicsFamily < 0) {
                graphicsFamily = i;
                graphicsQueueCount = props.get(i).queueCount();
                graphicsTimestamps = hasTs;
            } else if (!g && c && t && copyCompatible) {
                if (asyncFamily < 0 || (hasTs && !asyncTimestamps)) {
                    asyncFamily = i;
                    asyncQueueCount = props.get(i).queueCount();
                    asyncTimestamps = hasTs;
                }
            }
        }
        if (asyncFamily >= 0) {
            this.presentQueueFamily = asyncFamily;
            this.usingAsyncComputeQueue = true;
            this.timestampsSupported = asyncTimestamps;
            return asyncQueueCount;
        }
        if (graphicsFamily >= 0) {
            this.presentQueueFamily = graphicsFamily;
            this.usingAsyncComputeQueue = false;
            this.timestampsSupported = graphicsTimestamps;
            return graphicsQueueCount;
        }
        throw new IllegalStateException("No Vulkan queue family supports compute + Win32 present");
    }

    private void chooseSurfaceFormat(MemoryStack stack) {
        IntBuffer fmtCount = stack.mallocInt(1);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fmtCount, null),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(count)");
        VkSurfaceFormatKHR.Buffer fmts = VkSurfaceFormatKHR.malloc(fmtCount.get(0), stack);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fmtCount, fmts),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(list)");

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

    // =========================================================================
    // Pipelines, UBO, Descriptor Sets, Timestamp Query Pool
    // =========================================================================

    private void initPipelinesAndStaticResources() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            linearSampler = createSampler(stack, VK10.VK_FILTER_LINEAR);
            nearestSampler = createSampler(stack, VK10.VK_FILTER_NEAREST);
            createMappedUbo(stack);

            // 1. Fast path layout: 0=UBO, 1=worldColor(sampler), 2=overlayColor(sampler), 3=finalOut/worldPost(storage), 4=worldDepth(sampler) + 16B push
            fastDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
            });
            fastPipeLayout = createPipeLayout(stack, fastDsl, PUSH_16_BYTES);

            // 2. Splat layout: 0=UBO, 1=srcDepth(sampler), 2=dstDepthMin(storage) + 16B push constants
            splatDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            });
            splatPipeLayout = createPipeLayout(stack, splatDsl, PUSH_16_BYTES);

            // 3. Resolve layout: 0=UBO, 1..4=samplers, 5..8=storage images
            resolveDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            });
            resolvePipeLayout = createPipeLayout(stack, resolveDsl, 0);

            // 4. Pull layout: 0=srcColor(sampler), 1=srcDepth(sampler), 2=dstColor(storage), 3=dstDepth(storage) + 16B push
            pullDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            });
            pullPipeLayout = createPipeLayout(stack, pullDsl, PUSH_20_BYTES);

            // 5. Push/Composite layout: 0=coarseColor, 1=overlayColor, 2=finePyrColor, 3=fullWarp, 4=finalOut, 5=coarseDepth, 6=finePyrDepth, 7=UBO, 8=curWorldColor + 16B push
            pushDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
            });
            pushPipeLayout = createPipeLayout(stack, pushDsl, PUSH_16_BYTES);

            // 6. World-only RCAS + Motion Blur + native Hand/HUD composite layout: 0=worldPost(sampler), 1=overlayColor(sampler), 2=finalOut(storage) + 32B push
            rcasDsl = createDsl(stack, new int[]{
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            });
            rcasPipeLayout = createPipeLayout(stack, rcasDsl, PUSH_32_BYTES);

            // Compile all 6 shaders & extract to disk with version sync
            for (int i = 0; i < shaderNames.length; i++) {
                shaderDiskPaths[i] = shaderCompiler.ensureDiskShader(shaderNames[i]);
                shaderLastMod[i] = shaderCompiler.getLastModifiedMillis(shaderDiskPaths[i]);
                if (!compileAndBuildPipeline(i)) {
                    throw new IllegalStateException("Initial compute shader compilation failed: " + shaderNames[i]);
                }
            }

            // Descriptor pool for all sets (5 core + 1 fastUpscale + MAX_PYR_LEVELS pull + (MAX_PYR_LEVELS-1) push + 2 final + 1 rcas)
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(3, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(32);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(128);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(128);
            VkDescriptorPoolCreateInfo dpCi = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(48)
                    .pPoolSizes(poolSizes);
            LongBuffer pDp = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(device, dpCi, null, pDp), "vkCreateDescriptorPool");
            descriptorPool = pDp.get(0);

            fastDs = allocDescriptorSet(stack, fastDsl);
            fastUpscaleDs = allocDescriptorSet(stack, fastDsl);
            splatCurDs = allocDescriptorSet(stack, splatDsl);
            splatHistDs = allocDescriptorSet(stack, splatDsl);
            resolveDs = allocDescriptorSet(stack, resolveDsl);
            for (int i = 0; i < MAX_PYR_LEVELS; i++) {
                pullDs[i] = allocDescriptorSet(stack, pullDsl);
            }
            for (int i = 0; i < MAX_PYR_LEVELS - 1; i++) {
                pushDs[i] = allocDescriptorSet(stack, pushDsl);
            }
            finalCompositeDs = allocDescriptorSet(stack, pushDsl);
            finalWorldOnlyDs = allocDescriptorSet(stack, pushDsl);
            rcasDs = allocDescriptorSet(stack, rcasDsl);

            // Bind static UBO bindings on sets that read WarpUniforms
            bindStaticUbo(stack, fastDs);
            bindStaticUbo(stack, fastUpscaleDs);
            bindStaticUbo(stack, splatCurDs);
            bindStaticUbo(stack, splatHistDs);
            bindStaticUbo(stack, resolveDs);
            for (int i = 0; i < MAX_PYR_LEVELS - 1; i++) {
                bindStaticUbo(stack, pushDs[i], 7);
            }
            bindStaticUbo(stack, finalCompositeDs, 7);
            bindStaticUbo(stack, finalWorldOnlyDs, 7);

            // Command pool & buffer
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

            // GPU Timestamp Query Pool (2 queries: start & end of GPU compute+blit)
            if (timestampsSupported) {
                VkQueryPoolCreateInfo qpCi = VkQueryPoolCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                        .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(2);
                LongBuffer pQp = stack.mallocLong(1);
                if (VK10.vkCreateQueryPool(device, qpCi, null, pQp) == VK10.VK_SUCCESS) {
                    timestampQueryPool = pQp.get(0);
                }
            }
        }
    }

    private long createSampler(MemoryStack stack, int filter) {
        VkSamplerCreateInfo sampCi = VkSamplerCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(filter)
                .minFilter(filter)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
        LongBuffer pSamp = stack.mallocLong(1);
        checkVk(VK10.vkCreateSampler(device, sampCi, null, pSamp), "vkCreateSampler");
        return pSamp.get(0);
    }

    private void createMappedUbo(MemoryStack stack) {
        VkBufferCreateInfo bCi = VkBufferCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(UBO_SIZE_BYTES)
                .usage(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
        LongBuffer pBuf = stack.mallocLong(1);
        checkVk(VK10.vkCreateBuffer(device, bCi, null, pBuf), "vkCreateBuffer(UBO)");
        uboBuffer = pBuf.get(0);

        VkMemoryRequirements req = VkMemoryRequirements.malloc(stack);
        VK10.vkGetBufferMemoryRequirements(device, uboBuffer, req);
        int memType = findMemoryType(stack, req.memoryTypeBits(),
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(req.size())
                .memoryTypeIndex(memType);
        LongBuffer pMem = stack.mallocLong(1);
        checkVk(VK10.vkAllocateMemory(device, ai, null, pMem), "vkAllocateMemory(UBO)");
        uboMemory = pMem.get(0);
        checkVk(VK10.vkBindBufferMemory(device, uboBuffer, uboMemory, 0L), "vkBindBufferMemory(UBO)");

        PointerBuffer pMapped = stack.mallocPointer(1);
        checkVk(VK10.vkMapMemory(device, uboMemory, 0L, UBO_SIZE_BYTES, 0, pMapped), "vkMapMemory(UBO)");
        uboMappedAddr = pMapped.get(0);
    }

    private long createDsl(MemoryStack stack, int[] bindingTypes) {
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(bindingTypes.length, stack);
        for (int i = 0; i < bindingTypes.length; i++) {
            bindings.get(i)
                    .binding(i)
                    .descriptorType(bindingTypes[i])
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorSetLayoutCreateInfo dslCi = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings);
        LongBuffer pDsl = stack.mallocLong(1);
        checkVk(VK10.vkCreateDescriptorSetLayout(device, dslCi, null, pDsl), "vkCreateDescriptorSetLayout");
        return pDsl.get(0);
    }

    private long createPipeLayout(MemoryStack stack, long dsl, int pushBytes) {
        VkPushConstantRange.Buffer pcRange = null;
        if (pushBytes > 0) {
            pcRange = VkPushConstantRange.calloc(1, stack);
            pcRange.get(0)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0)
                    .size(pushBytes);
        }
        VkPipelineLayoutCreateInfo plCi = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(stack.longs(dsl))
                .pPushConstantRanges(pcRange);
        LongBuffer pPl = stack.mallocLong(1);
        checkVk(VK10.vkCreatePipelineLayout(device, plCi, null, pPl), "vkCreatePipelineLayout");
        return pPl.get(0);
    }

    private long allocDescriptorSet(MemoryStack stack, long dsl) {
        VkDescriptorSetAllocateInfo ai = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(descriptorPool)
                .pSetLayouts(stack.longs(dsl));
        LongBuffer pDs = stack.mallocLong(1);
        checkVk(VK10.vkAllocateDescriptorSets(device, ai, pDs), "vkAllocateDescriptorSets");
        return pDs.get(0);
    }

    private void bindStaticUbo(MemoryStack stack, long ds) {
        bindStaticUbo(stack, ds, 0);
    }

    private void bindStaticUbo(MemoryStack stack, long ds, int binding) {
        VkDescriptorBufferInfo.Buffer bi = VkDescriptorBufferInfo.calloc(1, stack);
        bi.get(0).buffer(uboBuffer).offset(0L).range(UBO_SIZE_BYTES);
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, stack);
        w.get(0)
                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(ds)
                .dstBinding(binding)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1)
                .pBufferInfo(bi);
        VK10.vkUpdateDescriptorSets(device, w, null);
    }

    private boolean compileAndBuildPipeline(int shaderIdx) {
        String name = shaderNames[shaderIdx];
        long layout = switch (shaderIdx) {
            case 0 -> fastPipeLayout;
            case 1 -> splatPipeLayout;
            case 2 -> resolvePipeLayout;
            case 3 -> pullPipeLayout;
            case 4 -> pushPipeLayout;
            case 5 -> rcasPipeLayout;
            default -> throw new IllegalArgumentException();
        };

        String src = shaderCompiler.loadShaderSource(name);
        ByteBuffer spirv = shaderCompiler.compileCompute(name, src);
        if (spirv == null) return false;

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
                    .layout(layout);
            LongBuffer pPipe = stack.mallocLong(1);
            checkVk(VK10.vkCreateComputePipelines(device, VK10.VK_NULL_HANDLE, cpCi, null, pPipe),
                    "vkCreateComputePipelines(" + name + ")");
            long newPipe = pPipe.get(0);

            long oldPipe = switch (shaderIdx) {
                case 0 -> fastPipeline;
                case 1 -> splatPipeline;
                case 2 -> resolvePipeline;
                case 3 -> pullPipeline;
                case 4 -> pushPipeline;
                case 5 -> rcasPipeline;
                default -> 0L;
            };
            if (oldPipe != 0L) {
                VK10.vkDeviceWaitIdle(device);
                VK10.vkDestroyPipeline(device, oldPipe, null);
                log.info("[AsyncWarp][Shader] Hot-reloaded {} cleanly!", name);
            }
            switch (shaderIdx) {
                case 0 -> fastPipeline = newPipe;
                case 1 -> splatPipeline = newPipe;
                case 2 -> resolvePipeline = newPipe;
                case 3 -> pullPipeline = newPipe;
                case 4 -> pushPipeline = newPipe;
                case 5 -> rcasPipeline = newPipe;
            }
            return true;
        } finally {
            if (shaderMod != 0L) VK10.vkDestroyShaderModule(device, shaderMod, null);
            MemoryUtil.memFree(spirv);
        }
    }

    // =========================================================================
    // Swapchain & Intermediate 6DoF Images
    // =========================================================================

    private boolean recreateSwapchain() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.malloc(stack);
            if (KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, surface, caps) != VK10.VK_SUCCESS) {
                return false;
            }
            int w = caps.currentExtent().width();
            int h = caps.currentExtent().height();
            if (w == 0 || h == 0 || w == 0xFFFFFFFF || h == 0xFFFFFFFF) {
                return false;
            }

            VK10.vkDeviceWaitIdle(device);
            destroySwapchainAndWorkImages();

            int targetFps = AsyncWarpConfig.get().getTargetWarpFps();
            int chosenPresentMode = pickPresentMode(stack, targetFps);
            this.activePresentMode = chosenPresentMode;
            this.lastConfiguredTargetFps = targetFps;

            // Request 4 swapchain images in MAILBOX mode to eliminate DWM cross-adapter starvation on CMP 40HX!
            int desiredImages = (chosenPresentMode == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR) ? 4 : 3;
            int minImages = Math.max(desiredImages, caps.minImageCount());
            if (caps.maxImageCount() > 0 && minImages > caps.maxImageCount()) {
                minImages = caps.maxImageCount();
            }

            int usage = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            VkSwapchainCreateInfoKHR scCi = VkSwapchainCreateInfoKHR.calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                    .surface(surface)
                    .minImageCount(minImages)
                    .imageFormat(swapchainFormat)
                    .imageColorSpace(swapchainColorSpace)
                    .imageArrayLayers(1)
                    .imageUsage(usage)
                    .imageSharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .preTransform(caps.currentTransform())
                    .compositeAlpha(KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                    .presentMode(chosenPresentMode)
                    .clipped(true)
                    .oldSwapchain(VK10.VK_NULL_HANDLE);
            scCi.imageExtent().set(w, h);

            LongBuffer pSc = stack.mallocLong(1);
            int scRes = KHRSwapchain.vkCreateSwapchainKHR(device, scCi, null, pSc);
            if (scRes != VK10.VK_SUCCESS) {
                log.warn("[AsyncWarp][VK] vkCreateSwapchainKHR transient failure (VkResult={}) at {}x{}; will retry.",
                        scRes, w, h);
                destroySwapchainAndWorkImages();
                return false;
            }
            this.swapchain = pSc.get(0);
            this.swapchainWidth = w;
            this.swapchainHeight = h;
            this.lastPresentId = 0L;

            IntBuffer imgCount = stack.mallocInt(1);
            checkVk(KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, imgCount, null), "vkGetSwapchainImagesKHR(count)");
            int n = imgCount.get(0);
            LongBuffer pImgs = stack.mallocLong(n);
            checkVk(KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, imgCount, pImgs), "vkGetSwapchainImagesKHR(list)");

            this.swapchainImages = new long[n];
            this.swapchainViews = new long[n];
            for (int i = 0; i < n; i++) {
                swapchainImages[i] = pImgs.get(i);
                swapchainViews[i] = createImageView(stack, swapchainImages[i], swapchainFormat, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            }

            createWorkImagesAndStaticDescriptors(stack, w, h);

            log.info("[AsyncWarp][VK] Swapchain ready: {}x{}, {} images, format={}, mode={}",
                    w, h, n, swapchainFormat, presentModeName(chosenPresentMode));
            return true;
        }
    }

    private void createWorkImagesAndStaticDescriptors(MemoryStack stack, int w, int h) {
        int halfW = Math.max(1, (w + 1) / 2);
        int halfH = Math.max(1, (h + 1) / 2);

        createGpuImage(stack, finalOutImg, w, h, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
        createGpuImage(stack, worldSharpenInImg, w, h, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
        createGpuImage(stack, curDepthMinImg, w, h, VK10.VK_FORMAT_R32_UINT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        createGpuImage(stack, histDepthMinImg, halfW, halfH, VK10.VK_FORMAT_R32_UINT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        createGpuImage(stack, warpColorImg, w, h, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
        createGpuImage(stack, warpDepthImg, w, h, VK10.VK_FORMAT_R32_SFLOAT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);

        int pw = w;
        int ph = h;
        int levels = 0;
        for (int i = 0; i < MAX_PYR_LEVELS; i++) {
            pw = Math.max(1, (pw + 1) / 2);
            ph = Math.max(1, (ph + 1) / 2);
            createGpuImage(stack, pyrColor[i], pw, ph, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
            createGpuImage(stack, pyrDepth[i], pw, ph, VK10.VK_FORMAT_R32_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
            levels++;
            if (pw == 1 && ph == 1 && levels >= 2) {
                break;
            }
        }
        this.activePyrLevels = levels;

        // Static bindings for fastDs[3], fastUpscaleDs[3], splatCurDs[2], splatHistDs[2], resolveDs[5..8]
        writeStorageImage(stack, fastDs, 3, finalOutImg.view);
        writeStorageImage(stack, fastUpscaleDs, 3, worldSharpenInImg.view);
        writeStorageImage(stack, splatCurDs, 2, curDepthMinImg.view);
        writeStorageImage(stack, splatHistDs, 2, histDepthMinImg.view);
        writeStorageImage(stack, resolveDs, 5, curDepthMinImg.view);
        writeStorageImage(stack, resolveDs, 6, histDepthMinImg.view);
        writeStorageImage(stack, resolveDs, 7, warpColorImg.view);
        writeStorageImage(stack, resolveDs, 8, warpDepthImg.view);

        // Static bindings for Pull pyramid descriptor sets down to 1x1
        for (int i = 0; i < activePyrLevels; i++) {
            long srcColorView = (i == 0) ? warpColorImg.view : pyrColor[i - 1].view;
            long srcDepthView = (i == 0) ? warpDepthImg.view : pyrDepth[i - 1].view;
            writeCombinedSampler(stack, pullDs[i], 0, nearestSampler, srcColorView, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            writeCombinedSampler(stack, pullDs[i], 1, nearestSampler, srcDepthView, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            writeStorageImage(stack, pullDs[i], 2, pyrColor[i].view);
            writeStorageImage(stack, pullDs[i], 3, pyrDepth[i].view);
        }

        // Static bindings for Intermediate Push pyramid descriptor sets (lvl activePyrLevels-2 -> 0)
        for (int i = 0; i < activePyrLevels - 1; i++) {
            writeCombinedSampler(stack, pushDs[i], 0, nearestSampler, pyrColor[i + 1].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            writeCombinedSampler(stack, pushDs[i], 1, nearestSampler, warpColorImg.view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            writeStorageImage(stack, pushDs[i], 2, pyrColor[i].view);
            writeStorageImage(stack, pushDs[i], 3, warpColorImg.view);
            writeStorageImage(stack, pushDs[i], 4, finalOutImg.view);
            writeCombinedSampler(stack, pushDs[i], 5, nearestSampler, pyrDepth[i + 1].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            writeStorageImage(stack, pushDs[i], 6, pyrDepth[i].view);
            writeCombinedSampler(stack, pushDs[i], 8, linearSampler, pyrColor[activePyrLevels - 1].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        // Static bindings for Final Composite descriptor set (bindings 1 and 8 updated per frame)
        writeCombinedSampler(stack, finalCompositeDs, 0, nearestSampler, pyrColor[0].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writeStorageImage(stack, finalCompositeDs, 2, pyrColor[activePyrLevels - 1].view);
        writeStorageImage(stack, finalCompositeDs, 3, warpColorImg.view);
        writeStorageImage(stack, finalCompositeDs, 4, finalOutImg.view);
        writeCombinedSampler(stack, finalCompositeDs, 5, nearestSampler, pyrDepth[0].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writeStorageImage(stack, finalCompositeDs, 6, pyrDepth[activePyrLevels - 1].view);
        writeCombinedSampler(stack, finalCompositeDs, 8, linearSampler, warpColorImg.view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

        // Static bindings for Final World-Only descriptor set (writes worldSharpenInImg for RCAS pass; binding 8 updated per frame)
        writeCombinedSampler(stack, finalWorldOnlyDs, 0, nearestSampler, pyrColor[0].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writeStorageImage(stack, finalWorldOnlyDs, 2, pyrColor[activePyrLevels - 1].view);
        writeStorageImage(stack, finalWorldOnlyDs, 3, warpColorImg.view);
        writeStorageImage(stack, finalWorldOnlyDs, 4, worldSharpenInImg.view);
        writeCombinedSampler(stack, finalWorldOnlyDs, 5, nearestSampler, pyrDepth[0].view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writeStorageImage(stack, finalWorldOnlyDs, 6, pyrDepth[activePyrLevels - 1].view);
        writeCombinedSampler(stack, finalWorldOnlyDs, 8, linearSampler, warpColorImg.view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

        // Static bindings for World-Only RCAS + Motion Blur + Overlay composite descriptor set (binding 1 updated per frame)
        // linearSampler enables smooth bilinear taps for motion blur while texelFetch in RCAS remains bit-exact.
        writeCombinedSampler(stack, rcasDs, 0, linearSampler, worldSharpenInImg.view, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        writeStorageImage(stack, rcasDs, 2, finalOutImg.view);
    }

    private void createGpuImage(MemoryStack stack, GpuImage out, int w, int h, int format, int usage) {
        VkImageCreateInfo imgCi = VkImageCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK10.VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        imgCi.extent().set(w, h, 1);

        LongBuffer pImg = stack.mallocLong(1);
        checkVk(VK10.vkCreateImage(device, imgCi, null, pImg), "vkCreateImage(work)");
        out.image = pImg.get(0);

        VkMemoryRequirements req = VkMemoryRequirements.malloc(stack);
        VK10.vkGetImageMemoryRequirements(device, out.image, req);
        int memType = findMemoryType(stack, req.memoryTypeBits(), VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(req.size())
                .memoryTypeIndex(memType);
        LongBuffer pMem = stack.mallocLong(1);
        checkVk(VK10.vkAllocateMemory(device, ai, null, pMem), "vkAllocateMemory(work)");
        out.memory = pMem.get(0);
        checkVk(VK10.vkBindImageMemory(device, out.image, out.memory, 0L), "vkBindImageMemory(work)");

        out.view = createImageView(stack, out.image, format, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        out.width = w;
        out.height = h;
    }

    private long createImageView(MemoryStack stack, long image, int format, int aspect) {
        VkImageViewCreateInfo ivCi = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        ivCi.subresourceRange()
                .aspectMask(aspect)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        LongBuffer pView = stack.mallocLong(1);
        checkVk(VK10.vkCreateImageView(device, ivCi, null, pView), "vkCreateImageView");
        return pView.get(0);
    }

    private int pickPresentMode(MemoryStack stack, int targetFps) {
        IntBuffer cnt = stack.mallocInt(1);
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice, surface, cnt, null),
                "vkGetPhysicalDeviceSurfacePresentModesKHR(count)");
        IntBuffer modes = stack.mallocInt(cnt.get(0));
        checkVk(KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice, surface, cnt, modes),
                "vkGetPhysicalDeviceSurfacePresentModesKHR(list)");

        boolean hasMailbox = false;
        boolean hasImmediate = false;
        for (int i = 0; i < modes.capacity(); i++) {
            int m = modes.get(i);
            if (m == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR) hasMailbox = true;
            if (m == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR) hasImmediate = true;
        }
        if (targetFps == AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC) return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        if (hasMailbox) return KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR;
        if (hasImmediate) return KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
        return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
    }

    // =========================================================================
    // Main 165Hz Presentation & Reprojection Loop
    // =========================================================================

    private void renderLoop() {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();

        Quaternionf qCur = new Quaternionf();
        Quaternionf qPrevBlur = new Quaternionf();
        Quaternionf qTmp = new Quaternionf();
        Quaternionf qInv = new Quaternionf();
        Vector3f vTmp = new Vector3f();
        boolean prevBlurValid = false;
        long prevBlurNs = 0L;
        long prevBlurEpoch = -1L;
        float smoothBlurVx = 0.0f;
        float smoothBlurVy = 0.0f;
        int rcasFrameCounter = 0;
        Matrix4f srcToCur = new Matrix4f();
        Matrix4f curToSrc = new Matrix4f();
        Matrix4f histToCur = new Matrix4f();
        Matrix4f curToHist = new Matrix4f();
        Matrix4f identityMat = new Matrix4f().identity();
        Matrix4f liveBobMat = new Matrix4f().identity();
        Matrix4f liveBaseProj = new Matrix4f().identity();
        Matrix4f liveInvBaseProj = new Matrix4f().identity();

        float[] yawPitchDelta = new float[2];
        float[] previewYawPitch = new float[2];
        int[] previewCursorXY = new int[2];
        double[] liveCamPos = new double[3];
        SharedFrameSlot[] slotPair = new SharedFrameSlot[2];
        FloatBuffer uboFloats = MemoryUtil.memFloatBuffer(uboMappedAddr, UBO_SIZE_BYTES / 4);

        long fpsWindowStart = System.nanoTime();
        long fpsWindowFrames = 0L;
        long lastFrameEndNanos = System.nanoTime();
        long nextCustomPacingNanos = System.nanoTime();
        long lastClampPoseIndex = -1L;
        double posePeakTickSpeed = 0.0;

        while (running.get()) {
            if (!cfg.isEnabled() || !overlayVisible.get() || !mailbox.hasPublishedFrame()) {
                presentingLive = false;
                lastPresentId = 0L;
                lastClampPoseIndex = -1L;
                posePeakTickSpeed = 0.0;
                sleepMillis(5);
                lastFrameEndNanos = System.nanoTime();
                nextCustomPacingNanos = lastFrameEndNanos;
                fpsWindowStart = lastFrameEndNanos;
                fpsWindowFrames = 0L;
                continue;
            }

            // 2Hz shader hot-reload check across all 5 shaders
            long nowNs = System.nanoTime();
            if (cfg.isShaderHotReload() && nowNs - lastShaderPollNanos > 500_000_000L) {
                lastShaderPollNanos = nowNs;
                for (int i = 0; i < shaderNames.length; i++) {
                    long mod = shaderCompiler.getLastModifiedMillis(shaderDiskPaths[i]);
                    if (mod != 0L && mod != shaderLastMod[i]) {
                        shaderLastMod[i] = mod;
                        compileAndBuildPipeline(i);
                    }
                }
            }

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

            // 1. Pre-poll completed GL slots BEFORE pacing/acquiring so we never acquire with no ready frame
            boolean hasReady;
            mailbox.lockConsumerRead();
            try {
                mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, !presentingLive);
                hasReady = mailbox.hasReadySlot();
            } finally {
                mailbox.unlockConsumerRead();
            }
            if (!hasReady) {
                sleepMillis(1);
                continue;
            }

            // 2. Frame pacing BEFORE late-latch input & pose sampling
            paceBeforeWarp(cfg, nextCustomPacingNanos);
            int effectiveTargetFps = resolveEffectivePacingFps(cfg);
            if (effectiveTargetFps > 0) {
                long periodNs = Math.round(1_000_000_000.0 / effectiveTargetFps);
                long tNow = System.nanoTime();
                nextCustomPacingNanos = Math.max(tNow, nextCustomPacingNanos + periodNs);
            }

            // 3. Acquire swapchain image (only after confirming at least one completed world slot exists!)
            long tAcq0 = System.nanoTime();
            int imgIdx;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer pImgIdx = stack.mallocInt(1);
                int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                        device, swapchain, 100_000_000L, imageAvailableSem, VK10.VK_NULL_HANDLE, pImgIdx);
                if (acqRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                    markSwapchainDirty();
                    continue;
                } else if (acqRes != VK10.VK_SUCCESS && acqRes != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    if (acqRes == VK10.VK_TIMEOUT) continue;
                    log.warn("[AsyncWarp][VK] vkAcquireNextImageKHR returned {}", acqRes);
                    markSwapchainDirty();
                    continue;
                }
                imgIdx = pImgIdx.get(0);
            }
            double acquireMs = (System.nanoTime() - tAcq0) / 1_000_000.0;

            // 4. Pin mailbox latest COMPLETED + history slots and execute zero-GL-wait reprojection
            mailbox.lockConsumerRead();
            boolean holdingMailboxRead = true;
            boolean submitted = false;
            boolean acquiredSwapchainImg = true;
            try {
                // Re-poll once immediately after waking so any frame finishing during sleep takes effect with 0 lag
                mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, false);
                FrameMailbox.SlotSet set = mailbox.getActiveSetLocked();
                if (!mailbox.acquireLatestAndHistoryLocked(set, slotPair)) {
                    // Mailbox may have just been recreated during a probe resize; wait briefly for the new frame
                    // instead of spuriously tearing down and rebuilding the Vulkan swapchain (~400ms hitch).
                    long waitDeadline = System.nanoTime() + 250_000_000L;
                    boolean acquired = false;
                    while (running.get() && cfg.isEnabled() && overlayVisible.get()
                            && System.nanoTime() < waitDeadline) {
                        mailbox.unlockConsumerRead();
                        holdingMailboxRead = false;
                        LockSupport.parkNanos(1_000_000L);
                        mailbox.lockConsumerRead();
                        holdingMailboxRead = true;
                        mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, true);
                        set = mailbox.getActiveSetLocked();
                        if (mailbox.acquireLatestAndHistoryLocked(set, slotPair)) {
                            acquired = true;
                            break;
                        }
                    }
                    if (!acquired) {
                        continue;
                    }
                }
                SharedFrameSlot curSlot = slotPair[0];
                SharedFrameSlot histSlot = slotPair[1];
                FramePose pose = curSlot.pose;

                // 5. Late-latch freshest Raw Input rotation + intra-tick 6DoF camera position
                long lateLatchNs = System.nanoTime();
                long rawEventNs = rawInput.getLastRawEventNanos();
                AsyncWarpConfig.ReprojectionMode mode = cfg.getReprojectionMode();
                boolean phase3IrisTest = Boolean.getBoolean("asyncwarp.phase3IrisTest");
                boolean phase4Atm10Test = Boolean.getBoolean("asyncwarp.phase4Atm10Test");
                boolean phase2AutoTest = (Boolean.getBoolean("asyncwarp.phase2WorldTest") || phase3IrisTest || phase4Atm10Test)
                        && pose.hasSeparateOverlay;
                boolean depthAvailable = curSlot.hasDepth && pose.depthExported;
                boolean benchSim6DoF = this.benchmarkSimulate6DoF
                        && pose.hasSeparateOverlay
                        && depthAvailable
                        && mode == AsyncWarpConfig.ReprojectionMode.DOF_6;
                AsyncWarpController.PreviewCameraState pvState = this.previewCameraState;
                boolean previewWarp = pose.isPreviewWarp && pvState.active && pose.hasSeparateOverlay;
                boolean allowWarp = (pose.warpEligible || previewWarp || phase2AutoTest || benchSim6DoF)
                        && pose.hasSeparateOverlay
                        && mode != AsyncWarpConfig.ReprojectionMode.OFF_PASSTHROUGH
                        && (rawInput.isClaimed() || previewWarp || phase2AutoTest || benchSim6DoF);

                long sampleDisplayNs = lastCycleUsedVBlank ? lastCycleTargetVBlankNs : lateLatchNs;
                float dYaw = 0.0f;
                float dPitch = 0.0f;
                if (allowWarp && previewWarp) {
                    pvState.sampleYawPitch(sampleDisplayNs, previewYawPitch, previewCursorXY);
                    float targetYaw = previewYawPitch[0];
                    float targetPitch = Math.max(-90.0f, Math.min(90.0f, previewYawPitch[1]));
                    dYaw = Math.max(-120.0f, Math.min(120.0f, wrapDegrees(targetYaw - pose.yawDeg)));
                    dPitch = Math.max(-90.0f, Math.min(90.0f, targetPitch - pose.pitchDeg));
                } else if (allowWarp && rawInput.isClaimed()) {
                    double pendingDx = rawInput.getRawTotalDx() - pose.mcTotalDxAtCapture;
                    double pendingDy = rawInput.getRawTotalDy() - pose.mcTotalDyAtCapture;
                    rawInput.computeAngleDeltaDeg(pendingDx, pendingDy, yawPitchDelta);
                    dYaw = yawPitchDelta[0];
                    dPitch = yawPitchDelta[1];
                } else if (phase3IrisTest) {
                    // Synthetic +10 deg yaw right + -4 deg pitch down to test right/bottom overscan margins where hand leaks!
                    dYaw = 10.0f;
                    dPitch = -4.0f;
                } else if (phase4Atm10Test) {
                    dYaw = 8.0f;
                    dPitch = -3.0f;
                } else if (phase2AutoTest) {
                    // Synthetic +6 deg yaw + 0.35 block right strafe to verify 6DoF + Overscan + Hole Fill + HUD
                    dYaw = 6.0f;
                    dPitch = -2.0f;
                } else if (benchSim6DoF) {
                    // Imperceptible micro-offset during benchmark to engage real 6DoF GPU pipeline cost
                    dYaw = 0.002f;
                    dPitch = 0.0f;
                }
                lastYawDeltaDeg = dYaw;
                lastPitchDeltaDeg = dPitch;

                double curPosX = pose.posX;
                double curPosY = pose.posY;
                double curPosZ = pose.posZ;
                float posDeltaLen = 0.0f;
                CameraTrajectoryTracker.Snapshot snap = trajectory.getLatest();
                boolean bobChanged = false;
                if (phase2AutoTest && mode == AsyncWarpConfig.ReprojectionMode.DOF_6 && depthAvailable) {
                    // Strafe 0.35 blocks to the camera's right in world space
                    Vector3f rightWorld = new Vector3f(0.35f, 0.0f, 0.0f).rotate(pose.cameraRotation);
                    curPosX = pose.posX + rightWorld.x;
                    curPosY = pose.posY + rightWorld.y;
                    curPosZ = pose.posZ + rightWorld.z;
                    posDeltaLen = 0.35f;
                } else if (benchSim6DoF) {
                    // 0.5mm micro-strafe: visually 100% still while exercising full Splat + Resolve + History + Push-Pull
                    Vector3f rightWorld = new Vector3f(0.0005f, 0.0f, 0.0f).rotate(pose.cameraRotation);
                    curPosX = pose.posX + rightWorld.x;
                    curPosY = pose.posY + rightWorld.y;
                    curPosZ = pose.posZ + rightWorld.z;
                    posDeltaLen = 0.0005f;
                } else if (allowWarp && mode == AsyncWarpConfig.ReprojectionMode.DOF_6 && depthAvailable) {
                    if (snap.valid && !snap.frozen && snap.continuityEpoch == pose.continuityEpoch) {
                        MovementInputProbe probe = this.movementProbe;
                        boolean probeActive = probe != null && probe.isAvailable();
                        boolean moveKeyHeld = probeActive && probe.pollHorizontalHeld(lateLatchNs);
                        long lastMoveReleaseNs = probeActive ? probe.getLastHorizontalReleaseNanos() : 0L;
                        snap.samplePosition(sampleDisplayNs, probeActive, moveKeyHeld, lastMoveReleaseNs, liveCamPos);
                        if (pose.frameIndex != lastClampPoseIndex) {
                            lastClampPoseIndex = pose.frameIndex;
                            posePeakTickSpeed = snap.tickSpeedBlocks;
                        } else if (snap.tickSpeedBlocks > posePeakTickSpeed) {
                            posePeakTickSpeed = snap.tickSpeedBlocks;
                        }
                        double dx = liveCamPos[0] - pose.posX;
                        double dy = liveCamPos[1] - pose.posY;
                        double dz = liveCamPos[2] - pose.posZ;
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        double clampedDist = softClampTranslationDist(dist, posePeakTickSpeed);
                        if (clampedDist < dist && dist > 1e-9) {
                            double s = clampedDist / dist;
                            dx *= s;
                            dy *= s;
                            dz *= s;
                            dist = clampedDist;
                        }
                        curPosX = pose.posX + dx;
                        curPosY = pose.posY + dy;
                        curPosZ = pose.posZ + dz;
                        posDeltaLen = (float) dist;
                    }
                }
                lastPosDeltaLen = posDeltaLen;

                // Evaluate smooth 165Hz view-bobbing & dynamic FOV-effect projection matching exact hardware VBlank instant
                boolean canSampleLive = allowWarp && !phase2AutoTest && !benchSim6DoF
                        && snap.valid && !snap.frozen && snap.continuityEpoch == pose.continuityEpoch;
                boolean fovChanged = false;
                if (canSampleLive && pose.hasFactorizableBob) {
                    snap.sampleBobViewMatrix(sampleDisplayNs, liveBobMat);
                    bobChanged = maxAbsMatDiff(liveBobMat, pose.capturedBobMat) > 1e-5f;
                    liveBaseProj.set(pose.baseProjNoBob).mul(liveBobMat);
                } else {
                    bobChanged = false;
                    liveBaseProj.set(pose.baseProjWithBob);
                }
                if (canSampleLive && pose.hasFactorizableFov && snap.hasFov) {
                    float liveFovMod = snap.sampleFovModifier(sampleDisplayNs);
                    double fovLiveDeg = Math.max(5.0, Math.min(170.0, pose.capturedFovDeg * (liveFovMod / pose.capturedFovMod)));
                    float fovScale = (float) (Math.tan(Math.toRadians(pose.capturedFovDeg * 0.5))
                            / Math.tan(Math.toRadians(fovLiveDeg * 0.5)));
                    if (Float.isFinite(fovScale) && fovScale > 0.25f && fovScale < 4.0f && Math.abs(fovScale - 1.0f) > 1e-4f) {
                        fovChanged = true;
                        liveBaseProj.scaleLocal(fovScale, fovScale, 1.0f);
                    }
                }
                if (bobChanged || fovChanged) {
                    liveInvBaseProj.set(liveBaseProj).invert();
                } else {
                    liveInvBaseProj.set(pose.invBaseProjWithBob);
                }

                boolean rotating = allowWarp && (Math.abs(dYaw) > 1e-4f || Math.abs(dPitch) > 1e-4f);
                boolean bobWarping = allowWarp && bobChanged;
                boolean fovWarping = allowWarp && fovChanged;
                boolean translating = allowWarp && mode == AsyncWarpConfig.ReprojectionMode.DOF_6
                        && depthAvailable && posDeltaLen > 1e-4f;
                // A fast rotation exposes stale geometry from the previous frame.
                // Use the current color only, without depth splatting or temporal fill.
                boolean extremeFlick = allowWarp && !phase2AutoTest && Math.max(Math.abs(dYaw), Math.abs(dPitch)) > 6.5f;
                if (extremeFlick) {
                    translating = false;
                    curPosX = pose.posX;
                    curPosY = pose.posY;
                    curPosZ = pose.posZ;
                }
                // Cover BOTH DOF_6 and DOF_3 under Iris shaders so masked hand pixels never leak into 3DoF warp!
                boolean irisMaskedHandWarp = allowWarp && pose.hasMaskedHandInWorld
                        && depthAvailable && (rotating || translating || bobWarping || fovWarping);
                boolean runFull6DoF = translating
                        || (!extremeFlick && bobWarping && mode == AsyncWarpConfig.ReprojectionMode.DOF_6 && depthAvailable);
                boolean runResolvePath = runFull6DoF || irisMaskedHandWarp;
                boolean runSplat = runFull6DoF;
                boolean swizzleBgra = usingAsyncComputeQueue && (swapchainFormat == VK10.VK_FORMAT_B8G8R8A8_UNORM);

                if (rotating || translating) {
                    float curYaw = pose.yawDeg + dYaw;
                    float curPitch = Math.max(-90.0f, Math.min(90.0f, pose.pitchDeg + dPitch));
                    FramePose.buildMcCameraQuaternion(curYaw, curPitch, pose.rollDeg, qCur);
                    buildRigidTransform(pose.cameraRotation, pose.posX, pose.posY, pose.posZ,
                            qCur, curPosX, curPosY, curPosZ, srcToCur, qTmp, qInv, vTmp);
                    buildRigidTransform(qCur, curPosX, curPosY, curPosZ,
                            pose.cameraRotation, pose.posX, pose.posY, pose.posZ, curToSrc, qTmp, qInv, vTmp);
                } else {
                    qCur.set(pose.cameraRotation);
                    srcToCur.identity();
                    curToSrc.identity();
                }

                boolean useHistory = runResolvePath && !extremeFlick && cfg.isHistoryBackfill() && histSlot != null
                        && histSlot.hasDepth && histSlot.pose != null && histSlot.pose.depthExported
                        && histSlot.pose.continuityEpoch == pose.continuityEpoch
                        && Math.abs(wrapDegrees(histSlot.pose.yawDeg - pose.yawDeg)) <= 6.5f
                        && Math.abs(histSlot.pose.pitchDeg - pose.pitchDeg) <= 6.5f;
                if (useHistory) {
                    FramePose hPose = histSlot.pose;
                    buildRigidTransform(hPose.cameraRotation, hPose.posX, hPose.posY, hPose.posZ,
                            qCur, curPosX, curPosY, curPosZ, histToCur, qTmp, qInv, vTmp);
                    buildRigidTransform(qCur, curPosX, curPosY, curPosZ,
                            hPose.cameraRotation, hPose.posX, hPose.posY, hPose.posZ, curToHist, qTmp, qInv, vTmp);
                } else {
                    histToCur.identity();
                    curToHist.identity();
                }

                boolean isDownscaled = pose.hasSeparateOverlay && pose.isDownscaled();
                float activeSharpness = (pose.hasSeparateOverlay && (isDownscaled || cfg.isSharpenAtNative()))
                        ? cfg.getUpscaleSharpness()
                        : 0.0f;
                float pZoom = pose.hasSeparateOverlay ? this.previewZoom : 1.0f;
                boolean zoomActive = pZoom > 1.001f;

                // Compute smooth display-rate-independent camera motion blur velocity in UV space
                float blurVelX = 0.0f;
                float blurVelY = 0.0f;
                float mbStrength = cfg.getMotionBlurStrength();
                if (pose.hasSeparateOverlay && !benchSim6DoF && !phase2AutoTest) {
                    long blurNowNs = (previewWarp && lastCycleUsedVBlank) ? sampleDisplayNs : System.nanoTime();
                    if (prevBlurValid && pose.continuityEpoch == prevBlurEpoch) {
                        double dtSec = (blurNowNs - prevBlurNs) * 1.0e-9;
                        if (dtSec >= 0.0005 && dtSec <= 0.100) {
                            // Map current camera center ray (0,0,-1) into previous presented camera space
                            qInv.set(qPrevBlur).conjugate().mul(qCur);
                            vTmp.set(0.0f, 0.0f, -1.0f).rotate(qInv);
                            // Reject discontinuous teleports / >45 deg snaps
                            if (vTmp.z < -0.707f) {
                                float invNegZ = 1.0f / (-vTmp.z);
                                float ndcX = liveBaseProj.m00() * vTmp.x * invNegZ;
                                float ndcY = liveBaseProj.m11() * vTmp.y * invNegZ;
                                float du = 0.5f * ndcX;
                                float dv = -0.5f * ndcY;
                                float instVx = (float) (du / dtSec);
                                float instVy = (float) (dv / dtSec);
                                float alpha = 1.0f - (float) Math.exp(-dtSec / 0.014);
                                smoothBlurVx += (instVx - smoothBlurVx) * alpha;
                                smoothBlurVy += (instVy - smoothBlurVy) * alpha;
                                if (Math.abs(smoothBlurVx) < 1e-4f) smoothBlurVx = 0.0f;
                                if (Math.abs(smoothBlurVy) < 1e-4f) smoothBlurVy = 0.0f;
                            } else {
                                smoothBlurVx = 0.0f;
                                smoothBlurVy = 0.0f;
                            }
                        } else {
                            smoothBlurVx = 0.0f;
                            smoothBlurVy = 0.0f;
                        }
                    } else {
                        smoothBlurVx = 0.0f;
                        smoothBlurVy = 0.0f;
                    }
                    qPrevBlur.set(qCur);
                    prevBlurNs = blurNowNs;
                    prevBlurEpoch = pose.continuityEpoch;
                    prevBlurValid = true;

                    if (mbStrength > 0.005f) {
                        // Reference shutter window: 18ms at 100% strength, 9ms at 50%, 4.5ms at 25%
                        float shutterSec = 0.018f * mbStrength;
                        blurVelX = smoothBlurVx * shutterSec;
                        blurVelY = smoothBlurVy * shutterSec;
                        float blurLen = (float) Math.hypot(blurVelX, blurVelY);
                        if (blurLen < 0.0004f) {
                            blurVelX = 0.0f;
                            blurVelY = 0.0f;
                        } else if (blurLen > 0.065f) {
                            float clampScale = 0.065f / blurLen;
                            blurVelX *= clampScale;
                            blurVelY *= clampScale;
                        }
                    }
                } else {
                    prevBlurValid = false;
                    smoothBlurVx = 0.0f;
                    smoothBlurVy = 0.0f;
                }

                boolean motionBlurActive = (blurVelX != 0.0f || blurVelY != 0.0f);
                boolean runRcas = pose.hasSeparateOverlay && (activeSharpness > 0.005f || zoomActive || motionBlurActive);
                rcasFrameCounter = (rcasFrameCounter + 1) & 63;
                int upscaleModeId = switch (cfg.getUpscaleMode()) {
                    case BILINEAR -> 0;
                    case DG_EASU -> 1;
                    case DG_LANCZOS -> 2;
                };

                // Write 736-byte persistently mapped WarpUniforms UBO
                writeUbo(uboFloats, pose, histSlot != null ? histSlot.pose : null,
                        liveBaseProj, liveInvBaseProj,
                        srcToCur, curToSrc, histToCur, curToHist, identityMat,
                        rotating || translating || bobWarping || fovWarping, useHistory, cfg.isPushPullHoleFill(),
                        runSplat, swizzleBgra, upscaleModeId, activeSharpness);

                byte ganttPathTag;
                if (!pose.hasSeparateOverlay) {
                    lastActivePathName = "MENU-1:1";
                    ganttPathTag = LatencyTelemetry.PATH_OFF_OR_MENU;
                } else if (runSplat) {
                    lastActivePathName = isDownscaled
                            ? (useHistory ? "6DoF-SR+H" : "6DoF-SR")
                            : (useHistory ? "6DoF+HIST" : "6DoF");
                    ganttPathTag = LatencyTelemetry.PATH_6DOF;
                } else if (irisMaskedHandWarp) {
                    lastActivePathName = isDownscaled
                            ? (useHistory ? "3DoF-SR+MH" : "3DoF-SR+M")
                            : (useHistory ? "3DoF+MASK+H" : "3DoF+MASK");
                    ganttPathTag = LatencyTelemetry.PATH_3DOF;
                } else if (rotating || bobWarping || fovWarping) {
                    lastActivePathName = isDownscaled ? "3DoF-SR" : "3DoF-FAST";
                    ganttPathTag = LatencyTelemetry.PATH_3DOF;
                } else {
                    lastActivePathName = isDownscaled ? "WORLD-SR" : "WORLD-1:1";
                    ganttPathTag = LatencyTelemetry.PATH_1TO1;
                }

                long tGpu0 = System.nanoTime();
                long presentDoneNs;
                // Only hold warpSubmitBusy during command recording + vkQueueSubmit (~0.2ms),
                // NOT across vkQueuePresentKHR / vkWaitForFences (which can be 1.5-5.8ms under cross-GPU/OBS).
                warpSubmitBusy = true;
                try {
                    recordAndSubmitFrame(curSlot, useHistory ? histSlot : null, imgIdx,
                            runResolvePath, runSplat, isDownscaled, runRcas, activeSharpness, pZoom,
                            blurVelX, blurVelY, rcasFrameCounter,
                            swizzleBgra, cfg.isPushPullHoleFill());
                    submitted = true;
                } finally {
                    warpSubmitBusy = false;
                }

                presentSwapchainImage(imgIdx);

                checkVk(VK10.vkWaitForFences(device, inFlightFence, true, 1_000_000_000L), "vkWaitForFences");
                presentDoneNs = System.nanoTime();
                mailbox.markPresented(curSlot);
                if (mailbox.getInFlightCount() > 0) {
                    mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, false);
                }

                double totalWorkMs = Math.max(0.2, Math.min(5.0, (presentDoneNs - tAcq0) / 1_000_000.0));
                if (totalWorkMs > wallWorkEnvelopeMs) {
                    wallWorkEnvelopeMs = wallWorkEnvelopeMs * 0.40 + totalWorkMs * 0.60;
                } else {
                    wallWorkEnvelopeMs = wallWorkEnvelopeMs * 0.992 + totalWorkMs * 0.008;
                }
                if (lastCycleUsedVBlank && presentDoneNs > lastCycleTargetVBlankNs) {
                    missedVBlanks++;
                }

                double wallWaitMs = (presentDoneNs - tGpu0) / 1_000_000.0;
                lastComputeMs = wallWaitMs;
                ewmaComputeMs = ewmaComputeMs == 0.0 ? wallWaitMs : (ewmaComputeMs * 0.9 + wallWaitMs * 0.1);

                double measuredGpuMs = wallWaitMs;
                // Read true hardware GPU execution time from timestamp query pool
                if (timestampQueryPool != 0L) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        LongBuffer ts = stack.mallocLong(2);
                        int qr = VK10.vkGetQueryPoolResults(device, timestampQueryPool, 0, 2, ts, 8L,
                                VK10.VK_QUERY_RESULT_64_BIT);
                        if (qr == VK10.VK_SUCCESS) {
                            long ticks = ts.get(1) - ts.get(0);
                            if (ticks >= 0L) {
                                double trueGpuMs = (ticks * (double) timestampPeriodNs) / 1_000_000.0;
                                measuredGpuMs = trueGpuMs;
                                ewmaGpuTimestampMs = ewmaGpuTimestampMs == 0.0
                                        ? trueGpuMs
                                        : (ewmaGpuTimestampMs * 0.9 + trueGpuMs * 0.1);
                            }
                        }
                    }
                }

                double scanoutAndFenceWaitMs = lastCycleUsedVBlank
                        ? Math.max(0.0, (lastCycleTargetVBlankNs - presentDoneNs) / 1_000_000.0)
                        : (acquireMs + Math.max(0.0, wallWaitMs - measuredGpuMs));

                LatencyTelemetry.get().recordVulkanWarpFrame(
                        tGpu0,
                        presentDoneNs,
                        lateLatchNs,
                        rawEventNs,
                        pose.renderStartNanos,
                        scanoutAndFenceWaitMs,
                        measuredGpuMs,
                        wallWaitMs,
                        allowWarp && mode == AsyncWarpConfig.ReprojectionMode.DOF_6,
                        allowWarp && mode != AsyncWarpConfig.ReprojectionMode.OFF_PASSTHROUGH,
                        ganttPathTag
                );

                presentingLive = true;
                totalWarpedFrames++;
                if (runResolvePath) {
                    phase2Test6DoFFrames++;
                    if (debugDumpRequested.compareAndSet(true, false)) {
                        dumpFinalOutImagePng(swizzleBgra);
                    }
                }
                fpsWindowFrames++;

                long nowEnd = System.nanoTime();
                double dtMs = (nowEnd - lastFrameEndNanos) / 1_000_000.0;
                lastFrameEndNanos = nowEnd;
                recordFrameInterval(dtMs);

                if (nowEnd - fpsWindowStart >= 1_000_000_000L) {
                    double secs = (nowEnd - fpsWindowStart) / 1_000_000_000.0;
                    warpFps = fpsWindowFrames / secs;
                    fpsWindowFrames = 0L;
                    fpsWindowStart = nowEnd;
                }
            } finally {
                if (acquiredSwapchainImg && !submitted) {
                    markSwapchainDirty();
                }
                if (holdingMailboxRead) {
                    mailbox.unlockConsumerRead();
                }
            }
        }
    }

    /**
     * Builds rigid 4x4 transform mapping view-space of `from` -> view-space of `to`:
     *   pTo = (qTo^-1 * qFrom) * pFrom + qTo^-1 * (posFrom - posTo)
     */
    private static void buildRigidTransform(
            Quaternionf qFrom, double fromX, double fromY, double fromZ,
            Quaternionf qTo, double toX, double toY, double toZ,
            Matrix4f dest, Quaternionf qRel, Quaternionf qToInv, Vector3f tVec
    ) {
        qTo.conjugate(qToInv);
        qToInv.mul(qFrom, qRel);
        tVec.set((float) (fromX - toX), (float) (fromY - toY), (float) (fromZ - toZ));
        qToInv.transform(tVec);
        // T * R maps p -> R*p + t
        dest.identity().translation(tVec).rotate(qRel);
    }

    private void writeUbo(
            FloatBuffer buf,
            FramePose pose,
            FramePose histPose,
            Matrix4f liveBaseProj,
            Matrix4f liveInvBaseProj,
            Matrix4f srcToCur,
            Matrix4f curToSrc,
            Matrix4f histToCur,
            Matrix4f curToHist,
            Matrix4f identityMat,
            boolean doWarp,
            boolean hasHistory,
            boolean usePushPull,
            boolean use6DoF,
            boolean swizzleBgra,
            int upscaleModeId,
            float activeSharpness
    ) {
        pose.worldProjWithBob.get(0, buf);
        pose.invWorldProjWithBob.get(16, buf);
        liveBaseProj.get(32, buf);
        liveInvBaseProj.get(48, buf);

        if (histPose != null && hasHistory) {
            histPose.worldProjWithBob.get(64, buf);
            histPose.invWorldProjWithBob.get(80, buf);
        } else {
            identityMat.get(64, buf);
            identityMat.get(80, buf);
        }

        srcToCur.get(96, buf);
        curToSrc.get(112, buf);
        histToCur.get(128, buf);
        curToHist.get(144, buf);

        // dims: outW, outH, worldW, worldH
        buf.put(160, (float) swapchainWidth);
        buf.put(161, (float) swapchainHeight);
        buf.put(162, (float) pose.worldWidth);
        buf.put(163, (float) pose.worldHeight);

        // params: padX, padY, nearPlane, farPlane
        buf.put(164, (float) pose.padX);
        buf.put(165, (float) pose.padY);
        buf.put(166, pose.nearPlane);
        buf.put(167, pose.farPlane);

        // flags: hasSeparateOverlay, doWarp, hasHistory, usePushPull
        buf.put(168, pose.hasSeparateOverlay ? 1.0f : 0.0f);
        buf.put(169, doWarp ? 1.0f : 0.0f);
        buf.put(170, hasHistory ? 1.0f : 0.0f);
        buf.put(171, usePushPull ? 1.0f : 0.0f);

        // histDims: histWorldW, histWorldH, use6DoF, swizzleBgra
        buf.put(172, (float) (histPose != null ? histPose.worldWidth : pose.worldWidth));
        buf.put(173, (float) (histPose != null ? histPose.worldHeight : pose.worldHeight));
        buf.put(174, use6DoF ? 1.0f : 0.0f);
        buf.put(175, swizzleBgra ? 1.0f : 0.0f);

        // scaleInfo: baseWorldW, baseWorldH, upscaleMode (0=BILINEAR,1=DG_EASU,2=DG_LANCZOS), sharpness
        buf.put(176, (float) pose.baseWorldWidth);
        buf.put(177, (float) pose.baseWorldHeight);
        buf.put(178, (float) upscaleModeId);
        buf.put(179, activeSharpness);

        // depthProj: curProjM22, curProjM32, histProjM22, histProjM32
        buf.put(180, pose.projM22);
        buf.put(181, pose.projM32);
        buf.put(182, histPose != null ? histPose.projM22 : pose.projM22);
        buf.put(183, histPose != null ? histPose.projM32 : pose.projM32);

        // shaderInfo: irisShaderActive, reserved, reserved, reserved
        buf.put(184, pose.irisShaderActive ? 1.0f : 0.0f);
        buf.put(185, 0.0f);
        buf.put(186, 0.0f);
        buf.put(187, 0.0f);
    }

    // =========================================================================
    // Command Recording: Fast Path vs Resolve Path (6DoF / 3DoF+Mask) + Hole Fill + RCAS
    // =========================================================================

    private void recordAndSubmitFrame(
            SharedFrameSlot curSlot,
            SharedFrameSlot histSlot,
            int swapchainImgIdx,
            boolean runResolvePath,
            boolean runSplat,
            boolean isDownscaled,
            boolean runRcas,
            float activeSharpness,
            float previewZoomVal,
            float blurVelX,
            float blurVelY,
            int rcasFrameIndex,
            boolean swizzleBgra,
            boolean usePushPull
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Update only the per-frame mailbox texture bindings
            if (!runResolvePath) {
                long targetFastDs = runRcas ? fastUpscaleDs : fastDs;
                long worldView = curSlot.pose.hasSeparateOverlay ? curSlot.vkWorldColorView : curSlot.vkOverlayColorView;
                writeCombinedSampler(stack, targetFastDs, 1, linearSampler, worldView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writeCombinedSampler(stack, targetFastDs, 2, nearestSampler, curSlot.vkOverlayColorView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writeCombinedSampler(stack, targetFastDs, 4, nearestSampler, curSlot.vkWorldDepthView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            } else {
                SharedFrameSlot safeHist = (histSlot != null) ? histSlot : curSlot;
                if (runSplat) {
                    writeCombinedSampler(stack, splatCurDs, 1, nearestSampler, curSlot.vkWorldDepthView,
                            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    if (histSlot != null) {
                        writeCombinedSampler(stack, splatHistDs, 1, nearestSampler, histSlot.vkWorldDepthView,
                                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    }
                }
                writeCombinedSampler(stack, resolveDs, 1, linearSampler, curSlot.vkWorldColorView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writeCombinedSampler(stack, resolveDs, 2, nearestSampler, curSlot.vkWorldDepthView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writeCombinedSampler(stack, resolveDs, 3, linearSampler, safeHist.vkWorldColorView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writeCombinedSampler(stack, resolveDs, 4, nearestSampler, safeHist.vkWorldDepthView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                long finalPushDs = runRcas ? finalWorldOnlyDs : finalCompositeDs;
                writeCombinedSampler(stack, finalPushDs, 8, linearSampler, curSlot.vkWorldColorView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                if (!runRcas) {
                    writeCombinedSampler(stack, finalCompositeDs, 1, nearestSampler, curSlot.vkOverlayColorView,
                            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                }
            }
            if (runRcas) {
                writeCombinedSampler(stack, rcasDs, 1, nearestSampler, curSlot.vkOverlayColorView,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            checkVk(VK10.vkResetFences(device, inFlightFence), "vkResetFences");
            checkVk(VK10.vkResetCommandBuffer(computeCmdBuf, 0), "vkResetCommandBuffer");

            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkVk(VK10.vkBeginCommandBuffer(computeCmdBuf, begin), "vkBeginCommandBuffer");

            if (timestampQueryPool != 0L) {
                VK10.vkCmdResetQueryPool(computeCmdBuf, timestampQueryPool, 0, 2);
                VK10.vkCmdWriteTimestamp(computeCmdBuf, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timestampQueryPool, 0);
            }

            if (!runResolvePath) {
                recordFastPath(stack, isDownscaled, runRcas, swizzleBgra);
            } else {
                recordFull6DoFPath(stack, curSlot, histSlot, runSplat, runRcas, swizzleBgra, usePushPull);
            }

            if (runRcas) {
                recordRcasCompositePass(stack, activeSharpness, swizzleBgra, previewZoomVal, blurVelX, blurVelY, rcasFrameIndex);
            }

            // Copy (Async Compute) or Blit (Graphics) finalOutImg -> swapchain image
            cmdImageBarrier(stack, computeCmdBuf, finalOutImg.image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, swapchainImages[swapchainImgIdx],
                    0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);

            if (usingAsyncComputeQueue) {
                VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
                copy.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                copy.get(0).srcOffset().set(0, 0, 0);
                copy.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                copy.get(0).dstOffset().set(0, 0, 0);
                copy.get(0).extent().set(swapchainWidth, swapchainHeight, 1);
                VK10.vkCmdCopyImage(
                        computeCmdBuf,
                        finalOutImg.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        swapchainImages[swapchainImgIdx], VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        copy
                );
            } else {
                VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
                blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.get(0).srcOffsets(0).set(0, 0, 0);
                blit.get(0).srcOffsets(1).set(swapchainWidth, swapchainHeight, 1);
                blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.get(0).dstOffsets(0).set(0, 0, 0);
                blit.get(0).dstOffsets(1).set(swapchainWidth, swapchainHeight, 1);
                VK10.vkCmdBlitImage(
                        computeCmdBuf,
                        finalOutImg.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        swapchainImages[swapchainImgIdx], VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        blit, VK10.VK_FILTER_NEAREST
                );
            }

            cmdImageBarrier(stack, computeCmdBuf, swapchainImages[swapchainImgIdx],
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, 0,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);

            if (timestampQueryPool != 0L) {
                VK10.vkCmdWriteTimestamp(computeCmdBuf, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timestampQueryPool, 1);
            }

            checkVk(VK10.vkEndCommandBuffer(computeCmdBuf), "vkEndCommandBuffer");

            // ZERO OpenGL semaphore wait on warpQueue! Only wait on swapchain imageAvailableSem.
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(stack.longs(imageAvailableSem))
                    .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT))
                    .pCommandBuffers(stack.pointers(computeCmdBuf))
                    .pSignalSemaphores(stack.longs(renderFinishedSem));

            checkVk(VK10.vkQueueSubmit(computeQueue, submit, inFlightFence), "vkQueueSubmit");
        }
    }

    private void recordFastPath(MemoryStack stack, boolean isDownscaled, boolean runRcas, boolean swizzleBgra) {
        long targetImg = runRcas ? worldSharpenInImg.image : finalOutImg.image;
        long targetDs = runRcas ? fastUpscaleDs : fastDs;
        cmdImageBarrier(stack, computeCmdBuf, targetImg,
                0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, fastPipeline);
        VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, fastPipeLayout, 0,
                stack.longs(targetDs), null);
        IntBuffer push4 = stack.mallocInt(4);
        push4.put(0, runRcas ? 1 : 0)
                .put(1, isDownscaled ? 1 : 0)
                .put(2, 0)
                .put(3, swizzleBgra ? 1 : 0);
        VK10.vkCmdPushConstants(computeCmdBuf, fastPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push4);
        VK10.vkCmdDispatch(computeCmdBuf, divCeil(swapchainWidth, 16), divCeil(swapchainHeight, 16), 1);
    }

    private void recordRcasCompositePass(
            MemoryStack stack,
            float sharpness,
            boolean swizzleBgra,
            float previewZoomVal,
            float blurVelX,
            float blurVelY,
            int rcasFrameIndex
    ) {
        cmdImageBarrier(stack, computeCmdBuf, worldSharpenInImg.image,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        cmdImageBarrier(stack, computeCmdBuf, finalOutImg.image,
                0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, rcasPipeline);
        VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, rcasPipeLayout, 0,
                stack.longs(rcasDs), null);
        ByteBuffer pcBuf = stack.malloc(PUSH_32_BYTES);
        pcBuf.putInt(0, swapchainWidth);
        pcBuf.putInt(4, swapchainHeight);
        pcBuf.putFloat(8, sharpness);
        pcBuf.putInt(12, swizzleBgra ? 1 : 0);
        pcBuf.putFloat(16, previewZoomVal);
        pcBuf.putFloat(20, blurVelX);
        pcBuf.putFloat(24, blurVelY);
        pcBuf.putInt(28, rcasFrameIndex);
        VK10.vkCmdPushConstants(computeCmdBuf, rcasPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pcBuf);
        VK10.vkCmdDispatch(computeCmdBuf, divCeil(swapchainWidth, 16), divCeil(swapchainHeight, 16), 1);
    }

    private void recordFull6DoFPath(
            MemoryStack stack,
            SharedFrameSlot curSlot,
            SharedFrameSlot histSlot,
            boolean runSplat,
            boolean runRcas,
            boolean swizzleBgra,
            boolean usePushPull
    ) {
        IntBuffer push4 = stack.mallocInt(4);
        if (runSplat) {
            VkClearColorValue clearMaxUint = VkClearColorValue.calloc(stack);
            clearMaxUint.uint32(0, 0xFFFFFFFF);
            VkImageSubresourceRange colorRange = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);

            // -----------------------------------------------------------------
            // Pass 1: Clear curDepthMin (+ histDepthMin) -> Forward Depth Splat
            // -----------------------------------------------------------------
            cmdImageBarrier(stack, computeCmdBuf, curDepthMinImg.image,
                    0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);
            VK10.vkCmdClearColorImage(computeCmdBuf, curDepthMinImg.image, VK10.VK_IMAGE_LAYOUT_GENERAL, clearMaxUint, colorRange);

            cmdImageBarrier(stack, computeCmdBuf, histDepthMinImg.image,
                    0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);
            VK10.vkCmdClearColorImage(computeCmdBuf, histDepthMinImg.image, VK10.VK_IMAGE_LAYOUT_GENERAL, clearMaxUint, colorRange);

            cmdImageBarrier(stack, computeCmdBuf, curDepthMinImg.image,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, histDepthMinImg.image,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

            VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, splatPipeline);

            // 1a. Current world frame full-res splat (stride = 1)
            VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, splatPipeLayout, 0,
                    stack.longs(splatCurDs), null);
            push4.put(0, 0).put(1, curDepthMinImg.width).put(2, curDepthMinImg.height).put(3, 1);
            VK10.vkCmdPushConstants(computeCmdBuf, splatPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push4);
            VK10.vkCmdDispatch(computeCmdBuf, divCeil(curSlot.worldWidth, 16), divCeil(curSlot.worldHeight, 16), 1);

            // 1b. History world frame adaptive splat (stride=1 when downscaled <85%, else stride=2)
            if (histSlot != null) {
                int histStride = (histSlot.pose.baseWorldWidth < (int) (swapchainWidth * 0.85f)) ? 1 : 2;
                VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, splatPipeLayout, 0,
                        stack.longs(splatHistDs), null);
                push4.put(0, 1).put(1, histDepthMinImg.width).put(2, histDepthMinImg.height).put(3, histStride);
                VK10.vkCmdPushConstants(computeCmdBuf, splatPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push4);
                VK10.vkCmdDispatch(computeCmdBuf,
                        divCeil(divCeil(histSlot.worldWidth, histStride), 16),
                        divCeil(divCeil(histSlot.worldHeight, histStride), 16), 1);
            }

            cmdImageBarrier(stack, computeCmdBuf, curDepthMinImg.image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, histDepthMinImg.image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        } else {
            // 3DoF Iris hand-mask resolve skips Pass 1 entirely; ensure bound images stay in GENERAL layout
            cmdImageBarrier(stack, computeCmdBuf, curDepthMinImg.image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, histDepthMinImg.image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        }

        // ---------------------------------------------------------------------
        // Pass 2: Full-Res Backward 6DoF (or 3DoF+Mask) Resolve + Sky + History
        // ---------------------------------------------------------------------
        cmdImageBarrier(stack, computeCmdBuf, warpColorImg.image,
                0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        cmdImageBarrier(stack, computeCmdBuf, warpDepthImg.image,
                0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, resolvePipeline);
        VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, resolvePipeLayout, 0,
                stack.longs(resolveDs), null);
        VK10.vkCmdDispatch(computeCmdBuf, divCeil(swapchainWidth, 16), divCeil(swapchainHeight, 16), 1);

        // ---------------------------------------------------------------------
        // Pass 3a & 3b: Depth-Aware Background-Biased Push-Pull Pyramid
        // ---------------------------------------------------------------------
        if (usePushPull) {
            // Pull levels 0..activePyrLevels-1 (full convergence down to 1x1)
            IntBuffer push5 = stack.mallocInt(5);
            VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pullPipeline);
            for (int lvl = 0; lvl < activePyrLevels; lvl++) {
                GpuImage srcC = (lvl == 0) ? warpColorImg : pyrColor[lvl - 1];
                GpuImage srcD = (lvl == 0) ? warpDepthImg : pyrDepth[lvl - 1];
                GpuImage dstC = pyrColor[lvl];
                GpuImage dstD = pyrDepth[lvl];

                cmdImageBarrier(stack, computeCmdBuf, srcC.image,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
                cmdImageBarrier(stack, computeCmdBuf, srcD.image,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
                cmdImageBarrier(stack, computeCmdBuf, dstC.image,
                        0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
                cmdImageBarrier(stack, computeCmdBuf, dstD.image,
                        0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

                VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pullPipeLayout, 0,
                        stack.longs(pullDs[lvl]), null);
                int pullFlags = ((lvl & 0xFF) << 8)
                        | ((lvl == 0 && curSlot.pose != null && curSlot.pose.irisShaderActive) ? 1 : 0);
                push5.put(0, srcC.width).put(1, srcC.height).put(2, dstC.width).put(3, dstC.height).put(4, pullFlags);
                VK10.vkCmdPushConstants(computeCmdBuf, pullPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push5);
                VK10.vkCmdDispatch(computeCmdBuf, divCeil(dstC.width, 16), divCeil(dstC.height, 16), 1);
            }

            // Transition coarsest level color + depth to SHADER_READ_ONLY_OPTIMAL for push upsampling
            cmdImageBarrier(stack, computeCmdBuf, pyrColor[activePyrLevels - 1].image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrDepth[activePyrLevels - 1].image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

            // Push upsample from coarsest (activePyrLevels-2) down to level 0
            VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushPipeline);
            for (int lvl = activePyrLevels - 2; lvl >= 0; lvl--) {
                GpuImage fineC = pyrColor[lvl];
                GpuImage fineD = pyrDepth[lvl];
                cmdImageBarrier(stack, computeCmdBuf, fineC.image,
                        VK10.VK_ACCESS_SHADER_READ_BIT, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
                cmdImageBarrier(stack, computeCmdBuf, fineD.image,
                        VK10.VK_ACCESS_SHADER_READ_BIT, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

                VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushPipeLayout, 0,
                        stack.longs(pushDs[lvl]), null);
                push4.put(0, fineC.width).put(1, fineC.height).put(2, 0).put(3, 0);
                VK10.vkCmdPushConstants(computeCmdBuf, pushPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push4);
                VK10.vkCmdDispatch(computeCmdBuf, divCeil(fineC.width, 16), divCeil(fineC.height, 16), 1);

                cmdImageBarrier(stack, computeCmdBuf, fineC.image,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
                cmdImageBarrier(stack, computeCmdBuf, fineD.image,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            }

            // Transition full-res warpColorImg and unused coarsest pyr color+depth back to GENERAL
            cmdImageBarrier(stack, computeCmdBuf, warpColorImg.image,
                    VK10.VK_ACCESS_SHADER_READ_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrColor[activePyrLevels - 1].image,
                    VK10.VK_ACCESS_SHADER_READ_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrDepth[activePyrLevels - 1].image,
                    VK10.VK_ACCESS_SHADER_READ_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        } else {
            cmdImageBarrier(stack, computeCmdBuf, warpColorImg.image,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrColor[0].image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrDepth[0].image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrColor[activePyrLevels - 1].image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            cmdImageBarrier(stack, computeCmdBuf, pyrDepth[activePyrLevels - 1].image,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            VK10.vkCmdBindPipeline(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushPipeline);
        }

        // ---------------------------------------------------------------------
        // Pass 4: Final Hole Apply (+ World-Only output for RCAS, or Crisp Hand/2D HUD Composite)
        // ---------------------------------------------------------------------
        long pass4OutImg = runRcas ? worldSharpenInImg.image : finalOutImg.image;
        long pass4Ds = runRcas ? finalWorldOnlyDs : finalCompositeDs;
        int pass4Mode = usePushPull ? (runRcas ? 3 : 1) : (runRcas ? 4 : 2);
        cmdImageBarrier(stack, computeCmdBuf, pass4OutImg,
                0, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        VK10.vkCmdBindDescriptorSets(computeCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushPipeLayout, 0,
                stack.longs(pass4Ds), null);
        push4.put(0, swapchainWidth).put(1, swapchainHeight).put(2, pass4Mode).put(3, swizzleBgra ? 1 : 0);
        VK10.vkCmdPushConstants(computeCmdBuf, pushPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push4);
        VK10.vkCmdDispatch(computeCmdBuf, divCeil(swapchainWidth, 16), divCeil(swapchainHeight, 16), 1);
    }

    // =========================================================================
    // Present, Pacing, Helpers & Cleanup
    // =========================================================================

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

    private int resolveEffectivePacingFps(AsyncWarpConfig cfg) {
        int configured = cfg.getTargetWarpFps();
        if (configured == AsyncWarpConfig.TARGET_FPS_1TO1_SYNC) return AsyncWarpConfig.TARGET_FPS_1TO1_SYNC;
        if (configured > 0) return configured;
        if (configured == 0 && activePresentMode != KHRSurface.VK_PRESENT_MODE_FIFO_KHR) {
            return Math.max(60, monitorRefreshHz.get());
        }
        return 0;
    }

    private void paceBeforeWarp(AsyncWarpConfig cfg, long nextCustomTargetNanos) {
        lastCycleUsedVBlank = false;
        int effectiveFps = resolveEffectivePacingFps(cfg);
        if (effectiveFps == AsyncWarpConfig.TARGET_FPS_1TO1_SYNC) {
            // 1:1 world-synced low-latency mode: poll & wait for the next COMPLETED world frame (<= 120ms timeout)
            long deadline = System.nanoTime() + 120_000_000L;
            while (running.get()
                    && cfg.isEnabled()
                    && cfg.getTargetWarpFps() == AsyncWarpConfig.TARGET_FPS_1TO1_SYNC
                    && System.nanoTime() < deadline) {
                mailbox.lockConsumerRead();
                try {
                    mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, false);
                } finally {
                    mailbox.unlockConsumerRead();
                }
                if (mailbox.getCompletedWorldFrames() != lastSyncedCompletedCount) {
                    break;
                }
                LockSupport.parkNanos(250_000L);
            }
            lastSyncedCompletedCount = mailbox.getCompletedWorldFrames();
            return;
        }
        if (effectiveFps == 0) {
            lastTargetVBlankNs = 0L;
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
            // Auto monitor Hz (0) + MAILBOX: lock Just-in-Time onto real DWM hardware VBlank phase when on primary monitor
            if (cfg.getTargetWarpFps() == AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR
                    && activePresentMode != KHRSurface.VK_PRESENT_MODE_FIFO_KHR
                    && Win32VBlankClock.sample(monitorRefreshHz.get(), onPrimaryMonitor.get(), vblankScratch)) {
                long vbAnchor = vblankScratch[0];
                long vbPeriod = vblankScratch[1];
                if (!loggedVBlankActive) {
                    loggedVBlankActive = true;
                    log.info("[AsyncWarp][VK] Win32VBlankClock hardware JIT pacing ACTIVE (period={} ms / {} Hz)",
                            String.format(java.util.Locale.ROOT, "%.3f", vbPeriod / 1_000_000.0),
                            String.format(java.util.Locale.ROOT, "%.2f", 1_000_000_000.0 / vbPeriod));
                }
                long nowNs = System.nanoTime();
                long envNs = Math.round(wallWorkEnvelopeMs * 1_000_000.0);
                long leadNs = Math.max(2_000_000L, Math.min(Math.round(vbPeriod * 0.72), envNs + 900_000L));
                lastLeadMs = leadNs / 1_000_000.0;
                long earliest = ceilToLattice(nowNs + leadNs, vbAnchor, vbPeriod);
                long chosen;
                if (lastTargetVBlankNs > 0L) {
                    long next = snapToLattice(lastTargetVBlankNs + vbPeriod, vbAnchor, vbPeriod);
                    long minCommit = Math.max(1_000_000L, Math.min(leadNs, envNs));
                    chosen = (next >= nowNs + minCommit && (next - nowNs) <= vbPeriod * 2L) ? next : earliest;
                } else {
                    chosen = earliest;
                }
                long wakeNs = chosen - leadNs;
                sleepWithWatcherPollUntil(wakeNs);
                lastTargetVBlankNs = chosen;
                lastCycleTargetVBlankNs = chosen;
                lastCycleUsedVBlank = true;
                return;
            }
            lastTargetVBlankNs = 0L;
            sleepWithWatcherPollUntil(nextCustomTargetNanos);
        }
    }

    private void sleepWithWatcherPollUntil(long targetNanos) {
        while (running.get()) {
            long rem = targetNanos - System.nanoTime();
            if (rem <= 0L) return;
            if (rem > 1_500_000L) {
                if (mailbox.getInFlightCount() > 0) {
                    mailbox.lockConsumerRead();
                    try {
                        mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, false);
                    } finally {
                        mailbox.unlockConsumerRead();
                    }
                    rem = targetNanos - System.nanoTime();
                    if (rem <= 0L) return;
                }
                long parkNs = Math.min(rem - 1_000_000L, 500_000L);
                if (parkNs > 50_000L) {
                    LockSupport.parkNanos(parkNs);
                }
            } else {
                long lastSpinPollNs = 0L;
                while (running.get()) {
                    long now = System.nanoTime();
                    long r = targetNanos - now;
                    if (r <= 0L) return;
                    if (r > 250_000L && (now - lastSpinPollNs) >= 200_000L && mailbox.getInFlightCount() > 0) {
                        lastSpinPollNs = now;
                        if (mailbox.tryLockConsumerRead()) {
                            try {
                                mailbox.pollAndPromoteCompletedSlotsLocked(device, glSyncWatcherQueue, false);
                            } finally {
                                mailbox.unlockConsumerRead();
                            }
                        }
                    } else {
                        Thread.onSpinWait();
                    }
                }
                return;
            }
        }
    }

    private static long ceilToLattice(long t, long anchor, long period) {
        return anchor + Math.floorDiv(t - anchor + period - 1L, period) * period;
    }

    private static long snapToLattice(long t, long anchor, long period) {
        return anchor + Math.floorDiv(t - anchor + (period >>> 1), period) * period;
    }

    private static void preciseSleepUntil(long targetNanos) {
        long rem = targetNanos - System.nanoTime();
        if (rem <= 0L) return;
        if (rem > 1_500_000L) {
            LockSupport.parkNanos(rem - 1_000_000L);
        }
        while (System.nanoTime() < targetNanos) {
            Thread.onSpinWait();
        }
    }

    private void writeCombinedSampler(MemoryStack stack, long ds, int binding, long sampler, long view, int layout) {
        VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, stack);
        ii.get(0).sampler(sampler).imageView(view).imageLayout(layout);
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, stack);
        w.get(0)
                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(ds)
                .dstBinding(binding)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .pImageInfo(ii);
        VK10.vkUpdateDescriptorSets(device, w, null);
    }

    private void writeStorageImage(MemoryStack stack, long ds, int binding, long view) {
        VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, stack);
        ii.get(0).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, stack);
        w.get(0)
                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(ds)
                .dstBinding(binding)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1)
                .pImageInfo(ii);
        VK10.vkUpdateDescriptorSets(device, w, null);
    }

    private int findMemoryType(MemoryStack stack, int typeFilter, int props) {
        VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.malloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((typeFilter & (1 << i)) != 0
                    && (memProps.memoryTypes(i).propertyFlags() & props) == props) {
                return i;
            }
        }
        throw new IllegalStateException("No Vulkan memory type matching filter=0x" + Integer.toHexString(typeFilter));
    }

    private void recordFrameInterval(double dtMs) {
        if (dtMs <= 0.0 || dtMs > 500.0) return;
        intervalWindowMs[intervalCursor] = dtMs;
        intervalCursor = (intervalCursor + 1) % intervalWindowMs.length;
        if (intervalCount < intervalWindowMs.length) intervalCount++;
        if ((intervalCursor & 63) == 0 && intervalCount >= 32) {
            double[] copy = Arrays.copyOf(intervalWindowMs, intervalCount);
            Arrays.sort(copy);
            int p99Idx = Math.min(copy.length - 1, (int) Math.floor(copy.length * 0.99));
            p99FrameIntervalMs = copy[p99Idx];
        }
    }

    private static void cmdImageBarrier(
            MemoryStack stack, VkCommandBuffer cmd, long image,
            int srcAccess, int dstAccess,
            int oldLayout, int newLayout,
            int srcStage, int dstStage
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

    private void destroySwapchainAndWorkImages() {
        if (device == null) return;
        finalOutImg.destroy(device);
        worldSharpenInImg.destroy(device);
        curDepthMinImg.destroy(device);
        histDepthMinImg.destroy(device);
        warpColorImg.destroy(device);
        warpDepthImg.destroy(device);
        for (int i = 0; i < MAX_PYR_LEVELS; i++) {
            pyrColor[i].destroy(device);
            pyrDepth[i].destroy(device);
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
        this.destroyedCore = true;
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
            destroySwapchainAndWorkImages();
            if (timestampQueryPool != 0L) VK10.vkDestroyQueryPool(device, timestampQueryPool, null);
            if (inFlightFence != 0L) VK10.vkDestroyFence(device, inFlightFence, null);
            if (renderFinishedSem != 0L) VK10.vkDestroySemaphore(device, renderFinishedSem, null);
            if (imageAvailableSem != 0L) VK10.vkDestroySemaphore(device, imageAvailableSem, null);
            if (computeCmdPool != 0L) VK10.vkDestroyCommandPool(device, computeCmdPool, null);
            if (descriptorPool != 0L) VK10.vkDestroyDescriptorPool(device, descriptorPool, null);

            if (fastPipeline != 0L) VK10.vkDestroyPipeline(device, fastPipeline, null);
            if (splatPipeline != 0L) VK10.vkDestroyPipeline(device, splatPipeline, null);
            if (resolvePipeline != 0L) VK10.vkDestroyPipeline(device, resolvePipeline, null);
            if (pullPipeline != 0L) VK10.vkDestroyPipeline(device, pullPipeline, null);
            if (pushPipeline != 0L) VK10.vkDestroyPipeline(device, pushPipeline, null);
            if (rcasPipeline != 0L) VK10.vkDestroyPipeline(device, rcasPipeline, null);

            if (fastPipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, fastPipeLayout, null);
            if (splatPipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, splatPipeLayout, null);
            if (resolvePipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, resolvePipeLayout, null);
            if (pullPipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, pullPipeLayout, null);
            if (pushPipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, pushPipeLayout, null);
            if (rcasPipeLayout != 0L) VK10.vkDestroyPipelineLayout(device, rcasPipeLayout, null);

            if (fastDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, fastDsl, null);
            if (splatDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, splatDsl, null);
            if (resolveDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, resolveDsl, null);
            if (pullDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, pullDsl, null);
            if (pushDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, pushDsl, null);
            if (rcasDsl != 0L) VK10.vkDestroyDescriptorSetLayout(device, rcasDsl, null);

            if (uboMappedAddr != 0L && uboMemory != 0L) {
                VK10.vkUnmapMemory(device, uboMemory);
                uboMappedAddr = 0L;
            }
            if (uboBuffer != 0L) VK10.vkDestroyBuffer(device, uboBuffer, null);
            if (uboMemory != 0L) VK10.vkFreeMemory(device, uboMemory, null);
            if (linearSampler != 0L) VK10.vkDestroySampler(device, linearSampler, null);
            if (nearestSampler != 0L) VK10.vkDestroySampler(device, nearestSampler, null);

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

    private void dumpFinalOutImagePng(boolean swizzleBgra) {
        if (finalOutImg.image == 0L || swapchainWidth <= 0 || swapchainHeight <= 0) return;
        int w = swapchainWidth;
        int h = swapchainHeight;
        long byteSize = (long) w * (long) h * 4L;
        long buf = 0L;
        long mem = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bCi = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(byteSize)
                    .usage(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            checkVk(VK10.vkCreateBuffer(device, bCi, null, pBuf), "vkCreateBuffer(dump)");
            buf = pBuf.get(0);

            VkMemoryRequirements req = VkMemoryRequirements.malloc(stack);
            VK10.vkGetBufferMemoryRequirements(device, buf, req);
            int memType = findMemoryType(stack, req.memoryTypeBits(),
                    VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(req.size())
                    .memoryTypeIndex(memType);
            LongBuffer pMem = stack.mallocLong(1);
            checkVk(VK10.vkAllocateMemory(device, ai, null, pMem), "vkAllocateMemory(dump)");
            mem = pMem.get(0);
            checkVk(VK10.vkBindBufferMemory(device, buf, mem, 0L), "vkBindBufferMemory(dump)");

            checkVk(VK10.vkResetFences(device, inFlightFence), "vkResetFences(dump)");
            checkVk(VK10.vkResetCommandBuffer(computeCmdBuf, 0), "vkResetCommandBuffer(dump)");
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkVk(VK10.vkBeginCommandBuffer(computeCmdBuf, begin), "vkBeginCommandBuffer(dump)");

            org.lwjgl.vulkan.VkBufferImageCopy.Buffer copy = org.lwjgl.vulkan.VkBufferImageCopy.calloc(1, stack);
            copy.get(0).imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            copy.get(0).imageExtent().set(w, h, 1);
            VK10.vkCmdCopyImageToBuffer(computeCmdBuf, finalOutImg.image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buf, copy);
            checkVk(VK10.vkEndCommandBuffer(computeCmdBuf), "vkEndCommandBuffer(dump)");

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(computeCmdBuf));
            checkVk(VK10.vkQueueSubmit(computeQueue, submit, inFlightFence), "vkQueueSubmit(dump)");
            checkVk(VK10.vkWaitForFences(device, inFlightFence, true, 1_000_000_000L), "vkWaitForFences(dump)");

            PointerBuffer pp = stack.mallocPointer(1);
            checkVk(VK10.vkMapMemory(device, mem, 0L, byteSize, 0, pp), "vkMapMemory(dump)");
            ByteBuffer mapped = MemoryUtil.memByteBuffer(pp.get(0), (int) byteSize);
            try {
                java.nio.file.Files.createDirectories(debugDumpDir);
                java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                for (int y = 0; y < h; y++) {
                    int rowBase = y * w * 4;
                    for (int x = 0; x < w; x++) {
                        int i = rowBase + x * 4;
                        int c0 = mapped.get(i) & 0xFF;
                        int g = mapped.get(i + 1) & 0xFF;
                        int c2 = mapped.get(i + 2) & 0xFF;
                        int r = swizzleBgra ? c2 : c0;
                        int b = swizzleBgra ? c0 : c2;
                        bi.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
                    }
                }
                javax.imageio.ImageIO.write(bi, "png", debugDumpDir.resolve("vulkan_6dof_out.png").toFile());
                log.info("[AsyncWarp][Phase2Test] Saved Vulkan 6DoF warped output to {}", debugDumpDir.resolve("vulkan_6dof_out.png"));
            } finally {
                VK10.vkUnmapMemory(device, mem);
            }
        } catch (Throwable t) {
            log.error("[AsyncWarp][Phase2Test] Failed dumping Vulkan finalOutImg", t);
        } finally {
            if (buf != 0L) VK10.vkDestroyBuffer(device, buf, null);
            if (mem != 0L) VK10.vkFreeMemory(device, mem, null);
        }
    }

    private static float maxAbsMatDiff(Matrix4f a, Matrix4f b) {
        float d = 0.0f;
        d = Math.max(d, Math.abs(a.m00() - b.m00()));
        d = Math.max(d, Math.abs(a.m01() - b.m01()));
        d = Math.max(d, Math.abs(a.m02() - b.m02()));
        d = Math.max(d, Math.abs(a.m03() - b.m03()));
        d = Math.max(d, Math.abs(a.m10() - b.m10()));
        d = Math.max(d, Math.abs(a.m11() - b.m11()));
        d = Math.max(d, Math.abs(a.m12() - b.m12()));
        d = Math.max(d, Math.abs(a.m13() - b.m13()));
        d = Math.max(d, Math.abs(a.m20() - b.m20()));
        d = Math.max(d, Math.abs(a.m21() - b.m21()));
        d = Math.max(d, Math.abs(a.m22() - b.m22()));
        d = Math.max(d, Math.abs(a.m23() - b.m23()));
        d = Math.max(d, Math.abs(a.m30() - b.m30()));
        d = Math.max(d, Math.abs(a.m31() - b.m31()));
        d = Math.max(d, Math.abs(a.m32() - b.m32()));
        d = Math.max(d, Math.abs(a.m33() - b.m33()));
        return d;
    }

    private static float wrapDegrees(float deg) {
        float r = deg % 360.0f;
        if (r >= 180.0f) r -= 360.0f;
        if (r < -180.0f) r += 360.0f;
        return r;
    }

    private static int divCeil(int a, int b) {
        return (a + b - 1) / b;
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
