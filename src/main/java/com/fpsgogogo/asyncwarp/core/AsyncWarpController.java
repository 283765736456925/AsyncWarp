package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.compat.IrisHandExtractor;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.input.RawInputMouseTracker;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import com.fpsgogogo.asyncwarp.vulkan.VulkanWarpRenderer;
import com.fpsgogogo.asyncwarp.win32.Win32OverlayWindow;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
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

    // Fast static flag read by GlStateManagerMixin on hot path
    private static boolean capturingOverlayFlag = false;

    private boolean initialized = false;
    private boolean initAttempted = false;
    private boolean shutDown = false;

    private Win32OverlayWindow overlayWindow;
    private RawInputMouseTracker rawInput;
    private FrameMailbox mailbox;
    private VulkanWarpRenderer vulkanRenderer;
    private final CameraTrajectoryTracker trajectoryTracker = new CameraTrajectoryTracker();

    // Split render targets (RenderThread only)
    private OverscanWorldTarget worldTarget;
    private OverlayHudTarget overlayTarget;
    private final IrisHandExtractor irisHandExtractor = new IrisHandExtractor();
    private final int[] scratchIrisDepths = new int[3];
    private int lastLevelRendererW = 0;
    private int lastLevelRendererH = 0;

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
    private int currentWorldW = 0;
    private int currentWorldH = 0;
    private int currentPadX = 0;
    private int currentPadY = 0;
    private float currentScaleX = 1.0f;
    private float currentScaleY = 1.0f;
    private boolean currentWorldDepthMatchesSlot = true;

    // Captured per-frame world pose
    private long frameCounter = 0L;
    private FramePose pendingWorldPose = null;

    // Alt-Tab focus transition tracking
    private boolean wasWindowActive = true;

    // Non-tick-blocking F9 artificial world FPS cap state
    private long nextAllowedWorldRenderNanos = 0L;
    private int lastCapSetting = 0;
    private boolean worldRenderSkippedThisLoop = false;

    // World FPS telemetry
    private long worldFpsWindowStart = System.nanoTime();
    private long worldFpsFrames = 0L;
    private volatile double worldFps = 0.0;
    private long lastTelemetryLogNanos = System.nanoTime();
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

    public double getWorldFps() {
        return worldFps;
    }

    public double getWarpFps() {
        return vulkanRenderer != null ? vulkanRenderer.getWarpFps() : 0.0;
    }

    public double getGpuWarpMs() {
        return vulkanRenderer != null ? vulkanRenderer.getEwmaGpuTimestampMs() : 0.0;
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
            if (!vulkanRenderer.startAndAwaitDevice()) {
                LOG.error("[AsyncWarp] VulkanWarpRenderer failed to start; cleaning up and falling back to vanilla GL.");
                shutdownOnRenderThread();
                AsyncWarpConfig.get().setEnabled(false);
                return;
            }

            int[] dims = computeOverscanDims(fbW, fbH, AsyncWarpConfig.get().getOverscanPercent());
            boolean stencil = mc.getMainRenderTarget().isStencilEnabled();
            mailbox.recreateOnRenderThread(
                    vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(),
                    dims[0], dims[1], fbW, fbH, stencil);
            initialized = true;
            LOG.info("[AsyncWarp] Phase 2 pipeline ONLINE! GPU='{}', Win={}x{}, Overscan=+{}% ({}x{}) @{}Hz | F6=Mode F7=Overscan F8=Toggle F9=WorldCap F10=Pacing",
                    vulkanRenderer.getDeviceName(), fbW, fbH,
                    AsyncWarpConfig.get().getOverscanPercent(), dims[0], dims[1], refreshHz);
        } catch (Throwable t) {
            LOG.error("[AsyncWarp] Initialization exception; falling back to vanilla GL.", t);
            shutdownOnRenderThread();
            AsyncWarpConfig.get().setEnabled(false);
        }
    }

    // -------------------------------------------------------------------------
    // Client Tick & Non-Tick-Blocking World Render Gate
    // -------------------------------------------------------------------------

    public void onClientTickPost(Minecraft mc) {
        trajectoryTracker.onClientTick(mc);
    }

    public void onPostClientTicks(Minecraft mc, DeltaTracker timer) {
        trajectoryTracker.syncPhase(mc, timer);
    }

    /**
     * Decides whether Minecraft should run GameRenderer.render() on this runTick iteration.
     * When F9 test world cap is active during live in-world Vulkan presentation, we gate ONLY world rendering
     * to exact 10/20/30 FPS while letting 20Hz client ticks, physics, and GLFW input continue unthrottled!
     */
    public boolean beginWorldRenderGate(Minecraft mc, boolean renderLevel) {
        worldRenderSkippedThisLoop = false;
        int cap = AsyncWarpConfig.get().getArtificialWorldFpsCap();
        if (cap != lastCapSetting) {
            lastCapSetting = cap;
            nextAllowedWorldRenderNanos = System.nanoTime();
        }
        if (cap <= 0 || !renderLevel || !isPresentingActive()
                || mc.level == null || mc.screen != null || mc.getOverlay() != null) {
            nextAllowedWorldRenderNanos = System.nanoTime();
            return true;
        }

        long now = System.nanoTime();
        long periodNs = Math.round(1_000_000_000.0 / cap);
        if (now < nextAllowedWorldRenderNanos) {
            worldRenderSkippedThisLoop = true;
            return false;
        }
        // Deadline-based advancement prevents drift (exact 10.0 / 20.0 / 30.0 FPS!)
        nextAllowedWorldRenderNanos = Math.max(now + periodNs / 4, nextAllowedWorldRenderNanos + periodNs);
        if (nextAllowedWorldRenderNanos - now > periodNs * 2L) {
            nextAllowedWorldRenderNanos = now + periodNs;
        }
        return true;
    }

    public boolean wasWorldRenderSkippedThisLoop() {
        return worldRenderSkippedThisLoop;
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

        if (!initialized || shutDown) return;
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Window win = mc.getWindow();
        int winW = win.getWidth();
        int winH = win.getHeight();

        // Optional PRE_WARP alignment: wait briefly (<= 2ms) if previous GL->VK frame has not yet been consumed
        if (cfg.isEnabled() && cfg.isWorldPreWarpAlign() && cfg.getArtificialWorldFpsCap() == 0
                && isPresentingActive() && mailbox.isAnyGlSemPending()) {
            long deadline = System.nanoTime() + 2_000_000L;
            while (mailbox.isAnyGlSemPending() && System.nanoTime() < deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(150_000L);
            }
        }

        // CRITICAL: Always restore LevelRenderer's internal targets (entityTarget / transparencyChain)
        // back to native window size when AsyncWarp is toggled OFF (F8) or not eligible!
        // Otherwise LevelRenderer's entityTarget.clear() resets glViewport to overscan dims mid-frame,
        // shifting entities (e.g. salmon) and translucent water up/right by the overscan scale!
        if (!cfg.isEnabled() || !vulkanRenderer.isReady()) {
            ensureLevelRendererSize(mc, winW, winH);
            return;
        }

        // Only use split Overscan + Overlay during active first-person in-world gameplay with no GUI screen/overlay
        boolean eligible = mc.level != null
                && mc.screen == null
                && mc.getOverlay() == null
                && !mc.options.getCameraType().isMirrored()
                && mc.options.getCameraType().isFirstPerson()
                && !hasActivePostEffect
                && !Minecraft.useShaderTransparency();
        if (!eligible) {
            ensureLevelRendererSize(mc, winW, winH);
            return;
        }

        if (winW <= 0 || winH <= 0) return;

        int overscanPct = cfg.getOverscanPercent();
        int[] dims = computeOverscanDims(winW, winH, overscanPct);
        int worldW = dims[0];
        int worldH = dims[1];
        int padX = dims[2];
        int padY = dims[3];

        boolean stencil = mc.getMainRenderTarget().isStencilEnabled();
        try {
            ensureSplitTargets(worldW, worldH, winW, winH, stencil);
            if (overscanPct > 0 && LatencyTelemetry.get().isOverscanAutoDowngraded()) {
                LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");
            }
        } catch (RuntimeException oom) {
            if (overscanPct > 0) {
                LOG.warn("[AsyncWarp] Overscan {}x{} allocation failed ({}); auto-downgrading Overscan to 0%!",
                        worldW, worldH, oom.getMessage());
                cfg.setOverscanPercent(0);
                LatencyTelemetry.get().setOverscanAutoDowngraded(true, "VRAM OOM");
                overscanPct = 0;
                worldW = winW;
                worldH = winH;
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
        currentWorldW = worldW;
        currentWorldH = worldH;
        currentPadX = padX;
        currentPadY = padY;
        currentScaleX = (float) worldW / (float) winW;
        currentScaleY = (float) worldH / (float) winH;
        currentWorldDepthMatchesSlot = true;

        // Clear world target (color + depth=1.0) and overlay target (transparent 0,0,0,0 + depth=1.0)
        overlayTarget.clearTransparent();
        worldTarget.clear(Minecraft.ON_OSX);

        activeMainTargetOverride = worldTarget;
        overscanProjectionActive = (overscanPct > 0);
        splitActiveThisFrame = true;

        worldTarget.bindWrite(true);
    }

    /** Called by GameRendererMixin right at resetProjectionMatrix(worldProjWithBob) inside renderLevel(). */
    public void onWorldCameraCaptured(Minecraft mc, Camera camera, Matrix4f worldProjWithBob, float farPlane) {
        if (!initialized) return;

        float pt = mc.getTimer().getGameTimeDeltaPartialTick(true);
        trajectoryTracker.anchorToRenderedCamera(mc, camera, pt);

        boolean eligible = mc.level != null
                && mc.screen == null
                && mc.getOverlay() == null
                && mc.mouseHandler.isMouseGrabbed()
                && mc.isWindowActive()
                && !camera.isDetached();

        Window win = mc.getWindow();
        int winW = win.getWidth();
        int winH = win.getHeight();
        int wW = splitActiveThisFrame ? currentWorldW : winW;
        int wH = splitActiveThisFrame ? currentWorldH : winH;
        int pX = splitActiveThisFrame ? currentPadX : 0;
        int pY = splitActiveThisFrame ? currentPadY : 0;

        this.pendingWorldPose = new FramePose(
                frameCounter + 1,
                currentWorldRenderStartNanos,
                System.nanoTime(),
                trajectoryTracker.getContinuityEpoch(),
                eligible,
                splitActiveThisFrame && AsyncWarpConfig.get().isSeparateHandHud(),
                camera.getYRot(),
                camera.getXRot(),
                camera.getRoll(),
                camera.getPosition().x,
                camera.getPosition().y,
                camera.getPosition().z,
                camera.rotation(),
                winW, winH,
                wW, wH,
                pX, pY,
                0.05f,
                farPlane,
                worldProjWithBob,
                rawInput.getMcTotalDx(),
                rawInput.getMcTotalDy()
        );
    }

    /**
     * Called BEFORE RenderSystem.clear(256) and renderItemInHand() inside renderLevel().
     * Switches render target to native-res transparent OverlayHudTarget so world depth is preserved untouched
     * and the first-person hand renders cleanly at native FOV & resolution without warping.
     */
    public void onBeforeRenderHand(Minecraft mc) {
        if (!splitActiveThisFrame) return;
        overscanProjectionActive = false;
        if (AsyncWarpConfig.get().isSeparateHandHud() && overlayTarget != null) {
            overlayTarget.bindWrite(true);
            beginOverlayBlendCapture();
        }
    }

    public void onAfterRenderHand(Minecraft mc) {
        if (!splitActiveThisFrame) return;
        endOverlayBlendCapture();
        if (worldTarget != null) {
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
            overlayTarget.bindWrite(true);
            beginOverlayBlendCapture();
        }
    }

    public void onAfterGameRendererRender() {
        overscanProjectionActive = false;
        activeMainTargetOverride = null;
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

        if (shutDown) return;
        if (!initialized && !initAttempted && mc.isGameLoadFinished()) {
            ensureInitializedOnRenderThread(mc);
        }
        if (!initialized) return;

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Window win = mc.getWindow();
        int fbW = win.getWidth();
        int fbH = win.getHeight();

        // Detect Alt-Tab window focus regain -> reclaim WM_INPUT in case GLFW took it back on focus
        boolean isActive = mc.isWindowActive();
        if (isActive && !wasWindowActive && mc.mouseHandler.isMouseGrabbed() && cfg.isEnabled()) {
            rawInput.reclaimAfterGrab();
            trajectoryTracker.bumpContinuityEpoch();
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
        if (now - worldFpsWindowStart >= 1_000_000_000L) {
            worldFps = worldFpsFrames / ((now - worldFpsWindowStart) / 1_000_000_000.0);
            worldFpsFrames = 0L;
            worldFpsWindowStart = now;
        }

        if (!cfg.isEnabled() || fbW <= 0 || fbH <= 0 || !vulkanRenderer.isReady()) {
            ensureLevelRendererSize(mc, fbW, fbH);
            vulkanRenderer.setOverlayVisible(false);
            overlayWindow.setVisible(false);
            pendingWorldPose = null;
            splitActiveThisFrame = false;
            lastPublishedFrameWasSplit = false;
            if (Boolean.getBoolean("asyncwarp.phase1SmokeTest") && !vulkanRenderer.isReady()) {
                LOG.error("[AsyncWarp][SmokeTest] FAIL: VulkanWarpRenderer became not-ready; stopping Minecraft.");
                mc.stop();
            }
            return;
        }

        if (overlayWindow.syncSize(fbW, fbH)) {
            vulkanRenderer.setMonitorRefreshHz(Math.max(30, win.getRefreshRate()));
            vulkanRenderer.markSwapchainDirty();
        }
        if (!overlayWindow.isVisible()) {
            overlayWindow.setVisible(true);
        }

        // Ensure zero-copy mailbox matches current (worldW x worldH) + (fbW x fbH) + stencil mode
        int[] desiredDims = computeOverscanDims(fbW, fbH, cfg.getOverscanPercent());
        int targetWorldW = splitActiveThisFrame ? currentWorldW : desiredDims[0];
        int targetWorldH = splitActiveThisFrame ? currentWorldH : desiredDims[1];
        boolean stencil = mainTarget.isStencilEnabled();

        FrameMailbox.SlotSet curSet = mailbox.getActiveSetLocked();
        if (curSet == null
                || curSet.worldWidth != targetWorldW || curSet.worldHeight != targetWorldH
                || curSet.overlayWidth != fbW || curSet.overlayHeight != fbH
                || curSet.stencilDepth != stencil) {
            mailbox.recreateOnRenderThread(
                    vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(),
                    targetWorldW, targetWorldH, fbW, fbH, stencil);
        }
        LatencyTelemetry.get().updateVramEstimate(
                targetWorldW, targetWorldH, fbW, fbH,
                FrameMailbox.SLOT_COUNT, Math.max(3, vulkanRenderer.getSwapchainImageCount()));

        FramePose pose = this.pendingWorldPose;
        this.pendingWorldPose = null;

        boolean autoWorldTest = Boolean.getBoolean("asyncwarp.phase2WorldTest")
                || Boolean.getBoolean("asyncwarp.phase3IrisTest");

        if (splitActiveThisFrame && cfg.isSeparateHandHud()
                && worldTarget != null && overlayTarget != null
                && pose != null && pose.hasSeparateOverlay) {
            mailbox.publishSplitFromOpenGL(
                    worldTarget.frameBufferId, worldTarget.width, worldTarget.height, currentWorldDepthMatchesSlot,
                    overlayTarget.frameBufferId, overlayTarget.width, overlayTarget.height,
                    pose
            );
            lastPublishedFrameWasSplit = true;
            phase2SplitFramesExported++;
            int glErr = GL11.glGetError();
            if (glErr != GL11.GL_NO_ERROR) {
                LOG.error("[AsyncWarp][GL] Error 0x{} after publishSplitFromOpenGL!", Integer.toHexString(glErr));
            }
            if (Boolean.getBoolean("asyncwarp.phase3IrisTest")
                    && phase2SplitFramesExported == 15
                    && !mc.getDebugOverlay().showDebugScreen()) {
                mc.getDebugOverlay().toggleOverlay();
            }
            if (autoWorldTest && !phase2DumpedGlImages && phase2SplitFramesExported >= 35) {
                phase2DumpedGlImages = true;
                dumpPhase2GlDiagnostics(mc, mainTarget);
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
        }

        // Periodic telemetry log every 5 seconds
        if (now - lastTelemetryLogNanos >= 5_000_000_000L) {
            lastTelemetryLogNanos = now;
            LOG.info("[AsyncWarp][Stats] Mode={} | Overscan=+{}% ({}x{}) | World={} FPS | Warp={} FPS | GPU={} ms | FenceWait={} ms (p99={} ms) | Blit={} ms | PosDelta={} | RawEvents={} | {}",
                    cfg.getReprojectionMode(),
                    cfg.getOverscanPercent(), targetWorldW, targetWorldH,
                    String.format(Locale.ROOT, "%.1f", worldFps),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaGpuTimestampMs()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaComputeMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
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
            LOG.info("[AsyncWarp][WorldTest] PASS! Iris={} ({}) | 6DoFFrames={} | WorldFPS={} | WarpFPS={} | GPU={}ms | Blit={}ms | p99={}ms | Latency[Look={}ms Move={}ms World={}ms VSync={}ms] | Swapchain={}x{} {} (Images={}) | Path={}",
                    IrisCompat.isShaderPackInUse(),
                    IrisCompat.getActiveShaderPackName(),
                    vulkanRenderer.getPhase2Test6DoFFrames(),
                    String.format(Locale.ROOT, "%.1f", worldFps),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaGpuTimestampMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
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
            // 1. Copy exact 1:1 center crop of overscanned world into mainRenderTarget
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, worldTarget.frameBufferId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer.frameBufferId);
            GL30.glBlitFramebuffer(
                    currentPadX, currentPadY, currentPadX + currentWinW, currentPadY + currentWinH,
                    0, 0, currentWinW, currentWinH,
                    GL11.GL_COLOR_BUFFER_BIT,
                    GL11.GL_NEAREST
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
                "[AsyncWarp] %s | %s (F6) | Overscan +%d%% (F7: %dx%d) | %s | %s",
                cfg.isEnabled() ? "ON" : "OFF",
                modeStr,
                cfg.getOverscanPercent(),
                currentWorldW > 0 ? currentWorldW : vulkanRenderer.getSwapchainWidth(),
                currentWorldH > 0 ? currentWorldH : vulkanRenderer.getSwapchainHeight(),
                shaderTag,
                vulkanRenderer.getDeviceName()));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] World: %.1f FPS (F9:%s) | Warp: %.1f FPS [%s]",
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

    private void ensureSplitTargets(int worldW, int worldH, int winW, int winH, boolean stencil) {
        if (worldTarget == null
                || worldTarget.width != worldW || worldTarget.height != worldH
                || worldTarget.isExplicitStencil() != stencil) {
            if (worldTarget != null) {
                worldTarget.destroyBuffers();
            }
            worldTarget = new OverscanWorldTarget(worldW, worldH, stencil);
        }
        if (overlayTarget == null || overlayTarget.width != winW || overlayTarget.height != winH) {
            if (overlayTarget != null) {
                overlayTarget.destroyBuffers();
            }
            overlayTarget = new OverlayHudTarget(winW, winH);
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
     * Computes exact symmetric integer overscan dimensions:
     * worldW = winW + 2 * padX, worldH = winH + 2 * padY.
     * Guarantees 1:1 exact integer pixel mapping in the center winW x winH region when stationary!
     */
    public static int[] computeOverscanDims(int winW, int winH, int overscanPercent) {
        int pct = Math.max(0, Math.min(50, overscanPercent));
        if (pct == 0) {
            return new int[]{winW, winH, 0, 0};
        }
        float ratio = pct / 100.0f;
        int padX = Math.max(0, Math.round(winW * ratio * 0.5f));
        int padY = Math.max(0, Math.round(winH * ratio * 0.5f));
        int maxTex = Math.min(8192, RenderSystem.maxSupportedTextureSize());
        int worldW = winW + 2 * padX;
        int worldH = winH + 2 * padY;
        if (worldW > maxTex || worldH > maxTex) {
            return new int[]{winW, winH, 0, 0};
        }
        return new int[]{worldW, worldH, padX, padY};
    }

    private void dumpPhase2GlDiagnostics(Minecraft mc, RenderTarget mainTarget) {
        try {
            Path dir = mc.gameDirectory.toPath().resolve("phase2_test");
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
