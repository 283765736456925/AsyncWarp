package com.fpsgogogo.asyncwarp.core;

import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 5-slot zero-copy frame mailbox bridging Minecraft's OpenGL RenderThread (producer)
 * and the dedicated 165Hz Vulkan AsyncWarp thread (consumer).
 *
 * Phase 2 enhancements:
 *  - Each slot holds (worldColor + worldDepth) at overscan resolution AND overlayColor at native resolution.
 *  - Retains BOTH `latestPublishedSlot` AND `prevPublishedSlot` (history frame for 6DoF Layer 2 hole filling!)
 *    simultaneously without blocking OpenGL exports (5 slots guarantees >= 1 free slot at all times).
 *  - Menus / passthrough frames blit directly into `overlayColor` (native resolution) with ZERO reallocation!
 */
public final class FrameMailbox {
    public static final int SLOT_COUNT = 5;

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
    private final AtomicInteger generationCounter = new AtomicInteger(0);

    private volatile SlotSet activeSet;
    private volatile int latestPublishedSlot = -1;
    private volatile int prevPublishedSlot = -1;
    private volatile int consumerBusyLatest = -1;
    private volatile int consumerBusyPrev = -1;
    private final AtomicBoolean anyGlSemPending = new AtomicBoolean(false);
    private int producerCursor = 0;

    // Telemetry
    private volatile double lastBlitMs = 0.0;
    private volatile long totalExportedFrames = 0L;
    private volatile long skippedBusyExports = 0L;

    public FrameMailbox(Logger log) {
        this.log = log;
    }

    /**
     * Reallocates all 5 shared slots at (worldW x worldH) + (overlayW x overlayH).
     * Must be called on MC's OpenGL RenderThread.
     */
    public void recreateOnRenderThread(
            VkPhysicalDevice physDev,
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
                this.activeSet = null;
                this.latestPublishedSlot = -1;
                this.prevPublishedSlot = -1;
                this.consumerBusyLatest = -1;
                this.consumerBusyPrev = -1;
                this.anyGlSemPending.set(false);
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
            }
            this.activeSet = new SlotSet(gen, worldWidth, worldHeight, overlayWidth, overlayHeight, stencilDepth, slots);
            this.latestPublishedSlot = -1;
            this.prevPublishedSlot = -1;
            this.consumerBusyLatest = -1;
            this.consumerBusyPrev = -1;
            this.anyGlSemPending.set(false);
            this.producerCursor = 0;
            log.info("[AsyncWarp][Mailbox] Allocated {} zero-copy slots: World={}x{} (RGBA8+{}), Overlay={}x{} (gen={})",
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
            SlotSet old = this.activeSet;
            this.activeSet = null;
            this.latestPublishedSlot = -1;
            this.prevPublishedSlot = -1;
            this.consumerBusyLatest = -1;
            this.consumerBusyPrev = -1;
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
     * Blits worldFbo (Color + Depth, worldW x worldH) and overlayFbo (Color, winW x winH) into a free slot,
     * signals the external semaphore ONCE for all 3 textures, flushes GL, and updates latest + history slots.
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
            if (anyGlSemPending.get()) {
                skippedBusyExports++;
                return false;
            }
            SharedFrameSlot chosen = pickFreeSlot(set);
            if (chosen == null) {
                skippedBusyExports++;
                return false;
            }

            long t0 = System.nanoTime();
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

            chosen.pose = pose;
            chosen.exportTimeNanos = System.nanoTime();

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

            chosen.glDoneSemPending.set(true);
            this.anyGlSemPending.set(true);

            int oldLatest = this.latestPublishedSlot;
            if (oldLatest >= 0 && oldLatest != chosen.slotIndex && set.slots[oldLatest].pose.hasSeparateOverlay) {
                this.prevPublishedSlot = oldLatest;
            }
            this.latestPublishedSlot = chosen.slotIndex;
            this.totalExportedFrames++;
            this.lastBlitMs = (System.nanoTime() - t0) / 1_000_000.0;
            return true;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Producer entry point (menus / paused / fallback passthrough path):
     * Blits mainTarget (winW x winH) straight into slot.glOverlayBlitFbo without reallocating the mailbox!
     */
    public boolean publishPassthroughFromOpenGL(int srcFbo, int srcWidth, int srcHeight, FramePose pose) {
        rwLock.readLock().lock();
        try {
            SlotSet set = this.activeSet;
            if (set == null || set.overlayWidth != srcWidth || set.overlayHeight != srcHeight) {
                return false;
            }
            if (anyGlSemPending.get()) {
                skippedBusyExports++;
                return false;
            }
            SharedFrameSlot chosen = pickFreeSlot(set);
            if (chosen == null) {
                skippedBusyExports++;
                return false;
            }

            long t0 = System.nanoTime();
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

            chosen.pose = pose;
            chosen.exportTimeNanos = System.nanoTime();

            EXTSemaphore.glSignalSemaphoreEXT(
                    chosen.getGlSignalSem(),
                    new int[0],
                    new int[]{chosen.getGlOverlayColorTex()},
                    new int[]{EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT}
            );
            GL11.glFlush();

            chosen.glDoneSemPending.set(true);
            this.anyGlSemPending.set(true);
            // Passthrough frame invalidates previous 3D history reference
            this.prevPublishedSlot = -1;
            this.latestPublishedSlot = chosen.slotIndex;
            this.totalExportedFrames++;
            this.lastBlitMs = (System.nanoTime() - t0) / 1_000_000.0;
            return true;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private SharedFrameSlot pickFreeSlot(SlotSet set) {
        int latest = this.latestPublishedSlot;
        int prev = this.prevPublishedSlot;
        int busyL = this.consumerBusyLatest;
        int busyP = this.consumerBusyPrev;
        for (int attempt = 0; attempt < SLOT_COUNT; attempt++) {
            int idx = (producerCursor + attempt) % SLOT_COUNT;
            if (idx == latest || idx == prev || idx == busyL || idx == busyP) continue;
            SharedFrameSlot cand = set.slots[idx];
            if (!cand.glDoneSemPending.get()) {
                producerCursor = (idx + 1) % SLOT_COUNT;
                return cand;
            }
        }
        return null;
    }

    /** Acquires readLock for the Vulkan consumer frame. Caller MUST pair with unlockConsumerRead(). */
    public void lockConsumerRead() {
        rwLock.readLock().lock();
    }

    public void unlockConsumerRead() {
        this.consumerBusyLatest = -1;
        this.consumerBusyPrev = -1;
        rwLock.readLock().unlock();
    }

    public SlotSet getActiveSetLocked() {
        return this.activeSet;
    }

    /**
     * Pins and returns `[latestSlot, historySlotOrNull]` while holding consumer readLock.
     */
    public boolean acquireLatestAndHistoryLocked(SlotSet set, SharedFrameSlot[] outPair) {
        int idx = this.latestPublishedSlot;
        if (idx < 0 || set == null || idx >= set.slots.length) {
            outPair[0] = null;
            outPair[1] = null;
            return false;
        }
        SharedFrameSlot latest = set.slots[idx];
        this.consumerBusyLatest = idx;
        outPair[0] = latest;

        int pIdx = this.prevPublishedSlot;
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

    public void clearPendingFlag() {
        this.anyGlSemPending.set(false);
    }

    public boolean isAnyGlSemPending() {
        return this.anyGlSemPending.get();
    }

    public boolean hasPublishedFrame() {
        return this.activeSet != null && this.latestPublishedSlot >= 0;
    }

    public double getLastBlitMs() {
        return lastBlitMs;
    }

    public long getTotalExportedFrames() {
        return totalExportedFrames;
    }

    public long getSkippedBusyExports() {
        return skippedBusyExports;
    }
}
