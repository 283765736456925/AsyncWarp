package com.fpsgogogo.asyncwarp.config;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runtime configuration for AsyncWarp with JSON persistence & 4Hz hot-reload (`config/asyncwarp/config.json`).
 * Mutable volatile fields allow lock-free reads from the 165Hz Vulkan thread
 * and instant hotkey toggling on the Minecraft client thread.
 */
public final class AsyncWarpConfig {
    private static final Logger LOG = AsyncWarpMod.LOGGER;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public enum ReprojectionMode {
        OFF_PASSTHROUGH,
        DOF_3,
        DOF_6
    }

    /** Special targetWarpFps value: 1:1 world-synced low-latency mode (warps once per new world frame). */
    public static final int TARGET_FPS_1TO1_SYNC = -2;
    /** Special targetWarpFps value: Strict FIFO VSync (+ VK_KHR_present_wait). */
    public static final int TARGET_FPS_FIFO_VSYNC = -1;
    /** Special targetWarpFps value: Auto monitor refresh rate (MAILBOX). */
    public static final int TARGET_FPS_AUTO_MONITOR = 0;

    private static final AsyncWarpConfig INSTANCE = new AsyncWarpConfig();

    /** Master enable switch (toggled via F8). */
    private volatile boolean enabled = true;

    /** Active reprojection mode when enabled (cycled via F6). */
    private volatile ReprojectionMode reprojectionMode = ReprojectionMode.DOF_6;

    /**
     * Symmetric world overscan percentage (0..50, default 30, cycled via F7).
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
     * Artificial world FPS cap for testing (cycled via F9: 0=OFF, 10, 20, 30).
     * Throttles ONLY world rendering while keeping 20Hz client ticks and GLFW input responsive.
     */
    private volatile int artificialWorldFpsCap = 0;

    /** Render the compact 4-dimension latency & Gantt timeline card when F3 debug overlay is open. */
    private volatile boolean showF3Gantt = true;

    /** Watch disk shader directory and hot-reload compute pipelines on edits. */
    private volatile boolean shaderHotReload = true;

    // JSON persistence & 4Hz hot-reload tracking
    private volatile Path configFile = null;
    private volatile long lastKnownModifiedMs = 0L;
    private long lastPollNanos = 0L;

    private static final int CURRENT_CONFIG_VERSION = 2;

    private static final class ConfigDto {
        int configVersion = 1;
        boolean enabled = true;
        String reprojectionMode = "DOF_6";
        int overscanPercent = 30;
        boolean separateHandHud = true;
        boolean historyBackfill = true;
        boolean pushPullHoleFill = true;
        int targetWarpFps = 0;
        double lateLatchLeadMs = 0.0;
        boolean worldPreWarpAlign = true;
        int artificialWorldFpsCap = 0;
        boolean showF3Gantt = true;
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
        if (dto.configVersion < CURRENT_CONFIG_VERSION) {
            this.worldPreWarpAlign = true;
            migrated = true;
            LOG.info("[AsyncWarp][Config] Migrated config v{} -> v{} (enabled worldPreWarpAlign=true).",
                    dto.configVersion, CURRENT_CONFIG_VERSION);
        } else {
            this.worldPreWarpAlign = dto.worldPreWarpAlign;
        }
        this.artificialWorldFpsCap = Math.max(0, Math.min(240, dto.artificialWorldFpsCap));
        this.showF3Gantt = dto.showF3Gantt;
        this.shaderHotReload = dto.shaderHotReload;
        if (migrated) {
            saveToDiskLocked(file);
        } else {
            this.lastKnownModifiedMs = Files.getLastModifiedTime(file).toMillis();
        }

        LOG.info("[AsyncWarp][Config] {} config.json: enabled={}, mode={}, overscan=+{}%, targetWarpFps={}, worldPreWarpAlign={}, showF3Gantt={}",
                initial ? "Loaded" : "Hot-reloaded",
                enabled, reprojectionMode, overscanPercent, targetWarpFps, worldPreWarpAlign, showF3Gantt);
    }

    private void saveToDiskLocked(Path file) throws IOException {
        ConfigDto dto = new ConfigDto();
        dto.configVersion = CURRENT_CONFIG_VERSION;
        dto.enabled = this.enabled;
        dto.reprojectionMode = this.reprojectionMode.name();
        dto.overscanPercent = this.overscanPercent;
        dto.separateHandHud = this.separateHandHud;
        dto.historyBackfill = this.historyBackfill;
        dto.pushPullHoleFill = this.pushPullHoleFill;
        dto.targetWarpFps = this.targetWarpFps;
        dto.lateLatchLeadMs = this.lateLatchLeadMs;
        dto.worldPreWarpAlign = this.worldPreWarpAlign;
        dto.artificialWorldFpsCap = this.artificialWorldFpsCap;
        dto.showF3Gantt = this.showF3Gantt;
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

    public boolean isEnabled() { return enabled; }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean toggleEnabled() {
        boolean next = !this.enabled;
        this.enabled = next;
        saveAsyncSafe();
        return next;
    }

    public ReprojectionMode getReprojectionMode() { return reprojectionMode; }

    public void setReprojectionMode(ReprojectionMode mode) {
        this.reprojectionMode = mode != null ? mode : ReprojectionMode.DOF_6;
    }

    public ReprojectionMode cycleReprojectionMode() {
        ReprojectionMode next = switch (this.reprojectionMode) {
            case DOF_6 -> ReprojectionMode.DOF_3;
            case DOF_3 -> ReprojectionMode.OFF_PASSTHROUGH;
            case OFF_PASSTHROUGH -> ReprojectionMode.DOF_6;
        };
        this.reprojectionMode = next;
        saveAsyncSafe();
        return next;
    }

    public int getOverscanPercent() { return overscanPercent; }

    public void setOverscanPercent(int percent) {
        this.overscanPercent = Math.max(0, Math.min(50, percent));
    }

    public int cycleOverscanPercent() {
        int next = switch (this.overscanPercent) {
            case 0 -> 20;
            case 20 -> 30;
            case 30 -> 40;
            case 40 -> 50;
            default -> 0;
        };
        this.overscanPercent = next;
        saveAsyncSafe();
        return next;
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

    public int cycleTargetWarpFps() {
        int next = switch (this.targetWarpFps) {
            case TARGET_FPS_AUTO_MONITOR -> 240;
            case 240 -> 330;
            case 330 -> TARGET_FPS_1TO1_SYNC;
            case TARGET_FPS_1TO1_SYNC -> TARGET_FPS_FIFO_VSYNC;
            default -> TARGET_FPS_AUTO_MONITOR;
        };
        this.targetWarpFps = next;
        saveAsyncSafe();
        return next;
    }

    public double getLateLatchLeadMs() { return lateLatchLeadMs; }

    public void setLateLatchLeadMs(double lateLatchLeadMs) {
        this.lateLatchLeadMs = Math.max(0.0, Math.min(5.0, lateLatchLeadMs));
    }

    public boolean isWorldPreWarpAlign() { return worldPreWarpAlign; }
    public void setWorldPreWarpAlign(boolean worldPreWarpAlign) { this.worldPreWarpAlign = worldPreWarpAlign; }

    public int getArtificialWorldFpsCap() { return artificialWorldFpsCap; }

    public int cycleArtificialWorldFpsCap() {
        int next = switch (this.artificialWorldFpsCap) {
            case 0 -> 10;
            case 10 -> 20;
            case 20 -> 30;
            default -> 0;
        };
        this.artificialWorldFpsCap = next;
        saveAsyncSafe();
        return next;
    }

    public boolean isShowF3Gantt() { return showF3Gantt; }
    public void setShowF3Gantt(boolean showF3Gantt) { this.showF3Gantt = showF3Gantt; }

    public boolean isShaderHotReload() { return shaderHotReload; }
}
