package com.fpsgogogo.asyncwarp.ui;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.resources.ResourceLocation;

/**
 * Cross-version Minecraft UI rendering helpers (MC 1.21.1+ vanilla sprites/textures vs MC 1.20.1 fallbacks).
 */
public final class UiCompat {
    //? if >=1.21 {
    public static final ResourceLocation INWORLD_MENU_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/inworld_menu_background.png");
    public static final ResourceLocation MENU_LIST_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/menu_list_background.png");
    public static final ResourceLocation INWORLD_MENU_LIST_BACKGROUND =
            ResourceLocation.withDefaultNamespace("textures/gui/inworld_menu_list_background.png");
    public static final ResourceLocation SCROLLER_SPRITE =
            ResourceLocation.withDefaultNamespace("widget/scroller");
    public static final ResourceLocation SCROLLER_BACKGROUND_SPRITE =
            ResourceLocation.withDefaultNamespace("widget/scroller_background");
    //?}

    private UiCompat() {
    }

    public static void renderPanelBackground(GuiGraphics gg, boolean inWorld, boolean listStyle, int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        //? if >=1.21 {
        ResourceLocation tex;
        if (listStyle) {
            tex = inWorld ? INWORLD_MENU_LIST_BACKGROUND : MENU_LIST_BACKGROUND;
        } else {
            tex = inWorld ? INWORLD_MENU_BACKGROUND : Screen.MENU_BACKGROUND;
        }
        Screen.renderMenuBackgroundTexture(gg, tex, x, y, 0.0F, 0.0F, w, h);
        //?} else {
        /*int color = inWorld
                ? (listStyle ? 0xB8101010 : 0xCC141414)
                : (listStyle ? 0xD8141414 : 0xE81C1C1C);
        gg.fill(x, y, x + w, y + h, color);
        *///?}
    }

    public static void renderHeaderSeparator(GuiGraphics gg, boolean inWorld, int x, int y, int w) {
        if (w <= 0) return;
        //? if >=1.21 {
        ResourceLocation sep = inWorld ? Screen.INWORLD_HEADER_SEPARATOR : Screen.HEADER_SEPARATOR;
        RenderSystem.enableBlend();
        gg.blit(sep, x, y, 0.0F, 0.0F, w, 2, 32, 2);
        RenderSystem.disableBlend();
        //?} else {
        /*gg.fill(x, y, x + w, y + 1, 0xFF555555);
        gg.fill(x, y + 1, x + w, y + 2, 0x90000000);
        *///?}
    }

    public static void renderFooterSeparator(GuiGraphics gg, boolean inWorld, int x, int y, int w) {
        if (w <= 0) return;
        //? if >=1.21 {
        ResourceLocation sep = inWorld ? Screen.INWORLD_FOOTER_SEPARATOR : Screen.FOOTER_SEPARATOR;
        RenderSystem.enableBlend();
        gg.blit(sep, x, y, 0.0F, 0.0F, w, 2, 32, 2);
        RenderSystem.disableBlend();
        //?} else {
        /*gg.fill(x, y, x + w, y + 1, 0x90000000);
        gg.fill(x, y + 1, x + w, y + 2, 0xFF555555);
        *///?}
    }

    public static void renderScrollbar(GuiGraphics gg, int x, int trackY, int trackH, int thumbY, int thumbH) {
        if (trackH <= 0 || thumbH <= 0) return;
        //? if >=1.21 {
        gg.blitSprite(SCROLLER_BACKGROUND_SPRITE, x, trackY, 6, trackH);
        gg.blitSprite(SCROLLER_SPRITE, x, thumbY, 6, thumbH);
        //?} else {
        /*gg.fill(x, trackY, x + 6, trackY + trackH, 0xFF000000);
        gg.fill(x, thumbY, x + 6, thumbY + thumbH, 0xFF808080);
        gg.fill(x, thumbY, x + 5, thumbY + thumbH - 1, 0xFFC0C0C0);
        *///?}
    }
}
