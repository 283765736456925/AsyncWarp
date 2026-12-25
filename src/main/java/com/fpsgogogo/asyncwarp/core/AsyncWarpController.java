package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.input.RawInputMouseTracker;
import com.fpsgogogo.asyncwarp.vulkan.VulkanWarpRenderer;
import com.fpsgogogo.asyncwarp.win32.Win32OverlayWindow;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Central coordinator bridging Minecraft's OpenGL RenderThread with the independent 165Hz Vulkan AsyncWarp thread.
 */
public final class AsyncWarpController {
    private static final AsyncWarpController INSTANCE = new AsyncWarpController();
    private static final Logger LOG = AsyncWarpMod.LOGGER;

    private boolean initialized = false;
    private boolean initAttempted = false;
    private boolean shutDown = false;

    private Win32OverlayWindow overlayWindow;
    private RawInputMouseTracker rawInput;
    private FrameMailbox mailbox;
    private VulkanWarpRenderer vulkanRenderer;

    // Captured per-frame world pose (written in GameRenderer.renderLevel, consumed at end of Minecraft.runTick)
    private long frameCounter = 0L;
    private FramePose pendingWorldPose = null;

    // World FPS telemetry
    private long worldFpsWindowStart = System.nanoTime();
    private long worldFpsFrames = 0L;
    private volatile double worldFps = 0.0;
    private long lastTelemetryLogNanos = System.nanoTime();

    private AsyncWarpController() {
    }

    public static AsyncWarpController get() {
        return INSTANCE;
    }

    /**
     * Lazily initializes Win32 overlay, Raw Input listener, Vulkan 165Hz thread, and 4-slot zero-copy mailbox
     * on Minecraft's OpenGL RenderThread.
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
                    gameDir,
                    LOG
            );
            if (!vulkanRenderer.startAndAwaitDevice()) {
                LOG.error("[AsyncWarp] VulkanWarpRenderer failed to start; cleaning up and falling back to vanilla GL.");
                shutdownOnRenderThread();
                AsyncWarpConfig.get().setEnabled(false);
                return;
            }

            mailbox.recreateOnRenderThread(vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(), fbW, fbH);
            initialized = true;
            LOG.info("[AsyncWarp] Phase 1 pipeline ONLINE! GPU='{}', {}x{} @{}Hz, F8=Toggle, F9=WorldCap, F10=WarpPacing",
                    vulkanRenderer.getDeviceName(), fbW, fbH, refreshHz);
        } catch (Throwable t) {
            LOG.error("[AsyncWarp] Initialization exception; falling back to vanilla GL.", t);
            shutdownOnRenderThread();
            AsyncWarpConfig.get().setEnabled(false);
        }
    }

    /** Called by GameRendererMixin inside renderLevel() right after camera.setup() & pure projection creation. */
    public void onWorldCameraCaptured(Minecraft mc, Camera camera, Matrix4f pureProjection, float farPlane) {
        if (!initialized) return;
        boolean eligible = mc.level != null
                && mc.screen == null
                && mc.getOverlay() == null
                && mc.mouseHandler.isMouseGrabbed()
                && mc.isWindowActive()
                && !camera.isDetached();

        this.pendingWorldPose = new FramePose(
                frameCounter + 1,
                System.nanoTime(),
                eligible,
                camera.getYRot(),
                camera.getXRot(),
                camera.getRoll(),
                camera.getPosition().x,
                camera.getPosition().y,
                camera.getPosition().z,
                camera.rotation(),
                pureProjection.m00(),
                pureProjection.m11(),
                0.05f,
                farPlane,
                pureProjection,
                rawInput.getMcTotalDx(),
                rawInput.getMcTotalDy()
        );
    }

    private final long[] scratchMcDxDy = new long[2];

    /** Returns true while AsyncWarp's dedicated 1000Hz thread owns Win32 WM_INPUT mouse delivery. */
    public boolean isRawMouseClaimed() {
        return initialized && !shutDown && rawInput != null && rawInput.isClaimed();
    }

    /** Drains exact hardware raw mouse deltas into MC's MouseHandler.turnPlayer(). */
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

    /**
     * Called by MinecraftMixin at the end of runTick() right before mainRenderTarget.blitToScreen().
     */
    public void onEndOfFrame(Minecraft mc, RenderTarget mainTarget) {
        if (shutDown) return;
        if (!initialized && !initAttempted && mc.isGameLoadFinished()) {
            ensureInitializedOnRenderThread(mc);
        }
        if (!initialized) return;

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        Window win = mc.getWindow();
        int fbW = win.getWidth();
        int fbH = win.getHeight();

        // Update Raw Input tracking state (active only when in-world with grabbed mouse & no GUI screen)
        boolean warpTracking = cfg.isEnabled()
                && mc.level != null
                && mc.screen == null
                && mc.getOverlay() == null
                && mc.mouseHandler.isMouseGrabbed()
                && mc.isWindowActive()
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
            // User toggled AsyncWarp OFF mid-game while mouse is grabbed -> restore GLFW raw input cleanly
            win.updateRawMouseInput(mc.options.rawMouseInput().get());
        }

        // Track world render FPS
        frameCounter++;
        worldFpsFrames++;
        long now = System.nanoTime();
        if (now - worldFpsWindowStart >= 1_000_000_000L) {
            worldFps = worldFpsFrames / ((now - worldFpsWindowStart) / 1_000_000_000.0);
            worldFpsFrames = 0L;
            worldFpsWindowStart = now;
        }

        // If disabled or minimized, hide Vulkan overlay and let vanilla GL present cleanly
        if (!cfg.isEnabled() || fbW <= 0 || fbH <= 0 || !vulkanRenderer.isReady()) {
            vulkanRenderer.setOverlayVisible(false);
            overlayWindow.setVisible(false);
            pendingWorldPose = null;
            if (Boolean.getBoolean("asyncwarp.phase1SmokeTest") && !vulkanRenderer.isReady()) {
                LOG.error("[AsyncWarp][SmokeTest] FAIL: VulkanWarpRenderer became not-ready; stopping Minecraft.");
                mc.stop();
            }
            return;
        }

        // Keep child HWND size and shared mailbox resolution synced with GLFW framebuffer
        if (overlayWindow.syncSize(fbW, fbH)) {
            vulkanRenderer.setMonitorRefreshHz(Math.max(30, win.getRefreshRate()));
            vulkanRenderer.markSwapchainDirty();
        }

        // Show child HWND FIRST before telling Vulkan to create its Swapchain (eliminates hidden-HWND WSI race!)
        if (!overlayWindow.isVisible()) {
            overlayWindow.setVisible(true);
        }

        int srcW = mainTarget.width;
        int srcH = mainTarget.height;
        if (srcW > 0 && srcH > 0) {
            FrameMailbox.SlotSet curSet = mailbox.getActiveSetLocked();
            if (curSet == null || curSet.width != srcW || curSet.height != srcH) {
                mailbox.recreateOnRenderThread(vulkanRenderer.getPhysicalDevice(), vulkanRenderer.getDevice(), srcW, srcH);
            }

            FramePose pose = this.pendingWorldPose;
            if (pose == null || !warpTracking) {
                pose = FramePose.passthrough(frameCounter);
            }
            this.pendingWorldPose = null;

            mailbox.publishFromOpenGL(mainTarget.frameBufferId, srcW, srcH, pose);
        }

        // Notify Vulkan thread that the child HWND is visible & mailbox has a frame
        if (mailbox.hasPublishedFrame()) {
            vulkanRenderer.setOverlayVisible(true);
        }

        // Periodic telemetry log every 5 seconds for quantitative verification
        if (now - lastTelemetryLogNanos >= 5_000_000_000L) {
            lastTelemetryLogNanos = now;
            LOG.info("[AsyncWarp][Stats] World={} FPS | Warp={} FPS | Compute={} ms (p99 interval={} ms) | Blit={} ms | RawEvents={} | Mode={}",
                    String.format(Locale.ROOT, "%.1f", worldFps),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaComputeMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    rawInput.getRawEventCount(),
                    vulkanRenderer.getActivePresentModeName());
        }

        // Optional automated smoke test: verify real Vulkan swapchain presentation & exit cleanly after ~2s
        if (Boolean.getBoolean("asyncwarp.phase1SmokeTest") && vulkanRenderer.getTotalWarpedFrames() >= 350) {
            LOG.info("[AsyncWarp][SmokeTest] PASS! WarpedFrames={} | WarpFPS={} | Compute={}ms | Blit={}ms | p99={}ms | Swapchain={}x{} {} (PresentWait={}, DirectStorage={}, DedicatedCompute={})",
                    vulkanRenderer.getTotalWarpedFrames(),
                    String.format(Locale.ROOT, "%.1f", vulkanRenderer.getWarpFps()),
                    String.format(Locale.ROOT, "%.3f", vulkanRenderer.getEwmaComputeMs()),
                    String.format(Locale.ROOT, "%.3f", mailbox.getLastBlitMs()),
                    String.format(Locale.ROOT, "%.2f", vulkanRenderer.getP99FrameIntervalMs()),
                    vulkanRenderer.getSwapchainWidth(),
                    vulkanRenderer.getSwapchainHeight(),
                    vulkanRenderer.getActivePresentModeName(),
                    vulkanRenderer.isPresentWaitEnabled(),
                    vulkanRenderer.isDirectSwapchainStorage(),
                    vulkanRenderer.isDedicatedComputeQueue());
            mc.stop();
        }
    }

    public void onDisplayResized(int fbWidth, int fbHeight) {
        if (!initialized || shutDown) return;
        if (fbWidth > 0 && fbHeight > 0) {
            overlayWindow.syncSize(fbWidth, fbHeight);
            vulkanRenderer.markSwapchainDirty();
        }
    }

    /**
     * Returns true when Vulkan overlay is actively visible & presenting, so GL skips default backbuffer blit & swap.
     */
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

    /**
     * Appends live Phase 1 telemetry lines to Minecraft's F3 debug screen.
     */
    public void appendF3Lines(List<String> lines) {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        if (!initialized) {
            lines.add("[AsyncWarp] Status: " + (initAttempted ? "FAILED / FALLBACK" : "INITIALIZING"));
            return;
        }
        String capStr = cfg.getArtificialWorldFpsCap() > 0 ? (cfg.getArtificialWorldFpsCap() + " FPS cap") : "OFF";
        String targetStr = switch (cfg.getTargetWarpFps()) {
            case -1 -> "FIFO VSync" + (vulkanRenderer.isPresentWaitEnabled() ? "+PresentWait" : "");
            case 0 -> "Auto (" + vulkanRenderer.getActivePresentModeName() + ")";
            default -> cfg.getTargetWarpFps() + " FPS (" + vulkanRenderer.getActivePresentModeName() + ")";
        };

        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] %s | 3DoF | %s (%s)",
                cfg.isEnabled() ? "ON" : "OFF",
                vulkanRenderer.getDeviceName(),
                vulkanRenderer.isDedicatedComputeQueue() ? "AsyncCompute" : "SharedQ"));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] World: %.1f FPS (F9:%s) | Warp: %.1f FPS [%s]",
                worldFps, capStr, vulkanRenderer.getWarpFps(), targetStr));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] GPU Warp: %.3f ms | GL Blit: %.3f ms | p99 Interval: %.2f ms | Out: %dx%d",
                vulkanRenderer.getEwmaComputeMs(),
                mailbox.getLastBlitMs(),
                vulkanRenderer.getP99FrameIntervalMs(),
                vulkanRenderer.getSwapchainWidth(),
                vulkanRenderer.getSwapchainHeight()));
        lines.add(String.format(Locale.ROOT,
                "[AsyncWarp] Late-Latch Delta: yaw=%+.2f deg, pitch=%+.2f deg | RawEvents=%d",
                vulkanRenderer.getLastYawDeltaDeg(),
                vulkanRenderer.getLastPitchDeltaDeg(),
                rawInput.getRawEventCount()));
    }

    /**
     * Clean shutdown order (called from MinecraftMixin#close on RenderThread BEFORE GLFW destroys the window):
     * 1. Stop Vulkan present loop (keeping VkDevice alive)
     * 2. Destroy GL + VK shared mailbox slots while both contexts are alive
     * 3. Destroy Vulkan swapchain, surface, device, instance
     * 4. Destroy Win32 child overlay HWND
     * 5. Stop Win32 Raw Input listener thread
     */
    public void shutdownOnRenderThread() {
        if (shutDown) return;
        shutDown = true;
        initialized = false;
        LOG.info("[AsyncWarp] Shutting down AsyncWarp pipeline...");

        if (vulkanRenderer != null) {
            vulkanRenderer.stopLoopKeepDevice();
        }
        if (mailbox != null) {
            mailbox.destroyOnRenderThread(vulkanRenderer != null ? vulkanRenderer.getDevice() : null);
            mailbox = null;
        }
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
