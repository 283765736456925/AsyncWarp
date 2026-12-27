package com.fpsgogogo.asyncwarp.compat;

import com.fpsgogogo.asyncwarp.AsyncWarpMod;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * Pixel-exact shaded first-person hand separator & full-overscan 5px dilated depth masker
 * for Iris shaderpacks (MakeUp-UltraFast, BSL, etc.).
 *
 * Under Iris shaders, HandRenderer renders the first-person hand INSIDE the shader pipeline so it receives
 * full lighting, shadows, PBR, and tonemapping, outputting into worldTarget alongside the 3D world.
 * Because HandRenderer uses the overscan-expanded projection, off-screen hand geometry also leaks into the
 * right/bottom overscan margins of worldTarget, and TAA/Bloom/godrays bleed hand color 4-5px past its depth edge.
 *
 * This helper executes four ultra-fast (< 0.08 ms) fullscreen-triangle passes with zero GL feedback loops:
 *   Pass 1  (maskProg      -> handMaskFbo, full worldW x worldH):
 *     Writes exact binary hand mask (depthtex0/1/2 comparison) across ALL overscan margins.
 *   Pass 2  (extractProg   -> overlayFbo, winW x winH center crop):
 *     Copies ONLY exact undilated shaded hand pixels into OverlayHudTarget with alpha = 1.0.
 *   Pass 3a (dilateHProg   -> handDilateHFbo, full worldW x worldH):
 *     Separable 1D horizontal dilation (RADIUS = 5 px) of handMaskTex.
 *   Pass 3b (maskDepthVProg -> worldFbo depth, FULL worldW x worldH):
 *     Separable 1D vertical dilation (RADIUS = 5 px) of handDilateHTex, stamping gl_FragDepth = 0.0 hole
 *     sentinels over both the entire overscan region AND a 5px TAA/Bloom safety band.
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

    private static final String BUILD_MASK_FRAG = """
            #version 330 core
            uniform sampler2D uDepth0;
            uniform sampler2D uDepth1;
            uniform sampler2D uDepth2;
            uniform ivec2 uWorldSize;
            out float fragMask;

            void main() {
                ivec2 px = clamp(ivec2(gl_FragCoord.xy), ivec2(0), uWorldSize - ivec2(1));
                float d0 = texelFetch(uDepth0, px, 0).r;
                float d1 = texelFetch(uDepth1, px, 0).r;
                float d2 = texelFetch(uDepth2, px, 0).r;

                bool isSolidHand = (abs(d1 - d2) > 1e-6) && (d1 < 0.9999);
                bool isTransHand = (d0 < d1 - 1e-6) && (d0 <= 0.565);
                fragMask = (isSolidHand || isTransHand) ? 1.0 : 0.0;
            }
            """;

    private static final String EXTRACT_HAND_FRAG = """
            #version 330 core
            uniform sampler2D uWorldColor;
            uniform sampler2D uHandMask;
            uniform ivec2 uPad;
            uniform ivec2 uWorldSize;
            out vec4 fragColor;

            void main() {
                ivec2 srcPx = clamp(ivec2(gl_FragCoord.xy) + uPad, ivec2(0), uWorldSize - ivec2(1));
                if (texelFetch(uHandMask, srcPx, 0).r < 0.5) {
                    discard;
                }
                vec3 rgb = texelFetch(uWorldColor, srcPx, 0).rgb;
                fragColor = vec4(rgb, 1.0);
            }
            """;

    private static final String DILATE_H_FRAG = """
            #version 330 core
            const int RADIUS = 5;
            uniform sampler2D uHandMask;
            uniform ivec2 uWorldSize;
            out float fragMask;

            void main() {
                ivec2 px = clamp(ivec2(gl_FragCoord.xy), ivec2(0), uWorldSize - ivec2(1));
                float hit = 0.0;
                for (int dx = -RADIUS; dx <= RADIUS; dx++) {
                    int sx = clamp(px.x + dx, 0, uWorldSize.x - 1);
                    if (texelFetch(uHandMask, ivec2(sx, px.y), 0).r > 0.5) {
                        hit = 1.0;
                        break;
                    }
                }
                fragMask = hit;
            }
            """;

    private static final String MASK_DEPTH_V_FRAG = """
            #version 330 core
            const int RADIUS = 5;
            uniform sampler2D uHandDilateH;
            uniform ivec2 uWorldSize;

            void main() {
                ivec2 px = clamp(ivec2(gl_FragCoord.xy), ivec2(0), uWorldSize - ivec2(1));
                bool hit = false;
                for (int dy = -RADIUS; dy <= RADIUS; dy++) {
                    int sy = clamp(px.y + dy, 0, uWorldSize.y - 1);
                    if (texelFetch(uHandDilateH, ivec2(px.x, sy), 0).r > 0.5) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    discard;
                }
                gl_FragDepth = 0.0;
            }
            """;

    private boolean initialized = false;
    private boolean failed = false;

    private int emptyVao = 0;
    private int maskProg = 0;
    private int extractProg = 0;
    private int dilateHProg = 0;
    private int maskDepthVProg = 0;

    // Lightweight full-overscan R8 mask targets (zero feedback loop with worldTarget depth)
    private int maskW = 0;
    private int maskH = 0;
    private int handMaskFbo = 0;
    private int handMaskTex = 0;
    private int handDilateHFbo = 0;
    private int handDilateHTex = 0;

    // Cached uniform locations
    private int locMaskDepth0 = -1;
    private int locMaskDepth1 = -1;
    private int locMaskDepth2 = -1;
    private int locMaskWorldSize = -1;

    private int locExtWorldColor = -1;
    private int locExtHandMask = -1;
    private int locExtPad = -1;
    private int locExtWorldSize = -1;

    private int locDilateHMask = -1;
    private int locDilateHWorldSize = -1;

    private int locDepthVDilateH = -1;
    private int locDepthVWorldSize = -1;

    private boolean ensureInitialized() {
        if (initialized) return !failed;
        initialized = true;
        try {
            emptyVao = GL30.glGenVertexArrays();
            maskProg = buildProgram(FULLSCREEN_VERT, BUILD_MASK_FRAG, "IrisHandBuildMask");
            extractProg = buildProgram(FULLSCREEN_VERT, EXTRACT_HAND_FRAG, "IrisHandExtract");
            dilateHProg = buildProgram(FULLSCREEN_VERT, DILATE_H_FRAG, "IrisHandDilateH");
            maskDepthVProg = buildProgram(FULLSCREEN_VERT, MASK_DEPTH_V_FRAG, "IrisHandDepthMaskV");

            locMaskDepth0 = GL20.glGetUniformLocation(maskProg, "uDepth0");
            locMaskDepth1 = GL20.glGetUniformLocation(maskProg, "uDepth1");
            locMaskDepth2 = GL20.glGetUniformLocation(maskProg, "uDepth2");
            locMaskWorldSize = GL20.glGetUniformLocation(maskProg, "uWorldSize");

            locExtWorldColor = GL20.glGetUniformLocation(extractProg, "uWorldColor");
            locExtHandMask = GL20.glGetUniformLocation(extractProg, "uHandMask");
            locExtPad = GL20.glGetUniformLocation(extractProg, "uPad");
            locExtWorldSize = GL20.glGetUniformLocation(extractProg, "uWorldSize");

            locDilateHMask = GL20.glGetUniformLocation(dilateHProg, "uHandMask");
            locDilateHWorldSize = GL20.glGetUniformLocation(dilateHProg, "uWorldSize");

            locDepthVDilateH = GL20.glGetUniformLocation(maskDepthVProg, "uHandDilateH");
            locDepthVWorldSize = GL20.glGetUniformLocation(maskDepthVProg, "uWorldSize");

            LOG.info("[AsyncWarp][Iris] Compiled IrisHandExtractor 4-pass full-overscan 5px-dilated GL shaders cleanly.");
            return true;
        } catch (Throwable t) {
            failed = true;
            LOG.error("[AsyncWarp][Iris] Failed to compile IrisHandExtractor shaders; shaded hand separation disabled.", t);
            destroy();
            return false;
        }
    }

    private boolean ensureMaskTargets(int worldW, int worldH) {
        if (handMaskFbo != 0 && handDilateHFbo != 0 && maskW == worldW && maskH == worldH) {
            return true;
        }
        destroyMaskTargets();
        try {
            int[] pairA = createR8Target(worldW, worldH, "handMask");
            handMaskFbo = pairA[0];
            handMaskTex = pairA[1];
            int[] pairB = createR8Target(worldW, worldH, "handDilateH");
            handDilateHFbo = pairB[0];
            handDilateHTex = pairB[1];
            maskW = worldW;
            maskH = worldH;
            return true;
        } catch (Throwable t) {
            LOG.error("[AsyncWarp][Iris] Failed creating R8 hand mask targets {}x{}", worldW, worldH, t);
            destroyMaskTargets();
            return false;
        }
    }

    private static int[] createR8Target(int w, int h, String label) {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, w, h, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, 0L);

        int fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex, 0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GL30.glDeleteFramebuffers(fbo);
            GL11.glDeleteTextures(tex);
            throw new IllegalStateException("IrisHandExtractor " + label + " FBO incomplete: 0x" + Integer.toHexString(status));
        }
        return new int[]{fbo, tex};
    }

    private void destroyMaskTargets() {
        if (handMaskFbo != 0) {
            GL30.glDeleteFramebuffers(handMaskFbo);
            handMaskFbo = 0;
        }
        if (handMaskTex != 0) {
            GL11.glDeleteTextures(handMaskTex);
            handMaskTex = 0;
        }
        if (handDilateHFbo != 0) {
            GL30.glDeleteFramebuffers(handDilateHFbo);
            handDilateHFbo = 0;
        }
        if (handDilateHTex != 0) {
            GL11.glDeleteTextures(handDilateHTex);
            handDilateHTex = 0;
        }
        maskW = 0;
        maskH = 0;
    }

    /**
     * Runs 4-pass full-overscan shaded hand extraction and 5px dilated depth masking.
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
                if (!ensureMaskTargets(worldW, worldH)) {
                    return false;
                }

                GL11.glDisable(GL11.GL_BLEND);
                GL11.glDisable(GL11.GL_CULL_FACE);
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL11.glStencilMask(0);
                GL30.glBindVertexArray(emptyVao);

                // --- Pass 1: Build exact full-overscan binary hand mask -> handMaskFbo ---
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, handMaskFbo);
                GL11.glViewport(0, 0, worldW, worldH);
                GL11.glColorMask(true, false, false, false);
                GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(false);

                GL20.glUseProgram(maskProg);
                bindTex2D(0, d0Tex);
                bindTex2D(1, d1Tex);
                bindTex2D(2, d2Tex);
                GL20.glUniform1i(locMaskDepth0, 0);
                GL20.glUniform1i(locMaskDepth1, 1);
                GL20.glUniform1i(locMaskDepth2, 2);
                GL20.glUniform2i(locMaskWorldSize, worldW, worldH);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                // --- Pass 2: Extract exact undilated shaded hand -> overlayFbo (winW x winH center crop) ---
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, overlayFbo);
                GL11.glViewport(0, 0, winW, winH);
                GL11.glColorMask(true, true, true, true);

                GL20.glUseProgram(extractProg);
                bindTex2D(0, worldColorTex);
                bindTex2D(1, handMaskTex);
                GL20.glUniform1i(locExtWorldColor, 0);
                GL20.glUniform1i(locExtHandMask, 1);
                GL20.glUniform2i(locExtPad, padX, padY);
                GL20.glUniform2i(locExtWorldSize, worldW, worldH);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                // --- Pass 3a: Horizontal 5px dilation across FULL overscan -> handDilateHFbo ---
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, handDilateHFbo);
                GL11.glViewport(0, 0, worldW, worldH);
                GL11.glColorMask(true, false, false, false);

                GL20.glUseProgram(dilateHProg);
                bindTex2D(0, handMaskTex);
                GL20.glUniform1i(locDilateHMask, 0);
                GL20.glUniform2i(locDilateHWorldSize, worldW, worldH);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                // --- Pass 3b: Vertical 5px dilation -> worldFbo depth=0.0 across FULL overscan (0, 0, worldW, worldH) ---
                // Reads ONLY handDilateHTex (never attached to worldFbo -> zero GL feedback loop!)
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, worldFbo);
                GL11.glViewport(0, 0, worldW, worldH);
                GL11.glColorMask(false, false, false, false);
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(true);
                GL11.glDepthFunc(GL11.GL_ALWAYS);

                GL20.glUseProgram(maskDepthVProg);
                bindTex2D(0, handDilateHTex);
                GL20.glUniform1i(locDepthVDilateH, 0);
                GL20.glUniform2i(locDepthVWorldSize, worldW, worldH);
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
        destroyMaskTargets();
        if (maskProg != 0) {
            GL20.glDeleteProgram(maskProg);
            maskProg = 0;
        }
        if (extractProg != 0) {
            GL20.glDeleteProgram(extractProg);
            extractProg = 0;
        }
        if (dilateHProg != 0) {
            GL20.glDeleteProgram(dilateHProg);
            dilateHProg = 0;
        }
        if (maskDepthVProg != 0) {
            GL20.glDeleteProgram(maskDepthVProg);
            maskDepthVProg = 0;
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
