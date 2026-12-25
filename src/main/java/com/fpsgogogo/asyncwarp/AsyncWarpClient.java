package com.fpsgogogo.asyncwarp;

import com.fpsgogogo.asyncwarp.probe.GlVkInteropProbe;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;

@Mod(value = AsyncWarpMod.MOD_ID, dist = Dist.CLIENT)
@EventBusSubscriber(modid = AsyncWarpMod.MOD_ID, value = Dist.CLIENT)
public class AsyncWarpClient {
    public AsyncWarpClient(ModContainer container) {
        AsyncWarpMod.LOGGER.info("[AsyncWarp] Client entrypoint loaded.");
    }

    @SubscribeEvent
    static void onClientSetup(FMLClientSetupEvent event) {
        AsyncWarpMod.LOGGER.info("[AsyncWarp] Scheduling GL<->Vulkan zero-copy interop self-check on RenderThread...");
        RenderSystem.recordRenderCall(() -> {
            try {
                GlVkInteropProbe.ProbeResult result = GlVkInteropProbe.runOnCurrentGlContext(AsyncWarpMod.LOGGER);
                AsyncWarpMod.LOGGER.info("[AsyncWarp] Self-check summary: {}", result.summary());
            } catch (Throwable t) {
                AsyncWarpMod.LOGGER.error("[AsyncWarp] GL<->Vulkan self-check failed with exception!", t);
            } finally {
                if (Boolean.getBoolean("asyncwarp.exitAfterSelfCheck")) {
                    AsyncWarpMod.LOGGER.info("[AsyncWarp] asyncwarp.exitAfterSelfCheck=true -> stopping Minecraft cleanly.");
                    Minecraft.getInstance().stop();
                }
            }
        });
    }
}
