package dev.ruikoto.gtnhmonitor.model;

import java.util.UUID;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 从游戏线程复制的单机观察。断开连接或卸载后保留最后一次运行信息。 */
public final class MachineSnapshot {

    public enum Availability { LOADED, UNLOADED, REMOVED, UNKNOWN }

    public enum Activity { RUNNING, IDLE, BLOCKED, FAULTED, NOT_APPLICABLE, UNKNOWN }

    public enum EnergyKind { EU, STEAM, OTHER, UNKNOWN }

    public final UUID machineId;
    public final UUID worldId;
    public final int dimension;
    public final int x;
    public final int y;
    public final int z;
    public final int metaId;
    public final String name;
    public final String machineClass;
    public final Availability availability;
    public final Activity activity;
    public final Boolean enabled;
    public final Boolean formed;
    public final EnergyKind energyKind;
    /** GregTech 电压等级序号，蒸汽和无法确定电压的机器为 null。 */
    public final Integer voltageTier;
    public final long observedAt;
    public final long sequence;
    public final long gameTick;
    public final int progress;
    public final int maxProgress;
    public final Long energyPerTick;
    public final int parallel;
    public final long runSequence;
    public final RecipeSnapshot recipe;
    public final List<RecipeSnapshot.Resource> pendingOutputs;
    public final Long removedAt;

    public MachineSnapshot(UUID machineId, UUID worldId, int dimension, int x, int y, int z, int metaId, String name,
        String machineClass, Availability availability, Activity activity, Boolean enabled, Boolean formed,
        EnergyKind energyKind, long observedAt, long sequence, long gameTick, int progress, int maxProgress,
        Long energyPerTick, RecipeSnapshot recipe) {
        this(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, availability, activity, enabled, formed,
            energyKind, observedAt, sequence, gameTick, progress, maxProgress, energyPerTick, 0, 0, recipe);
    }

    public MachineSnapshot(UUID machineId, UUID worldId, int dimension, int x, int y, int z, int metaId, String name,
        String machineClass, Availability availability, Activity activity, Boolean enabled, Boolean formed,
        EnergyKind energyKind, long observedAt, long sequence, long gameTick, int progress, int maxProgress,
        Long energyPerTick, int parallel, long runSequence, RecipeSnapshot recipe) {
        this(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, availability, activity, enabled, formed,
            energyKind, observedAt, sequence, gameTick, progress, maxProgress, energyPerTick, parallel, runSequence,
            recipe, Collections.emptyList());
    }

    public MachineSnapshot(UUID machineId, UUID worldId, int dimension, int x, int y, int z, int metaId, String name,
        String machineClass, Availability availability, Activity activity, Boolean enabled, Boolean formed,
        EnergyKind energyKind, long observedAt, long sequence, long gameTick, int progress, int maxProgress,
        Long energyPerTick, int parallel, long runSequence, RecipeSnapshot recipe,
        List<RecipeSnapshot.Resource> pendingOutputs) {
        this(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, availability, activity, enabled, formed,
            energyKind, observedAt, sequence, gameTick, progress, maxProgress, energyPerTick, parallel, runSequence,
            recipe, pendingOutputs, availability == Availability.REMOVED ? observedAt : null);
    }

    public MachineSnapshot(UUID machineId, UUID worldId, int dimension, int x, int y, int z, int metaId, String name,
        String machineClass, Availability availability, Activity activity, Boolean enabled, Boolean formed,
        EnergyKind energyKind, long observedAt, long sequence, long gameTick, int progress, int maxProgress,
        Long energyPerTick, int parallel, long runSequence, RecipeSnapshot recipe,
        List<RecipeSnapshot.Resource> pendingOutputs, Long removedAt) {
        this(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, availability, activity, enabled, formed,
            energyKind, null, observedAt, sequence, gameTick, progress, maxProgress, energyPerTick, parallel, runSequence,
            recipe, pendingOutputs, removedAt);
    }

    public MachineSnapshot(UUID machineId, UUID worldId, int dimension, int x, int y, int z, int metaId, String name,
        String machineClass, Availability availability, Activity activity, Boolean enabled, Boolean formed,
        EnergyKind energyKind, Integer voltageTier, long observedAt, long sequence, long gameTick, int progress,
        int maxProgress, Long energyPerTick, int parallel, long runSequence, RecipeSnapshot recipe,
        List<RecipeSnapshot.Resource> pendingOutputs, Long removedAt) {
        // 拆除即结束加工。区块卸载仍保留上次观测；拆除前的配方由历史记录保存。
        boolean removed = availability == Availability.REMOVED;
        this.machineId = machineId;
        this.worldId = worldId;
        this.dimension = dimension;
        this.x = x;
        this.y = y;
        this.z = z;
        this.metaId = metaId;
        this.name = name;
        this.machineClass = machineClass;
        this.availability = availability;
        this.activity = removed ? Activity.NOT_APPLICABLE : activity;
        this.enabled = enabled;
        this.formed = formed;
        this.energyKind = energyKind;
        this.voltageTier = voltageTier;
        this.observedAt = observedAt;
        this.sequence = sequence;
        this.gameTick = gameTick;
        this.progress = removed ? 0 : progress;
        this.maxProgress = removed ? 0 : maxProgress;
        this.energyPerTick = removed ? null : energyPerTick;
        this.parallel = removed ? 0 : parallel;
        this.runSequence = removed ? 0 : runSequence;
        this.recipe = removed ? null : recipe;
        this.pendingOutputs = removed || pendingOutputs == null || pendingOutputs.isEmpty() ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(pendingOutputs));
        this.removedAt = removedAt;
    }

    public MachineSnapshot withAvailability(Availability next, long time, long nextSequence, long tick) {
        Long nextRemovedAt = next == Availability.REMOVED ? (removedAt != null ? removedAt : time) : null;
        return new MachineSnapshot(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, next, activity,
            enabled, formed, energyKind, voltageTier, time, nextSequence, tick, progress, maxProgress, energyPerTick, parallel,
            runSequence, recipe, pendingOutputs, nextRemovedAt);
    }

    public MachineSnapshot withRemovedAt(Long time) {
        return new MachineSnapshot(machineId, worldId, dimension, x, y, z, metaId, name, machineClass, availability,
            activity, enabled, formed, energyKind, voltageTier, observedAt, sequence, gameTick, progress, maxProgress,
            energyPerTick, parallel, runSequence, recipe, pendingOutputs, time);
    }
}
