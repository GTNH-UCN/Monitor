package dev.ruikoto.gtnhmonitor.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.google.gson.Gson;

import dev.ruikoto.gtnhmonitor.model.EnergySource;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;

final class SnapshotHistory {

    static final Gson GSON = new Gson();
    static final long MINUTE = 60_000L;
    static final long QUARTER = 15 * MINUTE;
    static final long DAY = 24 * 60 * MINUTE;
    // 复用已绑定的列，在 SQLite 内生成恢复快照。配方和待输出物品不进入每轮写入的 JSON。
    private static final String STATE_JSON = "json_object('machineId',?1,'worldId',?2,'dimension',?3,"
        + "'x',?4,'y',?5,'z',?6,'metaId',?7,'name',?8,'machineClass',?9,'observedAt',?11,"
        + "'sequence',?13,'availability',?14,'activity',?15,"
        + "'enabled',json(CASE ?16 WHEN 1 THEN 'true' WHEN 0 THEN 'false' ELSE 'null' END),"
        + "'formed',json(CASE ?17 WHEN 1 THEN 'true' WHEN 0 THEN 'false' ELSE 'null' END),"
        + "'energyKind',?18,'energyPerTick',?19,'voltageTier',?22,'removedAt',?25,'gameTick',?26,"
        + "'progress',?27,'maxProgress',?28,'parallel',?29,'runSequence',?30,'pendingOutputs',json_array())";
    private final Connection connection;
    EnergySource energySource;

    SnapshotHistory(Connection connection) {
        this.connection = connection;
    }

    void record(List<MachineSnapshot> snapshots, long runId, long maxGap, boolean tracking) throws SQLException {
        EnergyHistory energy = tracking && energySource != null ? new EnergyHistory(energySource, runId) : null;
        final String latest = "SELECT m.observed_at,m.run_id,m.sequence,m.availability,m.activity,m.enabled,m.formed,"
            + "m.energy_kind,m.energy_per_tick,m.recipe_id,m.tracking,m.group_id,m.group_name,"
            + "m.world_id,m.meta_id,m.energy_tick,coalesce(m.voltage_tier,-1) AS tier,"
            + "l.group_id AS current_group_id,g.name AS current_group_name"
            + " FROM machines m LEFT JOIN machine_labels l USING(machine_id)"
            + " LEFT JOIN public_groups g ON g.id=l.group_id WHERE m.machine_id=?";
        try (PreparedStatement select = connection.prepareStatement(latest);
            PreparedStatement save = connection.prepareStatement(
                "INSERT INTO machines(machine_id,world_id,dimension,x,y,z,meta_id,name,machine_class,first_seen,"
                    + "observed_at,run_id,sequence,availability,activity,enabled,formed,energy_kind,energy_per_tick,"
                    + "recipe_id,tracking,snapshot_json,group_id,group_name,removed_at,energy_tick,voltage_tier)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?," + STATE_JSON + ",?23,?24,?25,?31,?22)"
                    + " ON CONFLICT(machine_id) DO UPDATE SET world_id=excluded.world_id,"
                    + "dimension=excluded.dimension,x=excluded.x,y=excluded.y,z=excluded.z,meta_id=excluded.meta_id,"
                    + "name=excluded.name,machine_class=excluded.machine_class,observed_at=excluded.observed_at,"
                    + "run_id=excluded.run_id,sequence=excluded.sequence,availability=excluded.availability,"
                    + "activity=excluded.activity,enabled=excluded.enabled,formed=excluded.formed,"
                    + "energy_kind=excluded.energy_kind,energy_per_tick=excluded.energy_per_tick,"
                    + "energy_tick=excluded.energy_tick,voltage_tier=excluded.voltage_tier,"
                    + "recipe_id=excluded.recipe_id,tracking=excluded.tracking,snapshot_json=excluded.snapshot_json,"
                    + "group_id=excluded.group_id,group_name=excluded.group_name,"
                    + "removed_at=CASE WHEN excluded.availability='REMOVED'"
                    + " THEN COALESCE(machines.removed_at,excluded.removed_at) ELSE NULL END");
            PreparedStatement recipe = connection.prepareStatement(
                "INSERT INTO recipe_snapshots(id,recipe_json) VALUES(?,?) ON CONFLICT(id) DO NOTHING");
            PreparedStatement event = connection.prepareStatement(
                "INSERT INTO machine_state_events(machine_id,observed_at,run_id,sequence,game_tick,availability,"
                    + "activity,enabled,formed,energy_kind,recipe_id,group_id,group_name,recipe_sequence)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
            PreparedStatement gaps = connection.prepareStatement(
                "SELECT 1 FROM data_gaps WHERE (machine_id=? OR machine_id IS NULL) AND from_at<? AND to_at>? LIMIT 1");
            PreparedStatement gap = connection.prepareStatement(
                "INSERT INTO data_gaps(machine_id,from_at,to_at,reason) VALUES(?,?,?,?)");
            PreparedStatement metric = connection.prepareStatement(
                "INSERT INTO metric_buckets(machine_id,started_at,bucket_ms,observed_ms,running_ms,unknown_ms,"
                    + "unloaded_ms,energy_observed_ms,energy_weighted) VALUES(?,?,?,?,?,?,?,?,?)"
                    + " ON CONFLICT(machine_id,bucket_ms,started_at) DO UPDATE SET"
                    + " observed_ms=observed_ms+excluded.observed_ms,running_ms=running_ms+excluded.running_ms,"
                    + " unknown_ms=unknown_ms+excluded.unknown_ms,unloaded_ms=unloaded_ms+excluded.unloaded_ms,"
                    + " energy_observed_ms=energy_observed_ms+excluded.energy_observed_ms,"
                    + " energy_weighted=energy_weighted+excluded.energy_weighted");
            PreparedStatement daily = connection.prepareStatement(
                "INSERT INTO daily_rollups(machine_id,started_at,observed_ms,running_ms,unknown_ms,unloaded_ms)"
                    + " VALUES(?,?,?,?,?,?) ON CONFLICT(machine_id,started_at) DO UPDATE SET"
                    + " observed_ms=observed_ms+excluded.observed_ms,running_ms=running_ms+excluded.running_ms,"
                    + " unknown_ms=unknown_ms+excluded.unknown_ms,unloaded_ms=unloaded_ms+excluded.unloaded_ms")) {
            Set<String> savedTemplates = new HashSet<>();
            for (MachineSnapshot snapshot : snapshots) {
                final String machineId = snapshot.machineId.toString();
                Previous previous = previous(select, machineId);
                if (previous != null && (runId < previous.runId || (runId == previous.runId
                    && snapshot.sequence <= previous.sequence))) continue;

                long now = previous == null ? snapshot.observedAt : Math.max(snapshot.observedAt, previous.at);
                boolean continuous = false;
                if (previous != null && tracking && previous.tracking && now > previous.at) {
                    if (runId != previous.runId) {
                        writeGap(gap, machineId, previous.at, now, "server_restart");
                    } else if (previous.availability.equals(Availability.UNLOADED.name()) && now - previous.at > maxGap) {
                        writeGap(gap, machineId, previous.at, now, "chunk_unloaded");
                    } else if (now - previous.at > maxGap) {
                        writeGap(gap, machineId, previous.at, now, "sampling_gap");
                    } else if (!hasGap(gaps, machineId, previous.at, now)) {
                        continuous = true;
                        account(metric, daily, machineId, previous, now);
                    }
                }
                if (energy != null && previous != null) energy.observe(previous, snapshot, continuous);

                String recipeId = snapshot.recipe == null || !tracking ? null : snapshot.recipe.recipeId;
                Long groupId = previous == null ? null : previous.currentGroupId;
                String groupName = previous == null ? null : previous.currentGroupName;
                boolean changed = tracking && (previous == null || previous.runId != runId
                    || !previous.tracking || previous.differs(snapshot, recipeId, groupId, groupName));
                if (recipeId != null && changed && savedTemplates.add(recipeId)) {
                    recipe.setString(1, recipeId);
                    recipe.setString(2, GSON.toJson(snapshot.recipe));
                    recipe.executeUpdate();
                }
                // 时钟回拨时 observed_at 被钳制，不能把新的 tick 配给旧时间作为下轮积分起点。
                if (energy != null && now == snapshot.observedAt) save.setLong(31, snapshot.gameTick);
                else save.setNull(31, Types.BIGINT);
                saveSnapshot(save, snapshot, machineId, now, runId, recipeId, tracking, groupId, groupName);
                if (changed) stateEvent(event, snapshot, machineId, now, runId, recipeId, groupId, groupName);
            }
            if (energy != null) energy.flush(connection);
        }
    }

    private static Previous previous(PreparedStatement select, String machineId) throws SQLException {
        select.setString(1, machineId);
        try (ResultSet rows = select.executeQuery()) {
            return rows.next() ? new Previous(rows) : null;
        }
    }

    private static boolean hasGap(PreparedStatement gaps, String machineId, long from, long to) throws SQLException {
        gaps.setString(1, machineId);
        gaps.setLong(2, to);
        gaps.setLong(3, from);
        try (ResultSet rows = gaps.executeQuery()) {
            return rows.next();
        }
    }

    static void writeGap(PreparedStatement gap, String machineId, long from, long to, String reason)
        throws SQLException {
        gap.setString(1, machineId);
        gap.setLong(2, from);
        gap.setLong(3, to);
        gap.setString(4, reason);
        gap.executeUpdate();
    }

    private static void account(PreparedStatement metric, PreparedStatement daily, String machineId, Previous old,
        long to) throws SQLException {
        boolean unloaded = old.availability.equals(Availability.UNLOADED.name());
        boolean observed = old.availability.equals(Availability.LOADED.name())
            && !old.activity.equals(Activity.UNKNOWN.name()) && !old.activity.equals(Activity.NOT_APPLICABLE.name());
        boolean running = observed && old.activity.equals(Activity.RUNNING.name());
        boolean energyObserved = running && old.energyPerTick != null;
        for (long at = old.at; at < to;) {
            long minute = at - at % MINUTE;
            long day = at - at % DAY;
            long stop = Math.min(to, minute + MINUTE);
            long duration = stop - at;
            long observedMs = observed ? duration : 0;
            long runningMs = running ? duration : 0;
            long unknownMs = !observed && !unloaded ? duration : 0;
            long unloadedMs = unloaded ? duration : 0;
            metric.setString(1, machineId);
            metric.setLong(2, minute);
            metric.setLong(3, MINUTE);
            metric.setLong(4, observedMs);
            metric.setLong(5, runningMs);
            metric.setLong(6, unknownMs);
            metric.setLong(7, unloadedMs);
            metric.setLong(8, energyObserved ? duration : 0);
            metric.setDouble(9, energyObserved ? old.energyPerTick.doubleValue() * duration : 0);
            metric.executeUpdate();
            daily.setString(1, machineId);
            daily.setLong(2, day);
            daily.setLong(3, observedMs);
            daily.setLong(4, runningMs);
            daily.setLong(5, unknownMs);
            daily.setLong(6, unloadedMs);
            daily.executeUpdate();
            at = stop;
        }
    }

    private static void saveSnapshot(PreparedStatement save, MachineSnapshot s, String machineId, long at, long runId,
        String recipeId, boolean tracking, Long groupId, String groupName) throws SQLException {
        save.setString(1, machineId);
        save.setString(2, s.worldId.toString());
        save.setInt(3, s.dimension);
        save.setInt(4, s.x);
        save.setInt(5, s.y);
        save.setInt(6, s.z);
        save.setInt(7, s.metaId);
        save.setString(8, s.name);
        save.setString(9, s.machineClass);
        save.setLong(10, at);
        save.setLong(11, at);
        save.setLong(12, runId);
        save.setLong(13, s.sequence);
        save.setString(14, s.availability.name());
        save.setString(15, s.activity.name());
        setBoolean(save, 16, s.enabled);
        setBoolean(save, 17, s.formed);
        save.setString(18, s.energyKind.name());
        setLong(save, 19, s.energyPerTick);
        save.setString(20, recipeId);
        save.setBoolean(21, tracking);
        if (s.voltageTier == null) save.setNull(22, Types.INTEGER);
        else save.setInt(22, s.voltageTier);
        setLong(save, 23, groupId);
        save.setString(24, groupName);
        Long removedAt = s.availability == Availability.REMOVED ? (s.removedAt != null ? s.removedAt : at) : null;
        setLong(save, 25, removedAt);
        save.setLong(26, s.gameTick);
        save.setInt(27, s.progress);
        save.setInt(28, s.maxProgress);
        save.setInt(29, s.parallel);
        save.setLong(30, s.runSequence);
        save.executeUpdate();
    }

    private static void stateEvent(PreparedStatement event, MachineSnapshot s, String machineId, long at, long runId,
        String recipeId, Long groupId, String groupName) throws SQLException {
        event.setString(1, machineId);
        event.setLong(2, at);
        event.setLong(3, runId);
        event.setLong(4, s.sequence);
        event.setLong(5, s.gameTick);
        event.setString(6, s.availability.name());
        event.setString(7, s.activity.name());
        setBoolean(event, 8, s.enabled);
        setBoolean(event, 9, s.formed);
        event.setString(10, s.energyKind.name());
        event.setString(11, recipeId);
        setLong(event, 12, groupId);
        event.setString(13, groupName);
        setLong(event, 14, recipeId == null || s.runSequence <= 0 ? null : s.runSequence);
        event.executeUpdate();
    }

    static void setLong(PreparedStatement sql, int index, Long value) throws SQLException {
        if (value == null) sql.setNull(index, Types.BIGINT);
        else sql.setLong(index, value);
    }

    static Long getLong(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }

    private static void setBoolean(PreparedStatement sql, int index, Boolean value) throws SQLException {
        if (value == null) sql.setNull(index, Types.BOOLEAN);
        else sql.setBoolean(index, value);
    }

    static Boolean getBoolean(ResultSet rows, String column) throws SQLException {
        boolean value = rows.getBoolean(column);
        return rows.wasNull() ? null : value;
    }

    static final class Previous {

        final long at;
        final String worldId;
        final int metaId, tier;
        final Long energyTick;
        private final long runId;
        private final long sequence;
        final String availability;
        final String activity;
        private final Boolean enabled;
        private final Boolean formed;
        final String energyKind;
        final Long energyPerTick;
        private final String recipeId;
        private final boolean tracking;
        private final Long groupId;
        private final String groupName;
        private final Long currentGroupId;
        private final String currentGroupName;

        private Previous(ResultSet rows) throws SQLException {
            at = rows.getLong("observed_at");
            worldId = rows.getString("world_id");
            metaId = rows.getInt("meta_id");
            tier = rows.getInt("tier");
            energyTick = getLong(rows, "energy_tick");
            runId = rows.getLong("run_id");
            sequence = rows.getLong("sequence");
            availability = rows.getString("availability");
            activity = rows.getString("activity");
            enabled = getBoolean(rows, "enabled");
            formed = getBoolean(rows, "formed");
            energyKind = rows.getString("energy_kind");
            energyPerTick = getLong(rows, "energy_per_tick");
            recipeId = rows.getString("recipe_id");
            tracking = rows.getBoolean("tracking");
            groupId = getLong(rows, "group_id");
            groupName = rows.getString("group_name");
            currentGroupId = getLong(rows, "current_group_id");
            currentGroupName = rows.getString("current_group_name");
        }

        private boolean differs(MachineSnapshot s, String newRecipeId, Long newGroupId, String newGroupName) {
            return !availability.equals(s.availability.name()) || !activity.equals(s.activity.name())
                || !Objects.equals(enabled, s.enabled) || !Objects.equals(formed, s.formed)
                || !energyKind.equals(s.energyKind.name()) || !Objects.equals(recipeId, newRecipeId)
                || !Objects.equals(groupId, newGroupId) || !Objects.equals(groupName, newGroupName);
        }
    }
}
