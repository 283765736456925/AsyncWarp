package com.fpsgogogo.asyncwarp.mixin;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.system.Platform;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
public abstract class WindowMixin {
    @Shadow @Final private long window;
    @Shadow private boolean fullscreen;
    @Shadow private int x, y, width, height;
    @Shadow private int windowedX, windowedY, windowedWidth, windowedHeight;
    @Shadow public abstract Monitor findBestMonitor();

    @Unique private boolean asyncwarp$borderless;
    @Unique private int asyncwarp$decoration;

    // Exclusive WGL fullscreen can bypass the compositor and cover the Vulkan child.
    // Keep Minecraft's fullscreen flag and restore its saved window bounds on exit.
    @Inject(method = "setMode", at = @At("HEAD"), cancellable = true)
    private void asyncwarp$useDesktopFullscreen(CallbackInfo ci) {
        if (Platform.get() != Platform.WINDOWS) return;
        if (!fullscreen || !AsyncWarpConfig.get().isEnabled()) {
            if (asyncwarp$borderless) {
                GLFW.glfwSetWindowAttrib(window, GLFW.GLFW_DECORATED, asyncwarp$decoration);
                asyncwarp$borderless = false;
            }
            return;
        }
        Monitor monitor = findBestMonitor();
        if (monitor == null) return;
        GLFWVidMode desktop = GLFW.glfwGetVideoMode(monitor.getMonitor());
        if (desktop == null) return;
        if (!asyncwarp$borderless) {
            asyncwarp$decoration = GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_DECORATED);
            if (GLFW.glfwGetWindowMonitor(window) == 0L) {
                windowedX = x;
                windowedY = y;
                windowedWidth = width;
                windowedHeight = height;
            }
        }
        asyncwarp$borderless = true;
        x = monitor.getX();
        y = monitor.getY();
        width = desktop.width();
        height = desktop.height();
        GLFW.glfwSetWindowAttrib(window, GLFW.GLFW_DECORATED, GLFW.GLFW_FALSE);
        GLFW.glfwSetWindowMonitor(window, 0L, x, y, width, height, GLFW.GLFW_DONT_CARE);
        ci.cancel();
    }
}
