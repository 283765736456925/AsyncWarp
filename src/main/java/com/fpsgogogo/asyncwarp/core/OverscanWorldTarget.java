package com.fpsgogogo.asyncwarp.core;

import com.fpsgogogo.asyncwarp.compat.IrisCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

/**
 * Dedicated OpenGL RenderTarget for symmetric Overscan world rendering.
 *
 * Explicitly allocates GL_RGBA8 color + GL_DEPTH_COMPONENT32F (or GL_DEPTH32F_STENCIL8 if stencil is enabled)
 * so glBlitFramebuffer(GL_DEPTH_BUFFER_BIT) into our Vulkan-exported VK_FORMAT_D32_SFLOAT / D32F_S8 shared
 * frame slots is 100% format-exact on NVIDIA drivers with zero implicit conversions or blit errors.
 *
 * Also assigns unique monotonic Iris RenderTarget buffer versions so Iris's RenderTargets#resizeIfNeeded
 * and FinalPassRenderer seamlessly track overscan target switches & resizes.
 */
public final class OverscanWorldTarget extends RenderTarget {
    private final boolean explicitStencil;

    public OverscanWorldTarget(int width, int height, boolean enableStencil) {
        super(true);
        this.explicitStencil = enableStencil;
        this.viewWidth = width;
        this.viewHeight = height;
        this.width = width;
        this.height = height;
        if (enableStencil) {
            // NeoForge's RenderTarget#enableStencil() triggers resize(this.width, this.height) immediately,
            // so width/height MUST be initialized before calling it (avoids 0x0 IllegalArgumentException!).
            super.enableStencil();
        }
        if (this.frameBufferId == -1) {
            this.createBuffers(width, height, false);
        }
        IrisCompat.assignUniqueRenderTargetVersions(this);
    }

    @Override
    public void createBuffers(int width, int height, boolean clearError) {
        RenderSystem.assertOnRenderThreadOrInit();
        int maxSize = RenderSystem.maxSupportedTextureSize();
        if (width <= 0 || height <= 0 || width > maxSize || height > maxSize) {
            throw new IllegalArgumentException("OverscanWorldTarget size out of bounds: " + width + "x" + height);
        }

        this.viewWidth = width;
        this.viewHeight = height;
        this.width = width;
        this.height = height;

        this.frameBufferId = GlStateManager.glGenFramebuffers();
        this.colorTextureId = TextureUtil.generateTextureId();
        this.depthBufferId = TextureUtil.generateTextureId();

        // Depth attachment: exact 32-bit float depth matching VK_FORMAT_D32_SFLOAT (+ optional S8)
        GlStateManager._bindTexture(this.depthBufferId);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, 34892 /* GL_TEXTURE_COMPARE_MODE */, GL11.GL_NONE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        if (!this.explicitStencil) {
            GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH_COMPONENT32F,
                    width, height, 0,
                    GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, 0L
            );
        } else {
            GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH32F_STENCIL8,
                    width, height, 0,
                    GL30.GL_DEPTH_STENCIL, GL30.GL_FLOAT_32_UNSIGNED_INT_24_8_REV, 0L
            );
        }

        // Color attachment: RGBA8
        this.setFilterMode(GL11.GL_NEAREST);
        GlStateManager._bindTexture(this.colorTextureId);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                width, height, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L
        );

        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, this.frameBufferId);
        GlStateManager._glFramebufferTexture2D(
                GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, this.colorTextureId, 0);
        if (!this.explicitStencil) {
            GlStateManager._glFramebufferTexture2D(
                    GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, this.depthBufferId, 0);
        } else {
            GlStateManager._glFramebufferTexture2D(
                    GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL11.GL_TEXTURE_2D, this.depthBufferId, 0);
        }

        this.checkStatus();
        int glErr = GL11.glGetError();
        if (glErr == GL11.GL_OUT_OF_MEMORY) {
            this.destroyBuffers();
            throw new IllegalStateException("GL_OUT_OF_MEMORY creating OverscanWorldTarget " + width + "x" + height);
        }
        this.clear(clearError);
        this.unbindRead();
        IrisCompat.assignUniqueRenderTargetVersions(this);
    }

    public boolean isExplicitStencil() {
        return explicitStencil;
    }
}
