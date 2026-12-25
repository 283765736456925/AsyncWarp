package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Screenshot.class)
public abstract class ScreenshotMixin {
    /**
     * When F2 screenshot captures Minecraft's mainRenderTarget while the split Overscan+Overlay pipeline
     * is active, composite the center 1:1 crop of OverscanWorldTarget + OverlayHudTarget onto mainRenderTarget
     * first so F2 screenshots always save crisp native-resolution world + hand + HUD.
     */
    @Inject(method = "takeScreenshot", at = @At("HEAD"))
    private static void asyncwarp$compositeBeforeScreenshot(RenderTarget framebuffer, CallbackInfoReturnable<NativeImage> cir) {
        AsyncWarpController.get().prepareScreenshotIfNeeded(framebuffer);
    }
}
