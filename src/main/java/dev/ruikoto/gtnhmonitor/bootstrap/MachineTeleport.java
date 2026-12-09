package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.block.Block;
import net.minecraft.block.BlockFalling;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.network.play.server.S07PacketRespawn;
import net.minecraft.network.play.server.S1DPacketEntityEffect;
import net.minecraft.network.play.server.S1FPacketSetExperience;
import net.minecraft.potion.PotionEffect;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.ServerConfigurationManager;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import cpw.mods.fml.common.FMLCommonHandler;
import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.gt.TrackedMachineIdentity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;

/** 网页只入队。游戏线程重新检查身份、机器和落点，再执行实际传送。 */
final class MachineTeleport {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private static final int SEARCH_RADIUS = 8;
    private static final List<int[]> OFFSETS = offsets();
    private final MinecraftServer server;
    private final ArrayBlockingQueue<Request> pending = new ArrayBlockingQueue<>(32);
    private boolean closed;

    MachineTeleport(MinecraftServer server) {
        this.server = server;
    }

    synchronized CompletableFuture<Landing> enqueue(DashboardAuth.Principal player, UUID id) {
        Request request = new Request(player, id);
        if (closed || !pending.offer(request)) {
            request.result.completeExceptionally(unavailable());
        }
        return request.result;
    }

    void tick(MonitorRuntime runtime) {
        Request request = pending.poll();
        if (request == null || request.result.isDone()) return;
        try {
            DashboardAuth.Principal principal = request.player;
            BooleanSupplier authorized = () -> !request.result.isDone() && runtime.auth().isSessionActive(principal);
            checkSession(authorized);
            EntityPlayerMP player = null;
            if (server.isServerInOnlineMode()) {
                for (EntityPlayerMP online : server.getConfigurationManager().playerEntityList) {
                    if (online.getUniqueID().equals(principal.playerId)) {
                        player = online;
                        break;
                    }
                }
            }
            if (player == null) throw new Rejected(409, "player_offline", "请用已绑定的 Minecraft 账号进入服务器");
            Landing landing = travel(player, runtime.live().get(request.id), authorized);
            record(runtime, principal.accountId, principal.username, request.id);
            request.result.complete(landing);
        } catch (RuntimeException ex) {
            request.result.completeExceptionally(ex);
        }
    }

    synchronized void close() {
        closed = true;
        Request request;
        while ((request = pending.poll()) != null) {
            request.result.completeExceptionally(unavailable());
        }
    }

    void command(EntityPlayerMP player, MonitorRuntime runtime, UUID machine) {
        travel(player, runtime.live().get(machine), () -> true);
        record(runtime, player.getUniqueID(), null, machine);
    }

    private static void record(MonitorRuntime runtime, UUID actor, String actorName, UUID machine) {
        long now = System.currentTimeMillis();
        runtime.write(sql -> ActivityLog.record(sql, actor, actorName, now, "personal", "teleport_machine",
            machine.toString(), "done")).whenComplete((id, error) -> {
                if (error != null) LOG.warn("无法记录已完成的机器传送：{}", machine, error);
            });
    }

    private Landing travel(EntityPlayerMP player, MachineSnapshot machine, BooleanSupplier authorized) {
        if (player.playerNetServerHandler == null) {
            throw new Rejected(409, "player_offline", "请用已绑定的 Minecraft 账号进入服务器");
        }
        if (!player.isEntityAlive() || player.isPlayerSleeping() || player.playerConqueredTheEnd) {
            throw new Rejected(409, "player_unavailable", "请先在游戏中复活或起床，再使用传送");
        }
        if (machine == null || machine.availability == MachineSnapshot.Availability.REMOVED) {
            throw new Rejected(404, "machine_not_found", "该机器已不存在或尚未发现");
        }

        WorldServer world = DimensionManager.getWorld(machine.dimension);
        if (world == null || !world.blockExists(machine.x, machine.y, machine.z)) {
            throw new Rejected(409, "machine_unavailable", "机器所在维度或区块尚未加载");
        }
        TileEntity tile = world.getTileEntity(machine.x, machine.y, machine.z);
        if (!(tile instanceof TrackedMachineIdentity) || tile.isInvalid()
            || !machine.machineId.equals(((TrackedMachineIdentity) tile).gtnhmonitor$getId())) {
            throw new Rejected(404, "machine_not_found", "该位置已没有这台机器");
        }

        Landing landing = find(world, machine, player);
        if (landing == null) {
            throw new Rejected(409, "no_safe_landing", "机器附近没有可安全站立的落点");
        }
        checkSession(authorized);
        place(player, world, landing);
        return landing;
    }

    /**
     * 使用原版碰撞体寻找落点。先找贴近机器的实物顶面，再检查玩家完整的站立空间。
     * 相邻碰撞查询留在已加载区块中，搜索本身不会生成区块。
     */
    private static Landing find(WorldServer world, MachineSnapshot machine, EntityPlayerMP player) {
        double half = player.width / 2.0;
        double height = Math.max(1.8, player.height);
        int maxHeight = world.getHeight();
        List<AxisAlignedBB> supports = new ArrayList<>(4);
        for (int[] offset : OFFSETS) {
            int x = machine.x + offset[0];
            int y = machine.y + offset[1];
            int z = machine.z + offset[2];
            if (y < 0 || y + height >= maxHeight || !world.checkChunksExist(x - 1, y, z - 1, x + 1, y, z + 1)) {
                continue;
            }
            Block block = world.getBlock(x, y, z);
            if (hazard(world, block, x, y, z)) continue;
            double centerX = x + 0.5;
            double centerZ = z + 0.5;
            double minX = centerX - half;
            double maxX = centerX + half;
            double minZ = centerZ - half;
            double maxZ = centerZ + half;
            supports.clear();
            block.addCollisionBoxesToList(world, x, y, z,
                AxisAlignedBB.getBoundingBox(minX, y, minZ, maxX, y + 2.0, maxZ), supports, player);

            for (AxisAlignedBB support : supports) {
                double feet = support.maxY;
                double overlapX = Math.min(maxX, support.maxX) - Math.max(minX, support.minX);
                double overlapZ = Math.min(maxZ, support.maxZ) - Math.max(minZ, support.minZ);
                if (overlapX <= 0 || overlapZ <= 0 || overlapX * overlapZ < half * half
                    || feet <= y || feet + height > maxHeight) continue;
                AxisAlignedBB body = AxisAlignedBB.getBoundingBox(minX, feet, minZ, maxX, feet + height, maxZ);
                if (clear(world, body, player) && stableSupport(world, block, x, y, z)) {
                    return new Landing(machine.dimension, centerX, feet, centerZ);
                }
            }
        }
        return null;
    }

    /** 连续的沙砾或沙块会从底层开始下落，检查到稳定底座为止。 */
    private static boolean stableSupport(WorldServer world, Block block, int x, int y, int z) {
        while (block instanceof BlockFalling) {
            if (y == 0 || BlockFalling.func_149831_e(world, x, y - 1, z)) return false;
            block = world.getBlock(x, --y, z);
        }
        return true;
    }

    private static boolean clear(WorldServer world, AxisAlignedBB body, EntityPlayerMP player) {
        int minX = MathHelper.floor_double(body.minX);
        int maxX = MathHelper.floor_double(body.maxX);
        int minZ = MathHelper.floor_double(body.minZ);
        int maxZ = MathHelper.floor_double(body.maxZ);
        int minY = MathHelper.floor_double(body.minY);
        int maxY = MathHelper.floor_double(Math.nextDown(body.maxY));
        if (!world.checkChunksExist(minX - 1, minY, minZ - 1, maxX + 1, maxY, maxZ + 1)) return false;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    if (hazard(world, world.getBlock(x, y, z), x, y, z)) return false;
                }
            }
        }
        return world.getCollidingBoundingBoxes(player, body).isEmpty() && world.checkNoEntityCollision(body, player);
    }

    private static boolean hazard(WorldServer world, Block block, int x, int y, int z) {
        return block.getMaterial().isLiquid() || block.isBurning(world, x, y, z) || block == Blocks.cactus
            || block == Blocks.fire || block == Blocks.web || block == Blocks.portal || block == Blocks.end_portal;
    }

    private void place(EntityPlayerMP player, WorldServer destination, Landing landing) {
        if (player.ridingEntity != null) player.mountEntity(null);
        player.motionX = 0;
        player.motionY = 0;
        player.motionZ = 0;
        player.fallDistance = 0;
        if (player.getServerForPlayer() == destination) {
            player.playerNetServerHandler.setPlayerLocation(landing.x, landing.y, landing.z,
                player.rotationYaw, player.rotationPitch);
            return;
        }

        // 原版的跨维度传送以传送门为目标，离开末地时还会跳过自定义 Teleporter 的落点放置。
        // 这里直接在已核对的坐标生成玩家，再复用原版玩家管理器同步区块、物品栏和维度事件。
        ServerConfigurationManager players = server.getConfigurationManager();
        WorldServer source = player.getServerForPlayer();
        int previousDimension = player.dimension;
        player.dimension = landing.dimension;
        player.playerNetServerHandler.sendPacket(new S07PacketRespawn(landing.dimension, destination.difficultySetting,
            destination.getWorldInfo().getTerrainType(), player.theItemInWorldManager.getGameType()));
        source.removePlayerEntityDangerously(player);
        player.isDead = false;
        player.setWorld(destination);
        player.setPositionAndRotation(landing.x, landing.y, landing.z, player.rotationYaw, player.rotationPitch);
        destination.spawnEntityInWorld(player);
        destination.updateEntityWithOptionalForce(player, false);
        players.func_72375_a(player, source);
        player.playerNetServerHandler.setPlayerLocation(landing.x, landing.y, landing.z,
            player.rotationYaw, player.rotationPitch);
        player.theItemInWorldManager.setWorld(destination);
        players.updateTimeAndWeatherForPlayer(player, destination);
        players.syncPlayerInventory(player);
        for (Object effect : player.getActivePotionEffects()) {
            player.playerNetServerHandler.sendPacket(new S1DPacketEntityEffect(player.getEntityId(), (PotionEffect) effect));
        }
        player.playerNetServerHandler.sendPacket(new S1FPacketSetExperience(player.experience, player.experienceTotal,
            player.experienceLevel));
        FMLCommonHandler.instance().firePlayerChangedDimensionEvent(player, previousDimension, landing.dimension);
    }

    private static List<int[]> offsets() {
        List<int[]> offsets = new ArrayList<>();
        for (int x = -SEARCH_RADIUS; x <= SEARCH_RADIUS; x++) {
            for (int z = -SEARCH_RADIUS; z <= SEARCH_RADIUS; z++) {
                if (x == 0 && z == 0 || x * x + z * z > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                for (int y = -5; y <= 3; y++) {
                    int height = y + 1;
                    offsets.add(new int[] {x, y, z, x * x + height * height + z * z});
                }
            }
        }
        offsets.sort(Comparator.comparingInt(offset -> offset[3]));
        return Collections.unmodifiableList(offsets);
    }

    private static void checkSession(BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) throw new Rejected(401, "login_required", "会话已失效，请重新登录");
    }

    static Rejected unavailable() {
        return new Rejected(503, "teleport_unavailable", "游戏传送暂不可用，请稍后重试");
    }

    static final class Landing {
        final int dimension;
        final double x;
        final double y;
        final double z;

        Landing(int dimension, double x, double y, double z) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    static final class Rejected extends IllegalArgumentException {
        final int status;
        final String code;

        Rejected(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private static final class Request {
        final DashboardAuth.Principal player;
        final UUID id;
        final CompletableFuture<Landing> result = new CompletableFuture<>();

        Request(DashboardAuth.Principal player, UUID id) {
            this.player = player;
            this.id = id;
        }
    }
}
