package dev.ruikoto.gtnhmonitor.bootstrap;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory.AlertRule;

/** 持久化每条规则自己的触发状态。网页故障编号可以由同机同类的多个事件共享。 */
final class RuleAlertEvents {

    private RuleAlertEvents() {}

    static void initialize(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS active_rule_alerts (event_id INTEGER PRIMARY KEY, rule_id INTEGER NOT NULL,"
                + " machine_id TEXT NOT NULL REFERENCES machines(machine_id) ON DELETE CASCADE, kind TEXT NOT NULL,"
                + " threshold INTEGER, incident_id INTEGER, detached INTEGER NOT NULL, recipient_scope TEXT NOT NULL,"
                + " qq_mode TEXT NOT NULL, player_id TEXT, qq_started INTEGER NOT NULL, chat_started INTEGER NOT NULL,"
                + " UNIQUE(rule_id,machine_id))");
            sql.execute("CREATE INDEX IF NOT EXISTS active_rule_alerts_incident ON active_rule_alerts(incident_id)");
            sql.execute("CREATE INDEX IF NOT EXISTS active_rule_alerts_detached ON active_rule_alerts(event_id) WHERE detached=1");
            // 早期 v10 归档关联机器时保留了机器行，旧的拆除事件无法通过外键级联回收。
            sql.execute("DELETE FROM active_rule_alerts WHERE EXISTS (SELECT 1 FROM machine_identity"
                + " WHERE old_id=active_rule_alerts.machine_id AND reason='DISMANTLED')");
        }
    }

    static void add(Connection connection, long id, AlertRule rule, UUID machine, Kind kind, Long incident,
        boolean detached, boolean qq, boolean chat) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("INSERT INTO active_rule_alerts(event_id,rule_id,"
            + "machine_id,kind,threshold,incident_id,detached,recipient_scope,qq_mode,player_id,qq_started,chat_started)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
            sql.setLong(1, id);
            sql.setLong(2, rule.id);
            sql.setString(3, machine.toString());
            sql.setString(4, kind.name());
            sql.setObject(5, rule.threshold);
            sql.setObject(6, incident);
            sql.setBoolean(7, detached);
            sql.setString(8, rule.recipientScope);
            sql.setString(9, rule.qqMode);
            UUID player = "SELF".equals(rule.recipientScope) ? rule.creatorPlayerId : null;
            sql.setString(10, player == null ? null : player.toString());
            sql.setBoolean(11, qq);
            sql.setBoolean(12, chat);
            sql.executeUpdate();
        }
    }

    static List<Event> inWorld(Connection connection, UUID world, boolean detachedOnly) throws SQLException {
        List<Event> result = new ArrayList<>();
        try (PreparedStatement sql = connection.prepareStatement("SELECT a.* FROM active_rule_alerts a"
            + " JOIN machines m ON m.machine_id=a.machine_id WHERE m.world_id=?"
            + (detachedOnly ? " AND a.detached=1" : ""))) {
            if (world == null) return result;
            sql.setString(1, world.toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(new Event(rows));
            }
        }
        return result;
    }

    /** 查找仍使用升级前共享故障编号投递的记录，规则自身的投递另按事件编号管理。 */
    static Set<Long> legacyDeliveryIncidents(Connection connection, UUID world) throws SQLException {
        Set<Long> ids = new LinkedHashSet<>();
        if (world == null) return ids;
        try (PreparedStatement sql = connection.prepareStatement("SELECT DISTINCT a.incident_id FROM active_rule_alerts a"
            + " JOIN machines m ON m.machine_id=a.machine_id WHERE m.world_id=? AND a.detached=0 AND ("
            + "EXISTS(SELECT 1 FROM qq_faults q WHERE q.incident_id=a.incident_id AND q.alert_rule_id=0 AND q.removed=0)"
            + " OR EXISTS(SELECT 1 FROM chat_alert_incidents c WHERE c.incident_id=a.incident_id))")) {
            sql.setString(1, world.toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) ids.add(rows.getLong(1));
            }
        }
        return ids;
    }

    static Event find(Connection connection, long ruleId, UUID machine) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT * FROM active_rule_alerts WHERE rule_id=? AND machine_id=?")) {
            sql.setLong(1, ruleId);
            sql.setString(2, machine.toString());
            try (ResultSet row = sql.executeQuery()) {
                return row.next() ? new Event(row) : null;
            }
        }
    }

    static long openIncident(Connection connection, UUID machine, Kind kind) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT id FROM fault_incidents WHERE machine_id=? AND kind=? AND ended_at IS NULL")) {
            sql.setString(1, machine.toString());
            sql.setString(2, kind.name());
            try (ResultSet row = sql.executeQuery()) {
                if (!row.next()) throw new SQLException("未找到要恢复的旧规则故障");
                return row.getLong(1);
            }
        }
    }

    static void disableDeliveries(Connection connection, Event event, boolean qq, boolean game) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "UPDATE active_rule_alerts SET qq_started=qq_started AND NOT ?,"
                + " chat_started=CASE WHEN ? THEN 0 ELSE chat_started END"
                + " WHERE event_id=?")) {
            sql.setBoolean(1, qq);
            sql.setBoolean(2, game);
            sql.setLong(3, event.id);
            sql.executeUpdate();
        }
    }

    /** 标记游戏线程已向玩家发送的异常。只在这之后生成游戏内恢复通知。 */
    static void markChatDispatched(Connection connection, List<Long> eventIds) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("UPDATE active_rule_alerts SET chat_started=2"
            + " WHERE event_id=? AND chat_started=1 AND incident_id IS NOT NULL AND detached=0")) {
            for (long eventId : eventIds) {
                sql.setLong(1, eventId);
                sql.addBatch();
            }
            sql.executeBatch();
        }
    }

    /** 删除规则自己的事件，最后一个关联事件退出时允许结束网页故障。 */
    static boolean end(Connection connection, Event event) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("DELETE FROM active_rule_alerts WHERE event_id=?")) {
            sql.setLong(1, event.id);
            sql.executeUpdate();
        }
        if (event.incident == null) return false;
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT 1 FROM active_rule_alerts WHERE incident_id=? LIMIT 1")) {
            sql.setLong(1, event.incident);
            try (ResultSet row = sql.executeQuery()) {
                return !row.next();
            }
        }
    }

    static final class Event {
        final long id;
        final long ruleId;
        final UUID machine;
        final Kind kind;
        final Long threshold;
        final Long incident;
        final boolean detached;
        final String scope;
        final String qqMode;
        final UUID player;
        final boolean qqStarted;
        final boolean chatStarted;
        final boolean chatDispatched;

        Event(ResultSet row) throws SQLException {
            id = row.getLong("event_id");
            ruleId = row.getLong("rule_id");
            machine = UUID.fromString(row.getString("machine_id"));
            kind = Kind.valueOf(row.getString("kind"));
            threshold = nullableLong(row, "threshold");
            incident = nullableLong(row, "incident_id");
            detached = row.getBoolean("detached");
            scope = row.getString("recipient_scope");
            qqMode = row.getString("qq_mode");
            String playerId = row.getString("player_id");
            player = playerId == null ? null : UUID.fromString(playerId);
            qqStarted = row.getBoolean("qq_started");
            int chatState = row.getInt("chat_started");
            chatStarted = chatState > 0;
            chatDispatched = chatState == 2;
        }

        boolean legacyDelivery() {
            return incident != null && incident == id;
        }

        private static Long nullableLong(ResultSet row, String name) throws SQLException {
            long value = row.getLong(name);
            return row.wasNull() ? null : value;
        }
    }
}
