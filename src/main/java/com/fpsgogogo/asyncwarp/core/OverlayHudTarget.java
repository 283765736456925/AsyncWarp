package com.fpsgogogo.asyncwarp.core;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;

/**
 * Native-resolution RGBA8 + Depth target for unwarped first-person hand + 2D HUD rendering.
 * Cleared to transparent (0, 0, 0, 0) each frame and rendered with premultiplied alpha preservation
 * so Vulkan can composite it sharply over the 165Hz reprojected world.
 */
public final class OverlayHudTarget extends TextureTarget {
    public OverlayHudTarget(int width, int height) {
        this(width, height, false);
    }

    public OverlayHudTarget(int width, int height, boolean enableStencil) {
        super(width, height, true, false);
        if (enableStencil) {
            this.enableStencil();
        }
        this.setClearColor(0.0F, 0.0F, 0.0F, 0.0F);
    }

    public void clearTransparent() {
        this.bindWrite(true);
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._depthMask(true);
        GlStateManager._clearColor(0.0F, 0.0F, 0.0F, 0.0F);
        GlStateManager._clearDepth(1.0);
        int clearMask = GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT;
        if (this.isStencilEnabled()) {
            GL11.glStencilMask(0xFF);
            GL11.glClearStencil(0);
            clearMask |= GL11.GL_STENCIL_BUFFER_BIT;
        }
        GlStateManager._clear(clearMask, false);
    }
}
