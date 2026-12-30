package com.fpsgogogo.asyncwarp.input;

import com.fpsgogogo.asyncwarp.win32.Win32Util;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

/**
 * Zero-extra-thread, lock-free Win32 movement key probe mirroring Minecraft's actual KeyMapping bindings.
 * Allows the 165Hz Vulkan AsyncWarp thread to read real-time hardware key state even while Minecraft's
 * main thread is stalled on a heavy render frame.
 */
public final class MovementInputProbe {
    private static final long SYNC_INTERVAL_NS = 250_000_000L; // 4Hz binding sync on RenderThread

    private final boolean available = Win32Util.isWin32KeyProbeSupported();

    // Defaults: W / S / A / D / Space / LShift
    private volatile int vkUp = 0x57;
    private volatile int vkDown = 0x53;
    private volatile int vkLeft = 0x41;
    private volatile int vkRight = 0x44;
    private volatile int vkJump = 0x20;
    private volatile int vkShift = 0xA0;

    private volatile boolean hasPolled = false;
    private volatile boolean lastPolledHorizontalHeld = false;
    private volatile long lastHorizontalReleaseNanos = 0L;

    // RenderThread only
    private long lastSyncNanos = 0L;

    /**
     * Synchronizes Win32 virtual-key codes from Minecraft's active KeyMappings on the RenderThread.
     * Throttled to 4Hz after the initial call.
     */
    public void syncBindingsFromMinecraft(Minecraft mc) {
        if (mc == null || mc.options == null) {
            return;
        }
        long now = System.nanoTime();
        if (lastSyncNanos != 0L && (now - lastSyncNanos) < SYNC_INTERVAL_NS) {
            return;
        }
        lastSyncNanos = now;

        vkUp = resolveWin32Vk(mc.options.keyUp);
        vkDown = resolveWin32Vk(mc.options.keyDown);
        vkLeft = resolveWin32Vk(mc.options.keyLeft);
        vkRight = resolveWin32Vk(mc.options.keyRight);
        vkJump = resolveWin32Vk(mc.options.keyJump);
        vkShift = resolveWin32Vk(mc.options.keyShift);
    }

    private static int resolveWin32Vk(KeyMapping mapping) {
        if (mapping == null || mapping.isUnbound()) {
            return 0;
        }
        InputConstants.Key key = mapping.getKey();
        if (key == null || key == InputConstants.UNKNOWN) {
            return 0;
        }
        return switch (key.getType()) {
            case MOUSE -> switch (key.getValue()) {
                case 0 -> 0x01; // VK_LBUTTON
                case 1 -> 0x02; // VK_RBUTTON
                case 2 -> 0x04; // VK_MBUTTON
                case 3 -> 0x05; // VK_XBUTTON1
                case 4 -> 0x06; // VK_XBUTTON2
                default -> 0;
            };
            case SCANCODE -> Win32Util.mapScancodeToVk(key.getValue());
            case KEYSYM -> glfwKeyToWin32Vk(key.getValue());
        };
    }

    private static int glfwKeyToWin32Vk(int glfwKey) {
        if (glfwKey >= 65 && glfwKey <= 90) { // A..Z
            return glfwKey;
        }
        if (glfwKey >= 48 && glfwKey <= 57) { // 0..9
            return glfwKey;
        }
        if (glfwKey >= 290 && glfwKey <= 301) { // F1..F12
            return 0x70 + (glfwKey - 290);
        }
        if (glfwKey >= 320 && glfwKey <= 329) { // KP_0..KP_9
            return 0x60 + (glfwKey - 320);
        }
        switch (glfwKey) {
            case 32: return 0x20;  // SPACE
            case 340: return 0xA0; // LSHIFT
            case 344: return 0xA1; // RSHIFT
            case 341: return 0xA2; // LCTRL
            case 345: return 0xA3; // RCTRL
            case 342: return 0xA4; // LALT
            case 346: return 0xA5; // RALT
            case 258: return 0x09; // TAB
            case 280: return 0x14; // CAPS_LOCK
            case 265: return 0x26; // UP
            case 264: return 0x28; // DOWN
            case 263: return 0x25; // LEFT
            case 262: return 0x27; // RIGHT
            case 59: return 0xBA;  // ;
            case 61: return 0xBB;  // =
            case 44: return 0xBC;  // ,
            case 45: return 0xBD;  // -
            case 46: return 0xBE;  // .
            case 47: return 0xBF;  // /
            case 96: return 0xC0;  // `
            case 91: return 0xDB;  // [
            case 92: return 0xDC;  // \
            case 93: return 0xDD;  // ]
            case 39: return 0xDE;  // '
            default: {
                int sc = GLFW.glfwGetKeyScancode(glfwKey);
                return sc > 0 ? Win32Util.mapScancodeToVk(sc) : 0;
            }
        }
    }

    public boolean isAvailable() {
        return available;
    }

    public boolean hasPolled() {
        return available && hasPolled;
    }

    /**
     * Single-writer poll invoked from the 165Hz Vulkan thread.
     */
    public boolean pollHorizontalHeld(long nowNanos) {
        if (!available) {
            return false;
        }
        boolean held = Win32Util.isVirtualKeyDown(vkUp)
                || Win32Util.isVirtualKeyDown(vkDown)
                || Win32Util.isVirtualKeyDown(vkLeft)
                || Win32Util.isVirtualKeyDown(vkRight);
        if (hasPolled && lastPolledHorizontalHeld && !held) {
            lastHorizontalReleaseNanos = nowNanos;
        }
        lastPolledHorizontalHeld = held;
        hasPolled = true;
        return held;
    }

    public boolean getLastPolledHorizontalHeld() {
        return lastPolledHorizontalHeld;
    }

    public long getLastHorizontalReleaseNanos() {
        return lastHorizontalReleaseNanos;
    }

    public void resetState() {
        hasPolled = false;
        lastPolledHorizontalHeld = false;
        lastHorizontalReleaseNanos = 0L;
    }
}
