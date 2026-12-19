package dev.ruikoto.gtnhmonitor.gt;

import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.StatCollector;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import gregtech.api.GregTechAPI;
import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.MetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEBasicMachineBronze;
import gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTEHatch;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTETieredMachineBlock;
import gregtech.api.recipe.check.CheckRecipeResult;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.GTUtility;
import gregtech.api.util.shutdown.ShutDownReason;
import gregtech.api.util.shutdown.ShutDownReasonRegistry;
import gtPlusPlus.xmod.gregtech.api.metatileentity.implementations.base.GTPPMultiBlockBase;
import gtPlusPlus.xmod.gregtech.api.metatileentity.implementations.base.MTESteamMultiBlockBase;

/** 游戏主线程上的已加载机器索引、状态采样和故障边沿判断。 */
public final class MachineTracker implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private static final int RESCAN_TICKS = 1200;
    // GT 默认实现只使用 final 的 mName 和语言表。扩展模组可按机器状态动态命名，仍需实时读取。
    private static final ClassValue<Boolean> STANDARD_NAME = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            MethodType signature = MethodType.methodType(String.class);
            try {
                return RecipeMethod.declaringClass(type, "getLocalName", signature) == IMetaTileEntity.class
                    && RecipeMethod.declaringClass(type, "getLocalNameKey", signature) == MetaTileEntity.class;
            } catch (NoSuchMethodException | IllegalAccessException | LinkageError ex) {
                LOG.debug("无法确认 {} 的命名方式，保留按次查询", type.getName(), ex);
                return false;
            }
        }
    };
    private final Thread serverThread = Thread.currentThread();
    private final Map<BaseMetaTileEntity, Tracked> byTile = new IdentityHashMap<>();
    private final Supplier<MachineIdentityIndex> restoredIdentities;
    private final Consumer<MachineSnapshot> archiveMissing;
    private final Set<List<Integer>> earlyRemovals = new LinkedHashSet<>();
    private final StartupEvents<BaseMetaTileEntity> startup;
    private final BiConsumer<Long, Boolean> startupGap;
    private final LongConsumer recipeGap;
    private MachineIdentityIndex identities;
    private final Map<Chunk, Set<Tracked>> byChunk = new IdentityHashMap<>();
    private final Set<Chunk> discovery = new LinkedHashSet<>();
    private final Deque<WorldScan> rescans = new ArrayDeque<>();
    private final Set<BaseMetaTileEntity> validation = new LinkedHashSet<>();
    private final Deque<Tracked> sampling = new ArrayDeque<>();
    private final RecipeCapture recipes = new RecipeCapture();
    private final Consumer<MachineSnapshot> snapshots;
    private final Predicate<RecipeCommit> commits;
    private final BiConsumer<MachineSnapshot, FaultObservation> faults;
    private final Function<UUID, Set<Kind>> storedFaults;
    private final BooleanSupplier faultsRestored;
    private final UUID worldId;
    private TileEntity[] scanTiles = new TileEntity[0];
    private Chunk scanChunk;
    private int scanRemaining;
    private MachineSnapshot[] scanMissing;
    private int missingRemaining;
    private long tick;
    private final LongConsumer observeTick;
    private long sequence;
    private int intervalTicks = 20;
    private int machinesPerTick = 100;
    private long budgetNanos = 2_000_000L;
    private final long[] observedNanos = new long[200];
    private final long[] observedHookNanos = new long[observedNanos.length];
    private final long[] observedDiscoveryNanos = new long[observedNanos.length];
    private final long[] observedSampleNanos = new long[observedNanos.length];
    private int overBudgetTicks;
    private long currentHookNanos;
    private SampleStats lastStats;

    public MachineTracker(WorldServer overworld, Consumer<MachineSnapshot> snapshots,
        BiConsumer<MachineSnapshot, FaultObservation> faults, Function<UUID, Set<Kind>> storedFaults,
        BooleanSupplier faultsRestored, Predicate<RecipeCommit> commits, Supplier<MachineIdentityIndex> restoredIdentities,
        Consumer<MachineSnapshot> archiveMissing, BiConsumer<Long, Boolean> startupGap, LongConsumer recipeGap,
        LongConsumer observeTick) {
        this.observeTick = observeTick;
        this.recipeGap = recipeGap;
        this.startupGap = startupGap;
        startup = new StartupEvents<>(startupGap);
        lastStats = new SampleStats(this);
        this.restoredIdentities = restoredIdentities;
        this.archiveMissing = archiveMissing;
        this.identities = restoredIdentities.get();
        this.worldId = MonitorWorldData.getOrCreate(overworld);
        this.snapshots = snapshots;
        this.commits = commits;
        this.faults = faults;
        this.storedFaults = storedFaults;
        this.faultsRestored = faultsRestored;
        beginRescan();
        MinecraftForge.EVENT_BUS.register(this);
        FMLCommonHandler.instance().bus().register(this);
        GregTechObservations.install(this);
    }

    public void setBudget(int intervalMs, int maxPerTick, int budgetMs) {
        intervalTicks = Math.max(1, (intervalMs + 49) / 50);
        machinesPerTick = maxPerTick;
        budgetNanos = budgetMs * 1_000_000L;
    }

    public UUID worldId() { return worldId; }

    public SampleStats stats() { return lastStats; }

    void recordHookTime(long nanos) { currentHookNanos += nanos; }

    boolean onServerThread() {
        return Thread.currentThread() == serverThread;
    }

    @SubscribeEvent
    public void chunkLoaded(ChunkEvent.Load event) {
        if (onServerThread() && !event.world.isRemote) discovery.add(event.getChunk());
    }

    @SubscribeEvent
    public void chunkUnloaded(ChunkEvent.Unload event) {
        if (onServerThread() && !event.world.isRemote) detachChunk(event.getChunk());
    }

    @SubscribeEvent
    public void worldUnloaded(WorldEvent.Unload event) {
        if (!onServerThread() || event.world.isRemote) return;
        for (Chunk chunk : new ArrayList<>(byChunk.keySet())) {
            if (chunk.worldObj == event.world) detachChunk(chunk);
        }
        discovery.removeIf(chunk -> chunk.worldObj == event.world);
        rescans.removeIf(scan -> scan.provider.worldObj == event.world);
        if (scanChunk != null && scanChunk.worldObj == event.world) clearScan();
        validation.removeIf(tile -> tile.getWorldObj() == event.world);
    }

    @SubscribeEvent
    public void serverTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        long start = System.nanoTime();
        observeTick.accept(++tick);
        if (identities == null) identities = restoredIdentities.get();
        if (tick % RESCAN_TICKS == 0 && rescans.isEmpty()) beginRescan();
        long end = start + budgetNanos;
        long now = System.nanoTime();
        long discoveryNanos = now - start;
        // 按到期次序逐步打散同一 tick 内集中加载的机器，避免每隔一秒集中采样。
        int sampleQuota = (sampling.size() + intervalTicks - 1) / intervalTicks;
        int changes = 0;
        boolean hasDiscovery = identities != null;
        boolean discoverFirst = (tick & 1) == 0;
        while (changes < machinesPerTick && now < end && (hasDiscovery || sampleQuota > 0)) {
            boolean discovering = hasDiscovery && (discoverFirst || sampleQuota == 0);
            if (discovering) {
                hasDiscovery = discoverNext();
                if (hasDiscovery) changes++;
            } else if (sampleNext()) {
                sampleQuota--;
                changes++;
            } else {
                sampleQuota = 0;
            }
            discoverFirst = !discovering;
            long finished = System.nanoTime();
            if (discovering) discoveryNanos += finished - now;
            now = finished;
        }
        int index = (int) ((tick - 1) % observedNanos.length);
        observedDiscoveryNanos[index] = discoveryNanos;
        observedSampleNanos[index] = now - start - discoveryNanos;
        observedHookNanos[index] = currentHookNanos;
        observedNanos[index] = now - start + currentHookNanos;
        if (observedNanos[index] > budgetNanos) overBudgetTicks++;
        currentHookNanos = 0;
        if (index == observedNanos.length - 1) {
            lastStats = new SampleStats(this);
            overBudgetTicks = 0;
        }
    }

    void validate(BaseMetaTileEntity tile) {
        if (!(tile.getWorldObj() instanceof WorldServer)) return;
        if (identities != null) validation.add(tile);
        else {
            // 数据库长期离线时由后续区块扫描发现机器，避免校验队列持有已卸载的方块实体。
            Chunk chunk = loadedChunk(tile);
            if (chunk != null) discovery.add(chunk);
        }
    }

    void invalidate(BaseMetaTileEntity tile) {
        validation.remove(tile);
        startup.invalidate(tile);
        Tracked tracked = byTile.get(tile);
        if (tracked != null) {
            detach(tracked, tracked.chunk.isChunkLoaded ? Availability.REMOVED : Availability.UNLOADED);
        } else if (tile.getMetaTileEntity() != null && loadedChunk(tile) != null) {
            // 拆除早于首轮扫描时也保留这个边界，防止同位置同型号的重建继承旧身份。
            int dimension = tile.getWorldObj().provider.dimensionId;
            if (identities == null) {
                List<Integer> position = Arrays.asList(dimension, tile.xCoord, tile.yCoord, tile.zCoord);
                if (earlyRemovals.size() < 32_768) earlyRemovals.add(position);
                else if (!earlyRemovals.contains(position)) startupGap.accept(System.currentTimeMillis(), false);
            } else archivePending(identities.pendingAt(dimension, tile.xCoord, tile.yCoord, tile.zCoord));
        }
    }

    private void archivePending(MachineSnapshot pending) {
        if (pending == null) return;
        archiveMissing.accept(pending);
        identities.forget(pending);
    }

    // 同机新钩子须排在未回放的旧事件后面。其他机器独立恢复，避免高负载下队列永远追不上。
    private boolean buffering(BaseMetaTileEntity tile) {
        return identities == null || !earlyRemovals.isEmpty() || startup.pending(tile);
    }

    void committed(IGregTechTileEntity base, GTRecipe recipe, int parallel) {
        if (!(base instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) base;
        if (buffering(tile)) {
            long now = System.currentTimeMillis();
            try {
                startup.recipe(tile, tile.getMetaTileID(), tick, now, recipe == null ? null : recipes.copy(recipe), parallel);
            } catch (RuntimeException ex) {
                startup.interruptRecipe(tile);
                startupGap.accept(now, true);
                throw ex;
            }
            return;
        }
        Tracked tracked = findOrAdd(tile);
        if (tracked == null) return;
        // 新周期的资源转换有独立失败边界，不能回用前一个周期的配方。
        List<RecipeSnapshot.Resource> previous = tracked.pendingOutputs;
        tracked.recipe = null;
        tracked.parallel = parallel;
        tracked.pendingOutputs = Collections.emptyList();
        tracked.runSequence = ++sequence;
        tracked.commitTick = tick;
        tracked.steamPerTick = null;
        // 未捕获、转换失败或队列满都会中断本机序列。仅成功入队后延续原段。
        long boundary = tracked.boundary;
        tracked.boundary = tracked.runSequence;
        if (recipe != null) {
            long now = System.currentTimeMillis();
            try {
                tracked.recipe = recipes.copy(recipe);
            } catch (RuntimeException ex) {
                recipeGap.accept(now);
                throw ex;
            }
            if (commits.test(new RecipeCommit(tracked.id, worldId, tracked.runSequence, tick,
                now, tracked.recipe, parallel, boundary))) tracked.boundary = boundary;
        }
        tracked.pendingOutputs = RecipeCapture.copyPendingOutputs(tracked.tile.getMetaTileEntity(), previous);
    }

    void steamUsage(MTEMultiBlockBase machine, int amount) {
        if (machine.getBaseMetaTileEntity() instanceof BaseMetaTileEntity) {
            Tracked tracked = byTile.get((BaseMetaTileEntity) machine.getBaseMetaTileEntity());
            if (tracked != null) tracked.steamPerTick = (long) amount;
        }
    }

    void multiProgress(IGregTechTileEntity tile) {
        if (!(tile instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity base = (BaseMetaTileEntity) tile;
        if (buffering(base)) {
            IMetaTileEntity machine = base.getMetaTileEntity();
            boolean preserve = machine instanceof MTEMultiBlockBase && hasMaintenanceDefect((MTEMultiBlockBase) machine);
            startup.fault(base, base.getMetaTileID(), tick, System.currentTimeMillis(), Change.RECOVERED, null, null, preserve);
            return;
        }
        Tracked tracked = findForProgress(base);
        if (tracked != null && (tracked.startupRecoveryPending || !tracked.active.isEmpty())) recover(tracked);
    }

    void basicEnergy(MTEBasicMachine machine, boolean success) {
        IGregTechTileEntity base = machine.getBaseMetaTileEntity();
        if (!(base instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) base;
        if (buffering(tile)) {
            Kind kind = tile.isSteampowered() ? Kind.STEAM_SUPPLY_LOSS : Kind.ELECTRIC_POWER_LOSS;
            startup.fault(tile, tile.getMetaTileID(), tick, System.currentTimeMillis(),
                success ? Change.RECOVERED : Change.STARTED, kind, success ? null : "drainEnergyForProcess", false);
            return;
        }
        Tracked tracked = success ? findForProgress(tile) : findOrAdd(tile);
        if (tracked == null || (success && !tracked.startupRecoveryPending && tracked.active.isEmpty())) return;
        Kind kind = tile.isSteampowered() ? Kind.STEAM_SUPPLY_LOSS : Kind.ELECTRIC_POWER_LOSS;
        if (success) {
            if ((tracked.active.contains(kind) || tracked.startupRecoveryPending) && tracked.lastFaultTick != tick) {
                tracked.startupRecoveryPending = false;
                changeFault(tracked, Change.RECOVERED, kind, null, false);
            }
        } else if (!tracked.active.contains(kind)) {
            changeFault(tracked, Change.STARTED, kind, "drainEnergyForProcess", false);
        }
    }

    private Tracked findForProgress(BaseMetaTileEntity tile) {
        Tracked tracked = byTile.get(tile);
        if (tracked != null) return tracked.metaId == tile.getMetaTileID() ? tracked : findOrAdd(tile, false);
        UUID previous = ((TrackedMachineIdentity) tile).gtnhmonitor$getId();
        if (previous == null || (faultsRestored.getAsBoolean() && storedFaults.apply(previous).isEmpty())) {
            MachineSnapshot prior = pendingMachine(tile);
            if (prior == null || prior.metaId != tile.getMetaTileID() || storedFaults.apply(prior.machineId).isEmpty()) {
                return null;
            }
        }
        return findOrAdd(tile, false);
    }

    void shutdown(MTEMultiBlockBase machine, ShutDownReason reason) {
        if (!(machine.getBaseMetaTileEntity() instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) machine.getBaseMetaTileEntity();
        boolean deferred = buffering(tile);
        Tracked current = byTile.get(tile);
        if (deferred) startup.interruptRecipe(tile);
        else if (current != null) current.boundary = ++sequence;
        Kind kind = classify(tile, machine, reason);
        if (kind == null) return;
        if (deferred) {
            String detail = kind == Kind.MAINTENANCE_FAILURE && hasMaintenanceDefect(machine)
                ? maintenanceReason(machine) : reasonCode(reason);
            startup.fault(tile, tile.getMetaTileID(), tick, System.currentTimeMillis(), Change.STARTED, kind, detail, false);
            return;
        }
        Tracked tracked = findOrAdd(tile, false);
        if (tracked != null && !tracked.active.contains(kind)) {
            String detail = kind == Kind.MAINTENANCE_FAILURE && hasMaintenanceDefect(machine)
                ? maintenanceReason(machine) : reasonCode(reason);
            if (kind == Kind.MAINTENANCE_FAILURE) tracked.lastMaintenanceReason = detail;
            changeFault(tracked, Change.STARTED, kind, detail, false);
        }
    }

    private void replay(StartupEvents.Event<BaseMetaTileEntity> event) {
        BaseMetaTileEntity tile = event.tile();
        Tracked tracked = tile == null || tile.isInvalid() || tile.getMetaTileID() != event.meta ? null : findOrAdd(tile, false);
        if (tracked == null) {
            startup.dropped(event);
            return;
        }
        try {
            replay(tracked, event);
            // GT 只保留当前周期的待输出物，等本机回放完毕后再读取一次。
            if (!event.interruptedAfter && !startup.pending(tile) && tracked.recipe != null && tile.getMaxProgress() > 0) {
                tracked.pendingOutputs = RecipeCapture.copyPendingOutputs(tile.getMetaTileEntity(), tracked.pendingOutputs);
            }
        } finally {
            if (event.interruptedAfter) {
                tracked.boundary = ++sequence;
                tracked.recipe = null;
                tracked.parallel = 0;
                tracked.runSequence = 0;
                tracked.steamPerTick = null;
                tracked.pendingOutputs = Collections.emptyList();
            }
        }
    }

    private void replay(Tracked tracked, StartupEvents.Event<BaseMetaTileEntity> event) {
        if (event.recipe != null) {
            tracked.recipe = event.recipe;
            tracked.parallel = event.parallel;
            tracked.runSequence = ++sequence;
            tracked.commitTick = event.tick;
            tracked.steamPerTick = null;
            long boundary = tracked.boundary;
            tracked.boundary = tracked.runSequence;
            if (commits.test(new RecipeCommit(tracked.id, worldId, tracked.runSequence, event.tick, event.now,
                event.recipe, event.parallel, boundary))) tracked.boundary = boundary;
            return;
        }
        if (event.change == Change.STARTED) {
            if (tracked.active.contains(event.kind)) return;
            if (event.kind == Kind.MAINTENANCE_FAILURE) tracked.lastMaintenanceReason = event.reason;
        } else {
            tracked.startupRecoveryPending = false;
            if (tracked.active.isEmpty() || (event.kind != null && !tracked.active.contains(event.kind))) return;
        }
        changeFault(tracked, event.change, event.kind, event.reason, false, event.preserve, event.tick, event.now);
    }

    private void beginRescan() {
        for (WorldServer world : DimensionManager.getWorlds()) {
            if (world.getChunkProvider() instanceof ChunkProviderServer) {
                rescans.addLast(new WorldScan((ChunkProviderServer) world.getChunkProvider()));
            }
        }
    }

    private Chunk nextChunk() {
        if (!discovery.isEmpty()) {
            Chunk chunk = discovery.iterator().next();
            discovery.remove(chunk);
            return chunk;
        }
        // 从尾部按索引遍历。卸载使列表收缩时重新限界，新增区块由加载事件优先处理。
        while (!rescans.isEmpty()) {
            WorldScan scan = rescans.getFirst();
            List<Chunk> chunks = scan.provider.loadedChunks;
            scan.remaining = Math.min(scan.remaining, chunks.size());
            if (scan.remaining > 0) return chunks.get(--scan.remaining);
            rescans.removeFirst();
        }
        return null;
    }

    private boolean discoverNext() {
        if (!earlyRemovals.isEmpty()) {
            List<Integer> pos = earlyRemovals.iterator().next();
            earlyRemovals.remove(pos);
            archivePending(identities.pendingAt(pos.get(0), pos.get(1), pos.get(2), pos.get(3)));
            return true;
        }
        if (startup.size() > 0) {
            StartupEvents.Event<BaseMetaTileEntity> event = startup.poll();
            try {
                replay(event);
            } catch (RuntimeException ex) {
                startup.dropped(event);
                GregTechObservations.report(ex);
            }
            return true;
        }
        if (!validation.isEmpty()) {
            BaseMetaTileEntity tile = validation.iterator().next();
            validation.remove(tile);
            discover(tile);
            return true;
        }
        if (scanRemaining == 0) {
            if (scanChunk != null) {
                if (scanMissing == null) {
                    scanMissing = identities.candidates(scanChunk.worldObj.provider.dimensionId,
                        scanChunk.xPosition, scanChunk.zPosition);
                    missingRemaining = scanMissing == null ? 0 : scanMissing.length;
                }
                if (missingRemaining > 0) {
                    try {
                        checkMissing(scanMissing[--missingRemaining]);
                    } catch (RuntimeException ex) {
                        // 保留候选记录，等下一次已加载区块复扫。
                        GregTechObservations.report(ex);
                    }
                    return true;
                }
                clearScan();
            }
            Chunk chunk = nextChunk();
            if (chunk == null) return false;
            if (chunk.isChunkLoaded) {
                // 跨 tick 不持有可变 Map 的迭代器，复用单个区块的缓冲区并在消费后立即释放引用。
                scanChunk = chunk;
                scanRemaining = chunk.chunkTileEntityMap.size();
                if (scanRemaining > 0) scanTiles = chunk.chunkTileEntityMap.values().toArray(scanTiles);
            }
            return true;
        }
        TileEntity tile = scanTiles[--scanRemaining];
        scanTiles[scanRemaining] = null;
        if (tile instanceof BaseMetaTileEntity && scanChunk.isChunkLoaded) discover((BaseMetaTileEntity) tile);
        return true;
    }

    /** 区块扫描可能跨多个 tick。复查区块实例和当前位置，不能调用会加载区块或创建方块实体的查询。 */
    private void checkMissing(MachineSnapshot snapshot) {
        if (!scanChunk.isChunkLoaded || !(scanChunk.worldObj.getChunkProvider() instanceof ChunkProviderServer)) return;
        ChunkProviderServer provider = (ChunkProviderServer) scanChunk.worldObj.getChunkProvider();
        long key = ChunkCoordIntPair.chunkXZ2Int(scanChunk.xPosition, scanChunk.zPosition);
        if (provider.loadedChunkHashMap.getValueByKey(key) != scanChunk
            || identities.pendingAt(snapshot.dimension, snapshot.x, snapshot.y, snapshot.z) != snapshot) return;
        int x = snapshot.x & 15;
        int z = snapshot.z & 15;
        TileEntity current = scanChunk.chunkTileEntityMap.get(new ChunkPosition(x, snapshot.y, z));
        if (current instanceof BaseMetaTileEntity
            || (current == null && scanChunk.getBlock(x, snapshot.y, z) == GregTechAPI.sBlockMachines)) return;
        archivePending(snapshot);
    }

    private void clearScan() {
        scanMissing = null;
        missingRemaining = 0;
        Arrays.fill(scanTiles, 0, scanRemaining, null);
        scanRemaining = 0;
        scanChunk = null;
    }

    private void discover(BaseMetaTileEntity tile) {
        try {
            findOrAdd(tile);
        } catch (RuntimeException ex) {
            GregTechObservations.report(ex);
        }
    }

    private boolean sampleNext() {
        Tracked tracked = sampling.peekFirst();
        if (tracked == null || tick - tracked.lastSampleTick < intervalTicks) return false;
        sampling.removeFirst();
        if (byTile.get(tracked.tile) != tracked) return true;
        if (!tracked.chunk.isChunkLoaded || tracked.tile.isInvalid()) {
            detach(tracked, tracked.chunk.isChunkLoaded ? Availability.REMOVED : Availability.UNLOADED);
            return true;
        }
        IMetaTileEntity machine = tracked.tile.getMetaTileEntity();
        if (machine == null || startup.pending(tracked.tile)) {
            tracked.lastSampleTick = tick;
            sampling.addLast(tracked);
            return true;
        }
        try {
            // 部分升级操作原地替换 MTE，方块实体本身未经过 invalidate。
            if (tracked.metaId != tracked.tile.getMetaTileID()) {
                detach(tracked, Availability.REMOVED);
                findOrAdd(tracked.tile);
                return true;
            }
            tracked.active.addAll(storedFaults.apply(tracked.id));
            publish(tracked, machine, true, true);
        } catch (RuntimeException ex) {
            GregTechObservations.report(ex);
            if (byTile.get(tracked.tile) != tracked) return true;
        }
        tracked.lastSampleTick = tick;
        sampling.addLast(tracked);
        return true;
    }

    private MachineSnapshot pendingMachine(BaseMetaTileEntity tile) {
        return identities.pendingAt(tile.getWorldObj().provider.dimensionId, tile.xCoord, tile.yCoord, tile.zCoord);
    }

    private Tracked findOrAdd(BaseMetaTileEntity tile) {
        return findOrAdd(tile, true);
    }

    private Tracked findOrAdd(BaseMetaTileEntity tile, boolean seedBaseline) {
        // 数据库恢复期间保留扫描和校验队列，避免提前写入随机 UUID。
        if (identities == null || !earlyRemovals.isEmpty()) return null;
        Tracked existing = byTile.get(tile);
        if (existing != null && existing.metaId == tile.getMetaTileID()) return existing;
        if (tile.isInvalid() || tile.getMetaTileEntity() == null) return null;
        Chunk chunk = loadedChunk(tile);
        if (chunk == null || chunk.chunkTileEntityMap.get(new ChunkPosition(tile.xCoord & 15, tile.yCoord,
            tile.zCoord & 15)) != tile) return null;
        if (existing != null) detach(existing, Availability.REMOVED);
        TrackedMachineIdentity holder = (TrackedMachineIdentity) tile;
        UUID stored = holder.gtnhmonitor$getId();
        // claim 会消费原位置。先取旧故障，让换号后的第一次扣能或推进也能记录恢复。
        MachineSnapshot prior = pendingMachine(tile);
        UUID id = identities.claim(stored, chunk.worldObj.provider.dimensionId, tile.xCoord, tile.yCoord, tile.zCoord,
            tile.getMetaTileID());
        if (!id.equals(stored)) {
            holder.gtnhmonitor$setId(id);
            chunk.setChunkModified();
        }
        Tracked tracked = new Tracked(tile, chunk, id, tick);
        tracked.boundary = ++sequence;
        tracked.startupRecoveryPending = !faultsRestored.getAsBoolean();
        tracked.active.addAll(storedFaults.apply(id));
        if (prior != null && prior.metaId == tile.getMetaTileID() && !prior.machineId.equals(id)) {
            tracked.active.addAll(storedFaults.apply(prior.machineId));
        }
        byTile.put(tile, tracked);
        byChunk.computeIfAbsent(chunk, ignored -> new LinkedHashSet<>()).add(tracked);
        sampling.addLast(tracked);
        IMetaTileEntity machine = tile.getMetaTileEntity();
        if (tile.getMaxProgress() > 0) {
            tracked.pendingOutputs = RecipeCapture.copyPendingOutputs(machine, Collections.emptyList());
        }
        publish(tracked, machine, false, seedBaseline);
        if (seedBaseline && machine instanceof MTEMultiBlockBase && tile.wasShutdown()) {
            ShutDownReason reason = tile.getLastShutDownReason();
            Kind kind = classify(tile, machine, reason);
            if (kind != null && !tracked.active.contains(kind)) {
                MTEMultiBlockBase multi = (MTEMultiBlockBase) machine;
                String detail = kind == Kind.MAINTENANCE_FAILURE && hasMaintenanceDefect(multi)
                    ? maintenanceReason(multi) : reasonCode(reason);
                if (kind == Kind.MAINTENANCE_FAILURE) tracked.lastMaintenanceReason = detail;
                changeFault(tracked, Change.STARTED, kind, detail, true);
            }
        }
        return tracked;
    }

    private static Chunk loadedChunk(BaseMetaTileEntity tile) {
        World world = tile.getWorldObj();
        if (world == null || world.isRemote || !(world.getChunkProvider() instanceof ChunkProviderServer)) return null;
        ChunkProviderServer chunks = (ChunkProviderServer) world.getChunkProvider();
        long key = ChunkCoordIntPair.chunkXZ2Int(tile.xCoord >> 4, tile.zCoord >> 4);
        Chunk chunk = (Chunk) chunks.loadedChunkHashMap.getValueByKey(key);
        return chunk != null && chunk.isChunkLoaded ? chunk : null;
    }

    private void detachChunk(Chunk chunk) {
        discovery.remove(chunk);
        if (chunk == scanChunk) clearScan();
        Set<Tracked> machines = byChunk.remove(chunk);
        if (machines != null) {
            for (Tracked tracked : machines) detach(tracked, Availability.UNLOADED);
        }
    }

    private void detach(Tracked tracked, Availability availability) {
        byTile.remove(tracked.tile);
        if (availability == Availability.REMOVED) identities.retire(tracked.id);
        Set<Tracked> machines = byChunk.get(tracked.chunk);
        if (machines != null) {
            machines.remove(tracked);
            if (machines.isEmpty()) byChunk.remove(tracked.chunk);
        }
        MachineSnapshot previous = tracked.snapshot;
        if (previous == null) return;
        tracked.snapshot = previous.withAvailability(availability, System.currentTimeMillis(), ++sequence, tick);
        if (availability == Availability.UNLOADED) identities.remember(tracked.snapshot);
        snapshots.accept(tracked.snapshot);
        if (availability == Availability.REMOVED) {
            changeFault(tracked, Change.REMOVED, null, null, false);
        }
    }

    private void publish(Tracked tracked, IMetaTileEntity machine, boolean observeRecovery, boolean seedMaintenance) {
        BaseMetaTileEntity tile = tracked.tile;
        boolean basic = machine instanceof MTEBasicMachine;
        MTEMultiBlockBase multi = machine instanceof MTEMultiBlockBase ? (MTEMultiBlockBase) machine : null;
        int progress = basic ? ((MTEBasicMachine) machine).mProgresstime : multi == null ? 0 : multi.mProgresstime;
        int max = basic ? ((MTEBasicMachine) machine).mMaxProgresstime : multi == null ? 0 : multi.mMaxProgresstime;
        boolean steam = machine instanceof MTESteamMultiBlockBase || tile.isSteampowered();
        if (observeRecovery && multi != null && max > 0 && progress > 0 && progress != tracked.lastProgress
            && tile.isActive() && tracked.lastFaultTick != tick
            && (!tracked.active.isEmpty() || tracked.startupRecoveryPending)) {
            // 自定义 runMachine 没有经过通用推进钩子时，实际进度仍可提供恢复证据。
            recover(tracked);
        }
        tracked.lastProgress = progress;
        boolean processing = basic || multi != null;
        boolean running = tile.isActive() && (!processing || max > 0);
        boolean maintenanceDefect = hasMaintenanceDefect(multi);
        boolean maintenanceAlreadyActive = tracked.active.contains(Kind.MAINTENANCE_FAILURE);
        boolean triggerMaintenance = maintenanceDefect && seedMaintenance && !maintenanceAlreadyActive;
        boolean recoverMaintenance = observeRecovery && maintenanceAlreadyActive && multi != null && multi.mMachine
            && (!multi.shouldCheckMaintenance() || multi.getRepairStatus() >= multi.getIdealStatus())
            && tracked.lastFaultTick != tick;
        // 部分工具缺失仍允许加工，正常待机时只保留维护告警。GT 的实际维护停机单独计入故障状态。
        boolean hasShutdownFault = !running && !recoverMaintenance && (
            (maintenanceDefect && multi.getRepairStatus() == 0)
                || (maintenanceAlreadyActive && tile.wasShutdown()
                    && classify(tile, machine, tile.getLastShutDownReason()) == Kind.MAINTENANCE_FAILURE));
        hasShutdownFault |= tracked.active.size() > (maintenanceAlreadyActive ? 1 : 0);
        Activity activity;
        if (hasShutdownFault) activity = Activity.FAULTED;
        else if (running) activity = Activity.RUNNING;
        else if (!processing) activity = Activity.UNKNOWN;
        else if (!tile.isAllowedToWork() || (multi != null && !multi.mMachine)) activity = Activity.BLOCKED;
        else activity = Activity.IDLE;
        // 单方块首次提交时 GT 已设置时长，下一 tick 扣能后才会激活。END 采样前 tick 已加一。
        // 这一次未激活不能切断刚提交的加工段。故障和入队失败仍保留各自的中断标记。
        boolean justCommitted = basic && max > 0 && progress == 0 && tracked.recipe != null
            && tracked.commitTick == tick - 1;
        if (!running && !justCommitted) tracked.boundary = sequence;
        if (!running && max <= 0) {
            tracked.recipe = null;
            tracked.runSequence = 0;
            tracked.parallel = 0;
            tracked.pendingOutputs = Collections.emptyList();
            tracked.steamPerTick = null;
        }
        Long energy = null;
        if (activity == Activity.RUNNING) {
            // GT 加工结束后可能保留上一轮的 mEUt/lEUt，供能失败当 tick 也可能仍标为 active。
            if (steam) {
                // GT 单方块青铜/钢制机器以内部蒸汽单位扣减，每单位对应 2 mB。
                energy = machine instanceof MTEBasicMachineBronze
                    ? Long.valueOf(2L * ((MTEBasicMachineBronze) machine).mEUt) : tracked.steamPerTick;
            } else if (basic) energy = (long) ((MTEBasicMachine) machine).mEUt;
            else if (multi instanceof MTEExtendedPowerMultiBlockBase) energy = ((MTEExtendedPowerMultiBlockBase<?>) multi).lEUt;
            else if (multi != null) energy = (long) multi.mEUt;
        }
        // 通用 ProcessingLogic 的运行期并行数来自成功配方。lastParallel 可能只保存旧 NBT 值。
        int parallel = basic ? 1 : 0;
        if (multi != null) parallel = tracked.parallel > 0 ? tracked.parallel : multi.lastParallel;
        tracked.snapshot = new MachineSnapshot(
            tracked.id, worldId, tile.getWorldObj().provider.dimensionId, tile.xCoord, tile.yCoord, tile.zCoord,
            tile.getMetaTileID(), tracked.localName(machine), machine.getClass().getName(), Availability.LOADED, activity,
            tile.isAllowedToWork(), multi == null ? null : multi.mMachine,
            steam ? EnergyKind.STEAM : processing ? EnergyKind.EU : EnergyKind.UNKNOWN,
            steam ? null : voltageTier(machine), System.currentTimeMillis(),
            ++sequence, tick, Math.max(0, progress), Math.max(0, max), energy,
            parallel, tracked.runSequence,
            running ? tracked.recipe : null, max > 0 ? tracked.pendingOutputs : Collections.emptyList(), null);
        snapshots.accept(tracked.snapshot);
        if (triggerMaintenance) {
            String reason = maintenanceReason(multi);
            tracked.lastMaintenanceReason = reason;
            changeFault(tracked, Change.STARTED, Kind.MAINTENANCE_FAILURE, reason, !observeRecovery);
        } else if (maintenanceDefect && maintenanceAlreadyActive) {
            String reason = maintenanceReason(multi);
            if (!Objects.equals(tracked.lastMaintenanceReason, reason)) {
                tracked.lastMaintenanceReason = reason;
                changeFault(tracked, Change.STARTED, Kind.MAINTENANCE_FAILURE, reason, true);
            }
        } else if (recoverMaintenance) {
            tracked.lastMaintenanceReason = null;
            changeFault(tracked, Change.RECOVERED, Kind.MAINTENANCE_FAILURE, null, false);
        }
    }

    private void recover(Tracked tracked) {
        IMetaTileEntity mte = tracked.tile.getMetaTileEntity();
        boolean keepMaintenance = mte instanceof MTEMultiBlockBase && hasMaintenanceDefect((MTEMultiBlockBase) mte);
        // 仅缺维护工具时加工可正常推进，无需在每个推进 tick 创建空的恢复集合。
        if (keepMaintenance && !tracked.startupRecoveryPending && tracked.active.size() == 1
            && tracked.active.contains(Kind.MAINTENANCE_FAILURE)) return;
        // SQLite 尚未载入旧故障时，一条加工恢复证据覆盖机器的所有停机类型；若仍存在实时维护缺陷，则不误消维护故障。
        EnumSet<Kind> recovered = EnumSet.copyOf(tracked.active);
        if (tracked.startupRecoveryPending) {
            tracked.startupRecoveryPending = false;
            if (!faultsRestored.getAsBoolean()) {
                changeFault(tracked, Change.RECOVERED, null, null, false, keepMaintenance);
                return;
            }
            recovered.addAll(storedFaults.apply(tracked.id));
        }
        if (keepMaintenance) recovered.remove(Kind.MAINTENANCE_FAILURE);
        for (Kind kind : recovered) {
            if (kind == Kind.MAINTENANCE_FAILURE) tracked.lastMaintenanceReason = null;
            changeFault(tracked, Change.RECOVERED, kind, null, false);
        }
    }

    private static Integer voltageTier(IMetaTileEntity machine) {
        if (machine instanceof MTETieredMachineBlock) {
            MTETieredMachineBlock block = (MTETieredMachineBlock) machine;
            // 无供电能力的维护仓也有 mTier；无线仓和激光仓有额定电压，但不接入普通电网。
            boolean electrical = block.isEnetInput() || block.isEnetOutput()
                || block.maxEUInput() > 0 || block.maxEUOutput() > 0;
            return electrical ? (int) block.mTier : null;
        }
        if (!(machine instanceof MTEMultiBlockBase)) return null;
        MTEMultiBlockBase multi = (MTEMultiBlockBase) machine;
        if (!multi.mMachine) return null;
        // GT 的 getMaxInputVoltage 会累加各仓电压；分组取有效能源仓中单仓能接受的最高电压。
        long voltage = Math.max(highestHatchVoltage(multi.mEnergyHatches),
            highestHatchVoltage(multi.getExoticEnergyHatches()));
        if (multi instanceof GTPPMultiBlockBase) {
            // GT++ 的多安能源仓登记在独立列表中。
            voltage = Math.max(voltage, highestHatchVoltage(((GTPPMultiBlockBase<?>) multi).mTecTechEnergyHatches));
        }
        if (multi instanceof LapotronicLaserInputs) {
            voltage = Math.max(voltage, highestHatchVoltage(((LapotronicLaserInputs) multi).gtnhmonitor$laserInputs()));
        }
        return voltage > 0 ? (int) GTUtility.getTier(voltage) : null;
    }

    private static long highestHatchVoltage(Iterable<? extends MTEHatch> hatches) {
        long voltage = 0;
        for (MTEHatch hatch : hatches) {
            if (hatch != null && hatch.isValid()) {
                voltage = Math.max(voltage, hatch.maxEUInput());
            }
        }
        return voltage;
    }

    /** 检查已成型且开启维护校验的多方块是否存在任意维护缺陷（含带病运行期）。 */
    static boolean hasMaintenanceDefect(MTEMultiBlockBase multi) {
        return multi != null && multi.mMachine && multi.shouldCheckMaintenance()
            && multi.getRepairStatus() < multi.getIdealStatus();
    }

    /** 将多方块当前的 6 项维护位格式化为需要携带的中文工具列表。 */
    static String maintenanceReason(MTEMultiBlockBase multi) {
        return MaintenanceDetail.format(multi.mWrench, multi.mScrewdriver, multi.mSoftMallet,
            multi.mHardHammer, multi.mSolderingTool, multi.mCrowbar);
    }

    private void changeFault(Tracked tracked, Change change, Kind kind, String reason, boolean baseline) {
        changeFault(tracked, change, kind, reason, baseline, false);
    }

    private void changeFault(Tracked tracked, Change change, Kind kind, String reason, boolean baseline,
        boolean preserveMaintenance) {
        changeFault(tracked, change, kind, reason, baseline, preserveMaintenance, tick, System.currentTimeMillis());
    }

    private void changeFault(Tracked tracked, Change change, Kind kind, String reason, boolean baseline,
        boolean preserveMaintenance, long observedTick, long observedAt) {
        if (change == Change.STARTED) {
            tracked.boundary = ++sequence;
            tracked.active.add(kind);
            tracked.lastFaultTick = observedTick;
        } else if (change == Change.RECOVERED && kind != null) {
            tracked.active.remove(kind);
        } else if (preserveMaintenance) {
            tracked.active.retainAll(EnumSet.of(Kind.MAINTENANCE_FAILURE));
        } else {
            tracked.active.clear();
            tracked.lastMaintenanceReason = null;
        }
        faults.accept(tracked.snapshot, new FaultObservation(
            tracked.id, ++sequence, observedTick, observedAt, change, kind, reason, baseline,
            preserveMaintenance));
    }

    private static Kind classify(BaseMetaTileEntity tile, IMetaTileEntity machine, ShutDownReason reason) {
        if (reason == null) return null;
        String code = reasonCode(reason);
        if (sameReason(code, ShutDownReasonRegistry.NONE) || sameReason(code, ShutDownReasonRegistry.CRITICAL_NONE)) {
            return null;
        }
        if (sameReason(code, ShutDownReasonRegistry.POWER_LOSS)) {
            return machine instanceof MTESteamMultiBlockBase || tile.isSteampowered()
                ? Kind.STEAM_SUPPLY_LOSS : Kind.ELECTRIC_POWER_LOSS;
        }
        if (sameReason(code, ShutDownReasonRegistry.STRUCTURE_INCOMPLETE)) return Kind.STRUCTURE_INCOMPLETE;
        if (sameReason(code, ShutDownReasonRegistry.NO_REPAIR)) return Kind.MAINTENANCE_FAILURE;
        if (sameReason(code, ShutDownReasonRegistry.ITEM_OUTPUT_FAILED)
            || sameReason(code, ShutDownReasonRegistry.FLUID_OUTPUT_FAILED)
            || sameReason(code, ShutDownReasonRegistry.INSUFFICIENT_DYNAMO)) return Kind.OUTPUT_FAILURE;
        if (sameReason(code, ShutDownReasonRegistry.OVERHEAT_FAIL)) return Kind.OVERHEAT;
        if (sameReason(code, ShutDownReasonRegistry.NO_TURBINE) || sameReason(code, ShutDownReasonRegistry.NO_ROTOR)
            || sameReason(code, ShutDownReasonRegistry.NO_MACHINE_PART)) return Kind.CONSUMABLE_MISSING;
        if ("computation_loss".equals(code)) return Kind.COMPUTATION_LOSS;
        return Kind.OTHER;
    }

    private static boolean sameReason(String code, ShutDownReason registered) {
        return code.equals(reasonCode(registered));
    }

    private static String reasonCode(ShutDownReason reason) {
        // GT 的 simple_result 是序列化类型，具体原因键才会随机器保存并在重载后保持一致。
        String key = reason.getKey();
        return key == null || key.isEmpty() ? reason.getID() : key;
    }

    public static List<Map<String, Object>> coverage() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int index = 0; index < GregTechAPI.METATILEENTITIES.length; index++) {
            IMetaTileEntity machine = GregTechAPI.METATILEENTITIES[index];
            if (machine == null) continue;
            Map<String, Object> entry = new java.util.LinkedHashMap<>();
            entry.put("metaId", index);
            entry.put("name", machine.getLocalName());
            entry.put("localNameKey", machine.getLocalNameKey());
            entry.put("machineClass", machine.getClass().getName());
            entry.put("adapter", machine instanceof MTEBasicMachine ? "basic"
                : machine instanceof MTESteamMultiBlockBase ? "steam_multiblock"
                : machine instanceof MTEMultiBlockBase ? "multiblock" : "generic");
            entry.put("status", "observed");
            entry.put("faults", machine instanceof MTEBasicMachine || machine instanceof MTEMultiBlockBase
                ? "when_base_processing_is_used" : "unknown");
            entry.put("recipe", recipePath(index, machine));
            result.add(Collections.unmodifiableMap(entry));
        }
        return Collections.unmodifiableList(result);
    }

    private static String recipePath(int metaId, IMetaTileEntity machine) {
        Class<?> type = machine.getClass();
        if (machine instanceof MTEBasicMachine) {
            return RecipeMethod.classify(type, MTEBasicMachine.class, "checkRecipe",
                MethodType.methodType(int.class, boolean.class), () -> true,
                error -> LOG.warn("无法识别配方路径 metaId={} class={} method=checkRecipe(boolean)", metaId, type.getName(), error));
        }
        if (machine instanceof MTEMultiBlockBase) {
            return RecipeMethod.classify(type, MTEMultiBlockBase.class, "checkProcessing",
                MethodType.methodType(CheckRecipeResult.class),
                () -> ((MultiBlockRecipeAccess) machine).gtnhmonitor$usesProcessingLogic(),
                error -> LOG.warn("无法识别配方路径 metaId={} class={} method=checkProcessing()", metaId, type.getName(), error));
        }
        return "unsupported";
    }

    private static final class WorldScan {
        final ChunkProviderServer provider;
        int remaining;

        WorldScan(ChunkProviderServer provider) {
            this.provider = provider;
            remaining = provider.loadedChunks.size();
        }
    }

    /** 最近一个完整的 200 tick 窗口。分项独立排序，总计来自同一 tick 各阶段耗时之和。 */
    public static final class SampleStats {
        public final int machines;
        public final int awaitingDiscovery;
        public final long sampleLagTicks;
        public final int overBudgetTicks;
        public final long p95Nanos;
        public final long p99Nanos;
        public final long maxNanos;
        public final long hookP95Nanos;
        public final long hookP99Nanos;
        public final long discoveryP95Nanos;
        public final long discoveryP99Nanos;
        public final long sampleP95Nanos;
        public final long sampleP99Nanos;

        private SampleStats(MachineTracker tracker) {
            machines = tracker.byTile.size();
            int pending = tracker.discovery.size() + tracker.validation.size() + tracker.scanRemaining
                + tracker.earlyRemovals.size() + tracker.missingRemaining + tracker.startup.size();
            for (WorldScan scan : tracker.rescans) pending += scan.remaining;
            awaitingDiscovery = pending;
            Tracked first = tracker.sampling.peekFirst();
            sampleLagTicks = first == null ? 0 : Math.max(0, tracker.tick - first.lastSampleTick - tracker.intervalTicks);
            overBudgetTicks = tracker.overBudgetTicks;
            long[] ordered = tracker.observedNanos.clone();
            Arrays.sort(ordered);
            p95Nanos = ordered[189];
            p99Nanos = ordered[197];
            maxNanos = ordered[199];
            System.arraycopy(tracker.observedHookNanos, 0, ordered, 0, ordered.length);
            Arrays.sort(ordered);
            hookP95Nanos = ordered[189];
            hookP99Nanos = ordered[197];
            System.arraycopy(tracker.observedDiscoveryNanos, 0, ordered, 0, ordered.length);
            Arrays.sort(ordered);
            discoveryP95Nanos = ordered[189];
            discoveryP99Nanos = ordered[197];
            System.arraycopy(tracker.observedSampleNanos, 0, ordered, 0, ordered.length);
            Arrays.sort(ordered);
            sampleP95Nanos = ordered[189];
            sampleP99Nanos = ordered[197];
        }
    }

    @Override
    public void close() {
        GregTechObservations.install(null);
        startup.close();
        if (!earlyRemovals.isEmpty()) startupGap.accept(System.currentTimeMillis(), false);
        MinecraftForge.EVENT_BUS.unregister(this);
        FMLCommonHandler.instance().bus().unregister(this);
    }

    private static final class Tracked {

        final BaseMetaTileEntity tile;
        final Chunk chunk;
        final int metaId;
        final UUID id;
        final EnumSet<Kind> active = EnumSet.noneOf(Kind.class);
        boolean startupRecoveryPending;
        long lastFaultTick = -1;
        long lastSampleTick;
        int lastProgress;
        int parallel;
        long runSequence;
        long commitTick;
        long boundary;
        MachineSnapshot snapshot;
        RecipeSnapshot recipe;
        Long steamPerTick;
        List<RecipeSnapshot.Resource> pendingOutputs = Collections.emptyList();
        String lastMaintenanceReason;
        IMetaTileEntity namedMachine;
        long languageVersion;
        String name;

        String localName(IMetaTileEntity machine) {
            if (!STANDARD_NAME.get(machine.getClass())) return machine.getLocalName();
            long version = StatCollector.getLastTranslationUpdateTimeInMilliseconds();
            if (namedMachine != machine || languageVersion != version) {
                name = machine.getLocalName();
                namedMachine = machine;
                languageVersion = version;
            }
            return name;
        }

        Tracked(BaseMetaTileEntity tile, Chunk chunk, UUID id, long lastSampleTick) {
            this.tile = tile;
            this.chunk = chunk;
            this.metaId = tile.getMetaTileID();
            this.id = id;
            this.lastSampleTick = lastSampleTick;
        }
    }
}
