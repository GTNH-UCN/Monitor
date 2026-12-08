package dev.ruikoto.gtnhmonitor.smoke;

import java.util.Arrays;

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

    private boolean ownedChecked;
    private boolean ownerlessChecked;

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
        if (world == null) return;
        if (!ownedChecked) ownedChecked = runSteamTick(world, 2, true);
        if (!ownerlessChecked) ownerlessChecked = runSteamTick(world, 3, false);
        if (ownedChecked && ownerlessChecked) FMLCommonHandler.instance().bus().unregister(this);
    }

    private static boolean runSteamTick(WorldServer world, int x, boolean hasOwner) {
        // 使用 SRG 名称，直接与已重映射的专用服务端运行环境链接。
        if (!world.func_72899_e(x, 64, 0)) return false;
        TileEntity tile = world.func_147438_o(x, 64, 0);
        if (!(tile instanceof BaseMetaTileEntity)) return false;
        BaseMetaTileEntity base = (BaseMetaTileEntity) tile;
        if (base.getMetaTileID() != 31041) return false;

        if (!(base.getMetaTileEntity() instanceof MTESteamMultiBlockBase)) {
            FMLLog.severe("GTMon Steam Fixture: wrong GregTech controller class");
            return true;
        }
        if ((base.getOwnerUuid() != null) != hasOwner) {
            FMLLog.severe("GTMon Steam Fixture: unexpected controller owner UUID at x=%s", x);
            return true;
        }
        MTESteamMultiBlockBase<?> controller = (MTESteamMultiBlockBase<?>) base.getMetaTileEntity();
        if (controller.getTotalSteamStored() != 0) {
            FMLLog.severe("GTMon Steam Fixture: fixture supply is not empty");
            return true;
        }

        base.enableWorking();
        controller.lEUt = -8;
        try {
            boolean continued = controller.onRunningTick(null);
            if (hasOwner && !continued && stoppedForPowerLoss(base)) {
                FMLLog.info("GTMon Steam Fixture: GT running tick recorded POWER_LOSS from an empty steam supply");
            } else {
                FMLLog.severe("GTMon Steam Fixture: unexpected completion of the steam tick at x=%s", x);
            }
        } catch (NullPointerException failure) {
            // 缺属主时 GT 的原生队伍通知会抛错，只拦截该测试明确要复现的例外。
            if (hasOwner || !Arrays.stream(failure.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals("gregtech.common.data.GTPowerfailTracker")
                    && frame.getMethodName().equals("getMachineOwner"))) {
                throw failure;
            }
            if (stoppedForPowerLoss(base)) {
                FMLLog.info("GTMon Steam Fixture: GT set POWER_LOSS before its ownerless notification failed");
            } else {
                FMLLog.severe("GTMon Steam Fixture: ownerless controller failed before GT set POWER_LOSS");
            }
        }
        return true;
    }

    private static boolean stoppedForPowerLoss(BaseMetaTileEntity base) {
        return base.wasShutdown() && !base.isAllowedToWork()
            && base.getLastShutDownReason() == ShutDownReasonRegistry.POWER_LOSS;
    }
}
