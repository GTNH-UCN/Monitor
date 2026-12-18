package dev.ruikoto.gtnhplatform.mod;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.networking.pathing.IPathingGrid;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAETagCompound;
import appeng.helpers.PatternHelper;
import appeng.helpers.UltimatePatternHelper;
import appeng.me.Grid;
import appeng.me.GridNode;
import appeng.me.cache.CraftingGridCache;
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
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternDetailsStatus;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternOption;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternSlot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.AeReadEnrollment;
import dev.ruikoto.gtnhplatform.game.AeReadSender;

/** 当前 AE2 版本的预算内快照。只利用已经加载的原版控制器和 AE 自己刷新过的缓存。 */
final class ForgeAeSnapshot {

    static final String SUPPORTED_AE = "rv3-beta-1104-GTNH";
    private static final long READ_BUDGET_NANOS = 2_000_000;
    private static final long PATTERN_BUDGET_NANOS = 500_000;
    private static final long PATTERN_FINALIZE_NANOS = 100_000;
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
        Map<String, Integer> indexes = new HashMap<>();
        if (!copy(itemSlots, AEItemStack.class, entries, indexes, deadline) || !copy(fluidSlots, AEFluidStack.class, entries, indexes, deadline)
            || !cacheReady(items) || !cacheReady(fluids) || node.getGrid() != grid
            || revision.gtnhplatform$topologyRevision() != enrollment.topologyRevision || System.nanoTime() >= deadline) return null;
        Snapshot detached = new Snapshot(enrollment.network, now, true, entries);
        if (System.nanoTime() >= deadline) return null;
        Snapshot accepted = gate.read(enrollment.network, actor, new Grant(enrollment.network, actor, now, enrollment.expiresAt),
            detached, now, grid).orElse(null);
        if (accepted == null) return null;
        Snapshot withPatterns = includePatterns(grid, accepted, indexes, Math.min(deadline, System.nanoTime() + PATTERN_BUDGET_NANOS));
        return node.getGrid() == grid && revision.gtnhplatform$topologyRevision() == enrollment.topologyRevision ? withPatterns : null;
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

    private boolean copy(Object[] slots, Class<?> stackType, List<Entry> entries, Map<String, Integer> indexes, long deadline)
        throws ReflectiveOperationException, IOException {
        for (Object slot : slots) {
            if (System.nanoTime() >= deadline) return false;
            if (slot == null) continue;
            if (slot.getClass() != stackType) return false;
            IAEStack<?> stack = (IAEStack<?>) slot;
            if (stack.getStackSize() == 0 && !stack.isCraftable()) continue;
            if (entries.size() == AeReadEnrollment.MAX_ITEMS) return false;
            Entry entry = material(stack, deadline);
            if (indexes.put(key(entry), entries.size()) != null) return false;
            entries.add(entry);
        }
        return true;
    }

    private Entry material(IAEStack<?> stack, long deadline) throws ReflectiveOperationException, IOException {
        String registry;
        Integer metadata;
        Unit unit;
        if (stack.getClass() == AEItemStack.class) {
            AEItemStack item = (AEItemStack) stack;
            registry = Item.itemRegistry.getNameForObject(item.getItem());
            metadata = item.getItemDamage();
            unit = Unit.ITEM;
        } else if (stack.getClass() == AEFluidStack.class) {
            registry = ((AEFluidStack) stack).getFluid().getName();
            metadata = null;
            unit = Unit.MILLIBUCKET;
        } else throw new IOException("AE 物料实现不在已核验范围");
        if (registry == null || !REGISTRY.matcher(registry).matches()) throw new IOException("AE 物料标识无效");
        IAETagCompound tag = stack.getTagCompound();
        if (tag != null && tag.getClass() != AESharedNBT.class) throw new IOException("AE NBT 实现不在已核验范围");
        String digest = tag == null ? null : nbt.of((AESharedNBT) tag, deadline);
        return new Entry(registry, unit, metadata, digest, stack.getStackSize(), stack.isCraftable());
    }

    private static String key(Entry entry) {
        return entry.unit + "|" + entry.registryId + "|" + entry.metadata + "|" + entry.nbtSha256;
    }

    private Snapshot includePatterns(Grid grid, Snapshot inventory, Map<String, Integer> indexes, long deadline) {
        long scanUntil = deadline - PATTERN_FINALIZE_NANOS;
        if (System.nanoTime() >= scanUntil) return inventory;
        try {
            ICraftingGrid crafting = grid.getCache(ICraftingGrid.class);
            if (crafting == null || crafting.getClass() != CraftingGridCache.class) return inventory;
            CraftingGridCache cache = (CraftingGridCache) crafting;
            ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns = cache.getCraftingMultiPatterns();
            if (patterns.size() > AeReadEnrollment.MAX_ITEMS) return inventory;
            Map<Integer, Entry> observed = new HashMap<>();
            int remaining = Snapshot.MAX_PATTERNS;
            for (Map.Entry<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> pair : patterns.entrySet()) {
                if (remaining == 0 || System.nanoTime() >= scanUntil) break;
                try {
                    String output = key(material(pair.getKey(), scanUntil));
                    Integer index = indexes.get(output);
                    if (index == null || !inventory.entries.get(index).craftable) continue;
                    Entry stock = inventory.entries.get(index);
                    List<PatternOption> options = options(pair.getValue(), output, remaining, scanUntil);
                    if (options.isEmpty()) continue;
                    remaining -= options.size();
                    PatternDetailsStatus status = options.size() == pair.getValue().size()
                        ? PatternDetailsStatus.COMPLETE : PatternDetailsStatus.PARTIAL;
                    observed.put(index, stock.withPatterns(status, options));
                } catch (ReflectiveOperationException | IOException | RuntimeException ignored) {
                    // 此输出没有可证明的样板详情，保留独立采样的库存条目。
                    continue;
                }
            }
            if (observed.isEmpty() || cache.getCraftingMultiPatterns() != patterns || System.nanoTime() >= deadline) return inventory;
            List<Entry> entries = new ArrayList<>(inventory.entries);
            observed.forEach(entries::set);
            Snapshot enriched = new Snapshot(inventory.network, inventory.observedAt, inventory.complete, entries);
            return System.nanoTime() < deadline ? enriched : inventory;
        } catch (RuntimeException | LinkageError ignored) {
            // 匹配的库存 ABI 仍然可用，样板 ABI 失败只影响详情。
            return inventory;
        }
    }

    private List<PatternOption> options(ImmutableList<ICraftingPatternDetails> cached, String output, int remaining, long deadline) {
        int limit = Math.min(Math.min(cached.size(), Entry.MAX_PATTERNS), remaining);
        List<PatternOption> captured = new ArrayList<>(limit);
        for (int i = 0; i < limit && System.nanoTime() < deadline; i++) {
            ICraftingPatternDetails pattern = cached.get(i);
            if (pattern.getClass() != PatternHelper.class && pattern.getClass() != UltimatePatternHelper.class) continue;
            try {
                List<PatternSlot> inputs = patternSlots(pattern.getAEInputs(), deadline);
                List<PatternSlot> outputs = patternSlots(pattern.getAEOutputs(), deadline);
                if (System.nanoTime() < deadline && outputs.stream().anyMatch(slot -> key(slot.material).equals(output))) {
                    captured.add(new PatternOption(pattern.isCraftable(), pattern.canSubstitute(), inputs, outputs));
                }
            } catch (ReflectiveOperationException | IOException | RuntimeException ignored) {
                // 保留同一输出已核验的其他样板，状态以成功捕获条数判定。
                continue;
            }
        }
        return captured;
    }

    private List<PatternSlot> patternSlots(IAEStack<?>[] slots, long deadline) throws ReflectiveOperationException, IOException {
        if (slots.length > 256) throw new IOException("样板槽位索引超限");
        List<PatternSlot> result = new ArrayList<>();
        for (int index = 0; index < slots.length; index++) {
            if (System.nanoTime() >= deadline) throw new IOException("样板观察超出预算");
            if (slots[index] == null) continue;
            if (result.size() == PatternOption.MAX_SLOTS) throw new IOException("样板槽位数量超限");
            result.add(new PatternSlot(index, material(slots[index], deadline)));
        }
        return result;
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
