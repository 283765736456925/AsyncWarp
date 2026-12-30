package com.fpsgogogo.asyncwarp.benchmark;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig.UpscaleMode;

/**
 * Five standard super-resolution quality floor presets used by the benchmark wizard
 * (ordered from highest visual quality to maximum GPU savings).
 */
public enum BenchmarkPreset {
    NATIVE_100(100, UpscaleMode.DG_EASU, 0.60f, false,
            "screen.asyncwarp.bench.preset.native",
            "screen.asyncwarp.bench.preset.native.short"),
    ULTRA_QUALITY_85(85, UpscaleMode.DG_EASU, 0.45f, false,
            "screen.asyncwarp.bench.preset.ultra_quality",
            "screen.asyncwarp.bench.preset.ultra_quality.short"),
    QUALITY_75(75, UpscaleMode.DG_EASU, 0.55f, false,
            "screen.asyncwarp.bench.preset.quality",
            "screen.asyncwarp.bench.preset.quality.short"),
    BALANCED_67(67, UpscaleMode.DG_EASU, 0.65f, false,
            "screen.asyncwarp.bench.preset.balanced",
            "screen.asyncwarp.bench.preset.balanced.short"),
    PERFORMANCE_50(50, UpscaleMode.DG_EASU, 0.75f, false,
            "screen.asyncwarp.bench.preset.performance",
            "screen.asyncwarp.bench.preset.performance.short");

    public final int scalePct;
    public final UpscaleMode upscaleMode;
    public final float sharpness;
    public final boolean sharpenAtNative;
    public final String labelKey;
    public final String shortLabelKey;

    BenchmarkPreset(
            int scalePct,
            UpscaleMode upscaleMode,
            float sharpness,
            boolean sharpenAtNative,
            String labelKey,
            String shortLabelKey
    ) {
        this.scalePct = scalePct;
        this.upscaleMode = upscaleMode;
        this.sharpness = sharpness;
        this.sharpenAtNative = sharpenAtNative;
        this.labelKey = labelKey;
        this.shortLabelKey = shortLabelKey;
    }

    /** Relative shaded pixel count compared to native 100% (e.g. 0.5625 for 75%). */
    public double pixelRatio() {
        double s = this.scalePct / 100.0;
        return s * s;
    }

    public String shortLabelKey() {
        return this.shortLabelKey;
    }

    public static BenchmarkPreset fromScaleNearest(int scale) {
        BenchmarkPreset best = NATIVE_100;
        int bestDiff = Math.abs(scale - best.scalePct);
        for (BenchmarkPreset p : values()) {
            int diff = Math.abs(scale - p.scalePct);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = p;
            }
        }
        return best;
    }

    public static BenchmarkPreset fromScaleExact(int scale) {
        for (BenchmarkPreset p : values()) {
            if (p.scalePct == scale) {
                return p;
            }
        }
        return fromScaleNearest(scale);
    }
}
