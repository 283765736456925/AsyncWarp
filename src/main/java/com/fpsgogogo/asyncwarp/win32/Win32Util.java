package com.fpsgogogo.asyncwarp.win32;

import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WinBase;

/**
 * Minimal zero-dependency Win32 function pointers resolved via LWJGL WinBase + JNI.
 */
public final class Win32Util {
    private static final long KERNEL32 = WinBase.GetModuleHandle("kernel32.dll");
    private static final long USER32 = WinBase.GetModuleHandle("user32.dll");
    private static final long WINMM = WinBase.LoadLibrary("winmm.dll");

    private static final long FN_CLOSE_HANDLE = KERNEL32 != 0 ? WinBase.GetProcAddress(KERNEL32, "CloseHandle") : 0L;
    private static final long FN_REGISTER_RAW_INPUT_DEVICES = USER32 != 0 ? WinBase.GetProcAddress(USER32, "RegisterRawInputDevices") : 0L;
    private static final long FN_GET_RAW_INPUT_DATA = USER32 != 0 ? WinBase.GetProcAddress(USER32, "GetRawInputData") : 0L;
    private static final long FN_POST_QUIT_MESSAGE = USER32 != 0 ? WinBase.GetProcAddress(USER32, "PostQuitMessage") : 0L;
    private static final long FN_TIME_BEGIN_PERIOD = WINMM != 0 ? WinBase.GetProcAddress(WINMM, "timeBeginPeriod") : 0L;
    private static final long FN_TIME_END_PERIOD = WINMM != 0 ? WinBase.GetProcAddress(WINMM, "timeEndPeriod") : 0L;
    private static final long FN_GET_CURSOR_POS = USER32 != 0 ? WinBase.GetProcAddress(USER32, "GetCursorPos") : 0L;
    private static final long FN_MAP_VIRTUAL_KEY_W = USER32 != 0 ? WinBase.GetProcAddress(USER32, "MapVirtualKeyW") : 0L;

    public static final long HWND_MESSAGE = -3L;
    public static final int WM_INPUT = 0x00FF;
    public static final int WM_NCHITTEST = 0x0084;
    public static final int RID_INPUT = 0x10000003;
    public static final int RIDEV_INPUTSINK = 0x00000100;
    public static final int RIDEV_REMOVE = 0x00000001;
    public static final int RIM_TYPEMOUSE = 0;
    public static final int MOUSE_MOVE_ABSOLUTE = 0x0001;
    public static final int MAPVK_VSC_TO_VK_EX = 3;

    private Win32Util() {
    }

    public static void closeHandle(long handle) {
        if (handle != 0L && FN_CLOSE_HANDLE != 0L) {
            JNI.callPI(handle, FN_CLOSE_HANDLE);
        }
    }

    public static boolean registerRawInputDevices(long pRawInputDevices, int numDevices, int cbSize) {
        if (FN_REGISTER_RAW_INPUT_DEVICES == 0L) return false;
        return JNI.callPI(pRawInputDevices, numDevices, cbSize, FN_REGISTER_RAW_INPUT_DEVICES) != 0;
    }

    public static int getRawInputData(long hRawInput, int uiCommand, long pData, long pcbSize, int cbSizeHeader) {
        if (FN_GET_RAW_INPUT_DATA == 0L) return -1;
        // On Windows x64 ABI, arg2 (UINT uiCommand) sits in RDX (zero-extended) and arg5 (UINT cbSizeHeader) on stack.
        // Using callPPPPI(long, long, long, long, int, long) works across both LWJGL 3.3.1 (1.20.1) and 3.3.3 (1.21.1).
        return JNI.callPPPPI(hRawInput, Integer.toUnsignedLong(uiCommand), pData, pcbSize, cbSizeHeader, FN_GET_RAW_INPUT_DATA);
    }

    public static void postQuitMessage(int exitCode) {
        if (FN_POST_QUIT_MESSAGE != 0L) {
            JNI.callV(exitCode, FN_POST_QUIT_MESSAGE);
        }
    }

    public static void timeBeginPeriod(int periodMs) {
        if (FN_TIME_BEGIN_PERIOD != 0L) {
            JNI.callI(periodMs, FN_TIME_BEGIN_PERIOD);
        }
    }

    public static void timeEndPeriod(int periodMs) {
        if (FN_TIME_END_PERIOD != 0L) {
            JNI.callI(periodMs, FN_TIME_END_PERIOD);
        }
    }

    public static long getProcessHInstance() {
        return WinBase.GetModuleHandle((String) null);
    }

    public static boolean getCursorPos(int[] outXY) {
        if (FN_GET_CURSOR_POS == 0L || outXY == null || outXY.length < 2) {
            return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var pt = stack.mallocInt(2);
            boolean ok = JNI.callPI(MemoryUtil.memAddress(pt), FN_GET_CURSOR_POS) != 0;
            if (ok) {
                outXY[0] = pt.get(0);
                outXY[1] = pt.get(1);
            }
            return ok;
        }
    }

    public static boolean isWin32KeyProbeSupported() {
        return USER32 != 0L;
    }

    public static boolean isVirtualKeyDown(int vk) {
        if (vk <= 0 || vk >= 256 || USER32 == 0L) {
            return false;
        }
        return (User32.GetAsyncKeyState(vk) & 0x8000) != 0;
    }

    public static int mapScancodeToVk(int scancode) {
        if (scancode <= 0 || FN_MAP_VIRTUAL_KEY_W == 0L) {
            return 0;
        }
        return JNI.callI(scancode, MAPVK_VSC_TO_VK_EX, FN_MAP_VIRTUAL_KEY_W);
    }
}
