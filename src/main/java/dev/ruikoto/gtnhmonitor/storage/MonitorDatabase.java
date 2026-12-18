package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.sqlite.JDBC;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;

import dev.ruikoto.gtnhmonitor.model.EnergySource;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;

/** 监控数据库写入入口，由单一存储线程持有。 */
public final class MonitorDatabase implements AutoCloseable {

    private final Connection connection;
    private final Path path;
    private final long runId;
    private final UUID serverId;
    private final Semaphore historyReaders = new Semaphore(2);
    private final ArrayDeque<Connection> idleReaders = new ArrayDeque<>(2);
    private boolean readersClosed;
    private final SnapshotHistory snapshots;
    private final StorageMaintenance storage;
    final RecipeHistory recipes;

    private MonitorDatabase(Connection connection, Path path, long runId, UUID serverId) throws SQLException {
        this.connection = connection;
        this.path = path;
        this.runId = runId;
        this.serverId = serverId;
        snapshots = new SnapshotHistory(connection);
        storage = new StorageMaintenance(connection, path);
        recipes = new RecipeHistory(connection);
    }

    /** 在 Forge 启动线程加载 JDBC JNI 并验证连接，避免后台首次加载时撞上启动类加载。 */
    public static void initializeDriver() throws SQLException {
        try (Connection connection = new JDBC().connect("jdbc:sqlite::memory:", new Properties());
            Statement statement = connection.createStatement();
            ResultSet result = statement.executeQuery("SELECT 1")) {
            if (!result.next() || result.getInt(1) != 1) throw new SQLException("SQLite 驱动自检未返回预期结果");
        }
    }

    /** 打开监控数据库，初始化表并登记本次运行。调用方负责关闭。 */
    public static MonitorDatabase open(Path file, long startedAt) throws IOException, SQLException {
        Path path = file.toAbsolutePath().normalize();
        createPrivateDirectories(path.getParent());
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            try {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } catch (FileAlreadyExistsException ex) {
                // 已存在的文件沿用其权限，由部署者管理。
                if (!Files.isRegularFile(path)) throw ex;
            }
        }
        // 显式使用驱动，避免 Forge 类加载器与 DriverManager 自动发现的加载器不同。
        Connection connection = new JDBC().connect("jdbc:sqlite:" + path, new Properties());
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=2000");
                statement.execute("PRAGMA foreign_keys=ON");
            }
            StorageSchema.migrate(connection, path);
            try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!result.next() || !"wal".equalsIgnoreCase(result.getString(1))) {
                    throw new SQLException("无法启用监控数据库 WAL");
                }
            }
            UUID serverId = readServerIdentity(connection);
            try (PreparedStatement start = connection.prepareStatement(
                "INSERT INTO server_runs(started_at) VALUES (?) RETURNING id")) {
                start.setLong(1, startedAt);
                try (ResultSet row = start.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法登记本次监控运行");
                    return new MonitorDatabase(connection, path, row.getLong(1), serverId);
                }
            }
        } catch (SQLException | RuntimeException ex) {
            try {
                connection.close();
            } catch (SQLException cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
    }

    private static UUID readServerIdentity(Connection connection) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO monitor_identity(id,server_id) VALUES(1,?) ON CONFLICT(id) DO NOTHING")) {
            insert.setString(1, UUID.randomUUID().toString());
            insert.executeUpdate();
        }
        try (Statement sql = connection.createStatement();
            ResultSet row = sql.executeQuery("SELECT server_id FROM monitor_identity WHERE id=1")) {
            if (!row.next()) throw new SQLException("无法读取监控服务器标识");
            return UUID.fromString(row.getString(1));
        }
    }

    public UUID serverId() {
        return serverId;
    }

    public RecipeHistory.Stats recipeStats() {
        return recipes.stats();
    }

    public long runId() {
        return runId;
    }

    /** 首批快照前在存储线程绑定本次运行的机型分类与游戏时钟。 */
    public void setEnergySource(EnergySource source) {
        snapshots.energySource = source;
    }

    /** 在存储线程执行需要复用写连接的操作。回调不可关闭连接或遗留活动事务。 */
    public <T> T execute(SqlQuery<T> action) throws Exception {
        return action.run(connection);
    }

    /** 独占借用只读连接。每次借用重新计时，异常退出或遗留事务的连接直接关闭。 */
    public <T> T read(SqlQuery<T> action) throws Exception {
        try {
            // 四个 HTTP 工作线程可能同一时刻查询。允许短暂排队，避免把正常并发误报成失败。
            if (!historyReaders.tryAcquire(250, TimeUnit.MILLISECONDS)) {
                throw new SQLException("历史查询正在处理，请稍后重试");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new SQLException("等待历史查询连接时中断", ex);
        }
        try {
            Connection reader;
            synchronized (idleReaders) {
                if (readersClosed) throw new SQLException("监控数据库已关闭");
                reader = idleReaders.pollFirst();
            }
            if (reader == null) reader = openReader(path);
            try {
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                ProgressHandler.setHandler(reader, 2_000, new ProgressHandler() {
                    @Override
                    protected int progress() {
                        return System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted() ? 1 : 0;
                    }
                });
                T result = action.run(reader);
                if (!reader.isClosed() && reader.getAutoCommit()) {
                    ProgressHandler.clearHandler(reader);
                    synchronized (idleReaders) {
                        if (!readersClosed) {
                            idleReaders.addFirst(reader);
                            return result;
                        }
                    }
                }
                reader.close();
                return result;
            } catch (Exception | Error ex) {
                closeFailedConnection(reader, ex);
                throw ex;
            }
        } finally {
            historyReaders.release();
        }
    }

    static Connection openReader(Path path) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(1_000);
        return new JDBC().connect("jdbc:sqlite:" + path, config.toProperties());
    }

    static void createPrivateDirectories(Path directory) throws IOException {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectories(directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectories(directory);
        }
    }

    /** 单机观察默认按 5 秒判断采样中断，正常游戏采样请使用批量入口。 */
    public void recordSnapshot(MachineSnapshot snapshot) throws SQLException {
        recordSnapshots(Collections.singletonList(snapshot), 5_000L);
    }

    /** 补写已发布但尚未经过常规批次的机器，使规则及故障能在同一事务中引用它。 */
    public void ensureRuleMachine(MachineSnapshot snapshot) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM machines WHERE machine_id=?")) {
            query.setString(1, snapshot.machineId.toString());
            try (ResultSet row = query.executeQuery()) {
                if (row.next()) return;
            }
        }
        recordSnapshot(snapshot);
    }

    /** 批量保存最新快照、状态变化和可观测时长。仅在存储线程调用。 */
    public void recordSnapshots(List<MachineSnapshot> observations, long maxObservedGapMs) throws SQLException {
        if (maxObservedGapMs < 1 || maxObservedGapMs > 60_000) {
            throw new IllegalArgumentException("观测间隔上限必须在 1 到 60000 毫秒之间");
        }
        if (observations.isEmpty()) return;
        transaction(connection, () -> {
            snapshots.record(observations, runId, maxObservedGapMs, !storage.historyPaused());
            if (storage.historyPaused()) {
                long latest = 0;
                for (MachineSnapshot snapshot : observations) latest = Math.max(latest, snapshot.observedAt);
                storage.advanceBudgetGap(latest);
            }
        });
    }

    /** 记录采样明确丢失的区间。machineId 为空表示影响全服。 */
    public void recordGap(UUID machineId, long from, long to, String reason) throws SQLException {
        if (from < 0 || to < from || reason == null || reason.trim().isEmpty() || reason.length() > 80) {
            throw new IllegalArgumentException("无效的采样缺口");
        }
        try (PreparedStatement gap = connection.prepareStatement(
            "INSERT INTO data_gaps(machine_id,from_at,to_at,reason) VALUES(?,?,?,?)")) {
            SnapshotHistory.writeGap(gap, machineId == null ? null : machineId.toString(), from, to, reason);
        }
    }

    /** 在存储线程定期执行保留策略、聚合与空间检查。 */
    public StorageMaintenance.Result maintenance(long now, int historyDays, int dailyDays, long budgetBytes)
        throws SQLException, IOException {
        return maintenance(now, historyDays, dailyDays, budgetBytes, (sql, id) -> {}, purged -> {});
    }

    /** 执行定期维护。关联记录在清理事务内更新，提交后先交付已清理的机器，再统计存储使用量。 */
    public StorageMaintenance.Result maintenance(long now, int historyDays, int dailyDays, long budgetBytes,
        RemovedIncidentHandler onRemoved, Consumer<List<UUID>> onPurged) throws SQLException, IOException {
        if (!connection.getAutoCommit()) throw new IllegalStateException("定期维护必须独立提交清理事务");
        StorageMaintenance.Result result = storage.run(now, historyDays, dailyDays, budgetBytes, onRemoved, onPurged);
        recipes.update(connection, now, 0);
        return result;
    }

    /** 本轮常规历史清理和分钟桶聚合是否还需后续批次。 */
    public boolean maintenancePending() { return storage.pending(); }

    /** 保留策略变更时放弃旧截止时间，等待下一轮维护重新计算。 */
    public void cancelMaintenance() { storage.cancel(); }

    /** 在单写线程推进一个有界维护批次。用当前时间结束预算缺口，保留期仍按首批截止时间计算。 */
    public StorageMaintenance.Result continueMaintenance(long now, RemovedIncidentHandler onRemoved,
        Consumer<List<UUID>> onPurged) throws SQLException, IOException {
        if (!connection.getAutoCommit()) throw new IllegalStateException("定期维护必须独立提交清理事务");
        StorageMaintenance.Result result = storage.resume(now, onRemoved, onPurged);
        recipes.refresh(connection);
        return result;
    }

    /** 在后台使用 SQLite 原生一致性备份，发布完整副本后才轮换本模块的备份。 */
    public Path backup(Path directory, long now, int keep) throws IOException, SQLException {
        return DatabaseBackup.create(path, directory, now, keep);
    }

    /** 返回已发布的最近备份在文件名中记录的 UTC 时间。没有备份时返回 null。 */
    public Long lastBackupAt(Path directory) throws IOException {
        return DatabaseBackup.lastCompletedAt(path, directory);
    }

    /** 仅统计本模块已发布的 SQLite 备份。 */
    public long backupBytes(Path directory) throws IOException {
        return DatabaseBackup.bytes(path, directory);
    }

    /** 原子应用一条故障变化，重复或过时的同机观察无效。 */
    public void record(FaultObservation observation) throws SQLException {
        record(observation, (sql, id, event) -> {});
    }

    /** 在状态实际变化后调用同一事务内的通知写入器。回调失败将回滚故障及观察序号。 */
    public void record(FaultObservation observation, FaultTransitionHandler handler) throws SQLException {
        recordInternal(observation, handler, true);
    }

    /** 在单写线程上记录自定义报警规则触发/恢复事件，不干扰游戏线程的故障观察序号。 */
    public void recordCustomAlert(FaultObservation observation, FaultTransitionHandler handler) throws SQLException {
        recordInternal(observation, handler, false);
    }

    private static final String CUSTOM_KINDS_SQL = "('STOPPED_RUNNING','CHUNK_UNLOADED','PROLONGED_IDLE','LOW_ENERGY_DRAW','MACHINE_REMOVED')";

    private void recordInternal(FaultObservation observation, FaultTransitionHandler handler, boolean checkSequence)
        throws SQLException {
        transaction(connection, () -> {
            if (checkSequence && !acceptSequence(observation)) return;
            if (observation.change == FaultObservation.Change.STARTED) {
                Long incidentId = openIncident(observation);
                if (incidentId != null) {
                    if (!observation.baseline) countFault(observation);
                    handler.accept(connection, incidentId, observation);
                } else if (!checkSequence) {
                    // 同机器同类型已被其他规则打开时，允许后续开启 QQ 推送的规则补登记通知（不重复计入日汇总）。
                    Long existing = findOpenIncident(observation.machineId, observation.kind);
                    if (existing != null) handler.accept(connection, existing, observation);
                } else if (observation.kind == Kind.MAINTENANCE_FAILURE
                    && observation.gtReason != null && !observation.gtReason.isEmpty()) {
                    // 维护故障进行期间新增或局部修复工具缺陷时，同步更新进行中故障的所需工具明细。
                    updateOpenReason(observation.machineId, observation.kind, observation.gtReason);
                }
            } else {
                for (Map.Entry<Long, Kind> closed : closeIncidents(observation, checkSequence).entrySet()) {
                    FaultObservation event = observation;
                    if (event.change == FaultObservation.Change.RECOVERED && event.kind == null) {
                        event = new FaultObservation(event.machineId, event.sequence, event.gameTick, event.observedAt,
                            event.change, closed.getValue(), event.gtReason, event.baseline);
                    }
                    handler.accept(connection, closed.getKey(), event);
                }
            }
        });
    }

    private boolean acceptSequence(FaultObservation observation) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "INSERT INTO fault_observation_order(machine_id, run_id, sequence) VALUES (?, ?, ?)"
                + " ON CONFLICT(machine_id) DO UPDATE SET run_id=excluded.run_id, sequence=excluded.sequence"
                + " WHERE excluded.run_id > fault_observation_order.run_id OR"
                + " (excluded.run_id = fault_observation_order.run_id"
                + " AND excluded.sequence > fault_observation_order.sequence)")) {
            update.setString(1, observation.machineId.toString());
            update.setLong(2, runId);
            update.setLong(3, observation.sequence);
            return update.executeUpdate() != 0;
        }
    }

    private Long openIncident(FaultObservation observation) throws SQLException {
        long nextId;
        try (Statement allocate = connection.createStatement();
            ResultSet row = allocate.executeQuery("UPDATE fault_ids SET last_id=last_id+1 WHERE id=1 RETURNING last_id")) {
            if (!row.next()) throw new SQLException("无法分配故障记录编号");
            nextId = row.getLong(1);
        }
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO fault_incidents(id,machine_id,kind,gt_reason,started_at,started_run_id,started_tick,group_id,group_name,"
                + "baseline,location)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, (SELECT group_id FROM machine_labels WHERE machine_id=?),"
                + " (SELECT g.name FROM machine_labels l JOIN public_groups g ON g.id=l.group_id WHERE l.machine_id=?),"
                + " ?, (SELECT json_object('dimension',dimension,'x',x,'y',y,'z',z,'name',name)"
                + " FROM machines WHERE machine_id=?))"
                + " ON CONFLICT(machine_id,kind) WHERE ended_at IS NULL DO NOTHING RETURNING id")) {
            insert.setLong(1, nextId);
            insert.setString(2, observation.machineId.toString());
            insert.setString(3, observation.kind.name());
            insert.setString(4, observation.gtReason);
            insert.setLong(5, observation.observedAt);
            insert.setLong(6, runId);
            insert.setLong(7, observation.gameTick);
            insert.setString(8, observation.machineId.toString());
            insert.setString(9, observation.machineId.toString());
            insert.setBoolean(10, observation.baseline);
            insert.setString(11, observation.machineId.toString());
            try (ResultSet rows = insert.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }

    /** 在单写事务中预留通知流水号。调用方在收件渠道接受任务后，用同一事务确认该编号。 */
    public static long nextAlertEventId(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement();
            ResultSet row = query.executeQuery("SELECT last_id+1 FROM fault_ids WHERE id=1")) {
            if (!row.next()) throw new SQLException("无法分配通知事件编号");
            return row.getLong(1);
        }
    }

    /** 通知事件与故障记录共享编号空间，旧的投递记录仍可按原编号查找。 */
    public static void reserveAlertEventId(Connection connection, long id) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE fault_ids SET last_id=? WHERE id=1 AND last_id=?")) {
            update.setLong(1, id);
            update.setLong(2, id - 1);
            if (update.executeUpdate() != 1) throw new SQLException("通知事件编号已经变更");
        }
    }

    private void countFault(FaultObservation observation) throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
            "INSERT INTO daily_rollups(machine_id,started_at,fault_count) VALUES(?,?,1)"
                + " ON CONFLICT(machine_id,started_at) DO UPDATE SET fault_count=fault_count+1")) {
            count.setString(1, observation.machineId.toString());
            count.setLong(2, observation.observedAt - observation.observedAt % SnapshotHistory.DAY);
            count.executeUpdate();
        }
    }

    private void updateOpenReason(UUID machineId, Kind kind, String reason) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE fault_incidents SET gt_reason=? WHERE machine_id=? AND kind=? AND ended_at IS NULL")) {
            update.setString(1, reason);
            update.setString(2, machineId.toString());
            update.setString(3, kind.name());
            update.executeUpdate();
        }
    }

    private Long findOpenIncident(UUID machineId, Kind kind) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT id FROM fault_incidents WHERE machine_id=? AND kind=? AND ended_at IS NULL LIMIT 1")) {
            query.setString(1, machineId.toString());
            query.setString(2, kind.name());
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }

    private Map<Long, Kind> closeIncidents(FaultObservation observation, boolean nativeOnlyWhenWildcard)
        throws SQLException {
        boolean oneKind = observation.kind != null;
        String kindFilter = oneKind ? " AND kind=?"
            : nativeOnlyWhenWildcard ? " AND kind NOT IN " + CUSTOM_KINDS_SQL : "";
        if (observation.preserveMaintenance) kindFilter += " AND kind<>'MAINTENANCE_FAILURE'";
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE fault_incidents SET ended_at=max(started_at, ?), end_change=?"
                + " WHERE machine_id=? AND ended_at IS NULL" + kindFilter + " RETURNING id,kind")) {
            update.setLong(1, observation.observedAt);
            update.setString(2, observation.change.name());
            update.setString(3, observation.machineId.toString());
            if (oneKind) update.setString(4, observation.kind.name());
            Map<Long, Kind> closed = new LinkedHashMap<>();
            try (ResultSet rows = update.executeQuery()) {
                while (rows.next()) {
                    closed.put(rows.getLong(1), Kind.valueOf(rows.getString(2)));
                }
            }
            return closed;
        }
    }

    /** 返回指定机器最近的故障记录，包含当前故障。 */
    public List<Incident> recentFaults(UUID machineId, int limit) throws SQLException {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("每次可查询 1 到 200 条故障记录");
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT id, kind, gt_reason, started_at, ended_at, end_change FROM fault_incidents"
                + " WHERE machine_id=? ORDER BY started_at DESC, id DESC LIMIT ?")) {
            query.setString(1, machineId.toString());
            query.setInt(2, limit);
            List<Incident> incidents = new ArrayList<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String end = rows.getString("end_change");
                    incidents.add(new Incident(
                        rows.getLong("id"),
                        FaultObservation.Kind.valueOf(rows.getString("kind")),
                        rows.getString("gt_reason"),
                        rows.getLong("started_at"),
                        end == null ? null : rows.getLong("ended_at"),
                        end == null ? null : FaultObservation.Change.valueOf(end)));
                }
            }
            return incidents;
        }
    }

    @Override
    public void close() throws SQLException {
        Connection first;
        Connection second;
        synchronized (idleReaders) {
            if (readersClosed) return;
            readersClosed = true;
            first = idleReaders.pollFirst();
            second = idleReaders.pollFirst();
        }
        // 正在执行的只读查询保留其快照，归还时看到关闭标记后自行释放。
        try (Connection writer = connection; Connection one = first; Connection two = second) {
            if (writer.isClosed()) return;
            try (PreparedStatement stop = writer.prepareStatement("UPDATE server_runs SET stopped_at=? WHERE id=?")) {
                stop.setLong(1, System.currentTimeMillis());
                stop.setLong(2, runId);
                stop.executeUpdate();
            }
        }
    }

    static void transaction(Connection connection, SqlAction action) throws SQLException {
        transact(connection, () -> {
            action.run();
            return null;
        });
    }

    /** 在单写连接上执行事务，已有外层事务时沿用其边界。 */
    public static <T, E extends Exception> T transact(Connection connection, SqlTransaction<T, E> action)
        throws SQLException, E {
        if (!connection.getAutoCommit()) return action.run();
        T result;
        try {
            connection.setAutoCommit(false);
            result = action.run();
            connection.commit();
        } catch (Exception | Error ex) {
            restoreTransactionState(connection, ex);
            throw ex;
        }
        try {
            connection.setAutoCommit(true);
        } catch (SQLException ex) {
            closeFailedConnection(connection, ex);
            throw ex;
        }
        return result;
    }

    private static void restoreTransactionState(Connection connection, Throwable failure) {
        try {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                failure.addSuppressed(rollback);
                // SQLITE_FULL 等可自动撤销原生事务，但 JDBC 仍以为有事务。只有能开启空事务才恢复自动提交。
                try (Statement probe = connection.createStatement()) {
                    probe.execute("BEGIN");
                }
            }
            connection.setAutoCommit(true);
        } catch (SQLException cleanup) {
            failure.addSuppressed(cleanup);
            closeFailedConnection(connection, failure);
        }
    }

    private static void closeFailedConnection(Connection connection, Throwable failure) {
        try {
            connection.close();
        } catch (SQLException close) {
            failure.addSuppressed(close);
        }
    }

    /** 回滚或连接恢复失败后，写线程可识别失效的数据库连接。 */
    public boolean isClosed() throws SQLException {
        return connection.isClosed();
    }

    @FunctionalInterface
    public interface SqlTransaction<T, E extends Exception> {

        T run() throws E;
    }

    interface SqlAction {

        void run() throws SQLException;
    }

    public interface SqlQuery<T> {

        T run(Connection connection) throws Exception;
    }

    public interface FaultTransitionHandler {

        void accept(Connection connection, long incidentId, FaultObservation observation) throws SQLException;
    }

    /** 清理机器时关闭未结故障后，在同一存储事务中处理该故障的关联记录。 */
    @FunctionalInterface
    public interface RemovedIncidentHandler {

        /** 使用借用的写连接更新关联数据。抛出异常会回滚本次清理。 */
        void accept(Connection connection, long incidentId) throws SQLException;
    }

    /** 单次故障及其结束结果。endedAt 为空表示仍待恢复。 */
    public static final class Incident {

        public final long id;
        public final FaultObservation.Kind kind;
        public final String gtReason;
        public final long startedAt;
        public final Long endedAt;
        public final FaultObservation.Change endChange;

        private Incident(long id, FaultObservation.Kind kind, String gtReason, long startedAt, Long endedAt,
            FaultObservation.Change endChange) {
            this.id = id;
            this.kind = kind;
            this.gtReason = gtReason;
            this.startedAt = startedAt;
            this.endedAt = endedAt;
            this.endChange = endChange;
        }
    }
}
