package dev.ruikoto.gtnhplatform.mod;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.ruikoto.gtnhplatform.game.BasicDrainFaults;
import dev.ruikoto.gtnhplatform.game.CaptureSender;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Activity;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Availability;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Coverage;
import dev.ruikoto.gtnhplatform.game.GameProtocol.DirectoryEntry;
import dev.ruikoto.gtnhplatform.game.GameProtocol.EnergyKind;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Event;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Fault;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Gap;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Recipe;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Snapshot;
import dev.ruikoto.gtnhplatform.game.ObservationLifecycle;
import dev.ruikoto.gtnhplatform.game.ObservationLifecycle.Unload;
import dev.ruikoto.gtnhplatform.game.RecipeBoundaries;
import dev.ruikoto.gtnhplatform.game.RecipeTemplate;
import dev.ruikoto.gtnhplatform.game.RestoredIdentities;
import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEBasicMachineBronze;
import gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTETieredMachineBlock;
import gregtech.api.util.GTRecipe;

/** 读取已加载机器的状态和 GT 原有供能事件，在游戏线程维护采集顺序。 */
final class ForgeObserver {

    private static final Logger LOG = LogManager.getLogger("GTNH Platform Monitor");
    private static final int TILES_PER_TICK = 48;
    private static final long MAX_SCAN_NANOS = 1_500_000;
    private static final int MAX_TRACKED = 12000;
    private static final int FLUSH_EVERY_TICKS = 20;
    private static final int COVERAGE_MAX_TICKS = 40;
    private static final int FAULTS_PER_FRAME = 512;
    private static final int RECIPES_PER_FRAME = 512;
    private static final int TEMPLATES_PER_FRAME = 64;
    private static final int UNLOAD_SCAN_PER_TICK = 128;
    private static final int UNAVAILABLE_PER_FRAME = 512;
    private static final int MAX_PENDING_HARVESTS = 128;
    private static final int MAX_EVENTS = 4096;
    private static final int MAX_DIRECTORY = 2048;
    private static final int MAX_COVERAGE = 2048;
    private final CaptureSender sender;
    private final Thread gameThread = Thread.currentThread();
    private final Map<Integer, Integer> worldOffsets = new HashMap<>();
    private final Map<ChunkPosition, Unload> chunkEpochs = new HashMap<>();
    private final Map<Integer, Unload> worldEpochs = new HashMap<>();
    private final Map<UUID, Observation> tracked = new HashMap<>();
    private final List<UUID> trackedOrder = new ArrayList<>();
    private final List<Observation> unavailable = new ArrayList<>();
    private final Deque<Harvest> harvests = new ArrayDeque<>();
    private final BasicDrainFaults basicFaults = new BasicDrainFaults();
    private final RecipeBoundaries recipeBoundaries = new RecipeBoundaries();
    private final List<Coverage> coverage = new ArrayList<>();
    private final Map<UUID, DirectoryEntry> directory = new LinkedHashMap<>();
    private final List<Event> events = new ArrayList<>();
    private final Map<String, RecipeTemplate> templates = new LinkedHashMap<>();
    private long tick;
    private long sequence;
    private long frameFrom;
    private int worldOffset;
    private int unloadOffset;
    private int faultCount;
    private int recipeCount;
    private boolean missingIdentity;
    private boolean eventOverflow;
    private boolean sourceUnavailable;
    private boolean templateUnavailable;
    private long lastHookWarning;
    private long observedDroppedFrames;

    ForgeObserver(CaptureSender sender) {
        this.sender = Objects.requireNonNull(sender);
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        tick++;
        checkDroppedFrames();
        long time = System.currentTimeMillis();
        RestoredIdentities identities = sender.identities();
        if (identities == null) {
            missingIdentity = true;
        } else {
            WorldServer[] worlds = DimensionManager.getWorlds();
            long stop = System.nanoTime() + MAX_SCAN_NANOS;
            confirmHarvests(stop);
            scanUnavailable(identities, stop);
            int worldCount = worlds.length;
            for (int i = 0; i < worldCount && System.nanoTime() < stop; i++) {
                WorldServer world = worlds[Math.floorMod(worldOffset++, worldCount)];
                scan(world, Math.max(1, TILES_PER_TICK / worldCount), time, stop, identities);
            }
        }
        if (tick % FLUSH_EVERY_TICKS != 0) {
            return;
        }
        if (!events.isEmpty() || !directory.isEmpty() || missingIdentity || eventOverflow || sourceUnavailable
            || templateUnavailable) {
            long gapFrom = tick - FLUSH_EVERY_TICKS + 1;
            List<Gap> gaps = new ArrayList<>(4);
            if (missingIdentity) gaps.add(new Gap(gapFrom, tick + 1, "identity_unavailable"));
            if (eventOverflow) gaps.add(new Gap(gapFrom, tick + 1, "overflow"));
            if (sourceUnavailable) gaps.add(new Gap(gapFrom, tick + 1, "source_unavailable"));
            if (templateUnavailable) gaps.add(new Gap(gapFrom, tick + 1, "template_unavailable"));
            if (!sender.offer(new Frame(frameFrom, tick + 1, time, coverage, events, gaps, new ArrayList<>(directory.values()),
                new ArrayList<>(templates.values())))) {
                basicFaults.rollback(events);
                for (Observation observation : unavailable) observation.unavailableReported = false;
                for (UUID id : directory.keySet()) tracked.get(id).directoryTick = -1;
                recipeBoundaries.interruptAll();
            } else if (!gaps.isEmpty()) {
                recipeBoundaries.interruptAll();
            }
        }
        coverage.clear();
        directory.clear();
        unavailable.clear();
        events.clear();
        templates.clear();
        faultCount = 0;
        recipeCount = 0;
        missingIdentity = false;
        eventOverflow = false;
        sourceUnavailable = false;
        templateUnavailable = false;
        frameFrom = tick + 1;
    }

    void observeBasicDrain(MTEBasicMachine machine, boolean success) {
        if (!onGameThread()) {
            return;
        }
        try {
            recordBasicDrain(machine.getBaseMetaTileEntity(), success);
        } catch (RuntimeException ex) {
            sourceUnavailable = true;
            warnHookFailure("单方块供能事件采集失败，已记录覆盖缺口", ex);
        }
    }

    boolean onGameThread() {
        return Thread.currentThread() == gameThread;
    }

    void observeBasicRecipe(MTEBasicMachine machine, GTRecipe recipe) {
        if (!onGameThread()) return;
        try {
            // Basic 的正常路径只匹配和写出首个流体槽。
            recordRecipe(machine.getBaseMetaTileEntity(), recipe, 1, machine.mOutputItems.length, 1);
        } catch (RuntimeException ex) {
            templateUnavailable = true;
            warnHookFailure("单方块配方采集失败，已记录覆盖缺口", ex);
        }
    }

    void observeMultiRecipe(MTEMultiBlockBase machine, GTRecipe recipe, int parallels) {
        if (!onGameThread()) return;
        try {
            recordRecipe(machine.getBaseMetaTileEntity(), recipe, parallels, RecipeTemplate.MAX_SLOTS,
                RecipeTemplate.MAX_SLOTS);
        } catch (RuntimeException ex) {
            templateUnavailable = true;
            warnHookFailure("多方块配方采集失败，已记录覆盖缺口", ex);
        }
    }

    private void warnHookFailure(String message, RuntimeException ex) {
        long now = System.currentTimeMillis();
        if (now - lastHookWarning >= 30_000 || now < lastHookWarning) {
            lastHookWarning = now;
            LOG.warn(message, ex);
        }
    }

    private void recordRecipe(IGregTechTileEntity base, GTRecipe recipe, int parallels, int itemOutputSlots, int fluidSlots) {
        if (!(base instanceof BaseMetaTileEntity)) {
            missingIdentity = true;
            return;
        }
        BaseMetaTileEntity tile = (BaseMetaTileEntity) base;
        World world = tile.getWorldObj();
        if (world == null || world.isRemote || tile.isInvalid()) return;
        UUID id = existingId(tile);
        if (id == null || !trustedObservation(id, tile, world.provider.dimensionId)) {
            if (id != null) recipeBoundaries.interrupt(id);
            missingIdentity = true;
            return;
        }
        if (recipeCount == RECIPES_PER_FRAME || events.size() == MAX_EVENTS) {
            recipeBoundaries.interrupt(id);
            eventOverflow = true;
            return;
        }
        RecipeTemplate template = RecipeTemplateCapture.capture(recipe, itemOutputSlots, fluidSlots);
        if (template == null) {
            recipeBoundaries.interrupt(id);
            templateUnavailable = true;
            return;
        }
        if (templates.size() == TEMPLATES_PER_FRAME && !templates.containsKey(template.templateId)) {
            recipeBoundaries.interrupt(id);
            eventOverflow = true;
            return;
        }
        templates.putIfAbsent(template.templateId, template);
        checkDroppedFrames();
        Observation prior = tracked.get(id);
        long commitTick = tick + 1;
        long time = System.currentTimeMillis();
        Unload chunkEpoch = chunkEpochs.get(prior.chunk);
        Unload worldEpoch = worldEpochs.get(prior.identity.dimension);
        long lastLoaded = commitTick - prior.tick <= COVERAGE_MAX_TICKS
            && prior.chunkEpoch == chunkEpoch && prior.worldEpoch == worldEpoch
            && !missingIdentity && !eventOverflow && !sourceUnavailable && !templateUnavailable ? prior.tick : -1;
        boolean boundary = recipeBoundaries.commit(id, template.templateId, parallels, commitTick, time, lastLoaded,
            chunkEpoch, worldEpoch);
        events.add(new Recipe(id, ++sequence, commitTick, time, template.templateId, parallels, boundary));
        recipeCount++;
    }

    private void checkDroppedFrames() {
        long dropped = sender.droppedFrames();
        if (dropped != observedDroppedFrames) {
            observedDroppedFrames = dropped;
            recipeBoundaries.interruptAll();
        }
    }

    private void recordBasicDrain(IGregTechTileEntity base, boolean success) {
        if (!(base instanceof BaseMetaTileEntity)) return;
        BaseMetaTileEntity tile = (BaseMetaTileEntity) base;
        World world = tile.getWorldObj();
        if (world == null || world.isRemote || tile.isInvalid()) return;
        UUID id = existingId(tile);
        if (id == null) {
            missingIdentity |= !success;
            return;
        }
        if (!success) recipeBoundaries.interrupt(id);
        String fault = basicFaults.transition(id, tile.isSteampowered(), success);
        if (fault == null) return;
        if (!trustedObservation(id, tile, world.provider.dimensionId)) {
            missingIdentity = true;
            return;
        }
        if (faultCount == FAULTS_PER_FRAME || events.size() == MAX_EVENTS) {
            eventOverflow = true;
            return;
        }
        // GT 加工回调先于 END；使用接下来进入采集批次的 tick。
        events.add(new Fault(id, ++sequence, tick + 1, System.currentTimeMillis(), fault, success,
            success ? "drainEnergyForProcess_succeeded" : "drainEnergyForProcess"));
        basicFaults.apply(id, fault, success);
        faultCount++;
    }

    private boolean trustedObservation(UUID id, BaseMetaTileEntity tile, int dimension) {
        Observation prior = tracked.get(id);
        RestoredIdentities identities = sender.identities();
        String model = "gregtech." + tile.getMetaTileID();
        return prior != null && !prior.conflict && prior.removedTick < 0 && identities != null
            && prior.matches(dimension, tile, model)
            && !identities.conflicts(id, dimension, tile.xCoord, tile.yCoord, tile.zCoord, model);
    }

    private static UUID existingId(BaseMetaTileEntity tile) {
        return tile instanceof ExistingMachineId ? ((ExistingMachineId) tile).gtnhplatform$existingMachineId() : null;
    }

    Runnable capturePlayerHarvest(World world, int x, int y, int z) {
        if (!onGameThread() || !(world instanceof WorldServer) || y < 0 || y > 255) return null;
        try {
            WorldServer serverWorld = (WorldServer) world;
            int dimension = world.provider.dimensionId;
            Chunk chunk = loadedChunk(serverWorld, x >> 4, z >> 4);
            if (chunk == null) return null;
            net.minecraft.world.ChunkPosition position = new net.minecraft.world.ChunkPosition(x & 15, y, z & 15);
            Object cached = chunk.chunkTileEntityMap.get(position);
            if (!(cached instanceof BaseMetaTileEntity)) return null;
            BaseMetaTileEntity tile = (BaseMetaTileEntity) cached;
            UUID id = existingId(tile);
            if (tile.isInvalid() || id == null || !trustedObservation(id, tile, dimension)) return null;
            Observation prior = tracked.get(id);
            if (prior.identity.x != x || prior.identity.y != y || prior.identity.z != z
                || !sameLoad(prior, serverWorld, chunk)) return null;
            return () -> successfulHarvest(prior, serverWorld, chunk, position, tile);
        } catch (RuntimeException ex) {
            sourceUnavailable = true;
            warnHookFailure("拆机证据采集失败，已记录覆盖缺口", ex);
            return null;
        }
    }

    private void successfulHarvest(Observation prior, WorldServer world, Chunk chunk,
        net.minecraft.world.ChunkPosition position, BaseMetaTileEntity tile) {
        try {
            if (harvests.size() == MAX_PENDING_HARVESTS) {
                eventOverflow = true;
            } else if (sameLoad(prior, world, chunk) && emptyPosition(chunk, position)) {
                harvests.addLast(new Harvest(prior, world, chunk, position, tile, tick + 2,
                    System.currentTimeMillis()));
            }
        } catch (RuntimeException ex) {
            sourceUnavailable = true;
            warnHookFailure("拆机证据采集失败，已记录覆盖缺口", ex);
        }
    }

    private void confirmHarvests(long stop) {
        while (!harvests.isEmpty() && harvests.peekFirst().confirmTick <= tick && System.nanoTime() < stop) {
            Harvest harvest = harvests.removeFirst();
            if (harvest.confirmTick != tick) {
                eventOverflow = true;
                continue;
            }
            try {
                Observation prior = harvest.prior;
                DirectoryEntry identity = prior.identity;
                UUID id = identity.machineId;
                boolean sameLoad = sameLoad(prior, harvest.world, harvest.chunk);
                if (tracked.get(id) == prior && trustedObservation(id, harvest.tile, identity.dimension)
                    && ObservationLifecycle.confirmedRemoval(sameLoad, harvest.tile.isInvalid(),
                        sameLoad && emptyPosition(harvest.chunk, harvest.position), id.equals(existingId(harvest.tile)))) {
                    prior.removedTick = tick - 1;
                    prior.removedAt = harvest.observedAt;
                    prior.unavailableReported = false;
                    recipeBoundaries.interrupt(id);
                }
            } catch (RuntimeException ex) {
                sourceUnavailable = true;
                warnHookFailure("拆机证据确认失败，已记录覆盖缺口", ex);
            }
        }
    }

    private boolean sameLoad(Observation prior, WorldServer world, Chunk chunk) {
        return DimensionManager.getWorld(prior.identity.dimension) == world
            && chunkEpochs.get(prior.chunk) == prior.chunkEpoch && worldEpochs.get(prior.identity.dimension) == prior.worldEpoch
            && loadedChunk(world, prior.chunk.x, prior.chunk.z) == chunk;
    }

    /** 仅检查原有区块缓存，供同游戏线程的读取使用。 */
    static Chunk loadedChunk(WorldServer world, int x, int z) {
        // World/getTileEntity 和普通区块访问可能加载区块或创建方块实体。
        Chunk chunk = (Chunk) world.theChunkProviderServer.loadedChunkHashMap.getValueByKey(ChunkCoordIntPair.chunkXZ2Int(x, z));
        return chunk != null && chunk.isChunkLoaded ? chunk : null;
    }

    private static boolean emptyPosition(Chunk chunk, net.minecraft.world.ChunkPosition position) {
        return chunk.getBlock(position.chunkPosX, position.chunkPosY, position.chunkPosZ) == Blocks.air
            && !chunk.chunkTileEntityMap.containsKey(position);
    }

    @SubscribeEvent
    public void chunkUnloaded(ChunkEvent.Unload event) {
        if (!event.world.isRemote && onGameThread()) {
            ChunkPosition key = new ChunkPosition(event.world.provider.dimensionId, event.getChunk().xPosition,
                event.getChunk().zPosition);
            if (chunkEpochs.containsKey(key)) chunkEpochs.put(key, new Unload(tick + 1, System.currentTimeMillis()));
        }
    }

    @SubscribeEvent
    public void worldUnloaded(WorldEvent.Unload event) {
        if (!event.world.isRemote && onGameThread()) {
            int dimension = event.world.provider.dimensionId;
            worldEpochs.put(dimension, new Unload(tick + 1, System.currentTimeMillis()));
            worldOffsets.remove(dimension);
        }
    }

    private void scanUnavailable(RestoredIdentities identities, long stop) {
        int budget = Math.min(UNLOAD_SCAN_PER_TICK, trackedOrder.size());
        for (int count = 0; count < budget && unavailable.size() < UNAVAILABLE_PER_FRAME && System.nanoTime() < stop; count++) {
            Observation prior = tracked.get(trackedOrder.get(unloadOffset));
            unloadOffset = (unloadOffset + 1) % trackedOrder.size();
            if (!prior.conflict) reportUnavailable(prior, identities);
        }
    }

    private boolean reportUnavailable(Observation prior, RestoredIdentities identities) {
        if (prior.unavailableReported) return true;
        DirectoryEntry identity = prior.identity;
        boolean removed = prior.removedTick >= 0;
        Unload unload = removed ? null : ObservationLifecycle.pendingUnload(prior.chunkEpoch, prior.worldEpoch,
            chunkEpochs.get(prior.chunk), worldEpochs.get(identity.dimension));
        if (!removed && unload == null) return true;
        long evidenceTick = removed ? prior.removedTick : unload.tick;
        long observedAt = removed ? prior.removedAt : unload.observedAt;
        if (evidenceTick > tick || unavailable.size() == UNAVAILABLE_PER_FRAME || events.size() == MAX_EVENTS) return false;
        if (identities.conflicts(identity.machineId, identity.dimension, identity.x, identity.y, identity.z, identity.modelId)) {
            missingIdentity = true;
            return false;
        }
        if (!queueDirectory(identity)) return false;
        events.add(ObservationLifecycle.unavailableSnapshot(identity.machineId, ++sequence, evidenceTick, observedAt,
            removed ? Availability.REMOVED : Availability.UNLOADED));
        if (!removed) recipeBoundaries.unload(identity.machineId, evidenceTick);
        frameFrom = Math.min(frameFrom, evidenceTick);
        prior.unavailableReported = true;
        prior.directoryTick = tick;
        unavailable.add(prior);
        return true;
    }

    private boolean queueDirectory(DirectoryEntry identity) {
        if (directory.size() == MAX_DIRECTORY && !directory.containsKey(identity.machineId)) {
            eventOverflow = true;
            return false;
        }
        // 同一批内同 UUID 出现多条目录记录会被 Portal 判成身份冲突。
        directory.put(identity.machineId, identity);
        return true;
    }

    private void scan(WorldServer world, int budget, long time, long stop, RestoredIdentities identities) {
        List<TileEntity> tiles = world.loadedTileEntityList;
        if (tiles.isEmpty()) {
            return;
        }
        int dimension = world.provider.dimensionId;
        int index = worldOffsets.getOrDefault(dimension, 0) % tiles.size();
        for (int count = 0; count < Math.min(budget, tiles.size()) && System.nanoTime() < stop; ++count) {
            TileEntity tile = tiles.get(index);
            index = (index + 1) % tiles.size();
            if (tile instanceof BaseMetaTileEntity && !tile.isInvalid()
                && world.getChunkProvider().chunkExists(tile.xCoord >> 4, tile.zCoord >> 4)) {
                observe((BaseMetaTileEntity) tile, dimension, time, identities);
            }
        }
        worldOffsets.put(dimension, index);
    }

    private void observe(BaseMetaTileEntity tile, int dimension, long time, RestoredIdentities identities) {
        IMetaTileEntity meta = tile.getMetaTileEntity();
        if (meta == null) {
            return;
        }
        UUID id = existingId(tile);
        if (id == null) {
            missingIdentity = true;
            return;
        }
        Observation prior = tracked.get(id);
        if (prior != null && prior.removedTick >= 0) {
            missingIdentity = true;
            return;
        }
        if (prior == null && tracked.size() >= MAX_TRACKED) {
            missingIdentity = true;
            return;
        }
        String model = "gregtech." + tile.getMetaTileID();
        if (prior != null && prior.conflict) {
            if (ObservationLifecycle.directoryDue(prior.directoryTick, tick) && queueDirectory(prior.identity)) {
                prior.directoryTick = tick;
            }
            return;
        }
        boolean conflict = identities.conflicts(id, dimension, tile.xCoord, tile.yCoord, tile.zCoord, model)
            || prior != null && !prior.matches(dimension, tile, model);
        if (prior != null && !conflict && !reportUnavailable(prior, identities)) {
            return;
        }
        if (!conflict && events.size() == MAX_EVENTS) {
            eventOverflow = true;
            return;
        }
        DirectoryEntry identity = prior == null ? null : prior.identity;
        long directoryTick = prior == null ? -1 : prior.directoryTick;
        if (conflict || ObservationLifecycle.directoryDue(directoryTick, tick)) {
            String name = meta.getLocalName();
            if (name == null || name.isEmpty()) {
                name = model;
            } else if (name.length() > 160) {
                name = name.substring(0, name.offsetByCodePoints(0, Math.min(160, name.codePointCount(0, name.length()))));
            }
            identity = new DirectoryEntry(id, dimension, tile.xCoord, tile.yCoord, tile.zCoord, model, name, conflict);
            if (queueDirectory(identity)) directoryTick = tick;
        }
        ChunkPosition chunk = new ChunkPosition(dimension, tile.xCoord >> 4, tile.zCoord >> 4);
        Unload chunkEpoch = chunkEpochs.putIfAbsent(chunk, null);
        Unload worldEpoch = worldEpochs.get(dimension);
        if (prior == null) trackedOrder.add(id);
        tracked.put(id, new Observation(identity, chunk, tick, chunkEpoch, worldEpoch, directoryTick, conflict));
        if (conflict) {
            recipeBoundaries.interrupt(id);
            missingIdentity = true;
            return;
        }
        long coveredFrom = -1;
        if (prior != null && prior.chunkEpoch == chunkEpoch && prior.worldEpoch == worldEpoch
            && tick > prior.tick && tick - prior.tick <= COVERAGE_MAX_TICKS) {
            if (coverage.size() == MAX_COVERAGE) eventOverflow = true;
            else {
                coverage.add(new Coverage(id, prior.tick, tick));
                frameFrom = Math.min(frameFrom, prior.tick);
                coveredFrom = prior.tick;
            }
        }
        Snapshot snapshot = snapshot(tile, meta, id, time);
        boolean startingBasic = meta instanceof MTEBasicMachine && snapshot.activity == Activity.IDLE
            && snapshot.progress == 0 && snapshot.maxProgress > 0;
        recipeBoundaries.sample(id, tick, coveredFrom, snapshot.activity, startingBasic);
        events.add(snapshot);
    }

    private Snapshot snapshot(BaseMetaTileEntity tile, IMetaTileEntity meta, UUID id, long time) {
        MTEMultiBlockBase multi = meta instanceof MTEMultiBlockBase ? (MTEMultiBlockBase) meta : null;
        boolean basic = meta instanceof MTEBasicMachine;
        boolean processing = basic || multi != null;
        boolean running = tile.isActive() && (!processing || tile.getMaxProgress() > 0) && !tile.wasShutdown();
        boolean blocked = !tile.isAllowedToWork() || (multi != null && !multi.mMachine);
        Activity activity = tile.wasShutdown() ? Activity.FAULTED : running ? Activity.RUNNING :
            !processing ? Activity.UNKNOWN : blocked ? Activity.BLOCKED : Activity.IDLE;
        boolean steam = tile.isSteampowered();
        Integer tier = !steam && meta instanceof MTETieredMachineBlock ? (int) ((MTETieredMachineBlock) meta).mTier : null;
        Long energy = null;
        EnergyKind kind = EnergyKind.UNKNOWN;
        if (processing) {
            kind = steam ? EnergyKind.STEAM : EnergyKind.CONSUMER;
            if (running && steam && meta instanceof MTEBasicMachineBronze) {
                energy = 2L * ((MTEBasicMachineBronze) meta).mEUt;
            } else if (running && !steam) {
                // GT5-U 单方块用正值表示耗电，多方块用负值表示耗电。
                if (basic) {
                    int rate = ((MTEBasicMachine) meta).mEUt;
                    energy = rate >= 0 ? Long.valueOf(rate) : null;
                } else {
                    long rate = multi instanceof MTEExtendedPowerMultiBlockBase
                        ? ((MTEExtendedPowerMultiBlockBase<?>) multi).lEUt : multi.mEUt;
                    kind = rate <= 0 ? EnergyKind.CONSUMER : EnergyKind.PRODUCER;
                    energy = rate == Long.MIN_VALUE ? null : Long.valueOf(Math.abs(rate));
                }
            } else if (!running && activity != Activity.FAULTED) {
                energy = 0L;
            }
        }
        return new Snapshot(id, ++sequence, tick, time, Availability.LOADED, activity, kind, energy, tier,
            Math.max(0, tile.getProgress()), Math.max(0, tile.getMaxProgress()), multi == null ? null : multi.mMachine,
            tile.isAllowedToWork());
    }

    private static final class ChunkPosition {
        final int dimension;
        final int x;
        final int z;

        ChunkPosition(int dimension, int x, int z) {
            this.dimension = dimension;
            this.x = x;
            this.z = z;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof ChunkPosition)) {
                return false;
            }
            ChunkPosition position = (ChunkPosition) other;
            return dimension == position.dimension && x == position.x && z == position.z;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * dimension + x) + z;
        }
    }

    private static final class Observation {
        final DirectoryEntry identity;
        final ChunkPosition chunk;
        final long tick;
        final Unload chunkEpoch;
        final Unload worldEpoch;
        final boolean conflict;
        long directoryTick;
        boolean unavailableReported;
        long removedTick = -1;
        long removedAt;

        Observation(DirectoryEntry identity, ChunkPosition chunk, long tick, Unload chunkEpoch, Unload worldEpoch,
            long directoryTick, boolean conflict) {
            this.identity = identity;
            this.chunk = chunk;
            this.tick = tick;
            this.chunkEpoch = chunkEpoch;
            this.worldEpoch = worldEpoch;
            this.directoryTick = directoryTick;
            this.conflict = conflict;
        }

        boolean matches(int dimension, BaseMetaTileEntity tile, String model) {
            return identity.dimension == dimension && identity.x == tile.xCoord && identity.y == tile.yCoord
                && identity.z == tile.zCoord && identity.modelId.equals(model);
        }
    }

    private static final class Harvest {
        final Observation prior;
        final WorldServer world;
        final Chunk chunk;
        final net.minecraft.world.ChunkPosition position;
        final BaseMetaTileEntity tile;
        final long confirmTick;
        final long observedAt;

        Harvest(Observation prior, WorldServer world, Chunk chunk, net.minecraft.world.ChunkPosition position,
            BaseMetaTileEntity tile, long confirmTick, long observedAt) {
            this.prior = prior;
            this.world = world;
            this.chunk = chunk;
            this.position = position;
            this.tile = tile;
            this.confirmTick = confirmTick;
            this.observedAt = observedAt;
        }
    }
}
