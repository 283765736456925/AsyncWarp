package com.fpsgogogo.asyncwarp.core;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;

/**
 * Lock-free 6DoF camera position trajectory tracker.
 *
 * Updates at the end of every client tick (20Hz) and anchors to Minecraft's exact DeltaTracker
 * sub-tick phase. The 165Hz Vulkan AsyncWarp thread reads an immutable Snapshot and performs
 * strictly bounded intra-tick linear interpolation (alpha clamped to [0, 1] - ZERO cross-tick
 * extrapolation), matching vanilla Minecraft's Camera#setup(partialTick) eye-height & position
 * curve smoothly at 165Hz even while world rendering runs at 10-30 FPS.
 *
 * Also tracks a monotonic continuityEpoch that increments on teleports, dimension changes,
 * camera entity switches, or pause transitions so 6DoF history backfill never ghosts across cuts.
 */
public final class CameraTrajectoryTracker {

    public static final class Snapshot {
        public final boolean valid;
        public final boolean frozen;
        public final long continuityEpoch;
        public final long tickOriginNanos;
        public final double tickPeriodNanos;
        public final double prevX;
        public final double prevY;
        public final double prevZ;
        public final double currX;
        public final double currY;
        public final double currZ;

        public Snapshot(
                boolean valid,
                boolean frozen,
                long continuityEpoch,
                long tickOriginNanos,
                double tickPeriodNanos,
                double prevX, double prevY, double prevZ,
                double currX, double currY, double currZ
        ) {
            this.valid = valid;
            this.frozen = frozen;
            this.continuityEpoch = continuityEpoch;
            this.tickOriginNanos = tickOriginNanos;
            this.tickPeriodNanos = tickPeriodNanos;
            this.prevX = prevX;
            this.prevY = prevY;
            this.prevZ = prevZ;
            this.currX = currX;
            this.currY = currY;
            this.currZ = currZ;
        }

        /** Evaluates live interpolated camera world position at timestamp `nowNanos` (no extrapolation). */
        public void samplePosition(long nowNanos, double[] outXyz) {
            if (!valid) {
                outXyz[0] = 0.0;
                outXyz[1] = 0.0;
                outXyz[2] = 0.0;
                return;
            }
            if (frozen || tickPeriodNanos <= 1.0) {
                outXyz[0] = currX;
                outXyz[1] = currY;
                outXyz[2] = currZ;
                return;
            }
            double alpha = (nowNanos - tickOriginNanos) / tickPeriodNanos;
            if (alpha < 0.0) alpha = 0.0;
            else if (alpha > 1.0) alpha = 1.0;

            outXyz[0] = prevX + (currX - prevX) * alpha;
            outXyz[1] = prevY + (currY - prevY) * alpha;
            outXyz[2] = prevZ + (currZ - prevZ) * alpha;
        }
    }

    private static final double TELEPORT_JUMP_SQ = 16.0; // > 4 blocks in 1 tick => discontinuity

    private volatile Snapshot latest = new Snapshot(false, true, 0L, 0L, 50_000_000.0, 0, 0, 0, 0, 0, 0);

    private long epoch = 1L;
    private ClientLevel lastLevel = null;
    private Entity lastEntity = null;
    private boolean lastWasDetached = false;
    private double lastCurrX = 0.0;
    private double lastCurrY = 0.0;
    private double lastCurrZ = 0.0;
    private boolean hasLastPos = false;

    // Mirrors net.minecraft.client.Camera#tick() eye-height smoothing
    private float eyeHeight = 0.0f;
    private float eyeHeightOld = 0.0f;

    public void bumpContinuityEpoch() {
        epoch++;
        hasLastPos = false;
        Snapshot s = latest;
        latest = new Snapshot(false, true, epoch, s.tickOriginNanos, s.tickPeriodNanos,
                s.currX, s.currY, s.currZ, s.currX, s.currY, s.currZ);
    }

    /** Called once per client tick inside ClientTickEvent.Post. */
    public void onClientTick(Minecraft mc) {
        ClientLevel level = mc.level;
        Entity entity = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
        if (level == null || entity == null) {
            if (lastLevel != null || lastEntity != null) {
                lastLevel = null;
                lastEntity = null;
                bumpContinuityEpoch();
            }
            return;
        }

        boolean switched = (level != lastLevel || entity != lastEntity);
        if (switched) {
            lastLevel = level;
            lastEntity = entity;
            eyeHeight = entity.getEyeHeight();
            eyeHeightOld = eyeHeight;
            bumpContinuityEpoch();
        } else {
            // Exact same smoothing step as Camera#tick()
            eyeHeightOld = eyeHeight;
            eyeHeight = eyeHeight + (entity.getEyeHeight() - eyeHeight) * 0.5f;
        }

        publishSnapshot(mc, level, entity, System.nanoTime());
    }

    /**
     * Called at the end of runTick's tick loop (before rendering) so tickOriginNanos stays
     * phase-locked to Minecraft's exact DeltaTracker residual even on non-tick frames.
     */
    public void syncPhase(Minecraft mc, DeltaTracker timer) {
        ClientLevel level = mc.level;
        Entity entity = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
        if (level == null || entity == null) {
            return;
        }
        publishSnapshot(mc, level, entity, System.nanoTime(), timer);
    }

    /** Called when world camera is actually captured in renderLevel to anchor against any external Camera hooks. */
    public void anchorToRenderedCamera(Minecraft mc, Camera camera, float partialTick) {
        ClientLevel level = mc.level;
        Entity entity = camera.getEntity();
        if (level == null || entity == null) return;

        boolean detached = camera.isDetached();
        if (detached != lastWasDetached) {
            lastWasDetached = detached;
            bumpContinuityEpoch();
        }
        if (detached) {
            return;
        }

        // Re-anchor phase right at capture time so deltaPos is guaranteed ~0 at capture instant
        double msPerTick = Math.max(10.0, level.tickRateManager().millisecondsPerTick());
        double periodNs = msPerTick * 1_000_000.0;
        long nowNs = System.nanoTime();
        boolean frozen = mc.isPaused() || mc.screen != null || level.tickRateManager().isEntityFrozen(entity);

        double px = entity.xo;
        double py = entity.yo + eyeHeightOld;
        double pz = entity.zo;
        double cx = entity.getX();
        double cy = entity.getY() + eyeHeight;
        double cz = entity.getZ();

        // Keep exact alignment if a mod shifted Camera#position slightly (e.g. eye-height init)
        double interpX = px + (cx - px) * partialTick;
        double interpY = py + (cy - py) * partialTick;
        double interpZ = pz + (cz - pz) * partialTick;
        double offX = camera.getPosition().x - interpX;
        double offY = camera.getPosition().y - interpY;
        double offZ = camera.getPosition().z - interpZ;
        if (Math.abs(offX) + Math.abs(offY) + Math.abs(offZ) < 2.0) {
            px += offX;
            py += offY;
            pz += offZ;
            cx += offX;
            cy += offY;
            cz += offZ;
        }

        long originNs = nowNs - Math.round(partialTick * periodNs);
        latest = new Snapshot(true, frozen, epoch, originNs, periodNs, px, py, pz, cx, cy, cz);
    }

    private void publishSnapshot(Minecraft mc, ClientLevel level, Entity entity, long nowNs) {
        publishSnapshot(mc, level, entity, nowNs, mc.getTimer());
    }

    private void publishSnapshot(Minecraft mc, ClientLevel level, Entity entity, long nowNs, DeltaTracker timer) {
        boolean detached = !mc.options.getCameraType().isFirstPerson();
        if (detached != lastWasDetached) {
            lastWasDetached = detached;
            bumpContinuityEpoch();
        }

        double px = entity.xo;
        double py = entity.yo + eyeHeightOld;
        double pz = entity.zo;
        double cx = entity.getX();
        double cy = entity.getY() + eyeHeight;
        double cz = entity.getZ();

        // Detect teleports or large discontinuities
        double stepSq = sq(cx - px) + sq(cy - py) + sq(cz - pz);
        if (stepSq > TELEPORT_JUMP_SQ) {
            epoch++;
            px = cx;
            py = cy;
            pz = cz;
            hasLastPos = false;
        } else if (hasLastPos) {
            double seamSq = sq(px - lastCurrX) + sq(py - lastCurrY) + sq(pz - lastCurrZ);
            if (seamSq > TELEPORT_JUMP_SQ) {
                epoch++;
            }
        }
        lastCurrX = cx;
        lastCurrY = cy;
        lastCurrZ = cz;
        hasLastPos = true;

        boolean frozen = mc.isPaused()
                || mc.screen != null
                || detached
                || level.tickRateManager().isEntityFrozen(entity);

        double msPerTick = Math.max(10.0, level.tickRateManager().millisecondsPerTick());
        double periodNs = msPerTick * 1_000_000.0;
        float residual = timer != null ? timer.getGameTimeDeltaPartialTick(true) : 0.0f;
        if (residual < 0.0f) residual = 0.0f;
        else if (residual > 1.0f) residual = 1.0f;
        long originNs = nowNs - Math.round(residual * periodNs);

        latest = new Snapshot(true, frozen, epoch, originNs, periodNs, px, py, pz, cx, cy, cz);
    }

    public Snapshot getLatest() {
        return latest;
    }

    public long getContinuityEpoch() {
        return epoch;
    }

    private static double sq(double v) {
        return v * v;
    }
}
