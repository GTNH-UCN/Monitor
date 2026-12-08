package dev.ruikoto.gtnhmonitor.smoke;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.util.shutdown.ShutDownReasonRegistry;
import gtPlusPlus.xmod.gregtech.api.metatileentity.implementations.base.MTESteamMultiBlockBase;

/** 只供本地隔离冒烟使用。调用真实 GT 蒸汽运行分支，结构检查另行验证。 */
@Mod(
    modid = "gtmonsmokesteam",
    name = "GTNH Monitor Steam Smoke Fixture",
    version = "1",
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*",
    dependencies = "required-after:gtnhmonitor")
public final class SteamFixtureMod {

    @Mod.EventHandler
    public void onStarted(FMLServerStartedEvent event) {
        if (Boolean.getBoolean("gtnhmonitor.smoke.steam")) {
            FMLCommonHandler.instance().bus().register(this);
        }
    }

    @SubscribeEvent
    public void invokeRealSteamTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        WorldServer world = DimensionManager.getWorld(0);
        // 使用 SRG 名称，直接与已重映射的专用服务端运行环境链接。
        if (world == null || !world.func_72899_e(2, 64, 0)) return;
        TileEntity tile = world.func_147438_o(2, 64, 0);
        if (!(tile instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity base = (BaseMetaTileEntity) tile;
        if (base.getMetaTileID() != 31041) return;

        FMLCommonHandler.instance().bus().unregister(this);
        if (!(base.getMetaTileEntity() instanceof MTESteamMultiBlockBase)) {
            FMLLog.severe("GTMon Steam Fixture: wrong GregTech controller class");
            return;
        }
        MTESteamMultiBlockBase<?> controller = (MTESteamMultiBlockBase<?>) base.getMetaTileEntity();
        if (controller.getTotalSteamStored() != 0) {
            FMLLog.severe("GTMon Steam Fixture: fixture supply is not empty");
            return;
        }
        controller.lEUt = -8;
        boolean continued = controller.onRunningTick(null);
        if (continued || base.getLastShutDownReason() != ShutDownReasonRegistry.POWER_LOSS) {
            FMLLog.severe("GTMon Steam Fixture: empty steam supply did not stop the GT running tick");
            return;
        }
        FMLLog.info("GTMon Steam Fixture: GT running tick recorded POWER_LOSS from an empty steam supply");
    }
}
