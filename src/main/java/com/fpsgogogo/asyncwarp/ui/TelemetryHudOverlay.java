package com.fpsgogogo.asyncwarp.ui;

import com.fpsgogogo.asyncwarp.AsyncWarpClient;
import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
//? if neoforge {
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
//?} else {
/*import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
*///?}

import java.util.Locale;

/**
 * Standalone vanilla-styled AsyncWarp telemetry HUD card (4-dimension latency bars + 120ms Gantt timeline).
 *
 * Completely decoupled from the F3 debug screen: controlled exclusively by
 * {@link AsyncWarpConfig#isShowTelemetryHud()} (default OFF). Renders into OverlayHudTarget
 * at native resolution when enabled and GUI is not hidden (F1).
 */
public final class TelemetryHudOverlay {
    private static final int PANEL_W = 242;
    private static final int PANEL_H = 144;
    private static final long GANTT_WINDOW_NS = 120_000_000L; // 120ms rolling window

    // Standard Minecraft vanilla color palette (ChatFormatting equivalents)
    private static final int COL_WHITE = 0xFFFFFFFF;
    private static final int COL_TEXT = 0xFFE0E0E0;
    private static final int COL_GRAY = 0xFFAAAAAA;
    private static final int COL_GREEN = 0xFF55FF55;
    private static final int COL_AQUA = 0xFF55FFFF;
    private static final int COL_YELLOW = 0xFFFFFF55;
    private static final int COL_GOLD = 0xFFFFAA00;
    private static final int COL_RED = 0xFFFF5555;
    private static final int COL_BORDER = 0xFF707070;
    private static final int COL_OUTER_SHADOW = 0xC0000000;
    private static final int COL_INSET_BORDER = 0xFF808080;
    private static final int COL_TROUGH_BORDER = 0xFF555555;

    private TelemetryHudOverlay() {
    }

    //? if neoforge {
    public static void onRenderGuiLayerPost(RenderGuiLayerEvent.Post event) {
        if (!VanillaGuiLayers.BOSS_OVERLAY.equals(event.getName())) {
            return;
        }
        renderTelemetryOverlay(event.getGuiGraphics());
    }
    //?} else {
    /*public static void onRenderGuiOverlayPost(RenderGuiOverlayEvent.Post event) {
        if (!VanillaGuiOverlay.BOSS_EVENT_PROGRESS.id().equals(event.getOverlay().id())) {
            return;
        }
        renderTelemetryOverlay(event.getGuiGraphics());
    }
    *///?}

    private static void renderTelemetryOverlay(GuiGraphics gg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.options.hideGui) {
            return;
        }
        if (mc.screen instanceof AsyncWarpBenchmarkScreen bench && bench.shouldHideTelemetryHud()) {
            return;
        }
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        if (!cfg.isShowTelemetryHud()) {
            return;
        }
        AsyncWarpController ctrl = AsyncWarpController.get();
        if (!ctrl.isInitialized()) {
            return;
        }

        Font font = mc.font;
        int screenW = gg.guiWidth();
        int screenH = gg.guiHeight();
        if (screenW < PANEL_W + 12 || screenH < PANEL_H + 12) {
            return;
        }

        int x0 = screenW - PANEL_W - 6;
        int y0 = Math.max(4, screenH - PANEL_H - 36);
        int x1 = x0 + PANEL_W;

        LatencyTelemetry tel = LatencyTelemetry.get();
        boolean on = cfg.isEnabled() && ctrl.isPresentingActive();

        // Authentic vanilla in-world menu list backdrop + subtle dark tint + 2px header separator
        // (kept outside drawManaged so BufferUploader blits never jump ahead of deferred RenderType.gui() fills!)
        UiCompat.renderPanelBackground(gg, true, true, x0, y0, PANEL_W, PANEL_H);
        gg.fill(x0, y0, x1, y0 + PANEL_H, 0x38000000);
        UiCompat.renderHeaderSeparator(gg, true, x0 + 1, y0 + 27, PANEL_W - 2);

        // Snapshot strings & metrics once before entering the single batched drawManaged pass
        Component modeTag;
        int modeColor;
        if (!on) {
            modeTag = Component.translatable("hud.asyncwarp.mode.off");
            modeColor = COL_RED;
        } else {
            modeTag = switch (cfg.getReprojectionMode()) {
                case DOF_6 -> Component.translatable("hud.asyncwarp.mode.6dof");
                case DOF_3 -> Component.translatable("hud.asyncwarp.mode.3dof");
                case OFF_PASSTHROUGH -> Component.translatable("hud.asyncwarp.mode.passthrough");
            };
            modeColor = switch (cfg.getReprojectionMode()) {
                case DOF_6 -> COL_GREEN;
                case DOF_3 -> COL_AQUA;
                case OFF_PASSTHROUGH -> COL_YELLOW;
            };
        }

        final String title = "AsyncWarp";
        final Component modePill = Component.literal("[").append(modeTag).append("]");
        final String fpsStr = String.format(Locale.ROOT, "%.0f→%.0f FPS",
                ctrl.getWorldFps(), on ? ctrl.getWarpFps() : ctrl.getWorldFps());
        final int fpsW = font.width(fpsStr);

        final String shaderName = IrisCompat.getActiveShaderPackName();
        final int rsPct = ctrl.getCurrentEffectiveScalePct();
        final int effOs = cfg.getEffectiveOverscanPercent(IrisCompat.isShaderPackInUse());
        final String subLine = buildSubLine(font, ctrl.getGpuShortName(), shaderName, effOs, rsPct, PANEL_W - 12);

        final int barY = y0 + 32;
        final double lookMs = tel.getLookLatencyMs();
        final double moveMs = tel.getMoveLatencyMs();
        final double worldMs = tel.getWorldLatencyMs();
        final double vsyncMs = tel.getVsyncWaitMs();
        final int lookCol = lookMs <= 5.0 ? COL_GREEN : (lookMs <= 16.0 ? COL_YELLOW : COL_RED);
        final int moveCol = moveMs <= 5.0 ? COL_GREEN : (moveMs <= 16.0 ? COL_YELLOW : COL_GOLD);

        final int ganttX = x0 + 16;
        final int ganttY = y0 + 82;
        final int ganttW = PANEL_W - 22;
        final int ganttH = 38;
        final long nowNs = System.nanoTime();
        final long winStartNs = nowNs - GANTT_WINDOW_NS;

        final Component lblLook = Component.translatable("hud.asyncwarp.look");
        final Component lblMove = Component.translatable("hud.asyncwarp.move");
        final Component lblWorld = Component.translatable("hud.asyncwarp.world");
        final Component lblVsync = Component.translatable("hud.asyncwarp.vsync");

        final boolean oomWarn = tel.isOverscanAutoDowngraded();
        final Component footComp = oomWarn
                ? Component.translatable("hud.asyncwarp.overscan_warn", tel.getOverscanDowngradeReason())
                : null;
        final String footText = oomWarn ? null : String.format(Locale.ROOT, "GPU:%.2fms | ~%.0fMB%s",
                ctrl.getGpuWarpMs(),
                tel.getVramEstimateMb(),
                (on && tel.getLastOffLookLatencyMs() > 0.5)
                        ? String.format(Locale.ROOT, " | OFF:%.1fms", tel.getLastOffLookLatencyMs())
                        : "");
        final Component settingsHint = Component.translatable("hud.asyncwarp.settings_hint",
                AsyncWarpClient.getOpenSettingsKeyLabel());

        // Single batched drawManaged pass: collapses ~100-335 synchronous flushes into ~2 GL draw calls!
        gg.drawManaged(() -> {
            // --- Pass 1: All RenderType.gui() quads strictly back-to-front ---
            gg.renderOutline(x0 - 1, y0 - 1, PANEL_W + 2, PANEL_H + 2, COL_OUTER_SHADOW);
            gg.renderOutline(x0, y0, PANEL_W, PANEL_H, COL_BORDER);

            drawLatencyBarFills(gg, x0 + 6, barY, PANEL_W - 12, lookMs, lookCol);
            drawLatencyBarFills(gg, x0 + 6, barY + 12, PANEL_W - 12, moveMs, moveCol);
            drawLatencyBarFills(gg, x0 + 6, barY + 24, PANEL_W - 12, worldMs, COL_GOLD);
            drawLatencyBarFills(gg, x0 + 6, barY + 36, PANEL_W - 12, vsyncMs, COL_AQUA);

            // Live 120ms Visual Gantt Timeline backdrop & grid
            gg.fill(ganttX, ganttY, ganttX + ganttW, ganttY + ganttH, 0xA0000000);
            gg.renderOutline(ganttX, ganttY, ganttW, ganttH, COL_INSET_BORDER);
            for (int q = 1; q < 4; q++) {
                int gx = ganttX + (ganttW * q) / 4;
                gg.fill(gx, ganttY + 1, gx + 1, ganttY + ganttH - 1, 0x40AAAAAA);
            }
            gg.fill(ganttX + 1, ganttY + 14, ganttX + ganttW - 1, ganttY + 15, 0x40AAAAAA);
            gg.fill(ganttX + 1, ganttY + 29, ganttX + ganttW - 1, ganttY + 30, 0x40AAAAAA);

            // Lane 1: World (GL) render spans
            int wHead = tel.getWorldHead();
            int wCount = Math.min(LatencyTelemetry.WORLD_RING_SIZE, wHead);
            for (int i = 0; i < wCount; i++) {
                int idx = wHead - 1 - i;
                long s = tel.getWorldStartNs(idx);
                long e = tel.getWorldEndNs(idx);
                if (e <= 0L) continue;
                if (e < winStartNs) break;
                if (s <= 0L || e < s) continue;
                int px0 = timeToX(s, winStartNs, ganttX + 1, ganttW - 2);
                int px1 = Math.max(px0 + 1, timeToX(e, winStartNs, ganttX + 1, ganttW - 2));
                int col = tel.getWorldIrisActive(idx) ? COL_YELLOW : COL_GOLD;
                gg.fill(px0, ganttY + 2, px1, ganttY + 12, col);
            }

            // Lane 2: Warp (VK) async present spans
            int vHead = tel.getWarpHead();
            int vCount = Math.min(LatencyTelemetry.WARP_RING_SIZE, vHead);
            for (int i = 0; i < vCount; i++) {
                int idx = vHead - 1 - i;
                long s = tel.getWarpStartNs(idx);
                long e = tel.getWarpEndNs(idx);
                if (e <= 0L) continue;
                if (e < winStartNs) break;
                if (s <= 0L || e < s) continue;
                int px0 = timeToX(s, winStartNs, ganttX + 1, ganttW - 2);
                int px1 = Math.max(px0 + 1, timeToX(e, winStartNs, ganttX + 1, ganttW - 2));
                byte p = tel.getWarpPath(idx);
                int col = switch (p) {
                    case LatencyTelemetry.PATH_6DOF -> COL_GREEN;
                    case LatencyTelemetry.PATH_3DOF -> COL_AQUA;
                    case LatencyTelemetry.PATH_1TO1 -> COL_GREEN;
                    default -> COL_GRAY;
                };
                gg.fill(px0, ganttY + 17, px1, ganttY + 27, col);
            }

            // Lane 3: Raw Input mouse event ticks (pixel-deduplicated)
            int iHead = tel.getInputHead();
            int iCount = Math.min(LatencyTelemetry.INPUT_RING_SIZE, iHead);
            int lastInputPx = Integer.MIN_VALUE;
            for (int i = 0; i < iCount; i++) {
                int idx = iHead - 1 - i;
                long t = tel.getInputEventNs(idx);
                if (t <= 0L) continue;
                if (t < winStartNs) break;
                int px = timeToX(t, winStartNs, ganttX + 1, ganttW - 2);
                if (px == lastInputPx) continue;
                lastInputPx = px;
                gg.fill(px, ganttY + 31, Math.min(ganttX + ganttW - 1, px + 1), ganttY + 37, COL_RED);
            }

            // --- Pass 2: All text strictly on top of all fills ---
            gg.drawString(font, title, x0 + 6, y0 + 5, COL_WHITE, true);
            gg.drawString(font, modePill, x0 + 6 + font.width(title) + 4, y0 + 5, modeColor, true);
            gg.drawString(font, fpsStr, x1 - fpsW - 6, y0 + 5, COL_TEXT, true);
            gg.drawString(font, subLine, x0 + 6, y0 + 16, COL_GRAY, true);

            drawLatencyBarText(gg, font, x0 + 6, barY, PANEL_W - 12, lblLook, lookMs, lookCol);
            drawLatencyBarText(gg, font, x0 + 6, barY + 12, PANEL_W - 12, lblMove, moveMs, moveCol);
            drawLatencyBarText(gg, font, x0 + 6, barY + 24, PANEL_W - 12, lblWorld, worldMs, COL_GOLD);
            drawLatencyBarText(gg, font, x0 + 6, barY + 36, PANEL_W - 12, lblVsync, vsyncMs, COL_AQUA);

            gg.drawString(font, "W", x0 + 6, ganttY + 3, COL_GOLD, true);
            gg.drawString(font, "V", x0 + 6, ganttY + 18, COL_GREEN, true);
            gg.drawString(font, "I", x0 + 7, ganttY + 30, COL_RED, true);

            int footY = y0 + 123;
            int footMaxW = PANEL_W - 12;
            if (oomWarn) {
                gg.drawString(font, font.plainSubstrByWidth(footComp.getString(), footMaxW),
                        x0 + 6, footY, COL_YELLOW, true);
            } else {
                gg.drawString(font, font.plainSubstrByWidth(footText, footMaxW),
                        x0 + 6, footY, COL_GRAY, true);
            }
            gg.drawString(font, settingsHint, x0 + 6, y0 + 133, COL_GRAY, true);
        });
    }

    private static void drawLatencyBarFills(GuiGraphics gg, int x, int y, int width, double ms, int color) {
        int barX = x + 64;
        int valW = 46;
        int barW = Math.max(20, width - 64 - valW - 4);
        int barY = y + 2;
        int barH = 7;

        gg.fill(barX, barY, barX + barW, barY + barH, 0x90000000);
        gg.renderOutline(barX, barY, barW, barH, COL_TROUGH_BORDER);

        // Log-compressed bar scale (0..120ms) so 1.4ms vs 60ms is visually crisp and readable
        int innerW = Math.max(1, barW - 2);
        double frac = Math.min(1.0, Math.log1p(Math.max(0.0, ms)) / Math.log1p(120.0));
        int fillW = ms > 0.05 ? Math.max(1, (int) Math.round(innerW * frac)) : 0;
        if (fillW > 0) {
            gg.fill(barX + 1, barY + 1, barX + 1 + fillW, barY + barH - 1, color);
        }
    }

    private static void drawLatencyBarText(
            GuiGraphics gg, Font font, int x, int y, int width, Component label, double ms, int color) {
        gg.drawString(font, label, x, y + 1, COL_TEXT, true);
        String valStr = String.format(Locale.ROOT, "%5.1fms", ms);
        int vw = font.width(valStr);
        gg.drawString(font, valStr, x + width - vw, y + 1, color, true);
    }

    private static int timeToX(long tsNs, long winStartNs, int ganttX, int ganttW) {
        double frac = (double) (tsNs - winStartNs) / (double) GANTT_WINDOW_NS;
        if (frac < 0.0) frac = 0.0;
        else if (frac > 1.0) frac = 1.0;
        return ganttX + (int) Math.round(frac * Math.max(0, ganttW - 1));
    }

    private static String buildSubLine(Font font, String gpuRaw, String shaderRaw, int effOs, int rsPct, int maxW) {
        String sep = " | ";
        String suffix = "OS +" + effOs + "%" + (rsPct < 100 ? (sep + "RS " + rsPct + "%") : "");
        String gpuFull = gpuRaw != null ? gpuRaw : "";
        String shaderFull = (shaderRaw == null || shaderRaw.isEmpty()) ? "Vanilla" : ("Iris:" + shaderRaw);

        StringBuilder full = new StringBuilder();
        if (!gpuFull.isEmpty()) full.append(gpuFull).append(sep);
        full.append(shaderFull).append(sep).append(suffix);
        String fullStr = full.toString();
        if (font.width(fullStr) <= maxW) {
            return fullStr;
        }

        int sepCount = gpuFull.isEmpty() ? 1 : 2;
        int budget = maxW - font.width(suffix) - font.width(sep) * sepCount;
        if (budget <= 12) {
            return font.plainSubstrByWidth(suffix, maxW);
        }

        String gpuPart = "";
        String shaderPart;
        if (gpuFull.isEmpty()) {
            shaderPart = truncateByWidth(font, shaderFull, budget);
        } else {
            int gpuW = font.width(gpuFull);
            int shaderW = font.width(shaderFull);
            int half = budget / 2;
            int gpuBudget;
            int shaderBudget;
            if (gpuW <= half) {
                gpuBudget = gpuW;
                shaderBudget = budget - gpuW;
            } else if (shaderW <= half) {
                shaderBudget = shaderW;
                gpuBudget = budget - shaderW;
            } else {
                gpuBudget = (int) (budget * 0.45f);
                shaderBudget = budget - gpuBudget;
            }
            gpuPart = truncateByWidth(font, gpuFull, gpuBudget);
            shaderPart = truncateByWidth(font, shaderFull, shaderBudget);
        }

        StringBuilder out = new StringBuilder();
        if (!gpuPart.isEmpty()) out.append(gpuPart).append(sep);
        if (!shaderPart.isEmpty()) out.append(shaderPart).append(sep);
        out.append(suffix);
        return font.plainSubstrByWidth(out.toString(), maxW);
    }

    private static String truncateByWidth(Font font, String s, int maxPx) {
        if (s == null || s.isEmpty()) return "";
        if (font.width(s) <= maxPx) return s;
        int tildeW = font.width("~");
        if (maxPx <= tildeW) return "";
        return font.plainSubstrByWidth(s, maxPx - tildeW) + "~";
    }
}
