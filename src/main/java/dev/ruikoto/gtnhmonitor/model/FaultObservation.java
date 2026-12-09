package dev.ruikoto.gtnhmonitor.model;

import java.util.Objects;
import java.util.UUID;

/** 游戏线程已确认的故障变化，只携带脱离游戏对象的数据。 */
public final class FaultObservation {

    public enum Change {
        STARTED,
        RECOVERED,
        REMOVED
    }

    public enum Kind {
        ELECTRIC_POWER_LOSS,
        STEAM_SUPPLY_LOSS,
        STRUCTURE_INCOMPLETE,
        MAINTENANCE_FAILURE,
        OUTPUT_FAILURE,
        OVERHEAT,
        COMPUTATION_LOSS,
        CONSUMABLE_MISSING,
        STOPPED_RUNNING,
        CHUNK_UNLOADED,
        PROLONGED_IDLE,
        LOW_ENERGY_DRAW,
        MACHINE_REMOVED,
        OTHER;

        /** 是否为自定义报警规则产生的告警类别（与 GT 原生停机故障隔离）。 */
        public boolean isCustomAlert() {
            return this == STOPPED_RUNNING || this == CHUNK_UNLOADED || this == PROLONGED_IDLE
                || this == LOW_ENERGY_DRAW || this == MACHINE_REMOVED;
        }
    }

    public final UUID machineId;
    public final long sequence;
    public final long gameTick;
    public final long observedAt;
    public final Change change;
    public final Kind kind;
    public final String gtReason;
    public final boolean baseline;

    /**
     * 创建一条故障观察。机器拆除及类别为空的加工恢复适用于全部当前故障。
     * sequence 为当前服务器运行批次中此机器的观察序号，从 1 开始。
     */
    public FaultObservation(UUID machineId, long sequence, long gameTick, long observedAt, Change change, Kind kind,
        String gtReason) {
        this(machineId, sequence, gameTick, observedAt, change, kind, gtReason, false);
    }

    public FaultObservation(UUID machineId, long sequence, long gameTick, long observedAt, Change change, Kind kind,
        String gtReason, boolean baseline) {
        this.machineId = Objects.requireNonNull(machineId);
        this.change = Objects.requireNonNull(change);
        if (sequence < 1 || gameTick < 0 || observedAt < 0) {
            throw new IllegalArgumentException("无效的观察序号或时间");
        }
        if (change == Change.STARTED && kind == null) {
            throw new IllegalArgumentException("故障变化缺少故障类别");
        }
        if (change == Change.STARTED && (gtReason == null || gtReason.isEmpty())) {
            throw new IllegalArgumentException("故障变化缺少 GT 原始原因");
        }
        this.sequence = sequence;
        this.gameTick = gameTick;
        this.observedAt = observedAt;
        this.kind = kind;
        this.gtReason = gtReason;
        this.baseline = baseline;
    }
}
