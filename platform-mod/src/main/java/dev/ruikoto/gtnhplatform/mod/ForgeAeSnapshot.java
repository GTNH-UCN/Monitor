package dev.ruikoto.gtnhplatform.mod;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.FakePlayer;

import org.apache.logging.log4j.Logger;

import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.networking.pathing.IPathingGrid;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAETagCompound;
import appeng.me.Grid;
import appeng.me.GridNode;
import appeng.me.cache.EnergyGridCache;
import appeng.me.cache.GridStorageCache;
import appeng.me.cache.NetworkMonitor;
import appeng.me.cache.PathGridCache;
import appeng.me.helpers.AENetworkProxy;
import appeng.me.helpers.IGridProxyable;
import appeng.tile.networking.TileController;
import appeng.util.item.AEFluidStack;
import appeng.util.item.AEItemStack;
import appeng.util.item.AESharedNBT;
import appeng.util.item.FluidList;
import appeng.util.item.HashBasedItemList;
import appeng.util.item.ItemList;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Entry;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Grant;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.AeReadEnrollment;
import dev.ruikoto.gtnhplatform.game.AeReadSender;

/** 当前 AE2 版本的预算内快照。只利用已经加载的原版控制器和 AE 自己刷新过的缓存。 */
final class ForgeAeSnapshot {

    static final String SUPPORTED_AE = "rv3-beta-1104-GTNH";
    private static final long READ_BUDGET_NANOS = 2_000_000;
    private static final int MAX_CACHE_SLOTS = 32_770;
    private static final int MAX_ONLINE_SCAN = 1024;
    private static final Pattern REGISTRY = Pattern.compile("[A-Za-z0-9._:/-]{1,177}");
    private final Field proxyNode = field(AENetworkProxy.class, "node");
    private final Field cacheList = field(NetworkMonitor.class, "cachedList");
    private final Field hashedItemRecords = field(HashBasedItemList.class, "records");
    private final Field itemRecords = field(ItemList.class, "setRecords");
    private final Field fluidRecords = field(FluidList.class, "records");
    private final Field hashSlots = field(hashedItemRecords.getType(), "key");
    private final AeTagDigest nbt = new AeTagDigest();
    private final ForgeAeInventoryRead gate = new ForgeAeInventoryRead(true);
    private final MinecraftServer server;
    private final AeReadSender sender;
    private final Logger logger;
    private final Set<UUID> identitiesLogged = new HashSet<>();
    private final Thread gameThread = Thread.currentThread();
    private int interval;
    private int nextEnrollment;
    private boolean warned;

    ForgeAeSnapshot(MinecraftServer server, AeReadSender sender, Logger logger) {
        this.server = server;
        this.sender = sender;
        this.logger = logger;
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || Thread.currentThread() != gameThread || ++interval % 20 != 0) return;
        List<AeReadEnrollment> configured = sender.enrollments();
        if (configured.isEmpty()) return;
        identitiesLogged.removeIf(id -> configured.stream().noneMatch(row -> row.discoverIdentity && row.network.registeredId.equals(id)));
        AeReadEnrollment enrollment = configured.get(Math.floorMod(nextEnrollment++, configured.size()));
        if (enrollment.discoverIdentity && identitiesLogged.contains(enrollment.network.registeredId)) return;
        long observedAt = System.currentTimeMillis();
        long deadline = System.nanoTime() + READ_BUDGET_NANOS;
        List<UUID> online = Collections.emptyList();
        Snapshot snapshot = null;
        try {
            if (enrollment.expiresAt > observedAt) {
                online = readers(enrollment, deadline);
                if (!online.isEmpty()) snapshot = snapshot(enrollment, online.get(0), observedAt, deadline);
            }
            warned = false;
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError failure) {
            if (!warned) logger.warn("AE 库存未取得完整只读样本，将报告不可用 ({})", failure.getClass().getSimpleName());
            warned = true;
        }
        if (!enrollment.discoverIdentity) sender.offer(enrollment, snapshot == null ? Collections.emptyList() : online, snapshot, observedAt);
    }

    private List<UUID> readers(AeReadEnrollment enrollment, long deadline) {
        if (!server.isServerInOnlineMode()) return Collections.emptyList();
        List<EntityPlayerMP> loggedIn = server.getConfigurationManager().playerEntityList;
        if (loggedIn.size() > MAX_ONLINE_SCAN) return Collections.emptyList();
        List<UUID> found = new ArrayList<>();
        for (EntityPlayerMP player : loggedIn) {
            if (System.nanoTime() >= deadline) return Collections.emptyList();
            if (!(player instanceof FakePlayer) && player.playerNetServerHandler != null
                && player.playerNetServerHandler.func_147362_b().isChannelOpen()) {
                UUID id = player.getGameProfile().getId();
                if (enrollment.readers.contains(id)) found.add(id);
            }
        }
        return found;
    }

    private Snapshot snapshot(AeReadEnrollment enrollment, UUID actor, long now, long deadline)
        throws ReflectiveOperationException, IOException {
        WorldServer world = DimensionManager.getWorld(enrollment.dimension);
        if (world == null) return null;
        Chunk chunk = ForgeObserver.loadedChunk(world, enrollment.x >> 4, enrollment.z >> 4);
        if (chunk == null) return null;
        Object cached = chunk.chunkTileEntityMap.get(new ChunkPosition(enrollment.x & 15, enrollment.y, enrollment.z & 15));
        if (cached == null || cached.getClass() != TileController.class) return null;
        TileEntity controller = (TileEntity) cached;
        if (controller.isInvalid() || controller.getWorldObj() != world || controller.xCoord != enrollment.x
            || controller.yCoord != enrollment.y || controller.zCoord != enrollment.z) return null;
        AENetworkProxy proxy = ((IGridProxyable) controller).getProxy();
        if (proxy == null || proxy.getClass() != AENetworkProxy.class) return null;
        Object existing = proxyNode.get(proxy);
        if (existing == null || existing.getClass() != GridNode.class) return null;
        GridNode node = (GridNode) existing;
        Object currentGrid = node.getGrid();
        if (node.getGridBlock() != proxy || !(currentGrid instanceof AeGridRevision) || currentGrid.getClass() != Grid.class) return null;
        Grid grid = (Grid) currentGrid;
        IPathingGrid pathing = grid.getCache(IPathingGrid.class);
        IEnergyGrid energy = grid.getCache(IEnergyGrid.class);
        if (pathing == null || pathing.getClass() != PathGridCache.class || energy == null
            || energy.getClass() != EnergyGridCache.class || !node.isActive()) return null;
        AeGridRevision revision = (AeGridRevision) grid;
        if (enrollment.discoverIdentity) {
            if (identitiesLogged.add(enrollment.network.registeredId)) {
                logger.info("AE 接入点待人工核对 networkId={} bootId={} gridId={} topologyRevision={}",
                    enrollment.network.registeredId, enrollment.network.source.bootId, grid.getId(), revision.gtnhplatform$topologyRevision());
            }
            return null;
        }
        if (!enrollment.network.gridId.equals(grid.getId()) || revision.gtnhplatform$topologyRevision() != enrollment.topologyRevision) return null;
        IStorageGrid storage = grid.getCache(IStorageGrid.class);
        if (storage == null || storage.getClass() != GridStorageCache.class) return null;
        IMEMonitor<?> items = storage.getItemInventory();
        IMEMonitor<?> fluids = storage.getFluidInventory();
        Object[] itemSlots = slots(items);
        Object[] fluidSlots = slots(fluids);
        if (itemSlots == null || fluidSlots == null || itemSlots.length + (long) fluidSlots.length > MAX_CACHE_SLOTS) return null;

        List<Entry> entries = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        if (!copy(itemSlots, Unit.ITEM, entries, keys, deadline) || !copy(fluidSlots, Unit.MILLIBUCKET, entries, keys, deadline)
            || !cacheReady(items) || !cacheReady(fluids) || node.getGrid() != grid
            || revision.gtnhplatform$topologyRevision() != enrollment.topologyRevision || System.nanoTime() >= deadline) return null;
        Snapshot detached = new Snapshot(enrollment.network, now, true, entries);
        if (System.nanoTime() >= deadline) return null;
        return gate.read(enrollment.network, actor, new Grant(enrollment.network, actor, now, enrollment.expiresAt),
            detached, now, grid).orElse(null);
    }

    private Object[] slots(IMEMonitor<?> monitor) throws ReflectiveOperationException {
        if (!cacheReady(monitor)) return null;
        Object list = cacheList.get(monitor);
        Object records;
        if (list.getClass() == HashBasedItemList.class) records = hashedItemRecords.get(list);
        else if (list.getClass() == ItemList.class) records = itemRecords.get(list);
        else if (list.getClass() == FluidList.class) records = fluidRecords.get(list);
        else return null;
        return records != null && records.getClass() == hashSlots.getDeclaringClass() ? (Object[]) hashSlots.get(records) : null;
    }

    private static boolean cacheReady(IMEMonitor<?> monitor) {
        return monitor != null && monitor.getClass() == NetworkMonitor.class && monitor instanceof AeMonitorReadState
            && ((AeMonitorReadState) monitor).gtnhplatform$isReadable();
    }

    private boolean copy(Object[] slots, Unit unit, List<Entry> entries, Set<String> keys, long deadline)
        throws ReflectiveOperationException, IOException {
        for (Object slot : slots) {
            if (System.nanoTime() >= deadline) return false;
            if (slot == null) continue;
            String registry;
            Integer metadata;
            IAEStack<?> stack;
            if (unit == Unit.ITEM && slot.getClass() == AEItemStack.class) {
                AEItemStack item = (AEItemStack) slot;
                registry = Item.itemRegistry.getNameForObject(item.getItem());
                metadata = item.getItemDamage();
                stack = item;
            } else if (unit == Unit.MILLIBUCKET && slot.getClass() == AEFluidStack.class) {
                AEFluidStack fluid = (AEFluidStack) slot;
                registry = fluid.getFluid().getName();
                metadata = null;
                stack = fluid;
            } else return false;
            long quantity = stack.getStackSize();
            boolean craftable = stack.isCraftable();
            if (quantity == 0 && !craftable) continue;
            if (registry == null || !REGISTRY.matcher(registry).matches() || entries.size() >= AeReadEnrollment.MAX_ITEMS) return false;
            IAETagCompound tag = stack.getTagCompound();
            if (tag != null && tag.getClass() != AESharedNBT.class) return false;
            String digest = tag == null ? null : nbt.of((AESharedNBT) tag, deadline);
            if (!keys.add(unit + "|" + registry + "|" + metadata + "|" + digest)) return false;
            entries.add(new Entry(registry, unit, metadata, digest, quantity, craftable));
        }
        return true;
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("AE2 字段与已核验 ABI 不一致", failure);
        }
    }
}
