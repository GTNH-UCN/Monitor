package dev.ruikoto.gtnhplatform.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.ruikoto.gtnhplatform.game.CaptureSender;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Activity;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Availability;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Coverage;
import dev.ruikoto.gtnhplatform.game.GameProtocol.DirectoryEntry;
import dev.ruikoto.gtnhplatform.game.GameProtocol.EnergyKind;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Event;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Gap;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Snapshot;
import dev.ruikoto.gtnhplatform.game.RestoredIdentities;
import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEBasicMachineBronze;
import gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.metatileentity.implementations.MTETieredMachineBlock;

/** 分批遍历已加载方块实体。只读取现有标识和已知机器的公开运行状态。 */
final class ForgeObserver {

    private static final int TILES_PER_TICK = 48;
    private static final long MAX_SCAN_NANOS = 1_500_000;
    private static final int MAX_TRACKED = 12000;
    private static final int FLUSH_EVERY_TICKS = 20;
    private static final int COVERAGE_MAX_TICKS = 40;
    private final CaptureSender sender;
    private final Map<Integer, Integer> worldOffsets = new HashMap<>();
    private final Map<ChunkPosition, Long> chunkEpochs = new HashMap<>();
    private final Map<Integer, Long> worldEpochs = new HashMap<>();
    private final Map<UUID, Observation> tracked = new HashMap<>();
    private final List<Coverage> coverage = new ArrayList<>();
    private final List<DirectoryEntry> directory = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private long tick;
    private long sequence;
    private long frameFrom;
    private int worldOffset;
    private boolean missingIdentity;

    ForgeObserver(CaptureSender sender) {
        this.sender = Objects.requireNonNull(sender);
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        tick++;
        long time = System.currentTimeMillis();
        RestoredIdentities identities = sender.identities();
        if (identities == null) {
            missingIdentity = true;
        } else {
            WorldServer[] worlds = DimensionManager.getWorlds();
            long stop = System.nanoTime() + MAX_SCAN_NANOS;
            int worldCount = worlds.length;
            for (int i = 0; i < worldCount && System.nanoTime() < stop; i++) {
                WorldServer world = worlds[Math.floorMod(worldOffset++, worldCount)];
                scan(world, Math.max(1, TILES_PER_TICK / worldCount), time, stop, identities);
            }
        }
        if (tick % FLUSH_EVERY_TICKS != 0) {
            return;
        }
        if (!events.isEmpty() || !directory.isEmpty() || missingIdentity) {
            List<Gap> gaps = missingIdentity
                ? Collections.singletonList(new Gap(tick - FLUSH_EVERY_TICKS + 1, tick + 1, "identity_unavailable"))
                : Collections.emptyList();
            sender.offer(new Frame(frameFrom, tick + 1, time, coverage, events, gaps, directory));
        }
        coverage.clear();
        directory.clear();
        events.clear();
        missingIdentity = false;
        frameFrom = tick + 1;
    }

    @SubscribeEvent
    public void chunkUnloaded(ChunkEvent.Unload event) {
        if (!event.world.isRemote) {
            ChunkPosition key = new ChunkPosition(event.world.provider.dimensionId, event.getChunk().xPosition,
                event.getChunk().zPosition);
            chunkEpochs.computeIfPresent(key, (position, epoch) -> epoch + 1);
        }
    }

    @SubscribeEvent
    public void worldUnloaded(WorldEvent.Unload event) {
        if (!event.world.isRemote) {
            int dimension = event.world.provider.dimensionId;
            worldEpochs.merge(dimension, 1L, Long::sum);
            worldOffsets.remove(dimension);
        }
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
        UUID id = tile instanceof ExistingMachineId ? ((ExistingMachineId) tile).gtnhplatform$existingMachineId() : null;
        if (id == null) {
            missingIdentity = true;
            return;
        }
        Observation prior = tracked.get(id);
        if (prior == null && tracked.size() >= MAX_TRACKED) {
            missingIdentity = true;
            return;
        }
        String model = "gregtech." + tile.getMetaTileID();
        if (prior != null && prior.conflict) {
            return;
        }
        boolean conflict = identities.conflicts(id, dimension, tile.xCoord, tile.yCoord, tile.zCoord, model)
            || prior != null && (prior.x != tile.xCoord || prior.y != tile.yCoord
            || prior.z != tile.zCoord || prior.dimension != dimension || !prior.model.equals(model));
        if (prior == null || conflict) {
            String name = meta.getLocalName();
            if (name == null || name.isEmpty()) {
                name = model;
            } else if (name.length() > 160) {
                name = name.substring(0, name.offsetByCodePoints(0, Math.min(160, name.codePointCount(0, name.length()))));
            }
            directory.add(new DirectoryEntry(id, dimension, tile.xCoord, tile.yCoord, tile.zCoord, model, name, conflict));
        }
        if (conflict) {
            tracked.put(id, new Observation(dimension, tile.xCoord, tile.yCoord, tile.zCoord, model, tick, 0, 0, true));
            missingIdentity = true;
            return;
        }
        ChunkPosition chunk = new ChunkPosition(dimension, tile.xCoord >> 4, tile.zCoord >> 4);
        long chunkEpoch = chunkEpochs.computeIfAbsent(chunk, ignored -> 0L);
        long worldEpoch = worldEpochs.getOrDefault(dimension, 0L);
        if (prior != null && prior.chunkEpoch == chunkEpoch && prior.worldEpoch == worldEpoch
            && tick > prior.tick && tick - prior.tick <= COVERAGE_MAX_TICKS) {
            coverage.add(new Coverage(id, prior.tick, tick));
            frameFrom = Math.min(frameFrom, prior.tick);
        }
        tracked.put(id, new Observation(dimension, tile.xCoord, tile.yCoord, tile.zCoord, model, tick, chunkEpoch,
            worldEpoch, false));
        events.add(snapshot(tile, meta, id, time));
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
        final int dimension;
        final int x;
        final int y;
        final int z;
        final String model;
        final long tick;
        final long chunkEpoch;
        final long worldEpoch;
        final boolean conflict;

        Observation(int dimension, int x, int y, int z, String model, long tick, long chunkEpoch, long worldEpoch,
            boolean conflict) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.model = model;
            this.tick = tick;
            this.chunkEpoch = chunkEpoch;
            this.worldEpoch = worldEpoch;
            this.conflict = conflict;
        }
    }
}
