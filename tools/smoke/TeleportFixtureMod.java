package dev.ruikoto.gtnhmonitor.smoke;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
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
    private static final int SAND_X = 40;
    private static final int SAND_Y = 110;
    private static final int SAND_Z = 10;
    private EntityPlayerMP probe;
    private ForgeChunkManager.Ticket overworldChunk;
    private ForgeChunkManager.Ticket endChunk;

    @Mod.EventHandler
    public void onStarted(FMLServerStartedEvent event) {
        if (Boolean.getBoolean("gtnhmonitor.smoke.teleport")) {
            ForgeChunkManager.setForcedChunkLoadingCallback(this, (tickets, world) -> {});
            // 首次兼容性握手断开后，等到传送场景开始前也要保留命令布置的机器所在区块。
            overworldChunk = holdChunk(MinecraftServer.func_71276_C().func_71218_a(0), SAND_X >> 4, SAND_Z >> 4);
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
        prepareUnsupportedSand(server.func_71218_a(0));
        prepareEnd();
        FMLLog.info("GTMon Teleport Fixture: enabled online command check after isolated player login");
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player != probe) return;
        MinecraftServer server = MinecraftServer.func_71276_C();
        server.func_71229_d(false);
        if (endChunk != null) ForgeChunkManager.releaseTicket(endChunk);
        endChunk = null;
        if (overworldChunk != null) ForgeChunkManager.releaseTicket(overworldChunk);
        overworldChunk = null;
        probe = null;
        WorldServer world = server.func_71218_a(0);
        if (world.func_147439_a(SAND_X, SAND_Y, SAND_Z) == Blocks.field_150354_m
            && world.func_147439_a(SAND_X, SAND_Y + 1, SAND_Z) == Blocks.field_150354_m
            && world.func_147437_c(SAND_X, SAND_Y - 1, SAND_Z)) {
            FMLLog.info("GTMon Teleport Fixture: unsupported two-block sand column stayed in place");
        }
    }

    /** 直接写入区块存储，避免沙子在发出传送请求前因 onBlockAdded 调度下落。 */
    private void prepareUnsupportedSand(WorldServer world) {
        ExtendedBlockStorage storage = world.func_72964_e(SAND_X >> 4, SAND_Z >> 4)
            .func_76587_i()[SAND_Y >> 4];
        if (storage == null || !world.func_147437_c(SAND_X, SAND_Y - 1, SAND_Z)) {
            throw new IllegalStateException("悬空沙柱的测试区块或底部与预期不符");
        }
        storage.func_150818_a(SAND_X & 15, SAND_Y & 15, SAND_Z & 15, Blocks.field_150354_m);
        storage.func_150818_a(SAND_X & 15, (SAND_Y + 1) & 15, SAND_Z & 15, Blocks.field_150354_m);
    }

    private void prepareEnd() {
        if (DimensionManager.getWorld(1) == null) DimensionManager.initDimension(1);
        WorldServer world = DimensionManager.getWorld(1);
        if (world == null) throw new IllegalStateException("隔离服没有加载末地");
        endChunk = holdChunk(world, 0, 0);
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

    private ForgeChunkManager.Ticket holdChunk(WorldServer world, int x, int z) {
        ForgeChunkManager.Ticket ticket = ForgeChunkManager.requestTicket(this, world, ForgeChunkManager.Type.NORMAL);
        if (ticket == null) throw new IllegalStateException("测试探针无法保留区块");
        world.field_73059_b.func_73158_c(x, z);
        ForgeChunkManager.forceChunk(ticket, new ChunkCoordIntPair(x, z));
        return ticket;
    }
}
