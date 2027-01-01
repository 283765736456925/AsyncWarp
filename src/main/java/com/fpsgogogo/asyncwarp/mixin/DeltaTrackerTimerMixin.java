package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.DeltaTrackerTimerAccess;
//? if >=1.21 {
import net.minecraft.client.DeltaTracker;
//?} else {
/*import net.minecraft.client.Timer;
*///?}
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Preserves accurate per-rendered-frame delta ticks when AsyncWarp's non-tick-blocking world render
 * gate skips {@code GameRenderer.render()} on intermediate {@code Minecraft.runTick()} iterations.
 */
//? if >=1.21 {
@Mixin(DeltaTracker.Timer.class)
//?} else {
/*@Mixin(Timer.class)
*///?}
public abstract class DeltaTrackerTimerMixin implements DeltaTrackerTimerAccess {
    //? if >=1.21 {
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
    //?} else {
    /*@Shadow
    public float tickDelta;

    @Unique
    private float asyncwarp$carriedTickDelta = 0.0f;

    @Unique
    private boolean asyncwarp$carryNextAdvance = false;

    @Inject(method = "advanceTime", at = @At("RETURN"))
    private void asyncwarp$accumulateTickDelta(long gameTime, CallbackInfoReturnable<Integer> cir) {
        if (this.asyncwarp$carryNextAdvance) {
            this.tickDelta += this.asyncwarp$carriedTickDelta;
        }
        this.asyncwarp$carriedTickDelta = this.tickDelta;
    }

    @Override
    public void asyncwarp$onRenderLoopCompleted(boolean renderSkipped) {
        this.asyncwarp$carryNextAdvance = renderSkipped;
        if (!renderSkipped) {
            this.asyncwarp$carriedTickDelta = 0.0f;
        }
    }
    *///?}
}
