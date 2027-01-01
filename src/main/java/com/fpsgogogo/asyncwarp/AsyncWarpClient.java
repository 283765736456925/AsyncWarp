package com.fpsgogogo.asyncwarp;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.probe.GlVkInteropProbe;
import com.fpsgogogo.asyncwarp.ui.AsyncWarpSettingsScreen;
import com.fpsgogogo.asyncwarp.ui.TelemetryHudOverlay;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
//? if neoforge {
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.common.NeoForge;
//?} else {
/*import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.CustomizeGuiOverlayEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.settings.KeyConflictContext;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
*///?}
import org.lwjgl.glfw.GLFW;

//? if neoforge {
@Mod(value = AsyncWarpMod.MOD_ID, dist = Dist.CLIENT)
//?}
public class AsyncWarpClient {
    private static final String KEY_CATEGORY = "key.categories.asyncwarp";

    private static final KeyMapping KEY_OPEN_SETTINGS = new KeyMapping(
            "key.asyncwarp.open_settings",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8,
            KEY_CATEGORY
    );

    //? if neoforge {
    public AsyncWarpClient(IEventBus modEventBus, ModContainer container) {
        AsyncWarpMod.LOGGER.info("[AsyncWarp] Client entrypoint loaded.");
        container.registerExtensionPoint(
                IConfigScreenFactory.class,
                (modContainer, parent) -> new AsyncWarpSettingsScreen(parent)
        );
        modEventBus.addListener(this::onRegisterKeyMappings);
        modEventBus.addListener(this::onClientSetup);
        NeoForge.EVENT_BUS.addListener(this::onClientTickPost);
        NeoForge.EVENT_BUS.addListener(this::onDebugText);
        NeoForge.EVENT_BUS.addListener(this::onRenderGuiLayerPost);
    }
    //?} else {
    /*public static void initForge() {
        AsyncWarpClient client = new AsyncWarpClient();
        AsyncWarpMod.LOGGER.info("[AsyncWarp] Client entrypoint loaded (Forge).");
        ModLoadingContext.get().registerExtensionPoint(
                ConfigScreenHandler.ConfigScreenFactory.class,
                () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new AsyncWarpSettingsScreen(parent))
        );
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        modEventBus.addListener(client::onRegisterKeyMappings);
        modEventBus.addListener(client::onClientSetup);
        MinecraftForge.EVENT_BUS.addListener(client::onClientTickPost);
        MinecraftForge.EVENT_BUS.addListener(client::onDebugText);
        MinecraftForge.EVENT_BUS.addListener(client::onRenderGuiOverlayPost);
    }
    *///?}

    public static String getOpenSettingsKeyLabel() {
        return KEY_OPEN_SETTINGS.getTranslatedKeyMessage().getString();
    }

    public static boolean matchesOpenSettingsKey(int keyCode, int scanCode) {
        return !KEY_OPEN_SETTINGS.isUnbound() && KEY_OPEN_SETTINGS.matches(keyCode, scanCode);
    }

    public static void drainOpenSettingsClicks() {
        while (KEY_OPEN_SETTINGS.consumeClick()) {
            // Drain pending clicks so closing the settings menu never immediately reopens it.
        }
    }

    private void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(KEY_OPEN_SETTINGS);
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gameDirectory != null) {
            AsyncWarpConfig.get().initConfigFile(mc.gameDirectory.toPath());
        }
        if (Boolean.getBoolean("asyncwarp.runStartupProbe") || Boolean.getBoolean("asyncwarp.exitAfterSelfCheck")) {
            AsyncWarpMod.LOGGER.info("[AsyncWarp] Running GL<->Vulkan self-check probe on RenderThread...");
            RenderSystem.recordRenderCall(() -> {
                try {
                    GlVkInteropProbe.ProbeResult result = GlVkInteropProbe.runOnCurrentGlContext(AsyncWarpMod.LOGGER);
                    AsyncWarpMod.LOGGER.info("[AsyncWarp] Self-check summary: {}", result.summary());
                } catch (Throwable t) {
                    AsyncWarpMod.LOGGER.error("[AsyncWarp] GL<->Vulkan self-check failed!", t);
                } finally {
                    if (Boolean.getBoolean("asyncwarp.exitAfterSelfCheck")) {
                        Minecraft.getInstance().stop();
                    }
                }
            });
        }
    }

    //? if neoforge {
    private void onClientTickPost(ClientTickEvent.Post event) {
        handleClientTickPost();
    }
    //?} else {
    /*private void onClientTickPost(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        handleClientTickPost();
    }
    *///?}

    private void handleClientTickPost() {
        Minecraft mc = Minecraft.getInstance();

        // 4Hz JSON config hot-reload
        AsyncWarpConfig.get().pollHotReload();

        // Update 6DoF camera trajectory snapshot at exact end of every client tick (20Hz)
        AsyncWarpController.get().onClientTickPost(mc);

        while (KEY_OPEN_SETTINGS.consumeClick()) {
            if (mc.screen == null) {
                mc.setScreen(new AsyncWarpSettingsScreen(null));
            }
        }
    }

    private void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        //? if <1.21 {
        /*Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.options.renderDebug) {
            return;
        }
        *///?}
        AsyncWarpController.get().appendF3Lines(event.getRight());
    }

    //? if neoforge {
    private void onRenderGuiLayerPost(RenderGuiLayerEvent.Post event) {
        TelemetryHudOverlay.onRenderGuiLayerPost(event);
    }
    //?} else {
    /*private void onRenderGuiOverlayPost(RenderGuiOverlayEvent.Post event) {
        TelemetryHudOverlay.onRenderGuiOverlayPost(event);
    }
    *///?}
}
