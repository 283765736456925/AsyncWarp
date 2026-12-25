package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
    @Shadow
    private double accumulatedDX;

    @Shadow
    private double accumulatedDY;

    @Inject(method = "turnPlayer", at = @At("HEAD"))
    private void asyncwarp$onTurnPlayer(double movementTime, CallbackInfo ci) {
        AsyncWarpController.get().onMcTurnPlayer(this.accumulatedDX, this.accumulatedDY);
    }

    @Inject(method = "grabMouse", at = @At("TAIL"))
    private void asyncwarp$onGrabMouse(CallbackInfo ci) {
        AsyncWarpController.get().onMouseGrabChanged(true);
    }

    @Inject(method = "releaseMouse", at = @At("TAIL"))
    private void asyncwarp$onReleaseMouse(CallbackInfo ci) {
        AsyncWarpController.get().onMouseGrabChanged(false);
    }
}
