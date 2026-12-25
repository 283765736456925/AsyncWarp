package com.fpsgogogo.asyncwarp.config;

/**
 * Runtime configuration for AsyncWarp.
 * Mutable volatile fields allow lock-free reads from the 165Hz Vulkan thread
 * and instant hotkey toggling on the Minecraft client thread.
 */
public final class AsyncWarpConfig {

    public enum ReprojectionMode {
        OFF_PASSTHROUGH,
        DOF_3
    }

    private static final AsyncWarpConfig INSTANCE = new AsyncWarpConfig();

    /** Master enable switch (toggled via F8). */
    private volatile boolean enabled = true;

    /** Active reprojection mode when enabled. */
    private volatile ReprojectionMode reprojectionMode = ReprojectionMode.DOF_3;

    /**
     * Target AsyncWarp presentation FPS.
     * 0 = lock to monitor VSync (FIFO + VK_KHR_present_wait + late-latch).
     * 1..1000 = custom warp presentation rate (MAILBOX / IMMEDIATE paced).
     */
    private volatile int targetWarpFps = 0;

    /**
     * Late-latch lead time before next VBlank (milliseconds) when in FIFO+PresentWait mode.
     * 0.0 = submit right after vkWaitForPresentKHR (safest for windowed DWM, locked 165Hz).
     * >0.0 = delay sampling until N ms before VBlank (auto-adapts upward if a VBlank is missed).
     */
    private volatile double lateLatchLeadMs = 0.0;

    /**
     * Artificial world FPS cap for testing (cycled via F9: 0=OFF, 10, 20, 30).
     * Slows only MC's OpenGL world render loop while AsyncWarp continues at full refresh rate.
     */
    private volatile int artificialWorldFpsCap = 0;

    /** Watch disk shader directory and hot-reload compute pipeline on edits. */
    private volatile boolean shaderHotReload = true;

    private AsyncWarpConfig() {
    }

    public static AsyncWarpConfig get() {
        return INSTANCE;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean toggleEnabled() {
        boolean next = !this.enabled;
        this.enabled = next;
        return next;
    }

    public ReprojectionMode getReprojectionMode() {
        return reprojectionMode;
    }

    public void setReprojectionMode(ReprojectionMode mode) {
        this.reprojectionMode = mode;
    }

    public int getTargetWarpFps() {
        return targetWarpFps;
    }

    public void setTargetWarpFps(int targetWarpFps) {
        // -1 = explicit FIFO VSync, 0 = Auto monitor Hz (MAILBOX preferred), 1..1000 = custom Hz
        this.targetWarpFps = Math.max(-1, Math.min(1000, targetWarpFps));
    }

    public double getLateLatchLeadMs() {
        return lateLatchLeadMs;
    }

    public void setLateLatchLeadMs(double lateLatchLeadMs) {
        this.lateLatchLeadMs = Math.max(0.0, Math.min(5.0, lateLatchLeadMs));
    }

    public int getArtificialWorldFpsCap() {
        return artificialWorldFpsCap;
    }

    public int cycleArtificialWorldFpsCap() {
        int next = switch (this.artificialWorldFpsCap) {
            case 0 -> 10;
            case 10 -> 20;
            case 20 -> 30;
            default -> 0;
        };
        this.artificialWorldFpsCap = next;
        return next;
    }

    public boolean isShaderHotReload() {
        return shaderHotReload;
    }
}
