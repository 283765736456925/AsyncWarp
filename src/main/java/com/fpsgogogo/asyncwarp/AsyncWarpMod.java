package com.fpsgogogo.asyncwarp;

import com.mojang.logging.LogUtils;
//? if neoforge {
import net.neoforged.fml.common.Mod;
//?} else {
/*import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
*///?}
import org.slf4j.Logger;

@Mod(AsyncWarpMod.MOD_ID)
public class AsyncWarpMod {
    public static final String MOD_ID = "asyncwarp";
    public static final Logger LOGGER = LogUtils.getLogger();

    public AsyncWarpMod() {
        //? if neoforge {
        LOGGER.info("[AsyncWarp] Mod initialized (NeoForge).");
        //?} else {
        /*LOGGER.info("[AsyncWarp] Mod initialized (Forge).");
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> AsyncWarpClient::initForge);
        *///?}
    }
}
