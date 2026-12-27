package com.fpsgogogo.asyncwarp.core;

/**
 * Duck interface mixed into {@link net.minecraft.client.DeltaTracker.Timer} so AsyncWarp can
 * accumulate per-frame realtime/game delta ticks across skipped render loops.
 */
public interface DeltaTrackerTimerAccess {
    void asyncwarp$onRenderLoopCompleted(boolean renderSkipped);
}
