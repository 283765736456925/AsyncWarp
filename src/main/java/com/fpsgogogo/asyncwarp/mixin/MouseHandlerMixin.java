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

    @Shadow
    private double xpos;

    @Shadow
    private double ypos;

    @Shadow
    private boolean mouseGrabbed;

    /**
     * While AsyncWarp owns Win32 WM_INPUT on its dedicated 1000Hz thread, ignore GLFW's cursor deltas
     * during grabbed gameplay so Minecraft and Vulkan both consume the EXACT SAME raw hardware stream
     * with zero double-counting or drift.
     */
    @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    private void asyncwarp$suppressGlfwDeltaWhileClaimed(long windowPointer, double xpos, double ypos, CallbackInfo ci) {
        if (this.mouseGrabbed && AsyncWarpController.get().isRawMouseClaimed()) {
            this.xpos = xpos;
            this.ypos = ypos;
            ci.cancel();
        }
    }

    /**
     * Right before turnPlayer(), feed the exact accumulated hardware counts from our 1000Hz RawInput thread
     * directly into MC's accumulatedDX/DY.
     */
    @Inject(method = "turnPlayer", at = @At("HEAD"))
    //? if >=1.21 {
    private void asyncwarp$feedRawMouseToTurnPlayer(double movementTime, CallbackInfo ci) {
    //?} else {
    /*private void asyncwarp$feedRawMouseToTurnPlayer(CallbackInfo ci) {
    *///?}
        AsyncWarpController ctrl = AsyncWarpController.get();
        if (ctrl.isRawMouseClaimed()) {
            long[] dxDy = ctrl.drainRawMouseForMc();
            this.accumulatedDX = (double) dxDy[0];
            this.accumulatedDY = (double) dxDy[1];
        }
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
