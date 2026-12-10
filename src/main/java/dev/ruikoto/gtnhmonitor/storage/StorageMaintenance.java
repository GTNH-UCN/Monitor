package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 局部清理和空间统计，仅维护监控数据库自身的数据。 */
public final class StorageMaintenance {

    private static final long MIB = 1024L * 1024L;
    private static final long ROLL_BATCH = 6 * 60 * SnapshotHistory.MINUTE;
    private final Connection connection;
    private final Path path;
    private boolean historyPaused;
    private long budgetGapId;

    StorageMaintenance(Connection connection, Path path) {
        this.connection = connection;
        this.path = path;
    }

    boolean historyPaused() {
        return historyPaused;
    }

    Result run(long now, int historyDays, int dailyDays, long budgetBytes) throws SQLException, IOException {
        if (now < 0 || historyDays < 1 || dailyDays < historyDays || dailyDays > 3_650 || budgetBytes < 1) {
            throw new IllegalArgumentException("无效的历史保留策略");
        }
        long historyCut = Math.max(0, now - historyDays * SnapshotHistory.DAY);
        long dailyCut = Math.max(0, now - dailyDays * SnapshotHistory.DAY);
        long fineBefore = Math.max(0, now - SnapshotHistory.DAY);
        fineBefore -= fineBefore % SnapshotHistory.QUARTER;
        long rollBefore = fineBefore;
        long removedCutoff = Math.max(0, now - SnapshotHistory.DAY);
        List<UUID> purged = new ArrayList<>();
        List<Long> closedIncidents = new ArrayList<>();
        MonitorDatabase.transaction(connection, () -> {
            purged.addAll(purgeRemovedMachines(removedCutoff, now, closedIncidents));
            expire(historyCut, dailyCut, now);
            rollup(rollBefore);
        });

        long dataBytes = (pragma("page_count") - pragma("freelist_count")) * pragma("page_size");
        long reserve = Math.min(64 * MIB, budgetBytes / 8);
        boolean pause = dataBytes >= budgetBytes - reserve;
        if (pause && !historyPaused) {
            try (PreparedStatement gap = connection.prepareStatement(
                "INSERT INTO data_gaps(from_at,to_at,reason) VALUES(?,?,'history_budget') RETURNING id")) {
                gap.setLong(1, now);
                gap.setLong(2, now);
                try (ResultSet rows = gap.executeQuery()) {
                    if (!rows.next()) throw new SQLException("无法登记空间不足的采样缺口");
                    budgetGapId = rows.getLong(1);
                }
            }
        } else if (historyPaused) {
            advanceBudgetGap(now);
        }
        historyPaused = pause;
        try (Statement sql = connection.createStatement()) {
            sql.execute("PRAGMA wal_checkpoint(PASSIVE)");
        }
        Path wal = path.resolveSibling(path.getFileName() + "-wal");
        long walBytes = Files.isRegularFile(wal) ? Files.size(wal) : 0L;
        return new Result(dataBytes, walBytes, budgetBytes, reserve, historyPaused, purged, closedIncidents);
    }

    void advanceBudgetGap(long now) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "UPDATE data_gaps SET to_at=max(to_at,?) WHERE id=? AND reason='history_budget'")) {
            sql.setLong(1, now);
            sql.setLong(2, budgetGapId);
            sql.executeUpdate();
        }
    }

    private void expire(long historyCut, long dailyCut, long now) throws SQLException {
        deleteBefore("machine_state_events", "observed_at", historyCut);
        deleteBefore("fault_incidents", "ended_at", historyCut);
        // 部分粒度的桶跨越截止时间时保留整桶，网页会标明聚合粒度。
        deleteBefore("metric_buckets", "started_at", Math.max(0, historyCut - SnapshotHistory.QUARTER));
        deleteBefore("data_gaps", "to_at", historyCut);
        deleteBefore("daily_rollups", "started_at", dailyCut - dailyCut % SnapshotHistory.DAY);
        deleteBefore("audit_events", "occurred_at", dailyCut);
        deleteBefore("silences", "until_at", now);
        try (Statement sql = connection.createStatement()) {
            sql.executeUpdate("DELETE FROM recipe_snapshots WHERE rowid IN (SELECT r.rowid FROM recipe_snapshots r"
                + " WHERE NOT EXISTS (SELECT 1 FROM machines m WHERE m.recipe_id=r.id)"
                + " AND NOT EXISTS (SELECT 1 FROM machine_state_events e WHERE e.recipe_id=r.id) LIMIT 1000)");
        }
    }

    /** 永久清理已移除满 24 小时的机器及其关联外键记录，关闭残留未结故障，并保留历史故障与日汇总。 */
    private List<UUID> purgeRemovedMachines(long cutoff, long now, List<Long> closedIncidents) throws SQLException {
        List<UUID> removed = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
            "SELECT machine_id FROM machines WHERE availability='REMOVED'"
                + " AND (removed_at<=? OR (removed_at IS NULL AND observed_at<=?)) LIMIT 500")) {
            select.setLong(1, cutoff);
            select.setLong(2, cutoff);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) removed.add(UUID.fromString(rows.getString(1)));
            }
        }
        if (removed.isEmpty()) return removed;
        try (PreparedStatement retainFaultMachine = connection.prepareStatement(
            "UPDATE fault_incidents SET location=(SELECT json_set(COALESCE(fault_incidents.location,"
                + " json_object('dimension',dimension,'x',x,'y',y,'z',z,'name',name)), '$.metaId',meta_id)"
                + " FROM machines WHERE machine_id=fault_incidents.machine_id) WHERE machine_id=?");
            PreparedStatement close = connection.prepareStatement(
            "UPDATE fault_incidents SET ended_at=max(started_at, ?), end_change='REMOVED'"
                + " WHERE machine_id=? AND ended_at IS NULL RETURNING id")) {
            for (UUID id : removed) {
                // 保留故障历史的原位置和 GT 型号，删除机器资料后仍可用显示包翻译名称。
                retainFaultMachine.setString(1, id.toString());
                retainFaultMachine.executeUpdate();
                close.setLong(1, now);
                close.setString(2, id.toString());
                try (ResultSet rows = close.executeQuery()) {
                    while (rows.next()) closedIncidents.add(rows.getLong(1));
                }
            }
        }
        pruneAlertRulesForRemovedMachines(removed);
        String[] childTables = {
            "DELETE FROM machine_labels WHERE machine_id=?",
            "DELETE FROM favorites WHERE machine_id=?",
            "DELETE FROM machine_state_events WHERE machine_id=?",
            "DELETE FROM metric_buckets WHERE machine_id=?",
            "DELETE FROM silences WHERE machine_id=?",
            "DELETE FROM fault_observation_order WHERE machine_id=?",
            "DELETE FROM data_gaps WHERE machine_id=?",
            "DELETE FROM user_hidden_machines WHERE scope='MACHINE' AND target_key=?",
            "DELETE FROM machines WHERE machine_id=?",
        };
        for (String sql : childTables) {
            try (PreparedStatement delete = connection.prepareStatement(sql)) {
                for (UUID id : removed) {
                    delete.setString(1, id.toString());
                    delete.addBatch();
                }
                delete.executeBatch();
            }
        }
        return removed;
    }

    /** 清理已删除机器在单机报警规则中的目标项；若整条规则已无剩余目标则一并删除规则。 */
    private void pruneAlertRulesForRemovedMachines(List<UUID> removed) throws SQLException {
        Set<Long> affectedRuleIds = new LinkedHashSet<>();
        try (PreparedStatement select = connection.prepareStatement(
            "SELECT DISTINCT t.rule_id FROM alert_rule_targets t"
                + " JOIN alert_rules r ON r.id=t.rule_id"
                + " WHERE r.scope='MACHINE' AND t.target_key=?")) {
            for (UUID id : removed) {
                select.setString(1, id.toString());
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) affectedRuleIds.add(rows.getLong(1));
                }
            }
        }
        try (PreparedStatement deleteTargets = connection.prepareStatement(
            "DELETE FROM alert_rule_targets WHERE target_key=?"
                + " AND rule_id IN (SELECT id FROM alert_rules WHERE scope='MACHINE')")) {
            for (UUID id : removed) {
                deleteTargets.setString(1, id.toString());
                deleteTargets.addBatch();
            }
            deleteTargets.executeBatch();
        }
        try (PreparedStatement queryRemaining = connection.prepareStatement(
            "SELECT target_key,target_label FROM alert_rule_targets WHERE rule_id=? ORDER BY rowid");
            PreparedStatement deleteRule = connection.prepareStatement("DELETE FROM alert_rules WHERE id=?");
            PreparedStatement updateRule = connection.prepareStatement(
                "UPDATE alert_rules SET target_key=?,target_label=? WHERE id=?")) {
            for (Long ruleId : affectedRuleIds) {
                List<MonitorHistory.AlertRuleTarget> remaining = new ArrayList<>();
                queryRemaining.setLong(1, ruleId);
                try (ResultSet rows = queryRemaining.executeQuery()) {
                    while (rows.next()) {
                        remaining.add(new MonitorHistory.AlertRuleTarget(rows.getString(1), rows.getString(2)));
                    }
                }
                if (remaining.isEmpty()) {
                    deleteRule.setLong(1, ruleId);
                    deleteRule.executeUpdate();
                } else {
                    updateRule.setString(1, remaining.get(0).targetKey);
                    updateRule.setString(2, MonitorHistory.summarizeTargets(remaining));
                    updateRule.setLong(3, ruleId);
                    updateRule.executeUpdate();
                }
            }
        }
        // 兼容兜底：清理可能不含子表记录的旧孤立规则行
        try (PreparedStatement deleteLegacy = connection.prepareStatement(
            "DELETE FROM alert_rules WHERE scope='MACHINE' AND target_key=?"
                + " AND NOT EXISTS (SELECT 1 FROM alert_rule_targets t WHERE t.rule_id=alert_rules.id)")) {
            for (UUID id : removed) {
                deleteLegacy.setString(1, id.toString());
                deleteLegacy.addBatch();
            }
            deleteLegacy.executeBatch();
        }
    }

    private void deleteBefore(String table, String time, long cutoff) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
            "DELETE FROM " + table + " WHERE rowid IN (SELECT rowid FROM " + table + " WHERE " + time
                + "<? ORDER BY " + time + " LIMIT 10000)")) {
            delete.setLong(1, cutoff);
            delete.executeUpdate();
        }
    }

    private void rollup(long before) throws SQLException {
        long oldest;
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT started_at FROM metric_buckets WHERE bucket_ms=? AND started_at<? ORDER BY started_at LIMIT 1")) {
            query.setLong(1, SnapshotHistory.MINUTE);
            query.setLong(2, before);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return;
                oldest = rows.getLong(1);
            }
        }
        long next = Math.min(before, oldest - oldest % SnapshotHistory.QUARTER + ROLL_BATCH);
        try (PreparedStatement compact = connection.prepareStatement(
            "INSERT INTO metric_buckets(machine_id,started_at,bucket_ms,observed_ms,running_ms,unknown_ms,"
                + "unloaded_ms,energy_observed_ms,energy_weighted) "
                + "SELECT machine_id,started_at-started_at%900000,900000,SUM(observed_ms),SUM(running_ms),"
                + "SUM(unknown_ms),SUM(unloaded_ms),SUM(energy_observed_ms),SUM(energy_weighted)"
                + " FROM metric_buckets WHERE bucket_ms=60000 AND started_at<?"
                + " GROUP BY machine_id,started_at-started_at%900000"
                + " ON CONFLICT(machine_id,bucket_ms,started_at) DO UPDATE SET"
                + " observed_ms=observed_ms+excluded.observed_ms,running_ms=running_ms+excluded.running_ms,"
                + " unknown_ms=unknown_ms+excluded.unknown_ms,unloaded_ms=unloaded_ms+excluded.unloaded_ms,"
                + " energy_observed_ms=energy_observed_ms+excluded.energy_observed_ms,"
                + " energy_weighted=energy_weighted+excluded.energy_weighted");
            PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM metric_buckets WHERE bucket_ms=60000 AND started_at<?")) {
            compact.setLong(1, next);
            compact.executeUpdate();
            delete.setLong(1, next);
            delete.executeUpdate();
        }
    }

    private long pragma(String name) throws SQLException {
        try (Statement sql = connection.createStatement();
            ResultSet row = sql.executeQuery("PRAGMA " + name)) {
            if (!row.next()) throw new SQLException("数据库未返回空间信息");
            return row.getLong(1);
        }
    }

    public static final class Result {

        public final long dataBytes;
        public final long walBytes;
        public final long budgetBytes;
        public final long reservedBytes;
        public final boolean historyPaused;
        public final List<UUID> purgedMachines;
        public final List<Long> closedIncidents;

        private Result(long dataBytes, long walBytes, long budgetBytes, long reservedBytes, boolean historyPaused,
            List<UUID> purgedMachines, List<Long> closedIncidents) {
            this.dataBytes = dataBytes;
            this.walBytes = walBytes;
            this.budgetBytes = budgetBytes;
            this.reservedBytes = reservedBytes;
            this.historyPaused = historyPaused;
            this.purgedMachines = Collections.unmodifiableList(new ArrayList<>(purgedMachines));
            this.closedIncidents = Collections.unmodifiableList(new ArrayList<>(closedIncidents));
        }
    }
}
