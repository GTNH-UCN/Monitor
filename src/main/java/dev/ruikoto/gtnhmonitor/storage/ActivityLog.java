package dev.ruikoto.gtnhmonitor.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 记录网页、游戏指令与机器人触发的用户操作。可见性在 SQL 分页前应用。 */
public final class ActivityLog {

    private ActivityLog() {}

    public static long record(Connection connection, UUID actor, String actorName, long now, String scope,
        String action, String target, String result) throws SQLException {
        String identity = actor == null ? "console" : actor.toString();
        try (PreparedStatement sql = connection.prepareStatement(
            "INSERT INTO audit_events(actor,actor_name,occurred_at,scope,action,target,result)"
                + " VALUES(?,coalesce(?,(SELECT username FROM web_accounts WHERE id=? OR player_id=? LIMIT 1),?),"
                + "?,?,?,?,?) RETURNING id")) {
            sql.setString(1, identity);
            sql.setString(2, actorName);
            sql.setString(3, identity);
            sql.setString(4, identity);
            sql.setString(5, identity);
            sql.setLong(6, now);
            sql.setString(7, scope);
            sql.setString(8, action);
            sql.setString(9, target);
            sql.setString(10, result);
            try (ResultSet row = sql.executeQuery()) {
                if (!row.next()) throw new SQLException("无法登记操作日志");
                return row.getLong(1);
            }
        }
    }

    public static void finish(Connection connection, long id, String result) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("UPDATE audit_events SET result=? WHERE id=?")) {
            sql.setString(1, result);
            sql.setLong(2, id);
            sql.executeUpdate();
        }
    }

    public static MonitorHistory.Page<Entry> list(Connection connection, String scope, UUID account, UUID player,
        long from, long to, String action, Long cursorTime, Long cursorId, int limit) throws SQLException {
        if (!"shared".equals(scope) && !"personal".equals(scope) && !"admin".equals(scope) && !"all".equals(scope)) {
            throw new IllegalArgumentException("未知日志范围");
        }
        boolean own = scope.equals("personal") && account != null;
        boolean all = scope.equals("all");
        String text = "SELECT id,COALESCE(actor_name,actor) AS display_actor,occurred_at,scope,action,target,result"
            + " FROM audit_events WHERE occurred_at>=? AND occurred_at<?"
            + (all ? "" : " AND scope=?")
            + (own ? " AND (actor=? OR actor=?)" : "")
            + (action == null ? "" : " AND action=?")
            + (cursorTime == null ? "" : " AND (occurred_at,id)<(?,?)")
            + " ORDER BY occurred_at DESC,id DESC LIMIT ?";
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            sql.setLong(1, from);
            sql.setLong(2, to);
            int parameter = 3;
            if (!all) sql.setString(parameter++, scope);
            if (own) {
                sql.setString(parameter++, account.toString());
                sql.setString(parameter++, player == null ? null : player.toString());
            }
            if (action != null) sql.setString(parameter++, action);
            if (cursorTime != null) {
                sql.setLong(parameter++, cursorTime);
                sql.setLong(parameter++, cursorId);
            }
            sql.setInt(parameter, limit + 1);
            try (ResultSet rows = sql.executeQuery()) {
                List<Entry> entries = new ArrayList<>();
                while (rows.next()) entries.add(new Entry(rows));
                String next = null;
                if (entries.size() > limit) {
                    entries.remove(limit);
                    Entry last = entries.get(limit - 1);
                    next = last.occurredAt + ":" + last.id;
                }
                return new MonitorHistory.Page<>(entries, next);
            }
        }
    }

    public static final class Entry {
        public final long id;
        public final String actorName;
        public final long occurredAt;
        public final String scope;
        public final String action;
        public final String target;
        public final String result;

        Entry(ResultSet row) throws SQLException {
            id = row.getLong("id");
            actorName = row.getString("display_actor");
            occurredAt = row.getLong("occurred_at");
            scope = row.getString("scope");
            action = row.getString("action");
            target = row.getString("target");
            result = row.getString("result");
        }
    }
}
