package com.fpsgogogo.asyncwarp.probe;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone 1-second hidden-window runner for GlVkInteropProbe.
 * Invoked via `gradlew runInteropProbe`.
 */
public final class StandaloneProbeMain {
    private static final Logger LOGGER = LoggerFactory.getLogger("AsyncWarpProbe");

    public static void main(String[] args) {
        GLFWErrorCallback.createPrint(System.err).set();
        if (!GLFW.glfwInit()) {
            throw new IllegalStateException("Failed to initialize GLFW");
        }
        long window = 0L;
        try {
            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 5);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);

            window = GLFW.glfwCreateWindow(256, 256, "AsyncWarpInteropProbe", MemoryUtil.NULL, MemoryUtil.NULL);
            if (window == MemoryUtil.NULL) {
                throw new IllegalStateException("Failed to create hidden GLFW OpenGL window");
            }
            GLFW.glfwMakeContextCurrent(window);
            GL.createCapabilities();

            GlVkInteropProbe.ProbeResult result = GlVkInteropProbe.runOnCurrentGlContext(LOGGER);
            if (!result.allPassed()) {
                LOGGER.error("Interop probe did NOT pass all checks!");
                System.exit(2);
            }
        } finally {
            if (window != MemoryUtil.NULL) {
                GLFW.glfwDestroyWindow(window);
            }
            GLFW.glfwTerminate();
            GLFWErrorCallback cb = GLFW.glfwSetErrorCallback(null);
            if (cb != null) {
                cb.free();
            }
        }
    }
}
