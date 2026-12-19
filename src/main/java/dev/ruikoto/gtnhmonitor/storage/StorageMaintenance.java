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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** 局部清理和空间统计，仅维护监控数据库自身的数据。 */
public final class StorageMaintenance {

    private static final long MIB = 1024L * 1024L;
    private static final int MACHINE_BATCH = 8;
    private static final int EXPIRE_BATCH = 2048;
    private static final int ROLL_MACHINES = 128;
    private final Connection connection;
    private final Path path;
    private boolean historyPaused;
    private long budgetGapId;
    private Pass pending;
    private Result latest;

    /** 一轮清理冻结截止时间，每次写线程调度只推进一个小事务。 */
    private static final class Pass {
        final long now, historyCut, dailyCut, rollBefore, budget;
        boolean machines = true, expire = true, rollup = true, energy = true;
        long snapshotRow, gapRow;

        Pass(long now, int historyDays, int dailyDays, long budget) {
            this.now = now;
            this.budget = budget;
            historyCut = Math.max(0, now - historyDays * SnapshotHistory.DAY);
            dailyCut = Math.max(0, now - dailyDays * SnapshotHistory.DAY);
            long fine = Math.max(0, now - SnapshotHistory.DAY);
            rollBefore = fine - fine % SnapshotHistory.QUARTER;
        }
    }

    StorageMaintenance(Connection connection, Path path) {
        this.connection = connection;
        this.path = path;
    }

    boolean historyPaused() {
        return historyPaused;
    }

    Result run(long now, int historyDays, int dailyDays, long budgetBytes,
        MonitorDatabase.RemovedIncidentHandler onRemoved, Consumer<List<UUID>> onPurged) throws SQLException, IOException {
        if (now < 0 || historyDays < 1 || dailyDays < historyDays || dailyDays > 3_650 || budgetBytes < 1) {
            throw new IllegalArgumentException("无效的历史保留策略");
        }
        Pass pass = new Pass(now, historyDays, dailyDays, budgetBytes);
        advance(pass, onRemoved, onPurged);
        // 即使清理积压跨过多个调度周期，也要按期校准空间并在当前时刻登记预算缺口。
        latest = measure(now, budgetBytes);
        return latest;
    }

    boolean pending() { return pending != null; }

    void cancel() { pending = null; }

    Result resume(long now, MonitorDatabase.RemovedIncidentHandler onRemoved, Consumer<List<UUID>> onPurged)
        throws SQLException, IOException {
        if (now < 0) throw new IllegalArgumentException("无效的维护时间");
        Pass pass = pending;
        if (pass == null) throw new IllegalStateException("没有待处理的存储维护任务");
        advance(pass, onRemoved, onPurged);
        // 清理释放了空间时立即恢复写入，末批的实际完成时间才是缺口终点。
        if (latest == null || latest.budgetBytes != pass.budget || pending == null && historyPaused) {
            latest = measure(now, pass.budget);
        }
        return latest;
    }

    private void advance(Pass pass, MonitorDatabase.RemovedIncidentHandler onRemoved,
        Consumer<List<UUID>> onPurged) throws SQLException {
        // 回滚后不沿用事务内推进的游标，下次周期从已提交的数据库重新开始。
        pending = null;
        List<UUID> purged = MonitorDatabase.transact(connection, () -> {
            List<UUID> removed = Collections.emptyList();
            if (pass.machines) {
                List<Long> closedIncidents = new ArrayList<>();
                removed = purgeRemovedMachines(pass, closedIncidents);
                for (long id : closedIncidents) onRemoved.accept(connection, id);
            }
            if (pass.expire) pass.expire = expire(pass.historyCut, pass.dailyCut, pass.now);
            if (pass.snapshotRow >= 0) pass.snapshotRow = purgeRange("recipe_snapshots", pass.snapshotRow,
                "NOT EXISTS (SELECT 1 FROM machines m WHERE m.recipe_id=r.id)"
                    + " AND NOT EXISTS (SELECT 1 FROM recipe_runs c WHERE c.recipe_id=r.id)"
                    + " AND NOT EXISTS (SELECT 1 FROM recipe_templates t WHERE t.recipe_id=r.id)"
                    + " AND NOT EXISTS (SELECT 1 FROM machine_state_events e WHERE e.recipe_id=r.id)");
            if (pass.gapRow >= 0) pass.gapRow = purgeRange("data_gaps", pass.gapRow, "to_at<" + pass.historyCut);
            if (pass.rollup) pass.rollup = rollup(pass.rollBefore);
            if (pass.energy) pass.energy = maintainEnergy(pass);
            return removed;
        });
        if (!purged.isEmpty()) onPurged.accept(Collections.unmodifiableList(purged));
        if (pass.machines || pass.expire || pass.snapshotRow >= 0 || pass.gapRow >= 0 || pass.rollup || pass.energy) {
            pending = pass;
        }
    }

    private Result measure(long now, long budgetBytes) throws SQLException, IOException {
        long totalDataBytes = (pragma("page_count") - pragma("freelist_count")) * pragma("page_size");
        long recipeBytes = RecipeHistory.calibrate(connection, totalDataBytes);
        long dataBytes = Math.max(0, totalDataBytes - recipeBytes);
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
        return new Result(dataBytes, totalDataBytes, Files.size(path), walBytes, budgetBytes, reserve, historyPaused);
    }

    void advanceBudgetGap(long now) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "UPDATE data_gaps SET to_at=max(to_at,?) WHERE id=? AND reason='history_budget'")) {
            sql.setLong(1, now);
            sql.setLong(2, budgetGapId);
            sql.executeUpdate();
        }
    }

    private boolean expire(long historyCut, long dailyCut, long now) throws SQLException {
        long recipeCut = RecipeHistory.maintain(connection, now);
        boolean more = deleteBefore("recipe_gaps", "to_at", Math.min(historyCut, recipeCut));
        // 长期不停服也定期释放拆除标记。已关联的历史身份不参与这项回收。
        try (PreparedStatement expire = connection.prepareStatement(
            "DELETE FROM machine_identity WHERE rowid IN (SELECT rowid FROM machine_identity"
                + " WHERE reason='REMOVED' AND recorded_at<? LIMIT " + EXPIRE_BATCH + ")")) {
            expire.setLong(1, now - 30L * SnapshotHistory.DAY);
            more |= expire.executeUpdate() == EXPIRE_BATCH;
        }
        more |= purgeRecipeRows("machine_state_events", "observed_at<? ORDER BY observed_at", historyCut,
            RECIPE_OBSERVATION, EXPIRE_BATCH) == EXPIRE_BATCH;
        more |= deleteBefore("fault_incidents", "ended_at", historyCut);
        // 部分粒度的桶跨越截止时间时保留整桶，网页会标明聚合粒度。
        more |= deleteBefore("metric_buckets", "started_at", Math.max(0, historyCut - SnapshotHistory.QUARTER));
        more |= deleteBefore("daily_rollups", "started_at", dailyCut - dailyCut % SnapshotHistory.DAY);
        more |= deleteBefore("audit_events", "occurred_at", dailyCut);
        more |= deleteBefore("silences", "until_at", now);
        return more;
    }

    private long purgeRange(String table, long after, String condition) throws SQLException {
        // 缺口和孤立模板没有对应的全局筛选索引。按主键限制检查行数，全部保留时也不会一次扫完整张表。
        long end;
        boolean more;
        try (PreparedStatement range = connection.prepareStatement("SELECT max(rowid),count(*) FROM"
            + " (SELECT rowid FROM " + table + " WHERE rowid>? ORDER BY rowid LIMIT " + EXPIRE_BATCH + ")")) {
            range.setLong(1, after);
            try (ResultSet row = range.executeQuery()) {
                if (!row.next() || row.getInt(2) == 0) return -1;
                end = row.getLong(1);
                more = row.getInt(2) == EXPIRE_BATCH;
            }
        }
        try (PreparedStatement sql = connection.prepareStatement("DELETE FROM " + table + " AS r"
            + " WHERE rowid>? AND rowid<=? AND " + condition)) {
            sql.setLong(1, after);
            sql.setLong(2, end);
            sql.executeUpdate();
        }
        return more ? end : -1;
    }

    private static final String RECIPE_OBSERVATION =
        "CASE WHEN recipe_id IS NOT NULL AND availability='LOADED' AND activity='RUNNING' THEN observed_at ELSE -1 END";

    /** 仅记录可能影响配方分页的删除。回收和游标水位随维护事务一起提交或回滚。 */
    private int purgeRecipeRows(String table, String condition, Object key, String time, int limit) throws SQLException {
        int count = 0;
        long through = -1;
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table
            + " WHERE rowid IN (SELECT rowid FROM " + table + " WHERE " + condition + " LIMIT ?) RETURNING " + time)) {
            delete.setObject(1, key);
            delete.setInt(2, limit);
            try (ResultSet rows = delete.executeQuery()) {
                while (rows.next()) {
                    count++;
                    through = Math.max(through, rows.getLong(1));
                }
            }
        }
        if (through >= 0) {
            try (PreparedStatement update = connection.prepareStatement(
                "UPDATE recipe_stats SET purge_version=purge_version+1,purged_through=max(purged_through,?)")) {
                update.setLong(1, through);
                update.executeUpdate();
            }
        }
        return count;
    }

    /** 永久清理已移除满 24 小时的机器及其关联外键记录，关闭残留未结故障，并保留历史故障与日汇总。 */
    private List<UUID> purgeRemovedMachines(Pass pass, List<Long> closedIncidents) throws SQLException {
        long now = pass.now;
        long cutoff = Math.max(0, now - SnapshotHistory.DAY);
        List<UUID> candidates = new ArrayList<>();
        Set<UUID> retained = new LinkedHashSet<>();
        try (PreparedStatement select = connection.prepareStatement(
            "SELECT machine_id,EXISTS(SELECT 1 FROM machine_identity WHERE current_id=machines.machine_id)"
                + " FROM machines WHERE availability='REMOVED'"
                + " AND NOT EXISTS (SELECT 1 FROM machine_identity WHERE old_id=machines.machine_id)"
                + " AND (removed_at<=? OR (removed_at IS NULL AND observed_at<=?)) LIMIT " + MACHINE_BATCH)) {
            select.setLong(1, cutoff);
            select.setLong(2, cutoff);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    UUID id = UUID.fromString(rows.getString(1));
                    candidates.add(id);
                    if (rows.getBoolean(2)) retained.add(id);
                }
            }
        }
        pass.machines = candidates.size() == MACHINE_BATCH;
        // 同一事务的所有机器共享限额。先删观测，避免明细分批移除时被去重的观测重新出现在查询中。
        int remaining = RecipeHistory.TRIM_LIMIT;
        List<UUID> removed = new ArrayList<>();
        for (UUID id : candidates) {
            if (!retained.contains(id)) {
                String key = id.toString();
                remaining -= purgeRecipeRows("machine_state_events", "machine_id=?", key, RECIPE_OBSERVATION, remaining);
                remaining -= purgeRecipeRows("recipe_runs", "machine_id=?", key, "started_at", remaining);
                remaining -= purgeRecipeRows("recipe_blocks",
                    "machine_key IN (SELECT id FROM recipe_machines WHERE machine_id=?)", key, "last_at", remaining);
                // 最后一块由触发器回收机器字典。用尽限额时留待下一批确认清空，再处理故障、身份和回调。
                if (remaining == 0) {
                    pass.machines = true;
                    break;
                }
            }
            removed.add(id);
        }
        if (removed.isEmpty()) return removed;
        retained.retainAll(removed);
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
        Map<String, String> retired = new LinkedHashMap<>();
        for (UUID id : removed) retired.put(id.toString(), null);
        reconcileMachineRuleTargets(connection, retired);
        // 被关联的最终身份仍是历史查询入口。退出实时目录，保留原始快照和关联记录。
        if (!retained.isEmpty()) {
            try (PreparedStatement archive = connection.prepareStatement(
                "INSERT INTO machine_identity(old_id,reason,recorded_at,world_id,dimension,x,y,z,meta_id)"
                    + " SELECT machine_id,'DISMANTLED',?,world_id,dimension,x,y,z,meta_id FROM machines WHERE machine_id=?")) {
                for (UUID id : retained) {
                    archive.setLong(1, now);
                    archive.setString(2, id.toString());
                    archive.addBatch();
                }
                archive.executeBatch();
            }
            // 归档不删除 machines 行，需显式清理原本由外键级联回收的活动通知。
            try (Statement query = connection.createStatement();
                ResultSet table = query.executeQuery("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='active_rule_alerts'")) {
                if (table.next()) {
                    try (PreparedStatement clear = connection.prepareStatement("DELETE FROM active_rule_alerts WHERE machine_id=?")) {
                        for (UUID id : retained) {
                            clear.setString(1, id.toString());
                            clear.addBatch();
                        }
                        clear.executeBatch();
                    }
                }
            }
        }
        String[] childTables = {
            "DELETE FROM machine_labels WHERE machine_id=?",
            "DELETE FROM favorites WHERE machine_id=?",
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
                    if (retained.contains(id)) continue;
                    delete.setString(1, id.toString());
                    delete.addBatch();
                }
                delete.executeBatch();
            }
        }
        return removed;
    }

    /** 换号和归档与机器清理共用同一规则。值为 null 的目标移除，其他目标换号并去重。 */
    static void reconcileMachineRuleTargets(Connection connection, Map<String, String> changes) throws SQLException {
        if (changes.isEmpty()) return;
        Set<Long> affectedRuleIds = new LinkedHashSet<>();
        String matching = " WHERE target_key=? AND EXISTS (SELECT 1 FROM alert_rules r"
            + " WHERE r.id=alert_rule_targets.rule_id AND r.scope='MACHINE')";
        String legacy = " WHERE scope='MACHINE' AND target_key=?"
            + " AND NOT EXISTS (SELECT 1 FROM alert_rule_targets t WHERE t.rule_id=alert_rules.id)";
        try (PreparedStatement select = connection.prepareStatement("SELECT rule_id FROM alert_rule_targets" + matching);
            PreparedStatement move = connection.prepareStatement("UPDATE OR IGNORE alert_rule_targets SET target_key=?" + matching);
            PreparedStatement delete = connection.prepareStatement("DELETE FROM alert_rule_targets" + matching);
            PreparedStatement moveLegacy = connection.prepareStatement("UPDATE alert_rules SET target_key=?" + legacy);
            PreparedStatement deleteLegacy = connection.prepareStatement("DELETE FROM alert_rules" + legacy)) {
            for (Map.Entry<String, String> change : changes.entrySet()) {
                String old = change.getKey();
                String current = change.getValue();
                select.setString(1, old);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) affectedRuleIds.add(rows.getLong(1));
                }
                // 先处理没有子记录的旧规则，避免把刚清空的多目标规则误判为旧规则。
                if (current == null) {
                    deleteLegacy.setString(1, old);
                    deleteLegacy.executeUpdate();
                } else {
                    moveLegacy.setString(1, current);
                    moveLegacy.setString(2, old);
                    moveLegacy.executeUpdate();
                    move.setString(1, current);
                    move.setString(2, old);
                    move.executeUpdate();
                }
                // 换号冲突时保留当前目标及其标签。
                delete.setString(1, old);
                delete.executeUpdate();
            }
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
    }

    private boolean deleteBefore(String table, String time, long cutoff) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
            "DELETE FROM " + table + " WHERE rowid IN (SELECT rowid FROM " + table + " WHERE " + time
                + "<? ORDER BY " + time + " LIMIT " + EXPIRE_BATCH + ")")) {
            delete.setLong(1, cutoff);
            return delete.executeUpdate() == EXPIRE_BATCH;
        }
    }

    private boolean maintainEnergy(Pass pass) throws SQLException {
        // 预留一个目标桶，防止刚打开的近一小时或近一天窗口缺少首桶。
        return compactEnergy(EnergyHistory.STEP, SnapshotHistory.MINUTE, pass.now - 61 * SnapshotHistory.MINUTE, pass.historyCut)
            || compactEnergy(SnapshotHistory.MINUTE, SnapshotHistory.QUARTER,
                pass.now - SnapshotHistory.DAY - SnapshotHistory.QUARTER, pass.historyCut)
            || compactEnergy(SnapshotHistory.QUARTER, SnapshotHistory.QUARTER, pass.historyCut, pass.historyCut);
    }

    /** 每次只处理一个完整目标桶，分类累计、全站分母和源桶移除在同一事务中完成。 */
    private boolean compactEnergy(long size, long target, long before, long cutoff) throws SQLException {
        if (before < target) return false;
        long end;
        try (PreparedStatement query = connection.prepareStatement("SELECT started_at FROM energy_coverage"
            + " WHERE bucket_ms=? AND started_at<? ORDER BY started_at LIMIT 1")) {
            query.setLong(1, size);
            query.setLong(2, before - before % target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return false;
                long start = rows.getLong(1);
                end = start - start % target + target;
            }
        }
        String scope = " WHERE bucket_ms=" + size + " AND started_at<" + end;
        try (Statement sql = connection.createStatement()) {
            if (end > cutoff) {
                String columns = target + "," + (end - target) + ",world_id,";
                sql.executeUpdate("INSERT INTO energy_buckets SELECT " + columns + "voltage_tier,type_key,min(meta_id),"
                    + "sum(eu_hi)+sum(eu_lo)/" + EnergyHistory.BASE + ",sum(eu_lo)%" + EnergyHistory.BASE
                    + " FROM energy_buckets" + scope + " GROUP BY world_id,voltage_tier,type_key" + EnergyHistory.MERGE);
                sql.executeUpdate("INSERT INTO energy_coverage SELECT " + columns + "sum(ticks),"
                    + "max(partial) OR count(*)<" + target / size + " FROM energy_coverage" + scope
                    + " GROUP BY world_id" + EnergyHistory.MERGE_COVERAGE);
            }
            sql.executeUpdate("DELETE FROM energy_buckets" + scope);
            sql.executeUpdate("DELETE FROM energy_coverage" + scope);
            if (size == EnergyHistory.STEP) sql.executeUpdate("DELETE FROM energy_ticks WHERE started_at<" + end);
        }
        return true;
    }

    private boolean rollup(long before) throws SQLException {
        long oldest;
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT started_at FROM metric_buckets WHERE bucket_ms=? AND started_at<? ORDER BY started_at LIMIT 1")) {
            query.setLong(1, SnapshotHistory.MINUTE);
            query.setLong(2, before);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return false;
                oldest = rows.getLong(1);
            }
        }
        long next = oldest - oldest % SnapshotHistory.QUARTER + SnapshotHistory.QUARTER;
        // 聚合与删除使用同一批机器，避免同一台机器的 15 分钟桶与分钟桶重叠。
        String scope = " FROM metric_buckets WHERE bucket_ms=60000 AND started_at<?1 AND machine_id IN"
            + " (SELECT machine_id FROM metric_buckets WHERE bucket_ms=60000 AND started_at<?1"
            + " ORDER BY started_at,rowid LIMIT " + ROLL_MACHINES + ")";
        try (PreparedStatement compact = connection.prepareStatement(
            "INSERT INTO metric_buckets(machine_id,started_at,bucket_ms,observed_ms,running_ms,unknown_ms,"
                + "unloaded_ms,energy_observed_ms,energy_weighted) "
                + "SELECT machine_id,started_at-started_at%900000,900000,SUM(observed_ms),SUM(running_ms),"
                + "SUM(unknown_ms),SUM(unloaded_ms),SUM(energy_observed_ms),SUM(energy_weighted)"
                + scope
                + " GROUP BY machine_id,started_at-started_at%900000"
                + " ON CONFLICT(machine_id,bucket_ms,started_at) DO UPDATE SET"
                + " observed_ms=observed_ms+excluded.observed_ms,running_ms=running_ms+excluded.running_ms,"
                + " unknown_ms=unknown_ms+excluded.unknown_ms,unloaded_ms=unloaded_ms+excluded.unloaded_ms,"
                + " energy_observed_ms=energy_observed_ms+excluded.energy_observed_ms,"
                + " energy_weighted=energy_weighted+excluded.energy_weighted");
            PreparedStatement delete = connection.prepareStatement("DELETE" + scope)) {
            compact.setLong(1, next);
            compact.executeUpdate();
            delete.setLong(1, next);
            return delete.executeUpdate() >= ROLL_MACHINES || next < before;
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
        public final long totalDataBytes;
        public final long fileBytes;
        public final long walBytes;
        public final long budgetBytes;
        public final long reservedBytes;
        public final boolean historyPaused;

        private Result(long dataBytes, long totalDataBytes, long fileBytes, long walBytes, long budgetBytes,
            long reservedBytes, boolean historyPaused) {
            this.totalDataBytes = totalDataBytes;
            this.fileBytes = fileBytes;
            this.dataBytes = dataBytes;
            this.walBytes = walBytes;
            this.budgetBytes = budgetBytes;
            this.reservedBytes = reservedBytes;
            this.historyPaused = historyPaused;
        }
    }
}
