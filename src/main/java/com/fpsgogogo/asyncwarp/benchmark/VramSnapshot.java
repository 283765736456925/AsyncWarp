package com.fpsgogogo.asyncwarp.benchmark;

/**
 * Immutable snapshot of GPU video memory usage/budget captured during benchmarking.
 */
public final class VramSnapshot {
    public enum Source {
        VK_EXT_MEMORY_BUDGET,
        GL_NVX_GPU_MEMORY_INFO,
        GL_ATI_MEMINFO,
        ESTIMATE
    }

    public final double totalMb;
    public final double budgetMb;
    public final double usedMb;
    public final Source source;

    public VramSnapshot(double totalMb, double budgetMb, double usedMb, Source source) {
        this.totalMb = Math.max(0.0, Double.isFinite(totalMb) ? totalMb : 0.0);
        this.budgetMb = Math.max(0.0, Double.isFinite(budgetMb) ? budgetMb : 0.0);
        this.usedMb = Math.max(0.0, Double.isFinite(usedMb) ? usedMb : 0.0);
        this.source = source != null ? source : Source.ESTIMATE;
    }

    public boolean isMeasured() {
        return this.source != Source.ESTIMATE && this.budgetMb > 1.0;
    }

    public double usageRatio() {
        return this.budgetMb > 1.0 ? this.usedMb / this.budgetMb : 0.0;
    }

    public double freeHeadroomMb() {
        return Math.max(0.0, this.budgetMb - this.usedMb);
    }

    public boolean isReliableTotal() {
        return this.totalMb > 1.0;
    }

    public static VramSnapshot maxPeak(VramSnapshot a, VramSnapshot b) {
        if (a == null) return b;
        if (b == null) return a;
        if (a.isMeasured() && !b.isMeasured()) return a;
        if (b.isMeasured() && !a.isMeasured()) return b;
        return b.usedMb >= a.usedMb ? b : a;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT,
                "VramSnapshot[%.0f/%.0fMB (total=%.0fMB, src=%s)]",
                usedMb, budgetMb, totalMb, source);
    }
}
