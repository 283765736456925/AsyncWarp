package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
    private static Method mGetCurrentPack;
    private static Method mGetShaderPackOptionQueue;
    private static Method mClearShaderPackOptionQueue;
    private static Method mGetPipelineManager;
    private static Method mGetPipelineNullable;
    private static Method mGetIrisConfig;
    private static Method mReload;
    private static Method mGetStoredError;
    private static Method mGetShaderpacksDirectory;
    private static Method mGetShaderpacksDirectoryManager;

    private static Method mPackGetOptions;
    private static Method mPackGetLanguageMap;
    private static Method mPackGetMenuContainer;
    private static Method mOptsGetOptionSet;
    private static Method mOptsGetOptionValues;
    private static Method mOptSetGetBooleans;
    private static Method mOptSetGetStrings;
    private static Method mMergedBoolGetOption;
    private static Method mMergedStrGetOption;
    private static Method mBoolOptGetDefault;
    private static Method mBoolOptGetComment;
    private static Method mStrOptGetDefault;
    private static Method mStrOptGetAllowed;
    private static Method mStrOptGetComment;
    private static Method mOptValsGetBoolOrDef;
    private static Method mOptValsGetStrOrDef;
    private static Method mLangGetLanguages;
    private static Method mLangGetTranslations;
    private static Field fMenuMainScreen;
    private static Field fMenuSubScreens;
    private static Field fScreenElements;
    private static Class<?> cMenuOptionElement;
    private static Field fMenuElemOptionId;
    private static boolean optionInspectionReady = false;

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
                // Support both Iris/Oculus 1.7+ (net.irisshaders.iris) and Oculus 1.6.x on Forge 1.20.1 (net.coderbot.iris)
                String pkg = "net.irisshaders.iris";
                Class<?> irisCls;
                try {
                    irisCls = Class.forName(pkg + ".Iris");
                } catch (ClassNotFoundException e) {
                    pkg = "net.coderbot.iris";
                    irisCls = Class.forName(pkg + ".Iris");
                }
                try {
                    mIsPackInUseQuick = irisCls.getMethod("isPackInUseQuick");
                } catch (NoSuchMethodException e) {
                    mIsPackInUseQuick = irisCls.getMethod("isPackInUse");
                }
                mGetCurrentPackName = irisCls.getMethod("getCurrentPackName");
                mGetPipelineManager = irisCls.getMethod("getPipelineManager");

                try {
                    mGetIrisConfig = irisCls.getMethod("getIrisConfig");
                    mReload = irisCls.getMethod("reload");
                    mGetShaderpacksDirectory = irisCls.getMethod("getShaderpacksDirectory");

                    Class<?> cfgCls = Class.forName(pkg + ".config.IrisConfig");
                    mCfgGetShaderPackName = cfgCls.getMethod("getShaderPackName");
                    mCfgSetShaderPackName = cfgCls.getMethod("setShaderPackName", String.class);
                    mCfgAreShadersEnabled = cfgCls.getMethod("areShadersEnabled");
                    mCfgSetShadersEnabled = cfgCls.getMethod("setShadersEnabled", boolean.class);
                    mCfgSave = cfgCls.getMethod("save");
                } catch (Throwable cfgErr) {
                    mGetIrisConfig = null;
                    LOG.warn("[AsyncWarp][Iris] Iris/Oculus config/shaderpack management API unavailable: {}", cfgErr.getMessage());
                }

                try {
                    mGetStoredError = irisCls.getMethod("getStoredError");
                } catch (Throwable ignored) {
                    mGetStoredError = null;
                }

                try {
                    mGetShaderpacksDirectoryManager = irisCls.getMethod("getShaderpacksDirectoryManager");
                    Class<?> mgrCls = Class.forName(pkg + ".shaderpack.discovery.ShaderpackDirectoryManager");
                    mDirMgrEnumerate = mgrCls.getMethod("enumerate");
                } catch (Throwable ignored) {
                    mGetShaderpacksDirectoryManager = null;
                    mDirMgrEnumerate = null;
                }

                Class<?> pmCls = Class.forName(pkg + ".pipeline.PipelineManager");
                mGetPipelineNullable = pmCls.getMethod("getPipelineNullable");

                try {
                    cIrisRenderingPipeline = Class.forName(pkg + ".pipeline.IrisRenderingPipeline");
                } catch (ClassNotFoundException e) {
                    // Oculus 1.6.x / Iris 1.6.x class name
                    cIrisRenderingPipeline = Class.forName(pkg + ".pipeline.newshader.NewWorldRenderingPipeline");
                }
                fRenderTargets = findDeclaredField(cIrisRenderingPipeline, "renderTargets");
                if (fRenderTargets == null) {
                    throw new NoSuchFieldException("renderTargets on " + cIrisRenderingPipeline.getName());
                }
                fRenderTargets.setAccessible(true);

                String targetsPkg = pkg + ".targets";
                Class<?> rtCls;
                try {
                    rtCls = Class.forName(targetsPkg + ".RenderTargets");
                } catch (ClassNotFoundException e) {
                    targetsPkg = pkg + ".rendertarget";
                    rtCls = Class.forName(targetsPkg + ".RenderTargets");
                }
                mRtGetWidth = rtCls.getMethod("getCurrentWidth");
                mRtGetHeight = rtCls.getMethod("getCurrentHeight");
                mRtGetDepthTexture = rtCls.getMethod("getDepthTexture");
                mRtGetDepthNoTranslucents = rtCls.getMethod("getDepthTextureNoTranslucents");
                mRtGetDepthNoHand = rtCls.getMethod("getDepthTextureNoHand");

                Class<?> dtCls = Class.forName(targetsPkg + ".DepthTexture");
                mDepthTexGetId = dtCls.getMethod("getTextureId");

                try {
                    fRtOwnedFramebuffers = findDeclaredField(rtCls, "ownedFramebuffers");
                    fRtTargets = findDeclaredField(rtCls, "targets");
                    if (fRtOwnedFramebuffers == null || fRtTargets == null) {
                        throw new NoSuchFieldException("ownedFramebuffers/targets on " + rtCls.getName());
                    }
                    fRtOwnedFramebuffers.setAccessible(true);
                    fRtTargets.setAccessible(true);

                    Class<?> glFbCls = Class.forName(pkg + ".gl.framebuffer.GlFramebuffer");
                    mGlFbGetId = glFbCls.getMethod("getId");
                    mGlFbHasDepth = glFbCls.getMethod("hasDepthAttachment");
                    mGlFbGetColorAttachment = glFbCls.getMethod("getColorAttachment", int.class);

                    Class<?> irisRtCls = Class.forName(targetsPkg + ".RenderTarget");
                    mIrisRtGetMainTex = irisRtCls.getMethod("getMainTexture");
                    mIrisRtGetAltTex = irisRtCls.getMethod("getAltTexture");
                    mIrisRtGetWidth = irisRtCls.getMethod("getWidth");
                    mIrisRtGetHeight = irisRtCls.getMethod("getHeight");
                } catch (Throwable fboReflectErr) {
                    fRtOwnedFramebuffers = null;
                    LOG.warn("[AsyncWarp][Iris] Iris/Oculus FBO introspection unavailable: {}", fboReflectErr.getMessage());
                }

                try {
                    fRtIrisDepthVersion = RenderTarget.class.getDeclaredField("iris$depthBufferVersion");
                    fRtIrisDepthVersion.setAccessible(true);
                } catch (NoSuchFieldException nsf) {
                    fRtIrisDepthVersion = null;
                    LOG.warn("[AsyncWarp][Iris] MixinRenderTarget iris$depthBufferVersion not found: {}", nsf.getMessage());
                }
                try {
                    fRtIrisColorVersion = RenderTarget.class.getDeclaredField("iris$colorBufferVersion");
                    fRtIrisColorVersion.setAccessible(true);
                } catch (NoSuchFieldException nsf) {
                    fRtIrisColorVersion = null;
                    LOG.warn("[AsyncWarp][Iris] MixinRenderTarget iris$colorBufferVersion not found: {}", nsf.getMessage());
                }

                try {
                    Class<?> srCls = Class.forName(pkg + ".shadows.ShadowRenderer");
                    fShadowRendererActive = srCls.getField("ACTIVE");
                } catch (Throwable srErr) {
                    try {
                        Class<?> srCls = Class.forName(pkg + ".pipeline.ShadowRenderer");
                        fShadowRendererActive = srCls.getField("ACTIVE");
                    } catch (Throwable srErr2) {
                        fShadowRendererActive = null;
                        LOG.warn("[AsyncWarp][Iris] ShadowRenderer.ACTIVE field unavailable: {}", srErr.getMessage());
                    }
                }

                try {
                    mGetCurrentPack = irisCls.getMethod("getCurrentPack");
                    mGetShaderPackOptionQueue = irisCls.getMethod("getShaderPackOptionQueue");
                    mClearShaderPackOptionQueue = irisCls.getMethod("clearShaderPackOptionQueue");

                    Class<?> packCls = Class.forName(pkg + ".shaderpack.ShaderPack");
                    mPackGetOptions = packCls.getMethod("getShaderPackOptions");
                    mPackGetLanguageMap = packCls.getMethod("getLanguageMap");

                    Class<?> optsCls = Class.forName(pkg + ".shaderpack.option.ShaderPackOptions");
                    mOptsGetOptionSet = optsCls.getMethod("getOptionSet");
                    mOptsGetOptionValues = optsCls.getMethod("getOptionValues");

                    Class<?> optSetCls = Class.forName(pkg + ".shaderpack.option.OptionSet");
                    mOptSetGetBooleans = optSetCls.getMethod("getBooleanOptions");
                    mOptSetGetStrings = optSetCls.getMethod("getStringOptions");

                    Class<?> mergedBoolCls = Class.forName(pkg + ".shaderpack.option.MergedBooleanOption");
                    mMergedBoolGetOption = mergedBoolCls.getMethod("getOption");

                    Class<?> mergedStrCls = Class.forName(pkg + ".shaderpack.option.MergedStringOption");
                    mMergedStrGetOption = mergedStrCls.getMethod("getOption");

                    Class<?> boolOptCls = Class.forName(pkg + ".shaderpack.option.BooleanOption");
                    mBoolOptGetDefault = boolOptCls.getMethod("getDefaultValue");
                    mBoolOptGetComment = boolOptCls.getMethod("getComment");

                    Class<?> strOptCls = Class.forName(pkg + ".shaderpack.option.StringOption");
                    mStrOptGetDefault = strOptCls.getMethod("getDefaultValue");
                    mStrOptGetAllowed = strOptCls.getMethod("getAllowedValues");
                    mStrOptGetComment = strOptCls.getMethod("getComment");

                    Class<?> optValsCls = Class.forName(pkg + ".shaderpack.option.values.OptionValues");
                    mOptValsGetBoolOrDef = optValsCls.getMethod("getBooleanValueOrDefault", String.class);
                    mOptValsGetStrOrDef = optValsCls.getMethod("getStringValueOrDefault", String.class);

                    Class<?> langCls = Class.forName(pkg + ".shaderpack.LanguageMap");
                    mLangGetLanguages = langCls.getMethod("getLanguages");
                    mLangGetTranslations = langCls.getMethod("getTranslations", String.class);

                    try {
                        mPackGetMenuContainer = packCls.getMethod("getMenuContainer");
                        Class<?> menuCls = Class.forName(pkg + ".shaderpack.option.menu.OptionMenuContainer");
                        fMenuMainScreen = menuCls.getField("mainScreen");
                        fMenuSubScreens = menuCls.getField("subScreens");
                        Class<?> screenCls = Class.forName(pkg + ".shaderpack.option.menu.OptionMenuElementScreen");
                        fScreenElements = screenCls.getField("elements");
                        cMenuOptionElement = Class.forName(pkg + ".shaderpack.option.menu.OptionMenuOptionElement");
                        fMenuElemOptionId = cMenuOptionElement.getField("optionId");
                    } catch (Throwable menuErr) {
                        mPackGetMenuContainer = null;
                        fMenuMainScreen = null;
                        fMenuSubScreens = null;
                        fScreenElements = null;
                        cMenuOptionElement = null;
                        fMenuElemOptionId = null;
                        LOG.warn("[AsyncWarp][Iris] OptionMenuContainer introspection unavailable: {}", menuErr.getMessage());
                    }

                    optionInspectionReady = true;
                } catch (Throwable optErr) {
                    optionInspectionReady = false;
                    mGetCurrentPack = null;
                    mGetShaderPackOptionQueue = null;
                    mClearShaderPackOptionQueue = null;
                    LOG.warn("[AsyncWarp][Iris] Shaderpack option inspection/override API unavailable: {}", optErr.getMessage());
                }

                irisPresent = true;
                LOG.info("[AsyncWarp][Iris] Detected Iris/Oculus shader mod ({}); reflection bridge active (versionFields={}).",
                        pkg, fRtIrisDepthVersion != null && fRtIrisColorVersion != null);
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

    public record ShaderOptionEntry(
            String name,
            boolean isBoolean,
            String currentValue,
            String defaultValue,
            List<String> allowedValues,
            String comment,
            boolean visibleInMenu
    ) {
    }

    public record ShaderPackInspection(
            String packName,
            List<ShaderOptionEntry> options,
            Map<String, String> enUsLang,
            Map<String, String> activeLang
    ) {
    }

    public record ShaderPackConfigSnapshot(
            String rawPackName,
            boolean existed,
            byte[] bytes
    ) {
    }

    public static boolean isOptionInspectionAvailable() {
        ensureProbed();
        return irisPresent && optionInspectionReady;
    }

    /**
     * Inspects the currently loaded Iris ShaderPack options, effective values (profile + .txt overrides),
     * visible menu option IDs, and case-insensitively matched English + active Minecraft language maps.
     */
    @SuppressWarnings("unchecked")
    public static ShaderPackInspection inspectActiveShaderPack(String activeMcLangCode) {
        ensureProbed();
        if (!irisPresent || !optionInspectionReady || !isShaderPackInUse() || mGetCurrentPack == null) {
            return null;
        }
        try {
            Object optPack = mGetCurrentPack.invoke(null);
            if (!(optPack instanceof Optional<?> o) || o.isEmpty() || o.get() == null) {
                return null;
            }
            Object pack = o.get();
            String packName = getConfiguredShaderPackName();
            if (packName.isEmpty()) {
                packName = getActiveShaderPackName();
            }

            Object packOpts = mPackGetOptions.invoke(pack);
            if (packOpts == null) return null;
            Object optSet = mOptsGetOptionSet.invoke(packOpts);
            Object optVals = mOptsGetOptionValues.invoke(packOpts);
            if (optSet == null || optVals == null) return null;

            // Collect visible menu option IDs so semantic fallback avoids internal constants.
            boolean hasMenuInfo = false;
            Set<String> visibleIds = new HashSet<>();
            if (mPackGetMenuContainer != null && fMenuMainScreen != null && fMenuSubScreens != null
                    && fScreenElements != null && cMenuOptionElement != null && fMenuElemOptionId != null) {
                try {
                    Object menu = mPackGetMenuContainer.invoke(pack);
                    if (menu != null) {
                        collectMenuOptionIds(fMenuMainScreen.get(menu), visibleIds);
                        Object subsObj = fMenuSubScreens.get(menu);
                        if (subsObj instanceof Map<?, ?> subs) {
                            for (Object subScreen : subs.values()) {
                                collectMenuOptionIds(subScreen, visibleIds);
                            }
                        }
                        hasMenuInfo = true;
                    }
                } catch (Throwable menuReadErr) {
                    LOG.warn("[AsyncWarp][Iris] Failed reading menu container; treating options as visible.", menuReadErr);
                }
            }

            List<ShaderOptionEntry> entries = new ArrayList<>();
            Map<String, Object> boolMap = (Map<String, Object>) mOptSetGetBooleans.invoke(optSet);
            Map<String, Object> strMap = (Map<String, Object>) mOptSetGetStrings.invoke(optSet);
            if (boolMap == null || strMap == null) return null;
            if (!boolMap.isEmpty()) {
                for (Map.Entry<String, Object> e : boolMap.entrySet()) {
                    String key = e.getKey();
                    Object merged = e.getValue();
                    if (key == null || merged == null) continue;
                    Object boolOpt = mMergedBoolGetOption.invoke(merged);
                    if (boolOpt == null) continue;
                    boolean curVal = Boolean.TRUE.equals(mOptValsGetBoolOrDef.invoke(optVals, key));
                    boolean defVal = Boolean.TRUE.equals(mBoolOptGetDefault.invoke(boolOpt));
                    String comment = extractOptionalString(mBoolOptGetComment.invoke(boolOpt));
                    boolean vis = !hasMenuInfo || visibleIds.contains(key);
                    entries.add(new ShaderOptionEntry(
                            key, true, Boolean.toString(curVal), Boolean.toString(defVal),
                            List.of("false", "true"), comment, vis));
                }
            }

            if (!strMap.isEmpty()) {
                for (Map.Entry<String, Object> e : strMap.entrySet()) {
                    String key = e.getKey();
                    Object merged = e.getValue();
                    if (key == null || merged == null) continue;
                    Object strOpt = mMergedStrGetOption.invoke(merged);
                    if (strOpt == null) continue;
                    Object curObj = mOptValsGetStrOrDef.invoke(optVals, key);
                    Object defObj = mStrOptGetDefault.invoke(strOpt);
                    String curVal = curObj != null ? curObj.toString() : "";
                    String defVal = defObj != null ? defObj.toString() : "";
                    List<String> allowed = new ArrayList<>();
                    Object allowedObj = mStrOptGetAllowed.invoke(strOpt);
                    if (allowedObj instanceof List<?> rawList) {
                        for (Object av : rawList) {
                            if (av != null) {
                                allowed.add(av.toString());
                            }
                        }
                    }
                    String comment = extractOptionalString(mStrOptGetComment.invoke(strOpt));
                    boolean vis = !hasMenuInfo || visibleIds.contains(key);
                    entries.add(new ShaderOptionEntry(
                            key, false, curVal, defVal,
                            Collections.unmodifiableList(allowed), comment, vis));
                }
            }

            Map<String, String> enUsMap = Map.of();
            Map<String, String> activeMap = Map.of();
            Object langObj = mPackGetLanguageMap.invoke(pack);
            if (langObj != null) {
                Object langsObj = mLangGetLanguages.invoke(langObj);
                if (langsObj instanceof Set<?> langs) {
                    String enKey = findLangKeyIgnoreCase(langs, "en_us");
                    if (enKey != null) {
                        enUsMap = copyStringMap(mLangGetTranslations.invoke(langObj, enKey));
                    }
                    String desired = (activeMcLangCode != null && !activeMcLangCode.isBlank())
                            ? activeMcLangCode.trim()
                            : "en_us";
                    String activeKey = findLangKeyIgnoreCase(langs, desired);
                    if (activeKey != null) {
                        activeMap = activeKey.equals(enKey)
                                ? enUsMap
                                : copyStringMap(mLangGetTranslations.invoke(langObj, activeKey));
                    }
                }
            }

            return new ShaderPackInspection(
                    packName,
                    Collections.unmodifiableList(entries),
                    enUsMap,
                    activeMap
            );
        } catch (Throwable t) {
            LOG.warn("[AsyncWarp][Iris] Failed inspecting active shaderpack options.", t);
            return null;
        }
    }

    private static void collectMenuOptionIds(Object screenObj, Set<String> out) throws IllegalAccessException {
        if (screenObj == null) return;
        Object elemsObj = fScreenElements.get(screenObj);
        if (!(elemsObj instanceof List<?> elems)) return;
        for (Object elem : elems) {
            if (elem != null && cMenuOptionElement.isInstance(elem)) {
                Object id = fMenuElemOptionId.get(elem);
                if (id instanceof String s && !s.isEmpty()) {
                    out.add(s);
                }
            }
        }
    }

    private static String extractOptionalString(Object optObj) {
        if (optObj instanceof Optional<?> o && o.isPresent() && o.get() != null) {
            return o.get().toString();
        }
        return "";
    }

    private static String findLangKeyIgnoreCase(Set<?> langs, String target) {
        if (target == null || target.isEmpty()) return null;
        String exact = null;
        for (Object o : langs) {
            if (o instanceof String s && s.equalsIgnoreCase(target)) {
                if (s.equals(target)) return s;
                if (exact == null) exact = s;
            }
        }
        return exact;
    }

    private static Map<String, String> copyStringMap(Object rawObj) {
        if (!(rawObj instanceof Map<?, ?> raw) || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new HashMap<>(raw.size());
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(e.getKey().toString(), e.getValue().toString());
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /** Resolves shaderpacks/<rawPackName>.txt safely (works for both .zip packs and folder packs). */
    public static Path getShaderPackConfigPath(String rawPackName) {
        if (rawPackName == null || rawPackName.isBlank()) return null;
        if (rawPackName.contains("..") || rawPackName.contains("/") || rawPackName.contains("\\")) {
            return null;
        }
        Path dir = getShaderpacksDirectory();
        if (dir == null) return null;
        try {
            Path resolved = dir.resolve(rawPackName + ".txt").normalize();
            if (!resolved.startsWith(dir.normalize())) {
                return null;
            }
            return resolved;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Returns null on backup failure. Only a confirmed missing file may be deleted on rollback. */
    public static ShaderPackConfigSnapshot snapshotShaderPackConfig(String rawPackName) {
        Path path = getShaderPackConfigPath(rawPackName);
        if (path == null) return null;
        try {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                return new ShaderPackConfigSnapshot(rawPackName, false, null);
            }
            if (!Files.isRegularFile(path)) return null;
            return new ShaderPackConfigSnapshot(rawPackName, true, Files.readAllBytes(path));
        } catch (Throwable t) {
            LOG.warn("[AsyncWarp][Iris] Failed snapshotting shaderpack config {}", path, t);
            return null;
        }
    }

    private static void clearOptionQueueSafe() {
        if (mClearShaderPackOptionQueue != null) {
            try {
                mClearShaderPackOptionQueue.invoke(null);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Restores shaderpacks/<rawPackName>.txt to its snapshot bytes (or deletes if originally absent) without reloading. */
    public static boolean restoreShaderPackConfigFileOnly(ShaderPackConfigSnapshot snapshot) {
        if (snapshot == null || snapshot.rawPackName() == null || snapshot.rawPackName().isBlank()) {
            return false;
        }
        clearOptionQueueSafe();
        Path path = getShaderPackConfigPath(snapshot.rawPackName());
        if (path == null) {
            return false;
        }
        try {
            if (snapshot.existed()) {
                if (snapshot.bytes() == null) return false;
                Path parent = path.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.write(path, snapshot.bytes());
            } else {
                Files.deleteIfExists(path);
            }
            return true;
        } catch (Throwable t) {
            LOG.warn("[AsyncWarp][Iris] Failed restoring shaderpack config {}", path, t);
            return false;
        }
    }

    /**
     * Queues option overrides in Iris's shaderPackOptionQueue and triggers Iris.reload() on RenderThread.
     * Iris automatically persists the resulting values to shaderpacks/<pack>.txt.
     */
    @SuppressWarnings("unchecked")
    public static boolean applyShaderPackOptions(Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) {
            return true;
        }
        ensureProbed();
        if (!irisPresent || !optionInspectionReady || mReload == null
                || mGetShaderPackOptionQueue == null || mClearShaderPackOptionQueue == null) {
            return false;
        }
        try {
            mClearShaderPackOptionQueue.invoke(null);
            Map<String, String> queue = (Map<String, String>) mGetShaderPackOptionQueue.invoke(null);
            if (queue == null) return false;
            queue.putAll(overrides);
            mReload.invoke(null);
            String err = getLastLoadError();
            if (!err.isEmpty()) {
                LOG.warn("[AsyncWarp][Iris] Applying shader options {} reported load error: {}", overrides, err);
                clearOptionQueueSafe();
                return false;
            }
            return isShaderPackInUse();
        } catch (Throwable t) {
            clearOptionQueueSafe();
            LOG.error("[AsyncWarp][Iris] Failed applying shader options {}", overrides, t);
            return false;
        }
    }

    /** Restores a shaderpack's .txt snapshot and performs a single Iris.reload() to target shader state. */
    public static boolean restoreShaderPackConfigAndReload(
            ShaderPackConfigSnapshot snapshot,
            boolean targetShadersEnabled,
            String targetPackName
    ) {
        boolean restored = restoreShaderPackConfigFileOnly(snapshot);
        boolean reloaded = applyShaderState(targetShadersEnabled, targetPackName);
        return restored && reloaded;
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
            return !enabled && !isShaderPackInUse() && !areShadersConfiguredEnabled();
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
                return !isShaderPackInUse() && !areShadersConfiguredEnabled();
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

            int d0 = extractDepthTextureId(mRtGetDepthTexture.invoke(rts));
            int d1 = extractDepthTextureId(mRtGetDepthNoTranslucents.invoke(rts));
            int d2 = extractDepthTextureId(mRtGetDepthNoHand.invoke(rts));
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

    private static Field findDeclaredField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static int extractDepthTextureId(Object depthObj) throws Exception {
        if (depthObj == null) return 0;
        if (depthObj instanceof Integer i) return i;
        if (mDepthTexGetId != null) {
            Object id = mDepthTexGetId.invoke(depthObj);
            if (id instanceof Integer i) return i;
        }
        return 0;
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
                    Object targetsObj = fRtTargets.get(rts);
                    if (targetsObj instanceof Object[] targets) {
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
                    } else if (targetsObj instanceof Iterable<?> targets) {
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
