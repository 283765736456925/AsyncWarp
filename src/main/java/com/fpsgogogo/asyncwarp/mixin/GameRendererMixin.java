package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Shadow
    @Final
    Minecraft minecraft;

    @Shadow
    @Final
    private Camera mainCamera;

    @Shadow
    @Nullable
    PostChain postEffect;

    @Shadow
    private boolean effectActive;

    @Shadow
    public abstract float getDepthFar();

    /**
     * Expands the projection matrix symmetrically (m00 /= scaleX, m11 /= scaleY) while rendering
     * the overscanned 3D world and computing its cull frustum. Disabled before renderItemInHand.
     */
    @Inject(method = "getProjectionMatrix", at = @At("RETURN"))
    private void asyncwarp$applyOverscanToProjection(double fov, CallbackInfoReturnable<Matrix4f> cir) {
        AsyncWarpController ctrl = AsyncWarpController.get();
        if (ctrl.isOverscanProjectionActive()) {
            ctrl.applyOverscanToProjection(cir.getReturnValue());
        }
    }

    /**
     * Right before renderLevel() inside GameRenderer.render(): activate split Overscan World + Overlay pipeline.
     */
    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel(Lnet/minecraft/client/DeltaTracker;)V"
            )
    )
    private void asyncwarp$beforeRenderLevel(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        boolean hasPostEffect = (this.postEffect != null && this.effectActive);
        AsyncWarpController.get().onBeforeRenderLevel(this.minecraft, hasPostEffect);
    }

    /**
     * Right after world rendering + doEntityOutline + postEffect finish and before 2D GUI rendering begins:
     * restore mainRenderTarget override and switch write target to OverlayHudTarget (preserving 1st-person hand).
     */
    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;bindWrite(Z)V",
                    ordinal = 0,
                    shift = At.Shift.AFTER
            )
    )
    private void asyncwarp$beforeGuiRender(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onBeforeGuiRender(this.minecraft);
    }

    /** Safety cleanup at end of GameRenderer.render(). */
    @Inject(method = "render", at = @At("RETURN"))
    private void asyncwarp$afterGameRendererRender(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onAfterGameRendererRender();
    }

    /**
     * Captures the EXACT final world projection matrix (including Overscan, bobHurt, bobView, confusion)
     * and camera pose right when GameRenderer submits it to RenderSystem.
     */
    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;resetProjectionMatrix(Lorg/joml/Matrix4f;)V",
                    ordinal = 0
            )
    )
    private void asyncwarp$captureWorldProjectionAndPose(GameRenderer instance, Matrix4f worldProjWithBob, Operation<Void> original) {
        AsyncWarpController.get().onWorldCameraCaptured(
                this.minecraft,
                this.mainCamera,
                worldProjWithBob,
                this.getDepthFar()
        );
        original.call(instance, worldProjWithBob);
    }

    /**
     * CRITICAL: Inject BEFORE RenderSystem.clear(256) in renderLevel() so clearing depth for the
     * first-person hand clears OverlayHudTarget's depth buffer and NEVER wipes OverscanWorldTarget's depth!
     */
    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;clear(IZ)V",
                    ordinal = 0
            )
    )
    private void asyncwarp$beforeRenderHand(DeltaTracker deltaTracker, CallbackInfo ci) {
        AsyncWarpController.get().onBeforeRenderHand(this.minecraft);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/Camera;FLorg/joml/Matrix4f;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void asyncwarp$afterRenderHand(DeltaTracker deltaTracker, CallbackInfo ci) {
        AsyncWarpController.get().onAfterRenderHand(this.minecraft);
    }
}
