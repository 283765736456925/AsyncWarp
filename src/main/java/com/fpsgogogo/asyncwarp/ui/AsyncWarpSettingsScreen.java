package com.fpsgogogo.asyncwarp.ui;

import com.fpsgogogo.asyncwarp.AsyncWarpClient;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.ReprojectionMode;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.UpscaleMode;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import java.util.function.Supplier;

/**
 * Single-key AsyncWarp settings menu styled with authentic Vanilla Minecraft 1.21.1
 * textures, sprites, separators, drop-shadowed text, and widgets.
 *
 * Structure:
 *  - Compact Main view: only the 2 core sliders (Symmetric Overscan & 3D Render Scale)
 *  - Confirmation modal: gates access to Advanced settings
 *  - Single-page scrollable Advanced view: 3 grouped sections (Core & Upscale, Pacing, Debug)
 *
 * Features left-docked in-world layout for unobstructed live 3D preview (no blur/dim in-world),
 * centered layout on narrow screens / main menu, immediate apply for lightweight controls,
 * and release/debounce commit for VRAM/swapchain-rebuilding sliders.
 */
public final class AsyncWarpSettingsScreen extends Screen {
    private static final ResourceLocation INWORLD_MENU_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/inworld_menu_background.png");
    private static final ResourceLocation MENU_LIST_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/menu_list_background.png");
    private static final ResourceLocation INWORLD_MENU_LIST_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/inworld_menu_list_background.png");
    private static final ResourceLocation SCROLLER_SPRITE =
            ResourceLocation.withDefaultNamespace("widget/scroller");
    private static final ResourceLocation SCROLLER_BACKGROUND_SPRITE =
            ResourceLocation.withDefaultNamespace("widget/scroller_background");

    // Vanilla MC color palette
    private static final int COL_WHITE = 0xFFFFFFFF;
    private static final int COL_TEXT = 0xFFE0E0E0;
    private static final int COL_GRAY = 0xFFAAAAAA;
    private static final int COL_YELLOW = 0xFFFFFF55;
    private static final int COL_RED = 0xFFFF5555;
    private static final int COL_BORDER = 0xFF707070;
    private static final int COL_OUTER_SHADOW = 0xC0000000;
    private static final int COL_INSET_BORDER = 0xFF555555;
    private static final int COL_DIVIDER = 0x60AAAAAA;

    private static final long HEAVY_DEBOUNCE_MS = 200L;
    private static final long SAVE_DEBOUNCE_MS = 250L;
    private static final long RESET_CONFIRM_MS = 3000L;

    private static final int[] CUSTOM_FPS_PRESETS = {120, 165, 240, 330, 360};
    private static final int[] WORLD_CAP_PRESETS = {0, 10, 20, 30, 60};

    private static final int MAIN_CONTENT_HEIGHT = 129;

    private final Screen parent;
    private final AsyncWarpConfig cfg = AsyncWarpConfig.get();

    // View state
    private boolean inAdvancedView = false;
    private boolean confirmingAdvanced = false;

    // Responsive layout metrics
    private boolean inWorld;
    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int headerH;
    private int descBoxH;
    private int footerH;
    private int contentTop;
    private int contentBottom;
    private int contentInnerX;
    private int contentInnerW;
    private int scrollbarX;

    // Confirmation modal layout & buttons (rendered manually over modal veil)
    private int modalX;
    private int modalY;
    private int modalW;
    private int modalH;
    private List<FormattedCharSequence> modalBodyLines = List.of();
    private Button confirmEnterBtn;
    private Button confirmCancelBtn;

    // Persistent header/footer widgets
    private Button masterToggleBtn;
    private Button viewSwitchBtn;
    private Button resetBtn;
    private Button doneBtn;

    // Scrollable content state (rendered & hit-tested inside scissor viewport)
    private final List<ContentRow> contentRows = new ArrayList<>();
    private double scrollAmount = 0.0;
    private int totalContentHeight = 0;
    private boolean draggingScrollbar = false;
    private AbstractWidget draggedContentWidget = null;
    private AbstractWidget focusedContentWidget = null;
    private AbstractSliderButton activeSlider = null;
    private Component focusedDescription = null;

    // Real-time commit / preview state
    private Integer pendingOverscan = null;
    private Integer pendingRenderScale = null;
    private Integer pendingCustomWarpFps = null;
    private long pendingHeavyCommitAtMs = 0L;
    private boolean pendingSaveDirty = false;
    private long pendingSaveAtMs = 0L;
    private long lastSeenRevision = -1L;
    private long resetConfirmUntilMs = 0L;
    private int lastCustomWarpFps = 240;
    private boolean closedFlushed = false;

    public AsyncWarpSettingsScreen(Screen parent) {
        super(Component.translatable("screen.asyncwarp.title"));
        this.parent = parent;
        int curTarget = cfg.getTargetWarpFps();
        if (curTarget > 0) {
            this.lastCustomWarpFps = Math.max(30, Math.min(1000, curTarget));
        }
        this.lastSeenRevision = cfg.getConfigRevision();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        super.init();
        this.closedFlushed = false;
        this.inWorld = (this.minecraft != null && this.minecraft.level != null);
        rebuildScreen();
    }

    private void rebuildScreen() {
        this.clearWidgets();

        if (this.inWorld && this.width >= 600) {
            // Left-docked so the right 3D world and bottom-right TelemetryHudOverlay stay fully visible
            this.panelX = 10;
            this.panelW = Math.min(368, Math.max(310, (int) (this.width * 0.48f)));
        } else {
            this.panelW = Math.min(368, Math.max(250, this.width - 16));
            this.panelX = (this.width - this.panelW) / 2;
        }

        this.headerH = 36;
        this.descBoxH = (this.height < 260) ? 42 : 54;
        this.footerH = this.descBoxH + 34;

        if (!this.inAdvancedView) {
            int desiredH = this.headerH + MAIN_CONTENT_HEIGHT + this.footerH;
            this.panelH = Math.min(Math.max(170, this.height - 16), desiredH);
            this.panelY = this.inWorld ? 10 : Math.max(8, (this.height - this.panelH) / 2);
        } else {
            this.panelY = 8;
            this.panelH = Math.max(180, this.height - 16);
        }

        this.contentTop = this.panelY + this.headerH;
        this.contentBottom = this.panelY + this.panelH - this.footerH;
        this.contentInnerX = this.panelX + 10;
        this.scrollbarX = this.panelX + this.panelW - 9;

        boolean reserveScrollbar = this.inAdvancedView
                || MAIN_CONTENT_HEIGHT > Math.max(0, this.contentBottom - this.contentTop);
        this.contentInnerW = reserveScrollbar ? (this.panelW - 26) : (this.panelW - 20);

        // Header master toggle button
        int toggleW = Math.min(108, Math.max(82, this.panelW / 3));
        this.masterToggleBtn = Button.builder(buildMasterToggleText(), btn -> {
            flushHeavyPending();
            cfg.setEnabled(!cfg.isEnabled());
            saveNow();
            refreshAllStates();
        }).bounds(this.panelX + this.panelW - toggleW - 8, this.panelY + 8, toggleW, 20).build();
        this.addRenderableWidget(this.masterToggleBtn);

        // Footer 3-button row (evenly spaced across panelW - 16)
        int btnY = this.panelY + this.panelH - 25;
        int btnGap = 4;
        int availBtnW = this.panelW - 16 - btnGap * 2;
        int leftW = availBtnW / 3;
        int midW = availBtnW / 3;
        int rightW = availBtnW - leftW - midW;

        int leftX = this.panelX + 8;
        int midX = leftX + leftW + btnGap;
        int rightX = midX + midW + btnGap;

        Component switchLabel = this.inAdvancedView
                ? Component.translatable("screen.asyncwarp.btn.back")
                : Component.translatable("screen.asyncwarp.btn.advanced");
        this.viewSwitchBtn = Button.builder(switchLabel, btn -> {
            if (this.inAdvancedView) {
                exitAdvancedView();
            } else {
                openAdvancedConfirm();
            }
        }).bounds(leftX, btnY, leftW, 20).build();

        this.resetBtn = Button.builder(buildResetText(), btn -> onResetClicked())
                .bounds(midX, btnY, midW, 20).build();

        this.doneBtn = Button.builder(Component.translatable("gui.done"), btn -> onClose())
                .bounds(rightX, btnY, rightW, 20).build();

        this.addRenderableWidget(this.viewSwitchBtn);
        this.addRenderableWidget(this.resetBtn);
        this.addRenderableWidget(this.doneBtn);

        layoutConfirmModal();
        rebuildContent(false);
    }

    private void layoutConfirmModal() {
        this.modalW = Math.min(316, Math.max(230, this.width - 24));
        Component body = Component.translatable("screen.asyncwarp.confirm.body");
        this.modalBodyLines = this.font.split(body, Math.max(80, this.modalW - 24));
        this.modalH = Math.max(96, 28 + this.modalBodyLines.size() * 10 + 36);
        this.modalX = (this.width - this.modalW) / 2;
        this.modalY = (this.height - this.modalH) / 2;

        int btnW = (this.modalW - 28) / 2;
        int btnY = this.modalY + this.modalH - 28;
        this.confirmEnterBtn = Button.builder(Component.translatable("screen.asyncwarp.btn.confirm_enter"), b -> {
            this.confirmingAdvanced = false;
            this.inAdvancedView = true;
            this.scrollAmount = 0.0;
            this.focusedDescription = null;
            rebuildScreen();
        }).bounds(this.modalX + 10, btnY, btnW, 20).build();

        this.confirmCancelBtn = Button.builder(Component.translatable("screen.asyncwarp.btn.cancel"), b -> {
            this.confirmingAdvanced = false;
        }).bounds(this.modalX + 10 + btnW + 8, btnY, this.modalW - 28 - btnW, 20).build();
    }

    private void openAdvancedConfirm() {
        flushHeavyPending();
        this.draggedContentWidget = null;
        this.focusedContentWidget = null;
        this.activeSlider = null;
        layoutConfirmModal();
        this.confirmingAdvanced = true;
    }

    private void exitAdvancedView() {
        flushHeavyPending();
        this.inAdvancedView = false;
        this.scrollAmount = 0.0;
        this.focusedDescription = null;
        rebuildScreen();
    }

    private void rebuildContent(boolean preserveScroll) {
        double prevScroll = this.scrollAmount;
        this.contentRows.clear();
        this.draggedContentWidget = null;
        this.focusedContentWidget = null;
        this.activeSlider = null;

        int y = 6;
        int x = this.contentInnerX;
        int w = this.contentInnerW;

        if (this.inAdvancedView) {
            y = buildAdvancedContent(x, y, w);
        } else {
            y = buildMainContent(x, y, w);
        }

        this.totalContentHeight = y + 4;
        this.scrollAmount = preserveScroll ? prevScroll : 0.0;
        clampScroll();
        updateContentWidgetPositions();
        refreshAllStates();
    }

    private void rebuildContentPreservingScroll() {
        rebuildContent(true);
    }

    // =========================================================================
    // Main View Content (ONLY the 2 core sliders + world target line)
    // =========================================================================

    private int buildMainContent(int x, int y, int w) {
        // 1. Symmetric Overscan slider (0..50, step 5) — deferred heavy commit
        // When separate shader overscan is enabled, edits the slot matching the current Iris state.
        ContentRow overscanRow = new ContentRow(y, 25, null,
                Component.translatable("screen.asyncwarp.desc.overscan"),
                null, false);
        VanillaSlider overscanSlider = new VanillaSlider(
                x, 0, w, 20,
                0.0, 50.0, 5.0,
                () -> (double) getEffectiveOverscanPreview(),
                val -> {
                    int pct = clampInt((int) Math.round(val / 5.0) * 5, 0, 50);
                    String valStr = pct > 0 ? ("+" + pct + "%") : Component.translatable("screen.asyncwarp.off").getString();
                    if (cfg.hasSeparateShaderOverscan()) {
                        String key = isEditingShaderOverscan()
                                ? "screen.asyncwarp.opt.overscan_shader"
                                : "screen.asyncwarp.opt.overscan_noshader";
                        return Component.translatable(key, valStr);
                    }
                    return Component.translatable("screen.asyncwarp.opt.overscan", valStr);
                },
                val -> {
                    int pct = clampInt((int) Math.round(val / 5.0) * 5, 0, 50);
                    scheduleHeavyOverscan(pct);
                },
                this::flushHeavyPending
        );
        overscanRow.addWidget(overscanSlider, 0);
        overscanRow.setRefresher(() -> overscanSlider.syncFromSourceIfIdle(this.activeSlider));
        this.contentRows.add(overscanRow);
        y += overscanRow.height;

        // 2. 3D Render Scale slider (50..100, step 1) + compact world target subtitle
        ContentRow scaleRow = new ContentRow(y, 36, null,
                Component.translatable("screen.asyncwarp.desc.render_scale"),
                this::buildWorldTargetSubtitle, false);
        VanillaSlider scaleSlider = new VanillaSlider(
                x, 0, w, 20,
                50.0, 100.0, 1.0,
                () -> (double) getEffectiveRenderScalePreview(),
                val -> {
                    int pct = clampInt((int) Math.round(val), 50, 100);
                    return Component.translatable("screen.asyncwarp.opt.render_scale", pct);
                },
                val -> scheduleHeavyRenderScale(clampInt((int) Math.round(val), 50, 100)),
                this::flushHeavyPending
        );
        scaleRow.addWidget(scaleSlider, 0);
        scaleRow.setRefresher(() -> scaleSlider.syncFromSourceIfIdle(this.activeSlider));
        this.contentRows.add(scaleRow);
        y += scaleRow.height;

        // 3. World-Only Camera Motion Blur slider (0..100%, step 5%) — instant live apply, zero VRAM rebuild
        ContentRow blurRow = new ContentRow(y, 25, null,
                Component.translatable("screen.asyncwarp.desc.motion_blur"),
                null, false);
        VanillaSlider blurSlider = new VanillaSlider(
                x, 0, w, 20,
                0.0, 1.0, 0.05,
                () -> (double) cfg.getMotionBlurStrength(),
                val -> {
                    int pct = clampInt((int) Math.round(val * 20.0) * 5, 0, 100);
                    String valStr = pct > 0 ? (pct + "%") : Component.translatable("screen.asyncwarp.off").getString();
                    return Component.translatable("screen.asyncwarp.opt.motion_blur", valStr);
                },
                val -> {
                    int pct = clampInt((int) Math.round(val * 20.0) * 5, 0, 100);
                    cfg.setMotionBlurStrength(pct / 100.0f);
                    scheduleDebouncedSave();
                },
                this::flushPendingSave
        );
        blurRow.addWidget(blurSlider, 0);
        blurRow.setRefresher(() -> {
            blurSlider.active = cfg.isSeparateHandHud();
            blurSlider.syncFromSourceIfIdle(this.activeSlider);
        });
        this.contentRows.add(blurRow);
        y += blurRow.height;

        // 4. Auto-Benchmark & Recommendation Wizard button
        Component benchDesc = (this.inWorld && AsyncWarpController.get().isInitialized())
                ? Component.translatable("screen.asyncwarp.desc.benchmark")
                : Component.translatable("screen.asyncwarp.desc.benchmark_need_world");
        ContentRow benchRow = new ContentRow(y + 4, 24, null, benchDesc, null, false);
        Button benchBtn = Button.builder(
                Component.translatable("screen.asyncwarp.btn.benchmark"),
                b -> {
                    flushHeavyPending();
                    flushPendingSave();
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new AsyncWarpBenchmarkScreen(this));
                    }
                }
        ).bounds(x, 0, w, 20).build();
        benchRow.addWidget(benchBtn, 0);
        benchRow.setRefresher(() -> benchBtn.active = this.inWorld && AsyncWarpController.get().isInitialized());
        this.contentRows.add(benchRow);
        y += benchRow.height + 4;

        return y;
    }

    // =========================================================================
    // Advanced View Content (Single scrollable page, 3 grouped sections)
    // =========================================================================

    private int buildAdvancedContent(int x, int y, int w) {
        // --- Section 1: Core & Upscaling ---
        y = addSectionHeaderRow(x, y, w, "screen.asyncwarp.section.core", 0);

        // 1. Reprojection Mode segmented buttons
        ContentRow modeRow = new ContentRow(y, 38,
                Component.translatable("screen.asyncwarp.label.reprojection_mode"),
                Component.translatable("screen.asyncwarp.desc.reprojection_mode"),
                null, false);
        int segGap = 2;
        int segW = (w - segGap * 2) / 3;
        Button btn6 = Button.builder(Component.empty(), b -> {
            cfg.setReprojectionMode(ReprojectionMode.DOF_6);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x, 0, segW, 20).build();
        Button btn3 = Button.builder(Component.empty(), b -> {
            cfg.setReprojectionMode(ReprojectionMode.DOF_3);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x + segW + segGap, 0, segW, 20).build();
        Button btn1 = Button.builder(Component.empty(), b -> {
            cfg.setReprojectionMode(ReprojectionMode.OFF_PASSTHROUGH);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x + (segW + segGap) * 2, 0, w - (segW + segGap) * 2, 20).build();
        modeRow.addWidget(btn6, 12);
        modeRow.addWidget(btn3, 12);
        modeRow.addWidget(btn1, 12);
        modeRow.setRefresher(() -> {
            ReprojectionMode m = cfg.getReprojectionMode();
            btn6.setMessage(segmentLabel("6DoF", m == ReprojectionMode.DOF_6, "§a"));
            btn3.setMessage(segmentLabel("3DoF", m == ReprojectionMode.DOF_3, "§b"));
            btn1.setMessage(modeButtonLabel("screen.asyncwarp.reproj.passthrough", m == ReprojectionMode.OFF_PASSTHROUGH, "§e"));
        });
        this.contentRows.add(modeRow);
        y += modeRow.height;

        // 2. Separate Hand & HUD toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.separate_hand_hud",
                "screen.asyncwarp.desc.separate_hand_hud",
                cfg::isSeparateHandHud,
                val -> {
                    cfg.setSeparateHandHud(val);
                    saveNow();
                    rebuildContentPreservingScroll();
                },
                () -> true,
                null);

        // 3. History Backfill toggle (enabled only when 6DoF && separateHandHud)
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.history_backfill",
                "screen.asyncwarp.desc.history_backfill",
                cfg::isHistoryBackfill,
                val -> {
                    cfg.setHistoryBackfill(val);
                    saveNow();
                    refreshAllStates();
                },
                () -> cfg.isSeparateHandHud() && cfg.getReprojectionMode() == ReprojectionMode.DOF_6,
                () -> (!cfg.isSeparateHandHud() || cfg.getReprojectionMode() != ReprojectionMode.DOF_6)
                        ? Component.translatable("screen.asyncwarp.hint.requires_6dof")
                        : null);

        // 4. Push-Pull Hole Fill toggle (enabled only when 6DoF && separateHandHud)
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.push_pull",
                "screen.asyncwarp.desc.push_pull",
                cfg::isPushPullHoleFill,
                val -> {
                    cfg.setPushPullHoleFill(val);
                    saveNow();
                    refreshAllStates();
                },
                () -> cfg.isSeparateHandHud() && cfg.getReprojectionMode() == ReprojectionMode.DOF_6,
                () -> (!cfg.isSeparateHandHud() || cfg.getReprojectionMode() != ReprojectionMode.DOF_6)
                        ? Component.translatable("screen.asyncwarp.hint.requires_6dof")
                        : null);

        // 5. Upscale Mode segmented buttons
        Supplier<Component> upSub = () -> !cfg.isSeparateHandHud()
                ? Component.translatable("screen.asyncwarp.hint.requires_separate_hud")
                : null;
        int upRowH = (upSub.get() != null) ? 48 : 38;
        ContentRow upRow = new ContentRow(y, upRowH,
                Component.translatable("screen.asyncwarp.label.upscale_mode"),
                Component.translatable("screen.asyncwarp.desc.upscale_mode"),
                upSub, false);
        Button uEasu = Button.builder(Component.empty(), b -> {
            cfg.setUpscaleMode(UpscaleMode.DG_EASU);
            saveNow();
            refreshAllStates();
        }).bounds(x, 0, segW, 20).build();
        Button uLanc = Button.builder(Component.empty(), b -> {
            cfg.setUpscaleMode(UpscaleMode.DG_LANCZOS);
            saveNow();
            refreshAllStates();
        }).bounds(x + segW + segGap, 0, segW, 20).build();
        Button uBil = Button.builder(Component.empty(), b -> {
            cfg.setUpscaleMode(UpscaleMode.BILINEAR);
            saveNow();
            refreshAllStates();
        }).bounds(x + (segW + segGap) * 2, 0, w - (segW + segGap) * 2, 20).build();
        upRow.addWidget(uEasu, 12);
        upRow.addWidget(uLanc, 12);
        upRow.addWidget(uBil, 12);
        upRow.setRefresher(() -> {
            boolean en = cfg.isSeparateHandHud();
            UpscaleMode um = cfg.getUpscaleMode();
            uEasu.active = en;
            uLanc.active = en;
            uBil.active = en;
            uEasu.setMessage(segmentLabel("DG-EASU", um == UpscaleMode.DG_EASU, "§b"));
            uLanc.setMessage(segmentLabel("DG-Lanczos", um == UpscaleMode.DG_LANCZOS, "§b"));
            uBil.setMessage(segmentLabel("Bilinear", um == UpscaleMode.BILINEAR, "§e"));
        });
        this.contentRows.add(upRow);
        y += upRow.height;

        // 6. Apply Scale Only With Shaders toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.scale_shaders_only",
                "screen.asyncwarp.desc.scale_shaders_only",
                cfg::isApplyScaleOnlyWithShaders,
                val -> {
                    cfg.setApplyScaleOnlyWithShaders(val);
                    saveNow();
                    rebuildContentPreservingScroll();
                },
                () -> true,
                null);

        // 6b. Separate Shader Overscan toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.separate_shader_overscan",
                "screen.asyncwarp.desc.separate_shader_overscan",
                cfg::hasSeparateShaderOverscan,
                val -> {
                    cfg.setShaderOverscanPercent(val ? cfg.getOverscanPercent() : -1);
                    saveNow();
                    rebuildContentPreservingScroll();
                },
                () -> true,
                null);

        // 7. RCAS Sharpness slider (0.00..1.00, step 0.05) — instant live apply
        Supplier<Component> sharpSub = this::buildSharpnessHint;
        int sharpRowH = (sharpSub.get() != null) ? 34 : 24;
        ContentRow sharpRow = new ContentRow(y, sharpRowH, null,
                Component.translatable("screen.asyncwarp.desc.sharpness"),
                sharpSub, false);
        VanillaSlider sharpSlider = new VanillaSlider(
                x, 0, w, 20,
                0.0, 1.0, 0.05,
                () -> (double) cfg.getUpscaleSharpness(),
                val -> Component.translatable("screen.asyncwarp.opt.sharpness", Math.round(val * 100.0)),
                val -> {
                    cfg.setUpscaleSharpness((float) val);
                    scheduleDebouncedSave();
                },
                this::flushPendingSave
        );
        sharpRow.addWidget(sharpSlider, 0);
        sharpRow.setRefresher(() -> {
            sharpSlider.active = isSharpnessEffective();
            sharpSlider.syncFromSourceIfIdle(this.activeSlider);
        });
        this.contentRows.add(sharpRow);
        y += sharpRow.height;

        // 8. Sharpen At Native 100% toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.sharpen_native",
                "screen.asyncwarp.desc.sharpen_native",
                cfg::isSharpenAtNative,
                val -> {
                    cfg.setSharpenAtNative(val);
                    saveNow();
                    rebuildContentPreservingScroll();
                },
                cfg::isSeparateHandHud,
                () -> !cfg.isSeparateHandHud()
                        ? Component.translatable("screen.asyncwarp.hint.requires_separate_hud")
                        : null);

        // --- Section 2: Output & Pacing ---
        y = addSectionHeaderRow(x, y, w, "screen.asyncwarp.section.pacing", 6);

        // 9. Target Warp FPS Mode (2x2 grid)
        ContentRow pacingModeRow = new ContentRow(y, 68,
                Component.translatable("screen.asyncwarp.label.warp_pacing"),
                Component.translatable("screen.asyncwarp.desc.warp_pacing"),
                this::buildPacingSubtitle, false);
        int gap = 3;
        int colW = (w - gap) / 2;
        Button bAuto = Button.builder(Component.empty(), b -> {
            this.pendingCustomWarpFps = null;
            this.pendingHeavyCommitAtMs = 0L;
            cfg.setTargetWarpFps(AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x, 0, colW, 20).build();
        Button b1to1 = Button.builder(Component.empty(), b -> {
            this.pendingCustomWarpFps = null;
            this.pendingHeavyCommitAtMs = 0L;
            cfg.setTargetWarpFps(AsyncWarpConfig.TARGET_FPS_1TO1_SYNC);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x + colW + gap, 0, w - colW - gap, 20).build();
        Button bFifo = Button.builder(Component.empty(), b -> {
            this.pendingCustomWarpFps = null;
            this.pendingHeavyCommitAtMs = 0L;
            cfg.setTargetWarpFps(AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x, 0, colW, 20).build();
        Button bCustom = Button.builder(Component.empty(), b -> {
            this.pendingCustomWarpFps = null;
            this.pendingHeavyCommitAtMs = 0L;
            int target = Math.max(30, Math.min(1000, this.lastCustomWarpFps));
            cfg.setTargetWarpFps(target);
            saveNow();
            rebuildContentPreservingScroll();
        }).bounds(x + colW + gap, 0, w - colW - gap, 20).build();
        pacingModeRow.addWidget(bAuto, 12);
        pacingModeRow.addWidget(b1to1, 12);
        pacingModeRow.addWidget(bFifo, 35);
        pacingModeRow.addWidget(bCustom, 35);
        pacingModeRow.setRefresher(() -> {
            int t = getEffectiveTargetWarpFpsPreview();
            bAuto.setMessage(modeButtonLabel("screen.asyncwarp.pacing.auto",
                    t == AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR, "§a"));
            b1to1.setMessage(modeButtonLabel("screen.asyncwarp.pacing.1to1",
                    t == AsyncWarpConfig.TARGET_FPS_1TO1_SYNC, "§b"));
            bFifo.setMessage(modeButtonLabel("screen.asyncwarp.pacing.fifo",
                    t == AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC, "§b"));
            bCustom.setMessage(modeButtonLabel("screen.asyncwarp.pacing.custom",
                    t > 0, "§e"));
        });
        this.contentRows.add(pacingModeRow);
        y += pacingModeRow.height;

        // 10. Custom Warp FPS slider (30..1000, step 5) + 5 preset buttons
        ContentRow customRow = new ContentRow(y, 46, null,
                Component.translatable("screen.asyncwarp.desc.custom_warp_fps"),
                null, false);
        VanillaSlider customSlider = new VanillaSlider(
                x, 0, w, 20,
                30.0, 1000.0, 5.0,
                () -> (double) this.lastCustomWarpFps,
                val -> Component.translatable("screen.asyncwarp.opt.custom_warp_fps",
                        clampInt((int) Math.round(val / 5.0) * 5, 30, 1000)),
                val -> {
                    int fps = clampInt((int) Math.round(val / 5.0) * 5, 30, 1000);
                    this.lastCustomWarpFps = fps;
                    scheduleHeavyCustomFps(fps);
                },
                this::flushHeavyPending
        );
        customRow.addWidget(customSlider, 0);

        int pGap = 2;
        int pCount = CUSTOM_FPS_PRESETS.length;
        int pW = (w - pGap * (pCount - 1)) / pCount;
        Button[] fpsBtns = new Button[pCount];
        for (int i = 0; i < pCount; i++) {
            final int fps = CUSTOM_FPS_PRESETS[i];
            int bx = x + i * (pW + pGap);
            int bw = (i == pCount - 1) ? (x + w - bx) : pW;
            fpsBtns[i] = Button.builder(Component.empty(), b -> {
                this.lastCustomWarpFps = fps;
                this.pendingCustomWarpFps = null;
                this.pendingHeavyCommitAtMs = 0L;
                cfg.setTargetWarpFps(fps);
                saveNow();
                refreshAllStates();
            }).bounds(bx, 0, bw, 18).build();
            customRow.addWidget(fpsBtns[i], 23);
        }
        customRow.setRefresher(() -> {
            int t = getEffectiveTargetWarpFpsPreview();
            boolean customActive = t > 0;
            customSlider.active = customActive;
            customSlider.syncFromSourceIfIdle(this.activeSlider);
            for (int i = 0; i < pCount; i++) {
                fpsBtns[i].active = customActive;
                boolean sel = customActive && t == CUSTOM_FPS_PRESETS[i];
                fpsBtns[i].setMessage(Component.literal((sel ? "§e" : "") + CUSTOM_FPS_PRESETS[i]));
            }
        });
        this.contentRows.add(customRow);
        y += customRow.height;

        // 11. Late-Latch Lead Time slider (0.0..5.0ms, step 0.1) — FIFO VSync only
        Supplier<Component> leadSub = () -> getEffectiveTargetWarpFpsPreview() != AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC
                ? Component.translatable("screen.asyncwarp.hint.requires_fifo")
                : null;
        int leadRowH = (leadSub.get() != null) ? 34 : 24;
        ContentRow leadRow = new ContentRow(y, leadRowH, null,
                Component.translatable("screen.asyncwarp.desc.late_latch_lead"),
                leadSub, false);
        VanillaSlider leadSlider = new VanillaSlider(
                x, 0, w, 20,
                0.0, 5.0, 0.1,
                cfg::getLateLatchLeadMs,
                val -> Component.translatable("screen.asyncwarp.opt.late_latch_lead",
                        String.format(Locale.ROOT, "%.1f", val)),
                val -> {
                    cfg.setLateLatchLeadMs(Math.round(val * 10.0) / 10.0);
                    scheduleDebouncedSave();
                },
                this::flushPendingSave
        );
        leadRow.addWidget(leadSlider, 0);
        leadRow.setRefresher(() -> {
            leadSlider.active = (getEffectiveTargetWarpFpsPreview() == AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC);
            leadSlider.syncFromSourceIfIdle(this.activeSlider);
        });
        this.contentRows.add(leadRow);
        y += leadRow.height;

        // 12. World Pre-Warp Align toggle — disabled in 1:1 Low-Latency mode
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.world_pre_warp_align",
                "screen.asyncwarp.desc.world_pre_warp_align",
                cfg::isWorldPreWarpAlign,
                val -> {
                    cfg.setWorldPreWarpAlign(val);
                    saveNow();
                    refreshAllStates();
                },
                () -> getEffectiveTargetWarpFpsPreview() != AsyncWarpConfig.TARGET_FPS_1TO1_SYNC,
                () -> getEffectiveTargetWarpFpsPreview() == AsyncWarpConfig.TARGET_FPS_1TO1_SYNC
                        ? Component.translatable("screen.asyncwarp.hint.disabled_in_1to1")
                        : null);

        // --- Section 3: Debug ---
        y = addSectionHeaderRow(x, y, w, "screen.asyncwarp.section.debug", 6);

        // 13. Standalone Telemetry HUD toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.show_telemetry_hud",
                "screen.asyncwarp.desc.show_telemetry_hud",
                cfg::isShowTelemetryHud,
                val -> {
                    cfg.setShowTelemetryHud(val);
                    saveNow();
                    refreshAllStates();
                },
                () -> true,
                null);

        // 14. Artificial World FPS Cap slider (0..240) + 5 preset buttons
        ContentRow capRow = new ContentRow(y, 46, null,
                Component.translatable("screen.asyncwarp.desc.world_fps_cap"),
                null, false);
        VanillaSlider capSlider = new VanillaSlider(
                x, 0, w, 20,
                0.0, 240.0, 1.0,
                () -> (double) cfg.getArtificialWorldFpsCap(),
                val -> {
                    int fps = clampInt((int) Math.round(val), 0, 240);
                    return Component.translatable("screen.asyncwarp.opt.world_fps_cap",
                            fps == 0 ? Component.translatable("screen.asyncwarp.off").getString() : (fps + " FPS"));
                },
                val -> {
                    cfg.setArtificialWorldFpsCap(clampInt((int) Math.round(val), 0, 240));
                    scheduleDebouncedSave();
                },
                this::flushPendingSave
        );
        capRow.addWidget(capSlider, 0);

        int cCount = WORLD_CAP_PRESETS.length;
        int cW = (w - pGap * (cCount - 1)) / cCount;
        Button[] capBtns = new Button[cCount];
        for (int i = 0; i < cCount; i++) {
            final int fps = WORLD_CAP_PRESETS[i];
            int bx = x + i * (cW + pGap);
            int bw = (i == cCount - 1) ? (x + w - bx) : cW;
            capBtns[i] = Button.builder(Component.empty(), b -> {
                cfg.setArtificialWorldFpsCap(fps);
                saveNow();
                refreshAllStates();
            }).bounds(bx, 0, bw, 18).build();
            capRow.addWidget(capBtns[i], 23);
        }
        capRow.setRefresher(() -> {
            capSlider.syncFromSourceIfIdle(this.activeSlider);
            int cur = cfg.getArtificialWorldFpsCap();
            for (int i = 0; i < cCount; i++) {
                boolean sel = (WORLD_CAP_PRESETS[i] == cur);
                String text = WORLD_CAP_PRESETS[i] == 0
                        ? Component.translatable("screen.asyncwarp.off").getString()
                        : String.valueOf(WORLD_CAP_PRESETS[i]);
                capBtns[i].setMessage(Component.literal((sel ? "§e" : "") + text));
            }
        });
        this.contentRows.add(capRow);
        y += capRow.height;

        // 15. Shader Hot-Reload toggle
        y = addToggleRow(x, y, w,
                "screen.asyncwarp.opt.shader_hot_reload",
                "screen.asyncwarp.desc.shader_hot_reload",
                cfg::isShaderHotReload,
                val -> {
                    cfg.setShaderHotReload(val);
                    saveNow();
                    refreshAllStates();
                },
                () -> true,
                null);

        // 16. Open Config Folder button
        ContentRow openRow = new ContentRow(y + 2, 26, null,
                Component.translatable("screen.asyncwarp.desc.open_config_dir"),
                null, false);
        Button openDirBtn = Button.builder(
                Component.translatable("screen.asyncwarp.btn.open_config_dir"),
                b -> openConfigFolder()
        ).bounds(x, 0, w, 20).build();
        openRow.addWidget(openDirBtn, 0);
        this.contentRows.add(openRow);
        y += openRow.height + 2;

        return y;
    }

    private int addSectionHeaderRow(int x, int y, int w, String titleKey, int topGap) {
        y += topGap;
        ContentRow row = new ContentRow(y, 18, Component.translatable(titleKey), null, null, true);
        this.contentRows.add(row);
        return y + row.height;
    }

    private int addToggleRow(
            int x, int y, int w,
            String labelKey,
            String descKey,
            Supplier<Boolean> getter,
            Consumer<Boolean> setter,
            Supplier<Boolean> activeCheck,
            Supplier<Component> subtitleSupplier) {
        boolean hasSub = subtitleSupplier != null && subtitleSupplier.get() != null;
        int h = hasSub ? 34 : 24;
        ContentRow row = new ContentRow(y, h, null, Component.translatable(descKey), subtitleSupplier, false);
        Button btn = Button.builder(Component.empty(), b -> {
            setter.accept(!Boolean.TRUE.equals(getter.get()));
        }).bounds(x, 0, w, 20).build();
        row.addWidget(btn, 0);
        row.setRefresher(() -> {
            btn.active = Boolean.TRUE.equals(activeCheck.get());
            boolean on = Boolean.TRUE.equals(getter.get());
            Component state = on
                    ? Component.translatable("screen.asyncwarp.on_colored")
                    : Component.translatable("screen.asyncwarp.off_colored");
            btn.setMessage(Component.translatable(labelKey).append(": ").append(state));
        });
        this.contentRows.add(row);
        return y + row.height;
    }

    // =========================================================================
    // Rendering (Pure Vanilla MC 1.21.1)
    // =========================================================================

    @Override
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        if (!this.inWorld) {
            this.renderPanorama(gg, partialTick);
            this.renderBlurredBackground(partialTick);
            this.renderMenuBackground(gg);
        }
        // In-world: intentionally skip super.renderBackground() so the 3D world on the right stays razor-sharp!
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(gg, mouseX, mouseY, partialTick);

        int bgMouseX = this.confirmingAdvanced ? -1000 : mouseX;
        int bgMouseY = this.confirmingAdvanced ? -1000 : mouseY;

        ResourceLocation menuTex = this.inWorld ? INWORLD_MENU_BACKGROUND : Screen.MENU_BACKGROUND;
        ResourceLocation listTex = this.inWorld ? INWORLD_MENU_LIST_BACKGROUND : MENU_LIST_BACKGROUND;
        ResourceLocation headerSep = this.inWorld ? Screen.INWORLD_HEADER_SEPARATOR : Screen.HEADER_SEPARATOR;
        ResourceLocation footerSep = this.inWorld ? Screen.INWORLD_FOOTER_SEPARATOR : Screen.FOOTER_SEPARATOR;

        // 1. Panel textures (header, content, footer)
        Screen.renderMenuBackgroundTexture(gg, menuTex, this.panelX, this.panelY, 0.0F, 0.0F, this.panelW, this.headerH);
        Screen.renderMenuBackgroundTexture(gg, listTex, this.panelX, this.contentTop, 0.0F, 0.0F, this.panelW, this.contentBottom - this.contentTop);
        Screen.renderMenuBackgroundTexture(gg, menuTex, this.panelX, this.contentBottom, 0.0F, 0.0F, this.panelW, this.panelY + this.panelH - this.contentBottom);

        // Subtle darkening inside panel for crisp readability over bright sky/snow
        gg.fill(this.panelX, this.panelY, this.panelX + this.panelW, this.panelY + this.panelH, this.inWorld ? 0x38000000 : 0x20000000);

        // 2. Classic vanilla 1px outer shadow + stone-gray border
        gg.renderOutline(this.panelX - 1, this.panelY - 1, this.panelW + 2, this.panelH + 2, COL_OUTER_SHADOW);
        gg.renderOutline(this.panelX, this.panelY, this.panelW, this.panelH, COL_BORDER);

        // 3. Full-width header & footer separators
        RenderSystem.enableBlend();
        gg.blit(headerSep, this.panelX + 1, this.contentTop - 2, 0.0F, 0.0F, this.panelW - 2, 2, 32, 2);
        gg.blit(footerSep, this.panelX + 1, this.contentBottom, 0.0F, 0.0F, this.panelW - 2, 2, 32, 2);
        RenderSystem.disableBlend();

        // 4. Header title & live telemetry summary line
        renderHeaderText(gg);

        // 5. Render persistent header/footer widgets
        super.render(gg, bgMouseX, bgMouseY, partialTick);

        // 6. Scrollable content rows inside scissor viewport
        Component hoveredDesc = null;
        gg.enableScissor(this.panelX + 1, this.contentTop, this.panelX + this.panelW - 1, this.contentBottom);
        boolean mouseInViewport = !this.confirmingAdvanced
                && mouseX >= this.panelX + 1 && mouseX < this.panelX + this.panelW - 1
                && mouseY >= this.contentTop && mouseY < this.contentBottom;
        for (ContentRow row : this.contentRows) {
            int rowY = this.contentTop + row.baseY - (int) Math.round(this.scrollAmount);
            if (rowY + row.height < this.contentTop || rowY > this.contentBottom) {
                continue;
            }
            if (row.sectionHeader) {
                if (row.label != null) {
                    gg.drawString(this.font, row.label, this.contentInnerX, rowY + 3, COL_YELLOW, true);
                    int textEnd = this.contentInnerX + this.font.width(row.label) + 6;
                    int lineEnd = this.contentInnerX + this.contentInnerW;
                    if (textEnd < lineEnd) {
                        gg.fill(textEnd, rowY + 7, lineEnd, rowY + 8, COL_DIVIDER);
                    }
                } else {
                    gg.fill(this.contentInnerX, rowY + 7, this.contentInnerX + this.contentInnerW, rowY + 8, COL_DIVIDER);
                }
                continue;
            }
            if (row.label != null) {
                gg.drawString(this.font, row.label, this.contentInnerX, rowY + 1, COL_TEXT, true);
            }
            for (AbstractWidget widget : row.widgets) {
                int drawMouseX = mouseInViewport ? mouseX : -1000;
                int drawMouseY = mouseInViewport ? mouseY : -1000;
                widget.render(gg, drawMouseX, drawMouseY, partialTick);
                if (mouseInViewport && widget.isMouseOver(mouseX, mouseY) && row.description != null) {
                    hoveredDesc = row.description;
                }
            }
            if (row.subtitleSupplier != null) {
                Component sub = row.subtitleSupplier.get();
                if (sub != null) {
                    int subY = rowY + row.height - 11;
                    String trimmed = this.font.plainSubstrByWidth(sub.getString(), this.contentInnerW);
                    gg.drawString(this.font, trimmed, this.contentInnerX, subY, COL_GRAY, true);
                }
            }
        }
        gg.disableScissor();

        // 7. Vanilla scrollbar
        int maxScroll = getMaxScroll();
        if (maxScroll > 0) {
            int trackH = this.contentBottom - this.contentTop;
            int thumbH = Mth.clamp((int) ((float) (trackH * trackH) / (float) this.totalContentHeight), 24, trackH);
            int thumbY = this.contentTop + (int) Math.round((this.scrollAmount / (double) maxScroll) * (trackH - thumbH));
            gg.blitSprite(SCROLLER_BACKGROUND_SPRITE, this.scrollbarX, this.contentTop, 6, trackH);
            gg.blitSprite(SCROLLER_SPRITE, this.scrollbarX, thumbY, 6, thumbH);
        }

        // 8. Transient release-to-apply badge (only shown while dragging heavy sliders)
        if (hasPendingHeavyCommit()) {
            gg.flush();
            gg.pose().pushPose();
            gg.pose().translate(0.0F, 0.0F, 100.0F);
            Component pendingLabel = Component.translatable("screen.asyncwarp.status.release_to_apply");
            int badgeW = this.font.width(pendingLabel) + 8;
            int badgeX = this.panelX + this.panelW - badgeW - 8;
            int badgeY = this.contentBottom - 13;
            gg.fill(badgeX, badgeY, badgeX + badgeW, badgeY + 11, 0xE8121212);
            gg.renderOutline(badgeX, badgeY, badgeW, 11, COL_INSET_BORDER);
            gg.drawString(this.font, pendingLabel, badgeX + 4, badgeY + 2, COL_YELLOW, true);
            gg.flush();
            gg.pose().popPose();
        }

        // 9. Footer description box
        renderFooter(gg, hoveredDesc);

        // 10. Advanced confirmation modal overlay
        if (this.confirmingAdvanced) {
            renderConfirmModal(gg, menuTex, mouseX, mouseY, partialTick);
        }
    }

    private void renderHeaderText(GuiGraphics gg) {
        AsyncWarpController ctrl = AsyncWarpController.get();
        boolean on = cfg.isEnabled() && ctrl.isPresentingActive();
        Component headerTitle = this.inAdvancedView
                ? Component.translatable("screen.asyncwarp.advanced.title")
                : this.title;
        gg.drawString(this.font, headerTitle, this.panelX + 10, this.panelY + 6, COL_WHITE, true);

        String statusLine;
        int statusCol;
        if (!ctrl.isInitialized()) {
            statusLine = ctrl.isInitAttempted()
                    ? Component.translatable("screen.asyncwarp.status.fallback").getString()
                    : Component.translatable("screen.asyncwarp.status.init").getString();
            statusCol = ctrl.isInitAttempted() ? COL_RED : COL_YELLOW;
        } else {
            String gpu = truncate(ctrl.getGpuShortName(), 12);
            double wFps = ctrl.getWorldFps();
            double vFps = on ? ctrl.getWarpFps() : wFps;
            double gpuMs = ctrl.getGpuWarpMs();
            double vram = LatencyTelemetry.get().getVramEstimateMb();
            statusLine = String.format(Locale.ROOT, "%s | %.0f→%.0f FPS | %.2fms | ~%.0fMB",
                    gpu, wFps, vFps, gpuMs, vram);
            statusCol = on ? COL_GRAY : COL_RED;
        }
        int maxStatusW = Math.max(80, this.panelW - 18 - (this.masterToggleBtn != null ? this.masterToggleBtn.getWidth() : 0));
        gg.drawString(this.font, this.font.plainSubstrByWidth(statusLine, maxStatusW),
                this.panelX + 10, this.panelY + 19, statusCol, true);
    }

    private void renderFooter(GuiGraphics gg, Component hoveredDesc) {
        int boxX = this.panelX + 8;
        int boxY = this.contentBottom + 5;
        int boxW = this.panelW - 16;
        int boxH = this.descBoxH;

        gg.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0x80000000);
        gg.renderOutline(boxX, boxY, boxW, boxH, COL_INSET_BORDER);

        Component desc = hoveredDesc != null ? hoveredDesc
                : (this.focusedDescription != null ? this.focusedDescription
                : Component.translatable("screen.asyncwarp.desc.default"));
        List<FormattedCharSequence> lines = this.font.split(desc, Math.max(40, boxW - 8));
        int maxLines = Math.max(1, (boxH - 4) / 9);
        int textY = boxY + 3;
        for (int i = 0; i < Math.min(maxLines, lines.size()); i++) {
            gg.drawString(this.font, lines.get(i), boxX + 4, textY + i * 9, COL_TEXT, true);
        }
    }

    private void renderConfirmModal(GuiGraphics gg, ResourceLocation menuTex, int mouseX, int mouseY, float partialTick) {
        // Flush deferred background text/fills before drawing the modal veil & box on top
        gg.flush();
        gg.pose().pushPose();
        gg.pose().translate(0.0F, 0.0F, 300.0F);

        gg.fill(0, 0, this.width, this.height, 0xB8000000);
        gg.flush();

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        gg.fill(this.modalX, this.modalY, this.modalX + this.modalW, this.modalY + this.modalH, 0xF4121212);
        gg.flush();
        Screen.renderMenuBackgroundTexture(gg, menuTex, this.modalX, this.modalY, 0.0F, 0.0F, this.modalW, this.modalH);
        gg.fill(this.modalX, this.modalY, this.modalX + this.modalW, this.modalY + this.modalH, 0x60000000);
        gg.renderOutline(this.modalX - 1, this.modalY - 1, this.modalW + 2, this.modalH + 2, COL_OUTER_SHADOW);
        gg.renderOutline(this.modalX, this.modalY, this.modalW, this.modalH, COL_BORDER);
        gg.flush();

        gg.pose().translate(0.0F, 0.0F, 10.0F);
        Component modalTitle = Component.translatable("screen.asyncwarp.confirm.title");
        gg.drawCenteredString(this.font, modalTitle, this.modalX + this.modalW / 2, this.modalY + 10, COL_YELLOW);

        int textY = this.modalY + 26;
        for (int i = 0; i < this.modalBodyLines.size(); i++) {
            gg.drawString(this.font, this.modalBodyLines.get(i), this.modalX + 12, textY + i * 10, COL_WHITE, true);
        }

        if (this.confirmEnterBtn != null) {
            this.confirmEnterBtn.render(gg, mouseX, mouseY, partialTick);
        }
        if (this.confirmCancelBtn != null) {
            this.confirmCancelBtn.render(gg, mouseX, mouseY, partialTick);
        }

        gg.flush();
        gg.pose().popPose();
    }

    // =========================================================================
    // Input Routing (Modal / Header & Footer / Scissored Scrollable Content)
    // =========================================================================

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.confirmingAdvanced) {
            if (this.confirmEnterBtn != null && this.confirmEnterBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            if (this.confirmCancelBtn != null && this.confirmCancelBtn.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            return true;
        }
        if (super.mouseClicked(mouseX, mouseY, button)) {
            if (this.focusedContentWidget != null) {
                this.focusedContentWidget.setFocused(false);
                this.focusedContentWidget = null;
            }
            this.focusedDescription = null;
            return true;
        }
        int maxScroll = getMaxScroll();
        if (button == 0 && maxScroll > 0
                && mouseX >= this.scrollbarX - 1 && mouseX <= this.scrollbarX + 7
                && mouseY >= this.contentTop && mouseY < this.contentBottom) {
            this.draggingScrollbar = true;
            updateScrollFromMouseY(mouseY);
            return true;
        }
        if (mouseX >= this.panelX + 1 && mouseX < this.panelX + this.panelW - 1
                && mouseY >= this.contentTop && mouseY < this.contentBottom) {
            for (ContentRow row : this.contentRows) {
                if (row.sectionHeader) continue;
                for (AbstractWidget w : row.widgets) {
                    if (w.mouseClicked(mouseX, mouseY, button)) {
                        if (this.contentRows.contains(row)) {
                            if (this.focusedContentWidget != null && this.focusedContentWidget != w) {
                                this.focusedContentWidget.setFocused(false);
                            }
                            this.focusedContentWidget = w;
                            w.setFocused(true);
                            this.draggedContentWidget = w;
                            if (row.description != null) {
                                this.focusedDescription = row.description;
                            }
                            if (w instanceof AbstractSliderButton s) {
                                this.activeSlider = s;
                            }
                        } else if (row.description != null) {
                            this.focusedDescription = row.description;
                        }
                        return true;
                    }
                }
            }
        }
        if (this.focusedContentWidget != null) {
            this.focusedContentWidget.setFocused(false);
            this.focusedContentWidget = null;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (this.confirmingAdvanced) {
            return true;
        }
        if (this.draggingScrollbar) {
            updateScrollFromMouseY(mouseY);
            return true;
        }
        if (this.draggedContentWidget != null) {
            return this.draggedContentWidget.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (this.confirmingAdvanced) {
            return true;
        }
        boolean handled = false;
        if (this.draggingScrollbar) {
            this.draggingScrollbar = false;
            handled = true;
        }
        if (this.draggedContentWidget != null) {
            handled = this.draggedContentWidget.mouseReleased(mouseX, mouseY, button) || handled;
            this.draggedContentWidget = null;
            this.activeSlider = null;
            flushHeavyPending();
            flushPendingSave();
            refreshAllStates();
        }
        return super.mouseReleased(mouseX, mouseY, button) || handled;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (this.confirmingAdvanced) {
            return true;
        }
        if (getMaxScroll() > 0
                && mouseX >= this.panelX && mouseX <= this.panelX + this.panelW
                && mouseY >= this.contentTop && mouseY <= this.contentBottom) {
            this.scrollAmount = Mth.clamp(this.scrollAmount - scrollY * 18.0, 0.0, getMaxScroll());
            updateContentWidgetPositions();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (AsyncWarpClient.matchesOpenSettingsKey(keyCode, scanCode)) {
            onClose();
            return true;
        }
        if (this.confirmingAdvanced) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                this.confirmingAdvanced = false;
            }
            return true;
        }
        if (this.focusedContentWidget != null && this.focusedContentWidget.keyPressed(keyCode, scanCode, modifiers)) {
            refreshAllStates();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void tick() {
        super.tick();
        long now = System.currentTimeMillis();

        if (this.resetConfirmUntilMs > 0L && now >= this.resetConfirmUntilMs) {
            this.resetConfirmUntilMs = 0L;
            if (this.resetBtn != null) {
                this.resetBtn.setMessage(buildResetText());
            }
        }
        if (this.pendingHeavyCommitAtMs > 0L && now >= this.pendingHeavyCommitAtMs && this.activeSlider == null) {
            flushHeavyPending();
        }
        if (this.pendingSaveDirty && now >= this.pendingSaveAtMs && this.activeSlider == null) {
            flushPendingSave();
        }
        long rev = cfg.getConfigRevision();
        if (rev != this.lastSeenRevision && this.activeSlider == null) {
            this.lastSeenRevision = rev;
            int curTarget = cfg.getTargetWarpFps();
            if (curTarget > 0) {
                this.lastCustomWarpFps = Math.max(30, Math.min(1000, curTarget));
            }
            rebuildContentPreservingScroll();
        }
    }

    @Override
    public void onClose() {
        flushAllAndClose();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    @Override
    public void removed() {
        flushAllAndClose();
        super.removed();
    }

    private void flushAllAndClose() {
        if (this.closedFlushed) return;
        this.closedFlushed = true;
        boolean hadPending = hasPendingHeavyCommit() || this.pendingSaveDirty;
        flushHeavyPending();
        flushPendingSave();
        if (hadPending) {
            cfg.saveAsyncSafe();
        }
        AsyncWarpClient.drainOpenSettingsClicks();
    }

    // =========================================================================
    // Commit & State Helpers
    // =========================================================================

    private void scheduleHeavyOverscan(int pct) {
        this.pendingOverscan = pct;
        this.pendingHeavyCommitAtMs = System.currentTimeMillis() + HEAVY_DEBOUNCE_MS;
    }

    private void scheduleHeavyRenderScale(int pct) {
        this.pendingRenderScale = pct;
        this.pendingHeavyCommitAtMs = System.currentTimeMillis() + HEAVY_DEBOUNCE_MS;
    }

    private void scheduleHeavyCustomFps(int fps) {
        this.pendingCustomWarpFps = fps;
        this.pendingHeavyCommitAtMs = System.currentTimeMillis() + HEAVY_DEBOUNCE_MS;
    }

    private boolean hasPendingHeavyCommit() {
        return this.pendingOverscan != null || this.pendingRenderScale != null || this.pendingCustomWarpFps != null;
    }

    private void flushHeavyPending() {
        boolean changed = false;
        if (this.pendingOverscan != null) {
            int val = this.pendingOverscan;
            this.pendingOverscan = null;
            if (isEditingShaderOverscan()) {
                if (val != cfg.getShaderOverscanPercent()) {
                    cfg.setShaderOverscanPercent(val);
                    changed = true;
                }
            } else {
                if (val != cfg.getOverscanPercent()) {
                    cfg.setOverscanPercent(val);
                    changed = true;
                }
            }
        }
        if (this.pendingRenderScale != null) {
            int val = this.pendingRenderScale;
            this.pendingRenderScale = null;
            if (val != cfg.getWorldRenderScalePercent()) {
                cfg.setWorldRenderScalePercent(val);
                changed = true;
            }
        }
        if (this.pendingCustomWarpFps != null) {
            int val = this.pendingCustomWarpFps;
            this.pendingCustomWarpFps = null;
            if (val != cfg.getTargetWarpFps()) {
                cfg.setTargetWarpFps(val);
                changed = true;
            }
        }
        this.pendingHeavyCommitAtMs = 0L;
        if (changed) {
            saveNow();
            refreshAllStates();
        }
    }

    private void scheduleDebouncedSave() {
        this.pendingSaveDirty = true;
        this.pendingSaveAtMs = System.currentTimeMillis() + SAVE_DEBOUNCE_MS;
    }

    private void flushPendingSave() {
        if (!this.pendingSaveDirty) return;
        this.pendingSaveDirty = false;
        this.pendingSaveAtMs = 0L;
        cfg.saveAsyncSafe();
    }

    private void saveNow() {
        this.pendingSaveDirty = false;
        this.pendingSaveAtMs = 0L;
        cfg.saveAsyncSafe();
    }

    private void onResetClicked() {
        long now = System.currentTimeMillis();
        if (now < this.resetConfirmUntilMs) {
            this.resetConfirmUntilMs = 0L;
            this.pendingOverscan = null;
            this.pendingRenderScale = null;
            this.pendingCustomWarpFps = null;
            this.pendingHeavyCommitAtMs = 0L;
            this.pendingSaveDirty = false;
            this.lastCustomWarpFps = 240;
            cfg.resetToDefaults();
            this.lastSeenRevision = cfg.getConfigRevision();
            rebuildContentPreservingScroll();
        } else {
            this.resetConfirmUntilMs = now + RESET_CONFIRM_MS;
            this.resetBtn.setMessage(buildResetText());
        }
    }

    private void openConfigFolder() {
        Path dir = cfg.getConfigDir();
        if (dir == null && this.minecraft != null && this.minecraft.gameDirectory != null) {
            dir = this.minecraft.gameDirectory.toPath().resolve("config").resolve("asyncwarp");
        }
        if (dir == null) return;
        try {
            Files.createDirectories(dir);
            Util.getPlatform().openPath(dir);
        } catch (Throwable t) {
            this.focusedDescription = Component.literal("§c" + t.getMessage());
        }
    }

    private void refreshAllStates() {
        if (this.masterToggleBtn != null) {
            this.masterToggleBtn.setMessage(buildMasterToggleText());
        }
        if (this.resetBtn != null) {
            this.resetBtn.setMessage(buildResetText());
        }
        for (ContentRow row : this.contentRows) {
            if (row.refresher != null) {
                row.refresher.run();
            }
        }
    }

    private boolean isEditingShaderOverscan() {
        return IrisCompat.isShaderPackInUse() && cfg.hasSeparateShaderOverscan();
    }

    private int getEffectiveOverscanPreview() {
        if (this.pendingOverscan != null) {
            return this.pendingOverscan;
        }
        return cfg.getEffectiveOverscanPercent(IrisCompat.isShaderPackInUse());
    }

    private int getEffectiveRenderScalePreview() {
        return this.pendingRenderScale != null ? this.pendingRenderScale : cfg.getWorldRenderScalePercent();
    }

    private int getEffectiveTargetWarpFpsPreview() {
        return this.pendingCustomWarpFps != null ? this.pendingCustomWarpFps : cfg.getTargetWarpFps();
    }

    private boolean isSharpnessEffective() {
        if (!cfg.isSeparateHandHud()) return false;
        boolean shaders = IrisCompat.isShaderPackInUse();
        int effectiveScale = (cfg.isApplyScaleOnlyWithShaders() && !shaders) ? 100 : getEffectiveRenderScalePreview();
        return effectiveScale < 100 || cfg.isSharpenAtNative();
    }

    private Component buildMasterToggleText() {
        Component state = cfg.isEnabled()
                ? Component.translatable("screen.asyncwarp.on_colored")
                : Component.translatable("screen.asyncwarp.off_colored");
        return Component.literal("AsyncWarp: ").append(state);
    }

    private Component buildResetText() {
        return System.currentTimeMillis() < this.resetConfirmUntilMs
                ? Component.translatable("screen.asyncwarp.btn.reset_confirm")
                : Component.translatable("screen.asyncwarp.btn.reset");
    }

    private Component buildWorldTargetSubtitle() {
        int winW = (this.minecraft != null && this.minecraft.getWindow() != null)
                ? this.minecraft.getWindow().getWidth() : 1920;
        int winH = (this.minecraft != null && this.minecraft.getWindow() != null)
                ? this.minecraft.getWindow().getHeight() : 1080;
        boolean shadersActive = IrisCompat.isShaderPackInUse();
        boolean noShaderMode = cfg.isApplyScaleOnlyWithShaders() && !shadersActive;
        int scalePct = noShaderMode ? 100 : getEffectiveRenderScalePreview();
        int[] dims = AsyncWarpController.computeWorldDims(winW, winH, getEffectiveOverscanPreview(), scalePct);
        String key = noShaderMode ? "screen.asyncwarp.sub.world_res_noshader" : "screen.asyncwarp.sub.world_res";
        String base = Component.translatable(key, dims[0], dims[1], winW, winH).getString();
        if (cfg.hasSeparateShaderOverscan()) {
            int otherOs = shadersActive ? cfg.getOverscanPercent() : cfg.getShaderOverscanPercent();
            String otherKey = shadersActive
                    ? "screen.asyncwarp.sub.other_os_noshader"
                    : "screen.asyncwarp.sub.other_os_shader";
            base = base + " · " + Component.translatable(otherKey, otherOs).getString();
        }
        return Component.literal(base);
    }

    private Component buildSharpnessHint() {
        if (!cfg.isSeparateHandHud()) {
            return Component.translatable("screen.asyncwarp.hint.requires_separate_hud");
        }
        if (!isSharpnessEffective()) {
            return Component.translatable("screen.asyncwarp.hint.sharpness_native_off");
        }
        return null;
    }

    private Component buildPacingSubtitle() {
        AsyncWarpController ctrl = AsyncWarpController.get();
        int hz = ctrl.getMonitorRefreshHz();
        String pm = ctrl.getActivePresentModeName();
        return Component.translatable("screen.asyncwarp.sub.pacing", hz, pm);
    }

    private static Component segmentLabel(String text, boolean selected, String colorCode) {
        return Component.literal(selected ? (colorCode + "[" + text + "]") : text);
    }

    private static Component modeButtonLabel(String key, boolean selected, String colorCode) {
        String raw = Component.translatable(key).getString();
        return Component.literal(selected ? (colorCode + "[" + raw + "]") : raw);
    }

    private int getMaxScroll() {
        int viewportH = Math.max(0, this.contentBottom - this.contentTop);
        return Math.max(0, this.totalContentHeight - viewportH);
    }

    private void clampScroll() {
        this.scrollAmount = Mth.clamp(this.scrollAmount, 0.0, getMaxScroll());
    }

    private void updateContentWidgetPositions() {
        int scrollPx = (int) Math.round(this.scrollAmount);
        for (ContentRow row : this.contentRows) {
            int rowY = this.contentTop + row.baseY - scrollPx;
            for (int i = 0; i < row.widgets.size(); i++) {
                row.widgets.get(i).setY(rowY + row.widgetOffsetsY.get(i));
            }
        }
    }

    private void updateScrollFromMouseY(double mouseY) {
        int maxScroll = getMaxScroll();
        if (maxScroll <= 0) return;
        int trackH = this.contentBottom - this.contentTop;
        int thumbH = Mth.clamp((int) ((float) (trackH * trackH) / (float) this.totalContentHeight), 24, trackH);
        int movable = Math.max(1, trackH - thumbH);
        double frac = Mth.clamp((mouseY - this.contentTop - thumbH / 2.0) / movable, 0.0, 1.0);
        this.scrollAmount = frac * maxScroll;
        updateContentWidgetPositions();
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : (s.substring(0, maxLen - 1) + "~");
    }

    // =========================================================================
    // Helper Inner Classes
    // =========================================================================

    private static final class ContentRow {
        final int baseY;
        final int height;
        final Component label;
        final Component description;
        final Supplier<Component> subtitleSupplier;
        final boolean sectionHeader;
        final List<AbstractWidget> widgets = new ArrayList<>();
        final List<Integer> widgetOffsetsY = new ArrayList<>();
        Runnable refresher;

        ContentRow(int baseY, int height, Component label, Component description,
                   Supplier<Component> subtitleSupplier, boolean sectionHeader) {
            this.baseY = baseY;
            this.height = height;
            this.label = label;
            this.description = description;
            this.subtitleSupplier = subtitleSupplier;
            this.sectionHeader = sectionHeader;
        }

        void addWidget(AbstractWidget widget, int offsetY) {
            this.widgets.add(widget);
            this.widgetOffsetsY.add(offsetY);
        }

        void setRefresher(Runnable refresher) {
            this.refresher = refresher;
        }
    }

    private final class VanillaSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final double step;
        private final Supplier<Double> sourceGetter;
        private final DoubleFunction<Component> formatter;
        private final DoubleConsumer onValueChanged;
        private final Runnable onCommit;

        VanillaSlider(
                int x, int y, int width, int height,
                double min, double max, double step,
                Supplier<Double> sourceGetter,
                DoubleFunction<Component> formatter,
                DoubleConsumer onValueChanged,
                Runnable onCommit) {
            super(x, y, width, height, Component.empty(),
                    Mth.clamp((sourceGetter.get() - min) / Math.max(1e-9, max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.step = step;
            this.sourceGetter = sourceGetter;
            this.formatter = formatter;
            this.onValueChanged = onValueChanged;
            this.onCommit = onCommit;
            updateMessage();
        }

        void syncFromSourceIfIdle(AbstractSliderButton currentActive) {
            if (currentActive == this) return;
            double v = Mth.clamp(this.sourceGetter.get(), this.min, this.max);
            this.value = (v - this.min) / Math.max(1e-9, this.max - this.min);
            updateMessage();
        }

        private double snappedValue() {
            double raw = this.min + this.value * (this.max - this.min);
            double snapped = this.step > 0.0
                    ? (Math.round((raw - this.min) / this.step) * this.step + this.min)
                    : raw;
            return Mth.clamp(snapped, this.min, this.max);
        }

        @Override
        protected void updateMessage() {
            this.setMessage(this.formatter.apply(snappedValue()));
        }

        @Override
        protected void applyValue() {
            this.onValueChanged.accept(snappedValue());
            updateMessage();
        }

        @Override
        public void onRelease(double mouseX, double mouseY) {
            super.onRelease(mouseX, mouseY);
            if (this.onCommit != null) {
                this.onCommit.run();
            }
        }

        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            boolean handled = super.keyPressed(keyCode, scanCode, modifiers);
            if (handled && this.onCommit != null) {
                this.onCommit.run();
            }
            return handled;
        }
    }
}
