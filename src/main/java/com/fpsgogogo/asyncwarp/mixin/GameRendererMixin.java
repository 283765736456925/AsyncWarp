package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//? if <1.21 {
/*import com.mojang.blaze3d.vertex.PoseStack;
*///?}
import net.minecraft.client.Camera;
//? if >=1.21 {
import net.minecraft.client.DeltaTracker;
//?}
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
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
    private float fov;

    @Shadow
    private float oldFov;

    @Shadow
    public abstract float getDepthFar();

    @Unique
    private double asyncwarp$lastWorldFovDeg = 70.0;

    @Unique
    private float asyncwarp$lastWorldFovMod = 1.0f;

    //? if <1.21 {
    /*@Unique
    private float asyncwarp$lastCameraRollDeg = 0.0f;
    *///?}

    @Inject(method = "tickFov", at = @At("TAIL"))
    private void asyncwarp$onTickFov(CallbackInfo ci) {
        float target = 1.0F;
        if (this.minecraft.getCameraEntity() instanceof AbstractClientPlayer player) {
            target = player.getFieldOfViewModifier();
        }
        AsyncWarpController.get().getTrajectoryTracker().onFovTicked(this.oldFov, this.fov, target);
    }

    @Inject(method = "getFov", at = @At("RETURN"))
    private void asyncwarp$captureWorldFov(Camera camera, float partialTicks, boolean useFOVSetting, CallbackInfoReturnable<Double> cir) {
        if (useFOVSetting) {
            this.asyncwarp$lastWorldFovDeg = cir.getReturnValueD();
            this.asyncwarp$lastWorldFovMod = Mth.lerp(partialTicks, this.oldFov, this.fov);
        }
    }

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
    //? if >=1.21 {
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

    @Inject(method = "render", at = @At("RETURN"))
    private void asyncwarp$afterGameRendererRender(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onAfterGameRendererRender();
    }

    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V"
            )
    )
    private void asyncwarp$captureWorldMatricesAndPose(
            LevelRenderer levelRenderer,
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            Camera camera,
            GameRenderer gameRenderer,
            LightTexture lightTexture,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            Operation<Void> original
    ) {
        AsyncWarpController.get().onWorldCameraCaptured(
                this.minecraft,
                camera,
                frustumMatrix,
                projectionMatrix,
                this.getDepthFar(),
                this.asyncwarp$lastWorldFovDeg,
                this.asyncwarp$lastWorldFovMod
        );
        original.call(levelRenderer, deltaTracker, renderBlockOutline, camera, gameRenderer, lightTexture, frustumMatrix, projectionMatrix);
    }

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
    //?} else {
    /*@Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel(FJLcom/mojang/blaze3d/vertex/PoseStack;)V"
            )
    )
    private void asyncwarp$beforeRenderLevel(float partialTicks, long nanoTime, boolean renderLevel, CallbackInfo ci) {
        boolean hasPostEffect = (this.postEffect != null && this.effectActive);
        AsyncWarpController.get().onBeforeRenderLevel(this.minecraft, hasPostEffect);
    }

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;bindWrite(Z)V",
                    ordinal = 0,
                    shift = At.Shift.AFTER
            )
    )
    private void asyncwarp$beforeGuiRender(float partialTicks, long nanoTime, boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onBeforeGuiRender(this.minecraft);
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void asyncwarp$afterGameRendererRender(float partialTicks, long nanoTime, boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onAfterGameRendererRender();
    }

    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/ForgeHooksClient;onCameraSetup(Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/Camera;F)Lnet/minecraftforge/client/event/ViewportEvent$ComputeCameraAngles;",
                    remap = false
            )
    )
    private net.minecraftforge.client.event.ViewportEvent.ComputeCameraAngles asyncwarp$captureForgeCameraRoll(
            GameRenderer renderer,
            Camera camera,
            float partialTicks,
            Operation<net.minecraftforge.client.event.ViewportEvent.ComputeCameraAngles> original
    ) {
        net.minecraftforge.client.event.ViewportEvent.ComputeCameraAngles setup = original.call(renderer, camera, partialTicks);
        this.asyncwarp$lastCameraRollDeg = setup != null ? setup.getRoll() : 0.0f;
        return setup;
    }

    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V"
            )
    )
    private void asyncwarp$captureWorldMatricesAndPose(
            LevelRenderer levelRenderer,
            PoseStack poseStack,
            float partialTicks,
            long finishTimeNano,
            boolean renderBlockOutline,
            Camera camera,
            GameRenderer gameRenderer,
            LightTexture lightTexture,
            Matrix4f projectionMatrix,
            Operation<Void> original
    ) {
        AsyncWarpController.get().onWorldCameraCaptured(
                this.minecraft,
                camera,
                partialTicks,
                this.asyncwarp$lastCameraRollDeg,
                poseStack.last().pose(),
                projectionMatrix,
                this.getDepthFar(),
                this.asyncwarp$lastWorldFovDeg,
                this.asyncwarp$lastWorldFovMod
        );
        original.call(levelRenderer, poseStack, partialTicks, finishTimeNano, renderBlockOutline, camera, gameRenderer, lightTexture, projectionMatrix);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;clear(IZ)V",
                    ordinal = 0
            )
    )
    private void asyncwarp$beforeRenderHand(float partialTicks, long finishTimeNano, PoseStack poseStack, CallbackInfo ci) {
        AsyncWarpController.get().onBeforeRenderHand(this.minecraft);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/Camera;F)V",
                    shift = At.Shift.AFTER
            )
    )
    private void asyncwarp$afterRenderHand(float partialTicks, long finishTimeNano, PoseStack poseStack, CallbackInfo ci) {
        AsyncWarpController.get().onAfterRenderHand(this.minecraft);
    }
    *///?}
}
