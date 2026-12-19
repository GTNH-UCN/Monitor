package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.block.Block;
import net.minecraft.block.BlockDoor;
import net.minecraft.block.BlockFalling;
import net.minecraft.block.BlockFenceGate;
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
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.ForgeDirection;

import cpw.mods.fml.common.FMLCommonHandler;
import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.gt.TrackedMachineIdentity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;

/** 网页只入队。游戏线程重新检查身份、机器和落点，再执行实际传送。 */
final class MachineTeleport {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private static final int SEARCH_RADIUS = 8;
    private static final int WALKABLE_BFS_RADIUS = 5;
    private static final int WALKABLE_BFS_VERTICAL = 3;
    private static final int WALKABLE_BFS_LIMIT = 24;
    private static final int WALKABLE_OPEN_CELLS = 10;
    private static final int WALKABLE_OPEN_REACH = 4;
    private static final int[][] CARDINALS = { {1, 0}, {-1, 0}, {0, 1}, {0, -1} };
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
            MachineSnapshot target = resolve(runtime, request.id);
            Landing landing = travel(player, target, authorized);
            record(runtime, principal.accountId, principal.username, target.machineId);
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
        MachineSnapshot target = resolve(runtime, machine);
        travel(player, target, () -> true);
        record(runtime, player.getUniqueID(), null, target.machineId);
    }

    /** 旧通知和已排队的网页请求均在执行传送时解析，独立归档不允许跳转到同坐标的新机。 */
    static MachineSnapshot resolve(MonitorRuntime runtime, UUID requested) {
        MachineSnapshot machine = runtime.live().get(runtime.currentId(requested));
        if (machine == null || machine.availability == MachineSnapshot.Availability.REMOVED) {
            throw new Rejected(404, "machine_not_found", "该机器已不存在或尚未发现");
        }
        return machine;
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
        WorldServer world = DimensionManager.getWorld(machine.dimension);
        if (world == null || !world.blockExists(machine.x, machine.y, machine.z)) {
            throw new Rejected(409, "machine_unavailable", "机器所在维度或区块尚未加载");
        }
        TileEntity tile = world.getTileEntity(machine.x, machine.y, machine.z);
        if (!(tile instanceof TrackedMachineIdentity) || tile.isInvalid()
            || !machine.machineId.equals(((TrackedMachineIdentity) tile).gtnhmonitor$getId())) {
            throw new Rejected(404, "machine_not_found", "该位置已没有这台机器");
        }

        Landing landing = find(world, machine, tile, player);
        if (landing == null) {
            throw new Rejected(409, "no_safe_landing", "机器附近没有可安全站立的落点");
        }
        checkSession(authorized);
        place(player, world, landing);
        return landing;
    }

    /**
     * 严格寻找安全落点：要求脚下为完整平整支撑、站立两格无方块实体与任何碰撞体、
     * 且通过有界连通性校验排除多方块中空腔体；优先落在机器正面通道与普通地面上。
     * 所有查询均留在已加载区块中，搜索本身不会触发新区块生成。
     */
    private static Landing find(WorldServer world, MachineSnapshot machine, TileEntity tile, EntityPlayerMP player) {
        int frontX = 0;
        int frontZ = 0;
        if (tile instanceof IGregTechTileEntity) {
            ForgeDirection front = ((IGregTechTileEntity) tile).getFrontFacing();
            if (front != null) {
                frontX = front.offsetX;
                frontZ = front.offsetZ;
            }
        }
        return findLanding(new McWorldProbe(world, player), machine.dimension, machine.x, machine.y, machine.z,
            frontX, frontZ);
    }

    /** 供真实世界探针与单元测试共用的落点搜索与评分算法。 */
    static Landing findLanding(WorldProbe probe, int dimension, int mx, int my, int mz, int frontX, int frontZ) {
        int maxHeight = probe.maxHeight();
        int bestScore = Integer.MAX_VALUE;
        int bestX = 0;
        double bestFeetY = 0;
        int bestZ = 0;
        boolean found = false;

        for (int[] offset : OFFSETS) {
            int distSq = offset[3];
            // 任何候选的最小理论得分都不低于 distSq * 3；已找到更优落点时可提前剪枝。
            if (found && distSq * 3 >= bestScore) break;

            int dx = offset[0];
            int supportY = my + offset[1];
            int dz = offset[2];
            int x = mx + dx;
            int feetY = supportY + 1;
            int z = mz + dz;
            if (supportY < 0 || feetY + 1 >= maxHeight) continue;
            if (!probe.chunksLoaded(x - 1, supportY, z - 1, x + 1, feetY + 1, z + 1)) continue;

            SupportInfo support = probe.supportInfo(x, supportY, z);
            if (support.kind == SupportKind.NONE) continue;

            int score = scoreCandidate(support.kind, dx, feetY - my, dz, distSq, frontX, frontZ);
            if (found && score >= bestScore) continue;

            if (!probe.isPassableCell(x, feetY, z) || !probe.isPassableCell(x, feetY + 1, z)) continue;
            if (!probe.hasClearPlayerBox(x, support.topY, z)) continue;
            if (!isOpenWalkableArea(probe, x, feetY, z)) continue;

            found = true;
            bestScore = score;
            bestX = x;
            bestFeetY = support.topY;
            bestZ = z;
        }
        if (!found) return null;

        double landingX = bestX + 0.5;
        double landingY = bestFeetY;
        double landingZ = bestZ + 0.5;
        return new Landing(dimension, landingX, landingY, landingZ,
            facingYaw(landingX, landingZ, mx + 0.5, mz + 0.5),
            facingPitch(landingX, landingY, landingZ, mx + 0.5, my + 0.5, mz + 0.5));
    }

    static int scoreCandidate(SupportKind support, int dx, int dy, int dz, int distSq, int frontX, int frontZ) {
        int supportPenalty = support == SupportKind.SOLID_FLOOR ? 0 : 120;
        int verticalPenalty = Math.abs(dy) * 6;
        int facingPenalty = 0;
        if (frontX != 0 || frontZ != 0) {
            int dot = dx * frontX + dz * frontZ;
            int perp = Math.abs(dx * frontZ - dz * frontX);
            if (dot > 0 && perp == 0) facingPenalty = 0;
            else if (dot > 0 && perp <= 1) facingPenalty = 2;
            else if (dot > 0) facingPenalty = 5;
            else if (dot == 0) facingPenalty = 9;
            else facingPenalty = 16;
        }
        return supportPenalty + facingPenalty + verticalPenalty + distSq * 3;
    }

    static float facingYaw(double fromX, double fromZ, double toX, double toZ) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        if (dx * dx + dz * dz < 1e-8) return 0f;
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    static float facingPitch(double fromX, double fromFeetY, double fromZ, double toX, double toY, double toZ) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        double horiz = Math.hypot(dx, dz);
        if (horiz < 1e-4) return 0f;
        double dy = toY - (fromFeetY + 1.62);
        double pitch = Math.toDegrees(-Math.atan2(dy, horiz));
        return (float) Math.max(-35.0, Math.min(35.0, pitch));
    }

    /**
     * 有界连通性检测：排除 1x2 / 3x3 多方块中空腔体与封闭井筒，同时放行露天平台与室内正常通道。
     */
    static boolean isOpenWalkableArea(WorldProbe probe, int startX, int startFeetY, int startZ) {
        Queue<int[]> queue = new ArrayDeque<>(WALKABLE_BFS_LIMIT);
        Set<Long> visited = new HashSet<>(WALKABLE_BFS_LIMIT * 2);
        queue.add(new int[] {startX, startFeetY, startZ});
        visited.add(packOffset(0, 0, 0));

        int maxHeight = probe.maxHeight();
        int visitedCount = 0;
        while (!queue.isEmpty() && visitedCount < WALKABLE_BFS_LIMIT) {
            int[] cur = queue.poll();
            int cx = cur[0];
            int cy = cur[1];
            int cz = cur[2];
            visitedCount++;

            int reach = Math.max(Math.abs(cx - startX), Math.abs(cz - startZ));
            if (visitedCount >= WALKABLE_OPEN_CELLS || reach >= WALKABLE_OPEN_REACH) return true;

            // 仅在头顶无实体/玻璃顶盖且至少两个水平方向向外连续 3 格无遮挡时，按露天开阔平台放行
            // （兼容末地孤立石块平台，严格拒绝露天或硼硅玻璃顶的 1x1 / 2x2 / 3x3 多方块中空腔体）。
            if (probe.hasClearSkyAbove(cx, cy + 1, cz) && openSkyRunDirections(probe, cx, cy, cz) >= 2) return true;

            for (int[] dir : CARDINALS) {
                int nx = cx + dir[0];
                int nz = cz + dir[1];
                if (Math.abs(nx - startX) > WALKABLE_BFS_RADIUS || Math.abs(nz - startZ) > WALKABLE_BFS_RADIUS) {
                    continue;
                }
                for (int stepY = 0; stepY <= 2; stepY++) {
                    int dy = stepY == 0 ? 0 : (stepY == 1 ? 1 : -1);
                    int ny = cy + dy;
                    if (Math.abs(ny - startFeetY) > WALKABLE_BFS_VERTICAL || ny < 1 || ny + 1 >= maxHeight) continue;
                    long key = packOffset(nx - startX, ny - startFeetY, nz - startZ);
                    if (visited.contains(key)) continue;
                    if (dy == 1 && (cy + 2 >= maxHeight || !probe.isTraversableCell(cx, cy + 2, cz))) continue;
                    if (dy == -1 && (!probe.chunksLoaded(nx, cy, nz, nx, cy + 1, nz)
                        || !probe.isTraversableCell(nx, cy + 1, nz))) continue;
                    if (!probe.chunksLoaded(nx, ny - 1, nz, nx, ny + 1, nz)) continue;
                    if (probe.supportInfo(nx, ny - 1, nz).kind == SupportKind.NONE) continue;
                    if (!probe.isTraversableCell(nx, ny, nz) || !probe.isTraversableCell(nx, ny + 1, nz)) continue;
                    visited.add(key);
                    queue.add(new int[] {nx, ny, nz});
                    break;
                }
            }
        }
        return false;
    }

    private static int openSkyRunDirections(WorldProbe probe, int x, int feetY, int z) {
        int clearDirs = 0;
        for (int[] dir : CARDINALS) {
            boolean openRun = true;
            for (int step = 1; step <= 3; step++) {
                int nx = x + dir[0] * step;
                int nz = z + dir[1] * step;
                if (!probe.chunksLoaded(nx, feetY, nz, nx, feetY + 1, nz)
                    || !probe.isPassableCell(nx, feetY, nz) || !probe.isPassableCell(nx, feetY + 1, nz)) {
                    openRun = false;
                    break;
                }
            }
            if (openRun) clearDirs++;
        }
        return clearDirs;
    }

    private static long packOffset(int dx, int dy, int dz) {
        return ((long) (dx + 32) << 16) | ((long) (dy + 32) << 8) | (dz + 32);
    }

    /** 连续的沙砾或沙块会从底层开始下落，检查到稳定底座为止。 */
    private static boolean stableSupport(WorldServer world, Block block, int x, int y, int z) {
        while (block instanceof BlockFalling) {
            if (y == 0 || BlockFalling.func_149831_e(world, x, y - 1, z)) return false;
            block = world.getBlock(x, --y, z);
        }
        return true;
    }

    private static boolean hazard(WorldServer world, Block block, int x, int y, int z) {
        return block.getMaterial().isLiquid() || block.isBurning(world, x, y, z) || block == Blocks.cactus
            || block == Blocks.fire || block == Blocks.web || block == Blocks.portal || block == Blocks.end_portal;
    }

    private static final class McWorldProbe implements WorldProbe {

        private final WorldServer world;
        private final EntityPlayerMP player;
        private final double halfWidth;
        private final double playerHeight;
        private final List<AxisAlignedBB> scratch = new ArrayList<>(4);

        McWorldProbe(WorldServer world, EntityPlayerMP player) {
            this.world = world;
            this.player = player;
            this.halfWidth = Math.max(0.32, player.width / 2.0 + 0.02);
            this.playerHeight = Math.max(1.9, player.height + 0.05);
        }

        @Override
        public int maxHeight() {
            return world.getHeight();
        }

        @Override
        public boolean chunksLoaded(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            return world.checkChunksExist(minX, minY, minZ, maxX, maxY, maxZ);
        }

        @Override
        public boolean isPassableCell(int x, int y, int z) {
            if (y < 0 || y >= world.getHeight() || !world.blockExists(x, y, z)) return false;
            // 站立两格内禁止出现任何方块实体（排除 GT 线缆、管道、机器、AE 线缆、Multipart 盖板等）。
            if (world.getTileEntity(x, y, z) != null) return false;
            Block block = world.getBlock(x, y, z);
            if (hazard(world, block, x, y, z)) return false;
            if (block.isAir(world, x, y, z)) return true;
            if (block.isOpaqueCube() || block.getMaterial().blocksMovement()) return false;
            scratch.clear();
            block.addCollisionBoxesToList(world, x, y, z,
                AxisAlignedBB.getBoundingBox(x, y, z, x + 1.0, y + 1.0, z + 1.0), scratch, player);
            return scratch.isEmpty();
        }

        @Override
        public boolean isTraversableCell(int x, int y, int z) {
            if (isPassableCell(x, y, z)) return true;
            if (y < 0 || y >= world.getHeight() || !world.blockExists(x, y, z)) return false;
            if (world.getTileEntity(x, y, z) != null) return false;
            Block block = world.getBlock(x, y, z);
            // 允许 BFS 穿过门或已开启栅栏门，避免 5x5 洁净室等带门小机房被误判为密封多方块腔体。
            return block instanceof BlockDoor
                || (block instanceof BlockFenceGate && BlockFenceGate.isFenceGateOpen(world.getBlockMetadata(x, y, z)));
        }

        @Override
        public boolean hasClearPlayerBox(int x, double feetY, int z) {
            double cx = x + 0.5;
            double cz = z + 0.5;
            AxisAlignedBB body = AxisAlignedBB.getBoundingBox(cx - halfWidth, feetY, cz - halfWidth,
                cx + halfWidth, feetY + playerHeight, cz + halfWidth);
            return world.getCollidingBoundingBoxes(player, body).isEmpty()
                && world.checkNoEntityCollision(body, player);
        }

        @Override
        public SupportInfo supportInfo(int x, int y, int z) {
            if (y < 0 || y >= world.getHeight() || !world.blockExists(x, y, z)) return SupportInfo.NONE;
            Block block = world.getBlock(x, y, z);
            if (block.isAir(world, x, y, z) || hazard(world, block, x, y, z)
                || !stableSupport(world, block, x, y, z)) {
                return SupportInfo.NONE;
            }
            scratch.clear();
            block.addCollisionBoxesToList(world, x, y, z,
                AxisAlignedBB.getBoundingBox(x, y, z, x + 1.0, y + 2.0, z + 1.0), scratch, player);
            if (scratch.isEmpty()) return SupportInfo.NONE;
            boolean hasTileEntity = world.getTileEntity(x, y, z) != null;
            double topY = Double.NEGATIVE_INFINITY;
            for (AxisAlignedBB box : scratch) {
                // 排除栅栏/石墙等超出 1 格高度的碰撞体。
                if (box.maxY > y + 1.0001) return SupportInfo.NONE;
                if (box.minX <= x + 0.15 && box.maxX >= x + 0.85
                    && box.minZ <= z + 0.15 && box.maxZ >= z + 0.85) {
                    if (hasTileEntity) {
                        // 方块实体仍仅接受完整顶面（排除管道、线缆、箱子等非完整方块实体）。
                        if (Math.abs(box.maxY - (y + 1.0)) <= 1e-4) topY = Math.max(topY, box.maxY);
                    } else if (box.maxY >= y + 0.49) {
                        // 普通静态地板兼容完整方块、上半砖与防刷怪下半砖（y + 0.5），拒绝地毯/雪片。
                        topY = Math.max(topY, box.maxY);
                    }
                }
            }
            if (topY == Double.NEGATIVE_INFINITY) return SupportInfo.NONE;
            return new SupportInfo(hasTileEntity ? SupportKind.TILE_ENTITY_SOLID : SupportKind.SOLID_FLOOR, topY);
        }

        @Override
        public boolean hasClearSkyAbove(int x, int y, int z) {
            if (!world.blockExists(x, y, z) || !world.canBlockSeeTheSky(x, y, z)) return false;
            // canBlockSeeTheSky 依赖 lightOpacity>0 的 heightMap，会漏掉玻璃与硼硅玻璃顶盖；
            // 沿区块实际最高段向上扫描，确保头顶无任何阻挡方块或碰撞体。
            int top = Math.min(world.getHeight() - 1, world.getChunkFromBlockCoords(x, z).getTopFilledSegment() + 15);
            for (int yy = y + 1; yy <= top; yy++) {
                Block above = world.getBlock(x, yy, z);
                if (above.isAir(world, x, yy, z)) continue;
                if (above.isOpaqueCube() || above.getMaterial().blocksMovement()) return false;
                scratch.clear();
                above.addCollisionBoxesToList(world, x, yy, z,
                    AxisAlignedBB.getBoundingBox(x, yy, z, x + 1.0, yy + 1.0, z + 1.0), scratch, player);
                if (!scratch.isEmpty()) return false;
            }
            return true;
        }
    }

    private void place(EntityPlayerMP player, WorldServer destination, Landing landing) {
        if (player.ridingEntity != null) player.mountEntity(null);
        player.motionX = 0;
        player.motionY = 0;
        player.motionZ = 0;
        player.fallDistance = 0;
        if (player.getServerForPlayer() == destination) {
            player.playerNetServerHandler.setPlayerLocation(landing.x, landing.y, landing.z,
                landing.yaw, landing.pitch);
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
        player.setPositionAndRotation(landing.x, landing.y, landing.z, landing.yaw, landing.pitch);
        destination.spawnEntityInWorld(player);
        destination.updateEntityWithOptionalForce(player, false);
        players.func_72375_a(player, source);
        player.playerNetServerHandler.setPlayerLocation(landing.x, landing.y, landing.z,
            landing.yaw, landing.pitch);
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

    enum SupportKind {
        NONE,
        TILE_ENTITY_SOLID,
        SOLID_FLOOR
    }

    static final class SupportInfo {
        static final SupportInfo NONE = new SupportInfo(SupportKind.NONE, Double.NaN);
        final SupportKind kind;
        final double topY;

        SupportInfo(SupportKind kind, double topY) {
            this.kind = kind;
            this.topY = topY;
        }
    }

    interface WorldProbe {
        int maxHeight();
        boolean chunksLoaded(int minX, int minY, int minZ, int maxX, int maxY, int maxZ);
        boolean isPassableCell(int x, int y, int z);
        default boolean isTraversableCell(int x, int y, int z) { return isPassableCell(x, y, z); }
        boolean hasClearPlayerBox(int x, double feetY, int z);
        SupportInfo supportInfo(int x, int y, int z);
        boolean hasClearSkyAbove(int x, int y, int z);
    }

    static final class Landing {
        final int dimension;
        final double x;
        final double y;
        final double z;
        transient final float yaw;
        transient final float pitch;

        Landing(int dimension, double x, double y, double z, float yaw, float pitch) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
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
