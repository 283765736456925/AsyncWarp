package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    /**
     * Keeps glowing entity outline blit aligned with OverscanWorldTarget dimensions when overscan is active.
     */
    @WrapOperation(
            method = "doEntityOutline",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(IIZ)V"
            )
    )
    private void asyncwarp$scaleEntityOutlineToOverscan(
            RenderTarget entityTarget, int width, int height, boolean disableBlend, Operation<Void> original) {
        RenderTarget override = AsyncWarpController.get().getActiveMainTargetOverride();
        if (override != null) {
            original.call(entityTarget, override.width, override.height, disableBlend);
        } else {
            original.call(entityTarget, width, height, disableBlend);
        }
    }
}
