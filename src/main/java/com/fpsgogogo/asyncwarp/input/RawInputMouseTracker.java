package com.fpsgogogo.asyncwarp.input;

import com.fpsgogogo.asyncwarp.telemetry.LatencyTelemetry;
import com.fpsgogogo.asyncwarp.win32.Win32Util;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.MSG;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WNDCLASSEX;
import org.lwjgl.system.windows.WindowProc;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dedicated high-frequency Win32 Raw Input (WM_INPUT) mouse tracker & forwarder.
 *
 * Why we claim Raw Input AFTER Minecraft grabs the mouse:
 * Windows only allows ONE registered RAWINPUTDEVICE per (UsagePage, Usage) per process.
 * When Minecraft calls MouseHandler.grabMouse(), GLFW registers (0x01, 0x02) to GLFW's own HWND,
 * which would steal WM_INPUT from our background thread.
 *
 * Solution:
 * - Once grabbed in-world gameplay begins, our AsyncWarp-RawInput thread claims (0x01, 0x02) with
 *   RIDEV_INPUTSINK on its own dedicated Win32 GetMessage thread (runs at 1000Hz-8000Hz even while
 *   MC's main thread sleeps for 100ms at 10 FPS!).
 * - Every hardware (lLastX, lLastY) is added atomically to BOTH:
 *     1) rawTotalDx/Dy (read immediately at 165Hz by Vulkan)
 *     2) pendingForMcDx/Dy (drained by MouseHandlerMixin when MC runs handleAccumulatedMovement)
 * - Because BOTH Vulkan and Minecraft consume the EXACT SAME integer hardware stream,
 *   (rawTotal - framePose.mcTotalAtCapture) is mathematically exact to 1 DPI count with ZERO drift!
 * - When mouse is released (menu/inventory/Alt-Tab) or AsyncWarp is toggled OFF (F8), we release
 *   Raw Input immediately and restore GLFW's normal input path.
 */
public final class RawInputMouseTracker {
    private static final String CLASS_NAME = "AsyncWarpRawInputClass";

    private static final int WM_APP_CLAIM_RAW = User32.WM_APP + 1;
    private static final int WM_APP_RELEASE_RAW = User32.WM_APP + 2;

    // x64 Windows struct constants
    private static final int SIZEOF_RAWINPUTDEVICE = 16;
    private static final int SIZEOF_RAWINPUTHEADER = 24;
    private static final int OFFSET_RAWMOUSE_FLAGS = 24;
    private static final int OFFSET_RAWMOUSE_LASTX = 36;
    private static final int OFFSET_RAWMOUSE_LASTY = 40;

    private final Logger log;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean claimed = new AtomicBoolean(false);

    // Unified hardware raw mouse stream
    private final AtomicLong rawTotalDx = new AtomicLong(0L);
    private final AtomicLong rawTotalDy = new AtomicLong(0L);
    private final AtomicLong pendingForMcDx = new AtomicLong(0L);
    private final AtomicLong pendingForMcDy = new AtomicLong(0L);
    private final AtomicLong lastRawEventNanos = new AtomicLong(0L);
    private final AtomicLong rawEventCount = new AtomicLong(0L);

    // Exact MC-consumed counter (sum of counts drained from pendingForMcDx/Dy)
    private volatile long mcTotalDx = 0L;
    private volatile long mcTotalDy = 0L;

    // Live camera/input parameters mirrored from MC main thread
    private volatile double mouseSensitivity = 0.5;
    private volatile boolean invertY = false;
    private volatile boolean scoping = false;
    private volatile boolean cinematicCamera = false;

    private Thread thread;
    private volatile long msgHwnd = 0L;
    private volatile CountDownLatch releaseAckLatch = null;

    public RawInputMouseTracker(Logger log) {
        this.log = log;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) return;
        CountDownLatch ready = new CountDownLatch(1);
        thread = new Thread(() -> runMessageLoop(ready), "AsyncWarp-RawInput");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        try {
            if (!ready.await(3, TimeUnit.SECONDS)) {
                log.warn("[AsyncWarp][RawInput] Message loop startup timed out.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void runMessageLoop(CountDownLatch ready) {
        long hInstance = Win32Util.getProcessHInstance();
        ByteBuffer rawBuf = MemoryUtil.memAlloc(64);
        ByteBuffer sizeBuf = MemoryUtil.memAlloc(4);
        long rawBufAddr = MemoryUtil.memAddress(rawBuf);
        long sizeBufAddr = MemoryUtil.memAddress(sizeBuf);

        WindowProc proc = WindowProc.create((hwnd, uMsg, wParam, lParam) -> {
            if (uMsg == Win32Util.WM_INPUT) {
                if (claimed.get()) {
                    sizeBuf.putInt(0, 64);
                    int bytes = Win32Util.getRawInputData(
                            lParam, Win32Util.RID_INPUT, rawBufAddr, sizeBufAddr, SIZEOF_RAWINPUTHEADER);
                    if (bytes >= 44) {
                        int dwType = rawBuf.getInt(0);
                        if (dwType == Win32Util.RIM_TYPEMOUSE) {
                            int usFlags = rawBuf.getShort(OFFSET_RAWMOUSE_FLAGS) & 0xFFFF;
                            if ((usFlags & Win32Util.MOUSE_MOVE_ABSOLUTE) == 0) {
                                int dx = rawBuf.getInt(OFFSET_RAWMOUSE_LASTX);
                                int dy = rawBuf.getInt(OFFSET_RAWMOUSE_LASTY);
                                if (dx != 0 || dy != 0) {
                                    long evNow = System.nanoTime();
                                    rawTotalDx.addAndGet(dx);
                                    rawTotalDy.addAndGet(dy);
                                    pendingForMcDx.addAndGet(dx);
                                    pendingForMcDy.addAndGet(dy);
                                    lastRawEventNanos.set(evNow);
                                    rawEventCount.incrementAndGet();
                                    LatencyTelemetry.get().recordRawInputTick(evNow);
                                }
                            }
                        }
                    }
                }
                return 0L;
            }
            if (uMsg == WM_APP_CLAIM_RAW) {
                registerMouseDevice(hwnd, true);
                return 0L;
            }
            if (uMsg == WM_APP_RELEASE_RAW) {
                registerMouseDevice(0L, false);
                CountDownLatch latch = this.releaseAckLatch;
                if (latch != null) {
                    latch.countDown();
                }
                return 0L;
            }
            if (uMsg == User32.WM_CLOSE) {
                registerMouseDevice(0L, false);
                User32.DestroyWindow(hwnd);
                return 0L;
            }
            if (uMsg == User32.WM_DESTROY) {
                Win32Util.postQuitMessage(0);
                return 0L;
            }
            return User32.DefWindowProc(hwnd, uMsg, wParam, lParam);
        });

        boolean registered = false;
        long hwnd = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            WNDCLASSEX wc = WNDCLASSEX.calloc(stack)
                    .cbSize(WNDCLASSEX.SIZEOF)
                    .lpfnWndProc(proc)
                    .hInstance(hInstance)
                    .lpszClassName(stack.UTF16(CLASS_NAME));
            short atom = User32.RegisterClassEx(wc);
            if (atom != 0) {
                registered = true;
            }

            hwnd = User32.CreateWindowEx(
                    0, CLASS_NAME, "AsyncWarpRawInput", 0,
                    0, 0, 0, 0,
                    Win32Util.HWND_MESSAGE, MemoryUtil.NULL, hInstance, MemoryUtil.NULL
            );
            if (hwnd == 0L) {
                log.error("[AsyncWarp][RawInput] Failed to create HWND_MESSAGE window (err={})",
                        org.lwjgl.system.windows.WinBase.GetLastError());
                ready.countDown();
                return;
            }
            this.msgHwnd = hwnd;
            log.info("[AsyncWarp][RawInput] Dedicated WM_INPUT message thread ready (HWND=0x{})",
                    Long.toHexString(hwnd));
            ready.countDown();

            MSG msg = MSG.calloc(stack);
            while (running.get() && User32.GetMessage(msg, 0L, 0, 0)) {
                User32.TranslateMessage(msg);
                User32.DispatchMessage(msg);
            }
        } catch (Throwable t) {
            log.error("[AsyncWarp][RawInput] Exception in RawInput loop", t);
            ready.countDown();
        } finally {
            this.msgHwnd = 0L;
            claimed.set(false);
            if (registered) {
                User32.UnregisterClass(CLASS_NAME, hInstance);
            }
            proc.free();
            MemoryUtil.memFree(rawBuf);
            MemoryUtil.memFree(sizeBuf);
            log.info("[AsyncWarp][RawInput] Listener stopped.");
        }
    }

    private void registerMouseDevice(long hwndTarget, boolean enable) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer rid = stack.calloc(SIZEOF_RAWINPUTDEVICE);
            rid.putShort(0, (short) 0x0001); // HID_USAGE_PAGE_GENERIC
            rid.putShort(2, (short) 0x0002); // HID_USAGE_GENERIC_MOUSE
            rid.putInt(4, enable ? Win32Util.RIDEV_INPUTSINK : Win32Util.RIDEV_REMOVE);
            rid.putLong(8, enable ? hwndTarget : 0L);
            boolean ok = Win32Util.registerRawInputDevices(MemoryUtil.memAddress(rid), 1, SIZEOF_RAWINPUTDEVICE);
            if (!ok) {
                log.warn("[AsyncWarp][RawInput] RegisterRawInputDevices(enable={}) failed (err={})",
                        enable, org.lwjgl.system.windows.WinBase.GetLastError());
            } else {
                log.debug("[AsyncWarp][RawInput] Raw mouse registration {}", enable ? "CLAIMED" : "RELEASED");
            }
        }
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        claimed.set(false);
        long hwnd = this.msgHwnd;
        if (hwnd != 0L) {
            User32.PostMessage(hwnd, User32.WM_CLOSE, 0L, 0L);
        }
        Thread t = this.thread;
        if (t != null) {
            try {
                t.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            this.thread = null;
        }
    }

    /**
     * Updates active state & claims/releases Win32 Raw Input cleanly on transitions.
     * Returns true if we just released Raw Input (so caller can restore GLFW raw mouse mode if still grabbed).
     */
    public boolean updateState(
            boolean shouldClaim,
            double sensitivity,
            boolean invertY,
            boolean scoping,
            boolean cinematicCamera
    ) {
        this.mouseSensitivity = sensitivity;
        this.invertY = invertY;
        this.scoping = scoping;
        this.cinematicCamera = cinematicCamera;

        boolean wasClaimed = claimed.get();
        if (shouldClaim && !wasClaimed) {
            resetCounters();
            claimed.set(true);
            long hwnd = this.msgHwnd;
            if (hwnd != 0L) {
                User32.PostMessage(hwnd, WM_APP_CLAIM_RAW, 0L, 0L);
            }
            return false;
        } else if (!shouldClaim && wasClaimed) {
            claimed.set(false);
            resetCounters();
            long hwnd = this.msgHwnd;
            if (hwnd != 0L) {
                // Wait synchronously until AsyncWarp-RawInput executes RIDEV_REMOVE so it NEVER
                // races with and unregisters GLFW's subsequent RegisterRawInputDevices call!
                CountDownLatch ack = new CountDownLatch(1);
                this.releaseAckLatch = ack;
                User32.PostMessage(hwnd, WM_APP_RELEASE_RAW, 0L, 0L);
                try {
                    ack.await(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    this.releaseAckLatch = null;
                }
            }
            return true;
        }
        return false;
    }

    /** Re-asserts our WM_INPUT registration right after GLFW's grabMouse() runs. */
    public void reclaimAfterGrab() {
        if (claimed.get()) {
            resetCounters();
            long hwnd = this.msgHwnd;
            if (hwnd != 0L) {
                User32.PostMessage(hwnd, WM_APP_CLAIM_RAW, 0L, 0L);
            }
        }
    }

    public void resetCounters() {
        rawTotalDx.set(0L);
        rawTotalDy.set(0L);
        pendingForMcDx.set(0L);
        pendingForMcDy.set(0L);
        mcTotalDx = 0L;
        mcTotalDy = 0L;
    }

    /**
     * Drains all raw mouse counts accumulated since the last MC frame and marks them consumed by MC.
     * Called on MC main thread inside MouseHandler.handleAccumulatedMovement() right before turnPlayer().
     */
    public void drainForMinecraft(long[] outDxDy) {
        long dx = pendingForMcDx.getAndSet(0L);
        long dy = pendingForMcDy.getAndSet(0L);
        mcTotalDx += dx;
        mcTotalDy += dy;
        outDxDy[0] = dx;
        outDxDy[1] = dy;
    }

    public boolean isClaimed() {
        return claimed.get();
    }

    public long getMcTotalDx() {
        return mcTotalDx;
    }

    public long getMcTotalDy() {
        return mcTotalDy;
    }

    public long getRawTotalDx() {
        return rawTotalDx.get();
    }

    public long getRawTotalDy() {
        return rawTotalDy.get();
    }

    public long getLastRawEventNanos() {
        return lastRawEventNanos.get();
    }

    public long getRawEventCount() {
        return rawEventCount.get();
    }

    /**
     * Converts raw mouse delta (counts) into exact Minecraft (deltaYawDeg, deltaPitchDeg),
     * matching MouseHandler.turnPlayer + Entity.turn in Minecraft 1.21.1.
     */
    public void computeAngleDeltaDeg(double pendingDx, double pendingDy, float[] outYawPitchDeg) {
        if (!claimed.get() || cinematicCamera) {
            outYawPitchDeg[0] = 0.0f;
            outYawPitchDeg[1] = 0.0f;
            return;
        }
        double f = mouseSensitivity * 0.6 + 0.2;
        double f3 = f * f * f;
        double mult = scoping ? f3 : (f3 * 8.0);
        // Entity.turn(yRot, xRot) multiplies both by 0.15F
        double dYaw = pendingDx * mult * 0.15;
        double dPitch = pendingDy * mult * 0.15 * (invertY ? -1.0 : 1.0);
        // Safety clamp against extreme glitches
        outYawPitchDeg[0] = (float) Math.max(-120.0, Math.min(120.0, dYaw));
        outYawPitchDeg[1] = (float) Math.max(-90.0, Math.min(90.0, dPitch));
    }
}
