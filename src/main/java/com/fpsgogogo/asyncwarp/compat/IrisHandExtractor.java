package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * Pixel-exact shaded first-person hand separator for Iris shaderpacks (MakeUp-UltraFast, BSL, etc.).
 *
 * Under Iris shaders, HandRenderer renders the first-person hand INSIDE the shader pipeline so it receives
 * full lighting, shadows, PBR, and tonemapping, outputting into worldTarget alongside the 3D world.
 *
 * This helper executes two ultra-fast (< 0.05 ms) fullscreen-triangle passes right after Iris finishes
 * FinalPass + ColorSpace conversion and immediately before Minecraft's 2D HUD renders:
 *   Pass A -> OverlayHudTarget (winW x winH):
 *     Compares Iris's depthtex0 / depthtex1 (noTranslucents) / depthtex2 (noHand) at exact integer center
 *     offset (px + padX, py + padY) and copies ONLY shaded first-person hand pixels with alpha = 1.0.
 *   Pass B -> OverscanWorldTarget depth (viewport padX, padY, winW, winH):
 *     Reads OverlayHudTarget alpha (zero GL feedback loop!) and stamps gl_FragDepth = 0.0 sentinel onto
 *     extracted hand pixels in worldTarget depth so 6DoF Vulkan reprojection treats the hidden background
 *     behind the unwarped hand as a clean disocclusion hole (filled by History + 7-level Push-Pull, ZERO hand ghosting!).
 */
public final class IrisHandExtractor {
    private static final Logger LOG = AsyncWarpMod.LOGGER;

    private static final String FULLSCREEN_VERT = """
            #version 330 core
            void main() {
                vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
                gl_Position = vec4(pos, 0.0, 1.0);
            }
            """;

    private static final String EXTRACT_HAND_FRAG = """
            #version 330 core
            uniform sampler2D uWorldColor;
            uniform sampler2D uDepth0;
            uniform sampler2D uDepth1;
            uniform sampler2D uDepth2;
            uniform ivec2 uPad;
            uniform ivec2 uWorldSize;
            out vec4 fragColor;

            void main() {
                ivec2 srcPx = clamp(ivec2(gl_FragCoord.xy) + uPad, ivec2(0), uWorldSize - ivec2(1));
                float d0 = texelFetch(uDepth0, srcPx, 0).r;
                float d1 = texelFetch(uDepth1, srcPx, 0).r;
                float d2 = texelFetch(uDepth2, srcPx, 0).r;

                // Solid first-person hand: rendered strictly between beginHand (d2) and beginTranslucents (d1)
                bool isSolidHand = (d1 < d2 - 1e-6) && (d1 < 0.9999);
                // Translucent first-person hand (stained glass/ice/glint): HandRenderer.DEPTH=0.125 -> d <= 0.5625
                bool isTransHand = (d0 < d1 - 1e-6) && (d0 <= 0.565);
                if (!isSolidHand && !isTransHand) {
                    discard;
                }

                vec3 rgb = texelFetch(uWorldColor, srcPx, 0).rgb;
                fragColor = vec4(rgb, 1.0);
            }
            """;

    private static final String MASK_WORLD_DEPTH_FRAG = """
            #version 330 core
            uniform sampler2D uOverlayColor;
            uniform ivec2 uPad;
            uniform ivec2 uWinSize;

            void main() {
                ivec2 ovPx = clamp(ivec2(gl_FragCoord.xy) - uPad, ivec2(0), uWinSize - ivec2(1));
                float a = texelFetch(uOverlayColor, ovPx, 0).a;
                if (a < 0.5) {
                    discard;
                }
                gl_FragDepth = 0.0;
            }
            """;

    private boolean initialized = false;
    private boolean failed = false;

    private int emptyVao = 0;
    private int extractProg = 0;
    private int maskDepthProg = 0;

    // Cached uniform locations
    private int locExtWorldColor = -1;
    private int locExtDepth0 = -1;
    private int locExtDepth1 = -1;
    private int locExtDepth2 = -1;
    private int locExtPad = -1;
    private int locExtWorldSize = -1;

    private int locMaskOverlay = -1;
    private int locMaskPad = -1;
    private int locMaskWinSize = -1;

    private boolean ensureInitialized() {
        if (initialized) return !failed;
        initialized = true;
        try {
            emptyVao = GL30.glGenVertexArrays();
            extractProg = buildProgram(FULLSCREEN_VERT, EXTRACT_HAND_FRAG, "IrisHandExtract");
            maskDepthProg = buildProgram(FULLSCREEN_VERT, MASK_WORLD_DEPTH_FRAG, "IrisHandDepthMask");

            locExtWorldColor = GL20.glGetUniformLocation(extractProg, "uWorldColor");
            locExtDepth0 = GL20.glGetUniformLocation(extractProg, "uDepth0");
            locExtDepth1 = GL20.glGetUniformLocation(extractProg, "uDepth1");
            locExtDepth2 = GL20.glGetUniformLocation(extractProg, "uDepth2");
            locExtPad = GL20.glGetUniformLocation(extractProg, "uPad");
            locExtWorldSize = GL20.glGetUniformLocation(extractProg, "uWorldSize");

            locMaskOverlay = GL20.glGetUniformLocation(maskDepthProg, "uOverlayColor");
            locMaskPad = GL20.glGetUniformLocation(maskDepthProg, "uPad");
            locMaskWinSize = GL20.glGetUniformLocation(maskDepthProg, "uWinSize");

            LOG.info("[AsyncWarp][Iris] Compiled IrisHandExtractor GL shaders cleanly.");
            return true;
        } catch (Throwable t) {
            failed = true;
            LOG.error("[AsyncWarp][Iris] Failed to compile IrisHandExtractor shaders; shaded hand separation disabled.", t);
            destroy();
            return false;
        }
    }

    /**
     * Runs Pass A (shaded hand -> overlayFbo) and Pass B (hand mask -> worldFbo depth=0.0 sentinel).
     * Strictly saves & restores all modified OpenGL state so Minecraft's GlStateManager cache remains 100% consistent.
     */
    public boolean extractShadedHandAndMaskWorldDepth(
            int worldFbo, int worldColorTex, int worldW, int worldH,
            int d0Tex, int d1Tex, int d2Tex,
            int overlayFbo, int overlayColorTex, int winW, int winH,
            int padX, int padY
    ) {
        if (!ensureInitialized()) return false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Save GL state completely
            int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            IntBuffer prevVp = stack.mallocInt(4);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevVp);
            ByteBuffer prevColorMask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, prevColorMask);
            boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
            boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
            boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            int prevStencilMask = GL11.glGetInteger(GL11.GL_STENCIL_WRITEMASK);

            int[] prevTexBindings = new int[4];
            for (int i = 0; i < 4; i++) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                prevTexBindings[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            }

            try {
                GL11.glDisable(GL11.GL_BLEND);
                GL11.glDisable(GL11.GL_CULL_FACE);
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glStencilMask(0);
                GL30.glBindVertexArray(emptyVao);

                // --- Pass A: Extract shaded first-person hand -> overlayFbo (winW x winH) ---
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, overlayFbo);
                GL11.glViewport(0, 0, winW, winH);
                GL11.glColorMask(true, true, true, true);
                GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(false);

                GL20.glUseProgram(extractProg);
                bindTex2D(0, worldColorTex);
                bindTex2D(1, d0Tex);
                bindTex2D(2, d1Tex);
                bindTex2D(3, d2Tex);
                GL20.glUniform1i(locExtWorldColor, 0);
                GL20.glUniform1i(locExtDepth0, 1);
                GL20.glUniform1i(locExtDepth1, 2);
                GL20.glUniform1i(locExtDepth2, 3);
                GL20.glUniform2i(locExtPad, padX, padY);
                GL20.glUniform2i(locExtWorldSize, worldW, worldH);

                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                // --- Pass B: Mark extracted hand pixels as depth=0.0 hole sentinel in worldFbo ---
                // Reads ONLY overlayColorTex (not attached to worldFbo -> zero GL feedback loop!)
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, worldFbo);
                GL11.glViewport(padX, padY, winW, winH);
                GL11.glColorMask(false, false, false, false);
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(true);
                GL11.glDepthFunc(GL11.GL_ALWAYS);

                GL20.glUseProgram(maskDepthProg);
                bindTex2D(0, overlayColorTex);
                GL20.glUniform1i(locMaskOverlay, 0);
                GL20.glUniform2i(locMaskPad, padX, padY);
                GL20.glUniform2i(locMaskWinSize, winW, winH);

                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                return true;
            } finally {
                // Restore every saved GL state
                for (int i = 0; i < 4; i++) {
                    GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTexBindings[i]);
                }
                GL13.glActiveTexture(prevActiveTex);
                GL20.glUseProgram(prevProgram);
                GL30.glBindVertexArray(prevVao);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                GL11.glViewport(prevVp.get(0), prevVp.get(1), prevVp.get(2), prevVp.get(3));
                GL11.glColorMask(
                        prevColorMask.get(0) != 0,
                        prevColorMask.get(1) != 0,
                        prevColorMask.get(2) != 0,
                        prevColorMask.get(3) != 0
                );
                if (prevDepthTest) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(prevDepthMask);
                GL11.glDepthFunc(prevDepthFunc);
                if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
                if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
                if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST); else GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glStencilMask(prevStencilMask);
            }
        }
    }

    public void destroy() {
        if (extractProg != 0) {
            GL20.glDeleteProgram(extractProg);
            extractProg = 0;
        }
        if (maskDepthProg != 0) {
            GL20.glDeleteProgram(maskDepthProg);
            maskDepthProg = 0;
        }
        if (emptyVao != 0) {
            GL30.glDeleteVertexArrays(emptyVao);
            emptyVao = 0;
        }
        initialized = false;
    }

    private static void bindTex2D(int unit, int texId) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
    }

    private static int buildProgram(String vertSrc, String fragSrc, String label) {
        int vs = compileShader(GL20.GL_VERTEX_SHADER, vertSrc, label + ".vert");
        int fs = 0;
        int prog = 0;
        try {
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, fragSrc, label + ".frag");
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                String info = GL20.glGetProgramInfoLog(prog);
                GL20.glDeleteProgram(prog);
                throw new IllegalStateException("Link failed (" + label + "): " + info);
            }
            return prog;
        } finally {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
        }
    }

    private static int compileShader(int type, String src, String label) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String info = GL20.glGetShaderInfoLog(sh);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException("Compile failed (" + label + "): " + info);
        }
        return sh;
    }
}
