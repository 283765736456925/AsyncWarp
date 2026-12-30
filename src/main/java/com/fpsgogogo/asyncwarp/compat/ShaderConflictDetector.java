package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.compat.IrisCompat.ShaderOptionEntry;
import com.fpsgogogo.asyncwarp.compat.IrisCompat.ShaderPackInspection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java dual-layer Iris shaderpack conflict detector for AsyncWarp 6DoF / Overscan reprojection.
 *
 * Layer 1: Curated exact option-key dictionary covering mainstream packs (BSL, BSL+Clrwl,
 *          MakeUp-UltraFast, Complementary Reimagined/Unbound, EuphoriaPatches, Photon, Bliss,
 *          Solas, Kappa, SEUS, Sildur's, IterationT, Chocapic13, Rethinking Voxels).
 * Layer 2: Menu-visible semantic fallback using both English and active Minecraft LanguageMap entries,
 *          strictly excluding sub-parameters and subtle underwater-only ripples (e.g. UNDERWATER_DISTORTION).
 */
public final class ShaderConflictDetector {
    private static final Pattern FORMATTING_CODE = Pattern.compile("§.");
    private static final Pattern TRAILING_BADGE_TAG = Pattern.compile("(?:\\s*\\[[-+*]\\])+\\s*$");

    public enum Severity {
        HIGH("screen.asyncwarp.bench.conflict.sev.high"),
        MEDIUM("screen.asyncwarp.bench.conflict.sev.medium");

        public final String labelKey;

        Severity(String labelKey) {
            this.labelKey = labelKey;
        }
    }

    public enum ConflictCategory {
        TAA(
                "screen.asyncwarp.bench.conflict.cat.taa",
                "screen.asyncwarp.bench.conflict.risk_short.taa",
                "screen.asyncwarp.bench.conflict.risk_detail.taa",
                Severity.HIGH
        ),
        MOTION_BLUR(
                "screen.asyncwarp.bench.conflict.cat.motion_blur",
                "screen.asyncwarp.bench.conflict.risk_short.motion_blur",
                "screen.asyncwarp.bench.conflict.risk_detail.motion_blur",
                Severity.HIGH
        ),
        VIGNETTE(
                "screen.asyncwarp.bench.conflict.cat.vignette",
                "screen.asyncwarp.bench.conflict.risk_short.vignette",
                "screen.asyncwarp.bench.conflict.risk_detail.vignette",
                Severity.HIGH
        ),
        DOF(
                "screen.asyncwarp.bench.conflict.cat.dof",
                "screen.asyncwarp.bench.conflict.risk_short.dof",
                "screen.asyncwarp.bench.conflict.risk_detail.dof",
                Severity.HIGH
        ),
        LENS_FLARE(
                "screen.asyncwarp.bench.conflict.cat.lens_flare",
                "screen.asyncwarp.bench.conflict.risk_short.lens_flare",
                "screen.asyncwarp.bench.conflict.risk_detail.lens_flare",
                Severity.HIGH
        ),
        LENS_DIRT(
                "screen.asyncwarp.bench.conflict.cat.lens_dirt",
                "screen.asyncwarp.bench.conflict.risk_short.lens_dirt",
                "screen.asyncwarp.bench.conflict.risk_detail.lens_dirt",
                Severity.HIGH
        ),
        CHROMATIC_ABERRATION(
                "screen.asyncwarp.bench.conflict.cat.chromatic_aberration",
                "screen.asyncwarp.bench.conflict.risk_short.chromatic_aberration",
                "screen.asyncwarp.bench.conflict.risk_detail.chromatic_aberration",
                Severity.MEDIUM
        ),
        CURVATURE_DISTORTION(
                "screen.asyncwarp.bench.conflict.cat.curvature_distortion",
                "screen.asyncwarp.bench.conflict.risk_short.curvature_distortion",
                "screen.asyncwarp.bench.conflict.risk_detail.curvature_distortion",
                Severity.HIGH
        );

        public final String nameKey;
        public final String shortRiskKey;
        public final String detailRiskKey;
        public final Severity severity;

        ConflictCategory(String nameKey, String shortRiskKey, String detailRiskKey, Severity severity) {
            this.nameKey = nameKey;
            this.shortRiskKey = shortRiskKey;
            this.detailRiskKey = detailRiskKey;
            this.severity = severity;
        }
    }

    public record DetectedConflict(
            ConflictCategory category,
            String optionKey,
            String displayName,
            boolean isBoolean,
            String currentValue,
            String currentValueLabel,
            String targetOffValue,
            String targetOffValueLabel,
            boolean active
    ) {
    }

    public record ScanReport(
            String packName,
            List<DetectedConflict> activeConflicts,
            List<DetectedConflict> alreadyOffMatches
    ) {
        public static ScanReport empty(String packName) {
            return new ScanReport(packName != null ? packName : "", List.of(), List.of());
        }
    }

    // Layer 1: Exact option-key dictionary (uppercase)
    private static final Map<ConflictCategory, List<String>> EXACT_KEYS = new EnumMap<>(ConflictCategory.class);
    private static final Set<String> COMBINED_AA_KEYS = Set.of("AA_TYPE", "ANTIALIASING", "ANTI_ALIASING", "AA_MODE", "AA");

    // Stage 2 exclusions
    private static final List<String> EXCLUDED_KEY_SUBSTRINGS = List.of(
            "SHADOW", "CLOUD", "WATER", "UNDERWATER", "REFLECT", "REFRACT",
            "FOG", "SKY", "HAND", "BLOCK", "ENTITY", "WAVING", "AMBIENT",
            "GODRAY", "LIGHT_SHAFT", "VOLUMETRIC", "SHARPEN", "RETRO", "PIXEL",
            "DEBUG", "SELECTIVE_TAA", "TAA_SELECTIVE", "TAA_SHARPEN", "TAA_JITTER",
            "TAA_BLEND", "TAA_CLAMP", "DOF_FOCUS", "DOF_APERTURE", "DOF_HEX", "DOF_BLUR",
            "DOF_VIEW_FOCUS", "WB_CHROMATIC", "LENS_FLARE_SHAPE"
    );

    private static final List<String> EXCLUDED_KEY_PREFIXES = List.of("AO_");

    private static final List<String> SUB_PARAM_SUFFIXES = List.of(
            "_STRENGTH", "_INTENSITY", "_AMOUNT", "_RADIUS", "_SAMPLES", "_QUALITY",
            "_SPEED", "_DISTANCE", "_SIZE", "_SCALE", "_FACTOR", "_MULTIPLIER",
            "_OPACITY", "_WEIGHT", "_TAPS", "_STEPS", "_STEP", "_THRESHOLD",
            "_X", "_Y", "_POWER", "_CONTRAST", "_FALLOFF", "_POINT",
            "_ROTATION", "_SHAPE", "_ANGLE", "_OFFSET", "_WIDTH", "_HEIGHT",
            "_COLOR", "_HUE", "_SATURATION", "_DEGREES", "_RINGS", "_BRIGHTNESS", "_GAMMA"
    );

    private static final List<String> NUMERIC_FALLBACK_SUFFIXES = List.of(
            "_STRENGTH", "_INTENSITY", "_AMOUNT"
    );

    private static final Set<ConflictCategory> NUMERIC_FALLBACK_CATEGORIES = Set.of(
            ConflictCategory.VIGNETTE,
            ConflictCategory.MOTION_BLUR,
            ConflictCategory.CHROMATIC_ABERRATION,
            ConflictCategory.LENS_FLARE,
            ConflictCategory.LENS_DIRT
    );

    private static final Set<String> OFF_LABELS = Set.of(
            "off", "none", "disabled", "disable", "false", "关", "关闭", "无", "禁用"
    );

    private static final Set<String> OFF_RAW_TOKENS = Set.of(
            "0", "0.0", "0.00", "0.000", "off", "none", "false"
    );

    private static final List<String> NON_OFF_LABEL_HINTS = List.of(
            "low", "auto", "normal", "default", "subtle", "fast", "smart", "smooth",
            "medium", "high", "ultra", "very weak", "weak", "moderate", "strong",
            "低", "自动", "默认", "正常", "柔和", "快速", "平滑", "中", "高"
    );

    private static final List<String> TEMPORAL_KEYWORDS = List.of(
            "taa", "temporal", "tsaa", "taau", "fsr", "时间抗锯齿", "时间采样"
    );

    private static final Map<ConflictCategory, List<String>> SEMANTIC_PHRASES = new EnumMap<>(ConflictCategory.class);

    static {
        EXACT_KEYS.put(ConflictCategory.TAA, List.of(
                "TAA", "TAA_DEFINE", "TAA_MODE", "TAA_ENABLED", "TAA_ENABLE", "TAA_FILTER",
                "TEMPORAL_AA", "TEMPORAL_FILTER", "TEMPORAL_UPSCALING", "TAAU", "FSR2",
                "TAA_QUALITY", "AA_TYPE", "ANTIALIASING", "ANTI_ALIASING", "AA_MODE", "AA"
        ));
        EXACT_KEYS.put(ConflictCategory.MOTION_BLUR, List.of(
                "MOTION_BLUR", "MOTION_BLUR_EFFECT", "MOTIONBLUR", "MOTION_BLURRING", "MOTION_BLUR_ENABLED",
                "MOTION_BLUR_ENABLE", "CAMERA_MOTION_BLUR", "MBLUR", "MB_ENABLE", "MOTION_BLUR_MODE"
        ));
        EXACT_KEYS.put(ConflictCategory.VIGNETTE, List.of(
                "VIGNETTE", "VIGNETTE_R", "VIGNETTE_ENABLED", "VIGNETTE_ENABLE",
                "ENABLE_VIGNETTE", "CAMERA_VIGNETTE", "SCREEN_VIGNETTE", "VIGNETTING"
        ));
        EXACT_KEYS.put(ConflictCategory.DOF, List.of(
                "DOF", "DOF_ENABLED", "DOF_ENABLE", "DEPTH_OF_FIELD",
                "CAMERA_DOF", "BOKEH_DOF", "DOF_MODE", "WORLD_BLUR",
                "DOF_SNEAKING", "TILT_SHIFT", "TILT_SHIFT2"
        ));
        EXACT_KEYS.put(ConflictCategory.LENS_FLARE, List.of(
                "LENS_FLARE", "LENSFLARE", "LENSFLARES", "LENSFLARE_MODE", "LENS_FLARE_ENABLED",
                "SUN_LENS_FLARE", "ANAMORPHIC_LENS_FLARE", "ANAMORPHIC_FLARE", "LENS_FLARE_MODE"
        ));
        EXACT_KEYS.put(ConflictCategory.LENS_DIRT, List.of(
                "DIRTY_LENS", "LENS_DIRT", "BLOOM_DIRT", "DIRTY_LENS_EFFECT",
                "CAMERA_DIRT", "LENS_SMUDGE", "LENS_DIRT_ENABLED"
        ));
        EXACT_KEYS.put(ConflictCategory.CHROMATIC_ABERRATION, List.of(
                "CHROMATIC_ABERRATION", "CHROMA_ABER", "CHROMA_ABERRATION",
                "CHROMATIC_ABER", "CA_ENABLED", "CA_MODE", "CHROMATIC_ABERRATION_MODE"
        ));
        EXACT_KEYS.put(ConflictCategory.CURVATURE_DISTORTION, List.of(
                "WORLD_CURVATURE", "CURVATURE", "CURVED_WORLD", "PLANET_CURVATURE",
                "CURVATURE_MODE", "CURVE_DISPLAY", "PANINI_PROJECTION",
                "LENS_DISTORTION", "CAMERA_DISTORTION", "FISHEYE",
                "FISH_EYE", "BARREL_DISTORTION", "SCREEN_DISTORTION", "OPTICAL_DISTORTION", "CAMERA_WARP"
        ));

        SEMANTIC_PHRASES.put(ConflictCategory.TAA, List.of(
                "temporal anti", "temporal filter", "temporal sampling", "时间抗锯齿", "时间采样"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.MOTION_BLUR, List.of(
                "motion blur", "动态模糊", "运动模糊"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.VIGNETTE, List.of(
                "vignette", "暗角", "晕影"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.DOF, List.of(
                "depth of field", "景深"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.LENS_FLARE, List.of(
                "lens flare", "镜头光晕", "镜头眩光"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.LENS_DIRT, List.of(
                "dirty lens", "lens dirt", "bloom dirt", "镜头污渍", "镜头灰尘"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.CHROMATIC_ABERRATION, List.of(
                "chromatic aberration", "chroma aberration", "色差", "边缘色散"
        ));
        SEMANTIC_PHRASES.put(ConflictCategory.CURVATURE_DISTORTION, List.of(
                "world curvature", "curved world", "fisheye", "lens distortion",
                "camera distortion", "barrel distortion", "世界弯曲", "鱼眼", "镜头畸变"
        ));
    }

    private ShaderConflictDetector() {
    }

    public static ScanReport scan(ShaderPackInspection inspection) {
        if (inspection == null || inspection.options() == null || inspection.options().isEmpty()) {
            return ScanReport.empty(inspection != null ? inspection.packName() : "");
        }
        Map<String, String> enLang = inspection.enUsLang() != null ? inspection.enUsLang() : Map.of();
        Map<String, String> activeLang = inspection.activeLang() != null ? inspection.activeLang() : Map.of();
        List<ShaderOptionEntry> options = inspection.options();

        Map<String, ShaderOptionEntry> byUpperKey = new LinkedHashMap<>();
        boolean hasVisibleMenuOptions = false;
        for (ShaderOptionEntry entry : options) {
            if (entry != null && entry.name() != null && !entry.name().isEmpty()) {
                byUpperKey.putIfAbsent(entry.name().toUpperCase(Locale.ROOT), entry);
                if (entry.visibleInMenu()) {
                    hasVisibleMenuOptions = true;
                }
            }
        }

        List<DetectedConflict> activeOut = new ArrayList<>();
        List<DetectedConflict> offOut = new ArrayList<>();
        Set<String> matchedKeys = new HashSet<>();
        Map<ConflictCategory, Boolean> categoryMatchedAny = new EnumMap<>(ConflictCategory.class);

        // Stage 1: Exact-key dictionary in deterministic priority order
        for (ConflictCategory cat : ConflictCategory.values()) {
            List<String> keys = EXACT_KEYS.getOrDefault(cat, List.of());
            for (String dictKey : keys) {
                ShaderOptionEntry entry = byUpperKey.get(dictKey);
                if (entry == null || matchedKeys.contains(entry.name())) continue;
                if (hasVisibleMenuOptions && !entry.visibleInMenu()) continue;
                DetectedConflict dc = evaluateOption(cat, entry, enLang, activeLang, byUpperKey);
                if (dc != null) {
                    matchedKeys.add(entry.name());
                    categoryMatchedAny.put(cat, true);
                    if (dc.active()) {
                        activeOut.add(dc);
                    } else {
                        offOut.add(dc);
                    }
                }
            }
        }

        // Stage 2a: Menu-visible semantic fallback (non-sub-parameter options only)
        for (ConflictCategory cat : ConflictCategory.values()) {
            for (ShaderOptionEntry entry : options) {
                if (entry == null || !entry.visibleInMenu() || matchedKeys.contains(entry.name())) continue;
                String upper = entry.name().toUpperCase(Locale.ROOT);
                if (isExcludedKey(upper) || hasSubParamSuffix(upper)) continue;
                if (matchesSemanticCategory(cat, entry, enLang, activeLang)) {
                    DetectedConflict dc = evaluateOption(cat, entry, enLang, activeLang, byUpperKey);
                    if (dc != null) {
                        matchedKeys.add(entry.name());
                        categoryMatchedAny.put(cat, true);
                        if (dc.active()) {
                            activeOut.add(dc);
                        } else {
                            offOut.add(dc);
                        }
                    }
                }
            }
        }

        // Stage 2b: Numeric-only fallback when a supported category had NO toggle option at all
        for (ConflictCategory cat : NUMERIC_FALLBACK_CATEGORIES) {
            if (Boolean.TRUE.equals(categoryMatchedAny.get(cat))) continue;
            for (ShaderOptionEntry entry : options) {
                if (entry == null || !entry.visibleInMenu() || entry.isBoolean() || matchedKeys.contains(entry.name())) {
                    continue;
                }
                String upper = entry.name().toUpperCase(Locale.ROOT);
                if (isExcludedKey(upper) || !hasNumericFallbackSuffix(upper)) continue;
                if (!matchesSemanticCategory(cat, entry, enLang, activeLang)) continue;
                if (!containsExplicitZeroOrOff(entry, enLang, activeLang)) continue;

                DetectedConflict dc = evaluateOption(cat, entry, enLang, activeLang, byUpperKey);
                if (dc != null) {
                    matchedKeys.add(entry.name());
                    categoryMatchedAny.put(cat, true);
                    if (dc.active()) {
                        activeOut.add(dc);
                    } else {
                        offOut.add(dc);
                    }
                    break;
                }
            }
        }

        return new ScanReport(
                inspection.packName(),
                Collections.unmodifiableList(activeOut),
                Collections.unmodifiableList(offOut)
        );
    }

    private static boolean isExcludedKey(String upper) {
        for (String prefix : EXCLUDED_KEY_PREFIXES) {
            if (upper.startsWith(prefix)) return true;
        }
        for (String sub : EXCLUDED_KEY_SUBSTRINGS) {
            if (upper.contains(sub)) return true;
        }
        return false;
    }

    private static boolean hasSubParamSuffix(String upper) {
        for (String suffix : SUB_PARAM_SUFFIXES) {
            if (upper.endsWith(suffix)) return true;
        }
        return false;
    }

    private static boolean hasNumericFallbackSuffix(String upper) {
        for (String suffix : NUMERIC_FALLBACK_SUFFIXES) {
            if (upper.endsWith(suffix)) return true;
        }
        return false;
    }

    private static boolean matchesSemanticCategory(
            ConflictCategory cat,
            ShaderOptionEntry entry,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        String keyNorm = entry.name().replace('_', ' ').toLowerCase(Locale.ROOT);
        String enTitle = stripFormatting(enLang.getOrDefault("option." + entry.name(), "")).toLowerCase(Locale.ROOT);
        String acTitle = stripFormatting(activeLang.getOrDefault("option." + entry.name(), "")).toLowerCase(Locale.ROOT);
        String hay = keyNorm + " " + enTitle + " " + acTitle;

        if (cat == ConflictCategory.TAA && hay.contains("selective")) {
            return false;
        }
        if (cat == ConflictCategory.CURVATURE_DISTORTION) {
            if (hay.contains("underwater") || hay.contains("heat") || hay.contains("portal") || hay.contains("nether")) {
                return false;
            }
        }
        List<String> phrases = SEMANTIC_PHRASES.getOrDefault(cat, List.of());
        for (String phrase : phrases) {
            if (hay.contains(phrase)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsExplicitZeroOrOff(
            ShaderOptionEntry entry,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        for (String av : entry.allowedValues()) {
            String raw = av.trim().toLowerCase(Locale.ROOT);
            if (raw.equals("0") || raw.equals("0.0") || raw.equals("0.00") || raw.equals("0.000")) {
                return true;
            }
            String enL = cleanLower(enLang.get("value." + entry.name() + "." + av));
            String acL = cleanLower(activeLang.get("value." + entry.name() + "." + av));
            if (OFF_LABELS.contains(enL) || OFF_LABELS.contains(acL)) {
                return true;
            }
        }
        return false;
    }

    private static DetectedConflict evaluateOption(
            ConflictCategory cat,
            ShaderOptionEntry entry,
            Map<String, String> enLang,
            Map<String, String> activeLang,
            Map<String, ShaderOptionEntry> byUpperKey
    ) {
        String key = entry.name();
        String upper = key.toUpperCase(Locale.ROOT);
        String displayName = firstNonEmpty(
                stripFormatting(activeLang.get("option." + key)),
                stripFormatting(enLang.get("option." + key)),
                key
        );

        if (entry.isBoolean()) {
            boolean inverted = upper.startsWith("DISABLE_") || upper.startsWith("NO_") || upper.startsWith("HIDE_");
            boolean curBool = Boolean.parseBoolean(entry.currentValue());
            boolean active = inverted ? !curBool : curBool;
            String target = inverted ? "true" : "false";
            String curLabel = curBool ? "ON" : "OFF";
            String targetLabel = inverted ? "ON" : "OFF";
            return new DetectedConflict(
                    cat, key, displayName, true,
                    Boolean.toString(curBool), curLabel,
                    target, targetLabel,
                    active
            );
        }

        List<String> allowed = entry.allowedValues();
        if (allowed == null || allowed.isEmpty()) {
            return null;
        }

        String curVal = entry.currentValue() != null ? entry.currentValue() : "";
        boolean isCombinedAa = (cat == ConflictCategory.TAA && COMBINED_AA_KEYS.contains(upper));
        boolean isMakeUpAaType = (cat == ConflictCategory.TAA && "AA_TYPE".equals(upper));

        String targetOffVal;
        boolean active;

        if (isCombinedAa) {
            boolean packHasTemporalAa = false;
            for (String av : allowed) {
                if (isTemporalValue(key, av, enLang, activeLang)) {
                    packHasTemporalAa = true;
                    break;
                }
            }
            if (!packHasTemporalAa) {
                return null;
            }
            // Prefer pure spatial AA (FXAA/SMAA) if available; otherwise explicit OFF/0.
            targetOffVal = findSpatialAaFallback(key, allowed, enLang, activeLang);
            if (targetOffVal == null) {
                targetOffVal = findStandardOffValue(key, allowed, enLang, activeLang);
            }
            if (targetOffVal == null) {
                return null;
            }
            if (isMakeUpAaType) {
                // MakeUp AA_TYPE=1 ("Denoise") STILL enables fastTaa & taaOffset!
                active = !curVal.equals(targetOffVal);
            } else {
                active = isTemporalValue(key, curVal, enLang, activeLang) && !curVal.equals(targetOffVal);
            }
        } else {
            targetOffVal = findStandardOffValue(key, allowed, enLang, activeLang);
            if (targetOffVal == null) {
                return null;
            }
            active = !curVal.equals(targetOffVal);
            // Complementary: TAA_DEFINE=-1 ("Set By DQ") enables TAA only when DETAIL_QUALITY >= 2
            if (active && "TAA_DEFINE".equals(upper) && "-1".equals(curVal)) {
                ShaderOptionEntry dq = byUpperKey != null ? byUpperKey.get("DETAIL_QUALITY") : null;
                if (dq != null && dq.currentValue() != null) {
                    try {
                        if (Integer.parseInt(dq.currentValue().trim()) < 2) {
                            active = false;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        String curLabel = resolveValueLabel(key, curVal, enLang, activeLang);
        String targetLabel = resolveValueLabel(key, targetOffVal, enLang, activeLang);
        return new DetectedConflict(
                cat, key, displayName, false,
                curVal, curLabel,
                targetOffVal, targetLabel,
                active
        );
    }

    private static boolean isTemporalValue(
            String key,
            String val,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        String enL = cleanLower(enLang.get("value." + key + "." + val));
        String acL = cleanLower(activeLang.get("value." + key + "." + val));
        String raw = val != null ? val.trim().toLowerCase(Locale.ROOT) : "";
        String hay = raw + " " + enL + " " + acL;
        for (String kw : TEMPORAL_KEYWORDS) {
            if (hay.contains(kw)) return true;
        }
        return false;
    }

    private static String findSpatialAaFallback(
            String key,
            List<String> allowed,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        for (String av : allowed) {
            String enL = cleanLower(enLang.get("value." + key + "." + av));
            String acL = cleanLower(activeLang.get("value." + key + "." + av));
            String raw = av.trim().toLowerCase(Locale.ROOT);
            String hay = raw + " " + enL + " " + acL;
            boolean isSpatial = hay.contains("fxaa") || hay.contains("smaa");
            boolean isHybridTemporal = hay.contains("taa") || hay.contains("temporal")
                    || hay.contains("tsaa") || hay.contains("+");
            if (isSpatial && !isHybridTemporal) {
                return av;
            }
        }
        return null;
    }

    private static String findStandardOffValue(
            String key,
            List<String> allowed,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        // Pass 1: Explicit localized OFF/NONE/DISABLED/FALSE label (stripping trailing [-] / [+] / [*] badges)
        for (String av : allowed) {
            String enL = stripTrailingBadges(cleanLower(enLang.get("value." + key + "." + av)));
            String acL = stripTrailingBadges(cleanLower(activeLang.get("value." + key + "." + av)));
            if (OFF_LABELS.contains(enL) || OFF_LABELS.contains(acL)) {
                return av;
            }
        }
        // Pass 2: Raw zero/off token, rejecting labels like Fast/Smooth/Low/Auto (e.g. BSL TAA_MODE 0=Fast)
        for (String av : allowed) {
            String raw = av.trim().toLowerCase(Locale.ROOT);
            if (!OFF_RAW_TOKENS.contains(raw)) continue;
            String enL = cleanLower(enLang.get("value." + key + "." + av));
            String acL = cleanLower(activeLang.get("value." + key + "." + av));
            if (looksLikeNonOffLabel(enL) || looksLikeNonOffLabel(acL)) {
                continue;
            }
            return av;
        }
        return null;
    }

    private static boolean looksLikeNonOffLabel(String cleanLowerLabel) {
        if (cleanLowerLabel == null || cleanLowerLabel.isEmpty()) return false;
        for (String hint : NON_OFF_LABEL_HINTS) {
            if (cleanLowerLabel.equals(hint) || cleanLowerLabel.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private static String resolveValueLabel(
            String key,
            String val,
            Map<String, String> enLang,
            Map<String, String> activeLang
    ) {
        return firstNonEmpty(
                stripFormatting(activeLang.get("value." + key + "." + val)),
                stripFormatting(enLang.get("value." + key + "." + val)),
                val
        );
    }

    private static String stripTrailingBadges(String s) {
        if (s == null || s.isEmpty()) return "";
        return TRAILING_BADGE_TAG.matcher(s).replaceAll("").trim();
    }

    private static String cleanLower(String s) {
        return stripFormatting(s).trim().toLowerCase(Locale.ROOT);
    }

    private static String stripFormatting(String s) {
        if (s == null || s.isEmpty()) return "";
        return FORMATTING_CODE.matcher(s).replaceAll("").trim();
    }

    private static String firstNonEmpty(String a, String b, String fallback) {
        if (a != null && !a.isEmpty()) return a;
        if (b != null && !b.isEmpty()) return b;
        return fallback != null ? fallback : "";
    }
}
