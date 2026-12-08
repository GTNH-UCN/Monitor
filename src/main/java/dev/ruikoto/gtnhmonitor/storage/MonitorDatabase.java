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
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.sqlite.JDBC;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;

/** 监控数据库写入入口，由单一存储线程持有。 */
public final class MonitorDatabase implements AutoCloseable {

    private static final int SCHEMA_VERSION = 1;

    private final Connection connection;
    private final long runId;

    private MonitorDatabase(Connection connection, long runId) {
        this.connection = connection;
        this.runId = runId;
    }

    /** 打开监控数据库，初始化表并登记本次运行。调用方负责关闭。 */
    public static MonitorDatabase open(Path file, long startedAt) throws IOException, SQLException {
        Path path = file.toAbsolutePath().normalize();
        Files.createDirectories(path.getParent());
        // 显式使用驱动，避免 Forge 类加载器与 DriverManager 自动发现的加载器不同。
        Connection connection = new JDBC().connect("jdbc:sqlite:" + path, new Properties());
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=2000");
                statement.execute("PRAGMA foreign_keys=ON");
            }
            migrate(connection);
            try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!result.next() || !"wal".equalsIgnoreCase(result.getString(1))) {
                    throw new SQLException("无法启用监控数据库 WAL");
                }
            }
            try (PreparedStatement start = connection.prepareStatement(
                "INSERT INTO server_runs(started_at) VALUES (?) RETURNING id")) {
                start.setLong(1, startedAt);
                try (ResultSet row = start.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法登记本次监控运行");
                    return new MonitorDatabase(connection, row.getLong(1));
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

    private static void migrate(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            int version;
            try (ResultSet row = sql.executeQuery("PRAGMA user_version")) {
                if (!row.next()) throw new SQLException("无法读取监控数据库版本");
                version = row.getInt(1);
            }
            if (version == SCHEMA_VERSION) return;
            if (version != 0) {
                throw new SQLException("不支持的监控数据库版本 " + version + "，当前版本为 " + SCHEMA_VERSION);
            }
        }
        transaction(connection, () -> {
            try (Statement sql = connection.createStatement()) {
                sql.execute("CREATE TABLE server_runs (id INTEGER PRIMARY KEY, started_at INTEGER NOT NULL,"
                    + " stopped_at INTEGER)");
                sql.execute("CREATE TABLE fault_observation_order (machine_id TEXT PRIMARY KEY,"
                    + " run_id INTEGER NOT NULL REFERENCES server_runs(id), sequence INTEGER NOT NULL)");
                sql.execute("CREATE TABLE fault_incidents (id INTEGER PRIMARY KEY, machine_id TEXT NOT NULL,"
                    + " kind TEXT NOT NULL, gt_reason TEXT NOT NULL, started_at INTEGER NOT NULL,"
                    + " started_run_id INTEGER NOT NULL REFERENCES server_runs(id), started_tick INTEGER NOT NULL,"
                    + " ended_at INTEGER, end_change TEXT)");
                sql.execute("CREATE UNIQUE INDEX one_active_fault ON fault_incidents(machine_id, kind)"
                    + " WHERE ended_at IS NULL");
                sql.execute("CREATE INDEX fault_history ON fault_incidents(machine_id, started_at DESC, id DESC)");
                sql.execute("PRAGMA user_version=" + SCHEMA_VERSION);
            }
        });
    }

    /** 原子应用一条故障变化，重复或过时的同机观察无效。 */
    public void record(FaultObservation observation) throws SQLException {
        transaction(connection, () -> {
            if (!acceptSequence(observation)) return;
            if (observation.change == FaultObservation.Change.STARTED) {
                openIncident(observation);
            } else {
                closeIncidents(observation);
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

    private void openIncident(FaultObservation observation) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO fault_incidents(machine_id, kind, gt_reason, started_at, started_run_id, started_tick)"
                + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(machine_id, kind) WHERE ended_at IS NULL DO NOTHING")) {
            insert.setString(1, observation.machineId.toString());
            insert.setString(2, observation.kind.name());
            insert.setString(3, observation.gtReason);
            insert.setLong(4, observation.observedAt);
            insert.setLong(5, runId);
            insert.setLong(6, observation.gameTick);
            insert.executeUpdate();
        }
    }

    private void closeIncidents(FaultObservation observation) throws SQLException {
        boolean removed = observation.change == FaultObservation.Change.REMOVED;
        String kindFilter = removed ? "" : " AND kind=?";
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE fault_incidents SET ended_at=max(started_at, ?), end_change=?"
                + " WHERE machine_id=? AND ended_at IS NULL" + kindFilter)) {
            update.setLong(1, observation.observedAt);
            update.setString(2, observation.change.name());
            update.setString(3, observation.machineId.toString());
            if (!removed) update.setString(4, observation.kind.name());
            update.executeUpdate();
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
        try (Connection ignored = connection;
            PreparedStatement stop = connection.prepareStatement("UPDATE server_runs SET stopped_at=? WHERE id=?")) {
            stop.setLong(1, System.currentTimeMillis());
            stop.setLong(2, runId);
            stop.executeUpdate();
        }
    }

    private static void transaction(Connection connection, SqlAction action) throws SQLException {
        connection.setAutoCommit(false);
        try {
            action.run();
            connection.commit();
        } catch (SQLException | RuntimeException ex) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                ex.addSuppressed(rollback);
                throw ex;
            }
            try {
                connection.setAutoCommit(true);
            } catch (SQLException cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
        connection.setAutoCommit(true);
    }

    private interface SqlAction {

        void run() throws SQLException;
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
