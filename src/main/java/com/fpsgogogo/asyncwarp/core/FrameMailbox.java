package com.fpsgogogo.asyncwarp.core;

import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 4-slot lock-free-on-hot-path frame mailbox bridging Minecraft's OpenGL RenderThread (producer)
 * and the dedicated 165Hz Vulkan AsyncWarp thread (consumer).
 *
 * Concurrency & Vulkan Binary Semaphore Safety:
 * - Steady-state reads/writes both acquire the shared readLock (zero contention between producer & consumer).
 * - Resize / teardown acquires writeLock (briefly waits for the single in-flight warp fence to complete)
 *   so old GL+VK resources are never destroyed while referenced by an in-flight command buffer.
 * - Producer NEVER overwrites latestPublishedSlot, consumerBusySlot, or any slot with glDoneSemPending == true.
 * - Consumer drains ALL slots with glDoneSemPending == true in its vkQueueSubmit wait list so binary
 *   semaphores are never left dangling even if world FPS exceeds warp FPS.
 */
public final class FrameMailbox {
    public static final int SLOT_COUNT = 4;

    public static final class SlotSet {
        public final int generation;
        public final int width;
        public final int height;
        public final SharedFrameSlot[] slots;

        SlotSet(int generation, int width, int height, SharedFrameSlot[] slots) {
            this.generation = generation;
            this.width = width;
            this.height = height;
            this.slots = slots;
        }
    }

    private final Logger log;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final AtomicInteger generationCounter = new AtomicInteger(0);

    private volatile SlotSet activeSet;
    private volatile int latestPublishedSlot = -1;
    private volatile int consumerBusySlot = -1;
    private final java.util.concurrent.atomic.AtomicBoolean anyGlSemPending = new java.util.concurrent.atomic.AtomicBoolean(false);
    private int producerCursor = 0;

    // Telemetry
    private volatile double lastBlitMs = 0.0;
    private volatile long totalExportedFrames = 0L;
    private volatile long skippedBusyExports = 0L;

    public FrameMailbox(Logger log) {
        this.log = log;
    }

    /**
     * Reallocates all 4 shared slots at (width, height). Must be called on MC's OpenGL RenderThread.
     */
    public void recreateOnRenderThread(VkPhysicalDevice physDev, VkDevice vkDevice, int width, int height) {
        if (width <= 0 || height <= 0) return;

        rwLock.writeLock().lock();
        try {
            SlotSet old = this.activeSet;
            if (old != null && old.width == width && old.height == height) {
                return;
            }

            if (old != null) {
                // Ensure Vulkan GPU has completely finished reading old slots before freeing GL+VK handles
                VK10.vkDeviceWaitIdle(vkDevice);
                GL11.glFinish();
                for (SharedFrameSlot s : old.slots) {
                    s.destroyOpenGLSide();
                    s.destroyVulkanSide(vkDevice);
                }
                this.activeSet = null;
                this.latestPublishedSlot = -1;
                this.consumerBusySlot = -1;
                this.anyGlSemPending.set(false);
            }

            int gen = generationCounter.incrementAndGet();
            SharedFrameSlot[] slots = new SharedFrameSlot[SLOT_COUNT];
            for (int i = 0; i < SLOT_COUNT; i++) {
                // Phase 1: allocate color-only (VK_FORMAT_UNDEFINED for depth) for fastest, 100%-compatible blit.
                // Phase 2 will switch this to match MC's depth attachment format for 6DoF.
                slots[i] = SharedFrameSlot.createVulkanSide(physDev, vkDevice, i, width, height, VK10.VK_FORMAT_UNDEFINED);
                slots[i].importIntoOpenGL(0, 0);
            }
            this.activeSet = new SlotSet(gen, width, height, slots);
            this.latestPublishedSlot = -1;
            this.consumerBusySlot = -1;
            this.anyGlSemPending.set(false);
            this.producerCursor = 0;
            log.info("[AsyncWarp][Mailbox] Allocated {} zero-copy RGBA8 slots at {}x{} (gen={})",
                    SLOT_COUNT, width, height, gen);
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
            this.consumerBusySlot = -1;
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
     * Producer entry point on MC's OpenGL RenderThread:
     * Blits srcFbo (0..srcW, 0..srcH) into the next free SharedFrameSlot, signals the external semaphore,
     * flushes OpenGL, and publishes the slot to the 165Hz Vulkan consumer.
     */
    public boolean publishFromOpenGL(int srcFbo, int srcWidth, int srcHeight, FramePose pose) {
        rwLock.readLock().lock();
        try {
            SlotSet set = this.activeSet;
            if (set == null || set.width != srcWidth || set.height != srcHeight) {
                return false;
            }

            // Guarantee at most 1 unconsumed external Win32 GL->VK semaphore at any moment.
            // Prevents piling up multiple WDDM sync objects during swapchain creation or >165 FPS menus.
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
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, chosen.getGlBlitFbo());
                GL30.glBlitFramebuffer(
                        0, 0, srcWidth, srcHeight,
                        0, 0, set.width, set.height,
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

            // Transition imported color texture to SHADER_READ_ONLY_OPTIMAL and signal VK semaphore FIRST,
            // then flush BEFORE exposing glDoneSemPending=true to the Vulkan thread!
            EXTSemaphore.glSignalSemaphoreEXT(
                    chosen.getGlSignalSem(),
                    new int[0],
                    new int[]{chosen.getGlColorTex()},
                    new int[]{EXTSemaphore.GL_LAYOUT_SHADER_READ_ONLY_EXT}
            );
            GL11.glFlush();

            chosen.glDoneSemPending.set(true);
            this.anyGlSemPending.set(true);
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
        int busy = this.consumerBusySlot;
        for (int attempt = 0; attempt < SLOT_COUNT; attempt++) {
            int idx = (producerCursor + attempt) % SLOT_COUNT;
            if (idx == latest || idx == busy) continue;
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
        this.consumerBusySlot = -1;
        rwLock.readLock().unlock();
    }

    public SlotSet getActiveSetLocked() {
        return this.activeSet;
    }

    /** Pins and returns the latest published slot while holding consumer readLock. */
    public SharedFrameSlot acquireLatestForConsumerLocked(SlotSet set) {
        int idx = this.latestPublishedSlot;
        if (idx < 0 || set == null || idx >= set.slots.length) {
            return null;
        }
        this.consumerBusySlot = idx;
        return set.slots[idx];
    }

    public void clearPendingFlag() {
        this.anyGlSemPending.set(false);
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
