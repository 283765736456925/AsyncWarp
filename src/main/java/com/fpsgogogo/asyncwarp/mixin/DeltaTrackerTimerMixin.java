package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.DeltaTrackerTimerAccess;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Preserves accurate per-rendered-frame {@code realtimeDeltaTicks} and {@code deltaTicks} when
 * AsyncWarp's non-tick-blocking world render gate skips {@code GameRenderer.render()} on intermediate
 * {@code Minecraft.runTick()} iterations.
 *
 * <p>Without accumulation, each skipped ~0.3ms–1.0ms loop calls {@code advanceTime()} and overwrites
 * {@code realtimeDeltaTicks}/{@code deltaTicks} with 0–1ms (0.00–0.02 ticks), causing delta-driven
 * UI/HUD animations (such as Amendments' smooth hotbar selection) to play 10x–60x too slowly.
 * {@code deltaTickResidual} is left completely untouched so 20Hz client ticks remain exact.
 */
@Mixin(DeltaTracker.Timer.class)
public abstract class DeltaTrackerTimerMixin implements DeltaTrackerTimerAccess {
    @Shadow
    private float deltaTicks;

    @Shadow
    private float realtimeDeltaTicks;

    @Unique
    private float asyncwarp$carriedRealtimeDeltaTicks = 0.0f;

    @Unique
    private float asyncwarp$carriedGameDeltaTicks = 0.0f;

    @Unique
    private boolean asyncwarp$carryNextAdvance = false;

    @Inject(method = "advanceRealTime", at = @At("RETURN"))
    private void asyncwarp$accumulateRealTime(long gameTime, CallbackInfo ci) {
        if (this.asyncwarp$carryNextAdvance) {
            this.realtimeDeltaTicks += this.asyncwarp$carriedRealtimeDeltaTicks;
        }
        this.asyncwarp$carriedRealtimeDeltaTicks = this.realtimeDeltaTicks;
    }

    @Inject(method = "advanceGameTime", at = @At("RETURN"))
    private void asyncwarp$accumulateGameTime(long gameTime, CallbackInfoReturnable<Integer> cir) {
        if (this.asyncwarp$carryNextAdvance) {
            this.deltaTicks += this.asyncwarp$carriedGameDeltaTicks;
        }
        this.asyncwarp$carriedGameDeltaTicks = this.deltaTicks;
    }

    @Override
    public void asyncwarp$onRenderLoopCompleted(boolean renderSkipped) {
        this.asyncwarp$carryNextAdvance = renderSkipped;
        if (!renderSkipped) {
            this.asyncwarp$carriedRealtimeDeltaTicks = 0.0f;
            this.asyncwarp$carriedGameDeltaTicks = 0.0f;
        }
    }
}
