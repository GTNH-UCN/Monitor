package dev.ruikoto.gtnhmonitor.smoke;

import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.ForgeDirection;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import gregtech.api.casing.Casings;
import gregtech.api.enums.Materials;
import gregtech.api.enums.MetaTileEntityIDs;
import gregtech.api.enums.OrePrefixes;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.util.GTOreDictUnificator;
import gregtech.common.tileentities.machines.multi.MTEIndustrialMacerator;

/** 搭建隔离测试结构和供给，由 GT 自身的区块 tick 校验结构、加工和输出。 */
@Mod(
    modid = "gtmonsmokeparallel",
    name = "GTNH Monitor Parallel Recipe Smoke Fixture",
    version = "1",
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*",
    dependencies = "required-after:gtnhmonitor")
public final class ParallelRecipeFixtureMod {

    private static final int X = 8;
    private static final int Y = 64;
    private static final int Z = 0;
    private static final int MAINTENANCE_CONTROL_Z = Z - 4;
    private BaseMetaTileEntity energy;
    private BaseMetaTileEntity output;
    private MTEIndustrialMacerator controller;
    private ItemStack expectedDust;
    private long suppliedEnergy;
    private boolean outputReported;
    private int maintenanceStage;

    @Mod.EventHandler
    public void onStarted(FMLServerStartedEvent event) throws ClassNotFoundException {
        if (Boolean.getBoolean("gtnhmonitor.smoke.multiblock")) {
            Class<?> inputs = Class.forName("dev.ruikoto.gtnhmonitor.gt.LapotronicLaserInputs");
            if (!inputs.isAssignableFrom(Class.forName("kekztech.common.tileentities.MTELapotronicSuperCapacitor"))) {
                throw new IllegalStateException("兰波顿超级电容未加载激光输入仓采集接口");
            }
            FMLCommonHandler.instance().bus().register(this);
        }
    }

    @SubscribeEvent
    public void onTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        WorldServer world = DimensionManager.getWorld(0);
        if (world == null) return;
        if (energy == null) {
            prepareStructure(world);
            return;
        }
        updateMaintenance(world);
        if (outputReported) return;
        int dustCount = 0;
        for (int slot = 0; slot < output.func_70302_i_(); slot++) {
            ItemStack product = output.func_70301_a(slot);
            if (product != null && product.func_77969_a(expectedDust)) dustCount += product.field_77994_a;
        }
        long drawn = suppliedEnergy - energy.getStoredEUuncapped();
        if (dustCount == 2 && drawn > 0) {
            FMLLog.info("GTMon Parallel Fixture: output bus received two dusts and drew %s EU",
                drawn);
            outputReported = true;
            return;
        }
        long voltage = energy.getInputVoltage();
        suppliedEnergy += voltage * energy.injectEnergyUnits(ForgeDirection.NORTH, voltage, 2);
    }

    private void prepareStructure(WorldServer world) {
        BaseMetaTileEntity base = machine(world, X, Y, MetaTileEntityIDs.MacerationStack);
        BaseMetaTileEntity inputBus = machine(world, X - 1, Y, MetaTileEntityIDs.INPUT_BUS_LV);
        BaseMetaTileEntity outputBus = machine(world, X + 1, Y, MetaTileEntityIDs.OUTPUT_BUS_LV);
        BaseMetaTileEntity energyHatch = machine(world, X - 1, Y + 1, MetaTileEntityIDs.ENERGY_HATCH_MV);
        BaseMetaTileEntity maintenance = machine(world, X + 1, Y + 1, MetaTileEntityIDs.MAINTENANCE_HATCH);
        BaseMetaTileEntity muffler = machine(world, X - 1, Y + 5, MetaTileEntityIDs.MUFFLER_HATCH_LV);
        if (base == null || inputBus == null || outputBus == null || energyHatch == null
            || maintenance == null || muffler == null) return;
        if (!(base.getMetaTileEntity() instanceof MTEIndustrialMacerator)) {
            throw new IllegalStateException("工业研磨机 ID 指向错误控制器");
        }
        controller = (MTEIndustrialMacerator) base.getMetaTileEntity();
        for (BaseMetaTileEntity tile : new BaseMetaTileEntity[] {
            base, inputBus, outputBus, energyHatch, maintenance, muffler}) {
            tile.setFrontFacing(ForgeDirection.NORTH);
        }
        Casings casing = Casings.StableTitaniumMachineCasing;
        for (int layer = 0; layer < 6; layer++) {
            for (int depth = 0; depth < 3; depth++) {
                for (int side = -1; side <= 1; side++) {
                    // 中间四层的中心留空，预放置的控制器和舱室保留。
                    if (layer > 0 && layer < 5 && depth == 1 && side == 0) continue;
                    int x = X + side;
                    int y = Y + layer;
                    int z = Z + depth;
                    if (world.func_147438_o(x, y, z) instanceof BaseMetaTileEntity) continue;
                    world.func_147465_d(x, y, z, casing.getBlock(), casing.getBlockMeta(), 3);
                }
            }
        }
        inputBus.func_70299_a(0, new ItemStack(Blocks.field_150377_bs, 2)); // 末地石
        suppliedEnergy = energyHatch.getEUCapacity();
        if (suppliedEnergy <= 0 || !energyHatch.setStoredEU(suppliedEnergy)) {
            throw new IllegalStateException("测试能源仓未能保存初始电量");
        }
        expectedDust = GTOreDictUnificator.get(OrePrefixes.dustImpure, Materials.Endstone, 1);
        if (expectedDust == null) throw new IllegalStateException("缺少原生末地石粉物品");
        output = outputBus;
        energy = energyHatch;
        // 模拟安装后完成首轮维护，后续仍由 GT 验证维修状态和加工条件。
        controller.mWrench = true;
        controller.mScrewdriver = true;
        controller.mSoftMallet = true;
        controller.mHardHammer = true;
        controller.mSolderingTool = true;
        controller.mCrowbar = true;
        base.enableWorking();
        FMLLog.info("GTMon Parallel Fixture: built T1 casing shell and supplied both recipe inputs");
    }

    /** 用隔离世界中的羊毛颜色在测试步骤之间切换实际维护反馈。 */
    private void updateMaintenance(WorldServer world) {
        int stage = world.func_147439_a(X, Y, MAINTENANCE_CONTROL_Z) == Blocks.field_150325_L
            ? world.func_72805_g(X, Y, MAINTENANCE_CONTROL_Z) : 0;
        if (stage == maintenanceStage) return;
        maintenanceStage = stage;
        controller.mWrench = stage == 0;
        controller.mScrewdriver = stage < 2;
    }

    private static BaseMetaTileEntity machine(WorldServer world, int x, int y, MetaTileEntityIDs id) {
        TileEntity tile = world.func_147438_o(x, y, Z);
        if (!(tile instanceof BaseMetaTileEntity)) return null;
        BaseMetaTileEntity machine = (BaseMetaTileEntity) tile;
        return machine.getMetaTileID() == id.ID ? machine : null;
    }
}
