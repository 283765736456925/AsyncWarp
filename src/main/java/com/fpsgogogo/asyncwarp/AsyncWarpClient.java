package com.fpsgogogo.asyncwarp;

import com.fpsgogogo.asyncwarp.config.AsyncWarpConfig;
import com.fpsgogogo.asyncwarp.core.AsyncWarpController;
import com.fpsgogogo.asyncwarp.probe.GlVkInteropProbe;
import com.fpsgogogo.asyncwarp.ui.F3TelemetryOverlay;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

@Mod(value = AsyncWarpMod.MOD_ID, dist = Dist.CLIENT)
public class AsyncWarpClient {
    private static final String KEY_CATEGORY = "key.categories.asyncwarp";

    private static final KeyMapping KEY_CYCLE_MODE = new KeyMapping(
            "key.asyncwarp.mode", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F6, KEY_CATEGORY);
    private static final KeyMapping KEY_CYCLE_OVERSCAN = new KeyMapping(
            "key.asyncwarp.overscan", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F7, KEY_CATEGORY);
    private static final KeyMapping KEY_TOGGLE_WARP = new KeyMapping(
            "key.asyncwarp.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, KEY_CATEGORY);
    private static final KeyMapping KEY_CYCLE_WORLD_CAP = new KeyMapping(
            "key.asyncwarp.world_cap", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F9, KEY_CATEGORY);
    private static final KeyMapping KEY_CYCLE_WARP_PACING = new KeyMapping(
            "key.asyncwarp.warp_pacing", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F10, KEY_CATEGORY);

    public AsyncWarpClient(IEventBus modEventBus, ModContainer container) {
        AsyncWarpMod.LOGGER.info("[AsyncWarp] Client entrypoint loaded.");
        modEventBus.addListener(this::onRegisterKeyMappings);
        modEventBus.addListener(this::onClientSetup);
        NeoForge.EVENT_BUS.addListener(this::onClientTickPost);
        NeoForge.EVENT_BUS.addListener(this::onDebugText);
        NeoForge.EVENT_BUS.addListener(this::onRenderGuiLayerPost);
    }

    private void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(KEY_CYCLE_MODE);
        event.register(KEY_CYCLE_OVERSCAN);
        event.register(KEY_TOGGLE_WARP);
        event.register(KEY_CYCLE_WORLD_CAP);
        event.register(KEY_CYCLE_WARP_PACING);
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

    private void onClientTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        AsyncWarpConfig cfg = AsyncWarpConfig.get();

        // 4Hz JSON config hot-reload
        cfg.pollHotReload();

        // Update 6DoF camera trajectory snapshot at exact end of every client tick (20Hz)
        AsyncWarpController.get().onClientTickPost(mc);

        while (KEY_CYCLE_MODE.consumeClick()) {
            AsyncWarpConfig.ReprojectionMode mode = cfg.cycleReprojectionMode();
            String label = switch (mode) {
                case DOF_6 -> "6DoF (Rotation + Depth Parallax + Hole Fill)";
                case DOF_3 -> "3DoF (Rotation Only)";
                case OFF_PASSTHROUGH -> "1:1 Passthrough (No Warp)";
            };
            showStatus(mc, "Mode: " + label);
        }
        while (KEY_CYCLE_OVERSCAN.consumeClick()) {
            int pct = cfg.cycleOverscanPercent();
            showStatus(mc, "Overscan: " + (pct > 0 ? ("+" + pct + "%") : "OFF (0%)"));
        }
        while (KEY_TOGGLE_WARP.consumeClick()) {
            boolean on = cfg.toggleEnabled();
            String modeTag = switch (cfg.getReprojectionMode()) {
                case DOF_6 -> "6DoF";
                case DOF_3 -> "3DoF";
                case OFF_PASSTHROUGH -> "Passthrough";
            };
            showStatus(mc, "AsyncWarp: " + (on ? ("ON (" + modeTag + ")") : "OFF (Vanilla GL)"));
        }
        while (KEY_CYCLE_WORLD_CAP.consumeClick()) {
            int cap = cfg.cycleArtificialWorldFpsCap();
            showStatus(mc, "Test World Cap: " + (cap > 0 ? cap + " FPS (20Hz Ticks Active)" : "OFF"));
        }
        while (KEY_CYCLE_WARP_PACING.consumeClick()) {
            int next = cfg.cycleTargetWarpFps();
            String label = switch (next) {
                case AsyncWarpConfig.TARGET_FPS_AUTO_MONITOR -> "Auto Monitor Hz (MAILBOX)";
                case AsyncWarpConfig.TARGET_FPS_1TO1_SYNC -> "1:1 Low-Latency (World-Synced)";
                case AsyncWarpConfig.TARGET_FPS_FIFO_VSYNC -> "Strict VSync (FIFO + PresentWait)";
                default -> next + " FPS (MAILBOX)";
            };
            showStatus(mc, "Warp Pacing: " + label);
        }
    }

    private void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        AsyncWarpController.get().appendF3Lines(event.getRight());
    }

    private void onRenderGuiLayerPost(RenderGuiLayerEvent.Post event) {
        F3TelemetryOverlay.onRenderGuiLayerPost(event);
    }

    private static void showStatus(Minecraft mc, String msg) {
        AsyncWarpMod.LOGGER.info("[AsyncWarp] {}", msg);
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("§b[AsyncWarp] §f" + msg), true);
        }
    }
}
