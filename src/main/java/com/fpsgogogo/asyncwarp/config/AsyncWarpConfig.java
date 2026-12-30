package com.fpsgogogo.asyncwarp.config;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime configuration for AsyncWarp with JSON persistence & 4Hz hot-reload (`config/asyncwarp/config.json`).
 * Mutable volatile fields allow lock-free reads from the 165Hz Vulkan thread
 * and instant updates from the in-game AsyncWarp settings screen.
 */
public final class AsyncWarpConfig {
    private static final Logger LOG = AsyncWarpMod.LOGGER;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public enum ReprojectionMode {
        OFF_PASSTHROUGH,
        DOF_3,
        DOF_6
    }

    public enum UpscaleMode {
        DG_EASU,
        DG_LANCZOS,
        BILINEAR
    }

    /** Special targetWarpFps value: 1:1 world-synced low-latency mode (warps once per new world frame). */
    public static final int TARGET_FPS_1TO1_SYNC = -2;
    /** Special targetWarpFps value: Strict FIFO VSync (+ VK_KHR_present_wait). */
    public static final int TARGET_FPS_FIFO_VSYNC = -1;
    /** Special targetWarpFps value: Auto monitor refresh rate (MAILBOX). */
    public static final int TARGET_FPS_AUTO_MONITOR = 0;

    private static final AsyncWarpConfig INSTANCE = new AsyncWarpConfig();

    /** Master enable switch. */
    private volatile boolean enabled = true;

    /** Active reprojection mode when enabled. */
    private volatile ReprojectionMode reprojectionMode = ReprojectionMode.DOF_6;

    /**
     * Symmetric world overscan percentage (0..50, default 30).
     * 30 means world RT is rendered at 1.30x width and 1.30x height with an exact
     * integer margin on all 4 sides, so stationary center pixels map 1:1 losslessly.
     */
    private volatile int overscanPercent = 30;

    /**
     * Optional dedicated symmetric overscan percentage while an Iris shaderpack is active.
     * -1 means follow {@link #overscanPercent}; 0..50 overrides it exclusively when shaders are ON.
     */
    private volatile int shaderOverscanPercent = -1;

    /**
     * 3D world internal render resolution scale percentage (50..100, default 100).
     * Affects ONLY the 3D world target (and Iris shader G-buffers); 2D HUD, text, and unshaded hand
     * remain at native window resolution.
     */
    private volatile int worldRenderScalePercent = 100;

    /** When true, apply worldRenderScalePercent only when an Iris shaderpack is active. */
    private volatile boolean applyScaleOnlyWithShaders = false;

    /** Real-time Vulkan spatial super-resolution algorithm for downscaled 3D worlds. */
    private volatile UpscaleMode upscaleMode = UpscaleMode.DG_EASU;

    /** World-only RCAS sharpening strength (0.0..1.0, default 0.60). */
    private volatile float upscaleSharpness = 0.60f;

    /** When true, also run world-only RCAS sharpening when render scale is 100%. */
    private volatile boolean sharpenAtNative = false;

    /** World-only camera motion blur strength (0.0 = OFF .. 1.0 = cinematic max, default 0.0). */
    private volatile float motionBlurStrength = 0.0f;

    /** Render first-person hand & 2D HUD into a separate native-res transparent layer. */
    private volatile boolean separateHandHud = true;

    /** Layer 2 hole filling: reproject previous world frame into disocclusion holes. */
    private volatile boolean historyBackfill = true;

    /** Layer 3 hole filling: depth-aware background-biased push-pull pyramid diffusion. */
    private volatile boolean pushPullHoleFill = true;

    /**
     * Target AsyncWarp presentation FPS:
     * -2 = 1:1 World-Synced Low-Latency (no frame multiplication, pure late-latch latency cut).
     * -1 = strict FIFO VSync (+ VK_KHR_present_wait).
     *  0 = Auto monitor refresh rate (MAILBOX paced to monitor Hz).
     *  1..1000 = custom warp presentation rate (MAILBOX / IMMEDIATE paced).
     */
    private volatile int targetWarpFps = TARGET_FPS_AUTO_MONITOR;

    /**
     * Late-latch lead time before next VBlank (milliseconds) when in FIFO+PresentWait mode.
     */
    private volatile double lateLatchLeadMs = 0.0;

    /**
     * Smooth uncapped world refresh-rate ceiling + short Vulkan submit-window yield:
     * caps OpenGL at display/warp refresh rate on light scenes without quantizing <refreshHz gameplay frames.
     */
    private volatile boolean worldPreWarpAlign = true;

    /**
     * Artificial world FPS cap for testing (0=OFF, 1..240).
     * Throttles ONLY world rendering while keeping 20Hz client ticks and GLFW input responsive.
     */
    private volatile int artificialWorldFpsCap = 0;

    /** Render the standalone vanilla-styled latency & Gantt telemetry HUD independently of F3. */
    private volatile boolean showTelemetryHud = false;

    /** Watch disk shader directory and hot-reload compute pipelines on edits. */
    private volatile boolean shaderHotReload = true;

    // JSON persistence & 4Hz hot-reload tracking
    private volatile Path configFile = null;
    private volatile long lastKnownModifiedMs = 0L;
    private volatile boolean hotReloadSuppressed = false;
    private long lastPollNanos = 0L;
    private final AtomicLong configRevision = new AtomicLong(0L);

    private static final int CURRENT_CONFIG_VERSION = 6;

    private static final class ConfigDto {
        int configVersion = 1;
        boolean enabled = true;
        String reprojectionMode = "DOF_6";
        int overscanPercent = 30;
        int shaderOverscanPercent = -1;
        int worldRenderScalePercent = 100;
        boolean applyScaleOnlyWithShaders = false;
        String upscaleMode = "DG_EASU";
        float upscaleSharpness = 0.60f;
        boolean sharpenAtNative = false;
        float motionBlurStrength = 0.0f;
        boolean separateHandHud = true;
        boolean historyBackfill = true;
        boolean pushPullHoleFill = true;
        int targetWarpFps = 0;
        double lateLatchLeadMs = 0.0;
        boolean worldPreWarpAlign = true;
        int artificialWorldFpsCap = 0;
        boolean showTelemetryHud = false;
        boolean shaderHotReload = true;
    }

    private AsyncWarpConfig() {
    }

    public static AsyncWarpConfig get() {
        return INSTANCE;
    }

    /** Initializes JSON config file (`<gameDir>/config/asyncwarp/config.json`) on startup. */
    public synchronized void initConfigFile(Path gameDir) {
        if (gameDir == null) return;
        Path dir = gameDir.resolve("config").resolve("asyncwarp");
        Path file = dir.resolve("config.json");
        this.configFile = file;
        try {
            Files.createDirectories(dir);
            if (Files.exists(file)) {
                loadFromDiskLocked(file, true);
            } else {
                saveToDiskLocked(file);
                LOG.info("[AsyncWarp][Config] Created default config at {}", file.toAbsolutePath());
            }
        } catch (Throwable t) {
            LOG.warn("[AsyncWarp][Config] Failed initializing config file {}", file, t);
        }
    }

    /** Polls `config/asyncwarp/config.json` at 4Hz (every 250ms) and hot-reloads external edits. */
    public void pollHotReload() {
        if (this.hotReloadSuppressed) return;
        Path file = this.configFile;
        if (file == null) return;
        long now = System.nanoTime();
        if (now - lastPollNanos < 250_000_000L) {
            return;
        }
        lastPollNanos = now;
        try {
            if (!Files.exists(file)) return;
            long mod = Files.getLastModifiedTime(file).toMillis();
            if (mod != 0L && mod != lastKnownModifiedMs) {
                synchronized (this) {
                    long recheck = Files.getLastModifiedTime(file).toMillis();
                    if (recheck != lastKnownModifiedMs) {
                        loadFromDiskLocked(file, false);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Persists hotkey changes immediately while updating lastKnownModifiedMs to avoid self-reload. */
    public synchronized void saveAsyncSafe() {
        Path file = this.configFile;
        if (file == null) return;
        try {
            saveToDiskLocked(file);
        } catch (Throwable t) {
            LOG.debug("[AsyncWarp][Config] Failed saving config: {}", t.getMessage());
        }
    }

    private void loadFromDiskLocked(Path file, boolean initial) throws IOException {
        String json = Files.readString(file, StandardCharsets.UTF_8);
        ConfigDto dto = GSON.fromJson(json, ConfigDto.class);
        if (dto == null) return;

        this.enabled = dto.enabled;
        this.reprojectionMode = parseMode(dto.reprojectionMode);
        setOverscanPercent(dto.overscanPercent);
        this.separateHandHud = dto.separateHandHud;
        this.historyBackfill = dto.historyBackfill;
        this.pushPullHoleFill = dto.pushPullHoleFill;
        setTargetWarpFps(dto.targetWarpFps);
        setLateLatchLeadMs(dto.lateLatchLeadMs);
        boolean migrated = false;
        if (dto.configVersion < 2) {
            this.worldPreWarpAlign = true;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (enabled worldPreWarpAlign=true).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            this.worldPreWarpAlign = dto.worldPreWarpAlign;
        }
        if (dto.configVersion < 3) {
            this.worldRenderScalePercent = 100;
            this.applyScaleOnlyWithShaders = false;
            this.upscaleMode = UpscaleMode.DG_EASU;
            this.upscaleSharpness = 0.60f;
            this.sharpenAtNative = false;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (added render scale & Vulkan SR defaults).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            setWorldRenderScalePercent(dto.worldRenderScalePercent);
            this.applyScaleOnlyWithShaders = dto.applyScaleOnlyWithShaders;
            this.upscaleMode = parseUpscaleMode(dto.upscaleMode);
            setUpscaleSharpness(dto.upscaleSharpness);
            this.sharpenAtNative = dto.sharpenAtNative;
        }
        this.artificialWorldFpsCap = Math.max(0, Math.min(240, dto.artificialWorldFpsCap));
        if (dto.configVersion < 4) {
            this.showTelemetryHud = false;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (decoupled telemetry HUD from F3; showTelemetryHud=false).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            this.showTelemetryHud = dto.showTelemetryHud;
        }
        if (dto.configVersion < 5) {
            this.shaderOverscanPercent = -1;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (added optional shaderOverscanPercent=-1).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            setShaderOverscanPercent(dto.shaderOverscanPercent);
        }
        if (dto.configVersion < 6) {
            this.motionBlurStrength = 0.0f;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (added world-only motionBlurStrength=0.0).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            setMotionBlurStrength(dto.motionBlurStrength);
        }
        this.shaderHotReload = dto.shaderHotReload;
        if (migrated) {
            saveToDiskLocked(file);
        } else {
            this.lastKnownModifiedMs = Files.getLastModifiedTime(file).toMillis();
        }
        this.configRevision.incrementAndGet();

        LOG.info("[AsyncWarp][Config] {} config.json: enabled={}, mode={}, overscan=+{}% (shaderOs={}), scale={}% (shadersOnly={}), upscale={} (sharp={}), nativeSharp={}, motionBlur={}, targetWarpFps={}, worldPreWarpAlign={}, showTelemetryHud={}",
                initial ? "Loaded" : "Hot-reloaded",
                enabled, reprojectionMode, overscanPercent, shaderOverscanPercent,
                worldRenderScalePercent, applyScaleOnlyWithShaders,
                upscaleMode, String.format(java.util.Locale.ROOT, "%.2f", upscaleSharpness), sharpenAtNative,
                String.format(java.util.Locale.ROOT, "%.2f", motionBlurStrength),
                targetWarpFps, worldPreWarpAlign, showTelemetryHud);
    }

    private void saveToDiskLocked(Path file) throws IOException {
        ConfigDto dto = new ConfigDto();
        dto.configVersion = CURRENT_CONFIG_VERSION;
        dto.enabled = this.enabled;
        dto.reprojectionMode = this.reprojectionMode.name();
        dto.overscanPercent = this.overscanPercent;
        dto.shaderOverscanPercent = this.shaderOverscanPercent;
        dto.worldRenderScalePercent = this.worldRenderScalePercent;
        dto.applyScaleOnlyWithShaders = this.applyScaleOnlyWithShaders;
        dto.upscaleMode = this.upscaleMode.name();
        dto.upscaleSharpness = this.upscaleSharpness;
        dto.sharpenAtNative = this.sharpenAtNative;
        dto.motionBlurStrength = this.motionBlurStrength;
        dto.separateHandHud = this.separateHandHud;
        dto.historyBackfill = this.historyBackfill;
        dto.pushPullHoleFill = this.pushPullHoleFill;
        dto.targetWarpFps = this.targetWarpFps;
        dto.lateLatchLeadMs = this.lateLatchLeadMs;
        dto.worldPreWarpAlign = this.worldPreWarpAlign;
        dto.artificialWorldFpsCap = this.artificialWorldFpsCap;
        dto.showTelemetryHud = this.showTelemetryHud;
        dto.shaderHotReload = this.shaderHotReload;

        Files.writeString(file, GSON.toJson(dto) + System.lineSeparator(), StandardCharsets.UTF_8);
        this.lastKnownModifiedMs = Files.getLastModifiedTime(file).toMillis();
    }

    private static ReprojectionMode parseMode(String s) {
        if (s == null) return ReprojectionMode.DOF_6;
        try {
            return ReprojectionMode.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ReprojectionMode.DOF_6;
        }
    }

    private static UpscaleMode parseUpscaleMode(String s) {
        if (s == null) return UpscaleMode.DG_EASU;
        try {
            return UpscaleMode.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return UpscaleMode.DG_EASU;
        }
    }

    public void setHotReloadSuppressed(boolean suppressed) {
        this.hotReloadSuppressed = suppressed;
    }

    public boolean isHotReloadSuppressed() {
        return this.hotReloadSuppressed;
    }

    public long getConfigRevision() {
        return configRevision.get();
    }

    public void notifyExternalChange() {
        configRevision.incrementAndGet();
    }

    public Path getConfigFile() {
        return configFile;
    }

    public Path getConfigDir() {
        Path file = this.configFile;
        return file != null ? file.getParent() : null;
    }

    public synchronized void resetToDefaults() {
        this.enabled = true;
        this.reprojectionMode = ReprojectionMode.DOF_6;
        this.overscanPercent = 30;
        this.shaderOverscanPercent = -1;
        this.worldRenderScalePercent = 100;
        this.applyScaleOnlyWithShaders = false;
        this.upscaleMode = UpscaleMode.DG_EASU;
        this.upscaleSharpness = 0.60f;
        this.sharpenAtNative = false;
        this.motionBlurStrength = 0.0f;
        this.separateHandHud = true;
        this.historyBackfill = true;
        this.pushPullHoleFill = true;
        this.targetWarpFps = TARGET_FPS_AUTO_MONITOR;
        this.lateLatchLeadMs = 0.0;
        this.worldPreWarpAlign = true;
        this.artificialWorldFpsCap = 0;
        this.showTelemetryHud = false;
        this.shaderHotReload = true;
        this.configRevision.incrementAndGet();
        saveAsyncSafe();
    }

    public boolean isEnabled() { return enabled; }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public ReprojectionMode getReprojectionMode() { return reprojectionMode; }

    public void setReprojectionMode(ReprojectionMode mode) {
        this.reprojectionMode = mode != null ? mode : ReprojectionMode.DOF_6;
    }

    public int getOverscanPercent() { return overscanPercent; }

    public void setOverscanPercent(int percent) {
        this.overscanPercent = Math.max(0, Math.min(50, percent));
    }

    public int getShaderOverscanPercent() { return shaderOverscanPercent; }

    public void setShaderOverscanPercent(int percent) {
        this.shaderOverscanPercent = percent < 0 ? -1 : Math.max(0, Math.min(50, percent));
    }

    public boolean hasSeparateShaderOverscan() {
        return this.shaderOverscanPercent >= 0;
    }

    public int getEffectiveOverscanPercent(boolean shadersActive) {
        return (shadersActive && this.shaderOverscanPercent >= 0)
                ? this.shaderOverscanPercent
                : this.overscanPercent;
    }

    public int getWorldRenderScalePercent() { return worldRenderScalePercent; }

    public void setWorldRenderScalePercent(int percent) {
        this.worldRenderScalePercent = Math.max(50, Math.min(100, percent));
    }

    public int getEffectiveWorldRenderScalePercent(boolean shadersActive) {
        return (this.applyScaleOnlyWithShaders && !shadersActive) ? 100 : this.worldRenderScalePercent;
    }

    public boolean isApplyScaleOnlyWithShaders() { return applyScaleOnlyWithShaders; }
    public void setApplyScaleOnlyWithShaders(boolean value) { this.applyScaleOnlyWithShaders = value; }

    public UpscaleMode getUpscaleMode() { return upscaleMode; }

    public void setUpscaleMode(UpscaleMode mode) {
        this.upscaleMode = mode != null ? mode : UpscaleMode.DG_EASU;
    }

    public float getUpscaleSharpness() { return upscaleSharpness; }

    public void setUpscaleSharpness(float sharpness) {
        if (!Float.isFinite(sharpness)) {
            this.upscaleSharpness = 0.60f;
            return;
        }
        this.upscaleSharpness = Math.max(0.0f, Math.min(1.0f, sharpness));
    }

    public boolean isSharpenAtNative() { return sharpenAtNative; }
    public void setSharpenAtNative(boolean sharpenAtNative) { this.sharpenAtNative = sharpenAtNative; }

    public float getMotionBlurStrength() { return motionBlurStrength; }

    public void setMotionBlurStrength(float strength) {
        if (!Float.isFinite(strength)) {
            this.motionBlurStrength = 0.0f;
            return;
        }
        this.motionBlurStrength = Math.max(0.0f, Math.min(1.0f, strength));
    }

    public boolean isSeparateHandHud() { return separateHandHud; }
    public void setSeparateHandHud(boolean separateHandHud) { this.separateHandHud = separateHandHud; }

    public boolean isHistoryBackfill() { return historyBackfill; }
    public void setHistoryBackfill(boolean historyBackfill) { this.historyBackfill = historyBackfill; }

    public boolean isPushPullHoleFill() { return pushPullHoleFill; }
    public void setPushPullHoleFill(boolean pushPullHoleFill) { this.pushPullHoleFill = pushPullHoleFill; }

    public int getTargetWarpFps() { return targetWarpFps; }

    public void setTargetWarpFps(int targetWarpFps) {
        this.targetWarpFps = Math.max(TARGET_FPS_1TO1_SYNC, Math.min(1000, targetWarpFps));
    }

    public double getLateLatchLeadMs() { return lateLatchLeadMs; }

    public void setLateLatchLeadMs(double lateLatchLeadMs) {
        this.lateLatchLeadMs = Math.max(0.0, Math.min(5.0, lateLatchLeadMs));
    }

    public boolean isWorldPreWarpAlign() { return worldPreWarpAlign; }
    public void setWorldPreWarpAlign(boolean worldPreWarpAlign) { this.worldPreWarpAlign = worldPreWarpAlign; }

    public int getArtificialWorldFpsCap() { return artificialWorldFpsCap; }

    public void setArtificialWorldFpsCap(int cap) {
        this.artificialWorldFpsCap = Math.max(0, Math.min(240, cap));
    }

    public boolean isShowTelemetryHud() { return showTelemetryHud; }
    public void setShowTelemetryHud(boolean showTelemetryHud) { this.showTelemetryHud = showTelemetryHud; }

    public boolean isShaderHotReload() { return shaderHotReload; }
    public void setShaderHotReload(boolean shaderHotReload) { this.shaderHotReload = shaderHotReload; }
}
