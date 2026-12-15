package dev.ruikoto.gtnhmonitor.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;

/** 单写线程核对物理位置。历史事件保留原始 UUID，连续换号只需一次映射即可找到最新机器。 */
public final class MachineIdentities {

    private static final String POSITION = "world_id,dimension,x,y,z";
    private static final String CANDIDATES = "SELECT " + POSITION + ",machine_id,meta_id,availability,run_id,sequence,observed_at"
        + " FROM machines m WHERE NOT EXISTS(SELECT 1 FROM machine_identity i WHERE i.old_id=m.machine_id)";
    private static final String REMOVALS = "SELECT " + POSITION
        + ",old_id AS machine_id,meta_id,'REMOVED' AS availability,run_id,sequence,recorded_at AS observed_at"
        + " FROM machine_identity WHERE reason='REMOVED'";
    private static final String AT_POSITION = " AND world_id=? AND dimension=? AND x=? AND y=? AND z=?";
    // 序列号在一次运行内递增。系统时钟可能回拨，不按墙钟时间推断拆装顺序。
    private static final String ORDER = " ORDER BY " + POSITION
        + ",run_id DESC,sequence DESC,observed_at DESC,machine_id";

    private MachineIdentities() {}

    /** 返回当前世界的历史 UUID 映射。值为 null 表示归档，不可分配给新机器。 */
    static Map<UUID, UUID> aliases(Connection connection, UUID world) throws SQLException {
        return aliases(connection, world, true);
    }

    /** 已清理的拆机记录由采集端的固定位图保留，无需在运行时再常驻一份精确映射。 */
    public static Map<UUID, UUID> liveAliases(Connection connection, UUID world) throws SQLException {
        return aliases(connection, world, false);
    }

    private static Map<UUID, UUID> aliases(Connection connection, UUID world, boolean includeRemoved) throws SQLException {
        Map<UUID, UUID> result = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT old_id,current_id FROM machine_identity WHERE world_id=?"
                + (includeRemoved ? "" : " AND reason<>'REMOVED'"))) {
            query.setString(1, world.toString());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String target = rows.getString(2);
                    result.put(UUID.fromString(rows.getString(1)), target == null ? null : UUID.fromString(target));
                }
            }
        }
        return result;
    }

    /** 升级或启动时核对旧快照，返回新增关联及归档数量。 */
    public static int reconcile(Connection connection, long now) throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            // 首次导入的历史证据可能已有数月，必须先参与本轮核对。
            // 旧运行未保存采样配置。仅标记超过允许的最大采样间隔的同轮缺口。
            int changes = reconcileRows(connection, null, now, 60_000L);
            update(connection, "DELETE FROM machine_identity WHERE reason='REMOVED' AND recorded_at<?"
                + " AND NOT EXISTS(SELECT 1 FROM machines WHERE machine_id=old_id)", now - 30L * SnapshotHistory.DAY);
            return changes;
        });
    }

    /** 位置的实际占用发生变化后，在快照写入事务内复核。 */
    public static int reconcilePosition(Connection connection, MachineSnapshot snapshot, long now, long gapThreshold)
        throws SQLException {
        return MonitorDatabase.transact(connection, () -> reconcileRows(connection, snapshot, now, gapThreshold));
    }

    /** 仅在区块已完成扫描且原位置为空时调用。位置已变更或已有新观测时忽略过期请求。 */
    public static boolean archive(Connection connection, MachineSnapshot old, long runId, long now) throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            // 同一运行内按序号识别卸载快照。时钟回拨时 observed_at 会被钳制到上次时间。
            // 旧运行恢复的 UNKNOWN 仍需比对数据库中的原始时间，避免误认跨轮重复的序号。
            try (PreparedStatement query = connection.prepareStatement(CANDIDATES + AT_POSITION
                + " AND machine_id=? AND meta_id=? AND sequence=? AND availability<>'REMOVED'"
                + " AND (observed_at=? OR (run_id=? AND availability='UNLOADED' AND observed_at>?))")) {
                bindPosition(query, old, 1);
                query.setString(6, old.machineId.toString());
                query.setInt(7, old.metaId);
                query.setLong(8, old.sequence);
                query.setLong(9, old.observedAt);
                if (old.availability == MachineSnapshot.Availability.UNLOADED) query.setLong(10, runId);
                else query.setNull(10, java.sql.Types.INTEGER);
                query.setLong(11, old.observedAt);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) return false;
                }
            }
            String id = old.machineId.toString();
            new Writer(connection, now).retire(id, null, "EMPTY");
            StorageMaintenance.reconcileMachineRuleTargets(connection, Collections.singletonMap(id, null));
            return true;
        });
    }

    private static void bindPosition(PreparedStatement query, MachineSnapshot snapshot, int start) throws SQLException {
        query.setString(start, snapshot.worldId.toString());
        query.setInt(start + 1, snapshot.dimension);
        query.setInt(start + 2, snapshot.x);
        query.setInt(start + 3, snapshot.y);
        query.setInt(start + 4, snapshot.z);
    }

    private static int reconcileRows(Connection connection, MachineSnapshot position, long now, long gapThreshold)
        throws SQLException {
        // 先关闭游标再改身份表，避免遍历时 NOT EXISTS 的结果变化。只暂存冲突，不复制历史快照。
        List<Decision> decisions = new ArrayList<>();
        String where = position == null ? "" : AT_POSITION;
        try (PreparedStatement query = connection.prepareStatement(
            CANDIDATES + where + " UNION ALL " + REMOVALS + where + ORDER)) {
            if (position != null) {
                bindPosition(query, position, 1);
                bindPosition(query, position, 6);
            }
            try (ResultSet rows = query.executeQuery()) {
                Occupant latest = null;
                String adjacent = null;
                String barrier = null;
                while (rows.next()) {
                    boolean removed = "REMOVED".equals(rows.getString("availability"));
                    if (latest == null || !latest.matches(rows)) {
                        latest = new Occupant(rows);
                        adjacent = latest.id;
                        barrier = removed ? "DISMANTLED" : null;
                    } else if (removed) {
                        barrier = "DISMANTLED";
                    } else {
                        // 同一位置 A→B→A 也必须断开，不能跨过中途的换型或拆除。
                        if (barrier == null && latest.meta != rows.getInt("meta_id")) barrier = "REPLACED";
                        String old = rows.getString("machine_id");
                        decisions.add(new Decision(old, barrier == null ? latest.id : null,
                            barrier == null ? "REKEYED" : barrier, adjacent));
                        adjacent = old;
                    }
                }
            }
        }
        Map<String, String> targets = new HashMap<>();
        if (position == null) {
            // 早期 v10 库可能留有已归档机器的规则，只检查现存规则的目标。
            try (Statement query = connection.createStatement();
                ResultSet rows = query.executeQuery("SELECT i.old_id FROM machine_identity i WHERE i.current_id IS NULL"
                    + " AND i.old_id IN (SELECT target_key FROM alert_rules WHERE scope='MACHINE'"
                    + " UNION SELECT t.target_key FROM alert_rule_targets t JOIN alert_rules r ON r.id=t.rule_id"
                    + " WHERE r.scope='MACHINE')")) {
                while (rows.next()) targets.put(rows.getString(1), null);
            }
        }
        if (!decisions.isEmpty()) {
            Writer writer = new Writer(connection, now);
            for (Decision decision : decisions) {
                // 历史映射扁平化到最新身份，停采区间只跨相邻两代，不能盖住中间机器的正常采样。
                if (decision.current != null) {
                    update(connection, "INSERT INTO data_gaps(machine_id,from_at,to_at,reason)"
                        + " SELECT machine_id,observed_at,first_seen,CASE WHEN restarted THEN 'server_restart'"
                        + " WHEN availability='UNLOADED' THEN 'chunk_unloaded' ELSE 'sampling_gap' END"
                        + " FROM (SELECT a.machine_id,a.observed_at,a.availability,b.first_seen,"
                        + " EXISTS(SELECT 1 FROM server_runs r WHERE r.id>a.run_id AND r.id<=b.run_id"
                        + " AND r.started_at<=b.first_seen) AS restarted FROM machines a,machines b"
                        + " WHERE a.machine_id=? AND b.machine_id=? AND a.observed_at<b.first_seen)"
                        + " WHERE restarted OR first_seen-observed_at>?", decision.old, decision.adjacent, gapThreshold);
                }
                writer.retire(decision.old, decision.current, decision.reason);
                targets.put(decision.old, decision.current);
            }
        }
        StorageMaintenance.reconcileMachineRuleTargets(connection, targets);
        return decisions.size();
    }

    private static final class Occupant {

        final String id, world;
        final int dimension, x, y, z, meta;

        Occupant(ResultSet rows) throws SQLException {
            id = rows.getString("machine_id");
            world = rows.getString("world_id");
            dimension = rows.getInt("dimension");
            x = rows.getInt("x");
            y = rows.getInt("y");
            z = rows.getInt("z");
            meta = rows.getInt("meta_id");
        }

        boolean matches(ResultSet rows) throws SQLException {
            return x == rows.getInt("x") && y == rows.getInt("y") && z == rows.getInt("z")
                && dimension == rows.getInt("dimension") && world.equals(rows.getString("world_id"));
        }
    }

    private static final class Decision {

        final String old, current, reason, adjacent;

        Decision(String old, String current, String reason, String adjacent) {
            this.adjacent = adjacent;
            this.old = old;
            this.current = current;
            this.reason = reason;
        }
    }

    private static final class Writer {

        private final Connection db;
        private final long now;
        private final Set<String> tables = new HashSet<>();

        Writer(Connection db, long now) throws SQLException {
            this.db = db;
            this.now = now;
            // 旧库的通知模块可能从未启用，相关表由各模块在主库升级后初始化。
            try (Statement sql = db.createStatement();
                ResultSet rows = sql.executeQuery("SELECT name FROM sqlite_schema WHERE type='table'")) {
                while (rows.next()) tables.add(rows.getString(1));
            }
            // 老版 QQ 表先于 removed 列存在。身份迁移发生在 QQ 模块自身的兼容升级之前。
            if (tables.contains("qq_faults")) {
                try (Statement sql = db.createStatement()) {
                    boolean hasRemoved;
                    try (ResultSet row = sql.executeQuery("SELECT 1 FROM pragma_table_info('qq_faults') WHERE name='removed'")) {
                        hasRemoved = row.next();
                    }
                    if (!hasRemoved) sql.execute("ALTER TABLE qq_faults ADD COLUMN removed INTEGER NOT NULL DEFAULT 0");
                }
            }
        }

        void retire(String old, String current, String reason) throws SQLException {
            update(db, "INSERT INTO machine_identity(old_id,current_id,reason,recorded_at," + POSITION + ",meta_id)"
                + " SELECT machine_id,?,?,?," + POSITION + ",meta_id FROM machines WHERE machine_id=?",
                current, reason, now, old);
            if (current != null) {
                update(db, "UPDATE machine_identity SET current_id=? WHERE current_id=?", current, old);
                transferSettings(old, current);
                // 已结束的故障保留原 UUID。新机同类故障已打开时保留新机的事件编号。
                // 只在首次迁移时固定故障起始身份，后续换号保留最初的 UUID。
                update(db, "UPDATE OR IGNORE fault_incidents SET machine_id=?,"
                    + " location=json_insert(coalesce(location,'{}'),'$.originalMachineId',machine_id)"
                    + " WHERE machine_id=? AND ended_at IS NULL",
                    current, old);
                if (tables.contains("active_rule_alerts")) {
                    update(db, "UPDATE OR IGNORE active_rule_alerts SET machine_id=?,"
                        + " incident_id=CASE WHEN incident_id IS NULL THEN NULL ELSE"
                        + " (SELECT id FROM fault_incidents f WHERE f.machine_id=? AND f.kind=active_rule_alerts.kind"
                        + " AND f.ended_at IS NULL) END WHERE machine_id=?", current, current, old);
                }
            }
            retireAlerts(old, current);
        }

        private void transferSettings(String old, String current) throws SQLException {
            if (tables.contains("qq_cooldowns")) dev.ruikoto.gtnhmonitor.qq.QqStore.transferCooldowns(db, old, current);
            update(db, "INSERT INTO machine_labels(machine_id,alias,group_id,notes,updated_by,updated_at)"
                + " SELECT ?,alias,group_id,notes,updated_by,updated_at FROM machine_labels WHERE machine_id=?"
                + " ON CONFLICT(machine_id) DO UPDATE SET alias=coalesce(machine_labels.alias,excluded.alias),"
                + " group_id=coalesce(machine_labels.group_id,excluded.group_id),"
                + " notes=coalesce(machine_labels.notes,excluded.notes)", current, old);
            update(db, "UPDATE OR IGNORE favorites SET machine_id=? WHERE machine_id=?", current, old);
            update(db, "DELETE FROM favorites WHERE machine_id=?", old);
            update(db, "UPDATE OR IGNORE user_hidden_machines SET target_key=? WHERE scope='MACHINE' AND target_key=?",
                current, old);
            update(db, "DELETE FROM user_hidden_machines WHERE scope='MACHINE' AND target_key=?", old);
            update(db, "UPDATE silences SET machine_id=? WHERE machine_id=? AND until_at>?", current, old, now);
        }

        private void retireAlerts(String old, String current) throws SQLException {
            // 故障或规则投递有独立编号。只静默撤销未能迁移的活动事件，不发恢复或拆除通知。
            if (tables.contains("active_rule_alerts")) {
                String canceled = " IN (SELECT event_id FROM active_rule_alerts WHERE machine_id=?)";
                if (tables.contains("chat_rule_outbox")) {
                    update(db, "DELETE FROM chat_rule_outbox WHERE event_id" + canceled, old);
                }
                if (tables.contains("qq_faults")) {
                    update(db, "UPDATE qq_faults SET removed=1,recovery_allowed=0 WHERE incident_id" + canceled, old);
                }
                update(db, "DELETE FROM active_rule_alerts WHERE machine_id=?", old);
            }
            String closed = " IN (SELECT id FROM fault_incidents WHERE machine_id=? AND ended_at IS NULL)";
            if (tables.contains("chat_alert_incidents")) {
                update(db, "DELETE FROM chat_alert_incidents WHERE incident_id" + closed, old);
            }
            if (tables.contains("chat_rule_outbox")) {
                if (current == null) update(db, "DELETE FROM chat_rule_outbox WHERE machine_id=?", old);
                else update(db, "UPDATE chat_rule_outbox SET machine_id=? WHERE machine_id=?", current, old);
            }
            if (tables.contains("qq_faults")) {
                if (current == null) {
                    update(db, "UPDATE qq_faults SET removed=1,recovery_allowed=0 WHERE machine=? AND recovered IS NULL", old);
                } else {
                    update(db, "UPDATE qq_faults SET removed=1,recovery_allowed=0 WHERE incident_id" + closed, old);
                    update(db, "UPDATE qq_faults SET machine=? WHERE machine=? AND recovered IS NULL AND removed=0",
                        current, old);
                }
            }
            update(db, "UPDATE fault_incidents SET ended_at=max(started_at,?),end_change='REMOVED'"
                + " WHERE machine_id=? AND ended_at IS NULL", now, old);
        }
    }

    private static void update(Connection connection, String text, Object... args) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            for (int i = 0; i < args.length; i++) sql.setObject(i + 1, args[i]);
            sql.executeUpdate();
        }
    }
}
