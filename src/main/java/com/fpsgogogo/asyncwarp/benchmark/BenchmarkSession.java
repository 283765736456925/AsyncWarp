package com.fpsgogogo.asyncwarp.benchmark;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.CombinedRecommendation;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.ModeRecommendation;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.OverscanStrategy;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.SampleMetrics;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.ScaleDecision;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.TrimmedStats;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector.DetectedConflict;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector.ScanReport;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.ReprojectionMode;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.UpscaleMode;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Non-blocking RenderThread state machine driving the AsyncWarp benchmark wizard.
 *
 * Guarantees:
 *  - Restore AsyncWarpConfig, CameraType and Iris on cancel/ESC and report rollback failures
 *  - Zero extra Iris reload before Pass 1 when user already previewed their chosen shaderpack
 *  - Renders notice frames before any blocking Iris.reload() call
 *  - Adaptive 2-stage sweep (Scale pruning -> Overscan 0/10/20/30/40/50% sweep with VRAM/OOM safety early-stop)
 */
public final class BenchmarkSession {
    private static final Logger LOG = AsyncWarpMod.LOGGER;

    public enum RunState {
        IDLE,
        SHADER_SWITCH_NOTICE,
        SHADER_SWITCH_EXEC,
        CHUNK_REBUILD_SETTLE,
        CONFIG_APPLY_WARMUP,
        SAMPLING,
        COMPLETE,
        FAILED
    }

    private enum PendingIrisAction {
        NONE,
        START_NO_SHADER_PASS,
        TRANSITION_TO_NO_SHADER_PASS,
        RESTORE_CHOSEN_SHADER_FINISH
    }

    private enum PassStage {
        SCALE_100,
        SCALE_FLOOR,
        SCALE_INTERMEDIATE,
        OVERSCAN_SWEEP
    }

    private static final long SETTLE_MIN_NS = 1_500_000_000L;
    private static final long SETTLE_QUIET_NS = 1_000_000_000L;
    private static final long SETTLE_MAX_NS = 6_000_000_000L;

    private static final long WARMUP_MIN_NS = 700_000_000L;
    private static final int WARMUP_MIN_FRAMES = 8;
    private static final long WARMUP_MAX_NS = 3_000_000_000L;

    private static final long SAMPLE_MIN_NS = 2_000_000_000L;
    private static final int SAMPLE_MIN_FRAMES = 20;
    private static final long SAMPLE_MAX_NS = 3_000_000_000L;
    private static final int SAMPLE_HARD_CAP_FRAMES = 720;

    private static final int[] OVERSCAN_STEPS = {10, 20, 30, 40, 50};

    public enum StabilityState {
        COLLECTING,
        MOVING,
        HITCHING,
        DRIFTING,
        STABLE
    }

    private static final int LIVE_RING_SIZE = 512;
    private static final long STAB_WINDOW_NS = 3_000_000_000L;
    private static final long STAB_MIN_SPAN_NS = 2_000_000_000L;
    private static final long STAB_BUCKET_NS = 500_000_000L;
    private static final int STAB_BUCKET_COUNT = 6;

    // Original config snapshot for 100% rollback
    private final boolean origEnabled;
    private final ReprojectionMode origReprojectionMode;
    private final int origOverscanPercent;
    private final int origShaderOverscanPercent;
    private final int origWorldRenderScalePercent;
    private final boolean origApplyScaleOnlyWithShaders;
    private final UpscaleMode origUpscaleMode;
    private final float origUpscaleSharpness;
    private final boolean origSharpenAtNative;
    private final float origMotionBlurStrength;
    private final boolean origSeparateHandHud;
    private final boolean origHistoryBackfill;
    private final boolean origPushPullHoleFill;
    private final boolean origWorldPreWarpAlign;
    private final int origTargetWarpFps;
    private final int origArtificialWorldFpsCap;
    private final CameraType origCameraType;
    private final boolean origShadersEnabled;
    private final String origShaderPackName;

    // User selections across wizard steps
    private boolean useShaders = false;
    private String selectedShaderPack = "";
    private BenchmarkPreset floorPreset = BenchmarkPreset.QUALITY_75;
    private float chosenMotionBlurStrength = 0.0f;

    // Shader conflict detection & .txt rollback snapshots (keyed by raw pack name)
    private final Map<String, IrisCompat.ShaderPackConfigSnapshot> origPackConfigSnapshots = new LinkedHashMap<>();
    private ScanReport conflictScanReport = null;
    private String conflictScannedPackName = "";
    private final Map<String, Boolean> conflictSelectedToClose = new LinkedHashMap<>();
    private final List<DetectedConflict> appliedClosedConflicts = new ArrayList<>();
    private final List<DetectedConflict> keptActiveConflicts = new ArrayList<>();
    private boolean conflictsStepCompleted = false;

    // Live 3-second macro sub-window + hitch + stillness stability monitor (for Step 1, works ON or OFF)
    private final long[] liveEndNanos = new long[LIVE_RING_SIZE];
    private final double[] liveDtMs = new double[LIVE_RING_SIZE];
    private int liveHead = 0;
    private int liveCount = 0;
    private long lastLiveFrameNs = 0L;
    private double lastPlayerX, lastPlayerY, lastPlayerZ;
    private float lastPlayerYaw, lastPlayerPitch;
    private boolean hasLastPlayerPose = false;
    private long lastPlayerMoveNanos = 0L;
    private volatile StabilityState stabilityState = StabilityState.COLLECTING;
    private volatile double liveFps = 0.0;
    private volatile double liveMacroDriftPct = 0.0;
    private volatile double liveCollectedSec = 0.0;

    // Benchmark runner state
    private RunState runState = RunState.IDLE;
    private PendingIrisAction pendingIrisAction = PendingIrisAction.NONE;
    private int noticeFramesLeft = 0;
    private String statusMessage = "";
    private String errorMessage = "";

    private boolean currentPassShaders = false;
    private long settleStartNanos = 0L;
    private long settleLastChangeNanos = 0L;
    private int settleLastRenderedSections = -1;
    private boolean settleTargetShaders = false;
    private PassStage passStage = PassStage.SCALE_100;
    private List<BenchmarkPreset> pendingIntermediates = new ArrayList<>();
    private int intermediateIdx = 0;
    private int overscanStepIdx = 0;

    private int benchWinW = 0;
    private int benchWinH = 0;

    private int activeProbeScale = 100;
    private int activeProbeOverscan = 0;
    private long probeStartNanos = 0L;
    private long lastProbeFrameNanos = 0L;
    private long sampleFirstFrameNanos = 0L;
    private long sampleLastFrameNanos = 0L;
    private int probeWarmupFrames = 0;
    private long probeWarmupFirstFrameNanos = 0L;
    private final double[] sampleIntervalsMs = new double[SAMPLE_HARD_CAP_FRAMES];
    private int sampleIntervalCount = 0;
    private double sampleWorldRenderMsSum = 0.0;
    private double sampleWarpGpuMsSum = 0.0;
    private VramSnapshot samplePeakVram = null;
    private long sampleStartMissedVBlanks = 0L;
    private long sampleStartWarpFrames = 0L;
    private boolean sampleSawOom = false;

    // Collected per-pass samples
    private final List<SampleMetrics> passScaleSamples = new ArrayList<>();
    private final List<SampleMetrics> passOverscanSamples = new ArrayList<>();
    private BenchmarkPreset passChosenPreset = BenchmarkPreset.NATIVE_100;
    private boolean passCpuBound = false;
    private SampleMetrics passZeroOverscanSample = null;
    private SampleMetrics prevOverscanSample = null;

    // Final results (both strategies pre-solved for instant A/B preview & switching)
    private OverscanStrategy chosenOverscanStrategy = OverscanStrategy.PURE_OOB;
    private ModeRecommendation shaderResultPureOob = null;
    private ModeRecommendation shaderResultBalanced = null;
    private ModeRecommendation noShaderResultPureOob = null;
    private ModeRecommendation noShaderResultBalanced = null;
    private CombinedRecommendation combinedPureOob = null;
    private CombinedRecommendation combinedBalanced = null;

    // Progress tracking
    private int completedProbes = 0;
    private int estimatedTotalProbes = 7;
    private final List<String> completedLogs = new ArrayList<>();
    private volatile VramSnapshot latestVram = null;
    private boolean finalized = false;

    private final AsyncWarpController.WorldFrameListener frameListener = new AsyncWarpController.WorldFrameListener() {
        @Override
        public void onAnyFrameCompleted(long endNanos, double worldRenderMs) {
            BenchmarkSession.this.onAnyFrameCompleted(endNanos, worldRenderMs);
        }

        @Override
        public void onWorldFrameCompleted(long endNanos, double worldRenderMs, boolean irisActive, int scalePct, int overscanPct) {
            BenchmarkSession.this.onWorldFrameCompleted(endNanos, worldRenderMs, irisActive, scalePct, overscanPct);
        }
    };

    public BenchmarkSession(Minecraft mc) {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        this.origEnabled = cfg.isEnabled();
        this.origReprojectionMode = cfg.getReprojectionMode();
        this.origOverscanPercent = cfg.getOverscanPercent();
        this.origShaderOverscanPercent = cfg.getShaderOverscanPercent();
        this.origWorldRenderScalePercent = cfg.getWorldRenderScalePercent();
        this.origApplyScaleOnlyWithShaders = cfg.isApplyScaleOnlyWithShaders();
        this.origUpscaleMode = cfg.getUpscaleMode();
        this.origUpscaleSharpness = cfg.getUpscaleSharpness();
        this.origSharpenAtNative = cfg.isSharpenAtNative();
        this.origMotionBlurStrength = cfg.getMotionBlurStrength();
        this.origSeparateHandHud = cfg.isSeparateHandHud();
        this.origHistoryBackfill = cfg.isHistoryBackfill();
        this.origPushPullHoleFill = cfg.isPushPullHoleFill();
        this.origWorldPreWarpAlign = cfg.isWorldPreWarpAlign();
        this.origTargetWarpFps = cfg.getTargetWarpFps();
        this.origArtificialWorldFpsCap = cfg.getArtificialWorldFpsCap();
        this.origCameraType = mc.options.getCameraType();
        this.origShadersEnabled = IrisCompat.isShaderPackInUse() || IrisCompat.areShadersConfiguredEnabled();
        this.origShaderPackName = IrisCompat.getConfiguredShaderPackName();

        this.selectedShaderPack = this.origShaderPackName;
        this.useShaders = IrisCompat.isIrisLoaded() && IrisCompat.isShaderPackInUse();
        this.floorPreset = BenchmarkPreset.fromScaleNearest(cfg.getWorldRenderScalePercent());
        // Motion blur always defaults to OFF (0%) in the benchmark wizard
        this.chosenMotionBlurStrength = 0.0f;

        // Suppress 4Hz JSON hot-reload while the benchmark wizard temporarily mutates config
        cfg.setHotReloadSuppressed(true);

        // Ensure first-person mode during preview/benchmarking
        if (!mc.options.getCameraType().isFirstPerson()) {
            mc.options.setCameraType(CameraType.FIRST_PERSON);
        }

        // Force live listener attachment for Step 1 stability meter
        AsyncWarpController.get().setBenchmarkFrameListener(this.frameListener);
    }

    public boolean isUseShaders() { return useShaders; }
    public void setUseShaders(boolean useShaders) { this.useShaders = useShaders && IrisCompat.isIrisLoaded(); }

    public String getSelectedShaderPack() { return selectedShaderPack; }
    public void setSelectedShaderPack(String pack) { this.selectedShaderPack = pack != null ? pack : ""; }

    public BenchmarkPreset getFloorPreset() { return floorPreset; }
    public void setFloorPreset(BenchmarkPreset preset) { this.floorPreset = preset != null ? preset : BenchmarkPreset.QUALITY_75; }

    public float getChosenMotionBlurStrength() { return chosenMotionBlurStrength; }
    public void setChosenMotionBlurStrength(float strength) {
        this.chosenMotionBlurStrength = Float.isFinite(strength) ? Math.max(0.0f, Math.min(1.0f, strength)) : 0.0f;
    }

    public boolean isOrigShadersEnabled() { return origShadersEnabled; }
    public String getOrigShaderPackName() { return origShaderPackName; }

    public ScanReport getConflictScanReport() {
        return this.conflictScanReport;
    }

    public List<DetectedConflict> getAppliedClosedConflicts() {
        return this.appliedClosedConflicts;
    }

    public List<DetectedConflict> getKeptActiveConflicts() {
        return this.keptActiveConflicts;
    }

    public boolean isConflictsStepCompleted() {
        return this.conflictsStepCompleted;
    }

    public void invalidateConflictScanIfPackChanged(String newPack) {
        String normalized = newPack != null ? newPack : "";
        if (!normalized.equals(this.conflictScannedPackName)) {
            this.conflictScanReport = null;
            this.conflictScannedPackName = "";
            this.conflictSelectedToClose.clear();
            this.appliedClosedConflicts.clear();
            this.keptActiveConflicts.clear();
            this.conflictsStepCompleted = false;
        }
    }

    /**
     * A null report means inspection failed. An empty report means the scan succeeded.
     * Caches the baseline pre-modification scan per pack so navigating Back/Forth preserves checkboxes.
     */
    public ScanReport scanConflictsForSelectedPack(Minecraft mc) {
        String pack = this.selectedShaderPack != null ? this.selectedShaderPack : "";
        if (this.conflictScanReport != null && pack.equals(this.conflictScannedPackName)) {
            return this.conflictScanReport;
        }
        String mcLang = (mc != null && mc.options != null && mc.options.languageCode != null)
                ? mc.options.languageCode
                : "en_us";
        IrisCompat.ShaderPackInspection inspection = IrisCompat.inspectActiveShaderPack(mcLang);
        ScanReport report = inspection == null ? null : ShaderConflictDetector.scan(inspection);
        this.conflictScanReport = report;
        this.conflictScannedPackName = pack;
        this.conflictSelectedToClose.clear();
        this.appliedClosedConflicts.clear();
        this.keptActiveConflicts.clear();
        this.conflictsStepCompleted = false;
        if (report == null) {
            LOG.warn("[AsyncWarp][Bench] Could not inspect shaderpack '{}'.", pack);
            return null;
        }
        for (DetectedConflict dc : report.activeConflicts()) {
            this.conflictSelectedToClose.put(dc.optionKey(), Boolean.TRUE);
        }
        LOG.info("[AsyncWarp][Bench] Scanned shaderpack '{}' for conflicts: {} active, {} already off.",
                pack, report.activeConflicts().size(), report.alreadyOffMatches().size());
        return report;
    }

    public boolean isConflictOptionSelected(String optionKey) {
        return Boolean.TRUE.equals(this.conflictSelectedToClose.get(optionKey));
    }

    public void toggleConflictOption(String optionKey) {
        if (optionKey == null || !this.conflictSelectedToClose.containsKey(optionKey)) return;
        this.conflictSelectedToClose.put(optionKey, !isConflictOptionSelected(optionKey));
    }

    public void setAllConflictOptionsSelected(boolean selected) {
        for (String key : new ArrayList<>(this.conflictSelectedToClose.keySet())) {
            this.conflictSelectedToClose.put(key, selected);
        }
    }

    public List<DetectedConflict> getCheckedActiveConflicts() {
        if (this.conflictScanReport == null) return List.of();
        List<DetectedConflict> out = new ArrayList<>();
        for (DetectedConflict dc : this.conflictScanReport.activeConflicts()) {
            if (isConflictOptionSelected(dc.optionKey())) {
                out.add(dc);
            }
        }
        return out;
    }

    public List<DetectedConflict> getUncheckedActiveConflicts() {
        if (this.conflictScanReport == null) return List.of();
        List<DetectedConflict> out = new ArrayList<>();
        for (DetectedConflict dc : this.conflictScanReport.activeConflicts()) {
            if (!isConflictOptionSelected(dc.optionKey())) {
                out.add(dc);
            }
        }
        return out;
    }

    public boolean hasSelectedPackBackup() {
        return this.origPackConfigSnapshots.containsKey(this.selectedShaderPack);
    }

    /**
     * Applies the user's shader conflict selection on RenderThread.
     * Back up shaderpacks/<pack>.txt before changing any options.
     * Returns empty string on success, or a localized/descriptive error message on failure (after rollback).
     */
    public String applyConflictSelection(boolean keepAll) {
        if (this.conflictScanReport == null || this.conflictScanReport.activeConflicts().isEmpty()) {
            this.appliedClosedConflicts.clear();
            this.keptActiveConflicts.clear();
            this.conflictsStepCompleted = true;
            return "";
        }

        String pack = this.selectedShaderPack != null ? this.selectedShaderPack : "";
        List<DetectedConflict> toClose = keepAll ? List.of() : getCheckedActiveConflicts();
        List<DetectedConflict> toKeep = keepAll
                ? new ArrayList<>(this.conflictScanReport.activeConflicts())
                : getUncheckedActiveConflicts();

        boolean previouslyModified = hasSelectedPackBackup();
        if (toClose.isEmpty() && !previouslyModified) {
            // Zero Iris reload when nothing needs to be turned off and we hadn't modified this pack yet.
            this.appliedClosedConflicts.clear();
            this.keptActiveConflicts.clear();
            this.keptActiveConflicts.addAll(toKeep);
            this.conflictsStepCompleted = true;
            return "";
        }

        IrisCompat.ShaderPackConfigSnapshot snap = this.origPackConfigSnapshots.computeIfAbsent(
                pack, IrisCompat::snapshotShaderPackConfig);
        if (snap == null) {
            return tr("screen.asyncwarp.bench.conflict.backup_failed");
        }

        Map<String, String> overrides = new LinkedHashMap<>();
        for (DetectedConflict dc : toClose) {
            overrides.put(dc.optionKey(), dc.targetOffValue());
        }

        if (previouslyModified && !IrisCompat.restoreShaderPackConfigFileOnly(snap)) {
            this.conflictsStepCompleted = false;
            return tr("screen.asyncwarp.bench.conflict.restore_failed");
        }
        boolean ok = overrides.isEmpty()
                ? IrisCompat.applyShaderState(true, pack)
                : IrisCompat.applyShaderPackOptions(overrides);
        if (!ok) {
            boolean restored = IrisCompat.restoreShaderPackConfigAndReload(snap, true, pack);
            // Retain the backup on failure so retrying or cancelling can still restore it.
            if (restored) this.origPackConfigSnapshots.remove(pack);
            this.appliedClosedConflicts.clear();
            this.keptActiveConflicts.clear();
            this.keptActiveConflicts.addAll(this.conflictScanReport.activeConflicts());
            this.conflictsStepCompleted = false;
            return tr(restored ? "screen.asyncwarp.bench.conflict.apply_failed"
                    : "screen.asyncwarp.bench.conflict.apply_restore_failed");
        }

        if (overrides.isEmpty()) this.origPackConfigSnapshots.remove(pack);
        this.appliedClosedConflicts.clear();
        this.appliedClosedConflicts.addAll(toClose);
        this.keptActiveConflicts.clear();
        this.keptActiveConflicts.addAll(toKeep);
        this.conflictsStepCompleted = true;
        LOG.info("[AsyncWarp][Bench] Applied shader conflict closure for '{}': closed={}, kept={}",
                pack, overrides.keySet(), toKeep.stream().map(DetectedConflict::optionKey).toList());
        return "";
    }

    public StabilityState getStabilityState() { return stabilityState; }
    public double getLiveFps() { return liveFps; }
    public double getLiveMacroDriftPct() { return liveMacroDriftPct; }
    public double getLiveCvPct() { return liveMacroDriftPct; }
    public double getLiveCollectedSec() { return liveCollectedSec; }
    public boolean isLiveStable() { return stabilityState == StabilityState.STABLE; }
    public int getLiveSampleCount() { return liveCount; }

    /**
     * Tracks player stillness on RenderThread and refreshes the 3s macro stability verdict.
     */
    public void tickStabilityCheck(Minecraft mc) {
        long now = System.nanoTime();
        if (mc != null && mc.player != null) {
            double px = mc.player.getX();
            double py = mc.player.getY();
            double pz = mc.player.getZ();
            float pyaw = mc.player.getYRot();
            float ppitch = mc.player.getXRot();
            if (this.hasLastPlayerPose) {
                double dx = px - this.lastPlayerX;
                double dy = py - this.lastPlayerY;
                double dz = pz - this.lastPlayerZ;
                double moved = Math.sqrt(dx * dx + dy * dy + dz * dz);
                float dYaw = Math.abs(pyaw - this.lastPlayerYaw);
                float dPitch = Math.abs(ppitch - this.lastPlayerPitch);
                if (moved > 0.05 || dYaw > 0.5f || dPitch > 0.5f) {
                    this.lastPlayerMoveNanos = now;
                }
            }
            this.lastPlayerX = px;
            this.lastPlayerY = py;
            this.lastPlayerZ = pz;
            this.lastPlayerYaw = pyaw;
            this.lastPlayerPitch = ppitch;
            this.hasLastPlayerPose = true;
        }
        recomputeLiveStability(now);
    }

    public RunState getRunState() { return runState; }
    public String getStatusMessage() { return statusMessage; }
    public String getErrorMessage() { return errorMessage; }
    public List<String> getCompletedLogs() { return completedLogs; }
    public VramSnapshot getLatestVram() { return latestVram; }

    public OverscanStrategy getChosenOverscanStrategy() {
        return this.chosenOverscanStrategy != null ? this.chosenOverscanStrategy : OverscanStrategy.PURE_OOB;
    }

    public void setChosenOverscanStrategy(OverscanStrategy strategy) {
        this.chosenOverscanStrategy = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
    }

    public CombinedRecommendation getCombinedRecommendation() {
        return getCombinedRecommendation(getChosenOverscanStrategy());
    }

    public CombinedRecommendation getCombinedRecommendation(OverscanStrategy strategy) {
        OverscanStrategy eff = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        return eff == OverscanStrategy.BALANCED_FPS ? this.combinedBalanced : this.combinedPureOob;
    }

    public ModeRecommendation getActivePreviewModeResult(OverscanStrategy strategy) {
        OverscanStrategy eff = strategy != null ? strategy : OverscanStrategy.PURE_OOB;
        ModeRecommendation sh = (eff == OverscanStrategy.BALANCED_FPS) ? this.shaderResultBalanced : this.shaderResultPureOob;
        ModeRecommendation ns = (eff == OverscanStrategy.BALANCED_FPS) ? this.noShaderResultBalanced : this.noShaderResultPureOob;
        if (this.useShaders) {
            return sh != null ? sh : ns;
        }
        return ns != null ? ns : sh;
    }

    public boolean doStrategiesDifferInPreviewMode() {
        ModeRecommendation a = getActivePreviewModeResult(OverscanStrategy.PURE_OOB);
        ModeRecommendation b = getActivePreviewModeResult(OverscanStrategy.BALANCED_FPS);
        if (a == null || b == null) return false;
        return a.chosenOverscan != b.chosenOverscan || a.chosenPreset != b.chosenPreset;
    }

    public boolean doStrategiesDifferOverall() {
        CombinedRecommendation a = this.combinedPureOob;
        CombinedRecommendation b = this.combinedBalanced;
        if (a == null || b == null) return false;
        if (a.finalOverscanPercent != b.finalOverscanPercent
                || a.finalShaderOverscanPercent != b.finalShaderOverscanPercent
                || a.finalRenderScalePct != b.finalRenderScalePct
                || a.finalApplyScaleOnlyWithShaders != b.finalApplyScaleOnlyWithShaders) {
            return true;
        }
        if (a.shaderResult != null && b.shaderResult != null
                && (a.shaderResult.chosenOverscan != b.shaderResult.chosenOverscan
                || a.shaderResult.chosenPreset != b.shaderResult.chosenPreset)) {
            return true;
        }
        if (a.noShaderResult != null && b.noShaderResult != null
                && (a.noShaderResult.chosenOverscan != b.noShaderResult.chosenOverscan
                || a.noShaderResult.chosenPreset != b.noShaderResult.chosenPreset)) {
            return true;
        }
        return false;
    }

    public int getCompletedProbes() { return completedProbes; }
    public int getEstimatedTotalProbes() { return Math.max(1, estimatedTotalProbes); }

    public float getProgressFraction() {
        if (runState == RunState.COMPLETE) return 1.0f;
        if (runState == RunState.IDLE) return 0.0f;
        float probeFrac = 0.0f;
        if (runState == RunState.SAMPLING) {
            long elapsed = System.nanoTime() - probeStartNanos;
            probeFrac = Math.min(1.0f, (float) elapsed / (float) SAMPLE_MIN_NS);
        } else if (runState == RunState.CONFIG_APPLY_WARMUP) {
            probeFrac = 0.1f;
        }
        return Math.min(0.99f, (completedProbes + probeFrac) / Math.max(1, estimatedTotalProbes));
    }

    /**
     * Immediately applies a super-resolution preview preset in Step 3.
     * Uses temporary overscan=0% for instant visual comparison without heavy reallocation delays.
     */
    public void applyPreviewPreset(BenchmarkPreset preset) {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        cfg.setEnabled(true);
        cfg.setReprojectionMode(ReprojectionMode.DOF_6);
        cfg.setSeparateHandHud(true);
        cfg.setArtificialWorldFpsCap(0);
        cfg.setApplyScaleOnlyWithShaders(false);
        cfg.setShaderOverscanPercent(-1);
        cfg.setOverscanPercent(0);
        cfg.setWorldRenderScalePercent(preset.scalePct);
        cfg.setUpscaleMode(preset.upscaleMode);
        cfg.setUpscaleSharpness(preset.sharpness);
        cfg.setSharpenAtNative(preset.sharpenAtNative);
        cfg.notifyExternalChange();
    }

    /**
     * Immediately applies a chosen overscan strategy recommendation for live preview
     * (used in Step 5 Overscan A/B preview, Step 6 Motion Blur preview, and Step 7 switcher).
     */
    public void applyOverscanStrategyPreview(OverscanStrategy strategy, float motionBlurStrength) {
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        cfg.setEnabled(true);
        cfg.setReprojectionMode(ReprojectionMode.DOF_6);
        cfg.setSeparateHandHud(true);
        cfg.setHistoryBackfill(true);
        cfg.setPushPullHoleFill(true);
        LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");
        CombinedRecommendation rec = getCombinedRecommendation(strategy);
        if (rec != null) {
            cfg.setWorldRenderScalePercent(rec.finalRenderScalePct);
            cfg.setApplyScaleOnlyWithShaders(rec.finalApplyScaleOnlyWithShaders);
            cfg.setUpscaleMode(rec.finalUpscaleMode);
            cfg.setUpscaleSharpness(rec.finalSharpness);
            cfg.setSharpenAtNative(rec.finalSharpenAtNative);
            cfg.setOverscanPercent(rec.finalOverscanPercent);
            cfg.setShaderOverscanPercent(rec.finalShaderOverscanPercent);
        }
        cfg.setMotionBlurStrength(motionBlurStrength);
        cfg.notifyExternalChange();
    }

    /**
     * Immediately applies a motion blur intensity preview in Step 6 (post-benchmark),
     * ensuring 6DoF and the currently selected strategy's recommended scale/overscan are active.
     */
    public void applyMotionBlurPreview(float strength) {
        applyOverscanStrategyPreview(getChosenOverscanStrategy(), strength);
    }

    /**
     * Refreshes both CombinedRecommendations with the user's selected motion blur strength.
     */
    public void syncRecommendedMotionBlur() {
        if (this.shaderResultPureOob != null || this.noShaderResultPureOob != null) {
            this.combinedPureOob = BenchmarkSolver.combineResults(
                    this.shaderResultPureOob, this.noShaderResultPureOob, this.chosenMotionBlurStrength);
        }
        if (this.shaderResultBalanced != null || this.noShaderResultBalanced != null) {
            this.combinedBalanced = BenchmarkSolver.combineResults(
                    this.shaderResultBalanced, this.noShaderResultBalanced, this.chosenMotionBlurStrength);
        }
    }

    /**
     * Begins Step 4 automated benchmark sequence.
     */
    public void startBenchmark(Minecraft mc) {
        this.chosenOverscanStrategy = OverscanStrategy.PURE_OOB;
        this.shaderResultPureOob = null;
        this.shaderResultBalanced = null;
        this.noShaderResultPureOob = null;
        this.noShaderResultBalanced = null;
        this.combinedPureOob = null;
        this.combinedBalanced = null;
        this.completedLogs.clear();
        this.completedProbes = 0;
        this.errorMessage = "";
        this.finalized = false;

        int perPassEst = this.floorPreset == BenchmarkPreset.NATIVE_100 ? 6 : 8;
        this.estimatedTotalProbes = this.useShaders ? perPassEst * 2 : perPassEst;

        if (Minecraft.useShaderTransparency()) {
            this.errorMessage = tr("screen.asyncwarp.bench.err.fabulous");
            this.runState = RunState.FAILED;
            return;
        }
        this.benchWinW = mc.getWindow().getWidth();
        this.benchWinH = mc.getWindow().getHeight();

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        cfg.setHotReloadSuppressed(true);
        cfg.setEnabled(true);
        cfg.setReprojectionMode(ReprojectionMode.DOF_6);
        cfg.setSeparateHandHud(true);
        cfg.setWorldPreWarpAlign(true);
        if (cfg.getTargetWarpFps() != AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC) {
            cfg.setTargetWarpFps(AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR);
        }
        cfg.setArtificialWorldFpsCap(0);
        cfg.setApplyScaleOnlyWithShaders(false);
        cfg.setShaderOverscanPercent(-1);
        cfg.setOverscanPercent(0);
        this.chosenMotionBlurStrength = 0.0f;
        cfg.setMotionBlurStrength(0.0f);
        cfg.notifyExternalChange();

        AsyncWarpController ctrl = AsyncWarpController.get();
        ctrl.setPreviewZoom(1.0f);
        ctrl.setBenchmarkSimulate6DoF(true);
        ctrl.setBenchmarkVsyncMode(true);
        ctrl.setBenchmarkFrameListener(this.frameListener);

        if (this.useShaders) {
            // Selected shaderpack is ALREADY loaded from Step 2/3 -> zero extra Iris reload before Pass 1!
            if (!IrisCompat.isShaderPackInUse()) {
                this.statusMessage = tr("screen.asyncwarp.bench.status.loading_shader");
                this.pendingIrisAction = PendingIrisAction.NONE;
                this.currentPassShaders = true;
                this.noticeFramesLeft = 2;
                this.runState = RunState.SHADER_SWITCH_NOTICE;
            } else if (mc.levelRenderer != null && !hasRenderedAllWorldChunks(mc)) {
                beginChunkSettle(true);
            } else {
                beginPass(true);
            }
        } else {
            if (IrisCompat.isShaderPackInUse()) {
                this.statusMessage = tr("screen.asyncwarp.bench.status.switching_noshader");
                this.pendingIrisAction = PendingIrisAction.START_NO_SHADER_PASS;
                this.noticeFramesLeft = 2;
                this.runState = RunState.SHADER_SWITCH_NOTICE;
            } else if (mc.levelRenderer != null && !hasRenderedAllWorldChunks(mc)) {
                beginChunkSettle(false);
            } else {
                beginPass(false);
            }
        }
    }

    /**
     * Advances the non-blocking benchmark state machine. Call once per frame from RenderThread.
     */
    public void tickOnRenderThread(Minecraft mc) {
        if (this.runState == RunState.IDLE || this.runState == RunState.COMPLETE || this.runState == RunState.FAILED) {
            return;
        }
        if (mc == null || mc.level == null) {
            failBenchmark(tr("screen.asyncwarp.bench.err.left_world"));
            return;
        }
        if (mc.options != null && !mc.options.getCameraType().isFirstPerson()) {
            mc.options.setCameraType(CameraType.FIRST_PERSON);
        }
        int curW = mc.getWindow().getWidth();
        int curH = mc.getWindow().getHeight();
        if (this.benchWinW > 0 && this.benchWinH > 0 && (curW != this.benchWinW || curH != this.benchWinH)) {
            if (this.runState == RunState.CONFIG_APPLY_WARMUP || this.runState == RunState.SAMPLING) {
                failBenchmark(tr("screen.asyncwarp.bench.err.window_resized"));
                return;
            }
            this.benchWinW = curW;
            this.benchWinH = curH;
        }
        AsyncWarpController ctrl = AsyncWarpController.get();
        this.latestVram = ctrl.queryVramSnapshotOnRenderThread();

        if (this.runState == RunState.SHADER_SWITCH_NOTICE) {
            this.noticeFramesLeft--;
            if (this.noticeFramesLeft <= 0) {
                this.runState = RunState.SHADER_SWITCH_EXEC;
            }
            return;
        }

        if (this.runState == RunState.SHADER_SWITCH_EXEC) {
            executePendingIrisSwitch();
            return;
        }

        long now = System.nanoTime();
        if (this.runState == RunState.CHUNK_REBUILD_SETTLE) {
            boolean allBuilt = mc.levelRenderer != null && hasRenderedAllWorldChunks(mc);
            int rendered = mc.levelRenderer != null ? countRenderedWorldChunks(mc) : 0;
            if (rendered != this.settleLastRenderedSections) {
                this.settleLastRenderedSections = rendered;
                this.settleLastChangeNanos = now;
            }
            this.statusMessage = tr("screen.asyncwarp.bench.status.chunk_settle_count", rendered);
            long elapsed = now - this.settleStartNanos;
            long quiet = now - this.settleLastChangeNanos;
            boolean ready = (elapsed >= SETTLE_MIN_NS && allBuilt && quiet >= SETTLE_QUIET_NS)
                    || (elapsed >= 3_500_000_000L && rendered > 0 && quiet >= SETTLE_QUIET_NS)
                    || (elapsed >= SETTLE_MAX_NS);
            if (ready) {
                LOG.info("[AsyncWarp][Bench] Chunk rebuild settled in {}ms (rendered={}, allBuilt={}, shaders={})",
                        elapsed / 1_000_000L, rendered, allBuilt, this.settleTargetShaders);
                beginPass(this.settleTargetShaders);
            }
            return;
        }

        if (this.runState == RunState.CONFIG_APPLY_WARMUP) {
            if (!mc.isWindowActive()) {
                this.probeStartNanos = now;
                this.probeWarmupFrames = 0;
                this.probeWarmupFirstFrameNanos = 0L;
                this.statusMessage = tr("screen.asyncwarp.bench.status.focus_lost");
                return;
            }
            if (this.activeProbeOverscan > 0 && LatencyTelemetry.get().isOverscanAutoDowngraded()) {
                this.sampleSawOom = true;
                this.samplePeakVram = VramSnapshot.maxPeak(this.samplePeakVram, this.latestVram);
                finishCurrentProbe(mc);
                return;
            }
            long totalElapsed = now - this.probeStartNanos;
            long activeElapsed = this.probeWarmupFirstFrameNanos > 0L ? (now - this.probeWarmupFirstFrameNanos) : 0L;
            boolean warmed = (this.probeWarmupFrames >= WARMUP_MIN_FRAMES && activeElapsed >= WARMUP_MIN_NS)
                    || totalElapsed >= WARMUP_MAX_NS;
            if (warmed) {
                this.runState = RunState.SAMPLING;
                this.probeStartNanos = now;
                this.lastProbeFrameNanos = 0L;
                this.sampleFirstFrameNanos = 0L;
                this.sampleLastFrameNanos = 0L;
                this.sampleIntervalCount = 0;
                this.sampleWorldRenderMsSum = 0.0;
                this.sampleWarpGpuMsSum = 0.0;
                this.samplePeakVram = this.latestVram;
                this.sampleStartMissedVBlanks = ctrl.getVulkanMissedVBlanks();
                this.sampleStartWarpFrames = ctrl.getVulkanTotalWarpedFrames();
                this.sampleSawOom = LatencyTelemetry.get().isOverscanAutoDowngraded();
            }
            return;
        }

        if (this.runState == RunState.SAMPLING) {
            if (!mc.isWindowActive()) {
                this.probeStartNanos = now;
                this.lastProbeFrameNanos = 0L;
                this.probeWarmupFrames = 0;
                this.probeWarmupFirstFrameNanos = 0L;
                this.sampleFirstFrameNanos = 0L;
                this.sampleLastFrameNanos = 0L;
                this.sampleIntervalCount = 0;
                this.sampleWorldRenderMsSum = 0.0;
                this.sampleWarpGpuMsSum = 0.0;
                this.runState = RunState.CONFIG_APPLY_WARMUP;
                this.statusMessage = tr("screen.asyncwarp.bench.status.focus_lost");
                return;
            }
            this.samplePeakVram = VramSnapshot.maxPeak(this.samplePeakVram, this.latestVram);
            if (LatencyTelemetry.get().isOverscanAutoDowngraded()) {
                this.sampleSawOom = true;
            }
            long elapsed = now - this.probeStartNanos;
            boolean done = (this.activeProbeOverscan > 0 && this.sampleSawOom)
                    || (elapsed >= SAMPLE_MIN_NS && this.sampleIntervalCount >= SAMPLE_MIN_FRAMES)
                    || (elapsed >= SAMPLE_MAX_NS && this.sampleIntervalCount >= 5)
                    || (elapsed >= SAMPLE_MAX_NS * 2L)
                    || this.sampleIntervalCount >= SAMPLE_HARD_CAP_FRAMES;
            if (done) {
                finishCurrentProbe(mc);
            }
        }
    }

    private void beginChunkSettle(boolean targetShaders) {
        long now = System.nanoTime();
        this.settleTargetShaders = targetShaders;
        this.settleStartNanos = now;
        this.settleLastChangeNanos = now;
        this.settleLastRenderedSections = -1;
        this.runState = RunState.CHUNK_REBUILD_SETTLE;
        this.statusMessage = tr("screen.asyncwarp.bench.status.chunk_settle");
    }

    private void executePendingIrisSwitch() {
        PendingIrisAction action = this.pendingIrisAction;
        this.pendingIrisAction = PendingIrisAction.NONE;

        if (action == PendingIrisAction.START_NO_SHADER_PASS || action == PendingIrisAction.TRANSITION_TO_NO_SHADER_PASS) {
            if (!IrisCompat.applyShaderState(false, null)) {
                failBenchmark(tr("screen.asyncwarp.bench.err.shader_switch"));
                return;
            }
            beginChunkSettle(false);
        } else if (action == PendingIrisAction.RESTORE_CHOSEN_SHADER_FINISH) {
            if (!IrisCompat.applyShaderState(true, this.selectedShaderPack)) {
                failBenchmark(tr("screen.asyncwarp.bench.err.shader_restore"));
                return;
            }
            completeBenchmark();
        } else {
            boolean ok = IrisCompat.applyShaderState(true, this.selectedShaderPack);
            if (!ok) {
                String err = IrisCompat.getLastLoadError();
                failBenchmark(err.isEmpty() ? tr("screen.asyncwarp.bench.step2.load_failed") : err);
                return;
            }
            beginChunkSettle(true);
        }
    }

    private void beginPass(boolean shadersActive) {
        this.currentPassShaders = shadersActive;
        this.passScaleSamples.clear();
        this.passOverscanSamples.clear();
        this.passChosenPreset = BenchmarkPreset.NATIVE_100;
        this.passCpuBound = false;
        this.passZeroOverscanSample = null;
        this.prevOverscanSample = null;
        this.pendingIntermediates.clear();
        this.intermediateIdx = 0;
        this.overscanStepIdx = 0;

        this.passStage = PassStage.SCALE_100;
        startProbe(BenchmarkPreset.NATIVE_100, 0);
    }

    private void startProbe(BenchmarkPreset preset, int overscanPct) {
        this.activeProbeScale = preset.scalePct;
        this.activeProbeOverscan = overscanPct;

        LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        cfg.setWorldRenderScalePercent(preset.scalePct);
        cfg.setUpscaleMode(preset.upscaleMode);
        cfg.setUpscaleSharpness(preset.sharpness);
        cfg.setSharpenAtNative(preset.sharpenAtNative);
        cfg.setOverscanPercent(overscanPct);
        cfg.setShaderOverscanPercent(-1);
        cfg.notifyExternalChange();

        this.probeStartNanos = System.nanoTime();
        this.lastProbeFrameNanos = 0L;
        this.probeWarmupFrames = 0;
        this.probeWarmupFirstFrameNanos = 0L;
        this.sampleIntervalCount = 0;
        this.sampleSawOom = false;
        this.runState = RunState.CONFIG_APPLY_WARMUP;

        String modeTag = tr(this.currentPassShaders
                ? "screen.asyncwarp.bench.mode.shader"
                : "screen.asyncwarp.bench.mode.noshader");
        if (overscanPct == 0) {
            this.statusMessage = tr("screen.asyncwarp.bench.status.probe_scale", modeTag, preset.scalePct);
        } else {
            this.statusMessage = tr("screen.asyncwarp.bench.status.probe_overscan", modeTag, overscanPct, preset.scalePct);
        }
    }

    private void finishCurrentProbe(Minecraft mc) {
        if (this.sampleIntervalCount == 0 && !this.sampleSawOom) {
            failBenchmark(tr("screen.asyncwarp.bench.err.no_frames"));
            return;
        }
        AsyncWarpController ctrl = AsyncWarpController.get();
        double[] intervals = Arrays.copyOf(this.sampleIntervalsMs, Math.max(1, this.sampleIntervalCount));
        if (this.sampleIntervalCount == 0) {
            intervals[0] = Math.max(1.0, 1000.0 / Math.max(1.0, ctrl.getWorldFps()));
        }
        TrimmedStats stats = BenchmarkSolver.computeTrimmedStats(intervals);
        double macroDrift = computeMacroDriftRatio(intervals);
        int denom = Math.max(1, this.sampleIntervalCount);
        double avgWorldMs = this.sampleWorldRenderMsSum / denom;
        double avgWarpMs = this.sampleWarpGpuMsSum / denom;
        long missedDelta = Math.max(0L, ctrl.getVulkanMissedVBlanks() - this.sampleStartMissedVBlanks);
        long warpDelta = Math.max(0L, ctrl.getVulkanTotalWarpedFrames() - this.sampleStartWarpFrames);

        VramSnapshot vram = this.samplePeakVram != null ? this.samplePeakVram : ctrl.queryVramSnapshotOnRenderThread();
        SampleMetrics metrics = new SampleMetrics(
                this.activeProbeScale,
                this.activeProbeOverscan,
                stats.trimmedFps,
                stats.medianMs,
                stats.p95Ms,
                macroDrift,
                avgWorldMs,
                avgWarpMs,
                missedDelta,
                warpDelta,
                vram,
                this.sampleSawOom,
                this.sampleIntervalCount
        );

        this.completedProbes++;
        String modeTag = tr(this.currentPassShaders
                ? "screen.asyncwarp.bench.mode.shader_short"
                : "screen.asyncwarp.bench.mode.noshader");
        String vramStr = vram.usedMb > 0.5 ? String.format(Locale.ROOT, " | %.0fMB", vram.usedMb) : "";
        String oomStr = this.sampleSawOom ? " [OOM]" : "";
        String logLine = String.format(Locale.ROOT, "[%s] %d%% · OS+%d%%: %.1f FPS%s%s",
                modeTag, metrics.scalePct, metrics.overscanPct, metrics.nativeFps, vramStr, oomStr);
        this.completedLogs.add(logLine);
        double rawFps = (this.sampleIntervalCount > 0 && this.sampleLastFrameNanos > this.sampleFirstFrameNanos)
                ? (this.sampleIntervalCount / ((this.sampleLastFrameNanos - this.sampleFirstFrameNanos) / 1_000_000_000.0))
                : metrics.nativeFps;
        LOG.info("[AsyncWarp][Bench] {} | rawFps={} med={}ms p95={}ms cv={}% missed={}/{} vram={}",
                logLine,
                String.format(Locale.ROOT, "%.1f", rawFps),
                String.format(Locale.ROOT, "%.2f", metrics.medianFrameMs),
                String.format(Locale.ROOT, "%.2f", metrics.p95FrameMs),
                String.format(Locale.ROOT, "%.1f", metrics.frameCv * 100.0),
                metrics.missedVBlanksDelta, metrics.warpFramesDelta, vram);

        double monitorHz = ctrl.getMonitorRefreshHz();
        double vFov = mc.options.fov().get();
        int winW = mc.getWindow().getWidth();
        int winH = mc.getWindow().getHeight();

        switch (this.passStage) {
            case SCALE_100 -> {
                this.passScaleSamples.add(metrics);
                boolean lockedHealthyAt100 = metrics.nativeFps >= 0.97 * monitorHz
                        && (!metrics.peakVram.isMeasured() || metrics.peakVram.usageRatio() <= 0.75);
                if (this.floorPreset == BenchmarkPreset.NATIVE_100 || lockedHealthyAt100) {
                    finalizeScaleAndBeginOverscan(mc, monitorHz);
                } else {
                    this.passStage = PassStage.SCALE_FLOOR;
                    startProbe(this.floorPreset, 0);
                }
            }
            case SCALE_FLOOR -> {
                this.passScaleSamples.add(metrics);
                SampleMetrics s100 = findScaleSample(BenchmarkPreset.NATIVE_100.scalePct);
                if (BenchmarkSolver.shouldProbeIntermediateScales(s100, metrics, this.floorPreset, monitorHz)) {
                    this.pendingIntermediates = BenchmarkSolver.getIntermediatePresets(this.floorPreset);
                    this.intermediateIdx = 0;
                    this.passStage = PassStage.SCALE_INTERMEDIATE;
                    recomputeEstimatedTotal(this.pendingIntermediates.size() + OVERSCAN_STEPS.length);
                    startProbe(this.pendingIntermediates.get(0), 0);
                } else {
                    finalizeScaleAndBeginOverscan(mc, monitorHz);
                }
            }
            case SCALE_INTERMEDIATE -> {
                this.passScaleSamples.add(metrics);
                this.intermediateIdx++;
                if (this.intermediateIdx < this.pendingIntermediates.size()) {
                    startProbe(this.pendingIntermediates.get(this.intermediateIdx), 0);
                } else {
                    finalizeScaleAndBeginOverscan(mc, monitorHz);
                }
            }
            case OVERSCAN_SWEEP -> {
                if (metrics.overscanPct == 0) {
                    this.passOverscanSamples.add(metrics);
                    this.passZeroOverscanSample = metrics;
                    this.prevOverscanSample = metrics;
                    this.overscanStepIdx = 0;
                    startProbe(this.passChosenPreset, OVERSCAN_STEPS[0]);
                } else {
                    this.passOverscanSamples.add(metrics);
                    boolean stopEarly = BenchmarkSolver.shouldEarlyStopOverscan(
                            metrics, this.passZeroOverscanSample, this.prevOverscanSample);
                    if (!metrics.oomDowngraded) {
                        this.prevOverscanSample = metrics;
                    }
                    this.overscanStepIdx++;
                    if (!stopEarly && this.overscanStepIdx < OVERSCAN_STEPS.length) {
                        startProbe(this.passChosenPreset, OVERSCAN_STEPS[this.overscanStepIdx]);
                    } else {
                        finishCurrentPass(mc, monitorHz, vFov, winW, winH);
                    }
                }
            }
        }
    }

    private void recomputeEstimatedTotal(int remainingInCurrentPass) {
        int nextPassEst = this.currentPassShaders
                ? (this.floorPreset == BenchmarkPreset.NATIVE_100 ? 6 : 8)
                : 0;
        this.estimatedTotalProbes = Math.max(this.completedProbes + 1,
                this.completedProbes + remainingInCurrentPass + nextPassEst);
    }

    private void failBenchmark(String message) {
        this.errorMessage = message != null && !message.isEmpty() ? message : tr("screen.asyncwarp.bench.err.generic");
        AsyncWarpController ctrl = AsyncWarpController.get();
        ctrl.setBenchmarkVsyncMode(false);
        ctrl.setBenchmarkSimulate6DoF(false);
        this.runState = RunState.FAILED;
        LOG.warn("[AsyncWarp][Bench] FAILED: {}", this.errorMessage);
    }

    private void finalizeScaleAndBeginOverscan(Minecraft mc, double monitorHz) {
        ScaleDecision dec = BenchmarkSolver.chooseBestScale(this.floorPreset, this.passScaleSamples, monitorHz);
        this.passChosenPreset = dec.chosenPreset;
        this.passCpuBound = dec.cpuBound;

        SampleMetrics reuseZero = findScaleSample(this.passChosenPreset.scalePct);
        this.passOverscanSamples.clear();
        this.passStage = PassStage.OVERSCAN_SWEEP;
        if (reuseZero != null) {
            this.passOverscanSamples.add(reuseZero);
            this.passZeroOverscanSample = reuseZero;
            this.prevOverscanSample = reuseZero;
            this.overscanStepIdx = 0;
            recomputeEstimatedTotal(OVERSCAN_STEPS.length);
            startProbe(this.passChosenPreset, OVERSCAN_STEPS[0]);
        } else {
            this.passZeroOverscanSample = null;
            this.prevOverscanSample = null;
            this.overscanStepIdx = -1;
            recomputeEstimatedTotal(OVERSCAN_STEPS.length + 1);
            startProbe(this.passChosenPreset, 0);
        }
    }

    private void finishCurrentPass(Minecraft mc, double monitorHz, double vFov, int winW, int winH) {
        String packName = this.currentPassShaders ? this.selectedShaderPack : "";
        ModeRecommendation recPureOob = BenchmarkSolver.solveOverscan(
                this.currentPassShaders,
                packName,
                this.passChosenPreset,
                this.passCpuBound,
                this.passScaleSamples,
                this.passOverscanSamples,
                monitorHz,
                vFov,
                winW,
                winH,
                OverscanStrategy.PURE_OOB
        );
        ModeRecommendation recBalanced = BenchmarkSolver.solveOverscan(
                this.currentPassShaders,
                packName,
                this.passChosenPreset,
                this.passCpuBound,
                this.passScaleSamples,
                this.passOverscanSamples,
                monitorHz,
                vFov,
                winW,
                winH,
                OverscanStrategy.BALANCED_FPS
        );
        StringBuilder fpsTrace = new StringBuilder();
        for (int i = 0; i < recPureOob.overscanEvals.size(); i++) {
            BenchmarkSolver.OverscanEval ev = recPureOob.overscanEvals.get(i);
            if (i > 0) fpsTrace.append(", ");
            fpsTrace.append(String.format(Locale.ROOT, "+%d%%: %.1f->%.1f",
                    ev.sample.overscanPct, ev.sample.nativeFps, ev.effectiveFps));
            if (ev.sample.oomDowngraded) fpsTrace.append("[OOM]");
        }
        LOG.info("[AsyncWarp][Bench] Sanitized ({}): {} | pureOob=+{}% balanced=+{}%",
                this.currentPassShaders ? "shaders" : "no-shader",
                fpsTrace,
                recPureOob.chosenOverscan,
                recBalanced.chosenOverscan);
        if (this.currentPassShaders) {
            this.shaderResultPureOob = recPureOob;
            this.shaderResultBalanced = recBalanced;
            this.statusMessage = tr("screen.asyncwarp.bench.status.next_noshader");
            this.pendingIrisAction = PendingIrisAction.TRANSITION_TO_NO_SHADER_PASS;
            this.noticeFramesLeft = 2;
            this.runState = RunState.SHADER_SWITCH_NOTICE;
        } else {
            this.noShaderResultPureOob = recPureOob;
            this.noShaderResultBalanced = recBalanced;
            if (this.useShaders) {
                this.statusMessage = tr("screen.asyncwarp.bench.status.restoring_shader");
                this.pendingIrisAction = PendingIrisAction.RESTORE_CHOSEN_SHADER_FINISH;
                this.noticeFramesLeft = 2;
                this.runState = RunState.SHADER_SWITCH_NOTICE;
            } else {
                completeBenchmark();
            }
        }
    }

    private void completeBenchmark() {
        AsyncWarpController ctrl = AsyncWarpController.get();
        ctrl.setPreviewZoom(1.0f);
        ctrl.setBenchmarkSimulate6DoF(false);
        ctrl.setBenchmarkVsyncMode(false);
        this.chosenMotionBlurStrength = 0.0f;
        this.chosenOverscanStrategy = OverscanStrategy.PURE_OOB;
        this.combinedPureOob = BenchmarkSolver.combineResults(
                this.shaderResultPureOob, this.noShaderResultPureOob, this.chosenMotionBlurStrength);
        this.combinedBalanced = BenchmarkSolver.combineResults(
                this.shaderResultBalanced, this.noShaderResultBalanced, this.chosenMotionBlurStrength);

        // Immediately activate 6DoF + recommended scale + default PURE_OOB overscan (motion blur OFF)!
        // Original snapshot remains preserved so Discard/ESC still restores 100% of original config.
        applyOverscanStrategyPreview(this.chosenOverscanStrategy, 0.0f);

        this.runState = RunState.COMPLETE;
        this.statusMessage = tr("screen.asyncwarp.bench.status.complete");
        LOG.info("[AsyncWarp][Bench] COMPLETE: scale={}% (shadersOnly={}) upscale={}({}) | pureOob=[os=+{}% shaderOs={}] | balanced=[os=+{}% shaderOs={}]",
                this.combinedPureOob.finalRenderScalePct,
                this.combinedPureOob.finalApplyScaleOnlyWithShaders,
                this.combinedPureOob.finalUpscaleMode,
                String.format(Locale.ROOT, "%.2f", this.combinedPureOob.finalSharpness),
                this.combinedPureOob.finalOverscanPercent,
                this.combinedPureOob.finalShaderOverscanPercent,
                this.combinedBalanced.finalOverscanPercent,
                this.combinedBalanced.finalShaderOverscanPercent);
    }

    /**
     * Applies the recommended configuration, persists config.json, restores camera type,
     * and leaves Iris in the user's chosen mode.
     */
    public void applyRecommendationAndFinish(Minecraft mc) {
        if (this.finalized) return;
        this.finalized = true;
        cleanupHooks();

        CombinedRecommendation rec = getCombinedRecommendation();
        if (rec != null) {
            AsyncWarpConfig cfg = AsyncWarpConfig.get();
            cfg.setEnabled(true);
            cfg.setReprojectionMode(ReprojectionMode.DOF_6);
            cfg.setSeparateHandHud(true);
            cfg.setWorldRenderScalePercent(rec.finalRenderScalePct);
            cfg.setApplyScaleOnlyWithShaders(rec.finalApplyScaleOnlyWithShaders);
            cfg.setUpscaleMode(rec.finalUpscaleMode);
            cfg.setUpscaleSharpness(rec.finalSharpness);
            cfg.setSharpenAtNative(rec.finalSharpenAtNative);
            cfg.setOverscanPercent(rec.finalOverscanPercent);
            cfg.setShaderOverscanPercent(rec.finalShaderOverscanPercent);
            cfg.setMotionBlurStrength(rec.finalMotionBlurStrength);
            cfg.setWorldPreWarpAlign(this.origWorldPreWarpAlign);
            cfg.setTargetWarpFps(this.origTargetWarpFps);
            cfg.setArtificialWorldFpsCap(this.origArtificialWorldFpsCap);
            cfg.notifyExternalChange();
            cfg.saveAsyncSafe();
        }
        LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");
        restoreCameraType(mc);
    }

    /**
     * Cancels the wizard. Returns false if an Iris configuration or shader reload failed.
     */
    public boolean cancelAndRestore(Minecraft mc) {
        if (this.finalized) return true;
        this.finalized = true;
        cleanupHooks();

        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        cfg.setEnabled(this.origEnabled);
        cfg.setReprojectionMode(this.origReprojectionMode);
        cfg.setOverscanPercent(this.origOverscanPercent);
        cfg.setShaderOverscanPercent(this.origShaderOverscanPercent);
        cfg.setWorldRenderScalePercent(this.origWorldRenderScalePercent);
        cfg.setApplyScaleOnlyWithShaders(this.origApplyScaleOnlyWithShaders);
        cfg.setUpscaleMode(this.origUpscaleMode);
        cfg.setUpscaleSharpness(this.origUpscaleSharpness);
        cfg.setSharpenAtNative(this.origSharpenAtNative);
        cfg.setMotionBlurStrength(this.origMotionBlurStrength);
        cfg.setSeparateHandHud(this.origSeparateHandHud);
        cfg.setHistoryBackfill(this.origHistoryBackfill);
        cfg.setPushPullHoleFill(this.origPushPullHoleFill);
        cfg.setWorldPreWarpAlign(this.origWorldPreWarpAlign);
        cfg.setTargetWarpFps(this.origTargetWarpFps);
        cfg.setArtificialWorldFpsCap(this.origArtificialWorldFpsCap);
        cfg.notifyExternalChange();
        cfg.saveAsyncSafe();

        LatencyTelemetry.get().setOverscanAutoDowngraded(false, "");

        // Attempt every backup even if one pack cannot be restored.
        boolean restored = true;
        for (IrisCompat.ShaderPackConfigSnapshot snap : this.origPackConfigSnapshots.values()) {
            restored &= IrisCompat.restoreShaderPackConfigFileOnly(snap);
        }
        if (IrisCompat.isIrisLoaded()) {
            boolean curEnabled = IrisCompat.isShaderPackInUse() || IrisCompat.areShadersConfiguredEnabled();
            String curPack = IrisCompat.getConfiguredShaderPackName();
            boolean origPackModified = this.origShadersEnabled
                    && this.origPackConfigSnapshots.containsKey(this.origShaderPackName);
            if (curEnabled != this.origShadersEnabled
                    || (!this.origShaderPackName.isEmpty() && !curPack.equals(this.origShaderPackName))
                    || (this.origShadersEnabled && !IrisCompat.isShaderPackInUse())
                    || origPackModified) {
                restored &= IrisCompat.applyShaderState(this.origShadersEnabled, this.origShaderPackName);
            }
        }
        restoreCameraType(mc);
        return restored;
    }

    private void cleanupHooks() {
        AsyncWarpConfig.get().setHotReloadSuppressed(false);
        AsyncWarpController ctrl = AsyncWarpController.get();
        ctrl.setPreviewZoom(1.0f);
        ctrl.setBenchmarkSimulate6DoF(false);
        ctrl.setBenchmarkVsyncMode(false);
        ctrl.setBenchmarkFrameListener(null);
    }

    private void restoreCameraType(Minecraft mc) {
        if (mc != null && mc.options != null && this.origCameraType != null) {
            mc.options.setCameraType(this.origCameraType);
        }
    }

    private SampleMetrics findScaleSample(int scalePct) {
        for (SampleMetrics s : this.passScaleSamples) {
            if (s.scalePct == scalePct) {
                return s;
            }
        }
        return null;
    }

    private void onAnyFrameCompleted(long endNanos, double worldRenderMs) {
        if (this.lastLiveFrameNs > 0L && endNanos > this.lastLiveFrameNs) {
            long dtNs = endNanos - this.lastLiveFrameNs;
            if (dtNs < 2_000_000_000L) {
                int idx = this.liveHead & (LIVE_RING_SIZE - 1);
                this.liveEndNanos[idx] = endNanos;
                this.liveDtMs[idx] = dtNs / 1_000_000.0;
                this.liveHead++;
                if (this.liveCount < LIVE_RING_SIZE) {
                    this.liveCount++;
                }
            }
        }
        this.lastLiveFrameNs = endNanos;
    }

    private void onWorldFrameCompleted(
            long endNanos,
            double worldRenderMs,
            boolean irisActive,
            int scalePct,
            int overscanPct
    ) {
        // Feed active benchmark probe warmup/sampling (split frames only)
        if (this.runState == RunState.CONFIG_APPLY_WARMUP) {
            if (scalePct == this.activeProbeScale && overscanPct == this.activeProbeOverscan
                    && irisActive == this.currentPassShaders) {
                if (this.probeWarmupFrames == 0) {
                    this.probeWarmupFirstFrameNanos = endNanos;
                }
                this.probeWarmupFrames++;
            }
        } else if (this.runState == RunState.SAMPLING) {
            if (scalePct != this.activeProbeScale || overscanPct != this.activeProbeOverscan
                    || irisActive != this.currentPassShaders) {
                return;
            }
            if (this.lastProbeFrameNanos > 0L && endNanos > this.lastProbeFrameNanos
                    && this.sampleIntervalCount < SAMPLE_HARD_CAP_FRAMES) {
                double dtMs = (endNanos - this.lastProbeFrameNanos) / 1_000_000.0;
                this.sampleIntervalsMs[this.sampleIntervalCount++] = dtMs;
                this.sampleWorldRenderMsSum += worldRenderMs;
                this.sampleWarpGpuMsSum += AsyncWarpController.get().getGpuWarpMs();
            } else if (this.lastProbeFrameNanos == 0L) {
                this.sampleFirstFrameNanos = endNanos;
            }
            this.sampleLastFrameNanos = endNanos;
            this.lastProbeFrameNanos = endNanos;
        }
    }

    /**
     * Computes 3-slice contiguous macro FPS drift (std / mean) for Step 4/5 variance checks,
     * rejecting single-frame OS/GC micro-jitter that causes false positives at high FPS.
     */
    private static double computeMacroDriftRatio(double[] intervalsMs) {
        int n = intervalsMs.length;
        if (n < 9) return 0.0;
        int sliceLen = n / 3;
        double f0 = BenchmarkSolver.computeTrimmedStats(Arrays.copyOfRange(intervalsMs, 0, sliceLen)).trimmedFps;
        double f1 = BenchmarkSolver.computeTrimmedStats(Arrays.copyOfRange(intervalsMs, sliceLen, sliceLen * 2)).trimmedFps;
        double f2 = BenchmarkSolver.computeTrimmedStats(Arrays.copyOfRange(intervalsMs, sliceLen * 2, n)).trimmedFps;
        double mean = (f0 + f1 + f2) / 3.0;
        if (mean <= 1e-4) return 0.0;
        double var = ((f0 - mean) * (f0 - mean) + (f1 - mean) * (f1 - mean) + (f2 - mean) * (f2 - mean)) / 3.0;
        return Math.sqrt(var) / mean;
    }

    private void recomputeLiveStability(long nowNs) {
        long winStart = nowNs - STAB_WINDOW_NS;
        double[] allDt = new double[this.liveCount];
        long[] allEnd = new long[this.liveCount];
        int n = 0;
        long oldestEnd = nowNs;
        for (int i = 0; i < this.liveCount; i++) {
            int idx = (this.liveHead - 1 - i) & (LIVE_RING_SIZE - 1);
            long t = this.liveEndNanos[idx];
            if (t < winStart) break;
            allEnd[n] = t;
            allDt[n] = this.liveDtMs[idx];
            if (t < oldestEnd) oldestEnd = t;
            n++;
        }
        double spanSec = Math.max(0.0, (nowNs - oldestEnd) / 1_000_000_000.0);
        this.liveCollectedSec = Math.min(3.0, spanSec);

        if (n < 12 || (nowNs - oldestEnd) < STAB_MIN_SPAN_NS) {
            if (n >= 2) {
                this.liveFps = BenchmarkSolver.computeTrimmedStats(Arrays.copyOf(allDt, n)).trimmedFps;
            }
            this.stabilityState = StabilityState.COLLECTING;
            return;
        }

        double[] dts = Arrays.copyOf(allDt, n);
        TrimmedStats overall = BenchmarkSolver.computeTrimmedStats(dts);
        this.liveFps = overall.trimmedFps;

        if (this.lastPlayerMoveNanos > 0L && (nowNs - this.lastPlayerMoveNanos) < 1_500_000_000L) {
            this.stabilityState = StabilityState.MOVING;
            return;
        }

        // Partition into 6 x 0.5s buckets
        double[][] bucketVals = new double[STAB_BUCKET_COUNT][];
        int[] bucketCounts = new int[STAB_BUCKET_COUNT];
        for (int b = 0; b < STAB_BUCKET_COUNT; b++) {
            bucketVals[b] = new double[n];
        }
        int severeHitches = 0;
        double maxDt = 0.0;
        double hitchThresh = Math.max(60.0, 3.0 * overall.medianMs);
        for (int i = 0; i < n; i++) {
            double dt = allDt[i];
            if (dt > maxDt) maxDt = dt;
            if (dt > hitchThresh) severeHitches++;
            int b = (int) ((allEnd[i] - winStart) / STAB_BUCKET_NS);
            if (b >= 0 && b < STAB_BUCKET_COUNT) {
                bucketVals[b][bucketCounts[b]++] = dt;
            }
        }

        double[] bFps = new double[STAB_BUCKET_COUNT];
        int validBuckets = 0;
        for (int b = 0; b < STAB_BUCKET_COUNT; b++) {
            if (bucketCounts[b] >= 2) {
                bFps[validBuckets++] = BenchmarkSolver.computeTrimmedStats(
                        Arrays.copyOf(bucketVals[b], bucketCounts[b])).trimmedFps;
            }
        }
        if (validBuckets < 4) {
            this.stabilityState = StabilityState.COLLECTING;
            return;
        }

        double sum = 0.0;
        for (int i = 0; i < validBuckets; i++) sum += bFps[i];
        double mean = sum / validBuckets;
        double varSum = 0.0;
        for (int i = 0; i < validBuckets; i++) {
            double d = bFps[i] - mean;
            varSum += d * d;
        }
        double macroDriftPct = mean > 1e-4 ? (Math.sqrt(varSum / validBuckets) / mean) * 100.0 : 0.0;
        this.liveMacroDriftPct = macroDriftPct;

        int half = validBuckets / 2;
        double oldSum = 0.0, newSum = 0.0;
        for (int i = 0; i < half; i++) oldSum += bFps[i];
        for (int i = half; i < validBuckets; i++) newSum += bFps[i];
        double oldMean = oldSum / Math.max(1, half);
        double newMean = newSum / Math.max(1, validBuckets - half);
        double trendPct = mean > 1e-4 ? (Math.abs(newMean - oldMean) / mean) * 100.0 : 0.0;

        if (severeHitches >= 2 || maxDt > 120.0) {
            this.stabilityState = StabilityState.HITCHING;
        } else if (macroDriftPct > 8.0 || trendPct > 10.0) {
            this.stabilityState = StabilityState.DRIFTING;
        } else {
            this.stabilityState = StabilityState.STABLE;
        }
    }

    private static boolean hasRenderedAllWorldChunks(Minecraft mc) {
        //? if >=1.21 {
        return mc.levelRenderer.hasRenderedAllSections();
        //?} else {
        /*return mc.levelRenderer.hasRenderedAllChunks();
        *///?}
    }

    private static int countRenderedWorldChunks(Minecraft mc) {
        //? if >=1.21 {
        return mc.levelRenderer.countRenderedSections();
        //?} else {
        /*return mc.levelRenderer.countRenderedChunks();
        *///?}
    }

    private static String tr(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }
}
