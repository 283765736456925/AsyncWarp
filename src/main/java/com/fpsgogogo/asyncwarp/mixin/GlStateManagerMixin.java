package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Preserves accurate premultiplied destination alpha when rendering the unwarped first-person hand
 * and 2D HUD onto our transparent (0, 0, 0, 0) OverlayHudTarget.
 *
 * Handles three vanilla MC cases cleanly:
 *  1) Multiplicative fullscreen filters like Gui.renderVignette (ZERO, ONE_MINUS_SRC_COLOR, ONE, ZERO):
 *     redirect alpha factors to (ZERO, ONE) so vignette NEVER stamps alpha=1.0 across empty world pixels!
 *  2) Standard alpha blends (defaultBlendFunc: SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ZERO):
 *     redirect dstAlpha ZERO -> ONE_MINUS_SRC_ALPHA for exact premultiplied alpha accumulation.
 *  3) Crosshair invert blend (ONE_MINUS_DST_COLOR, ONE_MINUS_SRC_COLOR, ONE, ZERO):
 *     redirect alpha factors to (ZERO, ONE) so opaque black backgrounds in custom crosshair textures
 *     never stamp alpha=1.0 onto OverlayHudTarget while preserving existing destination alpha.
 */
@Mixin(GlStateManager.class)
public abstract class GlStateManagerMixin {
    @Shadow
    public static void _blendFuncSeparate(int srcFactor, int dstFactor, int srcFactorAlpha, int dstFactorAlpha) {
        throw new AssertionError();
    }

    @Shadow
    public static void _viewport(int x, int y, int width, int height) {
        throw new AssertionError();
    }

    /**
     * When a mod (e.g. Ars Nouveau SkyTextureHandler) binds its own native-sized (winW x winH) offscreen
     * FBO via bindWrite(true) mid-frame and then either:
     *  (a) restores OverscanWorldTarget via bindWrite(false) / _glBindFramebuffer without resetting glViewport, or
     *  (b) invokes vanilla world rendering (such as LevelRenderer.renderSky) while Iris shaders are active,
     *      causing Iris ExtendedShader.apply() to bind Iris's full-overscan GlFramebuffer without resetting glViewport,
     * immediately restore the full overscan viewport (0, 0, worldW, worldH).
     */
    @Inject(method = "_glBindFramebuffer", at = @At("TAIL"))
    private static void asyncwarp$restoreOverscanViewportOnWorldBind(int target, int framebuffer, CallbackInfo ci) {
        if (!AsyncWarpController.isOverscanWorldActive() || IrisCompat.isShadowPassActive()) {
            return;
        }
        if (target != GL30.GL_FRAMEBUFFER && target != GL30.GL_DRAW_FRAMEBUFFER) {
            return;
        }
        int worldW = AsyncWarpController.getActiveWorldW();
        int worldH = AsyncWarpController.getActiveWorldH();
        if (framebuffer == AsyncWarpController.getActiveWorldFboId()) {
            if (GlStateManager.Viewport.x() != 0
                    || GlStateManager.Viewport.y() != 0
                    || GlStateManager.Viewport.width() != worldW
                    || GlStateManager.Viewport.height() != worldH) {
                AsyncWarpController.logViewportGuardOnce("_glBindFramebuffer");
            }
            _viewport(0, 0, worldW, worldH);
            return;
        }
        // Fast-path: only inspect Iris FBOs when a stale native-window viewport (0, 0, winW, winH) is active
        if (framebuffer > 0
                && GlStateManager.Viewport.x() == 0
                && GlStateManager.Viewport.y() == 0
                && GlStateManager.Viewport.width() == AsyncWarpController.getActiveWinW()
                && GlStateManager.Viewport.height() == AsyncWarpController.getActiveWinH()
                && IrisCompat.isIrisFullResFramebuffer(framebuffer, worldW, worldH)) {
            AsyncWarpController.logViewportGuardOnce("_glBindFramebuffer(Iris)");
            _viewport(0, 0, worldW, worldH);
        }
    }

    /**
     * When OverscanWorldTarget or an Iris full-overscan GBuffer/Composite FBO is the active draw FBO
     * and a mod explicitly passes window.getWidth()/getHeight() to RenderSystem.viewport / GlStateManager._viewport,
     * remap it to the overscan dimensions so sky, particles, clouds, translucent blocks, and RenderLevelStageEvent
     * overlays align 1:1.
     */
    @Inject(method = "_viewport", at = @At("HEAD"), cancellable = true)
    private static void asyncwarp$expandNativeViewportOnOverscanWorld(
            int x, int y, int width, int height, CallbackInfo ci) {
        if (!AsyncWarpController.isOverscanWorldActive() || IrisCompat.isShadowPassActive()) {
            return;
        }
        int worldW = AsyncWarpController.getActiveWorldW();
        int worldH = AsyncWarpController.getActiveWorldH();
        if (x == 0 && y == 0
                && width == AsyncWarpController.getActiveWinW()
                && height == AsyncWarpController.getActiveWinH()
                && (width != worldW || height != worldH)) {
            int drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            if (drawFbo == AsyncWarpController.getActiveWorldFboId()
                    || IrisCompat.isIrisFullResFramebuffer(drawFbo, worldW, worldH)) {
                AsyncWarpController.logViewportGuardOnce(
                        drawFbo == AsyncWarpController.getActiveWorldFboId() ? "_viewport" : "_viewport(Iris)");
                _viewport(0, 0, worldW, worldH);
                ci.cancel();
            }
        }
    }

    @Inject(method = "_blendFunc", at = @At("HEAD"), cancellable = true)
    private static void asyncwarp$preserveOverlayAlphaOnBlendFunc(int sourceFactor, int destFactor, CallbackInfo ci) {
        if (!AsyncWarpController.isCapturingOverlay()) {
            return;
        }
        if (sourceFactor == GL11.GL_ZERO) {
            _blendFuncSeparate(sourceFactor, destFactor, GL11.GL_ZERO, GL11.GL_ONE);
            ci.cancel();
            return;
        }
        if (sourceFactor == GL11.GL_SRC_ALPHA && destFactor == GL11.GL_ONE_MINUS_SRC_ALPHA) {
            _blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            ci.cancel();
            return;
        }
        if (sourceFactor == GL11.GL_SRC_ALPHA && destFactor == GL11.GL_ZERO) {
            _blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE, GL11.GL_ZERO);
            ci.cancel();
            return;
        }
        if (sourceFactor == GL11.GL_ONE_MINUS_DST_COLOR && destFactor == GL11.GL_ONE_MINUS_SRC_COLOR) {
            _blendFuncSeparate(sourceFactor, destFactor, GL11.GL_ZERO, GL11.GL_ONE);
            ci.cancel();
        }
    }

    @Inject(method = "_blendFuncSeparate", at = @At("HEAD"), cancellable = true)
    private static void asyncwarp$preserveOverlayAlphaOnBlendFuncSeparate(
            int srcFactor, int dstFactor, int srcFactorAlpha, int dstFactorAlpha, CallbackInfo ci) {
        if (!AsyncWarpController.isCapturingOverlay()) {
            return;
        }
        if (srcFactor == GL11.GL_ZERO && (srcFactorAlpha != GL11.GL_ZERO || dstFactorAlpha != GL11.GL_ONE)) {
            _blendFuncSeparate(srcFactor, dstFactor, GL11.GL_ZERO, GL11.GL_ONE);
            ci.cancel();
            return;
        }
        if (srcFactor == GL11.GL_SRC_ALPHA && dstFactor == GL11.GL_ONE_MINUS_SRC_ALPHA
                && (srcFactorAlpha != GL11.GL_ONE || dstFactorAlpha != GL11.GL_ONE_MINUS_SRC_ALPHA)) {
            _blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            ci.cancel();
            return;
        }
        if (srcFactor == GL11.GL_SRC_ALPHA && dstFactor == GL11.GL_ZERO
                && (srcFactorAlpha != GL11.GL_ONE || dstFactorAlpha != GL11.GL_ZERO)) {
            _blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE, GL11.GL_ZERO);
            ci.cancel();
            return;
        }
        if (srcFactor == GL11.GL_ONE_MINUS_DST_COLOR && dstFactor == GL11.GL_ONE_MINUS_SRC_COLOR
                && (srcFactorAlpha != GL11.GL_ZERO || dstFactorAlpha != GL11.GL_ONE)) {
            _blendFuncSeparate(srcFactor, dstFactor, GL11.GL_ZERO, GL11.GL_ONE);
            ci.cancel();
            return;
        }
        if (!(srcFactor == GL11.GL_SRC_ALPHA && dstFactor == GL11.GL_ZERO)
                && srcFactorAlpha == GL11.GL_ONE && dstFactorAlpha == GL11.GL_ZERO) {
            _blendFuncSeparate(srcFactor, dstFactor, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            ci.cancel();
        }
    }
}
