package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {
    @WrapOperation(
            method = "flipFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V",
                    remap = false
            )
    )
    private static void asyncwarp$skipOrMeasureGlSwap(long windowId, Operation<Void> original) {
        AsyncWarpController ctrl = AsyncWarpController.get();
        if (ctrl.isPresentingActive()) {
            return;
        }
        long swapStart = System.nanoTime();
        original.call(windowId);
        ctrl.onVanillaGlSwapCompleted(swapStart, System.nanoTime());
    }
}
