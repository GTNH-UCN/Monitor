package dev.ruikoto.gtnhmonitor.gt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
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
import java.util.function.Function;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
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
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import gregtech.api.GregTechAPI;
import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEBasicMachineBronze;
import gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTEHatch;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTETieredMachineBlock;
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
    private final Thread serverThread = Thread.currentThread();
    private final Map<BaseMetaTileEntity, Tracked> byTile = new IdentityHashMap<>();
    private final Map<UUID, Tracked> byId = new HashMap<>();
    private final Map<Chunk, Set<Tracked>> byChunk = new IdentityHashMap<>();
    private final Set<Chunk> discovery = new LinkedHashSet<>();
    private final Set<BaseMetaTileEntity> validation = new LinkedHashSet<>();
    private final Deque<Tracked> sampling = new ArrayDeque<>();
    private final RecipeCapture recipes = new RecipeCapture();
    private final Consumer<MachineSnapshot> snapshots;
    private final BiConsumer<MachineSnapshot, FaultObservation> faults;
    private final Function<UUID, Set<Kind>> storedFaults;
    private final BooleanSupplier faultsRestored;
    private final UUID worldId;
    private List<TileEntity> scanTiles = Collections.emptyList();
    private Chunk scanChunk;
    private int scanIndex;
    private long tick;
    private long sequence;
    private int intervalTicks = 20;
    private int machinesPerTick = 100;
    private long budgetNanos = 2_000_000L;
    private final long[] observedNanos = new long[200];
    private long currentHookNanos;
    private SampleStats lastStats = new SampleStats(0, 0, 0, 0);

    public MachineTracker(WorldServer overworld, Consumer<MachineSnapshot> snapshots,
        BiConsumer<MachineSnapshot, FaultObservation> faults, Function<UUID, Set<Kind>> storedFaults,
        BooleanSupplier faultsRestored) {
        this.worldId = MonitorWorldData.getOrCreate(overworld);
        this.snapshots = snapshots;
        this.faults = faults;
        this.storedFaults = storedFaults;
        this.faultsRestored = faultsRestored;
        enqueueLoadedChunks();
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
        validation.removeIf(tile -> tile.getWorldObj() == event.world);
    }

    @SubscribeEvent
    public void serverTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        long start = System.nanoTime();
        tick++;
        if (tick % RESCAN_TICKS == 0) enqueueLoadedChunks();
        long end = start + budgetNanos;
        int changes = 0;
        // 发现和采样各自至少获得一次机会，避免一方长期抢占预算。
        boolean discoverFirst = (tick & 1) == 0;
        while (changes < machinesPerTick && System.nanoTime() < end) {
            boolean worked = discoverFirst ? discoverNext() || sampleNext() : sampleNext() || discoverNext();
            if (!worked) break;
            changes++;
            discoverFirst = !discoverFirst;
        }
        int index = (int) ((tick - 1) % observedNanos.length);
        observedNanos[index] = System.nanoTime() - start + currentHookNanos;
        currentHookNanos = 0;
        if (index == observedNanos.length - 1) {
            long[] ordered = observedNanos.clone();
            Arrays.sort(ordered);
            lastStats = new SampleStats(byTile.size(), discovery.size() + validation.size(), ordered[189], ordered[197]);
        }
    }

    void validate(BaseMetaTileEntity tile) {
        if (tile.getWorldObj() instanceof WorldServer) validation.add(tile);
    }

    void invalidate(BaseMetaTileEntity tile) {
        validation.remove(tile);
        Tracked tracked = byTile.get(tile);
        if (tracked != null) {
            detach(tracked, tracked.chunk.isChunkLoaded ? Availability.REMOVED : Availability.UNLOADED);
        }
    }

    void committed(IGregTechTileEntity base, GTRecipe recipe, int parallel) {
        if (!(base instanceof BaseMetaTileEntity)) return;
        Tracked tracked = findOrAdd((BaseMetaTileEntity) base);
        if (tracked == null) return;
        // 新周期的资源转换有独立失败边界，不能回用前一个周期的配方。
        tracked.recipe = null;
        tracked.parallel = parallel;
        tracked.pendingOutputs = Collections.emptyList();
        tracked.recipe = recipe == null ? null : recipes.copy(recipe);
        tracked.pendingOutputs = RecipeCapture.copyPendingOutputs(tracked.tile.getMetaTileEntity());
        tracked.runSequence = ++sequence;
        tracked.steamPerTick = null;
    }

    void steamUsage(MTEMultiBlockBase machine, int amount) {
        if (machine.getBaseMetaTileEntity() instanceof BaseMetaTileEntity) {
            Tracked tracked = byTile.get((BaseMetaTileEntity) machine.getBaseMetaTileEntity());
            if (tracked != null) tracked.steamPerTick = (long) amount;
        }
    }

    void multiProgress(IGregTechTileEntity tile) {
        if (!(tile instanceof BaseMetaTileEntity)) return;
        Tracked tracked = findForProgress((BaseMetaTileEntity) tile);
        if (tracked != null && (tracked.startupRecoveryPending || !tracked.active.isEmpty())) recover(tracked);
    }

    void basicEnergy(MTEBasicMachine machine, boolean success) {
        if (!(machine.getBaseMetaTileEntity() instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) machine.getBaseMetaTileEntity();
        Tracked tracked = success ? findForProgress(tile) : findOrAdd(tile);
        if (tracked == null) return;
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
        if (tracked != null) return tracked;
        UUID previous = ((TrackedMachineIdentity) tile).gtnhmonitor$getId();
        if (previous == null || (faultsRestored.getAsBoolean() && storedFaults.apply(previous).isEmpty())) return null;
        return findOrAdd(tile, false);
    }

    void shutdown(MTEMultiBlockBase machine, ShutDownReason reason) {
        if (!(machine.getBaseMetaTileEntity() instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) machine.getBaseMetaTileEntity();
        Kind kind = classify(tile, machine, reason);
        if (kind == null) return;
        Tracked tracked = findOrAdd(tile, false);
        if (tracked != null && !tracked.active.contains(kind)) {
            String detail = kind == Kind.MAINTENANCE_FAILURE && hasMaintenanceDefect(machine)
                ? maintenanceReason(machine) : reasonCode(reason);
            if (kind == Kind.MAINTENANCE_FAILURE) tracked.lastMaintenanceReason = detail;
            changeFault(tracked, Change.STARTED, kind, detail, false);
        }
    }

    private void enqueueLoadedChunks() {
        for (WorldServer world : DimensionManager.getWorlds()) {
            if (world.getChunkProvider() instanceof ChunkProviderServer) {
                discovery.addAll(((ChunkProviderServer) world.getChunkProvider()).loadedChunks);
            }
        }
    }

    private boolean discoverNext() {
        if (!validation.isEmpty()) {
            BaseMetaTileEntity tile = validation.iterator().next();
            validation.remove(tile);
            discover(tile);
            return true;
        }
        if (scanIndex >= scanTiles.size()) {
            scanChunk = null;
            scanTiles = Collections.emptyList();
            scanIndex = 0;
            if (discovery.isEmpty()) return false;
            Chunk chunk = discovery.iterator().next();
            discovery.remove(chunk);
            if (chunk.isChunkLoaded) {
                scanChunk = chunk;
                scanTiles = new ArrayList<>(chunk.chunkTileEntityMap.values());
            }
            return true;
        }
        TileEntity tile = scanTiles.get(scanIndex++);
        if (tile instanceof BaseMetaTileEntity && scanChunk.isChunkLoaded) discover((BaseMetaTileEntity) tile);
        return true;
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
        if (tracked == null || tracked.nextSampleTick > tick) return false;
        sampling.removeFirst();
        if (byTile.get(tracked.tile) != tracked) return true;
        if (!tracked.chunk.isChunkLoaded || tracked.tile.isInvalid()) {
            detach(tracked, tracked.chunk.isChunkLoaded ? Availability.REMOVED : Availability.UNLOADED);
            return true;
        }
        IMetaTileEntity machine = tracked.tile.getMetaTileEntity();
        if (machine == null) {
            tracked.nextSampleTick = tick + intervalTicks;
            sampling.addLast(tracked);
            return true;
        }
        try {
            tracked.active.addAll(storedFaults.apply(tracked.id));
            publish(tracked, machine, true, true);
        } catch (RuntimeException ex) {
            GregTechObservations.report(ex);
        }
        tracked.nextSampleTick = tick + intervalTicks;
        sampling.addLast(tracked);
        return true;
    }

    private Tracked findOrAdd(BaseMetaTileEntity tile) {
        return findOrAdd(tile, true);
    }

    private Tracked findOrAdd(BaseMetaTileEntity tile, boolean seedBaseline) {
        Tracked existing = byTile.get(tile);
        if (existing != null) return existing;
        if (tile.isInvalid() || tile.getMetaTileEntity() == null) return null;
        Chunk chunk = loadedChunk(tile);
        if (chunk == null) return null;
        TrackedMachineIdentity holder = (TrackedMachineIdentity) tile;
        UUID id = holder.gtnhmonitor$getId();
        boolean restoredIdentity = id != null && !byId.containsKey(id);
        if (id == null || byId.containsKey(id)) {
            if (id != null) LOG.warn("发现重复机器 UUID {}，为新位置重新分配标识", id);
            id = UUID.randomUUID();
            holder.gtnhmonitor$setId(id);
            chunk.setChunkModified();
        }
        Tracked tracked = new Tracked(tile, chunk, id, tick + intervalTicks);
        tracked.startupRecoveryPending = restoredIdentity && !faultsRestored.getAsBoolean();
        tracked.active.addAll(storedFaults.apply(id));
        byTile.put(tile, tracked);
        byId.put(id, tracked);
        byChunk.computeIfAbsent(chunk, ignored -> new LinkedHashSet<>()).add(tracked);
        sampling.addLast(tracked);
        IMetaTileEntity machine = tile.getMetaTileEntity();
        if (tile.getMaxProgress() > 0) {
            tracked.pendingOutputs = RecipeCapture.copyPendingOutputs(machine);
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
        if (chunk == scanChunk) {
            scanTiles = Collections.emptyList();
            scanIndex = 0;
            scanChunk = null;
        }
        Set<Tracked> machines = byChunk.remove(chunk);
        if (machines != null) {
            for (Tracked tracked : machines) detach(tracked, Availability.UNLOADED);
        }
    }

    private void detach(Tracked tracked, Availability availability) {
        byTile.remove(tracked.tile);
        byId.remove(tracked.id);
        Set<Tracked> machines = byChunk.get(tracked.chunk);
        if (machines != null) {
            machines.remove(tracked);
            if (machines.isEmpty()) byChunk.remove(tracked.chunk);
        }
        MachineSnapshot previous = tracked.snapshot;
        if (previous == null) return;
        tracked.snapshot = previous.withAvailability(availability, System.currentTimeMillis(), ++sequence, tick);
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
        if (!hasShutdownFault) {
            for (Kind activeKind : tracked.active) {
                if (activeKind != Kind.MAINTENANCE_FAILURE) {
                    hasShutdownFault = true;
                    break;
                }
            }
        }
        Activity activity;
        if (hasShutdownFault) activity = Activity.FAULTED;
        else if (running) activity = Activity.RUNNING;
        else if (!processing) activity = Activity.UNKNOWN;
        else if (!tile.isAllowedToWork() || (multi != null && !multi.mMachine)) activity = Activity.BLOCKED;
        else activity = Activity.IDLE;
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
            tile.getMetaTileID(), machine.getLocalName(), machine.getClass().getName(), Availability.LOADED, activity,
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
        if (change == Change.STARTED) {
            tracked.active.add(kind);
            tracked.lastFaultTick = tick;
        } else if (change == Change.RECOVERED && kind != null) {
            tracked.active.remove(kind);
        } else if (preserveMaintenance) {
            tracked.active.retainAll(EnumSet.of(Kind.MAINTENANCE_FAILURE));
        } else {
            tracked.active.clear();
            tracked.lastMaintenanceReason = null;
        }
        faults.accept(tracked.snapshot, new FaultObservation(
            tracked.id, ++sequence, tick, System.currentTimeMillis(), change, kind, reason, baseline,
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
            entry.put("recipe", recipePath(machine));
            result.add(Collections.unmodifiableMap(entry));
        }
        return Collections.unmodifiableList(result);
    }

    private static String recipePath(IMetaTileEntity machine) {
        if (machine instanceof MTEBasicMachine) {
            try {
                boolean standard = machine.getClass().getMethod("checkRecipe", boolean.class).getDeclaringClass()
                    == MTEBasicMachine.class;
                return standard ? "standard_when_committed" : "custom_partial";
            } catch (NoSuchMethodException ex) {
                throw new IllegalStateException("GT 单方块配方方法不匹配", ex);
            }
        }
        if (machine instanceof MTEMultiBlockBase) {
            try {
                boolean standard = machine.getClass().getMethod("checkProcessing").getDeclaringClass()
                    == MTEMultiBlockBase.class && ((MultiBlockRecipeAccess) machine).gtnhmonitor$usesProcessingLogic();
                return standard ? "standard_when_committed" : "custom_partial";
            } catch (NoSuchMethodException ex) {
                throw new IllegalStateException("GT 多方块配方方法不匹配", ex);
            }
        }
        return "unsupported";
    }

    public static final class SampleStats {
        public final int machines;
        public final int awaitingDiscovery;
        public final long p95Nanos;
        public final long p99Nanos;

        private SampleStats(int machines, int awaitingDiscovery, long p95Nanos, long p99Nanos) {
            this.machines = machines;
            this.awaitingDiscovery = awaitingDiscovery;
            this.p95Nanos = p95Nanos;
            this.p99Nanos = p99Nanos;
        }
    }

    @Override
    public void close() {
        GregTechObservations.install(null);
        MinecraftForge.EVENT_BUS.unregister(this);
        FMLCommonHandler.instance().bus().unregister(this);
    }

    private static final class Tracked {

        final BaseMetaTileEntity tile;
        final Chunk chunk;
        final UUID id;
        final EnumSet<Kind> active = EnumSet.noneOf(Kind.class);
        boolean startupRecoveryPending;
        long lastFaultTick = -1;
        long nextSampleTick;
        int lastProgress;
        int parallel;
        long runSequence;
        MachineSnapshot snapshot;
        RecipeSnapshot recipe;
        Long steamPerTick;
        String lastMaintenanceReason;
        List<RecipeSnapshot.Resource> pendingOutputs = Collections.emptyList();

        Tracked(BaseMetaTileEntity tile, Chunk chunk, UUID id, long nextSampleTick) {
            this.tile = tile;
            this.chunk = chunk;
            this.id = id;
            this.nextSampleTick = nextSampleTick;
        }
    }
}
