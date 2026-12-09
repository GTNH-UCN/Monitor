package dev.ruikoto.gtnhmonitor.smoke;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.ForgeChunkManager;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import cpw.mods.fml.common.registry.GameRegistry;

/** 仅隔离服使用。让 FML 探针离线握手后以真实服务端玩家执行绑定和传送。 */
@Mod(
    modid = "gtmonsmoketeleport",
    name = "GTNH Monitor Teleport Smoke Fixture",
    version = "1",
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*",
    dependencies = "required-after:gtnhmonitor")
public final class TeleportFixtureMod {

    private static final String USERNAME = "GtMonTpSmoke";
    private EntityPlayerMP probe;
    private ForgeChunkManager.Ticket endChunk;

    @Mod.EventHandler
    public void onStarted(FMLServerStartedEvent event) {
        if (Boolean.getBoolean("gtnhmonitor.smoke.teleport")) {
            ForgeChunkManager.setForcedChunkLoadingCallback(this, (tickets, world) -> {});
            FMLCommonHandler.instance().bus().register(this);
        }
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP) || !USERNAME.equals(event.player.func_70005_c_())) return;
        MinecraftServer server = MinecraftServer.func_71276_C();
        if (server.func_71266_T()) throw new IllegalStateException("测试玩家进入前应使用离线握手");
        probe = (EntityPlayerMP) event.player;
        server.func_71229_d(true);
        prepareEnd();
        FMLLog.info("GTMon Teleport Fixture: enabled online command check after isolated player login");
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player != probe) return;
        MinecraftServer.func_71276_C().func_71229_d(false);
        if (endChunk != null) ForgeChunkManager.releaseTicket(endChunk);
        endChunk = null;
        probe = null;
    }

    private void prepareEnd() {
        if (DimensionManager.getWorld(1) == null) DimensionManager.initDimension(1);
        WorldServer world = DimensionManager.getWorld(1);
        if (world == null) throw new IllegalStateException("隔离服没有加载末地");
        endChunk = ForgeChunkManager.requestTicket(this, world, ForgeChunkManager.Type.NORMAL);
        if (endChunk == null) throw new IllegalStateException("测试探针无法保留末地区块");
        world.field_73059_b.func_73158_c(0, 0);
        ForgeChunkManager.forceChunk(endChunk, new ChunkCoordIntPair(0, 0));
        Block machines = GameRegistry.findBlock("gregtech", "gt.blockmachines");
        if (machines == null || !world.func_147465_d(8, 220, 8, machines, 0, 3)) {
            throw new IllegalStateException("无法在末地放置传送测试机器");
        }
        TileEntity tile = world.func_147438_o(8, 220, 8);
        if (tile == null) throw new IllegalStateException("末地测试机器没有方块实体");
        NBTTagCompound nbt = new NBTTagCompound();
        tile.func_145841_b(nbt);
        nbt.func_74777_a("mID", (short) 301);
        nbt.func_74757_a("mWorks", false);
        tile.func_145839_a(nbt);
        world.func_147465_d(10, 219, 8, Blocks.field_150348_b, 0, 3);
    }
}
