package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.fpsgogogo.asyncwarp.benchmark.VramSnapshot;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.compat.IrisHandExtractor;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.input.MovementInputProbe;
import com.fpsgogogo.asyncwarp.input.RawInputMouseTracker;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import com.fpsgogogo.asyncwarp.vulkan.VulkanWarpRenderer;
import com.fpsgogogo.asyncwarp.win32.Win32OverlayWindow;
import com.fpsgogogo.asyncwarp.win32.Win32Util;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
//? if >=1.21 {
import net.minecraft.client.DeltaTracker;
//?} else {
/*import net.minecraft.client.Timer;
*///?}
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.ATIMeminfo;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.NVXGPUMemoryInfo;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Central coordinator bridging Minecraft's OpenGL RenderThread with the independent 165Hz Vulkan AsyncWarp thread.
 *
 * Phase 2 responsibilities:
 *  - Manages OverscanWorldTarget (worldW x worldH, RGBA8 + D32F/D32F_S8) and OverlayHudTarget (winW x winH, RGBA8+A)
 *  - Orchestrates split rendering inside GameRenderer: World (with symmetric Overscan) -> Hand (native overlay) -> 2D HUD (native overlay)
 *  - Maintains CameraTrajectoryTracker for lock-free 165Hz intra-tick 6DoF camera position interpolation
 *  - Enforces non-tick-blocking F9 artificial world FPS cap (exact 10/20/30 FPS world while ticks stay 20Hz)
 *  - Auto-reclaims Win32 WM_INPUT after Alt-Tab focus regain
 *  - Composites Overscan center crop + Overlay on demand for vanilla F2 screenshots
 */
public final class AsyncWarpController {
    private static final AsyncWarpController INSTANCE = new AsyncWarpController();
    private static final Logger LOG = AsyncWarpMod.LOGGER;

    // Fast static flags read by GlStateManagerMixin on hot path
    private static boolean capturingOverlayFlag = false;
    private static boolean overscanWorldActiveFlag = false;
    private static int activeWorldFboId = -1;
    private static int activeWorldW = 0;
    private static int activeWorldH = 0;
    private static int activeWinW = 0;
    private static int activeWinH = 0;
    private static boolean loggedViewportFix = false;

    private boolean initialized = false;
    private boolean initAttempted = false;
    private boolean shutDown = false;

    private Win32OverlayWindow overlayWindow;
    private RawInputMouseTracker rawInput;
    private FrameMailbox mailbox;
    private VulkanWarpRenderer vulkanRenderer;
    private final CameraTrajectoryTracker trajectoryTracker = new CameraTrajectoryTracker();
    private final MovementInputProbe movementProbe = new MovementInputProbe();

    // Split render targets (RenderThread only)
    private OverscanWorldTarget worldTarget;
    private OverlayHudTarget overlayTarget;
    private final IrisHandExtractor irisHandExtractor = new IrisHandExtractor();
    private final int[] scratchIrisDepths = new int[3];
    private int lastLevelRendererW = 0;
    private int lastLevelRendererH = 0;
    private boolean stickyStencilEnabled = false;

    // Per-frame split state (RenderThread only)
    private RenderTarget activeMainTargetOverride = null;
    private boolean overscanProjectionActive = false;
    private boolean splitActiveThisFrame = false;
    private boolean irisShaderActiveThisFrame = false;
    private boolean lastPublishedFrameWasSplit = false;
    private long currentWorldRenderStartNanos = 0L;
    private long lastVanillaSwapEndNanos = 0L;
    private int currentWinW = 0;
    private int currentWinH = 0;
    private int currentBaseWorldW = 0;
    private int currentBaseWorldH = 0;
    private int currentWorldW = 0;
    private int currentWorldH = 0;
    private int currentPadX = 0;
    private int currentPadY = 0;
    private int currentEffectiveScalePct = 100;
    private int currentOverscanPct = 0;
    private float currentScaleX = 1.0f;
    private float currentScaleY = 1.0f;
    private boolean currentWorldDepthMatchesSlot = true;

    public interface WorldFrameListener {
        void onAnyFrameCompleted(long endNanos, double worldRenderMs);
        void onWorldFrameCompleted(long endNanos, double worldRenderMs, boolean irisActive, int scalePct, int overscanPct);
    }

    public static final class PreviewCameraState {
        public static final PreviewCameraState INACTIVE = new PreviewCameraState(
                false, 0, 0.0f, 0.0f, 0L, 0.0, 0.0, 0, 0, 0.0);

        private static final int MODE_INACTIVE = 0;
        private static final int MODE_STATIONARY = 1;
        private static final int MODE_AUTO_PAN = 2;
        private static final int MODE_RMB_DRAG = 3;

        public final boolean active;
        private final int mode;
        private final float anchorYaw;
        private final float anchorPitch;
        private final long anchorNanos;
        private final double omegaRadPerSec;
        private final double amplitudeDeg;
        private final int anchorScreenX;
        private final int anchorScreenY;
        private final double degPerPhysPx;

        private PreviewCameraState(
                boolean active,
                int mode,
                float anchorYaw,
                float anchorPitch,
                long anchorNanos,
                double omegaRadPerSec,
                double amplitudeDeg,
                int anchorScreenX,
                int anchorScreenY,
                double degPerPhysPx
        ) {
            this.active = active;
            this.mode = mode;
            this.anchorYaw = anchorYaw;
            this.anchorPitch = Math.max(-90.0f, Math.min(90.0f, anchorPitch));
            this.anchorNanos = anchorNanos;
            this.omegaRadPerSec = omegaRadPerSec;
            this.amplitudeDeg = amplitudeDeg;
            this.anchorScreenX = anchorScreenX;
            this.anchorScreenY = anchorScreenY;
            this.degPerPhysPx = degPerPhysPx;
        }

        public static PreviewCameraState autoPan(
                float centerYaw, float centerPitch, long anchorNanos, double omegaRadPerSec, double amplitudeDeg) {
            return new PreviewCameraState(
                    true, MODE_AUTO_PAN, centerYaw, centerPitch, anchorNanos, omegaRadPerSec, amplitudeDeg, 0, 0, 0.0);
        }

        public static PreviewCameraState rmbDrag(
                int anchorScreenX, int anchorScreenY, float anchorYaw, float anchorPitch, double degPerPhysPx) {
            return new PreviewCameraState(
                    true, MODE_RMB_DRAG, anchorYaw, anchorPitch, 0L, 0.0, 0.0, anchorScreenX, anchorScreenY, degPerPhysPx);
        }

        public static PreviewCameraState stationary(float yaw, float pitch) {
            return new PreviewCameraState(
                    true, MODE_STATIONARY, yaw, pitch, 0L, 0.0, 0.0, 0, 0, 0.0);
        }

        public void sampleYawPitch(long sampleNanos, float[] outYawPitch, int[] scratchCursorXY) {
            if (!this.active || this.mode == MODE_INACTIVE) {
                outYawPitch[0] = this.anchorYaw;
                outYawPitch[1] = this.anchorPitch;
                return;
            }
            if (this.mode == MODE_AUTO_PAN) {
                double tSec = Math.max(0.0, (sampleNanos - this.anchorNanos) * 1.0e-9);
                outYawPitch[0] = (float) (this.anchorYaw + Math.sin(tSec * this.omegaRadPerSec) * this.amplitudeDeg);
                outYawPitch[1] = this.anchorPitch;
                return;
            }
            if (this.mode == MODE_RMB_DRAG && scratchCursorXY != null && Win32Util.getCursorPos(scratchCursorXY)) {
                double dx = scratchCursorXY[0] - this.anchorScreenX;
                double dy = scratchCursorXY[1] - this.anchorScreenY;
                outYawPitch[0] = (float) (this.anchorYaw + dx * this.degPerPhysPx);
                outYawPitch[1] = Math.max(-90.0f, Math.min(90.0f, (float) (this.anchorPitch + dy * this.degPerPhysPx)));
                return;
            }
            outYawPitch[0] = this.anchorYaw;
            outYawPitch[1] = this.anchorPitch;
        }
    }

    private volatile WorldFrameListener benchmarkFrameListener = null;
    private volatile boolean benchmarkVsyncMode = false;
    private volatile PreviewCameraState previewCameraState = PreviewCameraState.INACTIVE;
    private final float[] scratchPreviewYawPitch = new float[2];
    private final int[] scratchPreviewCursorXY = new int[2];

    // Captured per-frame world pose
    private long frameCounter = 0L;
    private FramePose pendingWorldPose = null;

    // Alt-Tab focus transition tracking
    private boolean wasWindowActive = true;

    // Non-tick-blocking F9 artificial world FPS cap & smooth uncapped ceiling state
    private long nextAllowedWorldRenderNanos = 0L;
    private long nextUncappedWorldRenderNanos = 0L;
    private int lastCapSetting = 0;
    private int lastEffectiveWorldCap = 0;
    private boolean worldRenderSkippedThisLoop = false;

    // World FPS telemetry
    private long worldFpsWindowStart = System.nanoTime();
    private long worldFpsFrames = 0L;
    private volatile double worldFps = 0.0;
    private long lastTelemetryLogNanos = System.nanoTime();
    private long lastMonitorCheckNanos = 0L;
    private int phase2SplitFramesExported = 0;
    private boolean phase2DumpedGlImages = false;
    private boolean phase2StopRequested = false;

    private final long[] scratchMcDxDy = new long[2];

    private AsyncWarpController() {
    }

    public static AsyncWarpController get() {
        return INSTANCE;
    }

    public static boolean isCapturingOverlay() {
        return capturingOverlayFlag;
    }

    public static boolean isOverscanWorldActive() {
        return overscanWorldActiveFlag;
    }

    public static int getActiveWorldFboId() {
        return activeWorldFboId;
    }

    public static int getActiveWorldW() {
        return activeWorldW;
    }

    public static int getActiveWorldH() {
        return activeWorldH;
    }

    public static int getActiveWinW() {
        return activeWinW;
    }

    public static int getActiveWinH() {
        return activeWinH;
    }

    private void setOverscanWorldActive(boolean active) {
        if (active && worldTarget != null && worldTarget.frameBufferId > 0
                && (currentWorldW != currentWinW || currentWorldH != currentWinH)) {
            activeWorldFboId = worldTarget.frameBufferId;
            activeWorldW = currentWorldW;
            activeWorldH = currentWorldH;
            activeWinW = currentWinW;
            activeWinH = currentWinH;
            overscanWorldActiveFlag = true;
        } else {
            overscanWorldActiveFlag = false;
            activeWorldFboId = -1;
        }
    }

    public static void logViewportGuardOnce(String source) {
        if (!loggedViewportFix) {
            loggedViewportFix = true;
            LOG.info("[AsyncWarp][ViewportGuard] Restored overscan viewport {}x{} (blocked native {}x{}) via {}",
                    activeWorldW, activeWorldH, activeWinW, activeWinH, source);
        }
    }

    /**
     * Safety guard for mods that bypass GlStateManager via raw GL30.glBindFramebuffer / GL11.glViewport
     * during LevelRenderer.renderLevel() (e.g., before particles, clouds, weather, or RenderLevelStageEvent).
     */
    public void ensureOverscanViewportIfWorldBound() {
        if (!overscanWorldActiveFlag || activeWorldFboId <= 0 || IrisCompat.isShadowPassActive()) return;
        if (GlStateManager.Viewport.x() == 0
                && GlStateManager.Viewport.y() == 0
                && GlStateManager.Viewport.width() == activeWorldW
                && GlStateManager.Viewport.height() == activeWorldH) {
            return;
        }
        int drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (drawFbo == activeWorldFboId
                || IrisCompat.isIrisFullResFramebuffer(drawFbo, activeWorldW, activeWorldH)) {
            logViewportGuardOnce(drawFbo == activeWorldFboId ? "LevelRendererStage" : "LevelRendererStage(Iris)");
            GlStateManager._viewport(0, 0, activeWorldW, activeWorldH);
        }
    }

    public RenderTarget getActiveMainTargetOverride() {
        return activeMainTargetOverride;
    }

    public boolean isOverscanProjectionActive() {
        return overscanProjectionActive;
    }

    public void applyOverscanToProjection(Matrix4f proj) {
        if (currentScaleX > 1.0001f || currentScaleY > 1.0001f) {
            proj.m00(proj.m00() / currentScaleX);
            proj.m11(proj.m11() / currentScaleY);
        }
    }

    public CameraTrajectoryTracker getTrajectoryTracker() {
        return trajectoryTracker;
    }

    public boolean isInitialized() {
        return initialized && !shutDown;
    }

    public boolean isInitAttempted() {
        return initAttempted;
    }

    public int getMonitorRefreshHz() {
        if (vulkanRenderer != null) {
            return vulkanRenderer.getMonitorRefreshHz();
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getWindow() != null) {
            return Math.max(30, mc.getWindow().getRefreshRate());
        }
        return 60;
    }

    public boolean isPresentWaitEnabled() {
        return vulkanRenderer != null && vulkanRenderer.isPresentWaitEnabled();
    }

    public String getActivePresentModeName() {
        return vulkanRenderer != null ? vulkanRenderer.getActivePresentModeName() : "N/A";
    }

    public int getCurrentWorldW() {
        return currentWorldW;
    }

    public int getCurrentWorldH() {
        return currentWorldH;
    }

    public double getWorldFps() {
        return worldFps;
    }

    public double getWarpFps() {
        return vulkanRenderer != null ? vulkanRenderer.getWarpFps() : 0.0;
    }

    public double getGpuWarpMs() {
        return vulkanRenderer != null ? vulkanRenderer.getEwmaGpuTimestampMs() : 0.0;
    }

    public int getCurrentEffectiveScalePct() {
        return currentEffectiveScalePct;
    }

    public int getCurrentOverscanPct() {
        return currentOverscanPct;
    }

    public void setBenchmarkFrameListener(WorldFrameListener listener) {
        this.benchmarkFrameListener = listener;
    }

    public void setBenchmarkVsyncMode(boolean active) {
        boolean prev = this.benchmarkVsyncMode;
        this.benchmarkVsyncMode = active;
        if (prev && !active) {
            long now = System.nanoTime();
            this.nextAllowedWorldRenderNanos = now;
            this.nextUncappedWorldRenderNanos = now;
        }
    }

    public boolean isBenchmarkVsyncMode() {
        return benchmarkVsyncMode;
    }

    public boolean isBenchmarkActive() {
        return this.benchmarkFrameListener != null;
    }

    public void setPreviewZoom(float zoom) {
        if (vulkanRenderer != null) {
            vulkanRenderer.setPreviewZoom(zoom);
        }
    }

    public void setPreviewCameraState(PreviewCameraState state) {
        PreviewCameraState next = state != null ? state : PreviewCameraState.INACTIVE;
        this.previewCameraState = next;
        if (vulkanRenderer != null) {
            vulkanRenderer.setPreviewCameraState(next);
        }
    }

    public PreviewCameraState getPreviewCameraState() {
        return this.previewCameraState;
    }

    public void setBenchmarkSimulate6DoF(boolean active) {
        if (vulkanRenderer != null) {
            vulkanRenderer.setBenchmarkSimulate6DoF(active);
        }
    }

    public long getVulkanMissedVBlanks() {
        return vulkanRenderer != null ? vulkanRenderer.getMissedVBlanks() : 0L;
    }

    public long getVulkanTotalWarpedFrames() {
        return vulkanRenderer != null ? vulkanRenderer.getTotalWarpedFrames() : 0L;
    }

    /**
     * Queries GPU VRAM usage and budget with 3-tier fallback:
     *  1) Vulkan VK_EXT_memory_budget (preferred, covers GL + Iris + Mailbox + Vulkan)
     *  2) OpenGL GL_NVX_gpu_memory_info (NVIDIA)
     *  3) OpenGL GL_ATI_meminfo (AMD)
     *  4) Theoretical estimate with Vulkan device-local heap total
     */
    public VramSnapshot queryVramSnapshotOnRenderThread() {
        if (vulkanRenderer != null) {
            VramSnapshot vkSnap = vulkanRenderer.queryVulkanVramSnapshot();
            if (vkSnap != null && vkSnap.isMeasured()) {
                return vkSnap;
            }
        }
        double vkTotalMb = vulkanRenderer != null ? vulkanRenderer.getTotalDeviceLocalVramMb() : 0.0;
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps.GL_NVX_gpu_memory_info) {
                int totalKb = GL11.glGetInteger(NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_TOTAL_AVAILABLE_MEMORY_NVX);
                int availKb = GL11.glGetInteger(NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX);
                if (totalKb > 0 && availKb >= 0 && availKb <= totalKb) {
                    double totalMb = totalKb / 1024.0;
                    double usedMb = (totalKb - availKb) / 1024.0;
                    return new VramSnapshot(totalMb, totalMb * 0.90, usedMb, VramSnapshot.Source.GL_NVX_GPU_MEMORY_INFO);
                }
            }
            if (caps.GL_ATI_meminfo && vkTotalMb > 1.0) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var buf = stack.mallocInt(4);
                    GL11.glGetIntegerv(ATIMeminfo.GL_TEXTURE_FREE_MEMORY_ATI, buf);
                    int freeKb = buf.get(0);
                    if (freeKb >= 0) {
                        double freeMb = freeKb / 1024.0;
                        double usedMb = Math.max(0.0, vkTotalMb - freeMb);
                        return new VramSnapshot(vkTotalMb, vkTotalMb * 0.90, usedMb, VramSnapshot.Source.GL_ATI_MEMINFO);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        double estUsed = LatencyTelemetry.get().getVramEstimateMb();
        return new VramSnapshot(vkTotalMb, vkTotalMb * 0.85, estUsed, VramSnapshot.Source.ESTIMATE);
    }

    public int getCurrentBaseWorldW() {
        return currentBaseWorldW > 0 ? currentBaseWorldW : currentWinW;
    }

    public int getCurrentBaseWorldH() {
        return currentBaseWorldH > 0 ? currentBaseWorldH : currentWinH;
    }

    public String getGpuShortName() {
        if (vulkanRenderer == null) return "GPU";
        String n = vulkanRenderer.getDeviceName();
        if (n == null) return "GPU";
        n = n.replace("NVIDIA ", "").replace("GeForce ", "").replace("AMD ", "").replace("Radeon ", "");
        return n.trim();
    }

    public void onVanillaGlSwapCompleted(long swapStartNs, long swapEndNs) {
        double periodMs = lastVanillaSwapEndNanos > 0L
                ? (swapEndNs - lastVanillaSwapEndNanos) / 1_000_000.0
                : 16.6;
        lastVanillaSwapEndNanos = swapEndNs;
        long frameStart = currentWorldRenderStartNanos > 0L ? currentWorldRenderStartNanos : swapStartNs;
        LatencyTelemetry.get().recordVanillaGlFrame(frameStart, swapStartNs, swapEndNs, periodMs);
    }

    /**
     * Lazily initializes Win32 overlay, Raw Input listener, Vulkan 165Hz thread, and 5-slot zero-copy mailbox.
     */
    public void ensureInitializedOnRenderThread(Minecraft mc) {
        if (initialized || initAttempted || shutDown) return;
        Window win = mc.getWindow();
        if (win == null || win.getWindow() == 0L) return;

        int fbW = win.getWidth();
        int fbH = win.getHeight();
        if (fbW <= 0 || fbH <= 0) return;

        initAttempted = true;
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (!caps.GL_EXT_memory_object || !caps.GL_EXT_memory_object_win32
                    || !caps.GL_EXT_semaphore || !caps.GL_EXT_semaphore_win32) {
                LOG.error("[AsyncWarp] Required OpenGL external memory/semaphore Win32 extensions are unavailable! Disabling AsyncWarp.");
                AsyncWarpConfig.get().setEnabled(false);
                return;
            }

            byte[] glUuid = queryGlDeviceUuid();
            int refreshHz = Math.max(30, win.getRefreshRate());
            Path gameDir = mc.gameDirectory.toPath();

            overlayWindow = new Win32OverlayWindow(win.getWindow(), fbW, fbH, LOG);
            rawInput = new RawInputMouseTracker(LOG);
            rawInput.start();
            mailbox = new FrameMailbox(LOG);
            trajectoryTracker.setMovementProbe(movementProbe);
            movementProbe.syncBindingsFromMinecraft(mc);

            vulkanRenderer = new VulkanWarpRenderer(
                    overlayWindow.getHInstance(),
                    overlayWindow.getHwnd(),
                    glUuid,
                    refreshHz,
                    mailbox,
                    rawInput,
                    trajectoryTracker,
                    gameDir,
                    LOG
            );
            vulkanRenderer.setMovementProbe(movementProbe);
            if (!vulkanRenderer.startAndAwaitDevice()) {
                LOG.error("[AsyncWarp] VulkanWarpRenderer failed to start; cleaning up and falling back to vanilla GL.");
                shutdownOnRenderThread();
                AsyncWarpConfig.get().setEnabled(false);
                return;
            }

            boolean initialShaders = IrisCompat.isShaderPackInUse();
            int scalePct = AsyncWarpConfig.get().getEffectiveWorldRenderScalePercent(initialShaders);
            int initialOverscan = AsyncWarpConfig.get().getEffectiveOverscanPercent(initialShaders);
            int[] dims = computeWorldDims(fbW, fbH, initialOverscan, scalePct);
            boolean stencil = resolveStencilEnabled(mc);
            mailbox.recreateOnRenderThread(
                    vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(),
                    dims[0], dims[1], fbW, fbH, stencil);
            vulkanRenderer.setOnPrimaryMonitor(isWindowOnPrimaryMonitor(win.getWindow()));
            vulkanRenderer.setPreviewCameraState(this.previewCameraState);
            initialized = true;
            LOG.info("[AsyncWarp] Phase 2 pipeline ONLINE! GPU='{}', Win={}x{}, Scale={}%, Overscan=+{}% ({}x{}) @{}Hz | Settings Menu: F8 (configurable in Controls)",
                    vulkanRenderer.getDeviceName(), fbW, fbH, scalePct,
                    initialOverscan, dims[0], dims[1], refreshHz);
        } catch (Throwable t) {
            LOG.error("[AsyncWarp] Initialization exception; falling back to vanilla GL.", t);
            shutdownOnRenderThread();
            AsyncWarpConfig.get().setEnabled(false);
        }
    }

    // -------------------------------------------------------------------------
    // Client Tick & Non-Tick-Blocking World Render Gate
    // -------------------------------------------------------------------------

    public void onTimerAdvanced(long timeMs, long nowNanos, int ticks) {
        trajectoryTracker.onTimerAdvanced(timeMs, nowNanos, ticks);
    }

    public void onClientTickPost(Minecraft mc) {
        movementProbe.syncBindingsFromMinecraft(mc);
        trajectoryTracker.onClientTick(mc);
    }

    //? if >=1.21 {
    public void onPostClientTicks(Minecraft mc, DeltaTracker timer) {
    //?} else {
    /*public void onPostClientTicks(Minecraft mc, Timer timer) {
    *///?}
        trajectoryTracker.syncPhase(mc, timer);
    }

    /**
     * Decides whether Minecraft should run GameRenderer.render() on this runTick iteration.
     *
     * Three cooperative gates keep OpenGL from flooding the GPU when glfwSwapBuffers() is bypassed,
     * without quantizing native world FPS to integer VBlank multiples:
     *   Gate 1 (In-Flight GPU Cap, gameplay & menus): max 2 uncompleted GL exports in flight (<150ms watchdog),
     *          preserving 1-frame CPU/GPU pipeline overlap.
     *   Gate 2 (F9 Artificial World Cap): exact deadline-based 10/20/30 FPS cap during in-world gameplay.
     *   Gate 3 (Smooth Uncapped Refresh Ceiling): when worldPreWarpAlign=true, smoothly caps GL to the
     *          display/warp refresh rate (e.g. 165Hz) on ultra-light scenes while adding 0ms wait whenever
     *          native world FPS is below refresh rate (no 120->80 FPS VBlank step-drop).
     */
    public boolean beginWorldRenderGate(Minecraft mc, boolean renderLevel) {
        worldRenderSkippedThisLoop = false;
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        long now = System.nanoTime();
        boolean warpActive = cfg.isEnabled() && isPresentingActive() && mailbox != null;

        // Gate 1: Strict in-flight GL->VK cap (only while Vulkan overlay is actively presenting;
        // Vulkan's sleep-loop polls watcher fences every ~0.5ms so light frames release immediately on GPU completion)
        if (warpActive && mailbox.getInFlightCount() >= 1 && (now - mailbox.getLastExportedNanos()) < 150_000_000L) {
            worldRenderSkippedThisLoop = true;
            return false;
        }

        // Gate 2: Non-tick-blocking world FPS cap (bypassed during benchmark so test caps don't distort results):
        //  - F9 artificial world cap applies during in-world gameplay BOTH when AsyncWarp is ON and OFF (F8),
        //    so A/B comparisons at 10/20/30 FPS work cleanly without starving 20Hz ticks or GLFW input.
        //  - Vanilla Video Settings Max Framerate (< 260) is also enforced here when AsyncWarp is ON
        //    instead of letting RenderSystem.limitDisplayFPS() block the main thread and cause movement stutter!
        if (!this.benchmarkVsyncMode) {
            int f9Cap = cfg.getArtificialWorldFpsCap();
            boolean f9Applies = f9Cap > 0
                    && renderLevel
                    && mc.level != null
                    && mc.screen == null
                    && mc.getOverlay() == null;
            int vanillaCap = 0;
            if (warpActive) {
                int vanillaLimit = (mc.level != null || (mc.screen == null && mc.getOverlay() == null))
                        ? mc.getWindow().getFramerateLimit()
                        : 60;
                if (vanillaLimit > 0 && vanillaLimit < 260) {
                    vanillaCap = vanillaLimit;
                }
            }
            int effectiveCap = 0;
            if (f9Applies && vanillaCap > 0) {
                effectiveCap = Math.min(f9Cap, vanillaCap);
            } else if (f9Applies) {
                effectiveCap = f9Cap;
            } else if (vanillaCap > 0) {
                effectiveCap = vanillaCap;
            }
            lastEffectiveWorldCap = effectiveCap;

            if (effectiveCap != lastCapSetting) {
                lastCapSetting = effectiveCap;
                nextAllowedWorldRenderNanos = now;
                nextUncappedWorldRenderNanos = now;
            }

            if (effectiveCap > 0) {
                long periodNs = Math.round(1_000_000_000.0 / effectiveCap);
                if (now < nextAllowedWorldRenderNanos) {
                    worldRenderSkippedThisLoop = true;
                    return false;
                }
                // Deadline-based advancement prevents drift (exact 10 / 20 / 30 / 60 / etc. FPS!)
                nextAllowedWorldRenderNanos = Math.max(now + periodNs / 4, nextAllowedWorldRenderNanos + periodNs);
                if (nextAllowedWorldRenderNanos - now > periodNs * 2L) {
                    nextAllowedWorldRenderNanos = now + periodNs;
                }
                return true;
            }
        }

        if (!warpActive) {
            nextAllowedWorldRenderNanos = now;
            nextUncappedWorldRenderNanos = now;
            return true;
        }

        // Yield Vulkan's ~0.2ms critical vkQueueSubmit window to prevent GL/VK submission collision
        // (always active during benchmark VSync mode even if user had worldPreWarpAlign=false)
        if ((cfg.isWorldPreWarpAlign() || this.benchmarkVsyncMode)
                && vulkanRenderer != null
                && vulkanRenderer.isWarpSubmitBusy()
                && (now - mailbox.getLastExportedNanos()) < 150_000_000L) {
            worldRenderSkippedThisLoop = true;
            return false;
        }

        // Gate 3: Smooth non-quantized refresh-rate ceiling (avoids 300+ wasted GL FPS on light scenes / menus
        // without locking <refreshHz gameplay frames to VBlank integer multiples).
        // During benchmark VSync mode, force-enable Gate 3 at exact monitorHz so results match real VSync gameplay!
        boolean applyRefreshCeiling = this.benchmarkVsyncMode
                || (cfg.isWorldPreWarpAlign() && cfg.getTargetWarpFps() != AsyncWarpConfig.TARGET_FPS_1TO1_SYNC);
        if (applyRefreshCeiling) {
            int maxWorldFps;
            if (this.benchmarkVsyncMode) {
                maxWorldFps = vulkanRenderer != null
                        ? vulkanRenderer.getMonitorRefreshHz()
                        : Math.max(60, mc.getWindow().getRefreshRate());
            } else {
                int targetWarp = cfg.getTargetWarpFps();
                maxWorldFps = (targetWarp > 0)
                        ? targetWarp
                        : (vulkanRenderer != null ? vulkanRenderer.getMonitorRefreshHz() : Math.max(60, mc.getWindow().getRefreshRate()));
            }
            long periodNs = Math.round(1_000_000_000.0 / Math.max(30, maxWorldFps));
            if (now < nextUncappedWorldRenderNanos) {
                worldRenderSkippedThisLoop = true;
                return false;
            }
            if (now - nextUncappedWorldRenderNanos > periodNs) {
                nextUncappedWorldRenderNanos = now + periodNs;
            } else {
                nextUncappedWorldRenderNanos += periodNs;
            }
        }
        return true;
    }

    public void resetSkippedLoopFlag() {
        worldRenderSkippedThisLoop = false;
    }

    public boolean wasWorldRenderSkippedThisLoop() {
        return worldRenderSkippedThisLoop;
    }

    /**
     * Bypasses Minecraft's blocking RenderSystem.limitDisplayFPS() sleep whenever the loop was skipped
     * OR while AsyncWarp is actively presenting (where Video Settings FPS limit is enforced non-blocking
     * in beginWorldRenderGate so 20Hz ticks and GLFW input never stall).
     */
    public boolean shouldBypassBlockingVanillaFpsLimiter() {
        return worldRenderSkippedThisLoop
                || (AsyncWarpConfig.get().isEnabled() && isPresentingActive() && mailbox != null);
    }

    public long getSkippedLoopParkNanos() {
        if (lastEffectiveWorldCap > 0) {
            return lastEffectiveWorldCap >= 60 ? 500_000L : 1_000_000L;
        }
        return 300_000L;
    }

    // -------------------------------------------------------------------------
    // Split Overscan World + Native Hand/HUD Pipeline Hooks (GameRendererMixin)
    // -------------------------------------------------------------------------

    public void onBeforeRenderLevel(Minecraft mc, boolean hasActivePostEffect) {
        currentWorldRenderStartNanos = System.nanoTime();
        splitActiveThisFrame = false;
        irisShaderActiveThisFrame = IrisCompat.isShaderPackInUse();
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
        capturingOverlayFlag = false;
        setOverscanWorldActive(false);

        PreviewCameraState pv = this.previewCameraState;
        if (pv.active) {
            if (mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpBenchmarkScreen && mc.player != null) {
                pv.sampleYawPitch(System.nanoTime(), scratchPreviewYawPitch, scratchPreviewCursorXY);
                float yaw = scratchPreviewYawPitch[0];
                float pitch = scratchPreviewYawPitch[1];
                mc.player.setYRot(yaw);
                mc.player.yRotO = yaw;
                mc.player.setXRot(pitch);
                mc.player.xRotO = pitch;
                mc.player.yHeadRot = yaw;
                mc.player.yHeadRotO = yaw;
            } else {
                setPreviewCameraState(PreviewCameraState.INACTIVE);
            }
        }

        if (!initialized || shutDown) return;
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Window win = mc.getWindow();
        int winW = win.getWidth();
        int winH = win.getHeight();

        // CRITICAL: Always restore LevelRenderer's internal targets (entityTarget / transparencyChain)
        // back to native window size when AsyncWarp is toggled OFF (F8) or not eligible!
        // Otherwise LevelRenderer's entityTarget.clear() resets glViewport to overscan dims mid-frame,
        // shifting entities (e.g. salmon) and translucent water up/right by the overscan scale!
        if (!cfg.isEnabled() || !vulkanRenderer.isReady()) {
            ensureLevelRendererSize(mc, winW, winH);
            return;
        }

        // Only use split Overscan + Overlay during active first-person in-world gameplay with no GUI screen/overlay
        // (allow AsyncWarpSettingsScreen and AsyncWarpBenchmarkScreen so render scale, upscale mode, RCAS sharpening, and overscan preview live!)
        boolean settingsPreview = mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpSettingsScreen
                || mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpBenchmarkScreen;
        boolean eligible = mc.level != null
                && (mc.screen == null || settingsPreview)
                && mc.getOverlay() == null
                && cfg.isSeparateHandHud()
                && !mc.options.getCameraType().isMirrored()
                && mc.options.getCameraType().isFirstPerson()
                && !hasActivePostEffect
                && !Minecraft.useShaderTransparency();
        if (!eligible) {
            ensureLevelRendererSize(mc, winW, winH);
            return;
        }

        if (winW <= 0 || winH <= 0) return;

        int overscanPct = cfg.getEffectiveOverscanPercent(irisShaderActiveThisFrame);
        int effectiveScalePct = cfg.getEffectiveWorldRenderScalePercent(irisShaderActiveThisFrame);
        int[] dims = computeWorldDims(winW, winH, overscanPct, effectiveScalePct);
        int worldW = dims[0];
        int worldH = dims[1];
        int padX = dims[2];
        int padY = dims[3];
        int baseW = dims[4];
        int baseH = dims[5];

        boolean stencil = resolveStencilEnabled(mc);
        try {
            ensureSplitTargets(worldW, worldH, winW, winH, stencil);
            if (overscanPct > 0 && LatencyTelemetry.get().isOverscanAutoDowngraded()) {
                LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");
            }
        } catch (RuntimeException oom) {
            if (overscanPct > 0) {
                LOG.warn("[AsyncWarp] Overscan {}x{} allocation failed ({}); auto-downgrading Overscan to 0%!",
                        worldW, worldH, oom.getMessage());
                if (irisShaderActiveThisFrame && cfg.hasSeparateShaderOverscan()) {
                    cfg.setShaderOverscanPercent(0);
                } else {
                    cfg.setOverscanPercent(0);
                }
                cfg.notifyExternalChange();
                if (!isBenchmarkActive()) {
                    cfg.saveAsyncSafe();
                }
                LatencyTelemetry.get().setOverscanAutoDowngraded(true, "VRAM OOM");
                overscanPct = 0;
                worldW = baseW;
                worldH = baseH;
                padX = 0;
                padY = 0;
                ensureSplitTargets(worldW, worldH, winW, winH, stencil);
            } else {
                throw oom;
            }
        }
        ensureLevelRendererSize(mc, worldW, worldH);

        currentWinW = winW;
        currentWinH = winH;
        currentBaseWorldW = baseW;
        currentBaseWorldH = baseH;
        currentWorldW = worldW;
        currentWorldH = worldH;
        currentPadX = padX;
        currentPadY = padY;
        currentEffectiveScalePct = effectiveScalePct;
        currentOverscanPct = overscanPct;
        currentScaleX = (float) worldW / (float) baseW;
        currentScaleY = (float) worldH / (float) baseH;
        currentWorldDepthMatchesSlot = true;

        // Clear world target (color + depth=1.0) and overlay target (transparent 0,0,0,0 + depth=1.0)
        overlayTarget.clearTransparent();
        worldTarget.clear(Minecraft.ON_OSX);

        activeMainTargetOverride = worldTarget;
        overscanProjectionActive = (overscanPct > 0);
        splitActiveThisFrame = true;
        // Activate viewport guard whenever world dims differ from native window dims (covers overscan > 0 AND scale < 100% with overscan == 0!)
        setOverscanWorldActive(worldW != winW || worldH != winH);

        worldTarget.bindWrite(true);
    }

    /**
     * Called by GameRendererMixin right before LevelRenderer.renderLevel() executes.
     * Combines projectionMatrix and frustumMatrix (after Iris MixinModelViewBobbing moves bobHurt/bobView/confusion
     * from projectionMatrix into frustumMatrix) into effectiveWorldProj = P * (MV * R(q)), then computes the
     * exact single-source-of-truth bobView(t_src) matrix so invWorldProj cleanly un-bobs both Vanilla and Iris!
     */
    //? if >=1.21 {
    public void onWorldCameraCaptured(
            Minecraft mc,
            Camera camera,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            float farPlane,
            double capturedFovDeg,
            float capturedFovMod) {
        onWorldCameraCaptured(mc, camera, camera.getPartialTickTime(), camera.getRoll(), frustumMatrix, projectionMatrix, farPlane, capturedFovDeg, capturedFovMod);
    }
    //?}

    public void onWorldCameraCaptured(
            Minecraft mc,
            Camera camera,
            float pt,
            float rollDeg,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            float farPlane,
            double capturedFovDeg,
            float capturedFovMod) {
        if (!initialized) return;

        trajectoryTracker.anchorToRenderedCamera(mc, camera, pt);

        boolean previewWarp = this.previewCameraState.active
                && (mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpBenchmarkScreen);
        boolean eligible = mc.level != null
                && (mc.screen == null || previewWarp)
                && mc.getOverlay() == null
                && (mc.mouseHandler.isMouseGrabbed() || previewWarp)
                && mc.isWindowActive()
                && !camera.isDetached();

        Window win = mc.getWindow();
        int winW = win.getWidth();
        int winH = win.getHeight();
        int wW = splitActiveThisFrame ? currentWorldW : winW;
        int wH = splitActiveThisFrame ? currentWorldH : winH;
        int bW = splitActiveThisFrame ? currentBaseWorldW : winW;
        int bH = splitActiveThisFrame ? currentBaseWorldH : winH;
        int pX = splitActiveThisFrame ? currentPadX : 0;
        int pY = splitActiveThisFrame ? currentPadY : 0;

        // Capture exact Z-unprojection coefficients before multiplying viewPostEffects
        float projM22 = projectionMatrix.m22();
        float projM32 = projectionMatrix.m32();

        // Do not mutate caller's frustumMatrix or projectionMatrix!
        // In MC 1.21+, Camera#rotation() uses OpenGL -Z forward: rotationYXZ(PI - yaw, -pitch, -roll).
        // In MC 1.20.1, Camera#rotation() uses +Z forward: rotationYXZ(-yaw, +pitch, 0) (180° Y-flipped!),
        // and Forge's ComputeCameraAngles event updates yaw/pitch/roll without updating Camera#rotation().
        // Build the canonical -Z-forward quaternion on <1.21 so both viewPostEffects and FramePose match 1.21+!
        //? if >=1.21 {
        org.joml.Quaternionf camRot = camera.rotation();
        //?} else {
        /*org.joml.Quaternionf camRot = FramePose.buildMcCameraQuaternion(
                camera.getYRot(), camera.getXRot(), rollDeg, new org.joml.Quaternionf());
        *///?}
        Matrix4f viewPostEffects = new Matrix4f(frustumMatrix).rotate(camRot);
        Matrix4f effectiveWorldProj = new Matrix4f(projectionMatrix).mul(viewPostEffects);

        boolean noSpinning = (mc.player == null || mc.player.spinningEffectIntensity <= 1e-4f);
        boolean bobEligible = noSpinning
                && mc.options.bobView().get()
                && !camera.isDetached()
                && (camera.getEntity() instanceof net.minecraft.world.entity.player.Player);
        Matrix4f capturedBobMat = new Matrix4f().identity();
        if (bobEligible) {
            net.minecraft.world.entity.player.Player pl = (net.minecraft.world.entity.player.Player) camera.getEntity();
            CameraTrajectoryTracker.buildBobViewMatrix(
                    pl.walkDistO, pl.walkDist, pl.oBob, pl.bob, pt, pt, capturedBobMat);
        }
        boolean fovEligible = noSpinning
                && !camera.isDetached()
                && Double.isFinite(capturedFovDeg) && capturedFovDeg > 5.0 && capturedFovDeg < 170.0
                && Float.isFinite(capturedFovMod) && capturedFovMod > 0.05f;

        this.pendingWorldPose = new FramePose(
                frameCounter + 1,
                currentWorldRenderStartNanos,
                System.nanoTime(),
                trajectoryTracker.getContinuityEpoch(),
                eligible,
                splitActiveThisFrame && AsyncWarpConfig.get().isSeparateHandHud(),
                camera.getYRot(),
                camera.getXRot(),
                rollDeg,
                camera.getPosition().x,
                camera.getPosition().y,
                camera.getPosition().z,
                camRot,
                winW, winH,
                bW, bH,
                wW, wH,
                pX, pY,
                0.05f,
                farPlane,
                projM22,
                projM32,
                effectiveWorldProj,
                bobEligible,
                capturedBobMat,
                fovEligible,
                capturedFovDeg,
                capturedFovMod,
                rawInput.getMcTotalDx(),
                rawInput.getMcTotalDy()
        );
        this.pendingWorldPose.irisShaderActive = this.irisShaderActiveThisFrame;
        this.pendingWorldPose.isPreviewWarp = previewWarp;
    }

    /**
     * Called BEFORE RenderSystem.clear(256) and renderItemInHand() inside renderLevel().
     * Switches render target to native-res transparent OverlayHudTarget so world depth is preserved untouched
     * and the first-person hand renders cleanly at native FOV & resolution without warping.
     */
    public void onBeforeRenderHand(Minecraft mc) {
        if (!splitActiveThisFrame) return;
        overscanProjectionActive = false;
        setOverscanWorldActive(false);
        if (AsyncWarpConfig.get().isSeparateHandHud() && overlayTarget != null) {
            activeMainTargetOverride = overlayTarget;
            overlayTarget.bindWrite(true);
            beginOverlayBlendCapture();
        }
    }

    public void onAfterRenderHand(Minecraft mc) {
        if (!splitActiveThisFrame) return;
        endOverlayBlendCapture();
        if (worldTarget != null) {
            activeMainTargetOverride = worldTarget;
            setOverscanWorldActive(currentWorldW != currentWinW || currentWorldH != currentWinH);
            worldTarget.bindWrite(true);
        }
    }

    /**
     * Called in GameRenderer.render() right after world rendering + entity outlines + post effects finish,
     * immediately before 2D HUD / GUI rendering starts.
     */
    public void onBeforeGuiRender(Minecraft mc) {
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
        setOverscanWorldActive(false);
        if (currentWorldRenderStartNanos > 0L) {
            LatencyTelemetry.get().recordWorldRenderSpan(
                    currentWorldRenderStartNanos, System.nanoTime(), irisShaderActiveThisFrame);
        }
        if (!splitActiveThisFrame) return;

        // Under Iris shaders, the first-person hand was rendered & shaded inside Iris's pipeline into worldTarget.
        // Extract the exact shaded hand pixels into overlayTarget via depthtex0/1/2 diff and stamp 0.0 depth
        // hole sentinels into worldTarget depth so 6DoF fills behind the hand cleanly with ZERO ghosting!
        if (AsyncWarpConfig.get().isSeparateHandHud()
                && irisShaderActiveThisFrame
                && worldTarget != null
                && overlayTarget != null) {
            if (IrisCompat.queryActiveDepthTextures(currentWorldW, currentWorldH, scratchIrisDepths)) {
                boolean extracted = irisHandExtractor.extractShadedHandAndMaskWorldDepth(
                        worldTarget.frameBufferId,
                        worldTarget.getColorTextureId(),
                        currentWorldW,
                        currentWorldH,
                        currentBaseWorldW,
                        currentBaseWorldH,
                        scratchIrisDepths[0],
                        scratchIrisDepths[1],
                        scratchIrisDepths[2],
                        overlayTarget.frameBufferId,
                        overlayTarget.getColorTextureId(),
                        currentWinW,
                        currentWinH,
                        currentPadX,
                        currentPadY
                );
                if (extracted && pendingWorldPose != null) {
                    pendingWorldPose.hasMaskedHandInWorld = true;
                }
            }
        }

        if (AsyncWarpConfig.get().isSeparateHandHud() && overlayTarget != null) {
            activeMainTargetOverride = overlayTarget;
            overlayTarget.bindWrite(true);
            beginOverlayBlendCapture();
        }
    }

    public void onAfterGameRendererRender() {
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
        setOverscanWorldActive(false);
        // Note: keep capturingOverlayFlag active if fpsPie renders right after GameRenderer.render() in runTick;
        // it is cleanly ended at the start of onEndOfFrame().
    }

    private void beginOverlayBlendCapture() {
        capturingOverlayFlag = true;
        // Force initial premultiplied-alpha-preserving blend state in case defaultBlendFunc was already cached
        GlStateManager._blendFuncSeparate(
                GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA
        );
    }

    private void endOverlayBlendCapture() {
        if (capturingOverlayFlag) {
            capturingOverlayFlag = false;
            RenderSystem.defaultBlendFunc();
        }
    }

    // -------------------------------------------------------------------------
    // Raw Input Mouse Bridge
    // -------------------------------------------------------------------------

    public boolean isRawMouseClaimed() {
        return initialized && !shutDown && rawInput != null && rawInput.isClaimed();
    }

    public long[] drainRawMouseForMc() {
        rawInput.drainForMinecraft(scratchMcDxDy);
        return scratchMcDxDy;
    }

    public void onMouseGrabChanged(boolean grabbed) {
        if (rawInput == null) return;
        if (grabbed) {
            rawInput.reclaimAfterGrab();
        } else {
            rawInput.updateState(false, 0.5, false, false, false);
        }
    }

    // -------------------------------------------------------------------------
    // End-of-Frame Export & Telemetry
    // -------------------------------------------------------------------------

    public void onEndOfFrame(Minecraft mc, RenderTarget mainTarget) {
        endOverlayBlendCapture();
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
        setOverscanWorldActive(false);

        if (shutDown) return;
        //? if >=1.21 {
        boolean gameLoadFinished = mc.isGameLoadFinished();
        //?} else {
        /*boolean gameLoadFinished = mc.getOverlay() == null;
        *///?}
        if (!initialized && !initAttempted && gameLoadFinished) {
            ensureInitializedOnRenderThread(mc);
        }
        if (!initialized) return;

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Window win = mc.getWindow();
        int fbW = win.getWidth();
        int fbH = win.getHeight();

        // Detect Alt-Tab window focus regain -> reclaim WM_INPUT in case GLFW took it back on focus
        boolean isActive = mc.isWindowActive();
        if (isActive && !wasWindowActive) {
            movementProbe.resetState();
            if (mc.mouseHandler.isMouseGrabbed() && cfg.isEnabled()) {
                rawInput.reclaimAfterGrab();
                trajectoryTracker.bumpContinuityEpoch();
            }
        }
        wasWindowActive = isActive;

        // Update Raw Input tracking state
        boolean warpTracking = cfg.isEnabled()
                && mc.level != null
                && mc.screen == null
                && mc.getOverlay() == null
                && mc.mouseHandler.isMouseGrabbed()
                && isActive
                && !mc.gameRenderer.getMainCamera().isDetached();
        boolean scoping = mc.player != null && mc.options.getCameraType().isFirstPerson() && mc.player.isScoping();
        boolean justReleased = rawInput.updateState(
                warpTracking,
                mc.options.sensitivity().get(),
                mc.options.invertYMouse().get(),
                scoping,
                mc.options.smoothCamera
        );
        if (justReleased && mc.mouseHandler.isMouseGrabbed()) {
            // RawInputMouseTracker synchronously completed RIDEV_REMOVE.
            // Toggle GLFW_RAW_MOUSE_MOTION FALSE->TRUE so GLFW bypasses its cached boolean and re-claims WM_INPUT!
            long winPtr = win.getWindow();
            if (mc.options.rawMouseInput().get() && GLFW.glfwRawMouseMotionSupported()) {
                GLFW.glfwSetInputMode(winPtr, GLFW.GLFW_RAW_MOUSE_MOTION, GLFW.GLFW_FALSE);
                GLFW.glfwSetInputMode(winPtr, GLFW.GLFW_RAW_MOUSE_MOTION, GLFW.GLFW_TRUE);
            } else {
                win.updateRawMouseInput(false);
            }
            mc.mouseHandler.setIgnoreFirstMove();
        }

        // Track actual rendered world FPS
        frameCounter++;
        worldFpsFrames++;
        long now = System.nanoTime();
        WorldFrameListener anyListener = this.benchmarkFrameListener;
        if (anyListener != null && mc.level != null) {
            anyListener.onAnyFrameCompleted(now, LatencyTelemetry.get().getWorldRenderDurationMs());
        }
        if (now - worldFpsWindowStart >= 1_000_000_000L) {
            worldFps = worldFpsFrames / ((now - worldFpsWindowStart) / 1_000_000_000.0);
            worldFpsFrames = 0L;
            worldFpsWindowStart = now;
        }

        boolean settingsPreview = mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpSettingsScreen
                || mc.screen instanceof com.fpsgogogo.asyncwarp.ui.AsyncWarpBenchmarkScreen;
        boolean phase1SmokeTest = Boolean.getBoolean("asyncwarp.phase1SmokeTest");
        // Hide the Vulkan child HWND on menus and non-preview GUIs (chat, inventory, search boxes, etc.)
        // so Windows native IME candidate windows / IMBlocker / ModernUI render over GLFW without being occluded.
        boolean hideOverlayForUi = !phase1SmokeTest
                && (mc.level == null || (mc.screen != null && !settingsPreview));

        if (!cfg.isEnabled() || fbW <= 0 || fbH <= 0 || !vulkanRenderer.isReady() || hideOverlayForUi) {
            ensureLevelRendererSize(mc, fbW, fbH);
            vulkanRenderer.setOverlayVisible(false);
            overlayWindow.setVisible(false);
            pendingWorldPose = null;
            splitActiveThisFrame = false;
            lastPublishedFrameWasSplit = false;
            if (phase1SmokeTest && !vulkanRenderer.isReady()) {
                LOG.error("[AsyncWarp][SmokeTest] FAIL: VulkanWarpRenderer became not-ready; stopping Minecraft.");
                mc.stop();
            }
            return;
        }

        if (overlayWindow.syncSize(fbW, fbH)) {
            vulkanRenderer.setMonitorRefreshHz(Math.max(30, win.getRefreshRate()));
            vulkanRenderer.setOnPrimaryMonitor(isWindowOnPrimaryMonitor(win.getWindow()));
            vulkanRenderer.markSwapchainDirty();
        } else if (now - lastMonitorCheckNanos >= 1_000_000_000L) {
            lastMonitorCheckNanos = now;
            vulkanRenderer.setOnPrimaryMonitor(isWindowOnPrimaryMonitor(win.getWindow()));
        }

        // Ensure zero-copy mailbox matches current (worldW x worldH) + (fbW x fbH) + stencil mode
        // Keep effectiveScale/effectiveOverscan consistent with in-world rendering so menus/inventory do NOT reallocate FrameMailbox!
        boolean curShadersActive = IrisCompat.isShaderPackInUse();
        int effectiveScalePct = cfg.getEffectiveWorldRenderScalePercent(curShadersActive);
        int effectiveOverscanPct = cfg.getEffectiveOverscanPercent(curShadersActive);
        int[] desiredDims = computeWorldDims(fbW, fbH, effectiveOverscanPct, effectiveScalePct);
        int targetWorldW = splitActiveThisFrame ? currentWorldW : desiredDims[0];
        int targetWorldH = splitActiveThisFrame ? currentWorldH : desiredDims[1];
        boolean stencil = resolveStencilEnabled(mc);

        FrameMailbox.SlotSet curSet = mailbox.getActiveSetLocked();
        if (curSet == null
                || curSet.worldWidth != targetWorldW || curSet.worldHeight != targetWorldH
                || curSet.overlayWidth != fbW || curSet.overlayHeight != fbH
                || curSet.stencilDepth != stencil) {
            try {
                mailbox.recreateOnRenderThread(
                        vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(),
                        targetWorldW, targetWorldH, fbW, fbH, stencil);
            } catch (RuntimeException oom) {
                if (effectiveOverscanPct > 0) {
                    LOG.warn("[AsyncWarp] Mailbox {}x{} allocation failed ({}); auto-downgrading Overscan to 0%!",
                            targetWorldW, targetWorldH, oom.getMessage());
                    if (curShadersActive && cfg.hasSeparateShaderOverscan()) {
                        cfg.setShaderOverscanPercent(0);
                    } else {
                        cfg.setOverscanPercent(0);
                    }
                    cfg.notifyExternalChange();
                    if (!isBenchmarkActive()) {
                        cfg.saveAsyncSafe();
                    }
                    LatencyTelemetry.get().setOverscanAutoDowngraded(true, "VRAM OOM");
                    effectiveOverscanPct = 0;
                    desiredDims = computeWorldDims(fbW, fbH, 0, effectiveScalePct);
                    targetWorldW = desiredDims[0];
                    targetWorldH = desiredDims[1];
                    splitActiveThisFrame = false;
                    mailbox.recreateOnRenderThread(
                            vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(),
                            targetWorldW, targetWorldH, fbW, fbH, stencil);
                } else {
                    throw oom;
                }
            }
        }
        LatencyTelemetry.get().updateVramEstimate(
                targetWorldW, targetWorldH, fbW, fbH,
                FrameMailbox.SLOT_COUNT, Math.max(3, vulkanRenderer.getSwapchainImageCount()));

        FramePose pose = this.pendingWorldPose;
        this.pendingWorldPose = null;

        boolean phase4Atm10Test = Boolean.getBoolean("asyncwarp.phase4Atm10Test");
        boolean autoWorldTest = Boolean.getBoolean("asyncwarp.phase2WorldTest")
                || Boolean.getBoolean("asyncwarp.phase3IrisTest")
                || phase4Atm10Test;

        if (splitActiveThisFrame && cfg.isSeparateHandHud()
                && worldTarget != null && overlayTarget != null
                && pose != null && pose.hasSeparateOverlay) {
            boolean published = mailbox.publishSplitFromOpenGL(
                    worldTarget.frameBufferId, worldTarget.width, worldTarget.height, currentWorldDepthMatchesSlot,
                    overlayTarget.frameBufferId, overlayTarget.width, overlayTarget.height,
                    pose
            );
            lastPublishedFrameWasSplit = published;
            if (published) {
                phase2SplitFramesExported++;
                WorldFrameListener benchListener = this.benchmarkFrameListener;
                if (benchListener != null) {
                    benchListener.onWorldFrameCompleted(
                            now,
                            LatencyTelemetry.get().getWorldRenderDurationMs(),
                            irisShaderActiveThisFrame,
                            currentEffectiveScalePct,
                            currentOverscanPct
                    );
                }
            }
            int glErr = GL11.glGetError();
            if (glErr != GL11.GL_NO_ERROR) {
                LOG.error("[AsyncWarp][GL] Error 0x{} after publishSplitFromOpenGL!", Integer.toHexString(glErr));
            }
            if ((Boolean.getBoolean("asyncwarp.phase3IrisTest") && phase2SplitFramesExported == 15)
                    || (phase4Atm10Test && phase2SplitFramesExported == 20)) {
                //? if >=1.21 {
                if (!mc.getDebugOverlay().showDebugScreen()) {
                    mc.getDebugOverlay().toggleOverlay();
                }
                //?} else {
                /*if (!mc.options.renderDebug) {
                    mc.options.renderDebug = true;
                }
                *///?}
            }
            int dumpTrigger = phase4Atm10Test ? 45 : 35;
            if (autoWorldTest && !phase2DumpedGlImages && phase2SplitFramesExported >= dumpTrigger) {
                phase2DumpedGlImages = true;
                dumpPhase2GlDiagnostics(mc, mainTarget, phase4Atm10Test ? "phase4_test" : "phase2_test");
                vulkanRenderer.requestDebugDumpOnce();
            }
        } else {
            // Menus, pause screens, Fabulous fallback, or SeparateHandHud=OFF -> zero-realloc passthrough via overlayColor
            FramePose passPose = FramePose.passthrough(frameCounter, fbW, fbH, trajectoryTracker.getContinuityEpoch());
            mailbox.publishPassthroughFromOpenGL(mainTarget.frameBufferId, mainTarget.width, mainTarget.height, passPose);
            lastPublishedFrameWasSplit = false;
        }
        splitActiveThisFrame = false;

        if (mailbox.hasPublishedFrame()) {
            vulkanRenderer.setOverlayVisible(true);
            if (!overlayWindow.isVisible()) {
                overlayWindow.setVisible(true);
            }
        }

        // Periodic telemetry log every 5 seconds
        if (now - lastTelemetryLogNanos >= 5_000_000_000L) {
            lastTelemetryLogNanos = now;
            LOG.info("[AsyncWarp][Stats] Mode={} | Scale={}% ({}x{}) | Overscan=+{}% ({}x{}) | Upscale={}({}) | World={} FPS | Warp={} FPS | GPU={} ms | FenceWait={} ms (p99={} ms) | Blit={} ms | InFlight={} | Skipped={} | Q={} | Lead={}ms | Miss={} | PosDelta={} | RawEvents={} | {}",
                    cfg.getReprojectionMode(),
                    effectiveScalePct,
                    splitActiveThisFrame ? currentBaseWorldW : desiredDims[4],
                    splitActiveThisFrame ? currentBaseWorldH : desiredDims[5],
                    effectiveOverscanPct, targetWorldW, targetWorldH,
                    cfg.getUpscaleMode(), String.format(Locale.ROOT, "%.2f", cfg.getUpscaleSharpness()),
                    String.format(Locale.ROOT, "%.1f", worldFps),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaGpuTimestampMs()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaComputeMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    mailbox.getInFlightCount(),
                    mailbox.getSkippedBusyExports(),
                    vulkanRenderer.isUsingAsyncComputeQueue() ? "AsyncCompute" : (vulkanRenderer.isSeparateWatcherQueue() ? "DualGfx" : "SharedGfx"),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getLastLeadMs()),
                    vulkanRenderer.getMissedVBlanks(),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getLastPosDeltaLen()),
                    rawInput.getRawEventCount(),
                    vulkanRenderer.getActivePresentModeName());
        }

        // Automated Phase 2 / Phase 3 in-world 6DoF (+ Iris) test completion
        if (autoWorldTest
                && !phase2StopRequested
                && phase2DumpedGlImages
                && vulkanRenderer.getPhase2Test6DoFFrames() >= 200) {
            phase2StopRequested = true;
            LatencyTelemetry tel = LatencyTelemetry.get();
            LOG.info("[AsyncWarp][WorldTest] PASS! Iris={} ({}) | Scale={}% ({}x{}) | Overscan=+{}% ({}x{}) | Upscale={}({}) | 6DoFFrames={} | WorldFPS={} | WarpFPS={} | GPU={}ms | Blit={}ms | p99={}ms | Lead={}ms | Miss={} | Latency[Look={}ms Move={}ms World={}ms VSync={}ms] | Swapchain={}x{} {} (Images={}) | Path={}",
                    IrisCompat.isShaderPackInUse(),
                    IrisCompat.getActiveShaderPackName(),
                    currentEffectiveScalePct,
                    currentBaseWorldW > 0 ? currentBaseWorldW : desiredDims[4],
                    currentBaseWorldH > 0 ? currentBaseWorldH : desiredDims[5],
                    effectiveOverscanPct, targetWorldW, targetWorldH,
                    cfg.getUpscaleMode(), String.format(Locale.ROOT, "%.2f", cfg.getUpscaleSharpness()),
                    vulkanRenderer.getPhase2Test6DoFFrames(),
                    String.format(Locale.ROOT, "%.1f", worldFps),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaGpuTimestampMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getLastLeadMs()),
                    vulkanRenderer.getMissedVBlanks(),
                    String.format(Locale.ROOT, "%.2f", tel.getLookLatencyMs()),
                    String.format(Locale.ROOT, "%.2f", tel.getMoveLatencyMs()),
                    String.format(Locale.ROOT, "%.2f", tel.getWorldLatencyMs()),
                    String.format(Locale.ROOT, "%.2f", tel.getVsyncWaitMs()),
                    vulkanRenderer.getSwapchainWidth(),
                    vulkanRenderer.getSwapchainHeight(),
                    vulkanRenderer.getActivePresentModeName(),
                    vulkanRenderer.getSwapchainImageCount(),
                    vulkanRenderer.getLastActivePathName());
            mc.stop();
        }

        // Automated smoke test verification
        if (Boolean.getBoolean("asyncwarp.phase1SmokeTest") && vulkanRenderer.getTotalWarpedFrames() >= 350) {
            LOG.info("[AsyncWarp][SmokeTest] PASS! WarpedFrames={} | WarpFPS={} | GPU={}ms | FenceWait={}ms | Blit={}ms | p99={}ms | Swapchain={}x{} {} (Images={}, PresentWait={})",
                    vulkanRenderer.getTotalWarpedFrames(),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaGpuTimestampMs()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaComputeMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    vulkanRenderer.getSwapchainWidth(),
                    vulkanRenderer.getSwapchainHeight(),
                    vulkanRenderer.getActivePresentModeName(),
                    vulkanRenderer.getSwapchainImageCount(),
                    vulkanRenderer.isPresentWaitEnabled());
            mc.stop();
        }
    }

    /**
     * Composites Overscan center crop + Hand/HUD Overlay onto MC's native mainRenderTarget when F2 Screenshot runs.
     */
    public void prepareScreenshotIfNeeded(RenderTarget framebuffer) {
        if (!initialized || shutDown || !lastPublishedFrameWasSplit) return;
        Minecraft mc = Minecraft.getInstance();
        if (framebuffer != mc.getMainRenderTarget()) return;
        if (worldTarget == null || overlayTarget == null) return;
        if (framebuffer.width != currentWinW || framebuffer.height != currentWinH) return;

        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            // 1. Copy center baseWorld region of overscanned world into mainRenderTarget (1:1 NEAREST at native, LINEAR when downscaled)
            int srcW = currentBaseWorldW > 0 ? currentBaseWorldW : currentWinW;
            int srcH = currentBaseWorldH > 0 ? currentBaseWorldH : currentWinH;
            int blitFilter = (srcW == currentWinW && srcH == currentWinH) ? GL11.GL_NEAREST : GL11.GL_LINEAR;
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, worldTarget.frameBufferId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer.frameBufferId);
            GL30.glBlitFramebuffer(
                    currentPadX, currentPadY, currentPadX + srcW, currentPadY + srcH,
                    0, 0, currentWinW, currentWinH,
                    GL11.GL_COLOR_BUFFER_BIT,
                    blitFilter
            );

            // 2. Premultiplied alpha composite overlayTarget (Hand + 2D HUD) on top
            framebuffer.bindWrite(true);
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(
                    GlStateManager.SourceFactor.ONE,
                    GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                    GlStateManager.SourceFactor.ONE,
                    GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
            );
            overlayTarget.blitToScreen(currentWinW, currentWinH, false);
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        }
    }

    public void onDisplayResized(int fbWidth, int fbHeight) {
        if (!initialized || shutDown) return;
        if (fbWidth > 0 && fbHeight > 0) {
            overlayWindow.syncSize(fbWidth, fbHeight);
            vulkanRenderer.markSwapchainDirty();
            lastLevelRendererW = fbWidth;
            lastLevelRendererH = fbHeight;
        }
    }

    public boolean isPresentingActive() {
        return initialized
                && !shutDown
                && AsyncWarpConfig.get().isEnabled()
                && overlayWindow != null
                && overlayWindow.isVisible()
                && vulkanRenderer != null
                && vulkanRenderer.isReady()
                && mailbox != null
                && mailbox.hasPublishedFrame();
    }

    public void appendF3Lines(List<String> lines) {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        if (!initialized) {
            lines.add("[AsyncWarp] Status: " + (initAttempted ? "FAILED / FALLBACK" : "INITIALIZING"));
            return;
        }
        String modeStr = switch (cfg.getReprojectionMode()) {
            case DOF_6 -> "6DoF";
            case DOF_3 -> "3DoF";
            case OFF_PASSTHROUGH -> "1:1";
        };
        String capStr = cfg.getArtificialWorldFpsCap() > 0 ? (cfg.getArtificialWorldFpsCap() + " FPS") : "OFF";
        String targetStr = switch (cfg.getTargetWarpFps()) {
            case AsyncWarpConfig.TARGET_FPS_1TO1_SYNC -> "1:1 Low-Latency";
            case AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC -> "FIFO VSync" + (vulkanRenderer.isPresentWaitEnabled() ? "+Wait" : "");
            case AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR -> "Auto (" + vulkanRenderer.getActivePresentModeName() + " x" + vulkanRenderer.getSwapchainImageCount() + ")";
            default -> cfg.getTargetWarpFps() + " FPS (" + vulkanRenderer.getActivePresentModeName() + ")";
        };
        String shaderTag = IrisCompat.isShaderPackInUse()
                ? ("Iris: " + IrisCompat.getActiveShaderPackName())
                : (IrisCompat.isIrisLoaded() ? "Iris: OFF" : "Vanilla");
        LatencyTelemetry tel = LatencyTelemetry.get();

        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] %s | %s | RS %d%% (%s) | Overscan +%d%% (%dx%d) | %s | %s",
                cfg.isEnabled() ? "ON" : "OFF",
                modeStr,
                currentEffectiveScalePct,
                cfg.getUpscaleMode(),
                cfg.getEffectiveOverscanPercent(IrisCompat.isShaderPackInUse()),
                currentWorldW > 0 ? currentWorldW : vulkanRenderer.getSwapchainWidth(),
                currentWorldH > 0 ? currentWorldH : vulkanRenderer.getSwapchainHeight(),
                shaderTag,
                vulkanRenderer.getDeviceName()));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] World: %.1f FPS (Cap:%s) | Warp: %.1f FPS [%s]",
                worldFps, capStr, vulkanRenderer.getWarpFps(), targetStr));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] Latency(ms): Look=%.1f | Move=%.1f | World=%.1f | VSync=%.1f | ~%.0fMB",
                tel.getLookLatencyMs(),
                tel.getMoveLatencyMs(),
                tel.getWorldLatencyMs(),
                tel.getVsyncWaitMs(),
                tel.getVramEstimateMb()));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] GPU Warp: %.3f ms | GL Blit: %.3f ms | p99: %.2f ms | Path: %s | Raw=%d",
                vulkanRenderer.getEwmaGpuTimestampMs(),
                mailbox.getLastBlitMs(),
                vulkanRenderer.getP99FrameIntervalMs(),
                vulkanRenderer.getLastActivePathName(),
                rawInput.getRawEventCount()));
    }

    public void shutdownOnRenderThread() {
        if (shutDown) return;
        shutDown = true;
        initialized = false;
        capturingOverlayFlag = false;
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
        setOverscanWorldActive(false);
        LOG.info("[AsyncWarp] Shutting down AsyncWarp pipeline...");

        if (vulkanRenderer != null) {
            vulkanRenderer.stopLoopKeepDevice();
        }
        if (mailbox != null) {
            mailbox.destroyOnRenderThread(vulkanRenderer != null ? vulkanRenderer.getDevice() : null);
            mailbox = null;
        }
        irisHandExtractor.destroy();
        destroySplitTargets();
        if (vulkanRenderer != null) {
            vulkanRenderer.destroyVulkanCore();
            vulkanRenderer = null;
        }
        if (overlayWindow != null) {
            overlayWindow.destroy();
            overlayWindow = null;
        }
        if (rawInput != null) {
            rawInput.stop();
            rawInput = null;
        }
        LOG.info("[AsyncWarp] Shutdown complete.");
    }

    private boolean resolveStencilEnabled(Minecraft mc) {
        RenderTarget mainRt = mc.getMainRenderTarget();
        if (mainRt.isStencilEnabled()
                || (worldTarget != null && worldTarget.isStencilEnabled())
                || (overlayTarget != null && overlayTarget.isStencilEnabled())) {
            stickyStencilEnabled = true;
        }
        if (stickyStencilEnabled && !mainRt.isStencilEnabled()) {
            mainRt.enableStencil();
        }
        return stickyStencilEnabled;
    }

    private void ensureSplitTargets(int worldW, int worldH, int winW, int winH, boolean stencil) {
        if (worldTarget == null
                || worldTarget.width != worldW || worldTarget.height != worldH
                || worldTarget.isExplicitStencil() != stencil) {
            if (worldTarget != null) {
                worldTarget.destroyBuffers();
            }
            worldTarget = new OverscanWorldTarget(worldW, worldH, stencil);
        }
        if (overlayTarget == null
                || overlayTarget.width != winW || overlayTarget.height != winH
                || overlayTarget.isStencilEnabled() != stencil) {
            if (overlayTarget != null) {
                overlayTarget.destroyBuffers();
            }
            overlayTarget = new OverlayHudTarget(winW, winH, stencil);
        }
    }

    private void destroySplitTargets() {
        if (worldTarget != null) {
            worldTarget.destroyBuffers();
            worldTarget = null;
        }
        if (overlayTarget != null) {
            overlayTarget.destroyBuffers();
            overlayTarget = null;
        }
    }

    private void ensureLevelRendererSize(Minecraft mc, int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (lastLevelRendererW != w || lastLevelRendererH != h) {
            lastLevelRendererW = w;
            lastLevelRendererH = h;
            if (mc.levelRenderer != null) {
                mc.levelRenderer.resize(w, h);
            }
        }
    }

    /**
     * Computes decoupled 3D render resolution + symmetric integer overscan dimensions:
     *   baseW, baseH = even-aligned scaled window size (100% -> exact winW, winH)
     *   worldW = baseW + 2 * padX, worldH = baseH + 2 * padY
     * Returns int[]{worldW, worldH, padX, padY, baseW, baseH}.
     */
    public static int[] computeWorldDims(int winW, int winH, int overscanPercent, int renderScalePercent) {
        int scalePct = Math.max(50, Math.min(100, renderScalePercent));
        int baseW;
        int baseH;
        if (scalePct >= 100) {
            baseW = winW;
            baseH = winH;
        } else {
            baseW = Math.max(320, Math.round(winW * (scalePct / 100.0f)));
            baseH = Math.max(180, Math.round(winH * (scalePct / 100.0f)));
            // Even-align so Iris half/quarter-res bloom, SSAO, and reflection buffers never misalign
            if (baseW > 2) baseW &= ~1;
            if (baseH > 2) baseH &= ~1;
            baseW = Math.min(baseW, winW);
            baseH = Math.min(baseH, winH);
        }

        int pct = Math.max(0, Math.min(50, overscanPercent));
        if (pct == 0) {
            return new int[]{baseW, baseH, 0, 0, baseW, baseH};
        }
        float ratio = pct / 100.0f;
        int padX = Math.max(0, Math.round(baseW * ratio * 0.5f));
        int padY = Math.max(0, Math.round(baseH * ratio * 0.5f));
        int maxTex = Math.min(8192, RenderSystem.maxSupportedTextureSize());
        int worldW = baseW + 2 * padX;
        int worldH = baseH + 2 * padY;
        if (worldW > maxTex || worldH > maxTex) {
            return new int[]{baseW, baseH, 0, 0, baseW, baseH};
        }
        return new int[]{worldW, worldH, padX, padY, baseW, baseH};
    }

    public static int[] computeOverscanDims(int winW, int winH, int overscanPercent) {
        return computeWorldDims(winW, winH, overscanPercent, 100);
    }

    private void dumpPhase2GlDiagnostics(Minecraft mc, RenderTarget mainTarget, String subDirName) {
        try {
            Path dir = mc.gameDirectory.toPath().resolve(subDirName);
            java.nio.file.Files.createDirectories(dir);
            // 1. Save OverlayHudTarget (RGBA with transparency)
            saveGlTexturePng(overlayTarget.getColorTextureId(), overlayTarget.width, overlayTarget.height,
                    dir.resolve("overlay_hand_hud.png"), true);
            // 2. Save OverscanWorldTarget (RGB)
            saveGlTexturePng(worldTarget.getColorTextureId(), worldTarget.width, worldTarget.height,
                    dir.resolve("world_overscan.png"), false);
            // 3. Test ScreenshotMixin path via Screenshot.takeScreenshot(mainTarget)
            try (com.mojang.blaze3d.platform.NativeImage img = net.minecraft.client.Screenshot.takeScreenshot(mainTarget)) {
                img.writeToFile(dir.resolve("f2_screenshot.png"));
            }
            LOG.info("[AsyncWarp][Phase2Test] Saved GL diagnostics to {}", dir.toAbsolutePath());
        } catch (Throwable t) {
            LOG.error("[AsyncWarp][Phase2Test] Failed saving GL diagnostics", t);
        }
    }

    private static void saveGlTexturePng(int texId, int w, int h, Path outPath, boolean keepAlpha) throws Exception {
        try (com.mojang.blaze3d.platform.NativeImage img = new com.mojang.blaze3d.platform.NativeImage(w, h, false)) {
            RenderSystem.bindTexture(texId);
            img.downloadTexture(0, !keepAlpha);
            img.flipY();
            img.writeToFile(outPath);
        }
    }

    private static boolean isWindowOnPrimaryMonitor(long glfwWindow) {
        if (glfwWindow == 0L) return true;
        long primary = GLFW.glfwGetPrimaryMonitor();
        if (primary == 0L) return true;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var wx = stack.mallocInt(1);
            var wy = stack.mallocInt(1);
            var ww = stack.mallocInt(1);
            var wh = stack.mallocInt(1);
            GLFW.glfwGetWindowPos(glfwWindow, wx, wy);
            GLFW.glfwGetWindowSize(glfwWindow, ww, wh);
            int cx = wx.get(0) + ww.get(0) / 2;
            int cy = wy.get(0) + wh.get(0) / 2;

            var mx = stack.mallocInt(1);
            var my = stack.mallocInt(1);
            GLFW.glfwGetMonitorPos(primary, mx, my);
            org.lwjgl.glfw.GLFWVidMode mode = GLFW.glfwGetVideoMode(primary);
            if (mode == null) return true;
            return cx >= mx.get(0) && cx < mx.get(0) + mode.width()
                    && cy >= my.get(0) && cy < my.get(0) + mode.height();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static byte[] queryGlDeviceUuid() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int n = GL11.glGetInteger(EXTMemoryObject.GL_NUM_DEVICE_UUIDS_EXT);
            if (n <= 0) return null;
            ByteBuffer buf = stack.malloc(EXTMemoryObject.GL_UUID_SIZE_EXT);
            EXTMemoryObject.glGetUnsignedBytei_vEXT(EXTMemoryObject.GL_DEVICE_UUID_EXT, 0, buf);
            byte[] uuid = new byte[EXTMemoryObject.GL_UUID_SIZE_EXT];
            buf.get(uuid);
            return uuid;
        }
    }
}
