package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.core.DeltaTrackerTimerAccess;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.locks.LockSupport;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Shadow
    @Final
    private Window window;

    @Shadow
    @Final
    private DeltaTracker.Timer timer;

    @Shadow
    private int frames;

    /**
     * Transparently redirects mc.getMainRenderTarget() to OverscanWorldTarget during 3D world rendering.
     */
    @Inject(method = "getMainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void asyncwarp$redirectMainRenderTargetForWorld(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget override = AsyncWarpController.get().getActiveMainTargetOverride();
        if (override != null) {
            cir.setReturnValue(override);
        }
    }

    /**
     * Captures the exact wall-clock instant when DeltaTracker.Timer#advanceTime runs so
     * CameraTrajectoryTracker can PLL-lock tickOriginNanos without integer-ms velocity sawtooth.
     */
    @WrapOperation(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceTime(JZ)I"
            )
    )
    private int asyncwarp$captureTimerAdvance(
            DeltaTracker.Timer timer, long timeMs, boolean advanceGameTime, Operation<Integer> original) {
        AsyncWarpController controller = AsyncWarpController.get();
        controller.resetSkippedLoopFlag();
        long nowNs = System.nanoTime();
        int ticks = original.call(timer, timeMs, advanceGameTime);
        if (advanceGameTime) {
            controller.onTimerAdvanced(timeMs, nowNs, ticks);
        }
        return ticks;
    }

    /**
     * Phase-locks CameraTrajectoryTracker to Minecraft's DeltaTracker right after the client tick loop.
     */
    @Inject(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/platform/Window;setErrorSection(Ljava/lang/String;)V",
                    ordinal = 0
            )
    )
    private void asyncwarp$syncTrajectoryAfterTicks(boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().onPostClientTicks((Minecraft) (Object) this, this.timer);
    }

    /**
     * Non-tick-blocking world render gate: decides before RenderFrameEvent.Pre whether to run this
     * render frame or skip it so 20Hz game ticks, WASD movement, and 6DoF trajectory stay smooth.
     */
    @Inject(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/client/ClientHooks;fireRenderFramePre(Lnet/minecraft/client/DeltaTracker;)V"
            )
    )
    private void asyncwarp$evaluateWorldRenderGate(boolean renderLevel, CallbackInfo ci) {
        AsyncWarpController.get().beginWorldRenderGate((Minecraft) (Object) this, renderLevel);
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/client/ClientHooks;fireRenderFramePre(Lnet/minecraft/client/DeltaTracker;)V"
            )
    )
    private boolean asyncwarp$gateRenderFramePre(DeltaTracker deltaTracker) {
        return !AsyncWarpController.get().wasWorldRenderSkippedThisLoop();
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render(Lnet/minecraft/client/DeltaTracker;Z)V"
            )
    )
    private boolean asyncwarp$gateWorldRenderForTestCap(GameRenderer gameRenderer, DeltaTracker deltaTracker, boolean renderLevel) {
        return !AsyncWarpController.get().wasWorldRenderSkippedThisLoop();
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/client/ClientHooks;fireRenderFramePost(Lnet/minecraft/client/DeltaTracker;)V"
            )
    )
    private boolean asyncwarp$gateRenderFramePost(DeltaTracker deltaTracker) {
        return !AsyncWarpController.get().wasWorldRenderSkippedThisLoop();
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;blitToScreen(II)V"
            )
    )
    private boolean asyncwarp$exportOrBlitToScreen(RenderTarget mainTarget, int width, int height) {
        AsyncWarpController controller = AsyncWarpController.get();
        if (controller.wasWorldRenderSkippedThisLoop()) {
            return false;
        }
        controller.onEndOfFrame((Minecraft) (Object) this, mainTarget);
        // Suppress redundant GL backbuffer blit while Vulkan overlay is actively presenting
        return !controller.isPresentingActive();
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/platform/Window;updateDisplay()V"
            )
    )
    private boolean asyncwarp$pollEventsOnSkippedWorldLoop(Window win) {
        AsyncWarpController controller = AsyncWarpController.get();
        boolean skipped = controller.wasWorldRenderSkippedThisLoop();
        ((DeltaTrackerTimerAccess) this.timer).asyncwarp$onRenderLoopCompleted(skipped);
        if (skipped) {
            // Cancel Minecraft's `this.frames++` later in runTick so F3 top-left FPS shows true world FPS (10/20/30)
            this.frames--;
            // Keep GLFW keyboard/mouse/window events responsive while waiting for next capped or GPU-ready world frame
            GLFW.glfwPollEvents();
            LockSupport.parkNanos(controller.getSkippedLoopParkNanos());
            return false;
        }
        return true;
    }

    @WrapWithCondition(
            method = "runTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;limitDisplayFPS(I)V"
            )
    )
    private boolean asyncwarp$skipVanillaFpsLimiterOnSkippedLoop(int limit) {
        return !AsyncWarpController.get().shouldBypassBlockingVanillaFpsLimiter();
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
