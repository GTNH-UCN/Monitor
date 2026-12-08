package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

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
        MonitorDatabase.transaction(connection, () -> {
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
        return new Result(dataBytes, walBytes, budgetBytes, reserve, historyPaused);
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

        private Result(long dataBytes, long walBytes, long budgetBytes, long reservedBytes, boolean historyPaused) {
            this.dataBytes = dataBytes;
            this.walBytes = walBytes;
            this.budgetBytes = budgetBytes;
            this.reservedBytes = reservedBytes;
            this.historyPaused = historyPaused;
        }
    }
}
