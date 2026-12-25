package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {
    @WrapWithCondition(
            method = "flipFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"
            )
    )
    private static boolean asyncwarp$skipGlSwapWhenPresentingVulkan(long windowId) {
        return !AsyncWarpController.get().isPresentingActive();
    }
}
