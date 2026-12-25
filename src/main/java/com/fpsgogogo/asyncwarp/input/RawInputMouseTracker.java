package com.fpsgogogo.asyncwarp.input;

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
 * Dedicated high-frequency Win32 Raw Input (WM_INPUT) mouse tracker.
 *
 * Runs its own HWND_MESSAGE loop on a lightweight daemon thread so hardware mouse deltas are captured
 * at native USB polling rate (1000Hz–8000Hz) even when Minecraft's main thread is running at 10 FPS!
 *
 * Drift-free handoff with Minecraft:
 * - Every hardware relative mouse movement increments rawTotalDx / rawTotalDy immediately.
 * - Minecraft's MouseHandler consumes the exact same counts when rawMouseInput is enabled, incrementing
 *   mcTotalDx / mcTotalDy.
 * - Each rendered world frame snapshots mcTotalDxAtCapture / mcTotalDyAtCapture inside FramePose.
 * - At 165Hz warp time, pendingDelta = rawTotal - framePose.mcTotalAtCapture, which is exact to the
 *   single DPI count with zero handoff jump even while MC is halfway through rendering the next frame!
 */
public final class RawInputMouseTracker {
    private static final String CLASS_NAME = "AsyncWarpRawInputClass";

    // x64 Windows struct constants
    private static final int SIZEOF_RAWINPUTDEVICE = 16;
    private static final int SIZEOF_RAWINPUTHEADER = 24;
    private static final int OFFSET_RAWMOUSE_FLAGS = 24;
    private static final int OFFSET_RAWMOUSE_LASTX = 36;
    private static final int OFFSET_RAWMOUSE_LASTY = 40;

    private final Logger log;
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Monotonic hardware raw mouse counters (updated by RawInput thread only when tracking active)
    private final AtomicLong rawTotalDx = new AtomicLong(0L);
    private final AtomicLong rawTotalDy = new AtomicLong(0L);
    private final AtomicLong lastRawEventNanos = new AtomicLong(0L);
    private final AtomicLong rawEventCount = new AtomicLong(0L);

    // Monotonic MC-consumed mouse counters (updated by MC main thread in MouseHandler.turnPlayer)
    private volatile double mcTotalDx = 0.0;
    private volatile double mcTotalDy = 0.0;

    // Live camera/input state mirrored from MC main thread for lock-free 165Hz reads
    private volatile boolean trackingActive = false;
    private volatile double mouseSensitivity = 0.5;
    private volatile boolean invertY = false;
    private volatile boolean scoping = false;
    private volatile boolean cinematicCamera = false;
    private volatile boolean rawMouseInputEnabled = true;

    private Thread thread;
    private volatile long msgHwnd = 0L;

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
                if (trackingActive) {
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
                                    rawTotalDx.addAndGet(dx);
                                    rawTotalDy.addAndGet(dy);
                                    lastRawEventNanos.set(System.nanoTime());
                                    rawEventCount.incrementAndGet();
                                }
                            }
                        }
                    }
                }
                return 0L;
            }
            if (uMsg == User32.WM_CLOSE) {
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

            // Register RAWINPUTDEVICE for mouse with RIDEV_INPUTSINK
            ByteBuffer rid = stack.calloc(SIZEOF_RAWINPUTDEVICE);
            rid.putShort(0, (short) 0x0001); // HID_USAGE_PAGE_GENERIC
            rid.putShort(2, (short) 0x0002); // HID_USAGE_GENERIC_MOUSE
            rid.putInt(4, Win32Util.RIDEV_INPUTSINK);
            rid.putLong(8, hwnd);
            boolean ok = Win32Util.registerRawInputDevices(MemoryUtil.memAddress(rid), 1, SIZEOF_RAWINPUTDEVICE);
            if (!ok) {
                log.error("[AsyncWarp][RawInput] RegisterRawInputDevices failed (err={})",
                        org.lwjgl.system.windows.WinBase.GetLastError());
            } else {
                log.info("[AsyncWarp][RawInput] High-frequency WM_INPUT mouse listener started (HWND=0x{})",
                        Long.toHexString(hwnd));
            }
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
            if (hwnd != 0L) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    ByteBuffer rid = stack.calloc(SIZEOF_RAWINPUTDEVICE);
                    rid.putShort(0, (short) 0x0001);
                    rid.putShort(2, (short) 0x0002);
                    rid.putInt(4, Win32Util.RIDEV_REMOVE);
                    rid.putLong(8, 0L);
                    Win32Util.registerRawInputDevices(MemoryUtil.memAddress(rid), 1, SIZEOF_RAWINPUTDEVICE);
                }
            }
            this.msgHwnd = 0L;
            if (registered) {
                User32.UnregisterClass(CLASS_NAME, hInstance);
            }
            proc.free();
            MemoryUtil.memFree(rawBuf);
            MemoryUtil.memFree(sizeBuf);
            log.info("[AsyncWarp][RawInput] Listener stopped.");
        }
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        trackingActive = false;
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

    /** Called by MC main thread when mouse grab state or in-world state changes. */
    public void updateState(
            boolean activeForWarp,
            double sensitivity,
            boolean invertY,
            boolean scoping,
            boolean cinematicCamera,
            boolean rawMouseInputEnabled
    ) {
        boolean wasActive = this.trackingActive;
        this.mouseSensitivity = sensitivity;
        this.invertY = invertY;
        this.scoping = scoping;
        this.cinematicCamera = cinematicCamera;
        this.rawMouseInputEnabled = rawMouseInputEnabled;
        if (activeForWarp && !wasActive) {
            // Freshly entered active grabbed gameplay: zero both baselines together
            resetCounters();
        }
        this.trackingActive = activeForWarp;
    }

    public void resetCounters() {
        rawTotalDx.set(0L);
        rawTotalDy.set(0L);
        mcTotalDx = 0.0;
        mcTotalDy = 0.0;
    }

    /** Called by MouseHandlerMixin right as MC consumes accumulatedDX/DY in turnPlayer(). */
    public void onMcMouseConsumed(double dx, double dy) {
        if (!trackingActive) return;
        mcTotalDx += dx;
        mcTotalDy += dy;

        // Guard against drift if Windows pointer acceleration (rawMouseInput=false) or Alt-Tab desync occurs
        if (!rawMouseInputEnabled) {
            rawTotalDx.set(Math.round(mcTotalDx));
            rawTotalDy.set(Math.round(mcTotalDy));
        } else {
            long pendingX = rawTotalDx.get() - Math.round(mcTotalDx);
            long pendingY = rawTotalDy.get() - Math.round(mcTotalDy);
            if (Math.abs(pendingX) > 4000 || Math.abs(pendingY) > 4000) {
                rawTotalDx.set(Math.round(mcTotalDx));
                rawTotalDy.set(Math.round(mcTotalDy));
            }
        }
    }

    public double getMcTotalDx() {
        return mcTotalDx;
    }

    public double getMcTotalDy() {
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

    public boolean isTrackingActive() {
        return trackingActive;
    }

    /**
     * Converts raw mouse delta (counts) into exact Minecraft (deltaYawDeg, deltaPitchDeg),
     * matching MouseHandler.turnPlayer + Entity.turn in Minecraft 1.21.1.
     */
    public void computeAngleDeltaDeg(double pendingDx, double pendingDy, float[] outYawPitchDeg) {
        if (!trackingActive || cinematicCamera) {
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
        outYawPitchDeg[0] = (float) dYaw;
        outYawPitchDeg[1] = (float) dPitch;
    }
}
