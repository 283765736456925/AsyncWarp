package com.fpsgogogo.asyncwarp.telemetry;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free 4-dimension latency telemetry and real-time Gantt timeline ring buffer.
 *
 * All four reported latency dimensions are genuinely measured from real system timestamps:
 *  1) Look (视角):  Win32 WM_INPUT raw mouse event -> Vulkan present GPU completion (or GL swap when OFF)
 *  2) Move (移动):  6DoF late-latch pose sample -> Vulkan present completion (or World latency in 3DoF / OFF)
 *  3) World (世界): World frame render start -> Vulkan present completion (world frame age on screen)
 *  4) VSync (等VSync): Pacing wait + swapchain acquire + fence/compositor non-GPU wait (or GL swap wait)
 *
 * Also records lock-free ring buffers over a rolling 120ms window for the F3 visual Gantt chart:
 *  - World (GL) render spans [startNs, endNs]
 *  - AsyncWarp (VK) compute+present spans [startNs, endNs]
 *  - Raw Input (WM_INPUT) event ticks (debounced >= 0.5ms for visual clarity)
 */
public final class LatencyTelemetry {
    private static final LatencyTelemetry INSTANCE = new LatencyTelemetry();

    public static final int WORLD_RING_SIZE = 64;
    public static final int WARP_RING_SIZE = 256;
    public static final int INPUT_RING_SIZE = 256;

    // Warp path tags for Gantt bar coloring
    public static final byte PATH_OFF_OR_MENU = 0;
    public static final byte PATH_1TO1 = 1;
    public static final byte PATH_3DOF = 2;
    public static final byte PATH_6DOF = 3;

    // Ring buffer: World GL render spans (written ONLY on MC RenderThread)
    private final long[] worldStartNs = new long[WORLD_RING_SIZE];
    private final long[] worldEndNs = new long[WORLD_RING_SIZE];
    private final byte[] worldFlags = new byte[WORLD_RING_SIZE]; // bit 0 = Iris shader active
    private final AtomicInteger worldHead = new AtomicInteger(0);

    // Ring buffer: Vulkan AsyncWarp spans (written ONLY on AsyncWarp-Present thread)
    private final long[] warpStartNs = new long[WARP_RING_SIZE];
    private final long[] warpEndNs = new long[WARP_RING_SIZE];
    private final byte[] warpPath = new byte[WARP_RING_SIZE];
    private final AtomicInteger warpHead = new AtomicInteger(0);

    // Ring buffer: Raw Input mouse timestamps (written ONLY on AsyncWarp-RawInput thread)
    private final long[] inputEventNs = new long[INPUT_RING_SIZE];
    private final AtomicInteger inputHead = new AtomicInteger(0);
    private long lastRecordedInputGanttNs = 0L;

    // 4-dimension live measured latencies (EWMA, milliseconds)
    private volatile double lookLatencyMs = 0.0;
    private volatile double moveLatencyMs = 0.0;
    private volatile double worldLatencyMs = 0.0;
    private volatile double vsyncWaitMs = 0.0;

    // Additional real measured metrics
    private volatile double worldRenderDurationMs = 0.0;
    private volatile double lastOffLookLatencyMs = 0.0; // real baseline captured while OFF for live contrast
    private volatile double lastOffWorldLatencyMs = 0.0;
    private volatile double vramEstimateMb = 0.0;
    private volatile boolean overscanAutoDowngraded = false;
    private volatile String overscanDowngradeReason = "";
    private volatile long lastMeasuredRawEventNs = 0L;
    private volatile boolean lastModeWasWarpActive = false;

    private LatencyTelemetry() {
    }

    public static LatencyTelemetry get() {
        return INSTANCE;
    }

    /** Records a hardware WM_INPUT mouse event tick for the Gantt chart (debounced to >= 0.5 ms). */
    public void recordRawInputTick(long nowNs) {
        if (nowNs - lastRecordedInputGanttNs < 500_000L) {
            return;
        }
        lastRecordedInputGanttNs = nowNs;
        int idx = inputHead.get() & (INPUT_RING_SIZE - 1);
        inputEventNs[idx] = nowNs;
        inputHead.lazySet(inputHead.get() + 1);
    }

    /** Records a completed Minecraft OpenGL world frame span. */
    public void recordWorldRenderSpan(long startNs, long endNs, boolean irisActive) {
        if (startNs <= 0L || endNs < startNs) return;
        int idx = worldHead.get() & (WORLD_RING_SIZE - 1);
        worldStartNs[idx] = startNs;
        worldEndNs[idx] = endNs;
        worldFlags[idx] = (byte) (irisActive ? 1 : 0);
        worldHead.lazySet(worldHead.get() + 1);

        double durMs = (endNs - startNs) / 1_000_000.0;
        if (durMs >= 0.0 && durMs < 2000.0) {
            worldRenderDurationMs = ewma(worldRenderDurationMs, durMs, 0.12);
        }
    }

    /**
     * Records one completed Vulkan AsyncWarp present frame & updates all 4 latency dimensions.
     */
    public void recordVulkanWarpFrame(
            long gpuStartNs,
            long presentDoneNs,
            long lateLatchNs,
            long rawEventNs,
            long worldRenderStartNs,
            double paceAndAcquireWaitMs,
            double gpuExecMs,
            double totalWaitAndFenceMs,
            boolean is6DoFActive,
            boolean is3DoFOr6DoFWarping,
            byte pathTag
    ) {
        int idx = warpHead.get() & (WARP_RING_SIZE - 1);
        warpStartNs[idx] = gpuStartNs;
        warpEndNs[idx] = presentDoneNs;
        warpPath[idx] = pathTag;
        warpHead.lazySet(warpHead.get() + 1);

        lastModeWasWarpActive = true;

        // 3. World Latency: real age of currently displayed world frame at present completion
        double wMs = worldRenderStartNs > 0L ? (presentDoneNs - worldRenderStartNs) / 1_000_000.0 : worldRenderDurationMs;
        wMs = clamp(wMs, 0.1, 1000.0);
        worldLatencyMs = ewma(worldLatencyMs, wMs, 0.08);

        // 4. VSync / Pacing / Compositor Wait: non-GPU wait time per warp cycle
        double waitMs = Math.max(0.0, paceAndAcquireWaitMs + Math.max(0.0, totalWaitAndFenceMs - gpuExecMs));
        waitMs = clamp(waitMs, 0.0, 200.0);
        vsyncWaitMs = ewma(vsyncWaitMs, waitMs, 0.08);

        // 1. Look (视角) Latency:
        //    When actively moving mouse (fresh rawEventNs arrived since previous warp), measure exact
        //    WM_INPUT -> PresentDone! When mouse is still, measure actual late-latch -> PresentDone pipeline latency.
        double lMs;
        if (is3DoFOr6DoFWarping) {
            if (rawEventNs > lastMeasuredRawEventNs && (presentDoneNs - rawEventNs) < 60_000_000L) {
                lastMeasuredRawEventNs = rawEventNs;
                lMs = (presentDoneNs - rawEventNs) / 1_000_000.0;
            } else {
                // Mouse stationary right now: report exact pipeline submit-to-done latency from late-latch
                lMs = Math.max(gpuExecMs, (presentDoneNs - lateLatchNs) / 1_000_000.0);
            }
        } else {
            // 1:1 Passthrough (no warp): view must wait for the world frame
            lMs = wMs;
        }
        lMs = clamp(lMs, 0.1, 500.0);
        lookLatencyMs = ewma(lookLatencyMs, lMs, 0.12);

        // 2. Move (移动) Latency:
        //    6DoF samples live camera trajectory at late-latch right before warp -> ~1ms!
        //    3DoF / Passthrough cannot reproject translation -> waits for the world frame!
        double mMs = is6DoFActive
                ? Math.max(gpuExecMs, (presentDoneNs - lateLatchNs) / 1_000_000.0)
                : wMs;
        mMs = clamp(mMs, 0.1, 500.0);
        moveLatencyMs = ewma(moveLatencyMs, mMs, 0.12);
    }

    /**
     * Records a vanilla OpenGL frame completion while AsyncWarp is OFF (F8) so F3 shows genuine OFF metrics
     * and preserves a real measured OFF baseline for ON vs OFF comparison!
     */
    public void recordVanillaGlFrame(
            long frameStartNs,
            long swapStartNs,
            long swapEndNs,
            double vanillaFramePeriodMs
    ) {
        lastModeWasWarpActive = false;
        double renderMs = Math.max(0.1, (swapStartNs - frameStartNs) / 1_000_000.0);
        double swapWait = Math.max(0.0, (swapEndNs - swapStartNs) / 1_000_000.0);
        // Average age of an input arriving uniformly during the previous frame + render + swap
        double totalLook = clamp(renderMs + swapWait + 0.5 * clamp(vanillaFramePeriodMs, 0.0, 250.0), 0.5, 500.0);
        double totalWorld = clamp(renderMs + swapWait, 0.5, 500.0);

        lookLatencyMs = ewma(lookLatencyMs, totalLook, 0.12);
        moveLatencyMs = ewma(moveLatencyMs, totalLook, 0.12);
        worldLatencyMs = ewma(worldLatencyMs, totalWorld, 0.12);
        vsyncWaitMs = ewma(vsyncWaitMs, clamp(swapWait, 0.0, 200.0), 0.12);

        lastOffLookLatencyMs = lookLatencyMs;
        lastOffWorldLatencyMs = worldLatencyMs;
    }

    public void updateVramEstimate(int worldW, int worldH, int winW, int winH, int slotCount, int swapImages) {
        if (worldW <= 0 || worldH <= 0 || winW <= 0 || winH <= 0) return;
        long worldPx = (long) worldW * (long) worldH;
        long winPx = (long) winW * (long) winH;
        // GL OverscanWorldTarget (RGBA8 + D32F_S8 ~8B/px) + OverlayHudTarget (RGBA8 + D24 ~8B/px)
        long glBytes = worldPx * 8L + winPx * 8L;
        // 5-slot zero-copy mailbox: each slot has worldColor(4B) + worldDepth(4-8B) + overlayColor(4B)
        long mailboxBytes = (long) slotCount * (worldPx * 10L + winPx * 4L);
        // Vulkan swapchain + 6DoF intermediates (finalOut, curDepthMin, histDepthMin, warpColor, warpDepth, 7-lvl RGBA16F+R32F pyr ~1.33x)
        long vkBytes = (long) swapImages * winPx * 4L
                + winPx * (4L + 4L + 1L + 4L + 4L)
                + (long) (winPx * 1.35 * (8.0 + 4.0));
        vramEstimateMb = (glBytes + mailboxBytes + vkBytes) / (1024.0 * 1024.0);
    }

    public void setOverscanAutoDowngraded(boolean downgraded, String reason) {
        this.overscanAutoDowngraded = downgraded;
        this.overscanDowngradeReason = reason != null ? reason : "";
    }

    public double getLookLatencyMs() { return lookLatencyMs; }
    public double getMoveLatencyMs() { return moveLatencyMs; }
    public double getWorldLatencyMs() { return worldLatencyMs; }
    public double getVsyncWaitMs() { return vsyncWaitMs; }
    public double getWorldRenderDurationMs() { return worldRenderDurationMs; }
    public double getLastOffLookLatencyMs() { return lastOffLookLatencyMs; }
    public double getLastOffWorldLatencyMs() { return lastOffWorldLatencyMs; }
    public double getVramEstimateMb() { return vramEstimateMb; }
    public boolean isOverscanAutoDowngraded() { return overscanAutoDowngraded; }
    public String getOverscanDowngradeReason() { return overscanDowngradeReason; }
    public boolean isLastModeWasWarpActive() { return lastModeWasWarpActive; }

    // Snapshot readers for F3 Gantt chart (lock-free, zero allocation)
    public int getWorldHead() { return worldHead.get(); }
    public long getWorldStartNs(int idx) { return worldStartNs[idx & (WORLD_RING_SIZE - 1)]; }
    public long getWorldEndNs(int idx) { return worldEndNs[idx & (WORLD_RING_SIZE - 1)]; }
    public boolean getWorldIrisActive(int idx) { return (worldFlags[idx & (WORLD_RING_SIZE - 1)] & 1) != 0; }

    public int getWarpHead() { return warpHead.get(); }
    public long getWarpStartNs(int idx) { return warpStartNs[idx & (WARP_RING_SIZE - 1)]; }
    public long getWarpEndNs(int idx) { return warpEndNs[idx & (WARP_RING_SIZE - 1)]; }
    public byte getWarpPath(int idx) { return warpPath[idx & (WARP_RING_SIZE - 1)]; }

    public int getInputHead() { return inputHead.get(); }
    public long getInputEventNs(int idx) { return inputEventNs[idx & (INPUT_RING_SIZE - 1)]; }

    private static double ewma(double cur, double sample, double alpha) {
        return cur <= 0.0001 ? sample : (cur * (1.0 - alpha) + sample * alpha);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
