package com.fpsgogogo.asyncwarp.ui;

import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

import java.util.Locale;

/**
 * Compact F3 real-time 4-dimension latency breakdown + 120ms visual Gantt timeline card.
 *
 * Renders into OverlayHudTarget during Minecraft's GUI pass (never warped, razor-sharp at native res),
 * and stays visible when AsyncWarp is toggled OFF (F8) for instant live OFF vs ON latency comparison!
 */
public final class F3TelemetryOverlay {
    private static final int PANEL_W = 242;
    private static final int PANEL_H = 144;
    private static final long GANTT_WINDOW_NS = 120_000_000L; // 120ms rolling window

    private F3TelemetryOverlay() {
    }

    public static void onRenderGuiLayerPost(RenderGuiLayerEvent.Post event) {
        if (!VanillaGuiLayers.DEBUG_OVERLAY.equals(event.getName())) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || !mc.getDebugOverlay().showDebugScreen()) {
            return;
        }
        AsyncWarpConfig cfg = AsyncWarpConfig.get();
        if (!cfg.isShowF3Gantt()) {
            return;
        }
        AsyncWarpController ctrl = AsyncWarpController.get();
        if (!ctrl.isInitialized()) {
            return;
        }

        GuiGraphics gg = event.getGuiGraphics();
        Font font = mc.font;
        int screenW = gg.guiWidth();
        int screenH = gg.guiHeight();
        if (screenW < PANEL_W + 12 || screenH < PANEL_H + 12) {
            return;
        }

        int x0 = screenW - PANEL_W - 6;
        int y0 = Math.max(4, screenH - PANEL_H - 36);
        int x1 = x0 + PANEL_W;
        int y1 = y0 + PANEL_H;

        LatencyTelemetry tel = LatencyTelemetry.get();
        boolean on = cfg.isEnabled() && ctrl.isPresentingActive();

        // Translucent dark slate card with 1px subtle border (high opacity for crisp readability over F3 text)
        gg.fill(x0, y0, x1, y1, 0xE20D1117);
        int borderCol = on ? 0xFF2ED573 : 0xFFE84118;
        gg.fill(x0, y0, x1, y0 + 1, borderCol);
        gg.fill(x0, y1 - 1, x1, y1, 0x803A4458);
        gg.fill(x0, y0, x0 + 1, y1, 0x803A4458);
        gg.fill(x1 - 1, y0, x1, y1, 0x803A4458);

        // --- Row 1: Header (Mode pill + FPS summary) ---
        String modeTag;
        int modeColor;
        if (!on) {
            modeTag = "OFF · Vanilla GL";
            modeColor = 0xFFFF6B6B;
        } else {
            modeTag = switch (cfg.getReprojectionMode()) {
                case DOF_6 -> "ON · 6DoF";
                case DOF_3 -> "ON · 3DoF";
                case OFF_PASSTHROUGH -> "ON · 1:1";
            };
            modeColor = switch (cfg.getReprojectionMode()) {
                case DOF_6 -> 0xFF2ED573;
                case DOF_3 -> 0xFF45AAF2;
                case OFF_PASSTHROUGH -> 0xFFFED330;
            };
        }

        String title = "AsyncWarp";
        gg.drawString(font, title, x0 + 6, y0 + 5, 0xFFFFFFFF, false);
        gg.drawString(font, "[" + modeTag + "]", x0 + 6 + font.width(title) + 4, y0 + 5, modeColor, false);

        String fpsStr = String.format(Locale.ROOT, "%.0f->%.0fHz", ctrl.getWorldFps(), on ? ctrl.getWarpFps() : ctrl.getWorldFps());
        int fpsW = font.width(fpsStr);
        gg.drawString(font, fpsStr, x1 - fpsW - 6, y0 + 5, 0xFFD2DAE2, false);

        // --- Row 2: GPU / Shader / Overscan subtitle ---
        String shaderName = IrisCompat.getActiveShaderPackName();
        String shaderTag = shaderName.isEmpty() ? "Vanilla" : ("Iris:" + truncate(shaderName, 14));
        String subLine = String.format(Locale.ROOT, "%s | %s | OS +%d%%",
                truncate(ctrl.getGpuShortName(), 12), shaderTag, cfg.getOverscanPercent());
        gg.drawString(font, subLine, x0 + 6, y0 + 16, 0xFFA5B1C2, false);

        // Divider
        gg.fill(x0 + 5, y0 + 27, x1 - 5, y0 + 28, 0x604B5563);

        // --- 4-Dimension Latency Bars ---
        int barY = y0 + 31;
        double lookMs = tel.getLookLatencyMs();
        double moveMs = tel.getMoveLatencyMs();
        double worldMs = tel.getWorldLatencyMs();
        double vsyncMs = tel.getVsyncWaitMs();

        int lookCol = lookMs <= 5.0 ? 0xFF2ED573 : (lookMs <= 16.0 ? 0xFFFED330 : 0xFFFF6B6B);
        int moveCol = moveMs <= 5.0 ? 0xFF26DE81 : (moveMs <= 16.0 ? 0xFFFED330 : 0xFFFF9F43);

        drawLatencyRow(gg, font, x0 + 6, barY, PANEL_W - 12, "视角 Look", lookMs, lookCol);
        drawLatencyRow(gg, font, x0 + 6, barY + 12, PANEL_W - 12, "移动 Move", moveMs, moveCol);
        drawLatencyRow(gg, font, x0 + 6, barY + 24, PANEL_W - 12, "世界 World", worldMs, 0xFFFD9644);
        drawLatencyRow(gg, font, x0 + 6, barY + 36, PANEL_W - 12, "等VSync", vsyncMs, 0xFF45AAF2);

        // --- Live 120ms Visual Gantt Timeline ---
        int ganttX = x0 + 16;
        int ganttY = y0 + 82;
        int ganttW = PANEL_W - 22;
        int ganttH = 38;

        // Background + 30ms vertical grid lines
        gg.fill(ganttX, ganttY, ganttX + ganttW, ganttY + ganttH, 0xD0080B10);
        for (int q = 1; q < 4; q++) {
            int gx = ganttX + (ganttW * q) / 4;
            gg.fill(gx, ganttY, gx + 1, ganttY + ganttH, 0x404B5563);
        }
        // Horizontal lane separators
        gg.fill(ganttX, ganttY + 14, ganttX + ganttW, ganttY + 15, 0x40334155);
        gg.fill(ganttX, ganttY + 29, ganttX + ganttW, ganttY + 30, 0x40334155);

        // Lane labels on left margin
        gg.drawString(font, "W", x0 + 6, ganttY + 3, 0xFFFD9644, false);
        gg.drawString(font, "V", x0 + 6, ganttY + 18, 0xFF2ED573, false);
        gg.drawString(font, "I", x0 + 7, ganttY + 30, 0xFFFC5C65, false);

        long nowNs = System.nanoTime();
        long winStartNs = nowNs - GANTT_WINDOW_NS;

        // Lane 1: World (GL) render spans
        int wHead = tel.getWorldHead();
        int wCount = Math.min(LatencyTelemetry.WORLD_RING_SIZE, wHead);
        for (int i = 0; i < wCount; i++) {
            int idx = wHead - 1 - i;
            long s = tel.getWorldStartNs(idx);
            long e = tel.getWorldEndNs(idx);
            if (e < winStartNs || s <= 0L || e < s) continue;
            int px0 = timeToX(s, winStartNs, ganttX, ganttW);
            int px1 = Math.max(px0 + 1, timeToX(e, winStartNs, ganttX, ganttW));
            int col = tel.getWorldIrisActive(idx) ? 0xFFF7B731 : 0xFFFD9644;
            gg.fill(px0, ganttY + 2, px1, ganttY + 12, col);
        }

        // Lane 2: Warp (VK) async present spans
        int vHead = tel.getWarpHead();
        int vCount = Math.min(LatencyTelemetry.WARP_RING_SIZE, vHead);
        for (int i = 0; i < vCount; i++) {
            int idx = vHead - 1 - i;
            long s = tel.getWarpStartNs(idx);
            long e = tel.getWarpEndNs(idx);
            if (e < winStartNs || s <= 0L || e < s) continue;
            int px0 = timeToX(s, winStartNs, ganttX, ganttW);
            int px1 = Math.max(px0 + 1, timeToX(e, winStartNs, ganttX, ganttW));
            byte p = tel.getWarpPath(idx);
            int col = switch (p) {
                case LatencyTelemetry.PATH_6DOF -> 0xFF2ED573;
                case LatencyTelemetry.PATH_3DOF -> 0xFF45AAF2;
                case LatencyTelemetry.PATH_1TO1 -> 0xFF26DE81;
                default -> 0xFF778CA3;
            };
            gg.fill(px0, ganttY + 17, px1, ganttY + 27, col);
        }

        // Lane 3: Raw Input mouse event ticks
        int iHead = tel.getInputHead();
        int iCount = Math.min(LatencyTelemetry.INPUT_RING_SIZE, iHead);
        for (int i = 0; i < iCount; i++) {
            int idx = iHead - 1 - i;
            long t = tel.getInputEventNs(idx);
            if (t < winStartNs || t <= 0L) continue;
            int px = timeToX(t, winStartNs, ganttX, ganttW);
            gg.fill(px, ganttY + 31, Math.min(ganttX + ganttW, px + 1), ganttY + 37, 0xFFFF6B81);
        }

        // --- Footer: GPU Warp ms + VRAM + optional OFF contrast / OOM warning ---
        int footY = y0 + 123;
        if (tel.isOverscanAutoDowngraded()) {
            gg.drawString(font, "WARN: Overscan->0% (" + tel.getOverscanDowngradeReason() + ")",
                    x0 + 6, footY, 0xFFFED330, false);
        } else {
            String offRef = (on && tel.getLastOffLookLatencyMs() > 0.5)
                    ? String.format(Locale.ROOT, " | OFF:%.1fms", tel.getLastOffLookLatencyMs())
                    : "";
            String foot = String.format(Locale.ROOT, "GPU:%.2fms | ~%.0fMB%s",
                    ctrl.getGpuWarpMs(), tel.getVramEstimateMb(), offRef);
            gg.drawString(font, foot, x0 + 6, footY, 0xFF95AFC0, false);
        }

        // Tiny hotkey hint on bottom row
        gg.drawString(font, "F6:Mode F7:OS F8:ON/OFF F9:Cap F10:Pace",
                x0 + 6, y0 + 134, 0xFF8395A7, false);
    }

    private static void drawLatencyRow(
            GuiGraphics gg, Font font, int x, int y, int width, String label, double ms, int color) {
        gg.drawString(font, label, x, y + 1, 0xFFD2DAE2, false);

        int barX = x + 62;
        int valW = 46;
        int barW = Math.max(20, width - 62 - valW - 4);
        int barY = y + 2;
        int barH = 7;

        gg.fill(barX, barY, barX + barW, barY + barH, 0xA01E272E);
        // Log-compressed bar scale (0..120ms) so 1.4ms vs 60ms is visually crisp and readable
        double frac = Math.min(1.0, Math.log1p(Math.max(0.0, ms)) / Math.log1p(120.0));
        int fillW = Math.max(ms > 0.05 ? 2 : 0, (int) Math.round(barW * frac));
        if (fillW > 0) {
            gg.fill(barX, barY, barX + fillW, barY + barH, color);
        }

        String valStr = String.format(Locale.ROOT, "%5.1fms", ms);
        int vw = font.width(valStr);
        gg.drawString(font, valStr, x + width - vw, y + 1, color, false);
    }

    private static int timeToX(long tsNs, long winStartNs, int ganttX, int ganttW) {
        double frac = (double) (tsNs - winStartNs) / (double) GANTT_WINDOW_NS;
        if (frac < 0.0) frac = 0.0;
        else if (frac > 1.0) frac = 1.0;
        return ganttX + (int) Math.round(frac * (ganttW - 1));
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : (s.substring(0, maxLen - 1) + "~");
    }
}
