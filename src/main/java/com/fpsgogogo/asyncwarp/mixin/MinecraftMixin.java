package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Shadow
    @Final
    private Window window;

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(II)V"
            )
    )
    private boolean asyncwarp$exportOrBlitToScreen(RenderTarget mainTarget, int width, int height) {
        AsyncWarpController controller = AsyncWarpController.get();
        controller.onEndOfFrame((Minecraft) (Object) this, mainTarget);
        // Suppress redundant GL backbuffer blit while Vulkan overlay is actively presenting
        return !controller.isPresentingActive();
    }

    @Inject(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/platform/Window;updateDisplay()V",
                    shift = At.Shift.AFTER
            )
    )
    private void asyncwarp$applyArtificialWorldFpsCap(boolean renderLevel, CallbackInfo ci) {
        int cap = AsyncWarpConfig.get().getArtificialWorldFpsCap();
        if (cap > 0) {
            RenderSystem.limitDisplayFPS(cap);
        }
    }

    @Inject(method = "resizeDisplay", at = @At("TAIL"))
    private void asyncwarp$onResizeDisplay(CallbackInfo ci) {
        AsyncWarpController.get().onDisplayResized(this.window.getWidth(), this.window.getHeight());
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void asyncwarp$onClose(CallbackInfo ci) {
        AsyncWarpController.get().shutdownOnRenderThread();
    }
}
