package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-hard-dependency reflection bridge for Iris 1.8.x (tested on Iris 1.8.14-beta.1 + MC 1.21.1 NeoForge).
 *
 * Responsibilities:
 *  1) Detect whether Iris is installed and whether a shaderpack pipeline is currently active.
 *  2) Assign monotonic unique `iris$depthBufferVersion` and `iris$colorBufferVersion` values (>= 10000)
 *     to our OverscanWorldTarget so Iris's RenderTargets#resizeIfNeeded and FinalPassRenderer ALWAYS
 *     detect switches between vanilla MainTarget and OverscanWorldTarget (and overscan resizes!).
 *  3) Query Iris's active depth textures (depthtex0 / depthtex1 noTranslucents / depthtex2 noHand)
 *     for pixel-exact shader-lit first-person hand extraction without warping or ghosting.
 */
public final class IrisCompat {
    private static final Logger LOG = AsyncWarpMod.LOGGER;
    private static final AtomicInteger VERSION_SEQ = new AtomicInteger(10000);

    private static volatile boolean probed = false;
    private static volatile boolean irisPresent = false;
    private static volatile boolean loggedWarning = false;

    // Reflected Iris API / internal handles
    private static Method mIsPackInUseQuick;
    private static Method mGetCurrentPackName;
    private static Method mGetPipelineManager;
    private static Method mGetPipelineNullable;

    private static Class<?> cIrisRenderingPipeline;
    private static Field fRenderTargets;

    private static Method mRtGetWidth;
    private static Method mRtGetHeight;
    private static Method mRtGetDepthTexture;
    private static Method mRtGetDepthNoTranslucents;
    private static Method mRtGetDepthNoHand;
    private static Method mDepthTexGetId;

    // Fields mixed into Blaze3D RenderTarget by Iris's MixinRenderTarget
    private static Field fRtIrisDepthVersion;
    private static Field fRtIrisColorVersion;

    private IrisCompat() {
    }

    private static void ensureProbed() {
        if (probed) return;
        synchronized (IrisCompat.class) {
            if (probed) return;
            try {
                Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris");
                mIsPackInUseQuick = irisCls.getMethod("isPackInUseQuick");
                mGetCurrentPackName = irisCls.getMethod("getCurrentPackName");
                mGetPipelineManager = irisCls.getMethod("getPipelineManager");

                Class<?> pmCls = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
                mGetPipelineNullable = pmCls.getMethod("getPipelineNullable");

                cIrisRenderingPipeline = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
                fRenderTargets = cIrisRenderingPipeline.getDeclaredField("renderTargets");
                fRenderTargets.setAccessible(true);

                Class<?> rtCls = Class.forName("net.irisshaders.iris.targets.RenderTargets");
                mRtGetWidth = rtCls.getMethod("getCurrentWidth");
                mRtGetHeight = rtCls.getMethod("getCurrentHeight");
                mRtGetDepthTexture = rtCls.getMethod("getDepthTexture");
                mRtGetDepthNoTranslucents = rtCls.getMethod("getDepthTextureNoTranslucents");
                mRtGetDepthNoHand = rtCls.getMethod("getDepthTextureNoHand");

                Class<?> dtCls = Class.forName("net.irisshaders.iris.targets.DepthTexture");
                mDepthTexGetId = dtCls.getMethod("getTextureId");

                try {
                    fRtIrisDepthVersion = RenderTarget.class.getDeclaredField("iris$depthBufferVersion");
                    fRtIrisDepthVersion.setAccessible(true);
                    fRtIrisColorVersion = RenderTarget.class.getDeclaredField("iris$colorBufferVersion");
                    fRtIrisColorVersion.setAccessible(true);
                } catch (NoSuchFieldException nsf) {
                    LOG.warn("[AsyncWarp][Iris] MixinRenderTarget version fields not found: {}", nsf.getMessage());
                }

                irisPresent = true;
                LOG.info("[AsyncWarp][Iris] Detected Iris shader mod; reflection bridge active (versionFields={}).",
                        fRtIrisDepthVersion != null && fRtIrisColorVersion != null);
            } catch (ClassNotFoundException ignored) {
                irisPresent = false;
            } catch (Throwable t) {
                irisPresent = false;
                LOG.warn("[AsyncWarp][Iris] Failed to initialize Iris reflection bridge; Iris integration disabled.", t);
            } finally {
                probed = true;
            }
        }
    }

    public static boolean isIrisLoaded() {
        ensureProbed();
        return irisPresent;
    }

    /** Fast check: true when Iris is loaded and an active shaderpack pipeline is currently enabled. */
    public static boolean isShaderPackInUse() {
        ensureProbed();
        if (!irisPresent || mIsPackInUseQuick == null) return false;
        try {
            return Boolean.TRUE.equals(mIsPackInUseQuick.invoke(null));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns the active shaderpack name (trimmed, without .zip), or empty string if shaders are OFF. */
    public static String getActiveShaderPackName() {
        ensureProbed();
        if (!irisPresent || !isShaderPackInUse() || mGetCurrentPackName == null) return "";
        try {
            Object name = mGetCurrentPackName.invoke(null);
            if (name == null) return "";
            String s = name.toString().trim();
            if (s.endsWith(".zip") || s.endsWith(".ZIP")) {
                s = s.substring(0, s.length() - 4);
            }
            return s;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Assigns a strictly unique monotonic version (>= 10001) to OverscanWorldTarget's Iris mixin fields.
     * Guarantees Iris's RenderTargets#resizeIfNeeded and FinalPassRenderer ALWAYS rebind depth & color
     * attachments when switching between vanilla MainTarget and OverscanWorldTarget (or resizing overscan).
     */
    public static void assignUniqueRenderTargetVersions(RenderTarget target) {
        ensureProbed();
        if (!irisPresent || target == null) return;
        int ver = VERSION_SEQ.incrementAndGet();
        try {
            if (fRtIrisDepthVersion != null) {
                fRtIrisDepthVersion.setInt(target, ver);
            }
            if (fRtIrisColorVersion != null) {
                fRtIrisColorVersion.setInt(target, ver);
            }
        } catch (Throwable t) {
            if (!loggedWarning) {
                loggedWarning = true;
                LOG.warn("[AsyncWarp][Iris] Failed assigning unique RenderTarget version", t);
            }
        }
    }

    /**
     * Queries Iris's live RenderTargets depth textures for the active IrisRenderingPipeline:
     *   outD0D1D2[0] = depthtex0 (world + translucents + hand)
     *   outD0D1D2[1] = depthtex1 (opaque world + solid hand, pre-translucents)
     *   outD0D1D2[2] = depthtex2 (opaque world only, pre-hand)
     *
     * Returns true ONLY when an IrisRenderingPipeline is active, not destroyed, matches (expectedW x expectedH),
     * and all 3 GL texture IDs are valid (> 0).
     */
    public static boolean queryActiveDepthTextures(int expectedW, int expectedH, int[] outD0D1D2) {
        ensureProbed();
        if (!irisPresent || !isShaderPackInUse()) return false;
        try {
            Object pm = mGetPipelineManager.invoke(null);
            if (pm == null) return false;
            Object pipeline = mGetPipelineNullable.invoke(pm);
            if (pipeline == null || !cIrisRenderingPipeline.isInstance(pipeline)) return false;

            Object rts = fRenderTargets.get(pipeline);
            if (rts == null) return false;

            int rtW = (Integer) mRtGetWidth.invoke(rts);
            int rtH = (Integer) mRtGetHeight.invoke(rts);
            if (rtW != expectedW || rtH != expectedH) return false;

            int d0 = (Integer) mRtGetDepthTexture.invoke(rts);
            Object noTrans = mRtGetDepthNoTranslucents.invoke(rts);
            Object noHand = mRtGetDepthNoHand.invoke(rts);
            if (noTrans == null || noHand == null) return false;

            int d1 = (Integer) mDepthTexGetId.invoke(noTrans);
            int d2 = (Integer) mDepthTexGetId.invoke(noHand);
            if (d0 <= 0 || d1 <= 0 || d2 <= 0) return false;

            outD0D1D2[0] = d0;
            outD0D1D2[1] = d1;
            outD0D1D2[2] = d2;
            return true;
        } catch (Throwable t) {
            // Transiently safe during shader reload or dimension change
            return false;
        }
    }
}
