package com.fpsgogogo.asyncwarp.core;

import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 5-slot zero-copy completed-only frame mailbox bridging Minecraft's OpenGL RenderThread (producer)
 * and the dedicated 165Hz Vulkan AsyncWarp thread (consumer).
 *
 * Crucial design invariant (prevents 165Hz Warp stalling on unfinished OpenGL shader frames!):
 *  - Producer (OpenGL) blits into a FREE slot, signals `vkGlDoneSem`, flushes GL, and transitions the slot
 *    to STATE_GL_PENDING_SUBMIT. It NEVER publishes directly to `latestReadySlot`.
 *  - Consumer (Vulkan) polls `pollAndPromoteCompletedSlotsLocked(...)` on a low-priority watcher queue:
 *    submits an empty wait-only `VkSubmitInfo` (`vkGlDoneSem -> vkReadyFence`) in FIFO `publishSeq` order
 *    and ONLY promotes a slot to `latestReadySlot` once `vkGetFenceStatus(vkReadyFence) == VK_SUCCESS`.
 *  - Therefore `warpQueue` NEVER waits on an unfinished OpenGL frame semaphore!
 */
public final class FrameMailbox {
    public static final int SLOT_COUNT = 5;
    private static final int MAX_IN_FLIGHT_GL_EXPORTS = 2;

    public static final class SlotSet {
        public final int generation;
        public final int worldWidth;
        public final int worldHeight;
        public final int overlayWidth;
        public final int overlayHeight;
        public final boolean stencilDepth;
        public final SharedFrameSlot[] slots;

        SlotSet(int generation, int worldWidth, int worldHeight, int overlayWidth, int overlayHeight,
                boolean stencilDepth, SharedFrameSlot[] slots) {
            this.generation = generation;
            this.worldWidth = worldWidth;
            this.worldHeight = worldHeight;
            this.overlayWidth = overlayWidth;
            this.overlayHeight = overlayHeight;
            this.stencilDepth = stencilDepth;
            this.slots = slots;
        }
    }

    private final Logger log;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final Object stateLock = new Object();
    private final AtomicInteger generationCounter = new AtomicInteger(0);
    private final AtomicLong publishSeqGen = new AtomicLong(0L);

    private volatile SlotSet activeSet;
    private volatile int latestReadySlot = -1;
    private volatile int prevReadySlot = -1;
    private volatile int consumerBusyLatest = -1;
    private volatile int consumerBusyPrev = -1;
    private int producerCursor = 0;

    // Reusable scratch arrays for FIFO sorting (consumer thread only)
    private final SharedFrameSlot[] pendingScratch = new SharedFrameSlot[SLOT_COUNT];
    private final SharedFrameSlot[] watchingScratch = new SharedFrameSlot[SLOT_COUNT];

    // Telemetry
    private volatile double lastBlitMs = 0.0;
    private volatile long totalExportedFrames = 0L;
    private volatile long completedWorldFrames = 0L;
    private volatile long skippedBusyExports = 0L;
    private volatile long lastExportedNanos = 0L;

    public FrameMailbox(Logger log) {
        this.log = log;
    }

    /**
     * Reallocates all 5 shared slots at (worldW x worldH) + (overlayW x overlayH).
     * Must be called on MC's OpenGL RenderThread.
     */
    public void recreateOnRenderThread(
            org.lwjgl.vulkan.VkPhysicalDevice physDev,
            VkDevice vkDevice,
            int worldWidth,
            int worldHeight,
            int overlayWidth,
            int overlayHeight,
            boolean stencilDepth
    ) {
        if (worldWidth <= 0 || worldHeight <= 0 || overlayWidth <= 0 || overlayHeight <= 0) return;

        rwLock.writeLock().lock();
        try {
            SlotSet old = this.activeSet;
            if (old != null
                    && old.worldWidth == worldWidth && old.worldHeight == worldHeight
                    && old.overlayWidth == overlayWidth && old.overlayHeight == overlayHeight
                    && old.stencilDepth == stencilDepth) {
                return;
            }

            if (old != null) {
                VK10.vkDeviceWaitIdle(vkDevice);
                GL11.glFinish();
                for (SharedFrameSlot s : old.slots) {
                    s.destroyOpenGLSide();
                    s.destroyVulkanSide(vkDevice);
                }
                synchronized (stateLock) {
                    this.activeSet = null;
                    this.latestReadySlot = -1;
                    this.prevReadySlot = -1;
                    this.consumerBusyLatest = -1;
                    this.consumerBusyPrev = -1;
                }
            }

            int gen = generationCounter.incrementAndGet();
            SharedFrameSlot[] slots = new SharedFrameSlot[SLOT_COUNT];
            for (int i = 0; i < SLOT_COUNT; i++) {
                slots[i] = SharedFrameSlot.createVulkanSide(
                        physDev, vkDevice, i,
                        worldWidth, worldHeight,
                        overlayWidth, overlayHeight,
                        stencilDepth
                );
                slots[i].importIntoOpenGL();
                slots[i].state.set(SharedFrameSlot.STATE_FREE);
                slots[i].publishSeq = 0L;
                slots[i].presentedAtLeastOnce = false;
            }
            synchronized (stateLock) {
                this.activeSet = new SlotSet(gen, worldWidth, worldHeight, overlayWidth, overlayHeight, stencilDepth, slots);
                this.latestReadySlot = -1;
                this.prevReadySlot = -1;
                this.consumerBusyLatest = -1;
                this.consumerBusyPrev = -1;
                this.producerCursor = 0;
            }
            log.info("[AsyncWarp][Mailbox] Allocated {} completed-only zero-copy slots: World={}x{} (RGBA8+{}), Overlay={}x{} (gen={})",
                    SLOT_COUNT, worldWidth, worldHeight, stencilDepth ? "D32F_S8" : "D32F",
                    overlayWidth, overlayHeight, gen);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    /**
     * Destroys all slots cleanly. Must be called on MC's OpenGL RenderThread (after Vulkan thread stopped or idle).
     */
    public void destroyOnRenderThread(VkDevice vkDevice) {
        rwLock.writeLock().lock();
        try {
            SlotSet old;
            synchronized (stateLock) {
                old = this.activeSet;
                this.activeSet = null;
                this.latestReadySlot = -1;
                this.prevReadySlot = -1;
                this.consumerBusyLatest = -1;
                this.consumerBusyPrev = -1;
            }
            if (old != null) {
                if (vkDevice != null) {
                    VK10.vkDeviceWaitIdle(vkDevice);
                }
                GL11.glFinish();
                for (SharedFrameSlot s : old.slots) {
                    s.destroyOpenGLSide();
                    if (vkDevice != null) {
                        s.destroyVulkanSide(vkDevice);
                    }
                }
            }
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    /**
     * Producer entry point (split in-world path):
     * Blits worldFbo (Color + Depth) and overlayFbo (Color) into a free slot, signals vkGlDoneSem,
     * flushes GL, and marks STATE_GL_PENDING_SUBMIT. Does NOT promote to latestReadySlot!
     */
    public boolean publishSplitFromOpenGL(
            int worldFbo, int worldW, int worldH, boolean blitDepth,
            int overlayFbo, int overlayW, int overlayH,
            FramePose pose
    ) {
        rwLock.readLock().lock();
        try {
            SlotSet set = this.activeSet;
            if (set == null
                    || set.worldWidth != worldW || set.worldHeight != worldH
                    || set.overlayWidth != overlayW || set.overlayHeight != overlayH) {
                return false;
            }

            SharedFrameSlot chosen = reserveSlotForGlWrite(set);
            if (chosen == null) {
                skippedBusyExports++;
                return false;
            }

            boolean signaled = false;
            long t0 = System.nanoTime();
            try {
                int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
                try {
                    if (prevScissor) {
                        GL11.glDisable(GL11.GL_SCISSOR_TEST);
                    }
                    // 1. World Color (+ Depth) -> slot.glWorldBlitFbo
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, worldFbo);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, chosen.getGlWorldBlitFbo());
                    int mask = blitDepth ? (GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT) : GL11.GL_COLOR_BUFFER_BIT;
                    GL30.glBlitFramebuffer(
                            0, 0, worldW, worldH,
                            0, 0, set.worldWidth, set.worldHeight,
                            mask,
                            GL11.GL_NEAREST
                    );

                    // 2. Hand + 2D HUD Overlay Color -> slot.glOverlayBlitFbo
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, overlayFbo);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, chosen.getGlOverlayBlitFbo());
                    GL30.glBlitFramebuffer(
                            0, 0, overlayW, overlayH,
                            0, 0, set.overlayWidth, set.overlayHeight,
                            GL11.GL_COLOR_BUFFER_BIT,
                            GL11.GL_NEAREST
                    );
                } finally {
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                    if (prevScissor) {
                        GL11.glEnable(GL11.GL_SCISSOR_TEST);
                    }
                }

                long nowNs = System.nanoTime();
                chosen.pose = pose;
                chosen.exportTimeNanos = nowNs;
                chosen.presentedAtLeastOnce = false;
                chosen.publishSeq = publishSeqGen.incrementAndGet();

                EXTSemaphore.glSignalSemaphoreEXT(
                        chosen.getGlSignalSem(),
                        new int[0],
                        new int[]{
                                chosen.getGlWorldColorTex(),
                                chosen.getGlWorldDepthTex(),
                                chosen.getGlOverlayColorTex()
                        },
                        new int[]{
                                EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT,
                                EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT,
                                EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT
                        }
                );
                GL11.glFlush();
                signaled = true;

                chosen.state.set(SharedFrameSlot.STATE_GL_PENDING_SUBMIT);
                this.lastExportedNanos = nowNs;
                this.totalExportedFrames++;
                this.lastBlitMs = (nowNs - t0) / 1_000_000.0;
                return true;
            } finally {
                if (!signaled) {
                    chosen.state.compareAndSet(SharedFrameSlot.STATE_GL_WRITING, SharedFrameSlot.STATE_FREE);
                }
            }
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Producer entry point (menus / paused / fallback passthrough path):
     * Blits mainTarget straight into slot.glOverlayBlitFbo without reallocating the mailbox.
     */
    public boolean publishPassthroughFromOpenGL(int srcFbo, int srcWidth, int srcHeight, FramePose pose) {
        rwLock.readLock().lock();
        try {
            SlotSet set = this.activeSet;
            if (set == null || set.overlayWidth != srcWidth || set.overlayHeight != srcHeight) {
                return false;
            }

            SharedFrameSlot chosen = reserveSlotForGlWrite(set);
            if (chosen == null) {
                skippedBusyExports++;
                return false;
            }

            boolean signaled = false;
            long t0 = System.nanoTime();
            try {
                int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
                try {
                    if (prevScissor) {
                        GL11.glDisable(GL11.GL_SCISSOR_TEST);
                    }
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, srcFbo);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, chosen.getGlOverlayBlitFbo());
                    GL30.glBlitFramebuffer(
                            0, 0, srcWidth, srcHeight,
                            0, 0, set.overlayWidth, set.overlayHeight,
                            GL11.GL_COLOR_BUFFER_BIT,
                            GL11.GL_NEAREST
                    );
                } finally {
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                    if (prevScissor) {
                        GL11.glEnable(GL11.GL_SCISSOR_TEST);
                    }
                }

                long nowNs = System.nanoTime();
                chosen.pose = pose;
                chosen.exportTimeNanos = nowNs;
                chosen.presentedAtLeastOnce = false;
                chosen.publishSeq = publishSeqGen.incrementAndGet();

                EXTSemaphore.glSignalSemaphoreEXT(
                        chosen.getGlSignalSem(),
                        new int[0],
                        new int[]{chosen.getGlOverlayColorTex()},
                        new int[]{EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT}
                );
                GL11.glFlush();
                signaled = true;

                chosen.state.set(SharedFrameSlot.STATE_GL_PENDING_SUBMIT);
                this.lastExportedNanos = nowNs;
                this.totalExportedFrames++;
                this.lastBlitMs = (nowNs - t0) / 1_000_000.0;
                return true;
            } finally {
                if (!signaled) {
                    chosen.state.compareAndSet(SharedFrameSlot.STATE_GL_WRITING, SharedFrameSlot.STATE_FREE);
                }
            }
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private SharedFrameSlot reserveSlotForGlWrite(SlotSet set) {
        synchronized (stateLock) {
            int inFlight = 0;
            for (SharedFrameSlot s : set.slots) {
                int st = s.state.get();
                if (st == SharedFrameSlot.STATE_GL_WRITING
                        || st == SharedFrameSlot.STATE_GL_PENDING_SUBMIT
                        || st == SharedFrameSlot.STATE_VK_WATCHING) {
                    inFlight++;
                }
            }
            if (inFlight >= MAX_IN_FLIGHT_GL_EXPORTS) {
                return null;
            }

            int latest = this.latestReadySlot;
            int prev = this.prevReadySlot;
            int busyL = this.consumerBusyLatest;
            int busyP = this.consumerBusyPrev;
            for (int attempt = 0; attempt < SLOT_COUNT; attempt++) {
                int idx = (producerCursor + attempt) % SLOT_COUNT;
                if (idx == latest || idx == prev || idx == busyL || idx == busyP) continue;
                SharedFrameSlot cand = set.slots[idx];
                if (cand.state.compareAndSet(SharedFrameSlot.STATE_FREE, SharedFrameSlot.STATE_GL_WRITING)) {
                    producerCursor = (idx + 1) % SLOT_COUNT;
                    return cand;
                }
            }
            return null;
        }
    }

    /**
     * Consumer-thread-only completed-slot promoter (must be called while holding lockConsumerRead()).
     *  Pass 1: submits empty `vkGlDoneSem -> vkReadyFence` watchers on `watcherQueue` in ascending `publishSeq` order.
     *  Pass 2: on cold start (`blockColdStart && latestReadySlot < 0`), waits up to 50ms for earliest watcher fence.
     *  Pass 3: polls all watching fences non-blockingly and promotes completed slots into `latestReadySlot` / `prevReadySlot`.
     */
    public void pollAndPromoteCompletedSlotsLocked(VkDevice device, VkQueue watcherQueue, boolean blockColdStart) {
        SlotSet set = this.activeSet;
        if (set == null || device == null || watcherQueue == null) return;

        // Pass 1: Collect GL-signaled slots awaiting Vulkan watcher submission, sorted ascending by publishSeq
        int pendingCount = 0;
        for (SharedFrameSlot s : set.slots) {
            if (s.state.get() == SharedFrameSlot.STATE_GL_PENDING_SUBMIT) {
                pendingScratch[pendingCount++] = s;
            }
        }
        sortByPublishSeq(pendingScratch, pendingCount);

        if (pendingCount > 0) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                for (int i = 0; i < pendingCount; i++) {
                    SharedFrameSlot s = pendingScratch[i];
                    int rRes = VK10.vkResetFences(device, s.vkReadyFence);
                    if (rRes != VK10.VK_SUCCESS) {
                        log.warn("[AsyncWarp][Mailbox] vkResetFences(slot {}) failed: {}", s.slotIndex, rRes);
                        s.state.set(SharedFrameSlot.STATE_FREE);
                        continue;
                    }
                    VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                            .waitSemaphoreCount(1)
                            .pWaitSemaphores(stack.longs(s.vkGlDoneSem))
                            .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));
                    int sRes = VK10.vkQueueSubmit(watcherQueue, submit, s.vkReadyFence);
                    if (sRes != VK10.VK_SUCCESS) {
                        log.warn("[AsyncWarp][Mailbox] Empty watcher vkQueueSubmit(slot {}) failed: {}", s.slotIndex, sRes);
                        s.state.set(SharedFrameSlot.STATE_FREE);
                        continue;
                    }
                    s.state.set(SharedFrameSlot.STATE_VK_WATCHING);
                }
            }
        }

        // Collect all currently watching slots sorted ascending by publishSeq
        int watchingCount = 0;
        for (SharedFrameSlot s : set.slots) {
            if (s.state.get() == SharedFrameSlot.STATE_VK_WATCHING) {
                watchingScratch[watchingCount++] = s;
            }
        }
        sortByPublishSeq(watchingScratch, watchingCount);

        // Pass 2: On cold start when no frame has been promoted yet, wait briefly for earliest slot
        if (blockColdStart && this.latestReadySlot < 0 && watchingCount > 0) {
            VK10.vkWaitForFences(device, watchingScratch[0].vkReadyFence, true, 50_000_000L);
        }

        // Pass 3: Promote every completed watcher slot in strict FIFO order
        for (int i = 0; i < watchingCount; i++) {
            SharedFrameSlot s = watchingScratch[i];
            int status = VK10.vkGetFenceStatus(device, s.vkReadyFence);
            if (status != VK10.VK_SUCCESS) {
                continue;
            }
            synchronized (stateLock) {
                int oldLatest = this.latestReadySlot;
                int oldPrev = this.prevReadySlot;
                if (oldLatest < 0 || s.publishSeq > set.slots[oldLatest].publishSeq) {
                    s.state.set(SharedFrameSlot.STATE_READY);
                    if (oldPrev >= 0 && oldPrev != s.slotIndex
                            && oldPrev != consumerBusyLatest && oldPrev != consumerBusyPrev) {
                        set.slots[oldPrev].state.set(SharedFrameSlot.STATE_FREE);
                    }
                    if (oldLatest >= 0 && oldLatest != s.slotIndex) {
                        SharedFrameSlot prevCand = set.slots[oldLatest];
                        if (s.pose.hasSeparateOverlay
                                && prevCand.pose.hasSeparateOverlay
                                && s.pose.continuityEpoch == prevCand.pose.continuityEpoch) {
                            this.prevReadySlot = oldLatest;
                        } else {
                            if (oldLatest != consumerBusyLatest && oldLatest != consumerBusyPrev) {
                                prevCand.state.set(SharedFrameSlot.STATE_FREE);
                            }
                            this.prevReadySlot = -1;
                        }
                    } else {
                        this.prevReadySlot = -1;
                    }
                    this.latestReadySlot = s.slotIndex;
                    this.completedWorldFrames++;
                } else {
                    s.state.set(SharedFrameSlot.STATE_FREE);
                }
            }
        }

        sweepOrphanedReadyLocked(set);
    }

    private void sweepOrphanedReadyLocked(SlotSet set) {
        synchronized (stateLock) {
            int latest = this.latestReadySlot;
            int prev = this.prevReadySlot;
            int busyL = this.consumerBusyLatest;
            int busyP = this.consumerBusyPrev;
            for (SharedFrameSlot s : set.slots) {
                int idx = s.slotIndex;
                if (idx != latest && idx != prev && idx != busyL && idx != busyP
                        && s.state.get() == SharedFrameSlot.STATE_READY) {
                    s.state.set(SharedFrameSlot.STATE_FREE);
                }
            }
        }
    }

    private static void sortByPublishSeq(SharedFrameSlot[] arr, int count) {
        for (int i = 1; i < count; i++) {
            SharedFrameSlot key = arr[i];
            int j = i - 1;
            while (j >= 0 && arr[j].publishSeq > key.publishSeq) {
                arr[j + 1] = arr[j];
                j--;
            }
            arr[j + 1] = key;
        }
    }

    /** Acquires readLock for the Vulkan consumer frame. Caller MUST pair with unlockConsumerRead(). */
    public void lockConsumerRead() {
        rwLock.readLock().lock();
    }

    /** Non-blocking variant of {@link #lockConsumerRead()}. Caller MUST pair true return with unlockConsumerRead(). */
    public boolean tryLockConsumerRead() {
        return rwLock.readLock().tryLock();
    }

    public void unlockConsumerRead() {
        try {
            SlotSet set = this.activeSet;
            synchronized (stateLock) {
                this.consumerBusyLatest = -1;
                this.consumerBusyPrev = -1;
            }
            if (set != null) {
                sweepOrphanedReadyLocked(set);
            }
        } finally {
            rwLock.readLock().unlock();
        }
    }

    public SlotSet getActiveSetLocked() {
        return this.activeSet;
    }

    private boolean hasReadySlotLocked() {
        return this.activeSet != null && this.latestReadySlot >= 0;
    }

    public boolean hasReadySlot() {
        return this.activeSet != null && this.latestReadySlot >= 0;
    }

    /**
     * Pins and returns `[latestReadySlot, historySlotOrNull]` while holding consumer readLock.
     */
    public boolean acquireLatestAndHistoryLocked(SlotSet set, SharedFrameSlot[] outPair) {
        synchronized (stateLock) {
            int idx = this.latestReadySlot;
            if (idx < 0 || set == null || idx >= set.slots.length) {
                outPair[0] = null;
                outPair[1] = null;
                return false;
            }
            SharedFrameSlot latest = set.slots[idx];
            this.consumerBusyLatest = idx;
            outPair[0] = latest;

            int pIdx = this.prevReadySlot;
            if (pIdx >= 0 && pIdx != idx && pIdx < set.slots.length) {
                SharedFrameSlot hist = set.slots[pIdx];
                if (hist.pose.hasSeparateOverlay
                        && latest.pose.hasSeparateOverlay
                        && hist.pose.continuityEpoch == latest.pose.continuityEpoch) {
                    this.consumerBusyPrev = pIdx;
                    outPair[1] = hist;
                } else {
                    this.consumerBusyPrev = -1;
                    outPair[1] = null;
                }
            } else {
                this.consumerBusyPrev = -1;
                outPair[1] = null;
            }
            return true;
        }
    }

    public void markPresented(SharedFrameSlot slot) {
        if (slot != null) {
            slot.presentedAtLeastOnce = true;
        }
    }

    public int getInFlightCount() {
        SlotSet set = this.activeSet;
        if (set == null) return 0;
        int n = 0;
        for (SharedFrameSlot s : set.slots) {
            int st = s.state.get();
            if (st == SharedFrameSlot.STATE_GL_WRITING
                    || st == SharedFrameSlot.STATE_GL_PENDING_SUBMIT
                    || st == SharedFrameSlot.STATE_VK_WATCHING) {
                n++;
            }
        }
        return n;
    }

    public boolean hasLatestBeenPresented() {
        SlotSet set = this.activeSet;
        if (set == null) return true;
        int idx = this.latestReadySlot;
        if (idx < 0 || idx >= set.slots.length) return true;
        return set.slots[idx].presentedAtLeastOnce;
    }

    public boolean hasPublishedFrame() {
        return this.activeSet != null && this.totalExportedFrames > 0L;
    }

    public double getLastBlitMs() {
        return lastBlitMs;
    }

    public long getTotalExportedFrames() {
        return totalExportedFrames;
    }

    public long getCompletedWorldFrames() {
        return completedWorldFrames;
    }

    public long getSkippedBusyExports() {
        return skippedBusyExports;
    }

    public long getLastExportedNanos() {
        return lastExportedNanos;
    }
}
