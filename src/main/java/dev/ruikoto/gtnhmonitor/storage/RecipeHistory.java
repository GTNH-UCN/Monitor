package dev.ruikoto.gtnhmonitor.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.model.RecipeCommit;

/** 后台单写线程管理逐次配方明细，统计快照只在事务成功后发布。 */
public final class RecipeHistory {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor Recipes");
    static final int TRIM_LIMIT = 1536;
    private static final long RETRY_INTERVAL = 60_000L;
    private final RecipeWriter.Tails tails = new RecipeWriter.Tails();
    private long retryMigrationAt;
    private volatile Stats stats;
    private long refreshAt;
    private long rateStart;
    private long submitted;
    private double rate;

    RecipeHistory(Connection sql) throws SQLException {
        stats = readStats(sql, 0);
    }

    Stats stats() {
        return stats;
    }

    private static boolean policyChanged(Stats current, long budgetBytes, int days) {
        if (budgetBytes < 1 || days < 1 || days > 365) throw new IllegalArgumentException("配方保留策略无效");
        return current.budgetBytes != budgetBytes || current.retentionDays != days;
    }

    private static void setPolicy(Connection sql, long budgetBytes, int days) throws SQLException {
        try (PreparedStatement config = sql.prepareStatement("UPDATE recipe_stats SET retention_days=?,budget_bytes=?")) {
            config.setInt(1, days);
            config.setLong(2, budgetBytes);
            config.executeUpdate();
        }
    }

    /** 维护前仅同步保留策略。低磁盘空间时允许回收，但不推进旧明细迁移。 */
    public static void configure(MonitorDatabase db, long budgetBytes, int days) throws Exception {
        if (!policyChanged(db.recipes.stats, budgetBytes, days)) return;
        db.execute(sql -> {
            if (!sql.getAutoCommit()) throw new IllegalStateException("配方策略更新需要独立提交");
            setPolicy(sql, budgetBytes, days);
            db.recipes.refresh(sql);
            return null;
        });
    }

    public static void record(MonitorDatabase db, List<RecipeCommit> batch, long now, long budgetBytes)
        throws Exception {
        record(db, batch, now, budgetBytes, 30);
    }

    /** 空批次也推进增量迁移与分批回收。预算单位是字节，独立于常规历史。 */
    public static void record(MonitorDatabase db, List<RecipeCommit> batch, long now, long budgetBytes, int days)
        throws Exception {
        RecipeHistory history = db.recipes;
        Stats previous = history.stats;
        boolean configure = policyChanged(previous, budgetBytes, days);
        boolean retry = history.retryMigrationAt == 0 || now >= history.retryMigrationAt
            || history.retryMigrationAt - now > RETRY_INTERVAL;
        boolean migrate = previous.pendingMigration > 0 && retry;
        if (batch.isEmpty() && !configure && !migrate && !previous.rolling
            && now < history.refreshAt && history.refreshAt - now <= 1000) return;
        db.execute(sql -> {
            if (!sql.getAutoCommit()) throw new IllegalStateException("配方写入需要独立事务");
            if (migrate) history.migrate(sql, now, db.runId());
            long cutoff = Math.max(0, now - SnapshotHistory.DAY * days);
            RecipeWriter writer = batch.isEmpty() ? null : new RecipeWriter(sql);
            int count = MonitorDatabase.transact(sql, () -> {
                if (configure) setPolicy(sql, budgetBytes, days);
                int accepted = writer == null ? 0 : writer.save(db.runId(), batch, cutoff, history.tails);
                trim(sql, cutoff, budgetBytes, history.retryMigrationAt != 0);
                return accepted;
            });
            if (writer != null) writer.committed(history.tails);
            history.update(sql, now, count);
            return null;
        });
    }

    private void migrate(Connection sql, long now, long runId) throws SQLException {
        // 旧记录迁移独立提交，校验失败只回滚旧批次，正常采集仍可继续。
        try {
            MonitorDatabase.transact(sql, () -> {
                new RecipeWriter(sql).migrate(runId);
                return null;
            });
            retryMigrationAt = 0;
        } catch (SQLException ex) {
            if (sql.isClosed() || !sql.getAutoCommit()) throw ex;
            retryMigrationAt = now + RETRY_INTERVAL;
            LOG.error("旧配方迁移失败，保留旧记录，60 秒后重试", ex);
        }
    }

    void update(Connection sql, long now, int accepted) throws SQLException {
        if (rateStart == 0 || rateStart > now) {
            rateStart = now;
            submitted = 0;
            rate = 0;
        }
        submitted += accepted;
        if (now - rateStart >= 5000) {
            rate = submitted * 1000.0 / (now - rateStart);
            rateStart = now;
            submitted = 0;
        }
        refresh(sql);
        refreshAt = now + 1000;
    }

    void refresh(Connection sql) throws SQLException {
        if (stats.pendingMigration == 0) retryMigrationAt = 0;
        Stats next = readStats(sql, rate, retryMigrationAt != 0);
        // 滚动回收旧块不影响仍活跃的块尾。命中时还会核对条数和 SQLite 中的完整编码。
        if (next.blocks == 0) tails.clear();
        stats = next;
    }

    /** 用 SQLite 汇总页校准。常规历史比配方明细更小时只扫描前者，避免遍历数 GiB 的压缩块。 */
    static long calibrate(Connection sql, long total) throws SQLException {
        boolean subtract = readStats(sql, 0).dataBytes > total / 2;
        String measurement = "SELECT coalesce(sum((SELECT pgsize FROM dbstat WHERE aggregate=1 AND name=s.name)),0)"
            + " FROM sqlite_schema s WHERE s.tbl_name " + (subtract ? "NOT " : "")
            + "IN ('recipe_blocks','recipe_runs','recipe_machines','recipe_templates','recipe_stats','recipe_gaps')"
            + " AND s.type IN ('table','index')";
        try (Statement measure = sql.createStatement()) {
            measure.executeUpdate("UPDATE recipe_stats SET measured_logical=logical_bytes,"
                + " measured_bytes=" + (subtract ? total + "-" : "") + "(" + measurement + ")");
        }
        return readStats(sql, 0).dataBytes;
    }

    static long maintain(Connection sql, long now) throws SQLException {
        Stats current = readStats(sql, 0);
        long cutoff = Math.max(0, now - SnapshotHistory.DAY * current.retentionDays);
        trim(sql, cutoff, current.budgetBytes, false);
        return cutoff;
    }

    private static void trim(Connection sql, long cutoff, long budget, boolean migrationFailed) throws SQLException {
        Stats stats = readStats(sql, 0);
        long target = budget * 9 / 10;
        boolean pressure = stats.dataBytes > budget || stats.rolling && stats.dataBytes > target;
        if (!pressure && !stats.rolling && (stats.blocks == 0 || stats.firstAt >= cutoff)) return;
        long reduction = pressure ? stats.dataBytes - target : 0;
        long expired = 0, evicted = 0, expiredAt = -1, evictedAt = -1;
        long at = -1, id = -1;
        // 以块末尾排序，跨越时间边界的块只在查询时裁剪，最多多占用 15 分钟的原始块。
        try (PreparedStatement oldest = sql.prepareStatement(
            "SELECT b.id,b.last_at,b.entries,length(b.payload),CASE WHEN b.id=(SELECT k.id FROM recipe_blocks k"
                + " WHERE k.template_key=b.template_key ORDER BY k.last_at DESC,k.id DESC LIMIT 1)"
                + " THEN (SELECT json_bytes+192 FROM recipe_templates WHERE id=b.template_key) ELSE 0 END"
                + " FROM recipe_blocks b"
                + (migrationFailed ? "" : " WHERE b.last_at<coalesce((SELECT min(started_at) FROM recipe_runs),9223372036854775807)")
                + " ORDER BY b.last_at,b.id LIMIT ?")) {
            oldest.setInt(1, TRIM_LIMIT);
            try (ResultSet row = oldest.executeQuery()) {
                while (row.next()) {
                    long last = row.getLong(2);
                    if (last >= cutoff && reduction <= 0) break;
                    at = last;
                    id = row.getLong(1);
                    if (last < cutoff) {
                        expired += row.getLong(3);
                        expiredAt = last;
                    } else {
                        evicted += row.getLong(3);
                        evictedAt = last;
                    }
                    reduction -= 224 + row.getLong(4) + row.getLong(5);
                }
            }
        }
        // 保留线穿过最旧块时，等块末过期再回收，无需每批重写未变化的容量统计。
        if (id <= 0 && !stats.rolling) return;
        if (id > 0) {
            try (PreparedStatement remove = sql.prepareStatement("DELETE FROM recipe_blocks WHERE (last_at,id)<=(?,?)")) {
                remove.setLong(1, at);
                remove.setLong(2, id);
                remove.executeUpdate();
            }
        }
        try (PreparedStatement mark = sql.prepareStatement("UPDATE recipe_stats SET evicted=evicted+?,"
            + "expired=expired+?,evicted_through=max(evicted_through,?),expired_through=max(expired_through,?),rolling=?")) {
            mark.setLong(1, evicted);
            mark.setLong(2, expired);
            mark.setLong(3, evictedAt);
            mark.setLong(4, expiredAt);
            mark.setBoolean(5, pressure && id > 0 && readStats(sql, 0).dataBytes > target);
            mark.executeUpdate();
        }
    }

    private static Stats readStats(Connection sql, double rate) throws SQLException {
        return readStats(sql, rate, false);
    }

    private static Stats readStats(Connection sql, double rate, boolean migrationFailed) throws SQLException {
        try (Statement read = sql.createStatement();
            ResultSet row = read.executeQuery("SELECT s.*,"
                + "min(coalesce((SELECT min(first_at) FROM recipe_blocks),9223372036854775807),"
                + " coalesce((SELECT min(started_at) FROM recipe_runs),9223372036854775807)) AS first_at,"
                + "max(coalesce((SELECT max(last_at) FROM recipe_blocks),0),"
                + " coalesce((SELECT max(started_at) FROM recipe_runs),0)) AS last_at FROM recipe_stats s")) {
            if (!row.next()) throw new SQLException("配方容量元数据缺失");
            return new Stats(row, rate, migrationFailed);
        }
    }

    /** 最近一次已提交的配方存储统计。时间为 UTC 毫秒，速率为每秒接收的提交数。 */
    public static final class Stats {

        public final long dataBytes, budgetBytes, runs, templates, blocks, firstAt, lastAt, evicted, expired;
        public final long pendingMigration, corrupt;
        public final int retentionDays;
        public final double perSecond;
        public final boolean rolling, migrationFailed;

        private Stats(ResultSet row, double rate, boolean migrationFailed) throws SQLException {
            long logical = row.getLong("logical_bytes");
            long measured = row.getLong("measured_bytes");
            long baseline = row.getLong("measured_logical");
            // 以已测页面为基准，新增行按负载加固定索引开销估算；回收时同步按比例缩减。
            long estimate = logical >= baseline ? measured + logical - baseline
                : (long) (measured * ((double) logical / baseline));
            dataBytes = estimate + row.getLong("json_bytes");
            budgetBytes = row.getLong("budget_bytes");
            retentionDays = row.getInt("retention_days");
            pendingMigration = row.getLong("pending");
            this.migrationFailed = migrationFailed && pendingMigration > 0;
            runs = row.getLong("runs") + pendingMigration;
            templates = row.getLong("templates");
            blocks = row.getLong("blocks");
            evicted = row.getLong("evicted");
            expired = row.getLong("expired");
            corrupt = row.getLong("corrupt");
            rolling = row.getBoolean("rolling");
            firstAt = runs == 0 ? 0 : row.getLong("first_at");
            lastAt = row.getLong("last_at");
            perSecond = rate;
        }
    }

    /** 连续拥塞期间只扩展已有的缺口，不为每个丢失的加工周期分配记录。 */
    public static void gap(Connection sql, long from, long to, String reason) throws SQLException {
        try (PreparedStatement merge = sql.prepareStatement("UPDATE recipe_gaps SET from_at=min(from_at,?),"
            + "to_at=max(to_at,?) WHERE id=(SELECT max(id) FROM recipe_gaps) AND reason=? AND to_at>=?")) {
            merge.setLong(1, from);
            merge.setLong(2, to);
            merge.setString(3, reason);
            merge.setLong(4, from - 1000);
            if (merge.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = sql.prepareStatement("INSERT INTO recipe_gaps(from_at,to_at,reason) VALUES(?,?,?)")) {
            insert.setLong(1, from);
            insert.setLong(2, Math.max(from + 1, to));
            insert.setString(3, reason);
            insert.executeUpdate();
        }
    }
}
