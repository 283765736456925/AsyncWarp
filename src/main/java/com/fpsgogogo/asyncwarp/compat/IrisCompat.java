package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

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
    private static Method mGetIrisConfig;
    private static Method mReload;
    private static Method mGetStoredError;
    private static Method mGetShaderpacksDirectory;
    private static Method mGetShaderpacksDirectoryManager;

    private static Method mCfgGetShaderPackName;
    private static Method mCfgSetShaderPackName;
    private static Method mCfgAreShadersEnabled;
    private static Method mCfgSetShadersEnabled;
    private static Method mCfgSave;

    private static Method mDirMgrEnumerate;

    private static Class<?> cIrisRenderingPipeline;
    private static Field fRenderTargets;

    private static Method mRtGetWidth;
    private static Method mRtGetHeight;
    private static Method mRtGetDepthTexture;
    private static Method mRtGetDepthNoTranslucents;
    private static Method mRtGetDepthNoHand;
    private static Method mDepthTexGetId;
    private static Field fRtOwnedFramebuffers;
    private static Field fRtTargets;
    private static Method mGlFbGetId;
    private static Method mGlFbHasDepth;
    private static Method mGlFbGetColorAttachment;
    private static Method mIrisRtGetMainTex;
    private static Method mIrisRtGetAltTex;
    private static Method mIrisRtGetWidth;
    private static Method mIrisRtGetHeight;

    // Fields mixed into Blaze3D RenderTarget by Iris's MixinRenderTarget
    private static Field fRtIrisDepthVersion;
    private static Field fRtIrisColorVersion;

    // Static flag net.irisshaders.iris.shadows.ShadowRenderer.ACTIVE (true during shadow map & shadowcomp passes)
    private static Field fShadowRendererActive;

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

                try {
                    mGetIrisConfig = irisCls.getMethod("getIrisConfig");
                    mReload = irisCls.getMethod("reload");
                    mGetStoredError = irisCls.getMethod("getStoredError");
                    mGetShaderpacksDirectory = irisCls.getMethod("getShaderpacksDirectory");
                    mGetShaderpacksDirectoryManager = irisCls.getMethod("getShaderpacksDirectoryManager");

                    Class<?> cfgCls = Class.forName("net.irisshaders.iris.config.IrisConfig");
                    mCfgGetShaderPackName = cfgCls.getMethod("getShaderPackName");
                    mCfgSetShaderPackName = cfgCls.getMethod("setShaderPackName", String.class);
                    mCfgAreShadersEnabled = cfgCls.getMethod("areShadersEnabled");
                    mCfgSetShadersEnabled = cfgCls.getMethod("setShadersEnabled", boolean.class);
                    mCfgSave = cfgCls.getMethod("save");

                    Class<?> mgrCls = Class.forName("net.irisshaders.iris.shaderpack.discovery.ShaderpackDirectoryManager");
                    mDirMgrEnumerate = mgrCls.getMethod("enumerate");
                } catch (Throwable cfgErr) {
                    mGetIrisConfig = null;
                    LOG.warn("[AsyncWarp][Iris] Iris config/shaderpack management API unavailable: {}", cfgErr.getMessage());
                }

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
                    fRtOwnedFramebuffers = rtCls.getDeclaredField("ownedFramebuffers");
                    fRtOwnedFramebuffers.setAccessible(true);
                    fRtTargets = rtCls.getDeclaredField("targets");
                    fRtTargets.setAccessible(true);

                    Class<?> glFbCls = Class.forName("net.irisshaders.iris.gl.framebuffer.GlFramebuffer");
                    mGlFbGetId = glFbCls.getMethod("getId");
                    mGlFbHasDepth = glFbCls.getMethod("hasDepthAttachment");
                    mGlFbGetColorAttachment = glFbCls.getMethod("getColorAttachment", int.class);

                    Class<?> irisRtCls = Class.forName("net.irisshaders.iris.targets.RenderTarget");
                    mIrisRtGetMainTex = irisRtCls.getMethod("getMainTexture");
                    mIrisRtGetAltTex = irisRtCls.getMethod("getAltTexture");
                    mIrisRtGetWidth = irisRtCls.getMethod("getWidth");
                    mIrisRtGetHeight = irisRtCls.getMethod("getHeight");
                } catch (Throwable fboReflectErr) {
                    fRtOwnedFramebuffers = null;
                    LOG.warn("[AsyncWarp][Iris] Iris FBO introspection unavailable: {}", fboReflectErr.getMessage());
                }

                try {
                    fRtIrisDepthVersion = RenderTarget.class.getDeclaredField("iris$depthBufferVersion");
                    fRtIrisDepthVersion.setAccessible(true);
                    fRtIrisColorVersion = RenderTarget.class.getDeclaredField("iris$colorBufferVersion");
                    fRtIrisColorVersion.setAccessible(true);
                } catch (NoSuchFieldException nsf) {
                    LOG.warn("[AsyncWarp][Iris] MixinRenderTarget version fields not found: {}", nsf.getMessage());
                }

                try {
                    Class<?> srCls = Class.forName("net.irisshaders.iris.shadows.ShadowRenderer");
                    fShadowRendererActive = srCls.getField("ACTIVE");
                } catch (Throwable srErr) {
                    fShadowRendererActive = null;
                    LOG.warn("[AsyncWarp][Iris] ShadowRenderer.ACTIVE field unavailable: {}", srErr.getMessage());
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

    /**
     * Fast zero-alloc check: true while Iris's ShadowRenderer is actively rendering the shadow map
     * or shadow composite passes (ShadowRenderer.ACTIVE == true).
     */
    public static boolean isShadowPassActive() {
        ensureProbed();
        if (!irisPresent || fShadowRendererActive == null) return false;
        try {
            return fShadowRendererActive.getBoolean(null);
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

    /** Returns the shaderpack directory managed by Iris, or null if unavailable. */
    public static Path getShaderpacksDirectory() {
        ensureProbed();
        if (!irisPresent || mGetShaderpacksDirectory == null) return null;
        try {
            Object dir = mGetShaderpacksDirectory.invoke(null);
            return dir instanceof Path p ? p : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Enumerates valid shaderpacks via Iris's ShaderpackDirectoryManager, with directory scan fallback. */
    public static List<String> enumerateShaderPacks() {
        ensureProbed();
        if (!irisPresent) return Collections.emptyList();
        if (mGetShaderpacksDirectoryManager != null && mDirMgrEnumerate != null) {
            try {
                Object mgr = mGetShaderpacksDirectoryManager.invoke(null);
                if (mgr != null) {
                    Object res = mDirMgrEnumerate.invoke(mgr);
                    if (res instanceof List<?> raw) {
                        List<String> out = new ArrayList<>(raw.size());
                        for (Object o : raw) {
                            if (o != null) {
                                String s = o.toString().trim();
                                if (!s.isEmpty() && !s.equalsIgnoreCase("(internal)")) {
                                    out.add(s);
                                }
                            }
                        }
                        out.sort(String.CASE_INSENSITIVE_ORDER);
                        return out;
                    }
                }
            } catch (Throwable t) {
                LOG.warn("[AsyncWarp][Iris] ShaderpackDirectoryManager.enumerate() failed; falling back to directory scan.", t);
            }
        }
        Path dir = getShaderpacksDirectory();
        if (dir == null || !Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (Files.isRegularFile(p) && name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
                    out.add(name);
                } else if (Files.isDirectory(p) && Files.isDirectory(p.resolve("shaders"))) {
                    out.add(name);
                }
            });
        } catch (Throwable t) {
            LOG.warn("[AsyncWarp][Iris] Failed scanning shaderpacks directory {}", dir, t);
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    /** Returns the raw configured shaderpack name (including .zip), or empty string if none. */
    public static String getConfiguredShaderPackName() {
        ensureProbed();
        if (!irisPresent || mGetIrisConfig == null || mCfgGetShaderPackName == null) return "";
        try {
            Object cfg = mGetIrisConfig.invoke(null);
            if (cfg == null) return "";
            Object opt = mCfgGetShaderPackName.invoke(cfg);
            if (opt instanceof Optional<?> o && o.isPresent() && o.get() != null) {
                return o.get().toString().trim();
            }
            return "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** Returns whether shaders are currently enabled in IrisConfig. */
    public static boolean areShadersConfiguredEnabled() {
        ensureProbed();
        if (!irisPresent || mGetIrisConfig == null || mCfgAreShadersEnabled == null) return false;
        try {
            Object cfg = mGetIrisConfig.invoke(null);
            if (cfg == null) return false;
            return Boolean.TRUE.equals(mCfgAreShadersEnabled.invoke(cfg));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns the last stored Iris shaderpack compilation/load error message, or empty string if clean. */
    public static String getLastLoadError() {
        ensureProbed();
        if (!irisPresent || mGetStoredError == null) return "";
        try {
            Object opt = mGetStoredError.invoke(null);
            if (opt instanceof Optional<?> o && o.isPresent() && o.get() != null) {
                if (o.get() instanceof Throwable t) {
                    return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                }
                return o.get().toString();
            }
            return "";
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Switches Iris shader state & pack name, persists IrisConfig, and executes Iris.reload()
     * on the calling thread (must be RenderThread).
     * Returns true iff reload succeeded and (when enabled==true) no stored error occurred and a pack is active.
     */
    public static boolean applyShaderState(boolean enabled, String packName) {
        ensureProbed();
        if (!irisPresent || mGetIrisConfig == null || mReload == null
                || mCfgSetShaderPackName == null || mCfgSetShadersEnabled == null || mCfgSave == null) {
            return !enabled;
        }
        try {
            Object cfg = mGetIrisConfig.invoke(null);
            if (cfg == null) return false;
            if (packName != null && !packName.isEmpty()) {
                mCfgSetShaderPackName.invoke(cfg, packName);
            }
            mCfgSetShadersEnabled.invoke(cfg, enabled);
            mCfgSave.invoke(cfg);
            mReload.invoke(null);
            if (!enabled) {
                return true;
            }
            String err = getLastLoadError();
            if (!err.isEmpty()) {
                LOG.warn("[AsyncWarp][Iris] Shaderpack '{}' reported load error: {}", packName, err);
                return false;
            }
            return isShaderPackInUse();
        } catch (Throwable t) {
            LOG.error("[AsyncWarp][Iris] Failed applying shader state enabled={}, pack='{}'", enabled, packName, t);
            return false;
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

    /**
     * Returns true iff {@code fboId} is an active Iris {@code GlFramebuffer} belonging to the current
     * {@code IrisRenderingPipeline}'s {@code RenderTargets} at full overscan resolution ({@code expectedW x expectedH}).
     *
     * Explicitly excludes:
     *  - Non-Iris mod FBOs (e.g. Ars Nouveau's native-sized skyRenderTarget)
     *  - Iris ShadowRenderTargets (separate shadow FBOs)
     *  - Iris custom/reduced-size color attachments (e.g. REFLECTION_RES colortex1/colortex7)
     */
    public static boolean isIrisFullResFramebuffer(int fboId, int expectedW, int expectedH) {
        if (fboId <= 0) return false;
        ensureProbed();
        if (!irisPresent || fRtOwnedFramebuffers == null || !isShaderPackInUse()) return false;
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

            List<?> owned = (List<?>) fRtOwnedFramebuffers.get(rts);
            if (owned == null) return false;

            for (int i = 0, n = owned.size(); i < n; i++) {
                Object fb = owned.get(i);
                if (fb == null) continue;
                if (((Integer) mGlFbGetId.invoke(fb)) != fboId) continue;

                int color0 = (Integer) mGlFbGetColorAttachment.invoke(fb, 0);
                if (color0 > 0) {
                    Object[] targets = (Object[]) fRtTargets.get(rts);
                    if (targets != null) {
                        for (Object rt : targets) {
                            if (rt == null) continue;
                            int mainTex = (Integer) mIrisRtGetMainTex.invoke(rt);
                            int altTex = (Integer) mIrisRtGetAltTex.invoke(rt);
                            if (mainTex == color0 || altTex == color0) {
                                int w = (Integer) mIrisRtGetWidth.invoke(rt);
                                int h = (Integer) mIrisRtGetHeight.invoke(rt);
                                return w == expectedW && h == expectedH;
                            }
                        }
                    }
                }
                return Boolean.TRUE.equals(mGlFbHasDepth.invoke(fb));
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }
}
