package com.fpsgogogo.asyncwarp.core;

import org.joml.Matrix4f;
import org.joml.Quaternionf;

/**
 * Immutable camera, projection, overscan, and input pose snapshot captured at the exact moment
 * a Minecraft world frame is rendered.
 */
public final class FramePose {
    public final long frameIndex;
    public final long renderStartNanos;
    public final long captureNanos;
    public final long continuityEpoch;
    public final boolean warpEligible;
    /** True when world is in worldColor/worldDepth (overscanned) and Hand+HUD is in overlayColor (native). */
    public final boolean hasSeparateOverlay;
    /** Depth validity follows the frame, even when F8 changes mode mid-flight. */
    public boolean depthExported;
    /** True when Iris shader mode extracted shaded hand into overlay and stamped 0.0 depth holes in worldTarget. */
    public volatile boolean hasMaskedHandInWorld = false;
    /** True when an Iris shaderpack pipeline rendered this world frame (enables TAA/FXAA/Bloom silhouette edge decontamination). */
    public volatile boolean irisShaderActive = false;
    /** True when this frame belongs to a benchmark wizard live preview warp (auto-pan or RMB drag). */
    public volatile boolean isPreviewWarp = false;

    // Exact Minecraft Camera orientation (degrees) and position (world coords)
    public final float yawDeg;
    public final float pitchDeg;
    public final float rollDeg;
    public final double posX;
    public final double posY;
    public final double posZ;

    // Exact MC Camera rotation quaternion: camera-space -> world-space
    public final Quaternionf cameraRotation;

    // Viewport, Render Scale & Overscan geometry
    public final int winWidth;
    public final int winHeight;
    public final int baseWorldWidth;
    public final int baseWorldHeight;
    public final int worldWidth;
    public final int worldHeight;
    public final int padX;
    public final int padY;
    public final float scaleX;
    public final float scaleY;

    // Projection matrices:
    //  worldProjWithBob = S_inv * baseProj * bobMat  (exact matrix used to render worldTarget)
    //  baseProjWithBob  = baseProj * bobMat          (exact un-overscanned screen projection)
    public final float nearPlane;
    public final float farPlane;
    public final float projM22;
    public final float projM32;
    public final Matrix4f worldProjWithBob;
    public final Matrix4f invWorldProjWithBob;
    public final Matrix4f baseProjWithBob;
    public final Matrix4f invBaseProjWithBob;
    public final boolean hasFactorizableBob;
    public final Matrix4f capturedBobMat;
    public final Matrix4f baseProjNoBob;

    // Captured dynamic FOV snapshot for 165Hz FOV-effect interpolation (sprinting, speed, bow, etc.)
    public final boolean hasFactorizableFov;
    public final double capturedFovDeg;
    public final float capturedFovMod;

    // Exact MC-consumed mouse counter snapshot at the moment this world frame was rendered
    public final double mcTotalDxAtCapture;
    public final double mcTotalDyAtCapture;

    public FramePose(
            long frameIndex,
            long renderStartNanos,
            long captureNanos,
            long continuityEpoch,
            boolean warpEligible,
            boolean hasSeparateOverlay,
            float yawDeg,
            float pitchDeg,
            float rollDeg,
            double posX,
            double posY,
            double posZ,
            Quaternionf cameraRotation,
            int winWidth,
            int winHeight,
            int baseWorldWidth,
            int baseWorldHeight,
            int worldWidth,
            int worldHeight,
            int padX,
            int padY,
            float nearPlane,
            float farPlane,
            float projM22,
            float projM32,
            Matrix4f worldProjWithBob,
            boolean hasFactorizableBob,
            Matrix4f capturedBobMat,
            boolean hasFactorizableFov,
            double capturedFovDeg,
            float capturedFovMod,
            double mcTotalDxAtCapture,
            double mcTotalDyAtCapture
    ) {
        this.frameIndex = frameIndex;
        this.renderStartNanos = renderStartNanos > 0L ? renderStartNanos : captureNanos;
        this.captureNanos = captureNanos;
        this.continuityEpoch = continuityEpoch;
        this.warpEligible = warpEligible;
        this.hasSeparateOverlay = hasSeparateOverlay;
        this.yawDeg = yawDeg;
        this.pitchDeg = pitchDeg;
        this.rollDeg = rollDeg;
        this.posX = posX;
        this.posY = posY;
        this.posZ = posZ;
        this.cameraRotation = new Quaternionf(cameraRotation);

        this.winWidth = Math.max(1, winWidth);
        this.winHeight = Math.max(1, winHeight);
        this.baseWorldWidth = Math.max(1, baseWorldWidth);
        this.baseWorldHeight = Math.max(1, baseWorldHeight);
        this.worldWidth = Math.max(1, worldWidth);
        this.worldHeight = Math.max(1, worldHeight);
        this.padX = Math.max(0, padX);
        this.padY = Math.max(0, padY);
        // True geometric overscan FOV expansion ratio (independent of render resolution scale!)
        this.scaleX = (float) this.worldWidth / (float) this.baseWorldWidth;
        this.scaleY = (float) this.worldHeight / (float) this.baseWorldHeight;

        this.nearPlane = nearPlane;
        this.farPlane = farPlane;
        this.projM22 = projM22;
        this.projM32 = projM32;

        this.worldProjWithBob = new Matrix4f(worldProjWithBob);
        this.invWorldProjWithBob = new Matrix4f(worldProjWithBob).invert();
        // baseProjWithBob = diag(scaleX, scaleY, 1, 1) * worldProjWithBob
        this.baseProjWithBob = new Matrix4f().scaling(this.scaleX, this.scaleY, 1.0f).mul(this.worldProjWithBob);
        this.invBaseProjWithBob = new Matrix4f(this.baseProjWithBob).invert();

        this.hasFactorizableBob = hasFactorizableBob && capturedBobMat != null;
        this.capturedBobMat = this.hasFactorizableBob ? new Matrix4f(capturedBobMat) : new Matrix4f().identity();
        this.baseProjNoBob = this.hasFactorizableBob
                ? new Matrix4f(this.baseProjWithBob).mul(new Matrix4f(this.capturedBobMat).invert())
                : new Matrix4f(this.baseProjWithBob);

        this.hasFactorizableFov = hasFactorizableFov
                && Double.isFinite(capturedFovDeg) && capturedFovDeg > 5.0 && capturedFovDeg < 170.0
                && Float.isFinite(capturedFovMod) && capturedFovMod > 0.05f;
        this.capturedFovDeg = this.hasFactorizableFov ? capturedFovDeg : 70.0;
        this.capturedFovMod = this.hasFactorizableFov ? capturedFovMod : 1.0f;

        this.mcTotalDxAtCapture = mcTotalDxAtCapture;
        this.mcTotalDyAtCapture = mcTotalDyAtCapture;
    }

    public boolean isDownscaled() {
        return baseWorldWidth != winWidth || baseWorldHeight != winHeight;
    }

    public static FramePose passthrough(long frameIndex, int winW, int winH, long continuityEpoch) {
        long now = System.nanoTime();
        float near = 0.05f;
        float far = 256.0f;
        float m22 = -(far + near) / (far - near);
        float m32 = -(2.0f * far * near) / (far - near);
        return new FramePose(
                frameIndex,
                now,
                now,
                continuityEpoch,
                false,
                false,
                0f, 0f, 0f,
                0.0, 0.0, 0.0,
                new Quaternionf(),
                winW, winH,
                winW, winH,
                winW, winH,
                0, 0,
                near, far,
                m22, m32,
                new Matrix4f().identity(),
                false, new Matrix4f().identity(),
                false, 70.0, 1.0f,
                0.0, 0.0
        );
    }

    /**
     * Builds the exact Minecraft Camera quaternion from (yawDeg, pitchDeg, rollDeg),
     * matching net.minecraft.client.Camera#setRotation(float, float, float).
     */
    public static Quaternionf buildMcCameraQuaternion(float yawDeg, float pitchDeg, float rollDeg, Quaternionf dest) {
        float deg2rad = (float) (Math.PI / 180.0);
        return dest.rotationYXZ(
                (float) Math.PI - yawDeg * deg2rad,
                -pitchDeg * deg2rad,
                -rollDeg * deg2rad
        );
    }
}
