package com.fpsgogogo.asyncwarp.core;

import org.joml.Matrix4f;
import org.joml.Quaternionf;

/**
 * Immutable camera & input pose snapshot captured at the exact moment a Minecraft world frame is rendered.
 */
public final class FramePose {
    public final long frameIndex;
    public final long captureNanos;
    public final boolean warpEligible;

    // Exact Minecraft Camera orientation (degrees) and position (world coords)
    public final float yawDeg;
    public final float pitchDeg;
    public final float rollDeg;
    public final double posX;
    public final double posY;
    public final double posZ;

    // Exact MC Camera rotation quaternion: camera-space -> world-space
    public final Quaternionf cameraRotation;

    // Projection scale factors extracted straight from GameRenderer.getProjectionMatrix(fov)
    // m00 = 1 / (aspect * tan(fovY / 2)), m11 = 1 / tan(fovY / 2)
    public final float projM00;
    public final float projM11;
    public final float nearPlane;
    public final float farPlane;

    // Full projection matrix (saved for Phase 2 6DoF)
    public final Matrix4f pureProjection;

    // Exact MC-consumed mouse counter snapshot at the moment this world frame was rendered
    public final double mcTotalDxAtCapture;
    public final double mcTotalDyAtCapture;

    public FramePose(
            long frameIndex,
            long captureNanos,
            boolean warpEligible,
            float yawDeg,
            float pitchDeg,
            float rollDeg,
            double posX,
            double posY,
            double posZ,
            Quaternionf cameraRotation,
            float projM00,
            float projM11,
            float nearPlane,
            float farPlane,
            Matrix4f pureProjection,
            double mcTotalDxAtCapture,
            double mcTotalDyAtCapture
    ) {
        this.frameIndex = frameIndex;
        this.captureNanos = captureNanos;
        this.warpEligible = warpEligible;
        this.yawDeg = yawDeg;
        this.pitchDeg = pitchDeg;
        this.rollDeg = rollDeg;
        this.posX = posX;
        this.posY = posY;
        this.posZ = posZ;
        this.cameraRotation = new Quaternionf(cameraRotation);
        this.projM00 = projM00;
        this.projM11 = projM11;
        this.nearPlane = nearPlane;
        this.farPlane = farPlane;
        this.pureProjection = new Matrix4f(pureProjection);
        this.mcTotalDxAtCapture = mcTotalDxAtCapture;
        this.mcTotalDyAtCapture = mcTotalDyAtCapture;
    }

    public static FramePose passthrough(long frameIndex) {
        return new FramePose(
                frameIndex,
                System.nanoTime(),
                false,
                0f, 0f, 0f,
                0.0, 0.0, 0.0,
                new Quaternionf(),
                1.0f, 1.0f,
                0.05f, 256.0f,
                new Matrix4f().identity(),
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
