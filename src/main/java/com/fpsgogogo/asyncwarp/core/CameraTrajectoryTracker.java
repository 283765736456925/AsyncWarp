package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.input.MovementInputProbe;
import net.minecraft.client.Camera;
//? if >=1.21 {
import net.minecraft.client.DeltaTracker;
//?} else {
/*import net.minecraft.client.Timer;
*///?}
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import java.util.List;

/**
 * Lock-free 6DoF camera position & view-bobbing trajectory tracker.
 *
 * Improvements over naive [0,1] clamping:
 *  - PLL-filtered tick origin clock driven by DeltaTracker.Timer#advanceTime timestamps
 *    (eliminates integer-ms Util.getMillis() +-1ms velocity sawtooth and anchorToRenderedCamera backward lurches).
 *  - Bounded tick-overdue continuation (exact linear up to alpha=1.45, smooth asymptotic cap at 1.70)
 *    so 10-18ms shader CPU render frames never freeze walking movement for multiple 165Hz frames.
 *  - Exponential seam-error decay (tau=14ms) across tick updates for C0-continuous velocity transitions.
 *  - Exact 165Hz GameRenderer.bobView evaluation so pure walking stays buttery smooth at full refresh rate.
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
        // Collision-clamped next-tick vertical displacement for smooth airborne overdue continuation
        // (strictly 0.0 while onGround so stairs/slabs/landings never overshoot or dip below floor)
        public final double nextDy;
        // Signed collision-checked max vertical overdue displacement (0.0 while onGround)
        public final double maxOverDy;

        // C0 seam-error decay state (absorbs tick-boundary acceleration / velocity mismatch smoothly)
        public final double seamErrX;
        public final double seamErrY;
        public final double seamErrZ;
        public final long seamStartNanos;
        public final boolean hasSeamErr;
        public final double seamTauNs;
        public final long seamCutoffNs;
        public final boolean flying;
        public final double tickSpeedBlocks;

        // View bobbing state matching Player walkDist/bob fields for 165Hz bobView interpolation
        public final boolean bobViewEnabled;
        public final float walkDistO;
        public final float walkDist;
        public final float oBob;
        public final float bob;

        // Dynamic FOV modifier state matching GameRenderer.oldFov/fov (sprinting, speed, bow, flying, etc.)
        public final boolean hasFov;
        public final float fovOld;
        public final float fovCurr;
        public final float fovNext;

        // Camera offset embedded in prev/curr at capture time (used to avoid unnecessary republishes)
        final double offX;
        final double offY;
        final double offZ;

        public Snapshot(
                boolean valid,
                boolean frozen,
                long continuityEpoch,
                long tickOriginNanos,
                double tickPeriodNanos,
                double prevX, double prevY, double prevZ,
                double currX, double currY, double currZ
        ) {
            this(valid, frozen, continuityEpoch, tickOriginNanos, tickPeriodNanos,
                    prevX, prevY, prevZ, currX, currY, currZ, 0.0, 0.0,
                    0.0, 0.0, 0.0, 0L, false, SEAM_TAU_NS_MIN, SEAM_CUTOFF_NS_DEFAULT,
                    false, Math.sqrt(sq(currX - prevX) + sq(currY - prevY) + sq(currZ - prevZ)),
                    false, 0.0f, 0.0f, 0.0f, 0.0f,
                    false, 1.0f, 1.0f, 1.0f,
                    0.0, 0.0, 0.0);
        }

        public Snapshot(
                boolean valid,
                boolean frozen,
                long continuityEpoch,
                long tickOriginNanos,
                double tickPeriodNanos,
                double prevX, double prevY, double prevZ,
                double currX, double currY, double currZ,
                double nextDy,
                double seamErrX, double seamErrY, double seamErrZ,
                long seamStartNanos,
                boolean hasSeamErr,
                boolean bobViewEnabled,
                float walkDistO, float walkDist,
                float oBob, float bob,
                boolean hasFov,
                float fovOld, float fovCurr, float fovNext,
                double offX, double offY, double offZ
        ) {
            this(valid, frozen, continuityEpoch, tickOriginNanos, tickPeriodNanos,
                    prevX, prevY, prevZ, currX, currY, currZ,
                    nextDy, nextDy,
                    seamErrX, seamErrY, seamErrZ, seamStartNanos, hasSeamErr,
                    SEAM_TAU_NS_MIN, SEAM_CUTOFF_NS_DEFAULT,
                    false, Math.sqrt(sq(currX - prevX) + sq(currY - prevY) + sq(currZ - prevZ)),
                    bobViewEnabled, walkDistO, walkDist, oBob, bob,
                    hasFov, fovOld, fovCurr, fovNext,
                    offX, offY, offZ);
        }

        public Snapshot(
                boolean valid,
                boolean frozen,
                long continuityEpoch,
                long tickOriginNanos,
                double tickPeriodNanos,
                double prevX, double prevY, double prevZ,
                double currX, double currY, double currZ,
                double nextDy,
                double maxOverDy,
                double seamErrX, double seamErrY, double seamErrZ,
                long seamStartNanos,
                boolean hasSeamErr,
                double seamTauNs,
                long seamCutoffNs,
                boolean flying,
                double tickSpeedBlocks,
                boolean bobViewEnabled,
                float walkDistO, float walkDist,
                float oBob, float bob,
                boolean hasFov,
                float fovOld, float fovCurr, float fovNext,
                double offX, double offY, double offZ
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
            this.nextDy = nextDy;
            this.maxOverDy = maxOverDy;
            this.seamErrX = seamErrX;
            this.seamErrY = seamErrY;
            this.seamErrZ = seamErrZ;
            this.seamStartNanos = seamStartNanos;
            this.hasSeamErr = hasSeamErr;
            this.seamTauNs = seamTauNs;
            this.seamCutoffNs = seamCutoffNs;
            this.flying = flying;
            this.tickSpeedBlocks = tickSpeedBlocks;
            this.bobViewEnabled = bobViewEnabled;
            this.walkDistO = walkDistO;
            this.walkDist = walkDist;
            this.oBob = oBob;
            this.bob = bob;
            this.hasFov = hasFov;
            this.fovOld = fovOld;
            this.fovCurr = fovCurr;
            this.fovNext = fovNext;
            this.offX = offX;
            this.offY = offY;
            this.offZ = offZ;
        }

        /**
         * Bounded intra-tick + tick-overdue alpha for horizontal (XZ) motion & walkDist:
         *  - <= 0.0: 0.0
         *  - (0.0, 1.45]: exact linear continuation (covers up to +22.5ms overdue tick during heavy CPU frames)
         *  - > 1.45: smooth asymptotic saturation approaching 1.70 (+35ms max)
         */
        public double computeEffectiveAlpha(long sampleNanos) {
            if (tickPeriodNanos <= 1.0) {
                return 1.0;
            }
            return computeEffectiveAlphaFromRaw((sampleNanos - tickOriginNanos) / tickPeriodNanos);
        }

        /**
         * Strictly clamped [0, 1] intra-tick alpha for vertical (Y) motion.
         * Minecraft stairs, slabs, and step-assist apply discrete single-tick Y jumps (+0.5 / +1.0 blocks)
         * followed by flat treads (dy = 0). Extrapolating Y past 1.0 overshoots the step by +0.22..+0.70 blocks
         * and then snaps back down on the next tick, causing violent vertical pogo-stick jitter on stairs
         * and floor-dipping on landings.
         */
        public double computeVerticalAlpha(long sampleNanos) {
            if (tickPeriodNanos <= 1.0) {
                return 1.0;
            }
            double raw = (sampleNanos - tickOriginNanos) / tickPeriodNanos;
            return Math.max(0.0, Math.min(1.0, raw));
        }

        static double evalHeldCurve(double raw, double lin, double cap) {
            if (raw <= 0.0) {
                return 0.0;
            }
            if (raw <= lin) {
                return raw;
            }
            double span = cap - lin;
            return lin + span * (1.0 - Math.exp(-(raw - lin) / span));
        }

        static double evalHeldCurveDeriv(double raw, double lin, double cap) {
            if (raw <= 0.0) {
                return 0.0;
            }
            if (raw <= lin) {
                return 1.0;
            }
            double span = cap - lin;
            return Math.exp(-(raw - lin) / span);
        }

        public static double computeEffectiveAlphaFromRaw(
                double raw,
                boolean flying,
                boolean probeActive,
                boolean moveKeyHeld,
                double releaseRaw
        ) {
            if (raw <= 0.0) {
                return 0.0;
            }
            if (raw <= 1.0) {
                return raw;
            }
            if (!probeActive) {
                return evalHeldCurve(raw, LEGACY_LIN, LEGACY_CAP);
            }
            double lin = flying ? FLY_HELD_LIN : GROUND_HELD_LIN;
            double cap = flying ? FLY_HELD_CAP : GROUND_HELD_CAP;
            if (moveKeyHeld && !(releaseRaw > 1.0)) {
                return evalHeldCurve(raw, lin, cap);
            }
            double r0 = Math.max(1.0, releaseRaw > 1.0 ? releaseRaw : 1.0);
            if (raw <= r0) {
                return evalHeldCurve(raw, lin, cap);
            }
            double a0 = evalHeldCurve(r0, lin, cap);
            double v0 = evalHeldCurveDeriv(r0, lin, cap);
            double tauDecay = flying ? FLY_RELEASE_TAU : GROUND_RELEASE_TAU;
            double maxExtra = Math.max(0.0, Math.min(v0 * tauDecay, cap - a0));
            if (maxExtra <= 1e-6) {
                return a0;
            }
            double effTau = maxExtra / Math.max(v0, 1e-6);
            return a0 + maxExtra * (1.0 - Math.exp(-(raw - r0) / effTau));
        }

        static double computeEffectiveAlphaFromRaw(double raw) {
            return evalHeldCurve(raw, LEGACY_LIN, LEGACY_CAP);
        }

        static double evalVertical(double prevY, double currY, double nextDy, double maxOverDy, double raw, double alphaXZ) {
            if (raw <= 1.0) {
                double alphaY = Math.max(0.0, raw);
                return prevY + (currY - prevY) * alphaY;
            }
            // When onGround (stairs/slabs/landings), nextDy == 0.0 -> strictly clamped to currY.
            // When airborne (jumping/falling), smoothly continues along MC's collision-clamped next-tick vy
            // capped by collision-checked maxOverDy so VBlank lead / overdue ticks never cause freezes or clips.
            double alphaOver = Math.max(0.0, alphaXZ - 1.0);
            double dy = nextDy * alphaOver;
            if (nextDy >= 0.0) {
                dy = Math.min(dy, Math.max(0.0, maxOverDy));
            } else {
                dy = Math.max(dy, Math.min(0.0, maxOverDy));
            }
            return currY + dy;
        }

        /** Evaluates live interpolated camera world position at timestamp `sampleNanos` (zero allocation). */
        public void samplePosition(long sampleNanos, double[] outXyz) {
            samplePosition(sampleNanos, false, false, 0L, outXyz);
        }

        /** Evaluates live interpolated camera world position using real-time movement key probe state (zero allocation). */
        public void samplePosition(
                long sampleNanos,
                boolean probeActive,
                boolean moveKeyHeld,
                long lastMoveReleaseNanos,
                double[] outXyz
        ) {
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
            double raw = (sampleNanos - tickOriginNanos) / tickPeriodNanos;
            double releaseRaw = (probeActive && lastMoveReleaseNanos > 0L)
                    ? ((lastMoveReleaseNanos - tickOriginNanos) / tickPeriodNanos)
                    : Double.NEGATIVE_INFINITY;
            double alphaXZ = computeEffectiveAlphaFromRaw(raw, flying, probeActive, moveKeyHeld, releaseRaw);
            double x = prevX + (currX - prevX) * alphaXZ;
            double y = evalVertical(prevY, currY, nextDy, maxOverDy, raw, alphaXZ);
            double z = prevZ + (currZ - prevZ) * alphaXZ;

            if (hasSeamErr) {
                long dt = sampleNanos - seamStartNanos;
                if (dt < seamCutoffNs) {
                    double decay = (dt <= 0L) ? 1.0 : Math.exp(-(double) dt / seamTauNs);
                    x += seamErrX * decay;
                    y += seamErrY * decay;
                    z += seamErrZ * decay;
                }
            }

            outXyz[0] = x;
            outXyz[1] = y;
            outXyz[2] = z;
        }

        /**
         * Evaluates Minecraft 1.21.1's exact GameRenderer.bobView(PoseStack, partialTick) matrix
         * at timestamp `sampleNanos` (zero heap allocations).
         * Returns true if a non-zero bobView transform was written; false if identity.
         */
        public boolean sampleBobViewMatrix(long sampleNanos, Matrix4f dest) {
            if (!valid || !bobViewEnabled || frozen || tickPeriodNanos <= 1.0) {
                dest.identity();
                return false;
            }
            float alphaWalk = (float) computeEffectiveAlpha(sampleNanos);
            double rawAlpha = (sampleNanos - tickOriginNanos) / tickPeriodNanos;
            float alphaBob = (float) Math.max(0.0, Math.min(1.0, rawAlpha));
            return buildBobViewMatrix(walkDistO, walkDist, oBob, bob, alphaWalk, alphaBob, dest);
        }

        /**
         * Evaluates Minecraft 1.21.1's dynamic FOV modifier (GameRenderer.oldFov -> fov -> predicted nextFov)
         * smoothly at timestamp `sampleNanos` (165Hz FOV effect frame interpolation).
         */
        public float sampleFovModifier(long sampleNanos) {
            if (!valid || !hasFov) {
                return 1.0f;
            }
            if (frozen || tickPeriodNanos <= 1.0) {
                return fovCurr;
            }
            double raw = (sampleNanos - tickOriginNanos) / tickPeriodNanos;
            if (raw <= 1.0) {
                float a = (float) Math.max(0.0, raw);
                return fovOld + (fovCurr - fovOld) * a;
            }
            double alphaXZ = computeEffectiveAlphaFromRaw(raw);
            float alphaOver = (float) Math.min(0.70, Math.max(0.0, alphaXZ - 1.0));
            return fovCurr + (fovNext - fovCurr) * alphaOver;
        }
    }

    /**
     * Single-source-of-truth MC 1.21.1 GameRenderer.bobView(PoseStack, partialTick) matrix builder.
     * Matches both Vanilla projection-space bobView and Iris MixinModelViewBobbing model-view bobView.
     */
    public static boolean buildBobViewMatrix(
            float walkDistO,
            float walkDist,
            float oBob,
            float bob,
            float alphaWalk,
            float alphaBob,
            Matrix4f dest
    ) {
        float f = Math.max(-2.0f, Math.min(2.0f, walkDist - walkDistO));
        float f1 = -(walkDist + f * alphaWalk);
        float f2 = oBob + (bob - oBob) * alphaBob;
        if (Math.abs(f2) < 1e-6f) {
            dest.identity();
            return false;
        }
        float pi = (float) Math.PI;
        float sinF1 = Mth.sin(f1 * pi);
        float cosF1 = Mth.cos(f1 * pi);
        float cosPitch = Mth.cos(f1 * pi - 0.2f);
        float tx = sinF1 * f2 * 0.5f;
        float ty = -Math.abs(cosF1 * f2);
        float rollRad = (sinF1 * f2 * 3.0f) * (pi / 180.0f);
        float pitchRad = (Math.abs(cosPitch * f2) * 5.0f) * (pi / 180.0f);
        dest.identity().translate(tx, ty, 0.0f).rotateZ(rollRad).rotateX(pitchRad);
        return true;
    }

    private static final double TELEPORT_JUMP_SQ = 16.0; // > 4 blocks in 1 tick => discontinuity
    private static final double SEAM_MIN_ERR = 0.8;
    private static final double SEAM_MAX_ERR_CAP = 3.5;
    private static final double SEAM_TAU_NS_MIN = 14_000_000.0;
    private static final double SEAM_TAU_NS_MAX = 26_000_000.0;
    private static final long SEAM_CUTOFF_NS_DEFAULT = 120_000_000L;
    private static final long PLL_RELOCK_NS = 8_000_000L;

    private static final double LEGACY_LIN = 1.45;
    private static final double LEGACY_CAP = 1.70;
    private static final double GROUND_HELD_LIN = 1.55;
    private static final double GROUND_HELD_CAP = 1.95;
    private static final double FLY_HELD_LIN = 1.90;
    private static final double FLY_HELD_CAP = 2.70;
    private static final double GROUND_RELEASE_TAU = 0.22;
    private static final double FLY_RELEASE_TAU = 0.45;

    public static double computeDynamicSeamMaxDist(double speedRefBlocksPerTick) {
        return Math.min(SEAM_MAX_ERR_CAP, Math.max(SEAM_MIN_ERR, speedRefBlocksPerTick * 2.0));
    }

    public static double computeAdaptiveSeamTauNs(double errDist) {
        double t = Math.max(0.0, Math.min(1.0, (errDist - 0.35) / 2.0));
        return SEAM_TAU_NS_MIN + t * (SEAM_TAU_NS_MAX - SEAM_TAU_NS_MIN);
    }

    public static long computeNextFilteredOrigin(
            boolean hasFilteredOrigin,
            long prevFilteredOriginNs,
            double prevPeriodNs,
            double periodNs,
            long nowNs,
            int remainingTicksAfterThis,
            boolean frozen,
            boolean discontinuity
    ) {
        long stepNs = Math.round(periodNs);
        long remOffsetNs = Math.max(0, remainingTicksAfterThis) * stepNs;
        if (!hasFilteredOrigin || Math.abs(periodNs - prevPeriodNs) > 100_000.0 || frozen || discontinuity) {
            return nowNs - remOffsetNs;
        }
        long nextOrigin = prevFilteredOriginNs + stepNs;
        long projectedFinalOrigin = nextOrigin + remOffsetNs;
        if (Math.abs(projectedFinalOrigin - nowNs) > Math.round(periodNs * 1.5)) {
            nextOrigin = nowNs - remOffsetNs;
        }
        if (nextOrigin > nowNs) {
            nextOrigin = nowNs;
        }
        return nextOrigin;
    }

    private volatile Snapshot latest = new Snapshot(false, true, 0L, 0L, 50_000_000.0, 0, 0, 0, 0, 0, 0);
    private volatile MovementInputProbe movementProbe = null;

    private long epoch = 1L;
    private ClientLevel lastLevel = null;
    private Entity lastEntity = null;
    private boolean lastWasDetached = false;
    private double lastCurrX = 0.0;
    private double lastCurrY = 0.0;
    private double lastCurrZ = 0.0;
    private double lastTickSpeedBlocks = 0.0;
    private boolean hasLastPos = false;

    // PLL-filtered tick origin clock
    private boolean hasFilteredOrigin = false;
    private long filteredOriginNanos = 0L;
    private double lastPeriodNs = 50_000_000.0;
    private long pendingAdvanceNs = 0L;
    private long prevAdvanceMs = Long.MIN_VALUE;
    private boolean pendingAdvanceFresh = false;
    private int pendingTicksRemaining = 0;

    // Mod-injected camera offset relative to entity eye position (preserved without touching tick clock!)
    private double camOffsetX = 0.0;
    private double camOffsetY = 0.0;
    private double camOffsetZ = 0.0;

    // Mirrors net.minecraft.client.Camera#tick() eye-height smoothing
    private float eyeHeight = 0.0f;
    private float eyeHeightOld = 0.0f;

    // Mirrors net.minecraft.client.renderer.GameRenderer#tickFov() dynamic FOV modifier
    private boolean hasTrackedFov = false;
    private float trackedFovOld = 1.0f;
    private float trackedFovCurr = 1.0f;
    private float trackedFovNext = 1.0f;

    // Scratch buffer (RenderThread only) for seam-error computation
    private final double[] seamScratch = new double[3];

    public void onFovTicked(float oldFov, float currFov, float targetFov) {
        if (!Float.isFinite(oldFov) || !Float.isFinite(currFov) || currFov <= 0.05f) {
            return;
        }
        float nextFov = currFov + (targetFov - currFov) * 0.5f;
        if (nextFov > 1.5f) nextFov = 1.5f;
        if (nextFov < 0.1f) nextFov = 0.1f;
        this.trackedFovOld = oldFov;
        this.trackedFovCurr = currFov;
        this.trackedFovNext = nextFov;
        this.hasTrackedFov = true;
    }

    public void setMovementProbe(MovementInputProbe probe) {
        this.movementProbe = probe;
    }

    public void bumpContinuityEpoch() {
        epoch++;
        hasLastPos = false;
        hasFilteredOrigin = false;
        lastTickSpeedBlocks = 0.0;
        camOffsetX = 0.0;
        camOffsetY = 0.0;
        camOffsetZ = 0.0;
        Snapshot s = latest;
        latest = new Snapshot(false, true, epoch, s.tickOriginNanos, s.tickPeriodNanos,
                s.currX, s.currY, s.currZ, s.currX, s.currY, s.currZ);
    }

    /** Records the exact wall-clock instant when DeltaTracker.Timer#advanceTime executed in runTick. */
    public void onTimerAdvanced(long timeMs, long nowNanos, int ticks) {
        this.pendingAdvanceNs = nowNanos;
        this.pendingAdvanceFresh = (timeMs != this.prevAdvanceMs || ticks > 0);
        this.prevAdvanceMs = timeMs;
        this.pendingTicksRemaining = Math.max(0, Math.min(10, ticks));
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

        if (this.pendingTicksRemaining > 0) {
            this.pendingTicksRemaining--;
        }
        publishTickSnapshot(mc, level, entity, System.nanoTime(), switched, this.pendingTicksRemaining);
    }

    /**
     * Called at the end of runTick's tick loop (before rendering) to gently PLL-lock tickOriginNanos
     * to DeltaTracker without introducing +-1ms integer-millisecond velocity sawtooth.
     */
    //? if >=1.21 {
    public void syncPhase(Minecraft mc, DeltaTracker timer) {
    //?} else {
    /*public void syncPhase(Minecraft mc, Timer timer) {
    *///?}
        ClientLevel level = mc.level;
        Entity entity = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
        if (level == null || entity == null) {
            return;
        }

        Snapshot cur = this.latest;
        boolean detached = !mc.options.getCameraType().isFirstPerson();
        boolean frozen = mc.isPaused()
                || mc.screen != null
                || detached
                //? if >=1.21 {
                || level.tickRateManager().isEntityFrozen(entity);
                //?} else {
                /*;
                *///?}
        boolean bobEnabled = mc.options.bobView().get() && !detached && (entity instanceof Player);

        boolean stateChanged = !cur.valid
                || detached != lastWasDetached
                || frozen != cur.frozen
                || bobEnabled != cur.bobViewEnabled;

        if (!stateChanged && !pendingAdvanceFresh) {
            // Zero-allocation fast exit during skipped loops
            this.pendingTicksRemaining = 0;
            return;
        }

        long nowNs = System.nanoTime();
        this.pendingTicksRemaining = 0;

        if (detached != lastWasDetached) {
            lastWasDetached = detached;
            bumpContinuityEpoch();
            cur = this.latest;
        }

        //? if >=1.21 {
        double msPerTick = Math.max(10.0, level.tickRateManager().millisecondsPerTick());
        //?} else {
        /*double msPerTick = 50.0;
        *///?}
        double periodNs = msPerTick * 1_000_000.0;
        //? if >=1.21 {
        float residual = timer != null ? timer.getGameTimeDeltaPartialTick(true) : 0.0f;
        //?} else {
        /*float residual = timer != null ? timer.partialTick : 0.0f;
        *///?}
        if (residual < 0.0f) residual = 0.0f;
        else if (residual > 1.0f) residual = 1.0f;

        if (pendingAdvanceFresh) {
            long rawOriginNs = pendingAdvanceNs - Math.round(residual * periodNs);
            if (!hasFilteredOrigin
                    || Math.abs(periodNs - lastPeriodNs) > 100_000.0
                    || frozen
                    || Math.abs(rawOriginNs - filteredOriginNanos) > PLL_RELOCK_NS) {
                filteredOriginNanos = rawOriginNs;
                hasFilteredOrigin = true;
            } else {
                // Gentle 12% PLL correction removes drift while filtering +-1ms Util.getMillis() jitter
                filteredOriginNanos += Math.round((rawOriginNs - filteredOriginNanos) * 0.12);
            }
            lastPeriodNs = periodNs;
            pendingAdvanceFresh = false;
        } else if (!hasFilteredOrigin) {
            filteredOriginNanos = nowNs - Math.round(residual * periodNs);
            hasFilteredOrigin = true;
            lastPeriodNs = periodNs;
        }

        double px = entity.xo + camOffsetX;
        double py = entity.yo + eyeHeightOld + camOffsetY;
        double pz = entity.zo + camOffsetZ;
        double cx = entity.getX() + camOffsetX;
        double cy = entity.getY() + eyeHeight + camOffsetY;
        double cz = entity.getZ() + camOffsetZ;

        boolean flying = (entity instanceof Player pl) && (pl.getAbilities().flying || pl.isFallFlying());
        double stepSq = sq(cx - px) + sq(cy - py) + sq(cz - pz);
        boolean teleported = stepSq > TELEPORT_JUMP_SQ;
        double tickSpeed = teleported ? 0.0 : Math.sqrt(stepSq);
        if (teleported) {
            px = cx;
            py = cy;
            pz = cz;
        }

        float wdo = 0.0f, wd = 0.0f, ob = 0.0f, b = 0.0f;
        if (bobEnabled) {
            Player pl = (Player) entity;
            wdo = pl.walkDistO;
            wd = pl.walkDist;
            ob = pl.oBob;
            b = pl.bob;
        }

        boolean originShifted = cur.valid && Math.abs(filteredOriginNanos - cur.tickOriginNanos) > 1_000_000L;
        boolean basePosShifted = cur.valid && (
                sq(px - cur.prevX) + sq(py - cur.prevY) + sq(pz - cur.prevZ)
                        + sq(cx - cur.currX) + sq(cy - cur.currY) + sq(cz - cur.currZ)) > 1e-8;

        double nextDy = (!frozen && cur.continuityEpoch == epoch && !entity.onGround()) ? cur.nextDy : 0.0;
        double maxOverDy = (!frozen && cur.continuityEpoch == epoch && !entity.onGround()) ? cur.maxOverDy : 0.0;

        boolean keepSeam = cur.hasSeamErr && cur.continuityEpoch == epoch && !frozen;
        double errX = keepSeam ? cur.seamErrX : 0.0;
        double errY = keepSeam ? cur.seamErrY : 0.0;
        double errZ = keepSeam ? cur.seamErrZ : 0.0;
        long seamStartNs = keepSeam ? cur.seamStartNanos : 0L;
        boolean hasSeam = keepSeam;
        double seamTauNs = keepSeam ? cur.seamTauNs : SEAM_TAU_NS_MIN;
        long seamCutoffNs = keepSeam ? cur.seamCutoffNs : SEAM_CUTOFF_NS_DEFAULT;

        if (!frozen && !teleported && cur.valid && !cur.frozen && cur.continuityEpoch == epoch
                && (originShifted || basePosShifted)) {
            MovementInputProbe probe = this.movementProbe;
            boolean probeActive = probe != null && probe.hasPolled();
            boolean moveKeyHeld = probeActive && probe.getLastPolledHorizontalHeld();
            long lastReleaseNs = probeActive ? probe.getLastHorizontalReleaseNanos() : 0L;

            cur.samplePosition(nowNs, probeActive, moveKeyHeld, lastReleaseNs, seamScratch);
            double newRawAlpha = (nowNs - filteredOriginNanos) / periodNs;
            double releaseRaw = (probeActive && lastReleaseNs > 0L)
                    ? ((lastReleaseNs - filteredOriginNanos) / periodNs)
                    : Double.NEGATIVE_INFINITY;
            double newAlphaXZ = Snapshot.computeEffectiveAlphaFromRaw(newRawAlpha, flying, probeActive, moveKeyHeld, releaseRaw);
            double newBaseX = px + (cx - px) * newAlphaXZ;
            double newBaseY = Snapshot.evalVertical(py, cy, nextDy, maxOverDy, newRawAlpha, newAlphaXZ);
            double newBaseZ = pz + (cz - pz) * newAlphaXZ;
            double dx = seamScratch[0] - newBaseX;
            double dy = seamScratch[1] - newBaseY;
            double dz = seamScratch[2] - newBaseZ;
            double errSq = dx * dx + dy * dy + dz * dz;
            double maxSeamDist = computeDynamicSeamMaxDist(Math.max(tickSpeed, lastTickSpeedBlocks));
            if (errSq > 1e-10 && errSq < maxSeamDist * maxSeamDist) {
                errX = dx;
                errY = dy;
                errZ = dz;
                hasSeam = true;
                seamStartNs = nowNs;
                seamTauNs = computeAdaptiveSeamTauNs(Math.sqrt(errSq));
                seamCutoffNs = Math.round(seamTauNs * 8.5);
            } else {
                errX = 0.0;
                errY = 0.0;
                errZ = 0.0;
                hasSeam = false;
                seamStartNs = 0L;
                seamTauNs = SEAM_TAU_NS_MIN;
                seamCutoffNs = SEAM_CUTOFF_NS_DEFAULT;
            }
        }

        this.latest = new Snapshot(
                true, frozen, epoch, filteredOriginNanos, periodNs,
                px, py, pz, cx, cy, cz,
                nextDy, maxOverDy,
                errX, errY, errZ, seamStartNs, hasSeam, seamTauNs, seamCutoffNs,
                flying, tickSpeed,
                bobEnabled, wdo, wd, ob, b,
                hasTrackedFov, trackedFovOld, trackedFovCurr, trackedFovNext,
                camOffsetX, camOffsetY, camOffsetZ
        );
    }

    /**
     * Called when the world camera is actually captured in renderLevel.
     * IMPORTANT: NEVER overwrites tickOriginNanos/filteredOriginNanos (which previously caused backward
     * camera lurches on every World frame). Only tracks external mod camera-position offsets relative to eye.
     */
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

        double basePx = entity.xo;
        double basePy = entity.yo + eyeHeightOld;
        double basePz = entity.zo;
        double baseCx = entity.getX();
        double baseCy = entity.getY() + eyeHeight;
        double baseCz = entity.getZ();

        double interpX = basePx + (baseCx - basePx) * partialTick;
        double interpY = basePy + (baseCy - basePy) * partialTick;
        double interpZ = basePz + (baseCz - basePz) * partialTick;
        double offX = camera.getPosition().x - interpX;
        double offY = camera.getPosition().y - interpY;
        double offZ = camera.getPosition().z - interpZ;
        if (Math.abs(offX) + Math.abs(offY) + Math.abs(offZ) >= 2.0) {
            return;
        }

        camOffsetX = offX;
        camOffsetY = offY;
        camOffsetZ = offZ;

        Snapshot cur = this.latest;
        if (!cur.valid) {
            return;
        }
        if (Math.abs(offX - cur.offX) + Math.abs(offY - cur.offY) + Math.abs(offZ - cur.offZ) <= 1e-4) {
            return;
        }

        double dOx = offX - cur.offX;
        double dOy = offY - cur.offY;
        double dOz = offZ - cur.offZ;
        this.latest = new Snapshot(
                cur.valid, cur.frozen, cur.continuityEpoch, cur.tickOriginNanos, cur.tickPeriodNanos,
                cur.prevX + dOx, cur.prevY + dOy, cur.prevZ + dOz,
                cur.currX + dOx, cur.currY + dOy, cur.currZ + dOz,
                cur.nextDy, cur.maxOverDy,
                cur.seamErrX, cur.seamErrY, cur.seamErrZ, cur.seamStartNanos, cur.hasSeamErr,
                cur.seamTauNs, cur.seamCutoffNs,
                cur.flying, cur.tickSpeedBlocks,
                cur.bobViewEnabled, cur.walkDistO, cur.walkDist, cur.oBob, cur.bob,
                cur.hasFov, cur.fovOld, cur.fovCurr, cur.fovNext,
                offX, offY, offZ
        );
    }

    private void publishTickSnapshot(
            Minecraft mc, ClientLevel level, Entity entity, long nowNs, boolean switched, int remainingAfterThis
    ) {
        boolean detached = !mc.options.getCameraType().isFirstPerson();
        if (detached != lastWasDetached) {
            lastWasDetached = detached;
            bumpContinuityEpoch();
        }

        Snapshot old = this.latest;

        double rawPx = entity.xo;
        double rawPy = entity.yo + eyeHeightOld;
        double rawPz = entity.zo;
        double rawCx = entity.getX();
        double rawCy = entity.getY() + eyeHeight;
        double rawCz = entity.getZ();

        // Detect teleports or large discontinuities
        boolean discontinuity = switched;
        double stepSq = sq(rawCx - rawPx) + sq(rawCy - rawPy) + sq(rawCz - rawPz);
        if (stepSq > TELEPORT_JUMP_SQ) {
            epoch++;
            rawPx = rawCx;
            rawPy = rawCy;
            rawPz = rawCz;
            hasLastPos = false;
            discontinuity = true;
        } else if (hasLastPos) {
            double seamSq = sq(rawPx - lastCurrX) + sq(rawPy - lastCurrY) + sq(rawPz - lastCurrZ);
            if (seamSq > TELEPORT_JUMP_SQ) {
                epoch++;
                discontinuity = true;
            }
        }
        lastCurrX = rawCx;
        lastCurrY = rawCy;
        lastCurrZ = rawCz;
        hasLastPos = true;

        boolean frozen = mc.isPaused()
                || mc.screen != null
                || detached
                //? if >=1.21 {
                || level.tickRateManager().isEntityFrozen(entity);
                //?} else {
                /*;
                *///?}

        boolean flying = (entity instanceof Player pl) && (pl.getAbilities().flying || pl.isFallFlying());
        double tickSpeedBlocks = discontinuity ? 0.0 : Math.sqrt(stepSq);

        //? if >=1.21 {
        double msPerTick = Math.max(10.0, level.tickRateManager().millisecondsPerTick());
        //?} else {
        /*double msPerTick = 50.0;
        *///?}
        double periodNs = msPerTick * 1_000_000.0;

        filteredOriginNanos = computeNextFilteredOrigin(
                hasFilteredOrigin, filteredOriginNanos, lastPeriodNs, periodNs,
                nowNs, remainingAfterThis, frozen, discontinuity);
        hasFilteredOrigin = true;
        lastPeriodNs = periodNs;

        double px = rawPx + camOffsetX;
        double py = rawPy + camOffsetY;
        double pz = rawPz + camOffsetZ;
        double cx = rawCx + camOffsetX;
        double cy = rawCy + camOffsetY;
        double cz = rawCz + camOffsetZ;

        // Predict collision-clamped next-tick vertical displacement when genuinely airborne.
        // While onGround() is true (walking, stairs, slabs, landing), nextDy & maxOverDy stay 0.0 so Y never overshoots.
        double nextDy = 0.0;
        double maxOverDy = 0.0;
        if (!discontinuity && !frozen && !entity.onGround()) {
            double vy = entity.getDeltaMovement().y;
            if (Double.isFinite(vy) && Math.abs(vy) > 1e-5) {
                vy = Math.max(-3.0, Math.min(2.0, vy));
                double maxOverTicks = flying ? 1.7 : 0.95;
                // Clamp against world blocks directly below/above so pre-landing/ceiling continuation never clips
                Vec3 clamped = Entity.collideBoundingBox(
                        entity, new Vec3(0.0, vy * maxOverTicks, 0.0), entity.getBoundingBox(), level, List.of());
                maxOverDy = clamped.y;
                nextDy = (vy >= 0.0)
                        ? Math.min(vy, Math.max(0.0, maxOverDy))
                        : Math.max(vy, Math.min(0.0, maxOverDy));
            }
        }

        // Compute C0 seam error between previous live displayed position and new base trajectory at nowNs
        double errX = 0.0, errY = 0.0, errZ = 0.0;
        boolean hasSeam = false;
        double seamTauNs = SEAM_TAU_NS_MIN;
        long seamCutoffNs = SEAM_CUTOFF_NS_DEFAULT;
        if (!discontinuity && !frozen && old.valid && !old.frozen && old.continuityEpoch == epoch) {
            MovementInputProbe probe = this.movementProbe;
            boolean probeActive = probe != null && probe.hasPolled();
            boolean moveKeyHeld = probeActive && probe.getLastPolledHorizontalHeld();
            long lastReleaseNs = probeActive ? probe.getLastHorizontalReleaseNanos() : 0L;

            old.samplePosition(nowNs, probeActive, moveKeyHeld, lastReleaseNs, seamScratch);
            double newRawAlpha = (nowNs - filteredOriginNanos) / periodNs;
            double releaseRaw = (probeActive && lastReleaseNs > 0L)
                    ? ((lastReleaseNs - filteredOriginNanos) / periodNs)
                    : Double.NEGATIVE_INFINITY;
            double newAlphaXZ = Snapshot.computeEffectiveAlphaFromRaw(newRawAlpha, flying, probeActive, moveKeyHeld, releaseRaw);
            double newBaseX = px + (cx - px) * newAlphaXZ;
            double newBaseY = Snapshot.evalVertical(py, cy, nextDy, maxOverDy, newRawAlpha, newAlphaXZ);
            double newBaseZ = pz + (cz - pz) * newAlphaXZ;
            double dx = seamScratch[0] - newBaseX;
            double dy = seamScratch[1] - newBaseY;
            double dz = seamScratch[2] - newBaseZ;
            double errSq = dx * dx + dy * dy + dz * dz;
            double maxSeamDist = computeDynamicSeamMaxDist(Math.max(tickSpeedBlocks, lastTickSpeedBlocks));
            if (errSq > 1e-10 && errSq < maxSeamDist * maxSeamDist) {
                errX = dx;
                errY = dy;
                errZ = dz;
                hasSeam = true;
                seamTauNs = computeAdaptiveSeamTauNs(Math.sqrt(errSq));
                seamCutoffNs = Math.round(seamTauNs * 8.5);
            }
        }
        lastTickSpeedBlocks = discontinuity ? 0.0 : tickSpeedBlocks;

        boolean bobEnabled = mc.options.bobView().get() && !detached && (entity instanceof Player);
        float wdo = 0.0f, wd = 0.0f, ob = 0.0f, b = 0.0f;
        if (bobEnabled) {
            Player pl = (Player) entity;
            wdo = pl.walkDistO;
            wd = pl.walkDist;
            ob = pl.oBob;
            b = pl.bob;
        }

        latest = new Snapshot(
                true, frozen, epoch, filteredOriginNanos, periodNs,
                px, py, pz, cx, cy, cz,
                nextDy, maxOverDy,
                errX, errY, errZ, hasSeam ? nowNs : 0L, hasSeam, seamTauNs, seamCutoffNs,
                flying, tickSpeedBlocks,
                bobEnabled, wdo, wd, ob, b,
                hasTrackedFov, trackedFovOld, trackedFovCurr, trackedFovNext,
                camOffsetX, camOffsetY, camOffsetZ
        );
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
