package com.fpsgogogo.asyncwarp.win32;

import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WNDCLASSEX;
import org.lwjgl.system.windows.WindowProc;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * Click-through Win32 child HWND parented to Minecraft's GLFW window.
 *
 * Why a child HWND?
 * Windows forbids attaching a Vulkan WSI Swapchain directly to an HWND that already owns
 * an active OpenGL WGL pixel format. A child HWND (WS_CHILD + WS_EX_TRANSPARENT + WM_NCHITTEST -> HTTRANSPARENT)
 * hosts the Vulkan Swapchain cleanly on top of the GLFW client area while letting 100% of mouse, keyboard,
 * focus, and drag events pass straight through to Minecraft.
 *
 * Keep both HWNDs on the GLFW event thread. HTTRANSPARENT only forwards
 * hit tests within that thread, even when both windows belong to one process.
 */
public final class Win32OverlayWindow {
    private static final String CLASS_NAME = "AsyncWarpVulkanOverlayClass";
    private static final int CS_OWNDC = 0x0020;
    private static final int SWP_NOZORDER = 0x0004;
    private static final int SWP_NOACTIVATE = 0x0010;
    private static final int SWP_NOREDRAW = 0x0008;

    private final Method dispatch;
    private final Logger log;
    private final long hInstance;
    private final long parentHwnd;
    private final WindowProc wndProc;
    private long childHwnd;
    private int currentWidth;
    private int currentHeight;
    private boolean visible;
    private boolean classRegistered;

    public Win32OverlayWindow(long glfwWindow, int initialWidth, int initialHeight, Logger log) {
        this.log = log;
        this.hInstance = Win32Util.getProcessHInstance();
        this.parentHwnd = GLFWNativeWin32.glfwGetWin32Window(glfwWindow);
        if (this.parentHwnd == 0L) {
            throw new IllegalStateException("glfwGetWin32Window returned NULL");
        }

        this.wndProc = WindowProc.create((hwnd, uMsg, wParam, lParam) -> {
            if (uMsg == Win32Util.WM_NCHITTEST) {
                return User32.HTTRANSPARENT;
            }
            if (uMsg == User32.WM_ERASEBKGND) {
                return 1L;
            }
            return User32.DefWindowProc(hwnd, uMsg, wParam, lParam);
        });

        dispatch = findDispatcher();
        onWindowThread(() -> {
            registerWindowClass();
            createChildHwnd(Math.max(1, initialWidth), Math.max(1, initialHeight));
        });
    }

    // Ixeris is an optional bootstrap module. Resolve once, never per frame.
    private static Method findDispatcher() {
        try {
            Class<?> ixeris = Class.forName("me.decce.ixeris.core.Ixeris");
            if (!Boolean.TRUE.equals(ixeris.getMethod("isInitialized").invoke(null))) return null;
            return Class.forName("me.decce.ixeris.core.threading.MainThreadDispatcher",
                    true, ixeris.getClassLoader()).getMethod("runNow", Runnable.class);
        } catch (ClassNotFoundException absent) {
            return null;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Unsupported Ixeris dispatcher", error);
        }
    }

    private void onWindowThread(Runnable action) {
        if (dispatch == null) {
            action.run();
            return;
        }
        try {
            dispatch.invoke(null, action);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Ixeris window dispatch failed", error);
        }
    }

    private void registerWindowClass() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer classNameBuf = stack.UTF16(CLASS_NAME);
            WNDCLASSEX wc = WNDCLASSEX.calloc(stack)
                    .cbSize(WNDCLASSEX.SIZEOF)
                    .style(CS_OWNDC)
                    .lpfnWndProc(wndProc)
                    .hInstance(hInstance)
                    .lpszClassName(classNameBuf);

            short atom = User32.RegisterClassEx(wc);
            if (atom == 0) {
                int err = org.lwjgl.system.windows.WinBase.GetLastError();
                // ERROR_CLASS_ALREADY_EXISTS = 1410
                if (err != 1410) {
                    throw new IllegalStateException("RegisterClassEx failed with Win32 error " + err);
                }
            } else {
                classRegistered = true;
            }
        }
    }

    private void createChildHwnd(int width, int height) {
        int exStyle = User32.WS_EX_NOPARENTNOTIFY | User32.WS_EX_TRANSPARENT | User32.WS_EX_NOACTIVATE;
        int style = User32.WS_CHILD | User32.WS_CLIPSIBLINGS | User32.WS_CLIPCHILDREN;

        this.childHwnd = User32.CreateWindowEx(
                exStyle,
                CLASS_NAME,
                "AsyncWarpOverlay",
                style,
                0, 0, width, height,
                parentHwnd,
                MemoryUtil.NULL,
                hInstance,
                MemoryUtil.NULL
        );
        if (this.childHwnd == 0L) {
            int err = org.lwjgl.system.windows.WinBase.GetLastError();
            throw new IllegalStateException("CreateWindowEx(child overlay) failed with Win32 error " + err);
        }
        this.currentWidth = width;
        this.currentHeight = height;
        this.visible = false;
        log.info("[AsyncWarp][Win32] Created click-through Vulkan child HWND=0x{} (parent=0x{}, {}x{})",
                Long.toHexString(childHwnd), Long.toHexString(parentHwnd), width, height);
    }

    public long getHwnd() {
        return childHwnd;
    }

    public long getHInstance() {
        return hInstance;
    }

    public boolean isVisible() {
        return visible;
    }

    public void setVisible(boolean show) {
        if (childHwnd == 0L || this.visible == show) return;
        onWindowThread(() -> User32.ShowWindow(childHwnd, show ? User32.SW_SHOWNA : User32.SW_HIDE));
        this.visible = show;
    }

    public boolean syncSize(int width, int height) {
        if (childHwnd == 0L || width <= 0 || height <= 0) return false;
        if (width == currentWidth && height == currentHeight) return false;
        onWindowThread(() -> User32.SetWindowPos(childHwnd, 0L, 0, 0, width, height,
                SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOREDRAW));
        this.currentWidth = width;
        this.currentHeight = height;
        return true;
    }

    public void destroy() {
        onWindowThread(this::destroyOnWindowThread);
    }

    private void destroyOnWindowThread() {
        if (childHwnd != 0L) {
            User32.ShowWindow(childHwnd, User32.SW_HIDE);
            User32.DestroyWindow(childHwnd);
            childHwnd = 0L;
            visible = false;
        }
        if (classRegistered) {
            User32.UnregisterClass(CLASS_NAME, hInstance);
            classRegistered = false;
        }
        wndProc.free();
    }
}
