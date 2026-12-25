package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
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
 *     redirect dstAlpha ZERO -> ONE_MINUS_SRC_ALPHA so transparent crosshair texels preserve background alpha.
 */
@Mixin(GlStateManager.class)
public abstract class GlStateManagerMixin {
    @Shadow
    public static void _blendFuncSeparate(int srcFactor, int dstFactor, int srcFactorAlpha, int dstFactorAlpha) {
        throw new AssertionError();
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
        if (srcFactorAlpha == GL11.GL_ONE && dstFactorAlpha == GL11.GL_ZERO) {
            _blendFuncSeparate(srcFactor, dstFactor, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            ci.cancel();
        }
    }
}
