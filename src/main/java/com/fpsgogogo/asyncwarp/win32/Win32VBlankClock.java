package com.fpsgogogo.asyncwarp.win32;

import org.lwjgl.system.APIUtil;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.SharedLibrary;

/**
 * Zero-blocking Windows hardware VBlank clock sourced from DwmGetCompositionTimingInfo + QueryPerformanceCounter.
 *
 * Ported cleanly from Tythee/Minecraft-Reflex's DisplayVBlankClock:
 *  - < 1 us per call, zero heap allocation, returns (anchorNs, periodNs) in System.nanoTime() domain.
 *  - AnchorCache extrapolates modularly when DWM pauses updating qpcVBlank in DirectFlip/fullscreen.
 *  - Strictly gated by onPrimaryMonitor and refresh-rate consistency (+-3% / +-2Hz) so secondary monitors
 *    never accidentally lock onto the primary monitor's VBlank phase.
 */
public final class Win32VBlankClock {
    // DWM_TIMING_INFO uses #include <pshpack1.h> 1-byte packing (292 bytes total on x64)
    private static final int DWM_TIMING_INFO_SIZE = 292;
    private static final int OFFSET_QPC_REFRESH_PERIOD = 12;
    private static final int OFFSET_QPC_VBLANK = 28;

    private static final Object SAMPLE_LOCK = new Object();
    private static volatile boolean initialized = false;
    private static volatile boolean available = false;
    private static final AnchorCache ANCHOR_CACHE = new AnchorCache();

    private static SharedLibrary dwmapiLib = null;
    private static SharedLibrary kernel32Lib = null;
    private static long fnDwmGetCompositionTimingInfo = 0L;
    private static long fnQueryPerformanceCounter = 0L;
    private static long qpcFreq = 0L;
    private static long dwmInfoBuf = 0L;
    private static long qpcNowBuf = 0L;

    private static final class AnchorCache {
        private static final long FRESH_STALENESS_FLOOR_NS = 500_000_000L;
        private static final long COLD_SEED_MAX_STALENESS_NS = 10_000_000_000L;

        private long cachedAnchorNs = 0L;
        private long cachedPeriodNs = 0L;
        private boolean hasAnchor = false;

        void reset() {
            cachedAnchorNs = 0L;
            cachedPeriodNs = 0L;
            hasAnchor = false;
        }

        static boolean matchesExpectedRefresh(double measuredHz, double expectedRefreshHz) {
            if (measuredHz < 20.0 || measuredHz > 1000.0 || !Double.isFinite(measuredHz)) {
                return false;
            }
            if (expectedRefreshHz > 1.0 && Double.isFinite(expectedRefreshHz)) {
                double toleranceHz = Math.max(2.0, expectedRefreshHz * 0.03);
                return Math.abs(measuredHz - expectedRefreshHz) <= toleranceHz;
            }
            return true;
        }

        static long extrapolateAnchorNear(long anchorNs, long periodNs, long nowNs) {
            long steps = Math.floorDiv(nowNs - anchorNs, periodNs);
            return anchorNs + steps * periodNs;
        }

        boolean resolve(
                long nowNs,
                long rawAnchorNs,
                long periodNs,
                double expectedRefreshHz,
                boolean onPrimaryMonitor,
                long[] outAnchorAndPeriodNs
        ) {
            if (!onPrimaryMonitor) {
                reset();
                return false;
            }
            if (periodNs < 1_000_000L || periodNs > 50_000_000L) {
                return false;
            }
            double dwmHz = 1_000_000_000.0 / (double) periodNs;
            if (!matchesExpectedRefresh(dwmHz, expectedRefreshHz)) {
                reset();
                return false;
            }

            if (hasAnchor && Math.abs(periodNs - cachedPeriodNs) > Math.max(50_000L, cachedPeriodNs / 100L)) {
                reset();
            }

            long freshLimitNs = Math.max(periodNs * 4L, FRESH_STALENESS_FLOOR_NS);
            long stalenessNs = Math.abs(rawAnchorNs - nowNs);
            if (stalenessNs <= freshLimitNs) {
                cachedAnchorNs = rawAnchorNs;
                cachedPeriodNs = periodNs;
                hasAnchor = true;
                outAnchorAndPeriodNs[0] = rawAnchorNs;
                outAnchorAndPeriodNs[1] = periodNs;
                return true;
            }

            if (hasAnchor) {
                cachedPeriodNs = periodNs;
                long extrapolated = extrapolateAnchorNear(cachedAnchorNs, cachedPeriodNs, nowNs);
                cachedAnchorNs = extrapolated;
                outAnchorAndPeriodNs[0] = extrapolated;
                outAnchorAndPeriodNs[1] = cachedPeriodNs;
                return true;
            }

            if (stalenessNs <= COLD_SEED_MAX_STALENESS_NS) {
                long extrapolated = extrapolateAnchorNear(rawAnchorNs, periodNs, nowNs);
                cachedAnchorNs = extrapolated;
                cachedPeriodNs = periodNs;
                hasAnchor = true;
                outAnchorAndPeriodNs[0] = extrapolated;
                outAnchorAndPeriodNs[1] = periodNs;
                return true;
            }

            return false;
        }

        boolean extrapolateCachedOnly(
                long nowNs,
                double expectedRefreshHz,
                boolean onPrimaryMonitor,
                long[] outAnchorAndPeriodNs
        ) {
            if (!onPrimaryMonitor) {
                reset();
                return false;
            }
            if (!hasAnchor || cachedPeriodNs <= 0L) {
                return false;
            }
            double cachedHz = 1_000_000_000.0 / (double) cachedPeriodNs;
            if (!matchesExpectedRefresh(cachedHz, expectedRefreshHz)) {
                reset();
                return false;
            }
            long extrapolated = extrapolateAnchorNear(cachedAnchorNs, cachedPeriodNs, nowNs);
            cachedAnchorNs = extrapolated;
            outAnchorAndPeriodNs[0] = extrapolated;
            outAnchorAndPeriodNs[1] = cachedPeriodNs;
            return true;
        }
    }

    private Win32VBlankClock() {
    }

    private static void ensureInitialized() {
        if (initialized) return;
        synchronized (Win32VBlankClock.class) {
            if (initialized) return;
            try {
                String os = System.getProperty("os.name", "");
                if (os.regionMatches(true, 0, "Windows", 0, 7)) {
                    kernel32Lib = APIUtil.apiCreateLibrary("kernel32");
                    long fnQpf = kernel32Lib.getFunctionAddress("QueryPerformanceFrequency");
                    long fnQpc = kernel32Lib.getFunctionAddress("QueryPerformanceCounter");
                    dwmapiLib = APIUtil.apiCreateLibrary("dwmapi");
                    long fnDwm = dwmapiLib.getFunctionAddress("DwmGetCompositionTimingInfo");
                    if (fnQpf != 0L && fnQpc != 0L && fnDwm != 0L) {
                        long freqBuf = MemoryUtil.nmemCalloc(1, 8);
                        try {
                            int ok = JNI.callPI(freqBuf, fnQpf);
                            long freq = (ok != 0) ? MemoryUtil.memGetLong(freqBuf) : 0L;
                            if (freq > 0L) {
                                qpcFreq = freq;
                                fnQueryPerformanceCounter = fnQpc;
                                fnDwmGetCompositionTimingInfo = fnDwm;
                                dwmInfoBuf = MemoryUtil.nmemCalloc(1, DWM_TIMING_INFO_SIZE);
                                qpcNowBuf = MemoryUtil.nmemCalloc(1, 8);
                                MemoryUtil.memPutInt(dwmInfoBuf, DWM_TIMING_INFO_SIZE);
                                int hr = JNI.callPPI(0L, dwmInfoBuf, fnDwmGetCompositionTimingInfo);
                                if (hr == 0 && MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_REFRESH_PERIOD) > 0L) {
                                    available = true;
                                }
                            }
                        } finally {
                            MemoryUtil.nmemFree(freqBuf);
                        }
                    }
                }
            } catch (Throwable ignored) {
                available = false;
            }
            initialized = true;
        }
    }

    public static boolean isAvailable() {
        ensureInitialized();
        return available;
    }

    public static boolean sample(double expectedRefreshHz, boolean onPrimaryMonitor, long[] outAnchorAndPeriodNs) {
        if (!onPrimaryMonitor) {
            synchronized (SAMPLE_LOCK) {
                ANCHOR_CACHE.reset();
            }
            return false;
        }
        if (outAnchorAndPeriodNs == null || outAnchorAndPeriodNs.length < 2) {
            return false;
        }
        ensureInitialized();
        if (!available) {
            return false;
        }
        synchronized (SAMPLE_LOCK) {
            try {
                MemoryUtil.memPutInt(dwmInfoBuf, DWM_TIMING_INFO_SIZE);
                long tBefore = System.nanoTime();
                int qpcOk = JNI.callPI(qpcNowBuf, fnQueryPerformanceCounter);
                long tAfter = System.nanoTime();
                if (qpcOk == 0) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(tAfter, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }
                int hr = JNI.callPPI(0L, dwmInfoBuf, fnDwmGetCompositionTimingInfo);
                if (hr != 0) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(tAfter, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }
                long qpcNow = MemoryUtil.memGetLong(qpcNowBuf);
                long qpcPeriod = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_REFRESH_PERIOD);
                long qpcVBlank = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_VBLANK);
                long nanoMid = tBefore + ((tAfter - tBefore) >>> 1);
                if (qpcPeriod <= 0L || qpcVBlank <= 0L || qpcFreq <= 0L) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(nanoMid, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }

                long periodNs = Math.round((double) qpcPeriod * 1_000_000_000.0 / (double) qpcFreq);
                long deltaQpc = qpcVBlank - qpcNow;
                long deltaNs = Math.round((double) deltaQpc * 1_000_000_000.0 / (double) qpcFreq);
                long rawAnchorNs = nanoMid + deltaNs;
                return ANCHOR_CACHE.resolve(nanoMid, rawAnchorNs, periodNs, expectedRefreshHz, true, outAnchorAndPeriodNs);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }
}
