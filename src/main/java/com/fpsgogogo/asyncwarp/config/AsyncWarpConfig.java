package com.fpsgogogo.asyncwarp.config;

/**
 * Runtime configuration for AsyncWarp.
 * Mutable volatile fields allow lock-free reads from the 165Hz Vulkan thread
 * and instant hotkey toggling on the Minecraft client thread.
 */
public final class AsyncWarpConfig {

    public enum ReprojectionMode {
        OFF_PASSTHROUGH,
        DOF_3,
        DOF_6
    }

    private static final AsyncWarpConfig INSTANCE = new AsyncWarpConfig();

    /** Master enable switch (toggled via F8). */
    private volatile boolean enabled = true;

    /** Active reprojection mode when enabled (cycled via F6). */
    private volatile ReprojectionMode reprojectionMode = ReprojectionMode.DOF_6;

    /**
     * Symmetric world overscan percentage (0..40, default 30, cycled via F7).
     * 30 means world RT is rendered at 1.30x width and 1.30x height with an exact
     * integer margin on all 4 sides, so stationary center pixels map 1:1 losslessly.
     */
    private volatile int overscanPercent = 30;

    /** Render first-person hand & 2D HUD into a separate native-res transparent layer. */
    private volatile boolean separateHandHud = true;

    /** Layer 2 hole filling: reproject previous world frame into disocclusion holes. */
    private volatile boolean historyBackfill = true;

    /** Layer 3 hole filling: depth-aware background-biased push-pull pyramid diffusion. */
    private volatile boolean pushPullHoleFill = true;

    /**
     * Target AsyncWarp presentation FPS.
     * -1 = strict FIFO VSync (+ VK_KHR_present_wait).
     * 0  = Auto monitor refresh rate (MAILBOX paced to monitor Hz).
     * 1..1000 = custom warp presentation rate (MAILBOX / IMMEDIATE paced).
     */
    private volatile int targetWarpFps = 0;

    /**
     * Late-latch lead time before next VBlank (milliseconds) when in FIFO+PresentWait mode.
     */
    private volatile double lateLatchLeadMs = 0.0;

    /**
     * Artificial world FPS cap for testing (cycled via F9: 0=OFF, 10, 20, 30).
     * Throttles ONLY world rendering while keeping 20Hz client ticks and GLFW input responsive.
     */
    private volatile int artificialWorldFpsCap = 0;

    /** Watch disk shader directory and hot-reload compute pipelines on edits. */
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

    public ReprojectionMode cycleReprojectionMode() {
        ReprojectionMode next = switch (this.reprojectionMode) {
            case DOF_6 -> ReprojectionMode.DOF_3;
            case DOF_3 -> ReprojectionMode.OFF_PASSTHROUGH;
            case OFF_PASSTHROUGH -> ReprojectionMode.DOF_6;
        };
        this.reprojectionMode = next;
        return next;
    }

    public int getOverscanPercent() {
        return overscanPercent;
    }

    public void setOverscanPercent(int percent) {
        this.overscanPercent = Math.max(0, Math.min(40, percent));
    }

    public int cycleOverscanPercent() {
        int next = switch (this.overscanPercent) {
            case 0 -> 15;
            case 15 -> 25;
            case 25 -> 30;
            case 30 -> 40;
            default -> 0;
        };
        this.overscanPercent = next;
        return next;
    }

    public boolean isSeparateHandHud() {
        return separateHandHud;
    }

    public void setSeparateHandHud(boolean separateHandHud) {
        this.separateHandHud = separateHandHud;
    }

    public boolean isHistoryBackfill() {
        return historyBackfill;
    }

    public void setHistoryBackfill(boolean historyBackfill) {
        this.historyBackfill = historyBackfill;
    }

    public boolean isPushPullHoleFill() {
        return pushPullHoleFill;
    }

    public void setPushPullHoleFill(boolean pushPullHoleFill) {
        this.pushPullHoleFill = pushPullHoleFill;
    }

    public int getTargetWarpFps() {
        return targetWarpFps;
    }

    public void setTargetWarpFps(int targetWarpFps) {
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
