package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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

    /**
     * Defense-in-depth against mods that bypass GlStateManager with raw GL30.glBindFramebuffer / GL11.glViewport
     * mid-frame: ensure OverscanWorldTarget has full overscan viewport before particles, clouds, weather,
     * and every NeoForge RenderLevelStageEvent (e.g. JourneyMap waypoint beams).
     */
    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    //? if >=1.21 {
                    target = "Lnet/minecraft/client/particle/ParticleEngine;render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V"
                    //?} else {
                    /*target = "Lnet/minecraft/client/particle/ParticleEngine;render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
                    remap = false
                    *///?}
            )
    )
    private void asyncwarp$ensureOverscanViewportBeforeParticles(CallbackInfo ci) {
        AsyncWarpController.get().ensureOverscanViewportIfWorldBound();
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    //? if neoforge {
                    target = "Lnet/neoforged/neoforge/client/ClientHooks;dispatchRenderStage(Lnet/neoforged/neoforge/client/event/RenderLevelStageEvent$Stage;Lnet/minecraft/client/renderer/LevelRenderer;Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;ILnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;)V"
                    //?} else {
                    /*target = "Lnet/minecraftforge/client/ForgeHooksClient;dispatchRenderStage(Lnet/minecraftforge/client/event/RenderLevelStageEvent$Stage;Lnet/minecraft/client/renderer/LevelRenderer;Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;ILnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;)V",
                    remap = false
                    *///?}
            )
    )
    private void asyncwarp$ensureOverscanViewportBeforeRenderStage(CallbackInfo ci) {
        AsyncWarpController.get().ensureOverscanViewportIfWorldBound();
    }

    @Inject(method = "renderClouds", at = @At("HEAD"))
    private void asyncwarp$ensureOverscanViewportBeforeClouds(CallbackInfo ci) {
        AsyncWarpController.get().ensureOverscanViewportIfWorldBound();
    }

    @Inject(method = "renderSnowAndRain", at = @At("HEAD"))
    private void asyncwarp$ensureOverscanViewportBeforeWeather(CallbackInfo ci) {
        AsyncWarpController.get().ensureOverscanViewportIfWorldBound();
    }
}
