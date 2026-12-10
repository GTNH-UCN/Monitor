package dev.ruikoto.gtnhmonitor.qq;

import java.util.Objects;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;

/** 故障事务交给 QQ outbox 的业务数据，与 Forge 对象无关。 */
public final class QqFault {

    public final long incidentId;
    public final UUID machineId;
    public final String machineName;
    public final int dimension;
    public final int x;
    public final int y;
    public final int z;
    public final FaultObservation.Kind kind;
    public final FaultObservation.Change change;
    public final long observedAt;
    public final boolean bypassAllowedFilter;
    public final String detail;

    public QqFault(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
        FaultObservation.Kind kind, FaultObservation.Change change, long observedAt) {
        this(incidentId, machineId, machineName, dimension, x, y, z, kind, change, observedAt, false, null);
    }

    public QqFault(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
        FaultObservation.Kind kind, FaultObservation.Change change, long observedAt, boolean bypassAllowedFilter) {
        this(incidentId, machineId, machineName, dimension, x, y, z, kind, change, observedAt, bypassAllowedFilter, null);
    }

    public QqFault(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
        FaultObservation.Kind kind, FaultObservation.Change change, long observedAt, boolean bypassAllowedFilter,
        String detail) {
        if (incidentId <= 0 || observedAt < 0 || change == FaultObservation.Change.REMOVED) {
            throw new IllegalArgumentException("无效的通知故障观察");
        }
        this.incidentId = incidentId;
        this.machineId = Objects.requireNonNull(machineId);
        this.machineName = Objects.requireNonNull(machineName);
        this.dimension = dimension;
        this.x = x;
        this.y = y;
        this.z = z;
        this.kind = Objects.requireNonNull(kind);
        this.change = Objects.requireNonNull(change);
        this.observedAt = observedAt;
        this.bypassAllowedFilter = bypassAllowedFilter;
        this.detail = detail == null || detail.trim().isEmpty() ? null : detail.trim();
    }
}
