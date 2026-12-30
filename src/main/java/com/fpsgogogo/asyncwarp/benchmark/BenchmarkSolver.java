package com.fpsgogogo.asyncwarp.benchmark;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.UpscaleMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure mathematical decision engine for the AsyncWarp auto-benchmark wizard.
 *
 * Supports two overscan selection strategies:
 *  - {@link OverscanStrategy#PURE_OOB} (default, Recommended): Pure out-of-bounds edge-stretch
 *    minimization (edgeArtifact = oob, no disocclusion weight, no dropFrac > 35% relative penalty).
 *    Native FPS drops are still physically priced in via dt = 1.55 / effectiveFps inside OOB.
 *  - {@link OverscanStrategy#BALANCED_FPS}: Composite model combining 72% OOB + 28% 6DoF
 *    disocclusion artifact plus the relative dropFrac > 35% penalty to preserve native world FPS.
 *
 * Both strategies share:
 *  - Frame-time stability & warp VBlank health (6% weight)
 *  - Safety guardrails: VSync lock-break / <24 FPS cliff guard, VRAM soft penalty (72%-90%, up to -0.30),
 *    and hard veto (>90% VRAM, low headroom, OOM, spill cliff)
 */
public final class BenchmarkSolver {
    // 4-speed realistic angular velocity distribution (deg/s) — avoids premature -100% OOB saturation at +10%
    private static final double[] TURN_OMEGAS_DEG_S = {70.0, 160.0, 290.0, 450.0};
    private static final double[] TURN_WEIGHTS = {0.22, 0.36, 0.28, 0.14};

    public static final double WEIGHT_FPS = 0.00;
    public static final double WEIGHT_EDGE = 0.94;
    public static final double WEIGHT_STABILITY = 0.06;
    public static final double WEIGHT_VRAM_PENALTY = 0.30;
    private static final double OVERSCAN_TIEBREAK_PENALTY_PER_PCT = 0.00020;
    private static final double WINNER_MIN_SCORE_MARGIN = 0.001;
    private static final double STABILITY_DRIFT_DEADBAND = 0.03;
    private static final double STABILITY_MISS_DEADBAND = 0.01;

    private static final double EDGE_WEIGHT_OOB = 0.72;
    private static final double EDGE_WEIGHT_DISOCC = 0.28;

    private static final double VRAM_SOFT_START = 0.72;
    private static final double VRAM_HARD_LIMIT = 0.90;
    private static final double VRAM_MIN_HEADROOM_MB = 400.0;
    private static final double VRAM_MIN_HEADROOM_FRAC = 0.08;

    private static final double SPILL_CLIFF_DROP = 0.28;
    private static final double SPILL_CLIFF_P95_RATIO = 1.45;

    private BenchmarkSolver() {
    }

    public static final class SampleMetrics {
        public final int scalePct;
        public final int overscanPct;
        public final double nativeFps;
        public final double medianFrameMs;
        public final double p95FrameMs;
        public final double frameCv;
        public final double worldRenderMs;
        public final double warpGpuMs;
        public final long missedVBlanksDelta;
        public final long warpFramesDelta;
        public final VramSnapshot peakVram;
        public final boolean oomDowngraded;
        public final int sampleCount;

        public SampleMetrics(
                int scalePct,
                int overscanPct,
                double nativeFps,
                double medianFrameMs,
                double p95FrameMs,
                double frameCv,
                double worldRenderMs,
                double warpGpuMs,
                long missedVBlanksDelta,
                long warpFramesDelta,
                VramSnapshot peakVram,
                boolean oomDowngraded,
                int sampleCount
        ) {
            this.scalePct = scalePct;
            this.overscanPct = overscanPct;
            this.nativeFps = Math.max(0.5, nativeFps);
            this.medianFrameMs = Math.max(0.1, medianFrameMs);
            this.p95FrameMs = Math.max(this.medianFrameMs, p95FrameMs);
            this.frameCv = Math.max(0.0, frameCv);
            this.worldRenderMs = Math.max(0.0, worldRenderMs);
            this.warpGpuMs = Math.max(0.0, warpGpuMs);
            this.missedVBlanksDelta = Math.max(0L, missedVBlanksDelta);
            this.warpFramesDelta = Math.max(0L, warpFramesDelta);
            this.peakVram = peakVram != null ? peakVram : new VramSnapshot(0, 0, 0, VramSnapshot.Source.ESTIMATE);
            this.oomDowngraded = oomDowngraded;
            this.sampleCount = Math.max(0, sampleCount);
        }
    }

    public enum VsyncStatus {
        LOCKED,
        MARGINAL,
        WARP_ASSISTED
    }

    public enum OverscanStrategy {
        /** Default (Recommended): pure OOB edge-stretch minimization without disocc or dropFrac>35% penalties. */
        PURE_OOB,
        /** Balanced: 72% OOB + 28% disocc + dropFrac>35% penalty to preserve native world FPS. */
        BALANCED_FPS
    }

    public static final class OverscanEval {
        public final SampleMetrics sample;
        public final double effectiveFps;
        public final boolean vetoed;
        public final String vetoReason;
        public final VsyncStatus vsyncStatus;
        public final double totalScore;
        public final double fpsScore;
        public final double edgeQualityScore;
        public final double oobArtifact;
        public final double disoccArtifact;
        public final double stabilityScore;
        public final double vramPenalty;
        public final double lowFpsPenalty;
        public final double fpsDeltaVsZeroPct;
        public final double vramDeltaMb;
        public final double oobReductionVsZeroPct;

        public OverscanEval(
                SampleMetrics sample,
                boolean vetoed,
                String vetoReason,
                VsyncStatus vsyncStatus,
                double totalScore,
                double fpsScore,
                double edgeQualityScore,
                double oobArtifact,
                double disoccArtifact,
                double stabilityScore,
                double vramPenalty,
                double lowFpsPenalty,
                double fpsDeltaVsZeroPct,
                double vramDeltaMb,
                double oobReductionVsZeroPct
        ) {
            this(sample, vetoed, vetoReason, vsyncStatus, totalScore, fpsScore, edgeQualityScore,
                    oobArtifact, disoccArtifact, stabilityScore, vramPenalty, lowFpsPenalty,
                    fpsDeltaVsZeroPct, vramDeltaMb, oobReductionVsZeroPct,
                    sample != null ? sample.nativeFps : 0.5);
        }

        public OverscanEval(
                SampleMetrics sample,
                boolean vetoed,
                String vetoReason,
                VsyncStatus vsyncStatus,
                double totalScore,
                double fpsScore,
                double edgeQualityScore,
                double oobArtifact,
                double disoccArtifact,
                double stabilityScore,
                double vramPenalty,
                double lowFpsPenalty,
                double fpsDeltaVsZeroPct,
                double vramDeltaMb,
                double oobReductionVsZeroPct,
                double effectiveFps
        ) {
            this.sample = sample;
            this.effectiveFps = Math.max(0.5, effectiveFps);
            this.vetoed = vetoed;
            this.vetoReason = vetoReason != null ? vetoReason : "";
            this.vsyncStatus = vsyncStatus != null ? vsyncStatus : VsyncStatus.WARP_ASSISTED;
            this.totalScore = totalScore;
            this.fpsScore = fpsScore;
            this.edgeQualityScore = edgeQualityScore;
            this.oobArtifact = oobArtifact;
            this.disoccArtifact = disoccArtifact;
            this.stabilityScore = stabilityScore;
            this.vramPenalty = vramPenalty;
            this.lowFpsPenalty = lowFpsPenalty;
            this.fpsDeltaVsZeroPct = fpsDeltaVsZeroPct;
            this.vramDeltaMb = vramDeltaMb;
            this.oobReductionVsZeroPct = oobReductionVsZeroPct;
        }
    }

    public static final class ModeRecommendation {
        public final boolean shadersActive;
        public final String shaderPackName;
        public final BenchmarkPreset chosenPreset;
        public final int chosenOverscan;
        public final boolean cpuBound;
        public final boolean highVarianceWarning;
        public final List<SampleMetrics> scaleSamples;
        public final List<OverscanEval> overscanEvals;
        public final OverscanEval bestEval;
        public final OverscanEval zeroEval;
        public final String summaryReasonKey;
        public final Object[] summaryReasonArgs;
        public final OverscanStrategy strategy;

        public ModeRecommendation(
                boolean shadersActive,
                String shaderPackName,
                BenchmarkPreset chosenPreset,
                int chosenOverscan,
                boolean cpuBound,
                boolean highVarianceWarning,
                List<SampleMetrics> scaleSamples,
                List<OverscanEval> overscanEvals,
                OverscanEval bestEval,
                OverscanEval zeroEval,
                String summaryReasonKey,
                Object[] summaryReasonArgs
        ) {
            this(shadersActive, shaderPackName, chosenPreset, chosenOverscan, cpuBound, highVarianceWarning,
                    scaleSamples, overscanEvals, bestEval, zeroEval, summaryReasonKey, summaryReasonArgs,
                    OverscanStrategy.PURE_OOB);
        }

        public ModeRecommendation(
                boolean shadersActive,
                String shaderPackName,
                BenchmarkPreset chosenPreset,
                int chosenOverscan,
                boolean cpuBound,
                boolean highVarianceWarning,
                List<SampleMetrics> scaleSamples,
                List<OverscanEval> overscanEvals,
                OverscanEval bestEval,
                OverscanEval zeroEval,
                String summaryReasonKey,
                Object[] summaryReasonArgs,
                OverscanStrategy strategy
        ) {
            this.shadersActive = shadersActive;
            this.shaderPackName = shaderPackName != null ? shaderPackName : "";
            this.chosenPreset = chosenPreset;
            this.chosenOverscan = chosenOverscan;
            this.cpuBound = cpuBound;
            this.highVarianceWarning = highVarianceWarning;
            this.scaleSamples = scaleSamples;
            this.overscanEvals = overscanEvals;
            this.bestEval = bestEval;
            this.zeroEval = zeroEval;
            this.summaryReasonKey = summaryReasonKey;
            this.summaryReasonArgs = summaryReasonArgs != null ? summaryReasonArgs : new Object[0];
            this.strategy = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        }
    }

    public static final class CombinedRecommendation {
        public final ModeRecommendation shaderResult;
        public final ModeRecommendation noShaderResult;
        public final int finalRenderScalePct;
        public final boolean finalApplyScaleOnlyWithShaders;
        public final UpscaleMode finalUpscaleMode;
        public final float finalSharpness;
        public final boolean finalSharpenAtNative;
        public final int finalOverscanPercent;
        public final int finalShaderOverscanPercent; // -1 if unified / no-shader-only
        public final float finalMotionBlurStrength;

        public CombinedRecommendation(
                ModeRecommendation shaderResult,
                ModeRecommendation noShaderResult,
                int finalRenderScalePct,
                boolean finalApplyScaleOnlyWithShaders,
                UpscaleMode finalUpscaleMode,
                float finalSharpness,
                boolean finalSharpenAtNative,
                int finalOverscanPercent,
                int finalShaderOverscanPercent,
                float finalMotionBlurStrength
        ) {
            this.shaderResult = shaderResult;
            this.noShaderResult = noShaderResult;
            this.finalRenderScalePct = finalRenderScalePct;
            this.finalApplyScaleOnlyWithShaders = finalApplyScaleOnlyWithShaders;
            this.finalUpscaleMode = finalUpscaleMode;
            this.finalSharpness = finalSharpness;
            this.finalSharpenAtNative = finalSharpenAtNative;
            this.finalOverscanPercent = finalOverscanPercent;
            this.finalShaderOverscanPercent = finalShaderOverscanPercent;
            this.finalMotionBlurStrength = Math.max(0.0f, Math.min(1.0f, finalMotionBlurStrength));
        }
    }

    public static final class ScaleDecision {
        public final BenchmarkPreset chosenPreset;
        public final boolean cpuBound;

        public ScaleDecision(BenchmarkPreset chosenPreset, boolean cpuBound) {
            this.chosenPreset = chosenPreset;
            this.cpuBound = cpuBound;
        }
    }

    public static final class TrimmedStats {
        public final double trimmedFps;
        public final double medianMs;
        public final double p95Ms;
        public final double cv;

        public TrimmedStats(double trimmedFps, double medianMs, double p95Ms, double cv) {
            this.trimmedFps = trimmedFps;
            this.medianMs = medianMs;
            this.p95Ms = p95Ms;
            this.cv = cv;
        }
    }

    /**
     * Computes robust wall-clock-faithful frame statistics:
     *  - medianMs and p95Ms reflect ALL samples (no hiding real periodic frames).
     *  - meanMs/trimmedFps rejects only extreme stall/GC spikes (> max(150ms, 5 * medianMs)),
     *    preserving normal 20Hz MC tick frames so reported FPS matches true wall-clock worldFps.
     */
    public static TrimmedStats computeTrimmedStats(double[] intervalsMs) {
        if (intervalsMs == null || intervalsMs.length == 0) {
            return new TrimmedStats(1.0, 1000.0, 1000.0, 0.0);
        }
        double[] sorted = intervalsMs.clone();
        Arrays.sort(sorted);
        int n = sorted.length;

        double medianMs = (n & 1) == 1
                ? sorted[n / 2]
                : 0.5 * (sorted[n / 2 - 1] + sorted[n / 2]);
        medianMs = Math.max(0.1, medianMs);
        int p95Idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(0.95 * n) - 1));
        double p95Ms = Math.max(medianMs, sorted[p95Idx]);

        double stallLimitMs = Math.max(50.0, medianMs * 5.0);
        int keepCount = 0;
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            double v = Math.max(0.1, sorted[i]);
            if (v <= stallLimitMs) {
                sum += v;
                keepCount++;
            }
        }
        boolean useFiltered = keepCount >= Math.max(1, (n + 1) / 2);
        if (!useFiltered) {
            sum = 0.0;
            keepCount = n;
            for (int i = 0; i < n; i++) {
                sum += Math.max(0.1, sorted[i]);
            }
        }
        double meanMs = sum / Math.max(1, keepCount);
        double varSum = 0.0;
        for (int i = 0; i < n; i++) {
            double v = Math.max(0.1, sorted[i]);
            if (useFiltered && v > stallLimitMs) continue;
            double d = v - meanMs;
            varSum += d * d;
        }
        double stdMs = keepCount > 1 ? Math.sqrt(varSum / (keepCount - 1)) : 0.0;
        double cv = meanMs > 1e-4 ? stdMs / meanMs : 0.0;
        double trimmedFps = 1000.0 / Math.max(0.1, meanMs);
        return new TrimmedStats(trimmedFps, medianMs, p95Ms, cv);
    }

    /**
     * Evaluates the out-of-bounds edge smear artifact (0..1, lower is better).
     */
    public static double computeOobArtifact(
            int overscanPct,
            double effectiveFps,
            double verticalFovDeg,
            int winW,
            int winH
    ) {
        double halfFovV = Math.toRadians(clamp(verticalFovDeg, 30.0, 120.0) * 0.5);
        double aspect = clamp((double) Math.max(1, winW) / Math.max(1, winH), 1.0, 3.5);
        double tanHalfH = aspect * Math.tan(halfFovV);
        double halfFovH = Math.atan(tanHalfH);

        double dtSec = clamp(1.55 / Math.max(1.0, effectiveFps), 0.005, 0.25);
        double deltaStrafeFov = Math.min(0.08, 0.45 * dtSec);
        double oFrac = Math.max(0.0, overscanPct) / 100.0;

        double weightedOob = 0.0;
        double maxAngle = Math.toRadians(86.0);
        for (int i = 0; i < TURN_OMEGAS_DEG_S.length; i++) {
            double dTheta = Math.toRadians(TURN_OMEGAS_DEG_S[i] * dtSec);
            double angle = Math.min(maxAngle, halfFovH + dTheta);
            double mReq = (Math.tan(angle) / tanHalfH) - 1.0 + deltaStrafeFov;
            double strip = Math.max(0.0, 1.0 - (1.0 + oFrac) / (1.0 + Math.max(0.0, mReq)));
            weightedOob += TURN_WEIGHTS[i] * strip;
        }
        return clamp(weightedOob, 0.0, 1.0);
    }

    /**
     * Internal 6DoF disocclusion edge artifact (0..1, lower is better).
     * Overscan CANNOT fix this; only higher native FPS shrinks it.
     */
    public static double computeDisoccArtifact(double effectiveFps) {
        double dtSec = clamp(1.55 / Math.max(1.0, effectiveFps), 0.005, 0.25);
        return clamp(1.0 - Math.exp(-10.0 * dtSec), 0.0, 1.0);
    }

    /**
     * VSync-capped FPS score relative to monitor refresh rate (measured FPS <= 1.00 * hz):
     *  - Below 0.97*hz: log perceptual curve scaling up to 0.97
     *  - >= 0.97*hz (VSync locked): 0.97..1.00 based on tick-tolerant p95 frame-deadline adherence
     *    (accounts for normal 20Hz MC clientTick overhead ~3-4ms on ~12.5% of frames at 165Hz).
     */
    public static double computeFpsScore(double nativeFps, double p95FrameMs, double monitorHz) {
        double hz = Math.max(30.0, monitorHz);
        double lockThresh = hz * 0.97;
        double budgetMs = 1000.0 / hz;
        if (nativeFps < lockThresh) {
            return 0.97 * (Math.log1p(Math.max(1.0, nativeFps) / 12.0) / Math.log1p(lockThresh / 12.0));
        }
        double p95Base = Math.max(budgetMs * 1.45, budgetMs + 3.0);
        double p95Over = Math.max(0.0, (p95FrameMs / p95Base) - 1.0);
        double lockQuality = Math.exp(-1.2 * p95Over);
        return 0.97 + 0.03 * lockQuality;
    }

    public static double computeFpsScore(double nativeFps, double monitorHz) {
        return computeFpsScore(nativeFps, 1000.0 / Math.max(1.0, nativeFps), monitorHz);
    }

    /**
     * Combined VSync lock-break penalty and low-FPS cliff guard for VSync-capped benchmarks.
     * Defaults to {@link OverscanStrategy#PURE_OOB} (no relative dropFrac > 35% penalty).
     */
    public static double computeVsyncAndLowFpsPenalty(double nativeFps, double zeroFps, double monitorHz) {
        return computeVsyncAndLowFpsPenalty(nativeFps, zeroFps, monitorHz, OverscanStrategy.PURE_OOB);
    }

    public static double computeVsyncAndLowFpsPenalty(
            double nativeFps,
            double zeroFps,
            double monitorHz,
            OverscanStrategy strategy
    ) {
        OverscanStrategy eff = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        double hz = Math.max(30.0, monitorHz);
        double pen = 0.0;
        // VSync lock-break penalty when 0% locks full refresh rate but higher overscan breaks lock
        if (zeroFps >= hz * 0.97 && nativeFps < hz * 0.94) {
            pen += clamp(0.16 * ((hz * 0.94 - nativeFps) / (hz * 0.20)), 0.0, 0.24);
        }
        // Absolute low-FPS protection
        if (zeroFps >= 28.0 && nativeFps < 24.0) {
            pen += 0.15 * ((24.0 - nativeFps) / 10.0);
        }
        // Relative drop guard strictly below VSync ceiling (BALANCED_FPS only)
        if (eff == OverscanStrategy.BALANCED_FPS && nativeFps < hz * 0.97 && zeroFps > 1.0) {
            double refFps = Math.min(zeroFps, hz);
            double dropFrac = Math.max(0.0, 1.0 - nativeFps / refFps);
            if (dropFrac > 0.35) {
                pen += 0.25 * (dropFrac - 0.35);
            }
        }
        return pen;
    }

    public static double computeLowFpsPenalty(double nativeFps, double zeroFps) {
        return computeVsyncAndLowFpsPenalty(nativeFps, zeroFps, 165.0);
    }

    public static VsyncStatus classifyVsyncStatus(double nativeFps, double p95FrameMs, double monitorHz) {
        double hz = Math.max(30.0, monitorHz);
        double budgetMs = 1000.0 / hz;
        double p95LockLimit = Math.max(budgetMs * 1.75, budgetMs + 4.5);
        if (nativeFps >= hz * 0.97 && p95FrameMs <= p95LockLimit) return VsyncStatus.LOCKED;
        if (nativeFps >= hz * 0.90) return VsyncStatus.MARGINAL;
        return VsyncStatus.WARP_ASSISTED;
    }

    public static VsyncStatus classifyVsyncStatus(double nativeFps, double monitorHz) {
        return classifyVsyncStatus(nativeFps, 1000.0 / Math.max(1.0, nativeFps), monitorHz);
    }

    /**
     * Macro-drift stability + Vulkan warp VBlank health (immune to single-frame GC spikes).
     * Applies noise deadbands so normal sampling jitter does not perturb tie-breaks.
     */
    public static double computeStabilityScoreFromRate(double macroDrift, double missRate) {
        double excessDrift = Math.max(0.0, macroDrift - STABILITY_DRIFT_DEADBAND);
        double driftScore = Math.exp(-3.5 * excessDrift);
        double excessMiss = Math.max(0.0, missRate - STABILITY_MISS_DEADBAND);
        double warpHealth = Math.max(0.0, 1.0 - excessMiss * 4.0);
        return 0.60 * driftScore + 0.40 * warpHealth;
    }

    public static double computeStabilityScore(double macroDrift, long missedVBlanks, long warpFrames) {
        double missRate = warpFrames >= 10L ? (double) missedVBlanks / warpFrames : 0.0;
        return computeStabilityScoreFromRate(macroDrift, missRate);
    }

    /**
     * Standard O(n) Pool Adjacent Violators Algorithm producing a non-decreasing sequence.
     */
    static double[] pavaNonDecreasing(double[] ys) {
        if (ys == null || ys.length == 0) return new double[0];
        if (ys.length == 1) return new double[]{ys[0]};
        double[] ws = new double[ys.length];
        Arrays.fill(ws, 1.0);
        return pavaNonDecreasingWeighted(ys, ws);
    }

    /**
     * Weighted Pool Adjacent Violators Algorithm producing a non-decreasing sequence.
     */
    static double[] pavaNonDecreasingWeighted(double[] ys, double[] ws) {
        if (ys == null || ys.length == 0) return new double[0];
        int n = ys.length;
        if (n == 1) return new double[]{ys[0]};
        double[] blockSum = new double[n];
        double[] blockW = new double[n];
        int[] blockLen = new int[n];
        int top = -1;
        for (int i = 0; i < n; i++) {
            double w = (ws != null && i < ws.length && ws[i] > 0.0 && Double.isFinite(ws[i])) ? ws[i] : 1.0;
            top++;
            blockSum[top] = ys[i] * w;
            blockW[top] = w;
            blockLen[top] = 1;
            while (top > 0) {
                double prevMean = blockSum[top - 1] / blockW[top - 1];
                double curMean = blockSum[top] / blockW[top];
                if (prevMean <= curMean) {
                    break;
                }
                blockSum[top - 1] += blockSum[top];
                blockW[top - 1] += blockW[top];
                blockLen[top - 1] += blockLen[top];
                top--;
            }
        }
        double[] out = new double[n];
        int idx = 0;
        for (int b = 0; b <= top; b++) {
            double mean = blockSum[b] / blockW[b];
            for (int k = 0; k < blockLen[b]; k++) {
                out[idx++] = mean;
            }
        }
        for (int i = 1; i < n; i++) {
            out[i] = Math.max(out[i - 1], out[i]);
        }
        return out;
    }

    /**
     * Solves a small k x k dense linear system A*x = b via Gaussian elimination with partial pivoting.
     * Returns null if the system is numerically singular.
     */
    private static double[] solveLinearSystem(double[][] a, double[] b) {
        int k = b.length;
        double[][] m = new double[k][k + 1];
        for (int r = 0; r < k; r++) {
            System.arraycopy(a[r], 0, m[r], 0, k);
            m[r][k] = b[r];
        }
        for (int col = 0; col < k; col++) {
            int piv = col;
            double maxAbs = Math.abs(m[col][col]);
            for (int r = col + 1; r < k; r++) {
                double abs = Math.abs(m[r][col]);
                if (abs > maxAbs) {
                    maxAbs = abs;
                    piv = r;
                }
            }
            if (maxAbs < 1e-12 || !Double.isFinite(maxAbs)) {
                return null;
            }
            if (piv != col) {
                double[] tmp = m[col];
                m[col] = m[piv];
                m[piv] = tmp;
            }
            double div = m[col][col];
            for (int c = col; c <= k; c++) {
                m[col][c] /= div;
            }
            for (int r = 0; r < k; r++) {
                if (r == col) continue;
                double f = m[r][col];
                if (f == 0.0) continue;
                for (int c = col; c <= k; c++) {
                    m[r][c] -= f * m[col][c];
                }
            }
        }
        double[] x = new double[k];
        for (int r = 0; r < k; r++) {
            if (!Double.isFinite(m[r][k])) {
                return null;
            }
            x[r] = m[r][k];
        }
        return x;
    }

    /**
     * Exact weighted non-decreasing convex piecewise-linear regression on frame times T(x):
     *   T(x_i) = c_0 + sum_{j} d_j * max(0, x_i - x_{j-1}),   d_j >= 0
     * Falls back to weighted PAVA when n > 10 or if degenerate.
     */
    static double[] fitConvexNonDecreasing(double[] xs, double[] ys, double[] ws) {
        if (ys == null || ys.length == 0) return new double[0];
        int n = ys.length;
        if (n == 1) return new double[]{ys[0]};
        if (xs == null || xs.length != n || n > 10) {
            return pavaNonDecreasingWeighted(ys, ws);
        }
        double[] w = new double[n];
        for (int i = 0; i < n; i++) {
            w[i] = (ws != null && i < ws.length && ws[i] > 0.0 && Double.isFinite(ws[i])) ? ws[i] : 1.0;
        }

        int[] hingeJs = new int[n - 1];
        int hingeCount = 0;
        for (int j = 1; j < n; j++) {
            if (xs[j] - xs[j - 1] > 1e-9) {
                hingeJs[hingeCount++] = j;
            }
        }
        if (hingeCount == 0) {
            return pavaNonDecreasingWeighted(ys, w);
        }

        int totalCols = 1 + hingeCount;
        double[][] basis = new double[n][totalCols];
        for (int i = 0; i < n; i++) {
            basis[i][0] = 1.0;
            for (int h = 0; h < hingeCount; h++) {
                int j = hingeJs[h];
                basis[i][1 + h] = Math.max(0.0, xs[i] - xs[j - 1]);
            }
        }

        double bestErr = Double.POSITIVE_INFINITY;
        double[] bestFit = null;
        int[] cols = new int[totalCols];
        int maskLimit = 1 << hingeCount;

        for (int mask = 0; mask < maskLimit; mask++) {
            int k = 0;
            cols[k++] = 0;
            for (int h = 0; h < hingeCount; h++) {
                if ((mask & (1 << h)) != 0) {
                    cols[k++] = 1 + h;
                }
            }
            double[][] ata = new double[k][k];
            double[] aty = new double[k];
            for (int a = 0; a < k; a++) {
                int ca = cols[a];
                double sy = 0.0;
                for (int i = 0; i < n; i++) {
                    sy += w[i] * basis[i][ca] * ys[i];
                }
                aty[a] = sy;
                for (int b = a; b < k; b++) {
                    int cb = cols[b];
                    double s = 0.0;
                    for (int i = 0; i < n; i++) {
                        s += w[i] * basis[i][ca] * basis[i][cb];
                    }
                    ata[a][b] = s;
                    ata[b][a] = s;
                }
            }
            double[] coef = solveLinearSystem(ata, aty);
            if (coef == null) continue;
            boolean valid = true;
            for (int a = 1; a < k; a++) {
                if (coef[a] < -1e-10) {
                    valid = false;
                    break;
                }
                if (coef[a] < 0.0) {
                    coef[a] = 0.0;
                }
            }
            if (!valid) continue;

            double[] fit = new double[n];
            double err = 0.0;
            for (int i = 0; i < n; i++) {
                double v = 0.0;
                for (int a = 0; a < k; a++) {
                    v += coef[a] * basis[i][cols[a]];
                }
                if (!Double.isFinite(v) || v <= 1e-6) {
                    valid = false;
                    break;
                }
                fit[i] = v;
                double d = v - ys[i];
                err += w[i] * d * d;
            }
            if (valid && err < bestErr) {
                bestErr = err;
                bestFit = fit;
            }
        }

        if (bestFit == null) {
            return pavaNonDecreasingWeighted(ys, w);
        }
        for (int i = 1; i < n; i++) {
            bestFit[i] = Math.max(bestFit[i - 1], bestFit[i]);
        }
        return bestFit;
    }

    /**
     * Converts raw measured FPS across ascending overscan factors x = 1 + overscanPct/100 into a
     * physically consistent, monotonically non-increasing FPS sequence by fitting a non-decreasing
     * convex frame-time curve T(x) = 1000 / FPS minimizing relative error.
     */
    static double[] sanitizeMonotonicFrameTimes(double[] xs, double[] rawFps) {
        if (rawFps == null || rawFps.length == 0) return new double[0];
        int n = rawFps.length;
        if (n == 1) return new double[]{Math.max(0.5, rawFps[0])};
        double[] rawT = new double[n];
        double[] ws = new double[n];
        for (int i = 0; i < n; i++) {
            double f = Math.max(0.5, rawFps[i]);
            rawT[i] = 1000.0 / f;
            ws[i] = 1.0 / (rawT[i] * rawT[i]);
        }
        double[] fitT = fitConvexNonDecreasing(xs, rawT, ws);
        double[] outFps = new double[n];
        for (int i = 0; i < n; i++) {
            outFps[i] = Math.max(0.5, 1000.0 / Math.max(0.1, fitT[i]));
            if (i > 0) {
                outFps[i] = Math.min(outFps[i - 1], outFps[i]);
            }
        }
        return outFps;
    }

    public static double computeVramPenalty(VramSnapshot vram) {
        if (vram == null) return 0.0;
        double r;
        if (vram.isMeasured()) {
            r = vram.usageRatio();
        } else if (vram.isReliableTotal() && vram.usedMb > 0.0) {
            r = vram.usedMb / (0.85 * vram.totalMb);
        } else {
            return 0.0;
        }
        if (r <= VRAM_SOFT_START) return 0.0;
        double t = clamp((r - VRAM_SOFT_START) / (VRAM_HARD_LIMIT - VRAM_SOFT_START), 0.0, 1.0);
        return t * t;
    }

    public static double computeVramPenaltyFromValues(double usedMb, double budgetMb, double totalMb, boolean measured) {
        if (measured && budgetMb > 1.0) {
            double r = usedMb / budgetMb;
            if (r <= VRAM_SOFT_START) return 0.0;
            double t = clamp((r - VRAM_SOFT_START) / (VRAM_HARD_LIMIT - VRAM_SOFT_START), 0.0, 1.0);
            return t * t;
        }
        if (!measured && totalMb > 1.0 && usedMb > 0.0) {
            double r = usedMb / (0.85 * totalMb);
            if (r <= VRAM_SOFT_START) return 0.0;
            double t = clamp((r - VRAM_SOFT_START) / (VRAM_HARD_LIMIT - VRAM_SOFT_START), 0.0, 1.0);
            return t * t;
        }
        return 0.0;
    }

    /**
     * Checks whether a given sample triggers a hard VRAM/OOM safety early-stop during ascending overscan sweep.
     * Healthy GPU-bound runs do NOT early-stop so all 6 tiers {0, 10, 20, 30, 40, 50} are measured and reported.
     */
    public static boolean shouldEarlyStopOverscan(SampleMetrics sample, SampleMetrics zeroSample) {
        return shouldEarlyStopOverscan(sample, zeroSample, zeroSample);
    }

    public static boolean shouldEarlyStopOverscan(SampleMetrics sample, SampleMetrics zeroSample, SampleMetrics prevSample) {
        if (sample.oomDowngraded) return true;
        if (sample.overscanPct > 0 && sample.peakVram.isMeasured()) {
            if (sample.peakVram.usageRatio() > VRAM_HARD_LIMIT) {
                return true;
            }
            double minHeadroom = Math.max(VRAM_MIN_HEADROOM_MB, VRAM_MIN_HEADROOM_FRAC * sample.peakVram.totalMb);
            if (sample.peakVram.freeHeadroomMb() < minHeadroom) {
                return true;
            }
        }
        if (prevSample != null && sample.overscanPct > 0 && prevSample.nativeFps > 5.0) {
            int step = sample.overscanPct - prevSample.overscanPct;
            double drop = 1.0 - (sample.nativeFps / prevSample.nativeFps);
            double p95Ratio = sample.p95FrameMs / Math.max(0.1, sample.medianFrameMs);
            if (step > 0 && step <= 20 && drop > SPILL_CLIFF_DROP && p95Ratio > SPILL_CLIFF_P95_RATIO) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the intermediate presets to probe between floor and 100% when GPU-bound.
     * Probes at most 2 intermediate presets to keep total benchmark time fast.
     */
    public static List<BenchmarkPreset> getIntermediatePresets(BenchmarkPreset floor) {
        List<BenchmarkPreset> out = new ArrayList<>();
        if (floor == null || floor == BenchmarkPreset.NATIVE_100 || floor == BenchmarkPreset.ULTRA_QUALITY_85) {
            return out;
        }
        if (floor == BenchmarkPreset.QUALITY_75) {
            out.add(BenchmarkPreset.ULTRA_QUALITY_85);
        } else if (floor == BenchmarkPreset.BALANCED_67) {
            out.add(BenchmarkPreset.QUALITY_75);
        } else if (floor == BenchmarkPreset.PERFORMANCE_50) {
            out.add(BenchmarkPreset.QUALITY_75);
            out.add(BenchmarkPreset.BALANCED_67);
        }
        return out;
    }

    /**
     * Decides whether a GPU-bound intermediate probe is warranted after testing 100% and floor.
     */
    public static boolean shouldProbeIntermediateScales(
            SampleMetrics sample100,
            SampleMetrics sampleFloor,
            BenchmarkPreset floorPreset,
            double monitorHz
    ) {
        if (floorPreset == null || floorPreset == BenchmarkPreset.NATIVE_100) return false;
        if (sample100 == null || sampleFloor == null) return false;
        if (getIntermediatePresets(floorPreset).isEmpty()) return false;

        double hz = Math.max(30.0, monitorHz);
        boolean highEnoughAt100 = sample100.nativeFps >= 0.97 * hz
                && (!sample100.peakVram.isMeasured() || sample100.peakVram.usageRatio() <= 0.80);
        if (highEnoughAt100) return false;

        boolean cpuBound = sample100.nativeFps < 0.95 * hz
                && sampleFloor.nativeFps <= sample100.nativeFps * 1.08;
        return !cpuBound;
    }

    /**
     * Chooses the optimal render scale preset at overscan=0% within [floorPreset .. 100%].
     */
    public static ScaleDecision chooseBestScale(
            BenchmarkPreset floorPreset,
            List<SampleMetrics> scaleSamples,
            double monitorHz
    ) {
        if (scaleSamples == null || scaleSamples.isEmpty()) {
            return new ScaleDecision(BenchmarkPreset.NATIVE_100, false);
        }
        double hz = Math.max(30.0, monitorHz);
        Map<Integer, SampleMetrics> byScale = new HashMap<>();
        for (SampleMetrics s : scaleSamples) {
            byScale.put(s.scalePct, s);
        }

        SampleMetrics s100 = byScale.get(BenchmarkPreset.NATIVE_100.scalePct);
        SampleMetrics sFloor = floorPreset != null ? byScale.get(floorPreset.scalePct) : null;

        if (floorPreset == null || floorPreset == BenchmarkPreset.NATIVE_100) {
            return new ScaleDecision(BenchmarkPreset.NATIVE_100, false);
        }

        if (s100 != null && sFloor != null) {
            if (s100.nativeFps >= 0.97 * hz
                    && (!s100.peakVram.isMeasured() || s100.peakVram.usageRatio() <= 0.80)) {
                return new ScaleDecision(BenchmarkPreset.NATIVE_100, false);
            }
            boolean relievesVramAtFloor = s100.peakVram.isMeasured()
                    && s100.peakVram.usageRatio() > 0.85
                    && sFloor.peakVram.isMeasured()
                    && sFloor.peakVram.usageRatio() < s100.peakVram.usageRatio() - 0.03;
            if (s100.nativeFps < 0.95 * hz
                    && sFloor.nativeFps <= s100.nativeFps * 1.08
                    && !relievesVramAtFloor) {
                return new ScaleDecision(BenchmarkPreset.NATIVE_100, true);
            }
        }

        // Filter eligible samples (>= floor scale), sorted descending from sharpest to lowest
        List<SampleMetrics> eligible = new ArrayList<>();
        for (SampleMetrics s : scaleSamples) {
            if (s.scalePct >= floorPreset.scalePct) {
                eligible.add(s);
            }
        }
        if (eligible.isEmpty()) {
            return new ScaleDecision(BenchmarkPreset.NATIVE_100, false);
        }
        eligible.sort(Comparator.comparingInt((SampleMetrics s) -> s.scalePct).reversed());

        SampleMetrics bestSample = eligible.get(0);
        double bestScore = scoreScaleSample(bestSample, hz);

        for (int i = 1; i < eligible.size(); i++) {
            SampleMetrics cand = eligible.get(i);
            double candScore = scoreScaleSample(cand, hz);

            // Diminishing-return guard: if current sharper preset is already >= 60 FPS and stepping
            // down neither unlocks VSync lock (>= 1.05*Hz) nor relieves tight VRAM (> 85%),
            // require >= +35% FPS gain before blurring the image further!
            boolean currentSmooth = bestSample.nativeFps >= 60.0;
            boolean unlocksVsync = bestSample.nativeFps < hz * 0.97 && cand.nativeFps >= hz * 0.97;
            boolean relievesVram = bestSample.peakVram.isMeasured()
                    && bestSample.peakVram.usageRatio() > 0.85
                    && cand.peakVram.isMeasured()
                    && cand.peakVram.usageRatio() < bestSample.peakVram.usageRatio() - 0.03;
            double fpsGain = bestSample.nativeFps > 0.5 ? (cand.nativeFps / bestSample.nativeFps) - 1.0 : 0.0;
            if (currentSmooth && !unlocksVsync && !relievesVram && fpsGain < 0.35) {
                continue;
            }
            if (candScore > bestScore + 1e-6) {
                bestScore = candScore;
                bestSample = cand;
            }
        }

        return new ScaleDecision(BenchmarkPreset.fromScaleNearest(bestSample.scalePct), false);
    }

    private static double scoreScaleSample(SampleMetrics s, double monitorHz) {
        double fpsScore = computeFpsScore(s.nativeFps, s.p95FrameMs, monitorHz);
        double qualityRetention = 0.55 + 0.45 * (s.scalePct / 100.0);
        double vsyncLockBonus = s.nativeFps >= monitorHz * 0.97 ? 0.06 : 0.0;
        double stabScore = computeStabilityScore(s.frameCv, s.missedVBlanksDelta, s.warpFramesDelta);
        double vramPen = computeVramPenalty(s.peakVram);
        return 0.60 * fpsScore + 0.32 * qualityRetention + 0.08 * stabScore + vsyncLockBonus - 0.25 * vramPen;
    }

    /**
     * Evaluates all measured overscan samples using {@link OverscanStrategy#PURE_OOB} by default.
     */
    public static List<OverscanEval> evaluateOverscanSamples(
            List<SampleMetrics> overscanSamples,
            double monitorHz,
            double verticalFovDeg,
            int winW,
            int winH
    ) {
        return evaluateOverscanSamples(overscanSamples, monitorHz, verticalFovDeg, winW, winH, OverscanStrategy.PURE_OOB);
    }

    /**
     * Evaluates all measured overscan samples using the requested scoring strategy.
     * Sanitizes FPS (non-decreasing convex frame-time regression) and monotone cost metrics
     * (PAVA on p95, macroDrift, VBlank miss rate, soft VRAM penalty) BEFORE applying formulas
     * so random upward FPS jitter at higher overscan can never game the decision.
     */
    public static List<OverscanEval> evaluateOverscanSamples(
            List<SampleMetrics> overscanSamples,
            double monitorHz,
            double verticalFovDeg,
            int winW,
            int winH,
            OverscanStrategy strategy
    ) {
        OverscanStrategy eff = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        List<SampleMetrics> sorted = new ArrayList<>(overscanSamples);
        sorted.sort(Comparator.comparingInt(s -> s.overscanPct));
        if (sorted.isEmpty()) {
            return new ArrayList<>();
        }

        int n = sorted.size();
        int nonOomCount = 0;
        for (SampleMetrics s : sorted) {
            if (!s.oomDowngraded) {
                nonOomCount++;
            }
        }

        double[] validXs = new double[nonOomCount];
        double[] validRawFps = new double[nonOomCount];
        double[] validRawP95 = new double[nonOomCount];
        double[] validRawDrift = new double[nonOomCount];
        double[] validRawMissRate = new double[nonOomCount];
        double[] validRawVramPen = new double[nonOomCount];
        int k = 0;
        for (SampleMetrics s : sorted) {
            if (s.oomDowngraded) continue;
            validXs[k] = 1.0 + s.overscanPct / 100.0;
            validRawFps[k] = s.nativeFps;
            validRawP95[k] = s.p95FrameMs;
            validRawDrift[k] = s.frameCv;
            validRawMissRate[k] = s.warpFramesDelta >= 10L ? (double) s.missedVBlanksDelta / s.warpFramesDelta : 0.0;
            validRawVramPen[k] = computeVramPenalty(s.peakVram);
            k++;
        }

        double[] monoFps = sanitizeMonotonicFrameTimes(validXs, validRawFps);
        double[] monoP95 = pavaNonDecreasing(validRawP95);
        double[] monoDrift = pavaNonDecreasing(validRawDrift);
        double[] monoMissRate = pavaNonDecreasing(validRawMissRate);
        double[] monoVramPen = pavaNonDecreasing(validRawVramPen);

        double[] effFps = new double[n];
        double[] effP95 = new double[n];
        double[] effDrift = new double[n];
        double[] effMissRate = new double[n];
        double[] effVramPen = new double[n];

        k = 0;
        double lastValidEffFps = -1.0;
        double lastValidP95 = 0.0;
        double lastValidDrift = 0.0;
        double lastValidMissRate = 0.0;
        double lastValidVramPen = 0.0;
        for (int i = 0; i < n; i++) {
            SampleMetrics s = sorted.get(i);
            if (!s.oomDowngraded) {
                effFps[i] = monoFps[k];
                effP95[i] = monoP95[k];
                effDrift[i] = monoDrift[k];
                effMissRate[i] = monoMissRate[k];
                effVramPen[i] = monoVramPen[k];
                lastValidEffFps = effFps[i];
                lastValidP95 = effP95[i];
                lastValidDrift = effDrift[i];
                lastValidMissRate = effMissRate[i];
                lastValidVramPen = effVramPen[i];
                k++;
            } else {
                double rawMiss = s.warpFramesDelta >= 10L ? (double) s.missedVBlanksDelta / s.warpFramesDelta : 0.0;
                double rawVramPen = computeVramPenalty(s.peakVram);
                effFps[i] = lastValidEffFps > 0.0 ? Math.min(s.nativeFps, lastValidEffFps) : s.nativeFps;
                effP95[i] = Math.max(s.p95FrameMs, lastValidP95);
                effDrift[i] = Math.max(s.frameCv, lastValidDrift);
                effMissRate[i] = Math.max(rawMiss, lastValidMissRate);
                effVramPen[i] = Math.max(rawVramPen, lastValidVramPen);
                lastValidEffFps = effFps[i];
                lastValidP95 = effP95[i];
                lastValidDrift = effDrift[i];
                lastValidMissRate = effMissRate[i];
                lastValidVramPen = effVramPen[i];
            }
        }

        int zeroIdx = 0;
        for (int i = 0; i < n; i++) {
            if (sorted.get(i).overscanPct == 0) {
                zeroIdx = i;
                break;
            }
        }

        double hz = Math.max(30.0, monitorHz);
        double zeroFps = effFps[zeroIdx];
        double zeroEffFps = Math.min(Math.max(1.0, zeroFps), hz);
        double zeroOob = computeOobArtifact(
                sorted.get(zeroIdx).overscanPct,
                zeroEffFps, verticalFovDeg, winW, winH);
        double zeroVramMb = sorted.get(zeroIdx).peakVram.usedMb;

        List<OverscanEval> evals = new ArrayList<>(n);
        SampleMetrics prev = null;
        double prevEffFps = 0.0;
        boolean cliffHit = false;

        for (int i = 0; i < n; i++) {
            SampleMetrics s = sorted.get(i);
            boolean vetoed = false;
            String vetoReason = "";

            if (s.oomDowngraded) {
                vetoed = true;
                vetoReason = "OOM";
            } else if (s.overscanPct > 0) {
                if (cliffHit) {
                    vetoed = true;
                    vetoReason = "VRAM spill cliff";
                } else if (s.peakVram.isMeasured()) {
                    double r = s.peakVram.usageRatio();
                    double minHeadroom = Math.max(VRAM_MIN_HEADROOM_MB, VRAM_MIN_HEADROOM_FRAC * s.peakVram.totalMb);
                    if (r > VRAM_HARD_LIMIT || s.peakVram.freeHeadroomMb() < minHeadroom) {
                        vetoed = true;
                        vetoReason = "VRAM > 90%";
                    }
                }
                if (!vetoed && prev != null && prevEffFps > 5.0) {
                    int step = s.overscanPct - prev.overscanPct;
                    double drop = 1.0 - (effFps[i] / prevEffFps);
                    double p95Ratio = s.p95FrameMs / Math.max(0.1, s.medianFrameMs);
                    if (step > 0 && step <= 20 && drop > SPILL_CLIFF_DROP && p95Ratio > SPILL_CLIFF_P95_RATIO) {
                        vetoed = true;
                        cliffHit = true;
                        vetoReason = "VRAM spill cliff";
                    }
                }
            }

            double fEff = Math.min(Math.max(1.0, effFps[i]), hz);
            double oob = computeOobArtifact(s.overscanPct, fEff, verticalFovDeg, winW, winH);
            double disocc = computeDisoccArtifact(fEff);
            double edgeArtifact = (eff == OverscanStrategy.PURE_OOB)
                    ? oob
                    : clamp(EDGE_WEIGHT_OOB * oob + EDGE_WEIGHT_DISOCC * disocc, 0.0, 1.0);
            double edgeQuality = 1.0 - edgeArtifact;
            double fpsScore = computeFpsScore(effFps[i], effP95[i], hz);
            double lowFpsPen = s.overscanPct > 0 ? computeVsyncAndLowFpsPenalty(effFps[i], zeroFps, hz, eff) : 0.0;
            double stabScore = computeStabilityScoreFromRate(effDrift[i], effMissRate[i]);
            double vramPen = effVramPen[i];

            double total = WEIGHT_FPS * fpsScore
                    + WEIGHT_EDGE * edgeQuality
                    + WEIGHT_STABILITY * stabScore
                    - WEIGHT_VRAM_PENALTY * vramPen
                    - lowFpsPen
                    - OVERSCAN_TIEBREAK_PENALTY_PER_PCT * s.overscanPct;

            double fpsDeltaPct = zeroFps > 0.1 ? Math.min(0.0, ((effFps[i] - zeroFps) / zeroFps) * 100.0) : 0.0;
            double vramDeltaMb = s.peakVram.usedMb - zeroVramMb;
            double oobRedPct = zeroOob > 1e-5 ? ((zeroOob - oob) / zeroOob) * 100.0 : 0.0;
            VsyncStatus vsyncStatus = classifyVsyncStatus(effFps[i], effP95[i], hz);

            evals.add(new OverscanEval(
                    s, vetoed, vetoReason, vsyncStatus,
                    total, fpsScore, edgeQuality, oob, disocc, stabScore, vramPen, lowFpsPen,
                    fpsDeltaPct, vramDeltaMb, oobRedPct, effFps[i]
            ));
            if (!vetoed) {
                prev = s;
                prevEffFps = effFps[i];
            }
        }
        return evals;
    }

    /**
     * Selects the winning recommendation strictly among REAL measured samples
     * using {@link OverscanStrategy#PURE_OOB} by default.
     */
    public static ModeRecommendation solveOverscan(
            boolean shadersActive,
            String shaderPackName,
            BenchmarkPreset chosenPreset,
            boolean cpuBound,
            List<SampleMetrics> scaleSamples,
            List<SampleMetrics> overscanSamples,
            double monitorHz,
            double verticalFovDeg,
            int winW,
            int winH
    ) {
        return solveOverscan(
                shadersActive, shaderPackName, chosenPreset, cpuBound,
                scaleSamples, overscanSamples, monitorHz, verticalFovDeg, winW, winH,
                OverscanStrategy.PURE_OOB
        );
    }

    public static ModeRecommendation solveOverscan(
            boolean shadersActive,
            String shaderPackName,
            BenchmarkPreset chosenPreset,
            boolean cpuBound,
            List<SampleMetrics> scaleSamples,
            List<SampleMetrics> overscanSamples,
            double monitorHz,
            double verticalFovDeg,
            int winW,
            int winH,
            OverscanStrategy strategy
    ) {
        OverscanStrategy eff = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        List<OverscanEval> evals = evaluateOverscanSamples(overscanSamples, monitorHz, verticalFovDeg, winW, winH, eff);
        OverscanEval zeroEval = null;
        OverscanEval bestEval = null;
        boolean highVar = false;

        for (OverscanEval ev : evals) {
            if (ev.sample.overscanPct == 0) {
                zeroEval = ev;
            }
            if (ev.sample.frameCv > 0.12) {
                highVar = true;
            }
            if (!ev.vetoed && (bestEval == null || ev.totalScore > bestEval.totalScore + WINNER_MIN_SCORE_MARGIN)) {
                bestEval = ev;
            }
        }
        if (bestEval == null && !evals.isEmpty()) {
            bestEval = zeroEval != null ? zeroEval : evals.get(0);
        }
        if (zeroEval == null) {
            zeroEval = bestEval;
        }
        int chosenOverscan = bestEval != null ? bestEval.sample.overscanPct : 0;

        String reasonKey;
        Object[] reasonArgs;
        if (bestEval == null || chosenOverscan == 0) {
            reasonKey = "screen.asyncwarp.bench.reason.zero";
            reasonArgs = new Object[]{
                    String.format(java.util.Locale.ROOT, "%.1f", zeroEval != null ? zeroEval.effectiveFps : 0.0)
            };
        } else {
            double fpsDelta = bestEval.fpsDeltaVsZeroPct;
            String fpsDeltaStr = Math.abs(fpsDelta) < 0.05
                    ? "0.0"
                    : String.format(java.util.Locale.ROOT, "%.1f", fpsDelta);
            reasonKey = "screen.asyncwarp.bench.reason.overscan";
            reasonArgs = new Object[]{
                    chosenOverscan,
                    fpsDeltaStr,
                    String.format(java.util.Locale.ROOT, "%+.0f", bestEval.vramDeltaMb),
                    String.format(java.util.Locale.ROOT, "%.0f", bestEval.oobReductionVsZeroPct)
            };
        }

        return new ModeRecommendation(
                shadersActive,
                shaderPackName,
                chosenPreset,
                chosenOverscan,
                cpuBound,
                highVar,
                new ArrayList<>(scaleSamples),
                evals,
                bestEval,
                zeroEval,
                reasonKey,
                reasonArgs,
                eff
        );
    }

    /**
     * Synthesizes shader and no-shader recommendations into final AsyncWarpConfig values
     * using Option A (separate shaderOverscanPercent when the two optimal values differ).
     */
    public static CombinedRecommendation combineResults(
            ModeRecommendation shaderResult,
            ModeRecommendation noShaderResult
    ) {
        return combineResults(shaderResult, noShaderResult, 0.0f);
    }

    public static CombinedRecommendation combineResults(
            ModeRecommendation shaderResult,
            ModeRecommendation noShaderResult,
            float chosenMotionBlurStrength
    ) {
        float mb = Float.isFinite(chosenMotionBlurStrength)
                ? Math.max(0.0f, Math.min(1.0f, chosenMotionBlurStrength))
                : 0.0f;
        if (shaderResult == null && noShaderResult == null) {
            return new CombinedRecommendation(null, null, 100, false, UpscaleMode.DG_EASU, 0.60f, false, 30, -1, mb);
        }
        if (shaderResult == null) {
            BenchmarkPreset p = noShaderResult.chosenPreset;
            return new CombinedRecommendation(
                    null, noShaderResult,
                    p.scalePct, false, p.upscaleMode, p.sharpness, p.sharpenAtNative,
                    noShaderResult.chosenOverscan, -1, mb
            );
        }
        if (noShaderResult == null) {
            BenchmarkPreset p = shaderResult.chosenPreset;
            return new CombinedRecommendation(
                    shaderResult, null,
                    p.scalePct, p != BenchmarkPreset.NATIVE_100, p.upscaleMode, p.sharpness, p.sharpenAtNative,
                    shaderResult.chosenOverscan, shaderResult.chosenOverscan, mb
            );
        }

        BenchmarkPreset sp = shaderResult.chosenPreset;
        BenchmarkPreset np = noShaderResult.chosenPreset;

        int finalScale;
        boolean scaleOnlyWithShaders;
        BenchmarkPreset activePreset;

        if (np == BenchmarkPreset.NATIVE_100 && sp != BenchmarkPreset.NATIVE_100) {
            scaleOnlyWithShaders = true;
            finalScale = sp.scalePct;
            activePreset = sp;
        } else if (np == BenchmarkPreset.NATIVE_100 && sp == BenchmarkPreset.NATIVE_100) {
            scaleOnlyWithShaders = false;
            finalScale = 100;
            activePreset = BenchmarkPreset.NATIVE_100;
        } else {
            scaleOnlyWithShaders = false;
            activePreset = (sp.scalePct <= np.scalePct) ? sp : np;
            finalScale = activePreset.scalePct;
        }

        int baseOs = noShaderResult.chosenOverscan;
        int shaderOs = (shaderResult.chosenOverscan == baseOs) ? -1 : shaderResult.chosenOverscan;

        return new CombinedRecommendation(
                shaderResult, noShaderResult,
                finalScale, scaleOnlyWithShaders,
                activePreset.upscaleMode, activePreset.sharpness, activePreset.sharpenAtNative,
                baseOs, shaderOs, mb
        );
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
