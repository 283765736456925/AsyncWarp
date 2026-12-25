package com.fpsgogogo.asyncwarp;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

@Mod(AsyncWarpMod.MOD_ID)
public class AsyncWarpMod {
    public static final String MOD_ID = "asyncwarp";
    public static final Logger LOGGER = LogUtils.getLogger();

    public AsyncWarpMod() {
        LOGGER.info("[AsyncWarp] Mod initialized (NeoForge 1.21.1).");
    }
}
