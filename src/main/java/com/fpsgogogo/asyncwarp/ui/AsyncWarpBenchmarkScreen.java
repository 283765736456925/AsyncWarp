package com.fpsgogogo.asyncwarp.ui;

import com.fpsgogogo.asyncwarp.benchmark.BenchmarkPreset;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSession;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSession.StabilityState;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.CombinedRecommendation;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.ModeRecommendation;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.OverscanEval;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.OverscanStrategy;
import com.fpsgogogo.asyncwarp.benchmark.BenchmarkSolver.VsyncStatus;
import com.fpsgogogo.asyncwarp.benchmark.VramSnapshot;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector.DetectedConflict;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector.ScanReport;
import com.fpsgogogo.asyncwarp.compat.ShaderConflictDetector.Severity;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController.PreviewCameraState;
import com.fpsgogogo.asyncwarp.win32.Win32Util;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Vanilla MC 1.21.1 Auto-Benchmark & Config Recommendation Wizard:
 *  - No-shader flow (6 steps): Setup -> SR Preview -> Run -> Overscan A/B -> Motion Blur -> Result
 *  - Shader flow (8 steps):    Setup -> Select Shader -> Conflict Check -> SR Preview -> Run -> Overscan A/B -> Motion Blur -> Result
 */
public final class AsyncWarpBenchmarkScreen extends Screen {
    public enum Step {
        ENV_AND_SHADER,
        SELECT_SHADER,
        SHADER_CONFLICTS,
        SR_PREVIEW,
        RUNNING,
        OVERSCAN_PREVIEW,
        MOTION_BLUR,
        RESULT
    }

    private static final int COL_WHITE = 0xFFFFFFFF;
    private static final int COL_TEXT = 0xFFE0E0E0;
    private static final int COL_GRAY = 0xFFAAAAAA;
    private static final int COL_GREEN = 0xFF55FF55;
    private static final int COL_YELLOW = 0xFFFFFF55;
    private static final int COL_AQUA = 0xFF55FFFF;
    private static final int COL_RED = 0xFFFF5555;
    private static final int COL_BORDER = 0xFF707070;
    private static final int COL_OUTER_SHADOW = 0xC0000000;
    private static final int COL_INSET_BORDER = 0xFF555555;

    private final Screen parent;
    private final BenchmarkSession session;
    private Step step = Step.ENV_AND_SHADER;
    private boolean exitingCleanly = false;

    // Step 2: Shaderpack selection state
    private List<String> shaderPacks = new ArrayList<>();
    private double shaderScroll = 0.0;
    private int shaderListX, shaderListY, shaderListW, shaderListH;
    private static final int SHADER_ROW_H = 18;
    private String step2Error = "";
    private boolean step2PendingLoad = false;
    private int step2LoadNoticeFrames = 0;

    // Step 3 (shader flow): Shader conflict detection & two-step confirmation state
    private double conflictScroll = 0.0;
    private int conflictListX, conflictListY, conflictListW, conflictListH;
    private static final int CONFLICT_ROW_H = 29;
    private int conflictDetailX, conflictDetailY, conflictDetailW, conflictDetailH;
    private String conflictError = "";
    private boolean conflictPendingApply = false;
    private boolean conflictPendingKeepAll = false;
    private int conflictApplyNoticeFrames = 0;
    private Button conflictApplyBtn;
    private boolean confirmingKeepConflicts = false;
    private boolean modalKeepAll = false;
    private int keepModalX, keepModalY, keepModalW, keepModalH;
    private List<FormattedCharSequence> keepModalBodyLines = List.of();
    private int keepModalFirstLine;
    private Button keepModalBackBtn;
    private Button keepModalConfirmBtn;

    // Step 3: Large-GUI-proof SR preview state
    private static final float[] ZOOM_LEVELS = {1.0f, 1.5f, 2.0f, 3.0f, 4.0f};
    private boolean previewUiHidden = false;
    private int hiddenPillW = 220;
    private boolean compareNativeActive = false;
    private int zoomIdx = 0;
    private Button zoomBtn;
    private float previewScale = 1.0f;
    private int dockX, dockY, dockW, dockH;
    private final List<Button> previewButtons = new ArrayList<>();
    private boolean rmbDragging = false;
    private double lastMouseX = 0.0;
    private double lastMouseY = 0.0;

    // Step 5 (Overscan strategy A/B) & Step 6 (Motion Blur) shared live pan state
    private static final float[] MOTION_BLUR_PRESETS = {0.0f, 0.25f, 0.50f, 0.75f, 1.00f};
    private static final String[] MOTION_BLUR_KEYS = {
            "screen.asyncwarp.bench.mb.off",
            "screen.asyncwarp.bench.mb.light",
            "screen.asyncwarp.bench.mb.medium",
            "screen.asyncwarp.bench.mb.strong",
            "screen.asyncwarp.bench.mb.cinematic"
    };
    private static final String[] MOTION_BLUR_SHORT_KEYS = {
            "screen.asyncwarp.bench.mb.off.short",
            "screen.asyncwarp.bench.mb.light.short",
            "screen.asyncwarp.bench.mb.medium.short",
            "screen.asyncwarp.bench.mb.strong.short",
            "screen.asyncwarp.bench.mb.cinematic.short"
    };
    private boolean compareOtherStrategyActive = false;
    private boolean overscanPreviewFromResult = false;
    private Button osStrategyPureOobBtn;
    private Button osStrategyBalancedBtn;
    private Button resultPureOobBtn;
    private Button resultBalancedBtn;
    private boolean compareBlurOffActive = false;
    private boolean autoPanActive = true;
    private boolean panHasSavedPose = false;
    private float panSavedYaw = 0.0f;
    private float panSavedPitch = 0.0f;
    private Button autoPanBtn;
    private boolean rmbUsingWin32Cursor = false;
    private float rmbFallbackYaw = 0.0f;
    private float rmbFallbackPitch = 0.0f;
    private final float[] previewYawPitchScratch = new float[2];
    private final int[] previewCursorScratch = new int[2];

    // Step 5: Report scroll state
    private double resultScroll = 0.0;
    private int resultViewportTop, resultViewportBottom, resultContentH;
    private int panelX, panelY, panelW, panelH;

    // Step 7: Discard confirmation modal state
    private boolean confirmingDiscard = false;
    private int discardModalX, discardModalY, discardModalW, discardModalH;
    private List<FormattedCharSequence> discardModalBodyLines = List.of();
    private Button discardConfirmBtn;
    private Button discardCancelBtn;

    // Step 1 dynamic buttons
    private Button shaderYesBtn;
    private Button shaderNoBtn;

    public AsyncWarpBenchmarkScreen(Screen parent) {
        super(Component.translatable("screen.asyncwarp.bench.title"));
        this.parent = parent;
        Minecraft mc = Minecraft.getInstance();
        this.session = new BenchmarkSession(mc);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static boolean isPreviewDockStep(Step s) {
        return s == Step.SR_PREVIEW || s == Step.OVERSCAN_PREVIEW || s == Step.MOTION_BLUR;
    }

    private static boolean isPanPreviewStep(Step s) {
        return s == Step.OVERSCAN_PREVIEW || s == Step.MOTION_BLUR;
    }

    private static OverscanStrategy oppositeStrategy(OverscanStrategy s) {
        return s == OverscanStrategy.BALANCED_FPS ? OverscanStrategy.PURE_OOB : OverscanStrategy.BALANCED_FPS;
    }

    public boolean shouldHideTelemetryHud() {
        return isPreviewDockStep(this.step);
    }

    @Override
    protected void init() {
        super.init();
        rebuildStepWidgets();
    }

    private int getTotalDisplaySteps() {
        return this.session.isUseShaders() ? 8 : 6;
    }

    private int getCurrentDisplayStepNumber() {
        boolean sh = this.session.isUseShaders();
        return switch (this.step) {
            case ENV_AND_SHADER -> 1;
            case SELECT_SHADER -> 2;
            case SHADER_CONFLICTS -> 3;
            case SR_PREVIEW -> sh ? 4 : 2;
            case RUNNING -> sh ? 5 : 3;
            case OVERSCAN_PREVIEW -> sh ? 6 : 4;
            case MOTION_BLUR -> sh ? 7 : 5;
            case RESULT -> sh ? 8 : 6;
        };
    }

    private void setStep(Step next) {
        if (isPanPreviewStep(this.step) && !isPanPreviewStep(next)) {
            restorePanPreviewPose();
        }
        this.step = next;
        this.step2Error = "";
        this.step2PendingLoad = false;
        this.conflictError = "";
        this.conflictPendingApply = false;
        this.confirmingKeepConflicts = false;
        this.compareNativeActive = false;
        this.compareOtherStrategyActive = false;
        if (next != Step.OVERSCAN_PREVIEW) {
            this.overscanPreviewFromResult = false;
        }
        this.compareBlurOffActive = false;
        this.confirmingDiscard = false;
        this.rmbDragging = false;
        this.rmbUsingWin32Cursor = false;
        applyZoomIndex(0);
        if (next == Step.SELECT_SHADER) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            refreshShaderList();
        } else if (next == Step.SHADER_CONFLICTS) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            this.conflictScroll = 0.0;
            this.session.scanConflictsForSelectedPack(this.minecraft);
        } else if (next == Step.SR_PREVIEW) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            this.previewUiHidden = false;
            this.session.applyPreviewPreset(this.session.getFloorPreset());
        } else if (next == Step.OVERSCAN_PREVIEW) {
            this.previewUiHidden = false;
            this.autoPanActive = true;
            if (!this.panHasSavedPose && this.minecraft != null && this.minecraft.player != null) {
                this.panSavedYaw = this.minecraft.player.getYRot();
                this.panSavedPitch = this.minecraft.player.getXRot();
                this.panHasSavedPose = true;
            }
            if (this.panHasSavedPose) {
                AsyncWarpController.get().setPreviewCameraState(
                        PreviewCameraState.autoPan(this.panSavedYaw, this.panSavedPitch, System.nanoTime(), 4.4, 38.0));
            } else {
                AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            }
            // Keep motion blur OFF while comparing overscan edge stretching
            this.session.applyOverscanStrategyPreview(this.session.getChosenOverscanStrategy(), 0.0f);
        } else if (next == Step.MOTION_BLUR) {
            this.previewUiHidden = false;
            this.autoPanActive = true;
            if (!this.panHasSavedPose && this.minecraft != null && this.minecraft.player != null) {
                this.panSavedYaw = this.minecraft.player.getYRot();
                this.panSavedPitch = this.minecraft.player.getXRot();
                this.panHasSavedPose = true;
            }
            if (this.panHasSavedPose) {
                AsyncWarpController.get().setPreviewCameraState(
                        PreviewCameraState.autoPan(this.panSavedYaw, this.panSavedPitch, System.nanoTime(), 3.4, 32.0));
            } else {
                AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            }
            this.session.applyMotionBlurPreview(this.session.getChosenMotionBlurStrength());
        } else if (next == Step.RUNNING) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            this.session.startBenchmark(this.minecraft);
        } else if (next == Step.RESULT) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
            this.resultScroll = 0.0;
        } else {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
        }
        rebuildStepWidgets();
    }

    private void restorePanPreviewPose() {
        this.autoPanActive = false;
        this.rmbDragging = false;
        this.rmbUsingWin32Cursor = false;
        AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
        if (this.panHasSavedPose && this.minecraft != null && this.minecraft.player != null) {
            syncPlayerYawPitch(this.panSavedYaw, this.panSavedPitch);
        }
        this.panHasSavedPose = false;
    }

    private void syncPlayerYawPitch(float yaw, float pitch) {
        if (this.minecraft == null || this.minecraft.player == null) return;
        float clampedPitch = Mth.clamp(pitch, -90.0f, 90.0f);
        this.minecraft.player.setYRot(yaw);
        this.minecraft.player.yRotO = yaw;
        this.minecraft.player.setXRot(clampedPitch);
        this.minecraft.player.xRotO = clampedPitch;
        this.minecraft.player.yHeadRot = yaw;
        this.minecraft.player.yHeadRotO = yaw;
    }

    private void sampleLivePreviewYawPitch(float[] outYawPitch) {
        PreviewCameraState pv = AsyncWarpController.get().getPreviewCameraState();
        if (pv.active) {
            pv.sampleYawPitch(System.nanoTime(), outYawPitch, this.previewCursorScratch);
            return;
        }
        if (this.minecraft != null && this.minecraft.player != null) {
            outYawPitch[0] = this.minecraft.player.getYRot();
            outYawPitch[1] = this.minecraft.player.getXRot();
        } else {
            outYawPitch[0] = this.panSavedYaw;
            outYawPitch[1] = this.panSavedPitch;
        }
    }

    private void beginRmbDrag(double mouseX, double mouseY) {
        sampleLivePreviewYawPitch(this.previewYawPitchScratch);
        float curYaw = this.previewYawPitchScratch[0];
        float curPitch = Mth.clamp(this.previewYawPitchScratch[1], -90.0f, 90.0f);
        if (isPanPreviewStep(this.step) && this.autoPanActive) {
            this.autoPanActive = false;
            updateAutoPanLabel();
        }
        syncPlayerYawPitch(curYaw, curPitch);
        if (this.minecraft != null && this.minecraft.getWindow() != null
                && Win32Util.getCursorPos(this.previewCursorScratch)) {
            double degPerPhysPx = ((double) this.minecraft.getWindow().getGuiScaledWidth()
                    / Math.max(1, this.minecraft.getWindow().getScreenWidth())) * 0.45;
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.rmbDrag(
                    this.previewCursorScratch[0], this.previewCursorScratch[1], curYaw, curPitch, degPerPhysPx));
            this.rmbUsingWin32Cursor = true;
        } else {
            this.rmbUsingWin32Cursor = false;
            this.rmbFallbackYaw = curYaw;
            this.rmbFallbackPitch = curPitch;
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.stationary(curYaw, curPitch));
        }
        this.rmbDragging = true;
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;
    }

    private void finishRmbDrag() {
        if (!this.rmbDragging) return;
        sampleLivePreviewYawPitch(this.previewYawPitchScratch);
        float yaw = this.previewYawPitchScratch[0];
        float pitch = Mth.clamp(this.previewYawPitchScratch[1], -90.0f, 90.0f);
        syncPlayerYawPitch(yaw, pitch);
        this.rmbDragging = false;
        this.rmbUsingWin32Cursor = false;
        if (isPanPreviewStep(this.step)) {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.stationary(yaw, pitch));
        } else {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
        }
    }

    private int nearestMotionBlurPresetIdx(float strength) {
        int bestIdx = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < MOTION_BLUR_PRESETS.length; i++) {
            float d = Math.abs(MOTION_BLUR_PRESETS[i] - strength);
            if (d < bestDiff) {
                bestDiff = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private void applyZoomIndex(int idx) {
        this.zoomIdx = Mth.clamp(idx, 0, ZOOM_LEVELS.length - 1);
        float z = ZOOM_LEVELS[this.zoomIdx];
        AsyncWarpController.get().setPreviewZoom(z);
        if (this.zoomBtn != null) {
            this.zoomBtn.setMessage(Component.translatable("screen.asyncwarp.bench.step3.zoom",
                    formatZoom(z)));
        }
    }

    private static String formatZoom(float z) {
        return Math.abs(z - Math.round(z)) < 0.05f
                ? (Math.round(z) + "x")
                : String.format(Locale.ROOT, "%.1fx", z);
    }

    private void refreshShaderList() {
        this.shaderPacks = new ArrayList<>(IrisCompat.enumerateShaderPacks());
        String cur = this.session.getSelectedShaderPack();
        if ((cur == null || cur.isEmpty() || !this.shaderPacks.contains(cur)) && !this.shaderPacks.isEmpty()) {
            String active = IrisCompat.getConfiguredShaderPackName();
            if (!active.isEmpty() && this.shaderPacks.contains(active)) {
                this.session.setSelectedShaderPack(active);
            } else {
                this.session.setSelectedShaderPack(this.shaderPacks.get(0));
            }
        }
        this.shaderScroll = 0.0;
    }

    private void rebuildStepWidgets() {
        this.clearWidgets();
        this.previewButtons.clear();
        this.zoomBtn = null;
        this.autoPanBtn = null;
        this.osStrategyPureOobBtn = null;
        this.osStrategyBalancedBtn = null;
        this.resultPureOobBtn = null;
        this.resultBalancedBtn = null;
        this.conflictApplyBtn = null;

        switch (this.step) {
            case ENV_AND_SHADER -> buildStep1Widgets();
            case SELECT_SHADER -> buildStep2Widgets();
            case SHADER_CONFLICTS -> buildStepConflictsWidgets();
            case SR_PREVIEW -> buildStep3Widgets();
            case RUNNING -> buildStep4Widgets();
            case OVERSCAN_PREVIEW -> buildStepOverscanPreviewWidgets();
            case MOTION_BLUR -> buildStepMotionBlurWidgets();
            case RESULT -> buildStep5Widgets();
        }
        if (this.step == Step.SHADER_CONFLICTS && this.confirmingKeepConflicts) {
            layoutKeepConflictsModal();
        }
    }

    // =========================================================================
    // Step 1: Scene Stability & Shader Intent
    // =========================================================================

    private void buildStep1Widgets() {
        this.panelW = Math.min(340, Math.max(250, this.width - 20));
        this.panelH = Math.min(Math.max(186, this.height - 20), 218);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        boolean irisLoaded = IrisCompat.isIrisLoaded();
        boolean fabulous = Minecraft.useShaderTransparency();
        int gap = 6;
        int optW = (this.panelW - 24 - gap) / 2;
        int optY = this.panelY + this.panelH - 64;

        this.shaderYesBtn = Button.builder(Component.empty(), b -> {
            this.session.setUseShaders(true);
            updateStep1ToggleLabels();
        }).bounds(this.panelX + 12, optY, optW, 20).build();
        this.shaderYesBtn.active = irisLoaded && !fabulous;

        this.shaderNoBtn = Button.builder(Component.empty(), b -> {
            this.session.setUseShaders(false);
            updateStep1ToggleLabels();
        }).bounds(this.panelX + 12 + optW + gap, optY, this.panelW - 24 - optW - gap, 20).build();
        this.shaderNoBtn.active = !fabulous;

        updateStep1ToggleLabels();
        this.addRenderableWidget(this.shaderYesBtn);
        this.addRenderableWidget(this.shaderNoBtn);

        int footY = this.panelY + this.panelH - 28;
        int cancelW = 92;
        int nextW = this.panelW - 24 - cancelW - gap;
        this.addRenderableWidget(Button.builder(
                Component.translatable("screen.asyncwarp.bench.btn.cancel"),
                b -> cancelAndClose()
        ).bounds(this.panelX + 12, footY, cancelW, 20).build());

        Button nextBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step1.next"),
                b -> {
                    if (this.session.isUseShaders()) {
                        setStep(Step.SELECT_SHADER);
                    } else {
                        setStep(Step.SR_PREVIEW);
                    }
                }
        ).bounds(this.panelX + 12 + cancelW + gap, footY, nextW, 20).build();
        nextBtn.active = !fabulous;
        this.addRenderableWidget(nextBtn);
    }

    private void updateStep1ToggleLabels() {
        boolean yes = this.session.isUseShaders();
        if (this.shaderYesBtn != null) {
            String raw = Component.translatable("screen.asyncwarp.bench.shader.yes").getString();
            this.shaderYesBtn.setMessage(Component.literal(yes ? ("§a[" + raw + "]") : raw));
        }
        if (this.shaderNoBtn != null) {
            String raw = Component.translatable("screen.asyncwarp.bench.shader.no").getString();
            this.shaderNoBtn.setMessage(Component.literal(!yes ? ("§b[" + raw + "]") : raw));
        }
    }

    // =========================================================================
    // Step 2: Select Common Iris Shaderpack
    // =========================================================================

    private void buildStep2Widgets() {
        this.panelW = Math.min(350, Math.max(250, this.width - 20));
        this.panelH = Math.min(Math.max(170, this.height - 20), 230);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        this.shaderListX = this.panelX + 12;
        this.shaderListY = this.panelY + 34;
        this.shaderListW = this.panelW - 24;
        this.shaderListH = Math.max(60, this.panelH - 86);

        int gap = 4;
        if (this.shaderPacks.isEmpty()) {
            int bw = (this.panelW - 24 - gap * 2) / 3;
            int by = this.shaderListY + this.shaderListH / 2 + 12;
            this.addRenderableWidget(Button.builder(
                    Component.translatable("screen.asyncwarp.bench.step2.open_dir"),
                    b -> openShaderpacksDir()
            ).bounds(this.panelX + 12, by, bw, 20).build());
            this.addRenderableWidget(Button.builder(
                    Component.translatable("screen.asyncwarp.bench.step2.refresh"),
                    b -> {
                        refreshShaderList();
                        rebuildStepWidgets();
                    }
            ).bounds(this.panelX + 12 + bw + gap, by, bw, 20).build());
            this.addRenderableWidget(Button.builder(
                    Component.translatable("screen.asyncwarp.bench.step2.use_noshader"),
                    b -> {
                        this.session.setUseShaders(false);
                        setStep(Step.SR_PREVIEW);
                    }
            ).bounds(this.panelX + 12 + (bw + gap) * 2, by, this.panelW - 24 - (bw + gap) * 2, 20).build());
        }

        int footY = this.panelY + this.panelH - 28;
        int backW = 76;
        int confirmW = this.panelW - 24 - backW - gap;
        this.addRenderableWidget(Button.builder(
                Component.translatable("screen.asyncwarp.btn.back"),
                b -> setStep(Step.ENV_AND_SHADER)
        ).bounds(this.panelX + 12, footY, backW, 20).build());

        Button confirmBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step2.confirm"),
                b -> onConfirmShaderPack()
        ).bounds(this.panelX + 12 + backW + gap, footY, confirmW, 20).build();
        confirmBtn.active = !this.shaderPacks.isEmpty() && !this.session.getSelectedShaderPack().isEmpty();
        this.addRenderableWidget(confirmBtn);
    }

    private void onConfirmShaderPack() {
        String pack = this.session.getSelectedShaderPack();
        if (pack == null || pack.isEmpty()) return;

        // Skip reload if the exact selected shaderpack is already live
        String activeName = IrisCompat.getConfiguredShaderPackName();
        if (IrisCompat.isShaderPackInUse() && pack.equals(activeName)) {
            setStep(Step.SHADER_CONFLICTS);
            return;
        }
        this.step2Error = "";
        this.step2PendingLoad = true;
        this.step2LoadNoticeFrames = 2;
    }

    private void executeStep2ShaderLoad() {
        this.step2PendingLoad = false;
        String pack = this.session.getSelectedShaderPack();
        boolean ok = IrisCompat.applyShaderState(true, pack);
        if (!ok) {
            String err = IrisCompat.getLastLoadError();
            this.step2Error = err.isEmpty()
                    ? Component.translatable("screen.asyncwarp.bench.step2.load_failed").getString()
                    : err;
            return;
        }
        setStep(Step.SHADER_CONFLICTS);
    }

    // =========================================================================
    // Step 3 (Shader Flow): One-Click Shader Conflict Closure + Two-Step Confirm
    // =========================================================================

    private void buildStepConflictsWidgets() {
        this.panelW = Math.min(410, Math.max(260, this.width - 16));
        this.panelH = Math.min(Math.max(200, this.height - 16), 278);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        ScanReport report = this.session.getConflictScanReport();
        List<DetectedConflict> active = report != null ? report.activeConflicts() : List.of();
        int footY = this.panelY + this.panelH - 26;
        int gap = 4;

        if (active.isEmpty()) {
            int backW = 76;
            int contW = this.panelW - 20 - backW - gap;
            this.addRenderableWidget(Button.builder(
                    Component.translatable("screen.asyncwarp.btn.back"),
                    b -> setStep(Step.SELECT_SHADER)
            ).bounds(this.panelX + 10, footY, backW, 20).build());

            int contX = this.panelX + 10 + backW + gap;
            Component label = Component.translatable("screen.asyncwarp.bench.conflict.clean_continue");
            Button.OnPress proceed = b -> {
                this.session.applyConflictSelection(true);
                setStep(Step.SR_PREVIEW);
            };
            this.addRenderableWidget(report == null
                    ? Button.builder(label, proceed).bounds(contX, footY, contW, 20).build()
                    : TintedButton.green(contX, footY, contW, 20, label, proceed));
            return;
        }

        this.conflictListX = this.panelX + 10;
        this.conflictListY = this.panelY + 33;
        this.conflictListW = this.panelW - 20;
        this.conflictDetailH = (this.height < 260) ? 34 : 42;
        int errGap = this.conflictError.isEmpty() ? 0 : 12;
        this.conflictListH = Math.max(CONFLICT_ROW_H + 4, this.panelH - 33 - this.conflictDetailH - 36 - errGap);
        this.conflictDetailX = this.conflictListX;
        this.conflictDetailY = this.conflictListY + this.conflictListH + 4;
        this.conflictDetailW = this.conflictListW;

        int avail = this.panelW - 20 - gap * 2;
        int backW = 62;
        int keepW = Math.min(98, Math.max(76, (avail - backW) * 40 / 100));
        int applyW = avail - backW - keepW;

        this.addRenderableWidget(Button.builder(
                Component.translatable("screen.asyncwarp.btn.back"),
                b -> setStep(Step.SELECT_SHADER)
        ).bounds(this.panelX + 10, footY, backW, 20).build());

        this.addRenderableWidget(TintedButton.red(
                this.panelX + 10 + backW + gap, footY, keepW, 20,
                Component.translatable("screen.asyncwarp.bench.conflict.btn.keep_all"),
                b -> openKeepConflictsModal(true)
        ));

        this.conflictApplyBtn = TintedButton.green(
                this.panelX + 10 + backW + keepW + gap * 2, footY, applyW, 20,
                Component.empty(),
                b -> onClickConflictApply()
        );
        updateConflictApplyButtonLabel();
        this.addRenderableWidget(this.conflictApplyBtn);
    }

    private void updateConflictApplyButtonLabel() {
        if (this.conflictApplyBtn == null) return;
        ScanReport report = this.session.getConflictScanReport();
        int total = report != null ? report.activeConflicts().size() : 0;
        int checked = this.session.getCheckedActiveConflicts().size();
        if (checked == 0) {
            this.conflictApplyBtn.setMessage(Component.translatable("screen.asyncwarp.bench.conflict.btn.keep_continue"));
        } else if (checked == total) {
            this.conflictApplyBtn.setMessage(Component.translatable("screen.asyncwarp.bench.conflict.btn.close_all"));
        } else {
            this.conflictApplyBtn.setMessage(Component.translatable(
                    "screen.asyncwarp.bench.conflict.btn.close_partial", checked, total));
        }
    }

    private void onClickConflictApply() {
        List<DetectedConflict> unchecked = this.session.getUncheckedActiveConflicts();
        if (!unchecked.isEmpty()) {
            // Player manually left >=1 conflict enabled -> require two-step risk confirmation!
            openKeepConflictsModal(false);
            return;
        }
        // All detected conflicts are checked -> apply directly with loading banner (cancel rolls back 100%).
        beginApplyConflicts(false);
    }

    private void beginApplyConflicts(boolean keepAll) {
        boolean needsReload = this.session.hasSelectedPackBackup()
                || (!keepAll && !this.session.getCheckedActiveConflicts().isEmpty());
        if (!needsReload) {
            this.session.applyConflictSelection(keepAll);
            setStep(Step.SR_PREVIEW);
            return;
        }
        this.conflictError = "";
        this.conflictPendingKeepAll = keepAll;
        this.conflictPendingApply = true;
        this.conflictApplyNoticeFrames = 2;
    }

    private void executePendingConflictApply() {
        this.conflictPendingApply = false;
        String err = this.session.applyConflictSelection(this.conflictPendingKeepAll);
        if (!err.isEmpty()) {
            this.conflictError = err;
            rebuildStepWidgets();
            return;
        }
        setStep(Step.SR_PREVIEW);
    }

    private void openKeepConflictsModal(boolean keepAll) {
        this.modalKeepAll = keepAll;
        layoutKeepConflictsModal();
        this.confirmingKeepConflicts = true;
    }

    private void layoutKeepConflictsModal() {
        this.keepModalW = Math.min(350, Math.max(244, this.width - 20));
        ScanReport report = this.session.getConflictScanReport();
        List<DetectedConflict> kept = this.modalKeepAll
                ? (report != null ? report.activeConflicts() : List.of())
                : this.session.getUncheckedActiveConflicts();

        Set<String> catNames = new LinkedHashSet<>();
        Set<String> riskLines = new LinkedHashSet<>();
        for (DetectedConflict dc : kept) {
            catNames.add(Component.translatable(dc.category().nameKey).getString());
            riskLines.add("• " + Component.translatable(dc.category().shortRiskKey).getString());
        }

        int wrapW = Math.max(100, this.keepModalW - 24);
        List<FormattedCharSequence> lines = new ArrayList<>();
        String itemsText = Component.translatable(
                "screen.asyncwarp.bench.conflict.modal.items", String.join("、", catNames)).getString();
        lines.addAll(this.font.split(Component.literal("§e" + itemsText), wrapW));
        lines.addAll(this.font.split(Component.translatable("screen.asyncwarp.bench.conflict.modal.risk_hdr"), wrapW));
        for (String r : riskLines) {
            lines.addAll(this.font.split(Component.literal("§c" + r), wrapW));
        }
        lines.addAll(this.font.split(Component.translatable("screen.asyncwarp.bench.conflict.modal.extra"), wrapW));

        this.keepModalFirstLine = 0;
        this.keepModalBodyLines = lines;
        this.keepModalH = Math.min(this.height - 16, Math.max(106, 28 + this.keepModalBodyLines.size() * 9 + 34));
        this.keepModalX = (this.width - this.keepModalW) / 2;
        this.keepModalY = (this.height - this.keepModalH) / 2;

        int btnGap = 6;
        int btnW = (this.keepModalW - 20 - btnGap) / 2;
        int btnY = this.keepModalY + this.keepModalH - 26;
        this.keepModalBackBtn = TintedButton.green(
                this.keepModalX + 10, btnY, btnW, 20,
                Component.translatable("screen.asyncwarp.bench.conflict.modal.back"),
                b -> this.confirmingKeepConflicts = false
        );
        this.keepModalConfirmBtn = TintedButton.red(
                this.keepModalX + 10 + btnW + btnGap, btnY, this.keepModalW - 20 - btnW - btnGap, 20,
                Component.translatable("screen.asyncwarp.bench.conflict.modal.confirm"),
                b -> {
                    this.confirmingKeepConflicts = false;
                    beginApplyConflicts(this.modalKeepAll);
                }
        );
    }

    private String formatConflictValueLabel(DetectedConflict dc, boolean current) {
        if (dc.isBoolean()) {
            boolean isOn = "ON".equalsIgnoreCase(current ? dc.currentValueLabel() : dc.targetOffValueLabel());
            return Component.translatable(isOn
                    ? "screen.asyncwarp.bench.conflict.val_on"
                    : "screen.asyncwarp.bench.conflict.val_off").getString();
        }
        return current ? dc.currentValueLabel() : dc.targetOffValueLabel();
    }

    private int getConflictMaxScroll() {
        ScanReport report = this.session.getConflictScanReport();
        int count = report != null ? report.activeConflicts().size() : 0;
        return Math.max(0, count * CONFLICT_ROW_H + 4 - this.conflictListH);
    }

    // =========================================================================
    // Step 3: Large-GUI-Proof 5-Preset SR Quality Floor Preview
    // =========================================================================

    private void buildStep3Widgets() {
        // Compute adaptive inverse scale so the bottom dock NEVER exceeds ~16% of screen height
        float scaleW = this.width < 460 ? (this.width / 460.0f) : 1.0f;
        float scaleH = this.height < 230 ? (this.height / 230.0f) : 1.0f;
        this.previewScale = Mth.clamp(Math.min(scaleW, scaleH), 0.65f, 1.0f);

        int vW = Math.round(this.width / this.previewScale);
        int vH = Math.round(this.height / this.previewScale);
        this.dockW = Math.min(448, Math.max(320, vW - 12));
        this.dockH = 48;
        this.dockX = (vW - this.dockW) / 2;
        this.dockY = vH - this.dockH - 4;

        BenchmarkPreset[] presets = BenchmarkPreset.values();
        int gap = 2;
        int pW = (this.dockW - 8 - gap * (presets.length - 1)) / presets.length;
        int row1Y = this.dockY + 4;
        boolean useShort = this.width < 460 || this.previewScale < 0.90f;

        for (int i = 0; i < presets.length; i++) {
            final BenchmarkPreset preset = presets[i];
            int bx = this.dockX + 4 + i * (pW + gap);
            int bw = (i == presets.length - 1) ? (this.dockX + this.dockW - 4 - bx) : pW;
            Button btn = Button.builder(Component.empty(), b -> {
                this.compareNativeActive = false;
                this.session.setFloorPreset(preset);
                this.session.applyPreviewPreset(preset);
                updatePreviewPresetLabels(useShort);
            }).bounds(bx, row1Y, bw, 18).build();
            this.previewButtons.add(btn);
        }
        updatePreviewPresetLabels(useShort);

        // Row 2: [Hide (H)] [Zoom 1x] [Compare (Space)] ... [Back] [Confirm & Test ->]
        int row2Y = this.dockY + 25;
        int hideW = 54;
        int zoomW = 52;
        int cmpW = 72;
        int backW = 40;
        int goW = 86;
        int rx = this.dockX + 4;

        Button hideBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.hide"),
                b -> this.previewUiHidden = true
        ).bounds(rx, row2Y, hideW, 18).build();
        this.previewButtons.add(hideBtn);
        rx += hideW + gap;

        this.zoomBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.zoom", formatZoom(ZOOM_LEVELS[this.zoomIdx])),
                b -> applyZoomIndex((this.zoomIdx + 1) % ZOOM_LEVELS.length)
        ).bounds(rx, row2Y, zoomW, 18).build();
        this.previewButtons.add(this.zoomBtn);
        rx += zoomW + gap;

        Button cmpBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.compare"),
                b -> {
                    this.compareNativeActive = !this.compareNativeActive;
                    this.session.applyPreviewPreset(this.compareNativeActive
                            ? BenchmarkPreset.NATIVE_100
                            : this.session.getFloorPreset());
                    updatePreviewPresetLabels(useShort);
                }
        ).bounds(rx, row2Y, cmpW, 18).build();
        this.previewButtons.add(cmpBtn);

        int rightX = this.dockX + this.dockW - 4;
        Button goBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.confirm"),
                b -> {
                    this.compareNativeActive = false;
                    setStep(Step.RUNNING);
                }
        ).bounds(rightX - goW, row2Y, goW, 18).build();
        this.previewButtons.add(goBtn);

        Button backBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.back"),
                b -> setStep(this.session.isUseShaders() ? Step.SHADER_CONFLICTS : Step.ENV_AND_SHADER)
        ).bounds(rightX - goW - gap - backW, row2Y, backW, 18).build();
        this.previewButtons.add(backBtn);
    }

    private void updatePreviewPresetLabels(boolean useShort) {
        BenchmarkPreset[] presets = BenchmarkPreset.values();
        BenchmarkPreset selected = this.session.getFloorPreset();
        for (int i = 0; i < presets.length && i < this.previewButtons.size(); i++) {
            BenchmarkPreset p = presets[i];
            String text = Component.translatable(useShort ? p.shortLabelKey() : p.labelKey).getString();
            boolean isSel = (p == selected) && !this.compareNativeActive;
            boolean isCmp = this.compareNativeActive && p == BenchmarkPreset.NATIVE_100;
            String styled = isCmp ? ("§e[" + text + "]") : (isSel ? ("§a[" + text + "]") : text);
            this.previewButtons.get(i).setMessage(Component.literal(styled));
        }
    }

    // =========================================================================
    // Step 5: Overscan Strategy Live A/B Comparison Preview
    // =========================================================================

    private void buildStepOverscanPreviewWidgets() {
        float scaleW = this.width < 460 ? (this.width / 460.0f) : 1.0f;
        float scaleH = this.height < 260 ? (this.height / 260.0f) : 1.0f;
        this.previewScale = Mth.clamp(Math.min(scaleW, scaleH), 0.65f, 1.0f);

        int vW = Math.round(this.width / this.previewScale);
        int vH = Math.round(this.height / this.previewScale);
        this.dockW = Math.min(456, Math.max(320, vW - 12));
        this.dockH = 76;
        this.dockX = (vW - this.dockW) / 2;
        this.dockY = vH - this.dockH - 4;

        boolean useShort = this.width < 460 || this.previewScale < 0.90f;
        int gap = 4;
        int row1Y = this.dockY + 4;
        int halfW = (this.dockW - 8 - gap) / 2;

        this.osStrategyPureOobBtn = Button.builder(Component.empty(), b -> {
            this.compareOtherStrategyActive = false;
            this.session.setChosenOverscanStrategy(OverscanStrategy.PURE_OOB);
            this.session.applyOverscanStrategyPreview(OverscanStrategy.PURE_OOB, 0.0f);
            updateOverscanStrategyLabels(useShort);
        }).bounds(this.dockX + 4, row1Y, halfW, 18).build();
        this.previewButtons.add(this.osStrategyPureOobBtn);

        this.osStrategyBalancedBtn = Button.builder(Component.empty(), b -> {
            this.compareOtherStrategyActive = false;
            this.session.setChosenOverscanStrategy(OverscanStrategy.BALANCED_FPS);
            this.session.applyOverscanStrategyPreview(OverscanStrategy.BALANCED_FPS, 0.0f);
            updateOverscanStrategyLabels(useShort);
        }).bounds(this.dockX + 4 + halfW + gap, row1Y, this.dockW - 8 - halfW - gap, 18).build();
        this.previewButtons.add(this.osStrategyBalancedBtn);
        updateOverscanStrategyLabels(useShort);

        // Row 3 (Row 2 is the inset Pros & Cons box rendered in renderStepOverscanPreview)
        int row3Y = this.dockY + 53;
        int ctrlGap = 2;
        int hideW = 54;
        int panW = 74;
        int cmpW = 72;
        int backW = 44;
        int goW = 86;
        int rx = this.dockX + 4;

        this.previewButtons.add(Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.hide"),
                b -> this.previewUiHidden = true
        ).bounds(rx, row3Y, hideW, 18).build());
        rx += hideW + ctrlGap;

        this.autoPanBtn = Button.builder(
                Component.empty(),
                b -> toggleAutoPan()
        ).bounds(rx, row3Y, panW, 18).build();
        updateAutoPanLabel();
        this.previewButtons.add(this.autoPanBtn);
        rx += panW + ctrlGap;

        this.previewButtons.add(Button.builder(
                Component.translatable("screen.asyncwarp.bench.step_os.compare"),
                b -> {
                    this.compareOtherStrategyActive = !this.compareOtherStrategyActive;
                    OverscanStrategy previewStrat = this.compareOtherStrategyActive
                            ? oppositeStrategy(this.session.getChosenOverscanStrategy())
                            : this.session.getChosenOverscanStrategy();
                    this.session.applyOverscanStrategyPreview(previewStrat, 0.0f);
                    updateOverscanStrategyLabels(useShort);
                }
        ).bounds(rx, row3Y, cmpW, 18).build());

        int rightX = this.dockX + this.dockW - 4;
        this.previewButtons.add(Button.builder(
                Component.translatable(this.overscanPreviewFromResult
                        ? "screen.asyncwarp.bench.step_os.return_result"
                        : "screen.asyncwarp.bench.step_os.confirm"),
                b -> {
                    if (this.overscanPreviewFromResult) {
                        returnToResultFromOverscanPreview();
                    } else {
                        this.compareOtherStrategyActive = false;
                        setStep(Step.MOTION_BLUR);
                    }
                }
        ).bounds(rightX - goW, row3Y, goW, 18).build());

        this.previewButtons.add(Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.back"),
                b -> {
                    if (this.overscanPreviewFromResult) {
                        returnToResultFromOverscanPreview();
                    } else {
                        setStep(Step.SR_PREVIEW);
                    }
                }
        ).bounds(rightX - goW - ctrlGap - backW, row3Y, backW, 18).build());
    }

    private void returnToResultFromOverscanPreview() {
        this.compareOtherStrategyActive = false;
        this.session.applyOverscanStrategyPreview(
                this.session.getChosenOverscanStrategy(),
                this.session.getChosenMotionBlurStrength());
        setStep(Step.RESULT);
    }

    private String formatStrategyButtonLabel(OverscanStrategy strategy, boolean useShort) {
        String key = strategy == OverscanStrategy.PURE_OOB
                ? (useShort ? "screen.asyncwarp.bench.strategy.pure_oob.short" : "screen.asyncwarp.bench.strategy.pure_oob")
                : (useShort ? "screen.asyncwarp.bench.strategy.balanced.short" : "screen.asyncwarp.bench.strategy.balanced");
        String name = Component.translatable(key).getString();
        ModeRecommendation rec = this.session.getActivePreviewModeResult(strategy);
        String detail = "";
        if (rec != null && rec.bestEval != null) {
            detail = String.format(Locale.ROOT, " (+%d%% · %.0f)", rec.chosenOverscan, rec.bestEval.effectiveFps);
        }
        String text = name + detail;
        OverscanStrategy chosen = this.session.getChosenOverscanStrategy();
        boolean isSel = (strategy == chosen) && !this.compareOtherStrategyActive;
        boolean isCmp = this.compareOtherStrategyActive && (strategy == oppositeStrategy(chosen));
        return isCmp ? ("§e[" + text + "]") : (isSel ? ("§a[" + text + "]") : text);
    }

    private void updateOverscanStrategyLabels(boolean useShort) {
        if (this.osStrategyPureOobBtn != null) {
            this.osStrategyPureOobBtn.setMessage(Component.literal(
                    formatStrategyButtonLabel(OverscanStrategy.PURE_OOB, useShort)));
        }
        if (this.osStrategyBalancedBtn != null) {
            this.osStrategyBalancedBtn.setMessage(Component.literal(
                    formatStrategyButtonLabel(OverscanStrategy.BALANCED_FPS, useShort)));
        }
    }

    private void updateResultStrategyLabels(boolean useShort) {
        OverscanStrategy chosen = this.session.getChosenOverscanStrategy();
        if (this.resultPureOobBtn != null) {
            String key = useShort ? "screen.asyncwarp.bench.strategy.pure_oob.short" : "screen.asyncwarp.bench.strategy.pure_oob";
            String name = Component.translatable(key).getString();
            this.resultPureOobBtn.setMessage(Component.literal(
                    chosen == OverscanStrategy.PURE_OOB ? ("§a[" + name + "]") : name));
        }
        if (this.resultBalancedBtn != null) {
            String key = useShort ? "screen.asyncwarp.bench.strategy.balanced.short" : "screen.asyncwarp.bench.strategy.balanced";
            String name = Component.translatable(key).getString();
            this.resultBalancedBtn.setMessage(Component.literal(
                    chosen == OverscanStrategy.BALANCED_FPS ? ("§a[" + name + "]") : name));
        }
    }

    // =========================================================================
    // Step 6: Motion Blur Intensity Selection & Live Auto-Pan Preview
    // =========================================================================

    private void buildStepMotionBlurWidgets() {
        float scaleW = this.width < 460 ? (this.width / 460.0f) : 1.0f;
        float scaleH = this.height < 230 ? (this.height / 230.0f) : 1.0f;
        this.previewScale = Mth.clamp(Math.min(scaleW, scaleH), 0.65f, 1.0f);

        int vW = Math.round(this.width / this.previewScale);
        int vH = Math.round(this.height / this.previewScale);
        this.dockW = Math.min(448, Math.max(320, vW - 12));
        this.dockH = 48;
        this.dockX = (vW - this.dockW) / 2;
        this.dockY = vH - this.dockH - 4;

        int gap = 2;
        int pW = (this.dockW - 8 - gap * (MOTION_BLUR_PRESETS.length - 1)) / MOTION_BLUR_PRESETS.length;
        int row1Y = this.dockY + 4;
        boolean useShort = this.width < 460 || this.previewScale < 0.90f;

        for (int i = 0; i < MOTION_BLUR_PRESETS.length; i++) {
            final float strength = MOTION_BLUR_PRESETS[i];
            int bx = this.dockX + 4 + i * (pW + gap);
            int bw = (i == MOTION_BLUR_PRESETS.length - 1) ? (this.dockX + this.dockW - 4 - bx) : pW;
            Button btn = Button.builder(Component.empty(), b -> {
                this.compareBlurOffActive = false;
                this.session.setChosenMotionBlurStrength(strength);
                this.session.syncRecommendedMotionBlur();
                this.session.applyMotionBlurPreview(strength);
                updateMotionBlurPresetLabels(useShort);
            }).bounds(bx, row1Y, bw, 18).build();
            this.previewButtons.add(btn);
        }
        updateMotionBlurPresetLabels(useShort);

        // Row 2: [Hide (H)] [Auto-Pan (P)] [Compare OFF (Space)] ... [Back] [Confirm & Run ->]
        int row2Y = this.dockY + 25;
        int hideW = 54;
        int panW = 74;
        int cmpW = 68;
        int backW = 40;
        int goW = 86;
        int rx = this.dockX + 4;

        Button hideBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.hide"),
                b -> this.previewUiHidden = true
        ).bounds(rx, row2Y, hideW, 18).build();
        this.previewButtons.add(hideBtn);
        rx += hideW + gap;

        this.autoPanBtn = Button.builder(
                Component.empty(),
                b -> toggleAutoPan()
        ).bounds(rx, row2Y, panW, 18).build();
        updateAutoPanLabel();
        this.previewButtons.add(this.autoPanBtn);
        rx += panW + gap;

        Button cmpBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step_mb.compare"),
                b -> {
                    this.compareBlurOffActive = !this.compareBlurOffActive;
                    this.session.applyMotionBlurPreview(this.compareBlurOffActive
                            ? 0.0f
                            : this.session.getChosenMotionBlurStrength());
                    updateMotionBlurPresetLabels(useShort);
                }
        ).bounds(rx, row2Y, cmpW, 18).build();
        this.previewButtons.add(cmpBtn);

        int rightX = this.dockX + this.dockW - 4;
        Button goBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step_mb.confirm"),
                b -> {
                    this.compareBlurOffActive = false;
                    this.session.syncRecommendedMotionBlur();
                    this.session.applyMotionBlurPreview(this.session.getChosenMotionBlurStrength());
                    setStep(Step.RESULT);
                }
        ).bounds(rightX - goW, row2Y, goW, 18).build();
        this.previewButtons.add(goBtn);

        Button backBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step3.back"),
                b -> {
                    this.overscanPreviewFromResult = false;
                    setStep(this.session.doStrategiesDifferInPreviewMode()
                            ? Step.OVERSCAN_PREVIEW
                            : Step.SR_PREVIEW);
                }
        ).bounds(rightX - goW - gap - backW, row2Y, backW, 18).build();
        this.previewButtons.add(backBtn);
    }

    private void toggleAutoPan() {
        sampleLivePreviewYawPitch(this.previewYawPitchScratch);
        float yaw = this.previewYawPitchScratch[0];
        float pitch = Mth.clamp(this.previewYawPitchScratch[1], -90.0f, 90.0f);
        syncPlayerYawPitch(yaw, pitch);
        this.autoPanActive = !this.autoPanActive;
        if (this.autoPanActive) {
            if (!this.panHasSavedPose) {
                this.panSavedYaw = yaw;
                this.panSavedPitch = pitch;
                this.panHasSavedPose = true;
            }
            double omega = (this.step == Step.OVERSCAN_PREVIEW) ? 4.4 : 3.4;
            double amp = (this.step == Step.OVERSCAN_PREVIEW) ? 38.0 : 32.0;
            AsyncWarpController.get().setPreviewCameraState(
                    PreviewCameraState.autoPan(yaw, pitch, System.nanoTime(), omega, amp));
        } else {
            AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.stationary(yaw, pitch));
        }
        updateAutoPanLabel();
    }

    private void updateAutoPanLabel() {
        if (this.autoPanBtn != null) {
            Component state = Component.translatable(
                    this.autoPanActive ? "screen.asyncwarp.on_colored" : "screen.asyncwarp.off_colored");
            this.autoPanBtn.setMessage(Component.translatable("screen.asyncwarp.bench.step_mb.autopan", state));
        }
    }

    private void updateMotionBlurPresetLabels(boolean useShort) {
        int selectedIdx = nearestMotionBlurPresetIdx(this.session.getChosenMotionBlurStrength());
        for (int i = 0; i < MOTION_BLUR_PRESETS.length && i < this.previewButtons.size(); i++) {
            String key = useShort ? MOTION_BLUR_SHORT_KEYS[i] : MOTION_BLUR_KEYS[i];
            String text = Component.translatable(key).getString();
            boolean isSel = (i == selectedIdx) && !this.compareBlurOffActive;
            boolean isCmp = this.compareBlurOffActive && i == 0;
            String styled = isCmp ? ("§e[" + text + "]") : (isSel ? ("§a[" + text + "]") : text);
            this.previewButtons.get(i).setMessage(Component.literal(styled));
        }
    }

    // =========================================================================
    // Step 5: Running Overlay (Non-intrusive top card, camera locked)
    // =========================================================================

    private void buildStep4Widgets() {
        this.panelW = Math.min(340, Math.max(240, this.width - 20));
        this.panelH = 114;
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = 12;

        this.addRenderableWidget(Button.builder(
                Component.translatable("screen.asyncwarp.bench.step4.cancel"),
                b -> cancelAndClose()
        ).bounds(this.panelX + this.panelW / 2 - 74, this.panelY + this.panelH - 25, 148, 20).build());
    }

    // =========================================================================
    // Step 5: Transparent Result Report
    // =========================================================================

    private void buildStep5Widgets() {
        boolean hudOn = AsyncWarpConfig.get().isShowTelemetryHud();
        if (hudOn && (this.width - 242 - 20) >= 290) {
            int availLeft = this.width - 242 - 14;
            this.panelW = Math.min(430, availLeft - 12);
            this.panelX = Math.max(8, (availLeft - this.panelW) / 2);
        } else {
            this.panelW = Math.min(430, Math.max(270, this.width - 16));
            this.panelX = (this.width - this.panelW) / 2;
        }
        this.panelH = Math.min(Math.max(204, this.height - 16), 372);
        this.panelY = (this.height - this.panelH) / 2;

        boolean showStrategyBar = this.session.doStrategiesDifferOverall();
        if (showStrategyBar) {
            boolean showLiveBtn = this.session.doStrategiesDifferInPreviewMode();
            int sGap = 4;
            int sx = this.panelX + 10;
            int sy = this.panelY + 21;
            boolean useShort = this.panelW < 360;

            if (showLiveBtn) {
                int sAvail = this.panelW - 20 - sGap * 2;
                int wPure = Math.round(sAvail * 0.42f);
                int wBal = Math.round(sAvail * 0.34f);
                int wLive = sAvail - wPure - wBal;

                this.resultPureOobBtn = Button.builder(Component.empty(), b -> {
                    this.session.setChosenOverscanStrategy(OverscanStrategy.PURE_OOB);
                    this.session.applyOverscanStrategyPreview(OverscanStrategy.PURE_OOB, this.session.getChosenMotionBlurStrength());
                    updateResultStrategyLabels(useShort);
                }).bounds(sx, sy, wPure, 18).build();
                this.addRenderableWidget(this.resultPureOobBtn);

                this.resultBalancedBtn = Button.builder(Component.empty(), b -> {
                    this.session.setChosenOverscanStrategy(OverscanStrategy.BALANCED_FPS);
                    this.session.applyOverscanStrategyPreview(OverscanStrategy.BALANCED_FPS, this.session.getChosenMotionBlurStrength());
                    updateResultStrategyLabels(useShort);
                }).bounds(sx + wPure + sGap, sy, wBal, 18).build();
                this.addRenderableWidget(this.resultBalancedBtn);
                updateResultStrategyLabels(useShort);

                this.addRenderableWidget(Button.builder(
                        Component.translatable("screen.asyncwarp.bench.step5.preview_btn"),
                        b -> {
                            this.overscanPreviewFromResult = true;
                            setStep(Step.OVERSCAN_PREVIEW);
                        }
                ).bounds(sx + wPure + wBal + sGap * 2, sy, wLive, 18).build());
            } else {
                int sAvail = this.panelW - 20 - sGap;
                int wPure = sAvail / 2;
                int wBal = sAvail - wPure;

                this.resultPureOobBtn = Button.builder(Component.empty(), b -> {
                    this.session.setChosenOverscanStrategy(OverscanStrategy.PURE_OOB);
                    this.session.applyOverscanStrategyPreview(OverscanStrategy.PURE_OOB, this.session.getChosenMotionBlurStrength());
                    updateResultStrategyLabels(useShort);
                }).bounds(sx, sy, wPure, 18).build();
                this.addRenderableWidget(this.resultPureOobBtn);

                this.resultBalancedBtn = Button.builder(Component.empty(), b -> {
                    this.session.setChosenOverscanStrategy(OverscanStrategy.BALANCED_FPS);
                    this.session.applyOverscanStrategyPreview(OverscanStrategy.BALANCED_FPS, this.session.getChosenMotionBlurStrength());
                    updateResultStrategyLabels(useShort);
                }).bounds(sx + wPure + sGap, sy, wBal, 18).build();
                this.addRenderableWidget(this.resultBalancedBtn);
                updateResultStrategyLabels(useShort);
            }

            this.resultViewportTop = this.panelY + 44;
        } else {
            this.resultViewportTop = this.panelY + 23;
        }
        this.resultViewportBottom = this.panelY + this.panelH - 34;

        int gap = 6;
        int availW = this.panelW - 20 - gap;
        int wDiscard = availW / 2;
        int wApply = availW - wDiscard;
        int bx = this.panelX + 10;
        int by = this.panelY + this.panelH - 26;

        this.addRenderableWidget(TintedButton.red(
                bx, by, wDiscard, 20,
                Component.translatable("screen.asyncwarp.bench.step5.discard"),
                b -> openDiscardConfirm()
        ));

        this.addRenderableWidget(TintedButton.green(
                bx + wDiscard + gap, by, wApply, 20,
                Component.translatable("screen.asyncwarp.bench.step5.apply"),
                b -> {
                    this.exitingCleanly = true;
                    this.session.applyRecommendationAndFinish(this.minecraft);
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(this.parent);
                    }
                }
        ));

        layoutDiscardConfirmModal();
    }

    private void openDiscardConfirm() {
        layoutDiscardConfirmModal();
        this.confirmingDiscard = true;
    }

    private void layoutDiscardConfirmModal() {
        this.discardModalW = Math.min(310, Math.max(224, this.width - 24));
        Component body = Component.translatable("screen.asyncwarp.bench.step5.discard_confirm.body");
        this.discardModalBodyLines = this.font.split(body, Math.max(80, this.discardModalW - 24));
        this.discardModalH = Math.max(92, 28 + this.discardModalBodyLines.size() * 10 + 36);
        this.discardModalX = Mth.clamp(
                this.panelX + (this.panelW - this.discardModalW) / 2,
                8, Math.max(8, this.width - this.discardModalW - 8));
        this.discardModalY = Mth.clamp(
                this.panelY + (this.panelH - this.discardModalH) / 2,
                8, Math.max(8, this.height - this.discardModalH - 8));

        int btnW = (this.discardModalW - 28) / 2;
        int btnY = this.discardModalY + this.discardModalH - 28;
        this.discardConfirmBtn = TintedButton.red(
                this.discardModalX + 10, btnY, btnW, 20,
                Component.translatable("screen.asyncwarp.bench.step5.discard_confirm.confirm"),
                b -> cancelAndClose()
        );
        this.discardCancelBtn = Button.builder(
                Component.translatable("screen.asyncwarp.bench.step5.discard_confirm.cancel"),
                b -> this.confirmingDiscard = false
        ).bounds(this.discardModalX + 10 + btnW + 8, btnY, this.discardModalW - 28 - btnW, 20).build();
    }

    // =========================================================================
    // Rendering
    // =========================================================================

    @Override
    //? if >=1.21 {
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
    //?} else {
    /*public void renderBackground(GuiGraphics gg) {
    *///?}
        // Keep the live 3D world 100% sharp and unblurred across every wizard step.
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        if (this.rmbDragging && (this.minecraft == null || !this.minecraft.isWindowActive())) {
            finishRmbDrag();
        }
        // Advance blocking-notice Iris load in Step 2, conflict apply in Step 3, or benchmark state machine
        if (this.step == Step.SELECT_SHADER && this.step2PendingLoad) {
            this.step2LoadNoticeFrames--;
            if (this.step2LoadNoticeFrames <= 0) {
                executeStep2ShaderLoad();
            }
        } else if (this.step == Step.SHADER_CONFLICTS && this.conflictPendingApply) {
            this.conflictApplyNoticeFrames--;
            if (this.conflictApplyNoticeFrames <= 0) {
                executePendingConflictApply();
            }
        } else if (this.step == Step.RUNNING) {
            this.session.tickOnRenderThread(this.minecraft);
            if (this.session.getRunState() == BenchmarkSession.RunState.COMPLETE) {
                this.overscanPreviewFromResult = false;
                setStep(this.session.doStrategiesDifferInPreviewMode()
                        ? Step.OVERSCAN_PREVIEW
                        : Step.MOTION_BLUR);
            }
        }

        switch (this.step) {
            case ENV_AND_SHADER -> renderStep1(gg, mouseX, mouseY, partialTick);
            case SELECT_SHADER -> renderStep2(gg, mouseX, mouseY, partialTick);
            case SHADER_CONFLICTS -> renderStepConflicts(gg, mouseX, mouseY, partialTick);
            case SR_PREVIEW -> renderStep3(gg, mouseX, mouseY, partialTick);
            case RUNNING -> renderStep4(gg, mouseX, mouseY, partialTick);
            case OVERSCAN_PREVIEW -> renderStepOverscanPreview(gg, mouseX, mouseY, partialTick);
            case MOTION_BLUR -> renderStepMotionBlur(gg, mouseX, mouseY, partialTick);
            case RESULT -> renderStep5(gg, mouseX, mouseY, partialTick);
        }
    }

    private void drawVanillaPanel(GuiGraphics gg, int x, int y, int w, int h, int tint) {
        UiCompat.renderPanelBackground(gg, true, false, x, y, w, h);
        gg.drawManaged(() -> {
            gg.fill(x, y, x + w, y + h, tint);
            gg.renderOutline(x - 1, y - 1, w + 2, h + 2, COL_OUTER_SHADOW);
            gg.renderOutline(x, y, w, h, COL_BORDER);
        });
    }

    private void renderStep1(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        this.session.tickStabilityCheck(this.minecraft);
        gg.fill(0, 0, this.width, this.height, 0x50000000);
        drawVanillaPanel(gg, this.panelX, this.panelY, this.panelW, this.panelH, 0x38000000);

        final int maxW = this.panelW - 24;
        final List<FormattedCharSequence> guideLines = this.font.split(
                Component.translatable("screen.asyncwarp.bench.step1.guide"), maxW);
        final int pillY = this.panelY + 28 + guideLines.size() * 10 + 4;
        final int pillH = 22;

        final StabilityState st = this.session.getStabilityState();
        final String fpsStr = String.format(Locale.ROOT, "%.1f", this.session.getLiveFps());
        final String driftStr = String.format(Locale.ROOT, "%.1f", this.session.getLiveMacroDriftPct());
        final String secStr = String.format(Locale.ROOT, "%.1f", this.session.getLiveCollectedSec());
        final String stabText;
        final int stabCol;
        switch (st) {
            case STABLE -> {
                stabText = Component.translatable("screen.asyncwarp.bench.stab.good", fpsStr, driftStr).getString();
                stabCol = COL_GREEN;
            }
            case MOVING -> {
                stabText = Component.translatable("screen.asyncwarp.bench.stab.moving").getString();
                stabCol = COL_YELLOW;
            }
            case HITCHING -> {
                stabText = Component.translatable("screen.asyncwarp.bench.stab.hitching", fpsStr).getString();
                stabCol = COL_RED;
            }
            case DRIFTING -> {
                stabText = Component.translatable("screen.asyncwarp.bench.stab.drifting", fpsStr, driftStr).getString();
                stabCol = COL_YELLOW;
            }
            default -> {
                stabText = Component.translatable("screen.asyncwarp.bench.stab.collecting", secStr).getString();
                stabCol = COL_GRAY;
            }
        }
        final String stabTrimmed = this.font.plainSubstrByWidth(stabText, this.panelW - 32);
        final int hz = AsyncWarpController.get().getMonitorRefreshHz();
        final String targetLine = Component.translatable("screen.asyncwarp.bench.step1.target_hz", hz).getString();
        final boolean fabulous = Minecraft.useShaderTransparency();
        final int vanillaCap = this.minecraft != null && this.minecraft.getWindow() != null
                ? this.minecraft.getWindow().getFramerateLimit()
                : 260;
        final boolean hasVanillaCap = vanillaCap > 0 && vanillaCap < 260 && vanillaCap < hz;
        final String qKey = IrisCompat.isIrisLoaded()
                ? "screen.asyncwarp.bench.step1.shader_q"
                : "screen.asyncwarp.bench.step1.no_iris";

        gg.drawManaged(() -> {
            // Pass 1: Fills
            gg.fill(this.panelX + 12, pillY, this.panelX + this.panelW - 12, pillY + pillH, 0x90000000);
            gg.renderOutline(this.panelX + 12, pillY, this.panelW - 24, pillH, COL_INSET_BORDER);

            // Pass 2: Text
            gg.drawCenteredString(this.font,
                    Component.translatable("screen.asyncwarp.bench.step1.title",
                            getCurrentDisplayStepNumber(), getTotalDisplaySteps()),
                    this.panelX + this.panelW / 2, this.panelY + 10, COL_WHITE);
            int y = this.panelY + 28;
            for (FormattedCharSequence line : guideLines) {
                gg.drawString(this.font, line, this.panelX + 12, y, COL_TEXT, true);
                y += 10;
            }
            gg.drawString(this.font, stabTrimmed, this.panelX + 16, pillY + 7, stabCol, true);
            int infoY = pillY + pillH + 5;
            gg.drawString(this.font, this.font.plainSubstrByWidth(targetLine, maxW),
                    this.panelX + 12, infoY, COL_AQUA, true);
            infoY += 10;
            if (fabulous) {
                String fabLine = Component.translatable("screen.asyncwarp.bench.step1.fabulous_warn").getString();
                for (FormattedCharSequence line : this.font.split(Component.literal(fabLine), maxW)) {
                    gg.drawString(this.font, line, this.panelX + 12, infoY, COL_RED, true);
                    infoY += 9;
                }
            } else if (hasVanillaCap) {
                String capLine = Component.translatable("screen.asyncwarp.bench.step1.vanilla_cap_note", vanillaCap).getString();
                for (FormattedCharSequence line : this.font.split(Component.literal(capLine), maxW)) {
                    gg.drawString(this.font, line, this.panelX + 12, infoY, COL_YELLOW, true);
                    infoY += 9;
                }
            }
            gg.drawString(this.font, Component.translatable(qKey),
                    this.panelX + 12, this.panelY + this.panelH - 78, COL_TEXT, true);
        });

        super.render(gg, mouseX, mouseY, partialTick);
    }

    private void renderStep2(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        gg.fill(0, 0, this.width, this.height, 0x50000000);
        drawVanillaPanel(gg, this.panelX, this.panelY, this.panelW, this.panelH, 0x38000000);

        UiCompat.renderPanelBackground(gg, true, true,
                this.shaderListX, this.shaderListY, this.shaderListW, this.shaderListH);

        gg.drawManaged(() -> {
            gg.fill(this.shaderListX, this.shaderListY,
                    this.shaderListX + this.shaderListW, this.shaderListY + this.shaderListH, 0x60000000);
            gg.renderOutline(this.shaderListX, this.shaderListY, this.shaderListW, this.shaderListH, COL_INSET_BORDER);
            gg.drawCenteredString(this.font,
                    Component.translatable("screen.asyncwarp.bench.step2.title",
                            getCurrentDisplayStepNumber(), getTotalDisplaySteps()),
                    this.panelX + this.panelW / 2, this.panelY + 10, COL_WHITE);
            gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.step2.subtitle"),
                    this.panelX + 12, this.panelY + 22, COL_GRAY, true);
            if (this.shaderPacks.isEmpty()) {
                gg.drawCenteredString(this.font,
                        Component.translatable("screen.asyncwarp.bench.step2.empty"),
                        this.shaderListX + this.shaderListW / 2,
                        this.shaderListY + this.shaderListH / 2 - 6, COL_YELLOW);
            }
        });

        if (!this.shaderPacks.isEmpty()) {
            gg.enableScissor(this.shaderListX + 1, this.shaderListY + 1,
                    this.shaderListX + this.shaderListW - 1, this.shaderListY + this.shaderListH - 1);
            final String selected = this.session.getSelectedShaderPack();
            final String configured = IrisCompat.getConfiguredShaderPackName();
            final boolean packInUse = IrisCompat.isShaderPackInUse();
            final String curTag = Component.translatable("screen.asyncwarp.bench.step2.current").getString();
            final int scrollPx = (int) Math.round(this.shaderScroll);
            gg.drawManaged(() -> {
                // Pass 1: Row highlights & selection borders
                for (int i = 0; i < this.shaderPacks.size(); i++) {
                    String pack = this.shaderPacks.get(i);
                    int ry = this.shaderListY + 2 + i * SHADER_ROW_H - scrollPx;
                    if (ry + SHADER_ROW_H < this.shaderListY || ry > this.shaderListY + this.shaderListH) continue;
                    boolean isSel = pack.equals(selected);
                    boolean isHov = mouseX >= this.shaderListX + 1 && mouseX < this.shaderListX + this.shaderListW - 8
                            && mouseY >= ry && mouseY < ry + SHADER_ROW_H
                            && mouseY >= this.shaderListY && mouseY < this.shaderListY + this.shaderListH;
                    if (isSel) {
                        gg.fill(this.shaderListX + 2, ry, this.shaderListX + this.shaderListW - 8, ry + SHADER_ROW_H - 1, 0xA0306030);
                        gg.renderOutline(this.shaderListX + 2, ry, this.shaderListW - 10, SHADER_ROW_H - 1, COL_GREEN);
                    } else if (isHov) {
                        gg.fill(this.shaderListX + 2, ry, this.shaderListX + this.shaderListW - 8, ry + SHADER_ROW_H - 1, 0x50FFFFFF);
                    }
                }
                // Pass 2: Row labels
                for (int i = 0; i < this.shaderPacks.size(); i++) {
                    String pack = this.shaderPacks.get(i);
                    int ry = this.shaderListY + 2 + i * SHADER_ROW_H - scrollPx;
                    if (ry + SHADER_ROW_H < this.shaderListY || ry > this.shaderListY + this.shaderListH) continue;
                    boolean isSel = pack.equals(selected);
                    String label = pack;
                    if (pack.equals(configured) && packInUse) {
                        label = label + " §7(" + curTag + ")";
                    }
                    gg.drawString(this.font, this.font.plainSubstrByWidth(label, this.shaderListW - 18),
                            this.shaderListX + 6, ry + 5, isSel ? COL_GREEN : COL_TEXT, true);
                }
            });
            gg.disableScissor();

            int maxScroll = getShaderMaxScroll();
            if (maxScroll > 0) {
                int trackH = this.shaderListH - 2;
                int totalH = this.shaderPacks.size() * SHADER_ROW_H + 4;
                int thumbH = Mth.clamp((int) ((float) (trackH * trackH) / Math.max(1, totalH)), 20, trackH);
                int thumbY = this.shaderListY + 1 + (int) Math.round((this.shaderScroll / maxScroll) * (trackH - thumbH));
                int sx = this.shaderListX + this.shaderListW - 7;
                UiCompat.renderScrollbar(gg, sx, this.shaderListY + 1, trackH, thumbY, thumbH);
            }
        }

        if (!this.step2Error.isEmpty()) {
            String trimmed = this.font.plainSubstrByWidth("§c" + this.step2Error, this.panelW - 24);
            gg.drawString(this.font, trimmed, this.panelX + 12, this.panelY + this.panelH - 44, COL_RED, true);
        }

        super.render(gg, mouseX, mouseY, partialTick);

        if (this.step2PendingLoad) {
            renderLoadingBanner(gg, Component.translatable("screen.asyncwarp.bench.step2.loading").getString());
        }
    }

    private void renderStepConflicts(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        gg.fill(0, 0, this.width, this.height, 0x55000000);
        drawVanillaPanel(gg, this.panelX, this.panelY, this.panelW, this.panelH, 0x42000000);

        final ScanReport report = this.session.getConflictScanReport();
        final List<DetectedConflict> active = report != null ? report.activeConflicts() : List.of();
        final List<DetectedConflict> alreadyOff = report != null ? report.alreadyOffMatches() : List.of();
        final String packLabel = this.session.getSelectedShaderPack();

        final Component title = Component.translatable("screen.asyncwarp.bench.conflict.title",
                getCurrentDisplayStepNumber(), getTotalDisplaySteps());

        if (active.isEmpty()) {
            final String sub = Component.translatable("screen.asyncwarp.bench.conflict.subtitle_clean", packLabel).getString();
            final int boxX = this.panelX + 14;
            final int boxY = this.panelY + 42;
            final int boxW = this.panelW - 28;
            final int boxH = Math.max(76, this.panelH - 80);

            Set<String> offNames = new LinkedHashSet<>();
            for (DetectedConflict dc : alreadyOff) {
                offNames.add(Component.translatable(dc.category().nameKey).getString());
            }
            final boolean unavailable = report == null;
            final String cleanNote = unavailable
                    ? Component.translatable("screen.asyncwarp.bench.conflict.scan_hint").getString()
                    : offNames.isEmpty()
                    ? Component.translatable("screen.asyncwarp.bench.conflict.clean_empty_hint").getString()
                    : Component.translatable("screen.asyncwarp.bench.conflict.clean_sub", String.join("、", offNames)).getString();
            final List<FormattedCharSequence> noteLines = this.font.split(Component.literal(cleanNote), boxW - 20);

            gg.drawManaged(() -> {
                int statusColor = unavailable ? COL_YELLOW : COL_GREEN;
                gg.fill(boxX, boxY, boxX + boxW, boxY + boxH, unavailable ? 0x70382C16 : 0x7016381A);
                gg.renderOutline(boxX, boxY, boxW, boxH, statusColor);
                gg.drawCenteredString(this.font, title, this.panelX + this.panelW / 2, this.panelY + 10, COL_WHITE);
                gg.drawString(this.font, this.font.plainSubstrByWidth(sub, this.panelW - 20),
                        this.panelX + 10, this.panelY + 22, COL_GRAY, true);
                gg.drawCenteredString(this.font,
                        Component.translatable(unavailable ? "screen.asyncwarp.bench.conflict.scan_failed"
                                : "screen.asyncwarp.bench.conflict.clean_title"),
                        boxX + boxW / 2, boxY + 18, statusColor);
                int ny = boxY + 36;
                for (FormattedCharSequence line : noteLines) {
                    if (ny + 9 > boxY + boxH - 6) break;
                    gg.drawString(this.font, line, boxX + 10, ny, COL_TEXT, true);
                    ny += 10;
                }
            });

            super.render(gg, mouseX, mouseY, partialTick);
            return;
        }

        final String sub = Component.translatable(
                "screen.asyncwarp.bench.conflict.subtitle", active.size(), packLabel).getString();

        UiCompat.renderPanelBackground(gg, true, true,
                this.conflictListX, this.conflictListY, this.conflictListW, this.conflictListH);

        gg.drawManaged(() -> {
            gg.fill(this.conflictListX, this.conflictListY,
                    this.conflictListX + this.conflictListW, this.conflictListY + this.conflictListH, 0x60000000);
            gg.renderOutline(this.conflictListX, this.conflictListY, this.conflictListW, this.conflictListH, COL_INSET_BORDER);
            gg.fill(this.conflictDetailX, this.conflictDetailY,
                    this.conflictDetailX + this.conflictDetailW, this.conflictDetailY + this.conflictDetailH, 0x85000000);
            gg.renderOutline(this.conflictDetailX, this.conflictDetailY, this.conflictDetailW, this.conflictDetailH, COL_INSET_BORDER);
            gg.drawCenteredString(this.font, title, this.panelX + this.panelW / 2, this.panelY + 10, COL_WHITE);
            gg.drawString(this.font, this.font.plainSubstrByWidth(sub, this.panelW - 20),
                    this.panelX + 10, this.panelY + 22, COL_YELLOW, true);
        });

        final int scrollPx = (int) Math.round(this.conflictScroll);
        final int maxScroll = getConflictMaxScroll();
        final int rowRightPad = maxScroll > 0 ? 9 : 2;
        final boolean suppressHover = this.confirmingKeepConflicts || this.conflictPendingApply;
        DetectedConflict hoveredConflict = null;

        gg.enableScissor(this.conflictListX + 1, this.conflictListY + 1,
                this.conflictListX + this.conflictListW - 1, this.conflictListY + this.conflictListH - 1);
        for (int i = 0; i < active.size(); i++) {
            DetectedConflict dc = active.get(i);
            int ry = this.conflictListY + 2 + i * CONFLICT_ROW_H - scrollPx;
            if (ry + CONFLICT_ROW_H < this.conflictListY || ry > this.conflictListY + this.conflictListH) continue;
            boolean isHov = !suppressHover
                    && mouseX >= this.conflictListX + 1
                    && mouseX < this.conflictListX + this.conflictListW - rowRightPad
                    && mouseY >= ry && mouseY < ry + CONFLICT_ROW_H
                    && mouseY >= this.conflictListY && mouseY < this.conflictListY + this.conflictListH;
            if (isHov) {
                hoveredConflict = dc;
            }
        }

        final int rowRightPadFinal = rowRightPad;
        final DetectedConflict hoveredRef = hoveredConflict;
        gg.drawManaged(() -> {
            // Pass 1: Row fills & outlines
            for (int i = 0; i < active.size(); i++) {
                DetectedConflict dc = active.get(i);
                int ry = this.conflictListY + 2 + i * CONFLICT_ROW_H - scrollPx;
                if (ry + CONFLICT_ROW_H < this.conflictListY || ry > this.conflictListY + this.conflictListH) continue;
                boolean checked = this.session.isConflictOptionSelected(dc.optionKey());
                boolean isHov = (dc == hoveredRef);
                int rx0 = this.conflictListX + 2;
                int rx1 = this.conflictListX + this.conflictListW - rowRightPadFinal;
                int bg = isHov ? 0x60FFFFFF : (checked ? 0x50183A1E : 0x503A2418);
                gg.fill(rx0, ry, rx1, ry + CONFLICT_ROW_H - 2, bg);
                gg.renderOutline(rx0, ry, rx1 - rx0, CONFLICT_ROW_H - 2,
                        checked ? 0xFF3E8E4A : 0xFFAA6633);
            }
            // Pass 2: Row text
            for (int i = 0; i < active.size(); i++) {
                DetectedConflict dc = active.get(i);
                int ry = this.conflictListY + 2 + i * CONFLICT_ROW_H - scrollPx;
                if (ry + CONFLICT_ROW_H < this.conflictListY || ry > this.conflictListY + this.conflictListH) continue;
                boolean checked = this.session.isConflictOptionSelected(dc.optionKey());
                int rx0 = this.conflictListX + 2;
                int rx1 = this.conflictListX + this.conflictListW - rowRightPadFinal;

                String sevRaw = Component.translatable(dc.category().severity.labelKey).getString();
                String sevBadge = (dc.category().severity == Severity.HIGH ? "§c[" : "§e[") + sevRaw + "]";
                int sevW = this.font.width(sevBadge);

                String cb = checked ? "§a[✓] " : "§7[ ] ";
                String catName = Component.translatable(dc.category().nameKey).getString();
                String curLbl = formatConflictValueLabel(dc, true);
                String tgtLbl = formatConflictValueLabel(dc, false);
                int line1MaxW = Math.max(40, (rx1 - rx0) - sevW - 12);
                String values = checked ? curLbl + "→" + tgtLbl : curLbl;
                String line1 = cb + catName + " §7(" + dc.optionKey() + ": " + values + ")";
                if (this.font.width(line1) > line1MaxW) {
                    // Keep the proposed change visible even if the pack uses a long option ID.
                    line1 = cb + catName + " §7(" + values + ")";
                }
                gg.drawString(this.font, this.font.plainSubstrByWidth(line1, line1MaxW),
                        rx0 + 4, ry + 4, checked ? COL_WHITE : COL_GRAY, true);
                gg.drawString(this.font, sevBadge, rx1 - sevW - 4, ry + 4, COL_WHITE, true);

                String riskShort = Component.translatable(dc.category().shortRiskKey).getString();
                String line2 = Component.translatable("screen.asyncwarp.bench.conflict.risk_prefix", riskShort).getString();
                gg.drawString(this.font, this.font.plainSubstrByWidth(line2, Math.max(40, rx1 - rx0 - 20)),
                        rx0 + 18, ry + 15, checked ? 0xFFFFCC66 : COL_YELLOW, true);
            }
        });
        gg.disableScissor();

        if (maxScroll > 0) {
            int trackH = this.conflictListH - 2;
            int totalH = active.size() * CONFLICT_ROW_H + 4;
            int thumbH = Mth.clamp((int) ((float) (trackH * trackH) / Math.max(1, totalH)), 20, trackH);
            int thumbY = this.conflictListY + 1 + (int) Math.round((this.conflictScroll / maxScroll) * (trackH - thumbH));
            int sx = this.conflictListX + this.conflictListW - 7;
            UiCompat.renderScrollbar(gg, sx, this.conflictListY + 1, trackH, thumbY, thumbH);
        }

        // Hover detail box
        Component detailComp = hoveredConflict != null
                ? Component.translatable(hoveredConflict.category().detailRiskKey)
                : Component.translatable("screen.asyncwarp.bench.conflict.detail_default");
        List<FormattedCharSequence> detailLines = this.font.split(detailComp, Math.max(60, this.conflictDetailW - 8));
        int maxDetailLines = Math.max(1, (this.conflictDetailH - 4) / 9);
        int dy = this.conflictDetailY + 3;
        for (int i = 0; i < Math.min(maxDetailLines, detailLines.size()); i++) {
            gg.drawString(this.font, detailLines.get(i), this.conflictDetailX + 4, dy + i * 9,
                    hoveredConflict != null ? COL_TEXT : COL_GRAY, true);
        }

        if (!this.conflictError.isEmpty()) {
            String trimmed = this.font.plainSubstrByWidth("§c" + this.conflictError, this.panelW - 20);
            gg.drawString(this.font, trimmed, this.panelX + 10, this.panelY + this.panelH - 38, COL_RED, true);
        }

        int bgMouseX = suppressHover ? -1000 : mouseX;
        int bgMouseY = suppressHover ? -1000 : mouseY;
        super.render(gg, bgMouseX, bgMouseY, partialTick);

        if (this.confirmingKeepConflicts) {
            renderKeepConflictsModal(gg, mouseX, mouseY, partialTick);
        } else if (this.conflictPendingApply) {
            renderLoadingBanner(gg, Component.translatable("screen.asyncwarp.bench.conflict.applying").getString());
        }
    }

    private int keepModalMaxScroll() {
        int visibleLines = Math.max(1, (this.keepModalH - 54) / 9);
        return Math.max(0, this.keepModalBodyLines.size() - visibleLines);
    }

    private void renderKeepConflictsModal(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        gg.flush();
        gg.pose().pushPose();
        gg.pose().translate(0.0F, 0.0F, 300.0F);

        gg.fill(0, 0, this.width, this.height, 0xB8000000);

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        gg.fill(this.keepModalX, this.keepModalY,
                this.keepModalX + this.keepModalW, this.keepModalY + this.keepModalH,
                0xF4121212);
        drawVanillaPanel(gg, this.keepModalX, this.keepModalY,
                this.keepModalW, this.keepModalH, 0x60000000);

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        gg.drawCenteredString(this.font,
                Component.translatable("screen.asyncwarp.bench.conflict.modal.title"),
                this.keepModalX + this.keepModalW / 2, this.keepModalY + 10, COL_YELLOW);

        int textY = this.keepModalY + 25;
        int maxScroll = keepModalMaxScroll();
        int end = this.keepModalFirstLine + this.keepModalBodyLines.size() - maxScroll;
        for (int i = this.keepModalFirstLine; i < end; i++) {
            gg.drawString(this.font, this.keepModalBodyLines.get(i),
                    this.keepModalX + 12, textY + (i - this.keepModalFirstLine) * 9, COL_WHITE, true);
        }
        if (maxScroll > 0) {
            int x = this.keepModalX + this.keepModalW - 7;
            int track = this.keepModalH - 54;
            int thumb = Math.max(8, track * (end - this.keepModalFirstLine) / this.keepModalBodyLines.size());
            int top = textY + (track - thumb) * this.keepModalFirstLine / maxScroll;
            gg.fill(x, textY, x + 3, textY + track, COL_BORDER);
            gg.fill(x, top, x + 3, top + thumb, COL_TEXT);
        }

        if (this.keepModalBackBtn != null) {
            this.keepModalBackBtn.render(gg, mouseX, mouseY, partialTick);
        }
        if (this.keepModalConfirmBtn != null) {
            this.keepModalConfirmBtn.render(gg, mouseX, mouseY, partialTick);
        }

        gg.flush();
        gg.pose().popPose();
    }

    private void renderStep3(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        String zText = formatZoom(ZOOM_LEVELS[this.zoomIdx]);
        if (this.previewUiHidden) {
            // Ultra-minimal translucent corner badge freeing ~99% of screen
            BenchmarkPreset cur = this.compareNativeActive ? BenchmarkPreset.NATIVE_100 : this.session.getFloorPreset();
            String label = Component.translatable("screen.asyncwarp.bench.step3.hidden_pill",
                    Component.translatable(cur.shortLabelKey()).getString(), zText).getString();
            int pillW = this.font.width(label) + 12;
            this.hiddenPillW = pillW;
            int px = 6;
            int py = this.height - 20;
            gg.drawManaged(() -> {
                gg.fill(px, py, px + pillW, py + 15, 0x90000000);
                gg.renderOutline(px, py, pillW, 15, COL_BORDER);
                gg.drawString(this.font, label, px + 6, py + 4, this.compareNativeActive ? COL_YELLOW : COL_TEXT, true);
            });
            return;
        }

        int vMouseX = Math.round(mouseX / this.previewScale);
        int vMouseY = Math.round(mouseY / this.previewScale);

        gg.pose().pushPose();
        gg.pose().scale(this.previewScale, this.previewScale, 1.0f);

        final int topH = 26;
        final int topY = 4;
        final String gLine1 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step3.guide1",
                        getCurrentDisplayStepNumber(), getTotalDisplaySteps()).getString(), this.dockW - 10);
        final String gLine2 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step3.guide2").getString(), this.dockW - 10);

        AsyncWarpController ctrl = AsyncWarpController.get();
        int winW = this.minecraft.getWindow().getWidth();
        int winH = this.minecraft.getWindow().getHeight();
        BenchmarkPreset shown = this.compareNativeActive ? BenchmarkPreset.NATIVE_100 : this.session.getFloorPreset();
        int[] dims = AsyncWarpController.computeWorldDims(winW, winH, 0, shown.scalePct);
        final String badge = String.format(Locale.ROOT, "%s%dx%d→%dx%d · %.0f FPS · %s · %s",
                this.compareNativeActive ? Component.translatable("screen.asyncwarp.bench.step3.comparing_tag").getString() : "",
                dims[4], dims[5], winW, winH, ctrl.getWorldFps(), zText,
                Component.translatable("screen.asyncwarp.bench.step3.hint_drag").getString());
        final int bw = this.font.width(badge) + 10;
        final int bx = this.dockX + (this.dockW - bw) / 2;
        final int by = this.dockY - 14;

        gg.drawManaged(() -> {
            // Pass 1: Top bar, dock backdrop, and inline badge fills
            gg.fill(this.dockX, topY, this.dockX + this.dockW, topY + topH, 0xA8101010);
            gg.renderOutline(this.dockX, topY, this.dockW, topH, COL_BORDER);
            gg.fill(this.dockX, this.dockY, this.dockX + this.dockW, this.dockY + this.dockH, 0xB0101010);
            gg.renderOutline(this.dockX - 1, this.dockY - 1, this.dockW + 2, this.dockH + 2, COL_OUTER_SHADOW);
            gg.renderOutline(this.dockX, this.dockY, this.dockW, this.dockH, COL_BORDER);
            gg.fill(bx, by, bx + bw, by + 12, 0x90000000);
            // Pass 2: Text
            gg.drawCenteredString(this.font, gLine1, this.dockX + this.dockW / 2, topY + 4, COL_YELLOW);
            gg.drawCenteredString(this.font, gLine2, this.dockX + this.dockW / 2, topY + 15, COL_TEXT);
            gg.drawString(this.font, badge, bx + 5, by + 2, this.compareNativeActive ? COL_YELLOW : COL_TEXT, true);
        });

        for (Button btn : this.previewButtons) {
            btn.render(gg, vMouseX, vMouseY, partialTick);
        }

        gg.pose().popPose();
    }

    private void renderStepOverscanPreview(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        OverscanStrategy chosenStrategy = this.session.getChosenOverscanStrategy();
        OverscanStrategy activeStrategy = this.compareOtherStrategyActive
                ? oppositeStrategy(chosenStrategy)
                : chosenStrategy;
        ModeRecommendation activeRec = this.session.getActivePreviewModeResult(activeStrategy);
        String activeNameKey = activeStrategy == OverscanStrategy.PURE_OOB
                ? "screen.asyncwarp.bench.strategy.pure_oob.short"
                : "screen.asyncwarp.bench.strategy.balanced.short";
        String activeName = Component.translatable(activeNameKey).getString();
        int activeOsPct = activeRec != null ? activeRec.chosenOverscan : 0;

        if (this.previewUiHidden) {
            String label = Component.translatable("screen.asyncwarp.bench.step_os.hidden_pill",
                    activeName, activeOsPct).getString();
            int pillW = this.font.width(label) + 12;
            this.hiddenPillW = pillW;
            int px = 6;
            int py = this.height - 20;
            gg.drawManaged(() -> {
                gg.fill(px, py, px + pillW, py + 15, 0x90000000);
                gg.renderOutline(px, py, pillW, 15, COL_BORDER);
                gg.drawString(this.font, label, px + 6, py + 4, this.compareOtherStrategyActive ? COL_YELLOW : COL_TEXT, true);
            });
            return;
        }

        int vMouseX = Math.round(mouseX / this.previewScale);
        int vMouseY = Math.round(mouseY / this.previewScale);

        OverscanStrategy infoStrategy = activeStrategy;
        if (this.osStrategyPureOobBtn != null && this.osStrategyPureOobBtn.isMouseOver(vMouseX, vMouseY)) {
            infoStrategy = OverscanStrategy.PURE_OOB;
        } else if (this.osStrategyBalancedBtn != null && this.osStrategyBalancedBtn.isMouseOver(vMouseX, vMouseY)) {
            infoStrategy = OverscanStrategy.BALANCED_FPS;
        }

        String proKey = infoStrategy == OverscanStrategy.PURE_OOB
                ? "screen.asyncwarp.bench.strategy.pure_oob.pro"
                : "screen.asyncwarp.bench.strategy.balanced.pro";
        String conKey = infoStrategy == OverscanStrategy.PURE_OOB
                ? "screen.asyncwarp.bench.strategy.pure_oob.con"
                : "screen.asyncwarp.bench.strategy.balanced.con";

        gg.pose().pushPose();
        gg.pose().scale(this.previewScale, this.previewScale, 1.0f);

        final int topH = 26;
        final int topY = 4;
        final String gLine1 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step_os.guide1",
                        getCurrentDisplayStepNumber(), getTotalDisplaySteps()).getString(), this.dockW - 10);
        final String gLine2 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step_os.guide2").getString(), this.dockW - 10);

        final int infoX = this.dockX + 4;
        final int infoY = this.dockY + 25;
        final int infoW = this.dockW - 8;
        final int infoH = 24;
        final String proText = this.font.plainSubstrByWidth(
                Component.translatable(proKey).getString(), infoW - 8);
        final String conText = this.font.plainSubstrByWidth(
                Component.translatable(conKey).getString(), infoW - 8);

        AsyncWarpController ctrl = AsyncWarpController.get();
        double wFps = ctrl.getWorldFps();
        double warpFpsVal = ctrl.getWarpFps();
        String fpsStr = (warpFpsVal > 1.0)
                ? String.format(Locale.ROOT, "%.0f→%.0f FPS", wFps, warpFpsVal)
                : String.format(Locale.ROOT, "%.0f FPS", wFps);
        boolean sameRec = !this.session.doStrategiesDifferInPreviewMode();
        String dragHint = Component.translatable("screen.asyncwarp.bench.step_os.hint_drag").getString();
        final String badge;
        final int badgeCol;
        if (sameRec) {
            badge = String.format(Locale.ROOT, "%s · %s · %s",
                    Component.translatable("screen.asyncwarp.bench.step_os.same_note", activeOsPct).getString(),
                    fpsStr, dragHint);
            badgeCol = COL_AQUA;
        } else {
            double oobCut = (activeRec != null && activeRec.bestEval != null)
                    ? Math.max(0.0, activeRec.bestEval.oobReductionVsZeroPct)
                    : 0.0;
            String cutStr = activeOsPct > 0
                    ? String.format(Locale.ROOT, " (-%.0f%%)", oobCut)
                    : "";
            badge = String.format(Locale.ROOT, "%s%s · OS+%d%%%s · %s · %s",
                    this.compareOtherStrategyActive ? Component.translatable("screen.asyncwarp.bench.step_os.comparing_tag").getString() : "",
                    activeName, activeOsPct, cutStr, fpsStr, dragHint);
            badgeCol = this.compareOtherStrategyActive ? COL_YELLOW : COL_TEXT;
        }
        final int bw = this.font.width(badge) + 10;
        final int bx = this.dockX + (this.dockW - bw) / 2;
        final int by = this.dockY - 14;

        gg.drawManaged(() -> {
            // Pass 1: Top bar, dock backdrop, pros/cons inset box, badge
            gg.fill(this.dockX, topY, this.dockX + this.dockW, topY + topH, 0xA8101010);
            gg.renderOutline(this.dockX, topY, this.dockW, topH, COL_BORDER);
            gg.fill(this.dockX, this.dockY, this.dockX + this.dockW, this.dockY + this.dockH, 0xB8101010);
            gg.renderOutline(this.dockX - 1, this.dockY - 1, this.dockW + 2, this.dockH + 2, COL_OUTER_SHADOW);
            gg.renderOutline(this.dockX, this.dockY, this.dockW, this.dockH, COL_BORDER);
            gg.fill(infoX, infoY, infoX + infoW, infoY + infoH, 0x90000000);
            gg.renderOutline(infoX, infoY, infoW, infoH, COL_INSET_BORDER);
            gg.fill(bx, by, bx + bw, by + 12, 0x90000000);

            // Pass 2: Text
            gg.drawCenteredString(this.font, gLine1, this.dockX + this.dockW / 2, topY + 4, COL_YELLOW);
            gg.drawCenteredString(this.font, gLine2, this.dockX + this.dockW / 2, topY + 15, COL_TEXT);
            gg.drawString(this.font, proText, infoX + 4, infoY + 3, COL_GREEN, true);
            gg.drawString(this.font, conText, infoX + 4, infoY + 13, COL_YELLOW, true);
            gg.drawString(this.font, badge, bx + 5, by + 2, badgeCol, true);
        });

        for (Button btn : this.previewButtons) {
            btn.render(gg, vMouseX, vMouseY, partialTick);
        }

        gg.pose().popPose();
    }

    private void renderStepMotionBlur(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        // Auto-Pan & RMB Drag camera rotation are evaluated directly on both RenderThread (pre-Camera.setup)
        // and the 165Hz Vulkan AsyncWarp thread via AsyncWarpController.PreviewCameraState.
        float activeStrength = this.compareBlurOffActive ? 0.0f : this.session.getChosenMotionBlurStrength();
        int activePct = Math.round(activeStrength * 100.0f);
        String mbText = activePct > 0
                ? (activePct + "%")
                : Component.translatable("screen.asyncwarp.off").getString();

        if (this.previewUiHidden) {
            String label = Component.translatable("screen.asyncwarp.bench.step_mb.hidden_pill", mbText).getString();
            int pillW = this.font.width(label) + 12;
            this.hiddenPillW = pillW;
            int px = 6;
            int py = this.height - 20;
            gg.drawManaged(() -> {
                gg.fill(px, py, px + pillW, py + 15, 0x90000000);
                gg.renderOutline(px, py, pillW, 15, COL_BORDER);
                gg.drawString(this.font, label, px + 6, py + 4, this.compareBlurOffActive ? COL_YELLOW : COL_TEXT, true);
            });
            return;
        }

        int vMouseX = Math.round(mouseX / this.previewScale);
        int vMouseY = Math.round(mouseY / this.previewScale);

        gg.pose().pushPose();
        gg.pose().scale(this.previewScale, this.previewScale, 1.0f);

        final int topH = 26;
        final int topY = 4;
        final String gLine1 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step_mb.guide1",
                        getCurrentDisplayStepNumber(), getTotalDisplaySteps()).getString(), this.dockW - 10);
        final String gLine2 = this.font.plainSubstrByWidth(
                Component.translatable("screen.asyncwarp.bench.step_mb.guide2").getString(), this.dockW - 10);

        AsyncWarpController ctrl = AsyncWarpController.get();
        double wFps = ctrl.getWorldFps();
        double warpFpsVal = ctrl.getWarpFps();
        String fpsStr = (warpFpsVal > 1.0)
                ? String.format(Locale.ROOT, "%.0f→%.0f FPS", wFps, warpFpsVal)
                : String.format(Locale.ROOT, "%.0f FPS", wFps);
        final String badge = String.format(Locale.ROOT, "%s6DoF · %s · %s · %s",
                this.compareBlurOffActive ? Component.translatable("screen.asyncwarp.bench.step_mb.comparing_tag").getString() : "",
                Component.translatable("screen.asyncwarp.opt.motion_blur", mbText).getString(),
                fpsStr,
                Component.translatable("screen.asyncwarp.bench.step_mb.hint_drag").getString());
        final int bw = this.font.width(badge) + 10;
        final int bx = this.dockX + (this.dockW - bw) / 2;
        final int by = this.dockY - 14;

        gg.drawManaged(() -> {
            gg.fill(this.dockX, topY, this.dockX + this.dockW, topY + topH, 0xA8101010);
            gg.renderOutline(this.dockX, topY, this.dockW, topH, COL_BORDER);
            gg.fill(this.dockX, this.dockY, this.dockX + this.dockW, this.dockY + this.dockH, 0xB0101010);
            gg.renderOutline(this.dockX - 1, this.dockY - 1, this.dockW + 2, this.dockH + 2, COL_OUTER_SHADOW);
            gg.renderOutline(this.dockX, this.dockY, this.dockW, this.dockH, COL_BORDER);
            gg.fill(bx, by, bx + bw, by + 12, 0x90000000);

            gg.drawCenteredString(this.font, gLine1, this.dockX + this.dockW / 2, topY + 4, COL_YELLOW);
            gg.drawCenteredString(this.font, gLine2, this.dockX + this.dockW / 2, topY + 15, COL_TEXT);
            gg.drawString(this.font, badge, bx + 5, by + 2, this.compareBlurOffActive ? COL_YELLOW : COL_TEXT, true);
        });

        for (Button btn : this.previewButtons) {
            btn.render(gg, vMouseX, vMouseY, partialTick);
        }

        gg.pose().popPose();
    }

    private void renderStep4(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        drawVanillaPanel(gg, this.panelX, this.panelY, this.panelW, this.panelH, 0x55000000);

        final int barX = this.panelX + 10;
        final int barY = this.panelY + 34;
        final int barW = this.panelW - 20;
        final int barH = 10;
        final float frac = this.session.getProgressFraction();
        final int fillW = Math.round((barW - 2) * frac);
        final String pctText = Math.round(frac * 100.0f) + "%";
        final boolean failed = this.session.getRunState() == BenchmarkSession.RunState.FAILED;
        final int totalProbes = this.session.getEstimatedTotalProbes();
        final int curProbe = Math.min(totalProbes, this.session.getCompletedProbes() + 1);
        final String statusRaw = failed
                ? this.session.getStatusMessage()
                : String.format(Locale.ROOT, "(%d/%d) %s", curProbe, totalProbes, this.session.getStatusMessage());
        final String status = this.font.plainSubstrByWidth(statusRaw, this.panelW - 20);

        final VramSnapshot vram = this.session.getLatestVram();
        final String vramStr = (vram != null && vram.usedMb > 0.5)
                ? String.format(Locale.ROOT, "%s%.0f/%.0fMB",
                        vram.isMeasured() ? "" : "~",
                        vram.usedMb, vram.budgetMb > 0 ? vram.budgetMb : vram.totalMb)
                : "--";
        final String liveLine = String.format(Locale.ROOT, "FPS: %.1f | VRAM: %s",
                AsyncWarpController.get().getWorldFps(), vramStr);

        final List<String> logs = this.session.getCompletedLogs();
        final List<FormattedCharSequence> errLines = failed
                ? this.font.split(Component.literal(this.session.getErrorMessage()), this.panelW - 20)
                : List.of();

        gg.drawManaged(() -> {
            // Pass 1: Progress bar fills
            gg.fill(barX, barY, barX + barW, barY + barH, 0xA0000000);
            gg.renderOutline(barX, barY, barW, barH, COL_INSET_BORDER);
            if (fillW > 0) {
                gg.fill(barX + 1, barY + 1, barX + 1 + fillW, barY + barH - 1, failed ? COL_RED : COL_GREEN);
            }
            // Pass 2: Text
            gg.drawCenteredString(this.font,
                    Component.translatable("screen.asyncwarp.bench.step4.title",
                            getCurrentDisplayStepNumber(), getTotalDisplaySteps()),
                    this.panelX + this.panelW / 2, this.panelY + 8, COL_WHITE);
            gg.drawString(this.font, status, this.panelX + 10, this.panelY + 21, failed ? COL_RED : COL_YELLOW, true);
            gg.drawCenteredString(this.font, pctText, barX + barW / 2, barY + 1, COL_WHITE);
            gg.drawString(this.font, liveLine, this.panelX + 10, this.panelY + 48, COL_AQUA, true);

            if (failed) {
                int ey = this.panelY + 60;
                for (int i = 0; i < Math.min(3, errLines.size()); i++) {
                    gg.drawString(this.font, errLines.get(i), this.panelX + 10, ey, COL_RED, true);
                    ey += 9;
                }
            } else {
                int ly = this.panelY + 60;
                int start = Math.max(0, logs.size() - 3);
                for (int i = start; i < logs.size(); i++) {
                    gg.drawString(this.font, this.font.plainSubstrByWidth(logs.get(i), this.panelW - 20),
                            this.panelX + 10, ly, COL_GRAY, true);
                    ly += 9;
                }
            }
        });

        super.render(gg, mouseX, mouseY, partialTick);

        if (this.session.getRunState() == BenchmarkSession.RunState.SHADER_SWITCH_NOTICE
                || this.session.getRunState() == BenchmarkSession.RunState.SHADER_SWITCH_EXEC) {
            renderLoadingBanner(gg, this.session.getStatusMessage());
        }
    }

    private void renderStep5(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        gg.fill(0, 0, this.width, this.height, 0x55000000);
        drawVanillaPanel(gg, this.panelX, this.panelY, this.panelW, this.panelH, 0x45000000);

        gg.drawCenteredString(this.font,
                Component.translatable("screen.asyncwarp.bench.step5.title",
                        getCurrentDisplayStepNumber(), getTotalDisplaySteps()),
                this.panelX + this.panelW / 2, this.panelY + 8, COL_WHITE);

        final CombinedRecommendation rec = this.session.getCombinedRecommendation();
        final int contentX = this.panelX + 10;
        final int contentW = this.panelW - 26;

        UiCompat.renderHeaderSeparator(gg, true, this.panelX + 1, this.resultViewportTop - 2, this.panelW - 2);
        UiCompat.renderFooterSeparator(gg, true, this.panelX + 1, this.resultViewportBottom, this.panelW - 2);

        final int hz = AsyncWarpController.get().getMonitorRefreshHz();
        final int vanillaCap = this.minecraft != null && this.minecraft.getWindow() != null
                ? this.minecraft.getWindow().getFramerateLimit()
                : 260;
        final boolean hasVanillaCap = vanillaCap > 0 && vanillaCap < 260 && vanillaCap < hz;

        gg.enableScissor(this.panelX + 1, this.resultViewportTop, this.panelX + this.panelW - 1, this.resultViewportBottom);
        final int startY = this.resultViewportTop + 4 - (int) Math.round(this.resultScroll);
        final int[] outEndY = {startY};

        if (rec != null) {
            final boolean showStrategyBar = this.session.doStrategiesDifferOverall();
            final OverscanStrategy chosenStrategy = this.session.getChosenOverscanStrategy();
            final String stratNameKey = chosenStrategy == OverscanStrategy.PURE_OOB
                    ? "screen.asyncwarp.bench.strategy.pure_oob"
                    : "screen.asyncwarp.bench.strategy.balanced";
            final String stratProKey = chosenStrategy == OverscanStrategy.PURE_OOB
                    ? "screen.asyncwarp.bench.strategy.pure_oob.pro"
                    : "screen.asyncwarp.bench.strategy.balanced.pro";
            final String stratConKey = chosenStrategy == OverscanStrategy.PURE_OOB
                    ? "screen.asyncwarp.bench.strategy.pure_oob.con"
                    : "screen.asyncwarp.bench.strategy.balanced.con";
            final String stratLine = showStrategyBar
                    ? Component.translatable("screen.asyncwarp.bench.step5.strategy_line",
                            Component.translatable(stratNameKey).getString()).getString()
                    : "";
            final List<FormattedCharSequence> stratProLines = showStrategyBar
                    ? this.font.split(Component.translatable(stratProKey), contentW)
                    : List.of();
            final List<FormattedCharSequence> stratConLines = showStrategyBar
                    ? this.font.split(Component.translatable(stratConKey), contentW)
                    : List.of();

            final String scaleLine = rec.finalApplyScaleOnlyWithShaders
                    ? Component.translatable("screen.asyncwarp.bench.step5.scale_shader_only", rec.finalRenderScalePct).getString()
                    : Component.translatable("screen.asyncwarp.bench.step5.scale_global", rec.finalRenderScalePct).getString();
            final String osLine;
            if (rec.finalShaderOverscanPercent >= 0) {
                osLine = Component.translatable("screen.asyncwarp.bench.step5.os_split",
                        rec.finalShaderOverscanPercent, rec.finalOverscanPercent).getString();
            } else if (rec.shaderResult == null || rec.noShaderResult == null) {
                osLine = Component.translatable("screen.asyncwarp.bench.step5.os_single",
                        rec.finalOverscanPercent).getString();
            } else {
                osLine = Component.translatable("screen.asyncwarp.bench.step5.os_unified",
                        rec.finalOverscanPercent).getString();
            }
            final int mbPct = Math.round(rec.finalMotionBlurStrength * 100.0f);
            final String mbLine = mbPct > 0
                    ? Component.translatable("screen.asyncwarp.bench.step5.motion_blur_on", mbPct).getString()
                    : Component.translatable("screen.asyncwarp.bench.step5.motion_blur_off").getString();

            final List<FormattedCharSequence> conflictSummaryLines;
            final int conflictSummaryCol;
            if (this.session.isUseShaders() && this.session.isConflictsStepCompleted()) {
                List<DetectedConflict> closed = this.session.getAppliedClosedConflicts();
                List<DetectedConflict> kept = this.session.getKeptActiveConflicts();
                Set<String> closedNames = new LinkedHashSet<>();
                for (DetectedConflict dc : closed) {
                    closedNames.add(Component.translatable(dc.category().nameKey).getString());
                }
                Set<String> keptNames = new LinkedHashSet<>();
                for (DetectedConflict dc : kept) {
                    keptNames.add(Component.translatable(dc.category().nameKey).getString());
                }
                String cStr;
                if (this.session.getConflictScanReport() == null) {
                    cStr = Component.translatable("screen.asyncwarp.bench.step5.conflicts_unavailable").getString();
                    conflictSummaryCol = COL_YELLOW;
                } else if (!closedNames.isEmpty() && keptNames.isEmpty()) {
                    cStr = Component.translatable("screen.asyncwarp.bench.step5.conflicts_closed",
                            String.join("、", closedNames)).getString();
                    conflictSummaryCol = COL_GREEN;
                } else if (closedNames.isEmpty() && !keptNames.isEmpty()) {
                    cStr = Component.translatable("screen.asyncwarp.bench.step5.conflicts_kept",
                            String.join("、", keptNames)).getString();
                    conflictSummaryCol = COL_YELLOW;
                } else if (!closedNames.isEmpty()) {
                    cStr = Component.translatable("screen.asyncwarp.bench.step5.conflicts_mixed",
                            closed.size(), String.join("、", keptNames)).getString();
                    conflictSummaryCol = COL_YELLOW;
                } else {
                    cStr = Component.translatable("screen.asyncwarp.bench.step5.conflicts_none").getString();
                    conflictSummaryCol = COL_GRAY;
                }
                conflictSummaryLines = this.font.split(Component.literal(cStr), contentW);
            } else {
                conflictSummaryLines = List.of();
                conflictSummaryCol = COL_GRAY;
            }
            final int conflictSummaryH = conflictSummaryLines.isEmpty() ? 0 : (conflictSummaryLines.size() * 9 + 3);

            final String vsyncNote = Component.translatable("screen.asyncwarp.bench.step5.vsync_note", hz).getString();
            final String capNote = hasVanillaCap
                    ? Component.translatable("screen.asyncwarp.bench.step5.vanilla_cap_note", vanillaCap).getString()
                    : null;

            final String shaderHeader = rec.shaderResult != null
                    ? Component.translatable("screen.asyncwarp.bench.step5.section_shader",
                            rec.shaderResult.shaderPackName, rec.shaderResult.chosenPreset.scalePct).getString()
                    : null;
            final String noShaderHeader = rec.noShaderResult != null
                    ? Component.translatable("screen.asyncwarp.bench.step5.section_noshader",
                            rec.noShaderResult.chosenPreset.scalePct).getString()
                    : null;

            final int headerLinesH = (showStrategyBar
                    ? (11 + stratProLines.size() * 9 + stratConLines.size() * 9 + 3)
                    : 0)
                    + 46 + conflictSummaryH + (capNote != null ? 10 : 0);

            gg.drawManaged(() -> {
                // Pass 1: All table header & row background fills
                int fy = startY + headerLinesH;
                if (rec.shaderResult != null) {
                    fy = renderModeSectionFills(gg, contentX, fy, contentW, rec.shaderResult);
                    fy += 6;
                }
                if (rec.noShaderResult != null) {
                    fy = renderModeSectionFills(gg, contentX, fy, contentW, rec.noShaderResult);
                }

                // Pass 2: All summary & table text strictly on top
                int ty = startY;
                if (showStrategyBar) {
                    gg.drawString(this.font, "§e" + this.font.plainSubstrByWidth(stratLine, contentW), contentX, ty, COL_YELLOW, true);
                    ty += 11;
                    for (FormattedCharSequence line : stratProLines) {
                        gg.drawString(this.font, line, contentX, ty, COL_GREEN, true);
                        ty += 9;
                    }
                    for (FormattedCharSequence line : stratConLines) {
                        gg.drawString(this.font, line, contentX, ty, COL_YELLOW, true);
                        ty += 9;
                    }
                    ty += 3;
                }
                gg.drawString(this.font, "§a" + scaleLine, contentX, ty, COL_GREEN, true);
                ty += 11;
                gg.drawString(this.font, "§b" + osLine, contentX, ty, COL_AQUA, true);
                ty += 11;
                gg.drawString(this.font, "§d" + mbLine, contentX, ty, COL_TEXT, true);
                ty += 11;
                if (!conflictSummaryLines.isEmpty()) {
                    for (FormattedCharSequence line : conflictSummaryLines) {
                        gg.drawString(this.font, line, contentX, ty, conflictSummaryCol, true);
                        ty += 9;
                    }
                    ty += 3;
                }
                gg.drawString(this.font, vsyncNote, contentX, ty, COL_GRAY, true);
                ty += 13;
                if (capNote != null) {
                    gg.drawString(this.font, this.font.plainSubstrByWidth(capNote, contentW),
                            contentX, ty, COL_YELLOW, true);
                    ty += 10;
                }
                if (rec.shaderResult != null) {
                    ty = renderModeSectionText(gg, contentX, ty, contentW, shaderHeader, rec.shaderResult, hz);
                    ty += 6;
                }
                if (rec.noShaderResult != null) {
                    ty = renderModeSectionText(gg, contentX, ty, contentW, noShaderHeader, rec.noShaderResult, hz);
                }
                outEndY[0] = ty;
            });
        }
        this.resultContentH = (outEndY[0] - startY) + 8;
        gg.disableScissor();

        int maxScroll = getResultMaxScroll();
        this.resultScroll = Mth.clamp(this.resultScroll, 0.0, maxScroll);
        if (maxScroll > 0) {
            int trackH = this.resultViewportBottom - this.resultViewportTop;
            int thumbH = Mth.clamp((int) ((float) (trackH * trackH) / Math.max(1, this.resultContentH)), 22, trackH);
            int thumbY = this.resultViewportTop + (int) Math.round((this.resultScroll / maxScroll) * (trackH - thumbH));
            int sx = this.panelX + this.panelW - 9;
            UiCompat.renderScrollbar(gg, sx, this.resultViewportTop, trackH, thumbY, thumbH);
        }

        int bgMouseX = this.confirmingDiscard ? -1000 : mouseX;
        int bgMouseY = this.confirmingDiscard ? -1000 : mouseY;
        super.render(gg, bgMouseX, bgMouseY, partialTick);

        if (this.confirmingDiscard) {
            renderDiscardConfirmModal(gg, mouseX, mouseY, partialTick);
        }
    }

    private void renderDiscardConfirmModal(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        gg.flush();
        gg.pose().pushPose();
        gg.pose().translate(0.0F, 0.0F, 300.0F);

        gg.fill(0, 0, this.width, this.height, 0xB0000000);

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        gg.fill(this.discardModalX, this.discardModalY,
                this.discardModalX + this.discardModalW, this.discardModalY + this.discardModalH,
                0xF4121212);
        drawVanillaPanel(gg, this.discardModalX, this.discardModalY,
                this.discardModalW, this.discardModalH, 0x60000000);

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        gg.drawCenteredString(this.font,
                Component.translatable("screen.asyncwarp.bench.step5.discard_confirm.title"),
                this.discardModalX + this.discardModalW / 2, this.discardModalY + 10, COL_RED);

        int textY = this.discardModalY + 26;
        for (int i = 0; i < this.discardModalBodyLines.size(); i++) {
            gg.drawString(this.font, this.discardModalBodyLines.get(i),
                    this.discardModalX + 12, textY + i * 10, COL_WHITE, true);
        }

        if (this.discardConfirmBtn != null) {
            this.discardConfirmBtn.render(gg, mouseX, mouseY, partialTick);
        }
        if (this.discardCancelBtn != null) {
            this.discardCancelBtn.render(gg, mouseX, mouseY, partialTick);
        }

        gg.flush();
        gg.pose().popPose();
    }

    private int modeSectionHeaderLinesHeight(int w, ModeRecommendation mode) {
        int h = 10;
        String reason = Component.translatable(mode.summaryReasonKey, mode.summaryReasonArgs).getString();
        h += this.font.split(Component.literal(reason), w).size() * 9;
        if (mode.cpuBound) h += this.font.split(Component.translatable("screen.asyncwarp.bench.step5.cpu_bound"), w).size() * 9;
        if (mode.highVarianceWarning) h += 9;
        return h + 2;
    }

    private int renderModeSectionFills(GuiGraphics gg, int x, int y, int w, ModeRecommendation mode) {
        y += modeSectionHeaderLinesHeight(w, mode);
        gg.fill(x, y, x + w, y + 11, 0x90000000);
        y += 12;
        for (OverscanEval ev : mode.overscanEvals) {
            boolean isBest = (mode.bestEval == ev);
            int bg = isBest ? 0x80205020 : (ev.vetoed ? 0x50401515 : 0x40000000);
            gg.fill(x, y, x + w, y + 11, bg);
            if (isBest) {
                gg.fill(x, y, x + 2, y + 11, COL_GREEN);
            }
            y += 12;
        }
        return y;
    }

    private int renderModeSectionText(GuiGraphics gg, int x, int y, int w, String header, ModeRecommendation mode, int hz) {
        gg.drawString(this.font, "§e" + header, x, y, COL_YELLOW, true);
        y += 10;

        String reason = Component.translatable(mode.summaryReasonKey, mode.summaryReasonArgs).getString();
        for (FormattedCharSequence line : this.font.split(Component.literal(reason), w)) {
            gg.drawString(this.font, line, x, y, COL_TEXT, true);
            y += 9;
        }
        if (mode.cpuBound) {
            for (FormattedCharSequence line : this.font.split(Component.translatable("screen.asyncwarp.bench.step5.cpu_bound"), w)) {
                gg.drawString(this.font, line, x, y, COL_AQUA, true);
                y += 9;
            }
        }
        if (mode.highVarianceWarning) {
            gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.step5.high_var"), x, y, COL_YELLOW, true);
            y += 9;
        }
        y += 2;

        // Compact comparison table header
        int c0 = x + 3;
        int c1 = x + Math.round(w * 0.17f);
        int c2 = x + Math.round(w * 0.45f);
        int c3 = x + Math.round(w * 0.69f);
        int c4 = x + Math.round(w * 0.85f);

        gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.col.os"), c0, y + 2, COL_GRAY, true);
        gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.col.fps"), c1, y + 2, COL_GRAY, true);
        gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.col.vram"), c2, y + 2, COL_GRAY, true);
        gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.col.edge"), c3, y + 2, COL_GRAY, true);
        gg.drawString(this.font, Component.translatable("screen.asyncwarp.bench.col.score"), c4, y + 2, COL_GRAY, true);
        y += 12;

        for (OverscanEval ev : mode.overscanEvals) {
            boolean isBest = (mode.bestEval == ev);
            int col = isBest ? COL_GREEN : (ev.vetoed ? COL_RED : COL_TEXT);

            String osStr = (isBest ? "★ +" : "+") + ev.sample.overscanPct + "%";
            String fpsStr;
            int fpsCol = col;
            if (ev.vsyncStatus == VsyncStatus.LOCKED) {
                fpsStr = String.format(Locale.ROOT, "%.1f(%s%d)", ev.effectiveFps,
                        Component.translatable("screen.asyncwarp.bench.vsync.locked").getString(), hz);
                if (!ev.vetoed) fpsCol = COL_GREEN;
            } else if (ev.vsyncStatus == VsyncStatus.MARGINAL) {
                fpsStr = String.format(Locale.ROOT, "%.1f(%s)", ev.effectiveFps,
                        Component.translatable("screen.asyncwarp.bench.vsync.marginal").getString());
                if (!isBest && !ev.vetoed) fpsCol = COL_YELLOW;
            } else if (ev.sample.overscanPct == 0) {
                fpsStr = String.format(Locale.ROOT, "%.1f", ev.effectiveFps);
            } else if (Math.abs(ev.fpsDeltaVsZeroPct) < 0.5) {
                fpsStr = String.format(Locale.ROOT, "%.1f(0%%)", ev.effectiveFps);
            } else {
                fpsStr = String.format(Locale.ROOT, "%.1f(%.0f%%)", ev.effectiveFps, ev.fpsDeltaVsZeroPct);
            }
            String vramStr = ev.sample.peakVram.usedMb > 0.5
                    ? String.format(Locale.ROOT, "%s%.0f(%+.0f)",
                            ev.sample.peakVram.isMeasured() ? "" : "~",
                            ev.sample.peakVram.usedMb, ev.vramDeltaMb)
                    : "--";
            String edgeStr = ev.sample.overscanPct == 0
                    ? "--"
                    : String.format(Locale.ROOT, "-%.0f%%", Math.max(0.0, ev.oobReductionVsZeroPct));
            String scoreStr = ev.vetoed ? localizeVetoReason(ev.vetoReason) : String.format(Locale.ROOT, "%.2f", ev.totalScore);

            gg.drawString(this.font, osStr, c0, y + 2, col, true);
            gg.drawString(this.font, this.font.plainSubstrByWidth(fpsStr, Math.max(20, c2 - c1 - 2)), c1, y + 2, fpsCol, true);
            gg.drawString(this.font, this.font.plainSubstrByWidth(vramStr, Math.max(20, c3 - c2 - 2)), c2, y + 2, col, true);
            gg.drawString(this.font, edgeStr, c3, y + 2, col, true);
            gg.drawString(this.font, this.font.plainSubstrByWidth(scoreStr, Math.max(18, x + w - c4 - 2)), c4, y + 2, col, true);
            y += 12;
        }
        return y;
    }

    private static String localizeVetoReason(String reason) {
        if (reason == null) return "";
        return switch (reason) {
            case "OOM" -> Component.translatable("screen.asyncwarp.bench.veto.oom").getString();
            case "VRAM > 90%" -> Component.translatable("screen.asyncwarp.bench.veto.vram_limit").getString();
            case "VRAM spill cliff" -> Component.translatable("screen.asyncwarp.bench.veto.spill_cliff").getString();
            default -> reason;
        };
    }

    private void renderLoadingBanner(GuiGraphics gg, String text) {
        int bw = Math.min(this.width - 24, Math.max(180, this.font.width(text) + 28));
        int bh = 28;
        int bx = (this.width - bw) / 2;
        int by = (this.height - bh) / 2;
        gg.fill(bx, by, bx + bw, by + bh, 0xE0101010);
        gg.renderOutline(bx, by, bw, bh, COL_YELLOW);
        gg.drawCenteredString(this.font, text, bx + bw / 2, by + 10, COL_YELLOW);
    }

    // =========================================================================
    // Input Handling
    // =========================================================================

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.step == Step.RESULT && this.confirmingDiscard) {
            if (this.discardConfirmBtn != null && this.discardConfirmBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            if (this.discardCancelBtn != null && this.discardCancelBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            return true;
        }
        if (this.step == Step.SHADER_CONFLICTS && this.confirmingKeepConflicts) {
            if (this.keepModalBackBtn != null && this.keepModalBackBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            if (this.keepModalConfirmBtn != null && this.keepModalConfirmBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            return true;
        }
        if (this.step == Step.SHADER_CONFLICTS && this.conflictPendingApply) {
            return true;
        }
        if (this.step == Step.SHADER_CONFLICTS && button == 0) {
            ScanReport report = this.session.getConflictScanReport();
            List<DetectedConflict> active = report != null ? report.activeConflicts() : List.of();
            int rightPad = getConflictMaxScroll() > 0 ? 8 : 1;
            if (!active.isEmpty()
                    && mouseX >= this.conflictListX + 1 && mouseX < this.conflictListX + this.conflictListW - rightPad
                    && mouseY >= this.conflictListY + 1 && mouseY < this.conflictListY + this.conflictListH - 1) {
                int idx = (int) ((mouseY - this.conflictListY - 2 + this.conflictScroll) / CONFLICT_ROW_H);
                if (idx >= 0 && idx < active.size()) {
                    this.session.toggleConflictOption(active.get(idx).optionKey());
                    updateConflictApplyButtonLabel();
                    return true;
                }
            }
        }
        if (this.step == Step.SELECT_SHADER && !this.step2PendingLoad && button == 0) {
            if (!this.shaderPacks.isEmpty()
                    && mouseX >= this.shaderListX + 1 && mouseX < this.shaderListX + this.shaderListW - 8
                    && mouseY >= this.shaderListY + 1 && mouseY < this.shaderListY + this.shaderListH - 1) {
                int idx = (int) ((mouseY - this.shaderListY - 2 + this.shaderScroll) / SHADER_ROW_H);
                if (idx >= 0 && idx < this.shaderPacks.size()) {
                    String picked = this.shaderPacks.get(idx);
                    this.session.invalidateConflictScanIfPackChanged(picked);
                    this.session.setSelectedShaderPack(picked);
                    rebuildStepWidgets();
                    return true;
                }
            }
        }

        if (isPreviewDockStep(this.step)) {
            if (this.previewUiHidden) {
                if (button == 0 && mouseX >= 6 && mouseX <= 6 + this.hiddenPillW && mouseY >= this.height - 22 && mouseY <= this.height - 4) {
                    this.previewUiHidden = false;
                    return true;
                }
                if (button == 1) {
                    beginRmbDrag(mouseX, mouseY);
                    return true;
                }
                return true;
            }
            double vx = mouseX / this.previewScale;
            double vy = mouseY / this.previewScale;
            for (Button btn : this.previewButtons) {
                if (btn.mouseClicked(vx, vy, button)) {
                    return true;
                }
            }
            if (button == 1) {
                beginRmbDrag(mouseX, mouseY);
                return true;
            }
            return true;
        }

        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (this.step == Step.SHADER_CONFLICTS && (this.confirmingKeepConflicts || this.conflictPendingApply)) {
            return true;
        }
        if (this.step == Step.RESULT && this.confirmingDiscard) {
            return true;
        }
        if (isPreviewDockStep(this.step) && this.rmbDragging && button == 1) {
            if (this.rmbUsingWin32Cursor) {
                return true;
            }
            double dx = mouseX - this.lastMouseX;
            double dy = mouseY - this.lastMouseY;
            this.rmbFallbackYaw += (float) (dx * 0.45);
            this.rmbFallbackPitch = Mth.clamp(this.rmbFallbackPitch + (float) (dy * 0.45), -90.0f, 90.0f);
            syncPlayerYawPitch(this.rmbFallbackYaw, this.rmbFallbackPitch);
            AsyncWarpController.get().setPreviewCameraState(
                    PreviewCameraState.stationary(this.rmbFallbackYaw, this.rmbFallbackPitch));
            this.lastMouseX = mouseX;
            this.lastMouseY = mouseY;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (this.step == Step.SHADER_CONFLICTS && (this.confirmingKeepConflicts || this.conflictPendingApply)) {
            return true;
        }
        if (this.step == Step.RESULT && this.confirmingDiscard) {
            return true;
        }
        if (button == 1) {
            finishRmbDrag();
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    //? if >=1.21 {
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
    //?} else {
    /*public boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
    *///?}
        if (this.step == Step.RESULT && this.confirmingDiscard) {
            return true;
        }
        if (this.step == Step.SR_PREVIEW) {
            if (scrollY > 0.0) {
                applyZoomIndex(this.zoomIdx + 1);
            } else if (scrollY < 0.0) {
                applyZoomIndex(this.zoomIdx - 1);
            }
            return true;
        }
        if (this.step == Step.SHADER_CONFLICTS) {
            if (this.confirmingKeepConflicts) {
                this.keepModalFirstLine = Mth.clamp(this.keepModalFirstLine - (int) Math.signum(scrollY), 0, keepModalMaxScroll());
                return true;
            }
            if (this.conflictPendingApply) {
                return true;
            }
            int max = getConflictMaxScroll();
            if (max > 0) {
                this.conflictScroll = Mth.clamp(this.conflictScroll - scrollY * 18.0, 0.0, max);
                return true;
            }
        }
        if (this.step == Step.SELECT_SHADER) {
            int max = getShaderMaxScroll();
            if (max > 0) {
                this.shaderScroll = Mth.clamp(this.shaderScroll - scrollY * 18.0, 0.0, max);
                return true;
            }
        } else if (this.step == Step.RESULT) {
            int max = getResultMaxScroll();
            if (max > 0) {
                this.resultScroll = Mth.clamp(this.resultScroll - scrollY * 18.0, 0.0, max);
                return true;
            }
        }
        //? if >=1.21 {
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        //?} else {
        /*return super.mouseScrolled(mouseX, mouseY, scrollY);
        *///?}
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.step == Step.SHADER_CONFLICTS && this.confirmingKeepConflicts) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                this.confirmingKeepConflicts = false;
            } else if (keyCode == GLFW.GLFW_KEY_DOWN || keyCode == GLFW.GLFW_KEY_UP) {
                int delta = keyCode == GLFW.GLFW_KEY_DOWN ? 1 : -1;
                this.keepModalFirstLine = Mth.clamp(this.keepModalFirstLine + delta, 0, keepModalMaxScroll());
            }
            return true;
        }
        if (this.step == Step.SHADER_CONFLICTS && this.conflictPendingApply) {
            return true;
        }
        if (this.step == Step.RESULT && this.confirmingDiscard) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                this.confirmingDiscard = false;
            }
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            if (this.step == Step.OVERSCAN_PREVIEW && this.overscanPreviewFromResult) {
                returnToResultFromOverscanPreview();
                return true;
            }
            if (this.step == Step.RESULT) {
                openDiscardConfirm();
                return true;
            }
            cancelAndClose();
            return true;
        }
        if (this.step == Step.SR_PREVIEW) {
            if (keyCode == GLFW.GLFW_KEY_H) {
                this.previewUiHidden = !this.previewUiHidden;
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_EQUAL || keyCode == GLFW.GLFW_KEY_KP_ADD) {
                applyZoomIndex(this.zoomIdx + 1);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_MINUS || keyCode == GLFW.GLFW_KEY_KP_SUBTRACT) {
                applyZoomIndex(this.zoomIdx - 1);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_SPACE) {
                if (!this.compareNativeActive) {
                    this.compareNativeActive = true;
                    this.session.applyPreviewPreset(BenchmarkPreset.NATIVE_100);
                    updatePreviewPresetLabels(this.width < 460 || this.previewScale < 0.90f);
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                this.compareNativeActive = false;
                setStep(Step.RUNNING);
                return true;
            }
            if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_5) {
                int idx = keyCode - GLFW.GLFW_KEY_1;
                BenchmarkPreset[] presets = BenchmarkPreset.values();
                if (idx < presets.length) {
                    this.compareNativeActive = false;
                    this.session.setFloorPreset(presets[idx]);
                    this.session.applyPreviewPreset(presets[idx]);
                    updatePreviewPresetLabels(this.width < 460 || this.previewScale < 0.90f);
                    return true;
                }
            }
        } else if (this.step == Step.OVERSCAN_PREVIEW) {
            boolean useShort = this.width < 460 || this.previewScale < 0.90f;
            if (keyCode == GLFW.GLFW_KEY_H) {
                this.previewUiHidden = !this.previewUiHidden;
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_P) {
                toggleAutoPan();
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_1) {
                this.compareOtherStrategyActive = false;
                this.session.setChosenOverscanStrategy(OverscanStrategy.PURE_OOB);
                this.session.applyOverscanStrategyPreview(OverscanStrategy.PURE_OOB, 0.0f);
                updateOverscanStrategyLabels(useShort);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_2) {
                this.compareOtherStrategyActive = false;
                this.session.setChosenOverscanStrategy(OverscanStrategy.BALANCED_FPS);
                this.session.applyOverscanStrategyPreview(OverscanStrategy.BALANCED_FPS, 0.0f);
                updateOverscanStrategyLabels(useShort);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_SPACE) {
                if (!this.compareOtherStrategyActive) {
                    this.compareOtherStrategyActive = true;
                    this.session.applyOverscanStrategyPreview(
                            oppositeStrategy(this.session.getChosenOverscanStrategy()), 0.0f);
                    updateOverscanStrategyLabels(useShort);
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                if (this.overscanPreviewFromResult) {
                    returnToResultFromOverscanPreview();
                } else {
                    this.compareOtherStrategyActive = false;
                    setStep(Step.MOTION_BLUR);
                }
                return true;
            }
        } else if (this.step == Step.MOTION_BLUR) {
            if (keyCode == GLFW.GLFW_KEY_H) {
                this.previewUiHidden = !this.previewUiHidden;
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_P) {
                toggleAutoPan();
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_SPACE) {
                if (!this.compareBlurOffActive) {
                    this.compareBlurOffActive = true;
                    this.session.applyMotionBlurPreview(0.0f);
                    updateMotionBlurPresetLabels(this.width < 460 || this.previewScale < 0.90f);
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                this.compareBlurOffActive = false;
                this.session.syncRecommendedMotionBlur();
                this.session.applyMotionBlurPreview(this.session.getChosenMotionBlurStrength());
                setStep(Step.RESULT);
                return true;
            }
            if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_5) {
                int idx = keyCode - GLFW.GLFW_KEY_1;
                if (idx < MOTION_BLUR_PRESETS.length) {
                    this.compareBlurOffActive = false;
                    float s = MOTION_BLUR_PRESETS[idx];
                    this.session.setChosenMotionBlurStrength(s);
                    this.session.syncRecommendedMotionBlur();
                    this.session.applyMotionBlurPreview(s);
                    updateMotionBlurPresetLabels(this.width < 460 || this.previewScale < 0.90f);
                    return true;
                }
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        if (this.step == Step.SR_PREVIEW && keyCode == GLFW.GLFW_KEY_SPACE && this.compareNativeActive) {
            this.compareNativeActive = false;
            this.session.applyPreviewPreset(this.session.getFloorPreset());
            updatePreviewPresetLabels(this.width < 460 || this.previewScale < 0.90f);
            return true;
        }
        if (this.step == Step.OVERSCAN_PREVIEW && keyCode == GLFW.GLFW_KEY_SPACE && this.compareOtherStrategyActive) {
            this.compareOtherStrategyActive = false;
            this.session.applyOverscanStrategyPreview(this.session.getChosenOverscanStrategy(), 0.0f);
            updateOverscanStrategyLabels(this.width < 460 || this.previewScale < 0.90f);
            return true;
        }
        if (this.step == Step.MOTION_BLUR && keyCode == GLFW.GLFW_KEY_SPACE && this.compareBlurOffActive) {
            this.compareBlurOffActive = false;
            this.session.applyMotionBlurPreview(this.session.getChosenMotionBlurStrength());
            updateMotionBlurPresetLabels(this.width < 460 || this.previewScale < 0.90f);
            return true;
        }
        return super.keyReleased(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        cancelAndClose();
    }

    @Override
    public void removed() {
        restorePanPreviewPose();
        AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
        AsyncWarpController.get().setPreviewZoom(1.0f);
        if (!this.exitingCleanly && this.minecraft != null) {
            restoreOnCancel();
        }
        super.removed();
    }

    private void restoreOnCancel() {
        if (!this.session.cancelAndRestore(this.minecraft) && this.minecraft != null) {
            this.minecraft.getToasts().addToast(SystemToast.multiline(this.minecraft,
                    //? if >=1.21 {
                    SystemToast.SystemToastId.PACK_LOAD_FAILURE,
                    //?} else {
                    /*SystemToast.SystemToastIds.PACK_LOAD_FAILURE,
                    *///?}
                    this.getTitle(),
                    Component.translatable("screen.asyncwarp.bench.conflict.restore_failed")));
        }
    }

    private void cancelAndClose() {
        this.exitingCleanly = true;
        restorePanPreviewPose();
        AsyncWarpController.get().setPreviewCameraState(PreviewCameraState.INACTIVE);
        AsyncWarpController.get().setPreviewZoom(1.0f);
        restoreOnCancel();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    private void openShaderpacksDir() {
        Path dir = IrisCompat.getShaderpacksDirectory();
        if (dir == null && this.minecraft != null && this.minecraft.gameDirectory != null) {
            dir = this.minecraft.gameDirectory.toPath().resolve("shaderpacks");
        }
        if (dir == null) return;
        try {
            Files.createDirectories(dir);
            //? if >=1.21 {
            Util.getPlatform().openPath(dir);
            //?} else {
            /*Util.getPlatform().openFile(dir.toFile());
            *///?}
        } catch (Throwable t) {
            this.step2Error = t.getMessage() != null ? t.getMessage() : t.toString();
        }
    }

    private int getShaderMaxScroll() {
        return Math.max(0, this.shaderPacks.size() * SHADER_ROW_H + 4 - this.shaderListH);
    }

    private int getResultMaxScroll() {
        int viewH = Math.max(0, this.resultViewportBottom - this.resultViewportTop);
        return Math.max(0, this.resultContentH - viewH);
    }

    private static final class TintedButton extends Button {
        private final int fillColor;
        private final int hoverFillColor;
        private final int borderColor;
        private final int hoverBorderColor;
        private final int textColor;

        TintedButton(
                int x, int y, int width, int height,
                Component message, OnPress onPress,
                int fillColor, int hoverFillColor,
                int borderColor, int hoverBorderColor,
                int textColor
        ) {
            super(x, y, width, height, message, onPress, DEFAULT_NARRATION);
            this.fillColor = fillColor;
            this.hoverFillColor = hoverFillColor;
            this.borderColor = borderColor;
            this.hoverBorderColor = hoverBorderColor;
            this.textColor = textColor;
        }

        static TintedButton green(int x, int y, int width, int height, Component message, OnPress onPress) {
            return new TintedButton(x, y, width, height, message, onPress,
                    0x88165820, 0xA8207A2E, 0xCC44DD44, 0xFF88FF88, 0xFF77FF77);
        }

        static TintedButton red(int x, int y, int width, int height, Component message, OnPress onPress) {
            return new TintedButton(x, y, width, height, message, onPress,
                    0x885C1616, 0xA87E2020, 0xCCFF5555, 0xFFFF8888, 0xFFFF7777);
        }

        @Override
        protected void renderWidget(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
            boolean highlighted = this.isHoveredOrFocused();
            //? if >=1.21 {
            gg.setColor(1.0F, 1.0F, 1.0F, this.alpha);
            RenderSystem.enableBlend();
            RenderSystem.enableDepthTest();
            gg.blitSprite(SPRITES.get(this.active, highlighted),
                    this.getX(), this.getY(), this.getWidth(), this.getHeight());
            gg.setColor(1.0F, 1.0F, 1.0F, 1.0F);
            //?} else {
            /*gg.setColor(1.0F, 1.0F, 1.0F, this.alpha);
            RenderSystem.enableBlend();
            RenderSystem.enableDepthTest();
            int yOff = !this.active ? 46 : (highlighted ? 86 : 66);
            gg.blitNineSliced(WIDGETS_LOCATION,
                    this.getX(), this.getY(), this.getWidth(), this.getHeight(),
                    20, 4, 200, 20, 0, yOff);
            gg.setColor(1.0F, 1.0F, 1.0F, 1.0F);
            *///?}
            if (this.active) {
                gg.fill(this.getX() + 1, this.getY() + 1,
                        this.getX() + this.getWidth() - 1, this.getY() + this.getHeight() - 1,
                        highlighted ? this.hoverFillColor : this.fillColor);
                gg.renderOutline(this.getX(), this.getY(), this.getWidth(), this.getHeight(),
                        highlighted ? this.hoverBorderColor : this.borderColor);
            }
            int col = this.active ? this.textColor : 0xA0A0A0;
            this.renderString(gg, Minecraft.getInstance().font,
                    (col & 0x00FFFFFF) | (Mth.ceil(this.alpha * 255.0F) << 24));
        }
    }
}
