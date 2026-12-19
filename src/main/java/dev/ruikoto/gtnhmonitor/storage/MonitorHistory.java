package dev.ruikoto.gtnhmonitor.storage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

/** 历史、故障和机器公共资料查询。时间统一使用 UTC 毫秒，区间为左闭右开。 */
public final class MonitorHistory {

    private static final int MAX_ROWS = 200;
    private static final int MAX_BUCKETS = 4_500;
    private static final int MAX_RESTORED_MACHINES = 100_000;
    static final int MAX_HISTORY_RECIPE_BYTES = 512 * 1024;
    static final int MAX_ONE_RECIPE_BYTES = 64 * 1024;
    private static final String FAULT_WORLD_FILTER = " AND (m.world_id=? OR m.world_id IS NULL)";

    private static final String CURRENT = " AND NOT EXISTS (SELECT 1 FROM machine_identity WHERE old_id=machine_id)";
    private static final String IDENTITY_COLUMNS = "SELECT machine_id,dimension,x,y,z,meta_id,machine_class,"
        + "observed_at,sequence FROM machines WHERE world_id=? AND availability<>'REMOVED'" + CURRENT;
    private static final String CURRENT_TARGET = " AND (scope<>'MACHINE' OR NOT EXISTS"
        + " (SELECT 1 FROM machine_identity WHERE old_id=target_key))";

    private MonitorHistory() {}

    /** 关联已扁平化，独立归档的机器只允许查询自身历史。 */
    public static UUID canonicalId(Connection connection, UUID machineId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT current_id FROM machine_identity WHERE old_id=? AND current_id IS NOT NULL")) {
            query.setString(1, machineId.toString());
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? UUID.fromString(row.getString(1)) : machineId;
            }
        }
    }

    // 同一页各查询共用身份集合。无旧身份时保留单机等值查找，避免为排序扫描全部历史。
    static final class HistoryIds {
        final List<String> members = new ArrayList<>();
        final String predicate;
        final String argument;

        HistoryIds(Connection connection, UUID machineId) throws SQLException {
            String current = canonicalId(connection, machineId).toString();
            members.add(current);
            try (PreparedStatement query = connection.prepareStatement(
                "SELECT old_id FROM machine_identity WHERE current_id=? ORDER BY old_id")) {
                query.setString(1, current);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) members.add(rows.getString(1));
                }
            }
            predicate = members.size() == 1 ? "=?" : " IN (SELECT value FROM json_each(?))";
            argument = members.size() == 1 ? current : SnapshotHistory.GSON.toJson(members);
        }
    }

    /** 在 Forge 启动线程解析快照与嵌套配方的 Gson 适配器，避免恢复线程并发触发 LaunchWrapper 类转换。 */
    public static void prepareSnapshotCodec() {
        SnapshotHistory.GSON.getAdapter(MachineSnapshot.class);
    }

    /** 恢复上次观察的机器快照。调用方按新的运行批次标记可观测状态。 */
    public static List<MachineSnapshot> knownMachines(Connection connection, int limit) throws SQLException {
        return knownMachines(connection, null, limit);
    }

    private static List<MachineSnapshot> knownMachines(Connection connection, UUID worldId, int limit)
        throws SQLException {
        if (limit < 1 || limit > MAX_RESTORED_MACHINES) throw new IllegalArgumentException("恢复快照数量无效");
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT snapshot_json FROM machines WHERE availability<>'REMOVED'" + CURRENT
                + (worldId == null ? "" : " AND world_id=?") + " ORDER BY observed_at DESC,machine_id LIMIT ?")) {
            if (worldId != null) sql.setString(1, worldId.toString());
            sql.setInt(worldId == null ? 1 : 2, limit);
            try (ResultSet rows = sql.executeQuery()) {
                List<MachineSnapshot> result = new ArrayList<>();
                while (rows.next()) result.add(SnapshotHistory.GSON.fromJson(rows.getString(1), MachineSnapshot.class));
                return result;
            }
        }
    }

    /** 检查新一轮区块状态之前，历史上的机器均为暂不可观察。 */
    public static List<MachineSnapshot> lastMachines(Connection connection) throws SQLException {
        return lastMachines(connection, null);
    }

    /** 仅恢复当前世界中的旧快照，其他世界的历史仍保存在数据库。 */
    public static List<MachineSnapshot> lastMachines(Connection connection, UUID worldId) throws SQLException {
        return unknownMachines(connection, worldId, MAX_RESTORED_MACHINES);
    }

    private static List<MachineSnapshot> unknownMachines(Connection connection, UUID worldId, int limit) throws SQLException {
        List<MachineSnapshot> result = knownMachines(connection, worldId, limit);
        result.replaceAll(s -> s.withAvailability(MachineSnapshot.Availability.UNKNOWN, s.observedAt, s.sequence, s.gameTick));
        return result;
    }

    /** 看板之外仅保留身份和空位核验所需的字段，不为历史机器反序列化配方。 */
    public static List<MachineSnapshot> startupMachines(Connection connection, UUID worldId, long removedAfter, int liveLimit)
        throws SQLException {
        List<MachineSnapshot> result = unknownMachines(connection, worldId, liveLimit);
        if (worldId != null && result.size() == liveLimit) {
            // 与 knownMachines 用相同顺序划分，时间相同的机器也不能重复或遗漏。
            try (PreparedStatement sql = connection.prepareStatement(
                IDENTITY_COLUMNS + " ORDER BY observed_at DESC,machine_id LIMIT -1 OFFSET ?")) {
                sql.setString(1, worldId.toString());
                sql.setInt(2, liveLimit);
                try (ResultSet rows = sql.executeQuery()) {
                    while (rows.next()) result.add(identity(rows, worldId));
                }
            }
        }
        appendRemoved(connection, worldId, removedAfter, result);
        return result;
    }

    /** 换号提交前，旧 UUID 仍拥有持久化规则，按当时的型号核对收件范围。 */
    public static MachineSnapshot pendingIdentity(Connection connection, UUID worldId, UUID machineId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(IDENTITY_COLUMNS + " AND machine_id=?")) {
            sql.setString(1, worldId.toString());
            sql.setString(2, machineId.toString());
            try (ResultSet rows = sql.executeQuery()) {
                return rows.next() ? identity(rows, worldId) : null;
            }
        }
    }

    private static MachineSnapshot identity(ResultSet row, UUID worldId) throws SQLException {
        return new MachineSnapshot(UUID.fromString(row.getString("machine_id")), worldId, row.getInt("dimension"),
            row.getInt("x"), row.getInt("y"), row.getInt("z"), row.getInt("meta_id"), null, row.getString("machine_class"),
            MachineSnapshot.Availability.UNKNOWN, MachineSnapshot.Activity.UNKNOWN, null, null, MachineSnapshot.EnergyKind.UNKNOWN,
            row.getLong("observed_at"), row.getLong("sequence"), 0, 0, 0, null, null);
    }

    /** 恢复当前世界快照，包含 24 小时内刚移除、尚未永久清理的机器。 */
    public static List<MachineSnapshot> lastMachines(Connection connection, UUID worldId, long removedAfter)
        throws SQLException {
        List<MachineSnapshot> result = lastMachines(connection, worldId);
        appendRemoved(connection, worldId, removedAfter, result);
        return result;
    }

    private static void appendRemoved(Connection connection, UUID worldId, long removedAfter, List<MachineSnapshot> result)
        throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT snapshot_json, COALESCE(removed_at, observed_at) AS removed_at FROM machines"
                + " WHERE availability='REMOVED' AND COALESCE(removed_at, observed_at)>?" + CURRENT
                + (worldId == null ? "" : " AND world_id=?") + " ORDER BY observed_at DESC LIMIT 2000")) {
            sql.setLong(1, removedAfter);
            if (worldId != null) sql.setString(2, worldId.toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    MachineSnapshot snapshot = SnapshotHistory.GSON.fromJson(rows.getString(1), MachineSnapshot.class);
                    result.add(snapshot.withRemovedAt(rows.getLong(2)));
                }
            }
        }
    }

    /** 保留尚未确认恢复的故障类别，避免重启造成重复告警。 */
    public static Map<UUID, Set<FaultObservation.Kind>> activeKinds(Connection connection) throws SQLException {
        return activeKinds(connection, null);
    }

    /** 恢复当前世界的未结故障。未关联到机器的旧记录继续保留，等待实际观察确认。 */
    public static Map<UUID, Set<FaultObservation.Kind>> activeKinds(Connection connection, UUID worldId)
        throws SQLException {
        Map<UUID, Set<FaultObservation.Kind>> result = new LinkedHashMap<>();
        String text = "SELECT f.machine_id,f.kind FROM fault_incidents f"
            + (worldId == null ? "" : " LEFT JOIN machines m ON m.machine_id=f.machine_id")
            + " WHERE f.ended_at IS NULL AND NOT EXISTS (SELECT 1 FROM machine_identity WHERE old_id=f.machine_id)"
            + (worldId == null ? "" : FAULT_WORLD_FILTER);
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            if (worldId != null) sql.setString(1, worldId.toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    UUID machineId = UUID.fromString(rows.getString("machine_id"));
                    result.computeIfAbsent(machineId, id -> EnumSet.noneOf(FaultObservation.Kind.class))
                        .add(FaultObservation.Kind.valueOf(rows.getString("kind")));
                }
            }
        }
        return result;
    }

    public static History history(Connection connection, UUID machineId, long from, long to, int limit, Long beforeAt,
        Long beforeId) throws SQLException {
        validateRange(from, to);
        validatePage(limit, beforeAt, beforeId);
        HistoryIds ids = new HistoryIds(connection, machineId);
        String text = "SELECT e.*,octet_length(r.recipe_json) AS recipe_bytes,"
            + " CASE WHEN octet_length(r.recipe_json)<=? THEN r.recipe_json END AS recipe_json"
            + " FROM machine_state_events e LEFT JOIN recipe_snapshots r"
            + " ON r.id=e.recipe_id WHERE e.machine_id" + ids.predicate + " AND e.observed_at>=? AND e.observed_at<?"
            + cursorClause("e.observed_at", "e.id", beforeAt)
            + " ORDER BY e.observed_at DESC,e.id DESC LIMIT ?";
        List<StateEvent> events = new ArrayList<>();
        Map<String, RecipeSnapshot> templates = new LinkedHashMap<>();
        boolean recipesTruncated = false;
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            sql.setInt(1, MAX_ONE_RECIPE_BYTES);
            sql.setString(2, ids.argument);
            sql.setLong(3, from);
            sql.setLong(4, to);
            int at = setCursor(sql, 5, beforeAt, beforeId);
            sql.setInt(at, limit + 1);
            try (ResultSet rows = sql.executeQuery()) {
                int budget = MAX_HISTORY_RECIPE_BYTES;
                while (rows.next()) {
                    int bytes = rows.getInt("recipe_bytes");
                    boolean materialize = bytes > 0 && bytes <= Math.min(budget, MAX_ONE_RECIPE_BYTES)
                        && events.size() < limit;
                    if (materialize) budget -= bytes;
                    if (bytes > 0 && !materialize && events.size() < limit) recipesTruncated = true;
                    events.add(new StateEvent(rows, materialize ? templates : null));
                }
            }
        }
        String nextCursor = null;
        if (events.size() > limit) {
            events.remove(limit);
            StateEvent tail = events.get(limit - 1);
            nextCursor = cursor(tail.observedAt, tail.id);
        }
        List<Gap> gaps = gaps(connection, ids, from, to);
        List<Bucket> buckets = buckets(connection, ids, from, to);
        Coverage coverage = coverage(connection, ids, from, to, gaps.size() > MAX_ROWS,
            buckets.size() > MAX_BUCKETS, recipesTruncated);
        if (gaps.size() > MAX_ROWS) gaps.remove(MAX_ROWS);
        if (buckets.size() > MAX_BUCKETS) buckets.remove(MAX_BUCKETS);
        return new History(events, buckets, gaps, coverage, nextCursor);
    }

    private static List<Gap> gaps(Connection connection, HistoryIds ids, long from, long to) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT * FROM data_gaps WHERE (machine_id" + ids.predicate + " OR machine_id IS NULL) AND from_at<? AND to_at>?"
                + " ORDER BY from_at,id LIMIT ?")) {
            sql.setString(1, ids.argument);
            sql.setLong(2, to);
            sql.setLong(3, from);
            sql.setInt(4, MAX_ROWS + 1);
            try (ResultSet rows = sql.executeQuery()) {
                List<Gap> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new Gap(
                        Math.max(from, rows.getLong("from_at")),
                        Math.min(to, rows.getLong("to_at")),
                        rows.getString("reason")));
                }
                return result;
            }
        }
    }

    private static List<Bucket> buckets(Connection connection, HistoryIds ids, long from, long to)
        throws SQLException {
        // 切换 UUID 时可能落入同一个时间桶，能耗必须先合并权重和采样时长再取平均值。
        boolean combine = ids.members.size() > 1;
        String fields = combine ? "started_at,bucket_ms,SUM(observed_ms) AS observed_ms,SUM(running_ms) AS running_ms,"
            + "SUM(unknown_ms) AS unknown_ms,SUM(unloaded_ms) AS unloaded_ms,"
            + "SUM(energy_observed_ms) AS energy_observed_ms,SUM(energy_weighted) AS energy_weighted" : "*";
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT " + fields + " FROM metric_buckets WHERE machine_id" + ids.predicate
                + " AND started_at BETWEEN ? AND ? AND started_at<? AND started_at+bucket_ms>?"
                + (combine ? " GROUP BY started_at,bucket_ms" : "") + " ORDER BY started_at,bucket_ms LIMIT ?")) {
            sql.setString(1, ids.argument);
            sql.setLong(2, Math.max(0, from - SnapshotHistory.QUARTER));
            sql.setLong(3, to);
            sql.setLong(4, to);
            sql.setLong(5, from);
            sql.setInt(6, MAX_BUCKETS + 1);
            try (ResultSet rows = sql.executeQuery()) {
                List<Bucket> result = new ArrayList<>();
                while (rows.next()) result.add(new Bucket(rows));
                return result;
            }
        }
    }

    private static Coverage coverage(Connection connection, HistoryIds ids, long from, long to,
        boolean gapsTruncated, boolean bucketsTruncated, boolean recipesTruncated) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT max(m.observed_at) AS observed_at,"
                + " min((SELECT min(observed_at) FROM machine_state_events WHERE machine_id=m.machine_id)) AS event_from,"
                + " min((SELECT min(started_at) FROM metric_buckets WHERE machine_id=m.machine_id)) AS metric_from"
                + " FROM machines m WHERE m.machine_id" + ids.predicate)) {
            sql.setString(1, ids.argument);
            try (ResultSet row = sql.executeQuery()) {
                Long actualFrom = null;
                Long actualTo = null;
                if (row.next()) {
                    actualFrom = SnapshotHistory.getLong(row, "event_from");
                    Long metricFrom = SnapshotHistory.getLong(row, "metric_from");
                    if (actualFrom == null || (metricFrom != null && metricFrom < actualFrom)) actualFrom = metricFrom;
                    actualTo = SnapshotHistory.getLong(row, "observed_at");
                }
                return new Coverage(from, to, actualFrom, actualTo, gapsTruncated, bucketsTruncated, recipesTruncated);
            }
        }
    }

    /** open 为 true 时只返回当前故障，false 时只返回已结束故障，null 时返回全部。 */
    public static Page<Fault> faults(Connection connection, UUID machineId, Boolean open, long from, long to,
        int limit, Long beforeAt, Long beforeId) throws SQLException {
        return faults(connection, machineId, open, from, to, limit, beforeAt, beforeId, null);
    }

    /** groupId 匹配故障发生时的分组。空值表示所有分组。 */
    public static Page<Fault> faults(Connection connection, UUID machineId, Boolean open, long from, long to,
        int limit, Long beforeAt, Long beforeId, Long groupId) throws SQLException {
        return faults(connection, machineId, open, from, to, limit, beforeAt, beforeId, groupId, null);
    }

    /** 仅在查询当前故障时通过 worldId 排除已知属于其他世界的机器。 */
    public static Page<Fault> faults(Connection connection, UUID machineId, Boolean open, long from, long to,
        int limit, Long beforeAt, Long beforeId, Long groupId, UUID worldId) throws SQLException {
        validateRange(from, to);
        validatePage(limit, beforeAt, beforeId);
        HistoryIds ids = machineId == null ? null : new HistoryIds(connection, machineId);
        String machineFilter = ids == null ? "" : " AND f.machine_id" + ids.predicate;
        String groupFilter = groupId == null ? "" : " AND f.group_id=?";
        boolean filterWorld = Boolean.TRUE.equals(open) && worldId != null;
        String stateFilter = open == null ? " AND (f.ended_at IS NOT NULL OR i.old_id IS NULL)"
            : open ? " AND f.ended_at IS NULL AND i.old_id IS NULL" : " AND f.ended_at IS NOT NULL";
        String text = faultSelect() + " WHERE f.started_at>=? AND f.started_at<?" + machineFilter + groupFilter
            + stateFilter + (filterWorld ? FAULT_WORLD_FILTER : "") + cursorClause("f.started_at", "f.id", beforeAt)
            + " ORDER BY f.started_at DESC,f.id DESC LIMIT ?";
        List<Fault> result = new ArrayList<>();
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            sql.setLong(1, from);
            sql.setLong(2, to);
            int at = 3;
            if (ids != null) sql.setString(at++, ids.argument);
            if (groupId != null) sql.setLong(at++, groupId);
            if (filterWorld) sql.setString(at++, worldId.toString());
            at = setCursor(sql, at, beforeAt, beforeId);
            sql.setInt(at, limit + 1);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(new Fault(rows));
            }
        }
        String nextCursor = null;
        if (result.size() > limit) {
            result.remove(limit);
            Fault tail = result.get(limit - 1);
            nextCursor = cursor(tail.startedAt, tail.id);
        }
        return new Page<>(result, nextCursor);
    }

    public static Fault fault(Connection connection, long incidentId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(faultSelect() + " WHERE f.id=?")) {
            sql.setLong(1, incidentId);
            try (ResultSet row = sql.executeQuery()) {
                return row.next() ? new Fault(row) : null;
            }
        }
    }

    private static String faultSelect() {
        return "SELECT f.*,i.current_id,json_extract(f.location,'$.originalMachineId') AS original_id,"
            + " COALESCE(json_extract(f.location,'$.name'),m.name) AS name,"
            + " COALESCE(json_extract(f.location,'$.dimension'),m.dimension) AS dimension,"
            + " COALESCE(json_extract(f.location,'$.x'),m.x) AS x,COALESCE(json_extract(f.location,'$.y'),m.y) AS y,"
            + " COALESCE(json_extract(f.location,'$.z'),m.z) AS z,"
            + " COALESCE(json_extract(f.location,'$.metaId'),m.meta_id) AS meta_id FROM fault_incidents f"
            + " LEFT JOIN machines m ON m.machine_id=f.machine_id LEFT JOIN machine_identity i ON i.old_id=f.machine_id";
    }

    public static boolean acknowledge(Connection connection, long incidentId, UUID actor, long now) throws SQLException {
        boolean[] changed = { false };
        MonitorDatabase.transaction(connection, () -> {
            try (PreparedStatement sql = connection.prepareStatement(
                "UPDATE fault_incidents SET acknowledged_by=?,acknowledged_at=? WHERE id=? AND acknowledged_at IS NULL")) {
                sql.setString(1, actor.toString());
                sql.setLong(2, now);
                sql.setLong(3, incidentId);
                changed[0] = sql.executeUpdate() != 0;
            }
            if (changed[0]) audit(connection, actor, now, "acknowledge_fault", Long.toString(incidentId));
        });
        return changed[0];
    }

    /** 日统计采用 UTC 整日桶，返回实际覆盖的 UTC 区间。 */
    public static Statistics statistics(Connection connection, long from, long to, int limit) throws SQLException {
        validateRange(from, to);
        validatePage(limit, null, null);
        long start = from - from % SnapshotHistory.DAY;
        long end = to % SnapshotHistory.DAY == 0 ? to : to - to % SnapshotHistory.DAY + SnapshotHistory.DAY;
        String totals = "SUM(observed_ms) AS observed_ms,SUM(running_ms) AS running_ms,"
            + "SUM(unknown_ms) AS unknown_ms,SUM(unloaded_ms) AS unloaded_ms,SUM(fault_count) AS fault_count";
        List<Day> days = new ArrayList<>();
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT started_at," + totals + " FROM daily_rollups WHERE started_at>=? AND started_at<?"
                + " GROUP BY started_at ORDER BY started_at DESC LIMIT ?")) {
            sql.setLong(1, start);
            sql.setLong(2, end);
            sql.setInt(3, MonitorConfig.MAX_DAILY_RETENTION_DAYS + 1);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) days.add(new Day(rows));
            }
        }
        List<Rank> ranks = new ArrayList<>();
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT COALESCE(i.current_id,d.machine_id) AS machine_id,COALESCE(l.alias,m.name) AS name,l.alias AS alias,"
                + " m.name AS original_name,m.meta_id AS display_meta_id," + totals
                + " FROM daily_rollups d LEFT JOIN machine_identity i ON i.old_id=d.machine_id"
                + " LEFT JOIN machines m ON m.machine_id=COALESCE(i.current_id,d.machine_id)"
                + " LEFT JOIN machine_labels l ON l.machine_id=m.machine_id"
                + " WHERE d.started_at>=? AND d.started_at<? GROUP BY 1"
                + " ORDER BY fault_count DESC,running_ms DESC,1 LIMIT ?")) {
            sql.setLong(1, start);
            sql.setLong(2, end);
            sql.setInt(3, limit);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) ranks.add(new Rank(rows));
            }
        }
        return new Statistics(start, end, days, ranks);
    }

    public static List<Group> groups(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement();
            ResultSet rows = sql.executeQuery("SELECT id,name FROM public_groups ORDER BY name,id")) {
            List<Group> result = new ArrayList<>();
            while (rows.next()) result.add(new Group(rows.getLong(1), rows.getString(2)));
            return result;
        }
    }

    public static Group createGroup(Connection connection, String name, UUID actor, long now) throws SQLException {
        String cleanName = cleanText(name, 64, true);
        long[] order = new long[1];
        MonitorDatabase.transaction(connection, () -> {
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO public_groups(name,created_at) VALUES(?,?) ON CONFLICT(name) DO NOTHING RETURNING id")) {
                sql.setString(1, cleanName);
                sql.setLong(2, now);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) throw new IllegalArgumentException("分组名称已被使用");
                    order[0] = row.getLong(1);
                }
            }
            audit(connection, actor, now, "create_group", cleanName);
        });
        return new Group(order[0], cleanName);
    }

    public static boolean renameGroup(Connection connection, long id, String name, UUID actor, long now)
        throws SQLException {
        String cleanName = cleanText(name, 64, true);
        return MonitorDatabase.transact(connection, () -> {
            String previous;
            try (PreparedStatement sql = connection.prepareStatement("SELECT name FROM public_groups WHERE id=?")) {
                sql.setLong(1, id);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    previous = row.getString(1);
                }
            }
            if (previous.equals(cleanName)) return true;
            try (PreparedStatement sql = connection.prepareStatement("UPDATE OR IGNORE public_groups SET name=? WHERE id=?")) {
                sql.setString(1, cleanName);
                sql.setLong(2, id);
                if (sql.executeUpdate() == 0) throw new IllegalArgumentException("分组名称已被使用");
            }
            audit(connection, actor, now, "rename_group", previous + " → " + cleanName);
            return true;
        });
    }

    public static boolean deleteGroup(Connection connection, long id, UUID actor, long now) throws SQLException {
        return deleteAndAudit(connection, "DELETE FROM public_groups WHERE id=? RETURNING name", id, actor, now,
            "delete_group");
    }

    public static Map<UUID, Labels> labels(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement();
            ResultSet rows = sql.executeQuery("SELECT machine_id,alias,group_id,notes FROM machine_labels WHERE 1" + CURRENT)) {
            Map<UUID, Labels> result = new LinkedHashMap<>();
            while (rows.next()) {
                result.put(
                    UUID.fromString(rows.getString("machine_id")),
                    new Labels(
                        rows.getString("alias"),
                        SnapshotHistory.getLong(rows, "group_id"),
                        rows.getString("notes")));
            }
            return result;
        }
    }

    public static Labels setLabels(Connection connection, UUID machineId, String alias, Long groupId, String notes,
        UUID actor, long now) throws SQLException {
        String cleanAlias = cleanText(alias, 96, false);
        // 批量追加和单机编辑共用换行约定，备注之外的文本仍禁止所有控制字符。
        String cleanNotes = cleanText(notes == null ? null : notes.replace("\r\n", "\n"), 280, false, true);
        MonitorDatabase.transaction(connection, () -> {
            requireMachineExists(connection, machineId.toString());
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO machine_labels(machine_id,alias,group_id,notes,updated_by,updated_at) VALUES(?,?,?,?,?,?)"
                    + " ON CONFLICT(machine_id) DO UPDATE SET alias=excluded.alias,group_id=excluded.group_id,"
                    + " notes=excluded.notes,updated_by=excluded.updated_by,updated_at=excluded.updated_at"
                    + " WHERE alias IS NOT excluded.alias OR group_id IS NOT excluded.group_id OR notes IS NOT excluded.notes")) {
                sql.setString(1, machineId.toString());
                sql.setString(2, cleanAlias);
                SnapshotHistory.setLong(sql, 3, groupId);
                sql.setString(4, cleanNotes);
                sql.setString(5, actor.toString());
                sql.setLong(6, now);
                if (sql.executeUpdate() != 0) audit(connection, actor, now, "set_labels", machineId.toString());
            }
        });
        return new Labels(cleanAlias, groupId, cleanNotes);
    }

    public static Set<UUID> favorites(Connection connection, UUID playerId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT machine_id FROM favorites WHERE player_id=?" + CURRENT + " ORDER BY machine_id")) {
            sql.setString(1, playerId.toString());
            try (ResultSet rows = sql.executeQuery()) {
                Set<UUID> result = new LinkedHashSet<>();
                while (rows.next()) result.add(UUID.fromString(rows.getString(1)));
                return result;
            }
        }
    }

    public static boolean setFavorite(Connection connection, UUID playerId, UUID machineId, boolean enabled)
        throws SQLException {
        if (enabled) requireMachineExists(connection, machineId.toString());
        String text = enabled ? "INSERT INTO favorites(player_id,machine_id) VALUES(?,?) ON CONFLICT DO NOTHING"
            : "DELETE FROM favorites WHERE player_id=? AND machine_id=?";
        try (PreparedStatement sql = connection.prepareStatement(text)) {
            sql.setString(1, playerId.toString());
            sql.setString(2, machineId.toString());
            return sql.executeUpdate() != 0;
        }
    }

    public static List<Silence> silences(Connection connection, long now) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT * FROM silences WHERE until_at>?" + CURRENT + " ORDER BY until_at,id")) {
            sql.setLong(1, now);
            try (ResultSet rows = sql.executeQuery()) {
                List<Silence> result = new ArrayList<>();
                while (rows.next()) result.add(new Silence(rows));
                return result;
            }
        }
    }

    public static Silence setSilence(Connection connection, UUID machineId, FaultObservation.Kind kind, long until,
        UUID actor, long now) throws SQLException {
        if (until <= now || until - now > 365 * SnapshotHistory.DAY) {
            throw new IllegalArgumentException("静音到期必须在未来 365 天内");
        }
        Silence[] result = new Silence[1];
        MonitorDatabase.transaction(connection, () -> {
            if (machineId != null) requireMachineExists(connection, machineId.toString());
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO silences(machine_id,kind,until_at,actor,created_at) VALUES(?,?,?,?,?) RETURNING *")) {
                sql.setString(1, machineId == null ? null : machineId.toString());
                sql.setString(2, kind == null ? null : kind.name());
                sql.setLong(3, until);
                sql.setString(4, actor.toString());
                sql.setLong(5, now);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法登记静音规则");
                    result[0] = new Silence(row);
                }
            }
            String scope = machineId == null ? "全服" : "机器 " + machineId;
            String type = kind == null ? "全部故障" : kind.name();
            audit(connection, actor, now, "set_silence", scope + " / " + type + " / 至 " + java.time.Instant.ofEpochMilli(until));
        });
        return result[0];
    }

    public static boolean deleteSilence(Connection connection, long id, UUID actor, long now) throws SQLException {
        return deleteAndAudit(connection, "DELETE FROM silences WHERE id=? RETURNING"
            + " COALESCE('机器 ' || machine_id,'全服') || ' / ' || COALESCE(kind,'全部故障')", id, actor, now,
            "delete_silence");
    }

    public static boolean isSilenced(Connection connection, UUID machineId, FaultObservation.Kind kind, long now)
        throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT 1 FROM silences WHERE until_at>? AND (machine_id IS NULL OR machine_id=?)"
                + " AND (kind IS NULL OR kind=?) LIMIT 1")) {
            sql.setLong(1, now);
            sql.setString(2, machineId.toString());
            sql.setString(3, kind.name());
            try (ResultSet row = sql.executeQuery()) {
                return row.next();
            }
        }
    }

    /** 一次读取当前有效的静音范围，返回本页命中的故障编号。空机器或空类型分别匹配所有机器或所有类型。 */
    public static Set<Long> silencedFaults(Connection connection, List<Fault> faults, long now) throws SQLException {
        if (faults.isEmpty()) return Collections.emptySet();
        if (faults.size() == 1) {
            Fault fault = faults.get(0);
            for (FaultObservation.Kind kind : FaultObservation.Kind.values()) {
                if (kind.name().equals(fault.kind) && isSilenced(connection, fault.machineId, kind, now)) {
                    return Collections.singleton(fault.id);
                }
            }
            return Collections.emptySet();
        }
        Map<String, Set<String>> rules = new LinkedHashMap<>();
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT machine_id,kind FROM silences WHERE until_at>?")) {
            sql.setLong(1, now);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    rules.computeIfAbsent(rows.getString(1), id -> new HashSet<>()).add(rows.getString(2));
                }
            }
        }
        if (rules.isEmpty()) return Collections.emptySet();
        Set<String> known = new HashSet<>();
        for (FaultObservation.Kind kind : FaultObservation.Kind.values()) known.add(kind.name());
        Set<Long> result = new HashSet<>();
        Set<String> global = rules.get(null);
        for (Fault fault : faults) {
            // 旧版未知类型和单条故障详情保持一致，不推断静音状态。
            if (!known.contains(fault.kind)) continue;
            Set<String> local = rules.get(fault.machineId.toString());
            if (global != null && (global.contains(null) || global.contains(fault.kind))
                || local != null && (local.contains(null) || local.contains(fault.kind))) result.add(fault.id);
        }
        return result;
    }

    public static List<GlobalHiddenModel> globalHiddenModels(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement();
            ResultSet rows = sql.executeQuery(
                "SELECT model_key,display_name,created_at FROM global_hidden_models ORDER BY display_name,model_key")) {
            List<GlobalHiddenModel> result = new ArrayList<>();
            while (rows.next()) {
                result.add(new GlobalHiddenModel(rows.getString(1), rows.getString(2), rows.getLong(3)));
            }
            return result;
        }
    }

    public static GlobalHiddenModel addGlobalHiddenModel(Connection connection, String modelKey, String displayName,
        UUID actor, String actorName, long now) throws SQLException {
        String key = cleanModelKey(modelKey);
        String label = cleanText(displayName, 128, false);
        GlobalHiddenModel[] saved = new GlobalHiddenModel[1];
        MonitorDatabase.transaction(connection, () -> {
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO global_hidden_models(model_key,display_name,created_by,created_at) VALUES(?,?,?,?)"
                    + " ON CONFLICT(model_key) DO UPDATE SET display_name=COALESCE(excluded.display_name,display_name)"
                    + " RETURNING model_key,display_name,created_at")) {
                sql.setString(1, key);
                sql.setString(2, label);
                sql.setString(3, actor.toString());
                sql.setLong(4, now);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法保存全局隐藏机器类型");
                    saved[0] = new GlobalHiddenModel(row.getString(1), row.getString(2), row.getLong(3));
                }
            }
            String auditLabel = saved[0].displayName == null ? key : saved[0].displayName + " (" + key + ")";
            ActivityLog.record(connection, actor, actorName, now, "admin", "hide_global_model", auditLabel, "done");
        });
        return saved[0];
    }

    public static boolean removeGlobalHiddenModel(Connection connection, String modelKey, UUID actor, String actorName,
        long now) throws SQLException {
        String key = cleanModelKey(modelKey);
        return MonitorDatabase.transact(connection, () -> {
            String label;
            try (PreparedStatement sql = connection.prepareStatement(
                "DELETE FROM global_hidden_models WHERE model_key=? RETURNING COALESCE(display_name,model_key)")) {
                sql.setString(1, key);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    label = row.getString(1);
                }
            }
            ActivityLog.record(connection, actor, actorName, now, "admin", "unhide_global_model", label, "done");
            return true;
        });
    }

    public static List<UserHiddenMachine> userHiddenMachines(Connection connection, UUID accountId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT id,scope,target_key,label,created_at FROM user_hidden_machines WHERE account_id=?" + CURRENT_TARGET
                + " ORDER BY created_at DESC,id DESC LIMIT 500")) {
            sql.setString(1, accountId.toString());
            try (ResultSet rows = sql.executeQuery()) {
                List<UserHiddenMachine> result = new ArrayList<>();
                while (rows.next()) result.add(new UserHiddenMachine(rows));
                return result;
            }
        }
    }

    public static UserHiddenMachine addUserHiddenMachine(Connection connection, UUID accountId, String actorName,
        String scope, String targetKey, String label, long now) throws SQLException {
        String cleanScope = cleanScope(scope);
        String cleanKey = "MACHINE".equals(cleanScope) ? cleanMachineKey(targetKey) : cleanModelKey(targetKey);
        String cleanLabel = cleanText(label, 128, false);
        UserHiddenMachine[] result = new UserHiddenMachine[1];
        MonitorDatabase.transaction(connection, () -> {
            if ("MACHINE".equals(cleanScope)) requireMachineExists(connection, cleanKey);
            if (!userHiddenExists(connection, accountId, cleanScope, cleanKey)
                && countRows(connection, "SELECT COUNT(*) FROM user_hidden_machines WHERE account_id=?" + CURRENT_TARGET,
                    accountId.toString()) >= 500) {
                throw new IllegalArgumentException("个人隐藏记录最多保存 500 条");
            }
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO user_hidden_machines(account_id,scope,target_key,label,created_at) VALUES(?,?,?,?,?)"
                    + " ON CONFLICT(account_id,scope,target_key) DO UPDATE SET label=COALESCE(excluded.label,label)"
                    + " RETURNING id,scope,target_key,label,created_at")) {
                sql.setString(1, accountId.toString());
                sql.setString(2, cleanScope);
                sql.setString(3, cleanKey);
                sql.setString(4, cleanLabel);
                sql.setLong(5, now);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法保存个人隐藏设置");
                    result[0] = new UserHiddenMachine(row);
                }
            }
            ActivityLog.record(connection, accountId, actorName, now, "personal", "hide_machine",
                result[0].label == null ? cleanKey : result[0].label, "done");
        });
        return result[0];
    }

    public static boolean removeUserHiddenMachine(Connection connection, UUID accountId, String actorName, long id,
        long now) throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            String label;
            try (PreparedStatement sql = connection.prepareStatement(
                "DELETE FROM user_hidden_machines WHERE id=? AND account_id=?"
                    + " RETURNING COALESCE(label,target_key)")) {
                sql.setLong(1, id);
                sql.setString(2, accountId.toString());
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    label = row.getString(1);
                }
            }
            ActivityLog.record(connection, accountId, actorName, now, "personal", "unhide_machine", label, "done");
            return true;
        });
    }

    private static final int MAX_RULE_TARGETS = 100;

    private static final String RULE_QUERY = "SELECT r.*,a.username AS creator_name,a.player_id AS creator_player"
        + " FROM alert_rules r LEFT JOIN web_accounts a ON a.id=r.created_by";

    /** 从同一快照读取规则及其目标，包含个人规则和创建者的游戏身份。 */
    public static List<AlertRule> alertRules(Connection connection) throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            List<AlertRuleRow> rowsList = new ArrayList<>();
            try (Statement sql = connection.createStatement();
                ResultSet rows = sql.executeQuery(RULE_QUERY + " ORDER BY r.enabled DESC,r.id DESC LIMIT 500")) {
                while (rows.next()) rowsList.add(new AlertRuleRow(rows));
            }
            if (rowsList.isEmpty()) return Collections.emptyList();
            Map<Long, List<AlertRuleTarget>> targetMap = loadAlertRuleTargets(connection);
            List<AlertRule> result = new ArrayList<>(rowsList.size());
            for (AlertRuleRow row : rowsList) result.add(new AlertRule(row, targetMap.get(row.id)));
            return result;
        });
    }

    /** 按编号读取规则及创建者，调用者负责检查访问权限。 */
    public static AlertRule alertRule(Connection connection, long id) throws SQLException {
        AlertRuleRow rowData;
        try (PreparedStatement sql = connection.prepareStatement(RULE_QUERY + " WHERE r.id=?")) {
            sql.setLong(1, id);
            try (ResultSet row = sql.executeQuery()) {
                if (!row.next()) return null;
                rowData = new AlertRuleRow(row);
            }
        }
        return new AlertRule(rowData, loadAlertRuleTargets(connection, id));
    }

    /** 使用旧版的双渠道开关创建持续故障规则。 */
    public static AlertRule createAlertRule(Connection connection, String name, String scope, String targetKey,
        String targetLabel, String ruleType, int graceSeconds, Long threshold, boolean enabled, boolean notifyQq,
        UUID actor, long now) throws SQLException {
        return createAlertRule(connection, name, scope,
            Collections.singletonList(new AlertRuleTarget(targetKey, targetLabel)),
            ruleType, graceSeconds, threshold, enabled, notifyQq, actor, now);
    }

    /** 使用旧版的双渠道开关创建持续故障规则。 */
    public static AlertRule createAlertRule(Connection connection, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int graceSeconds, Long threshold, boolean enabled,
        boolean notifyQq, UUID actor, long now) throws SQLException {
        return createAlertRule(connection, name, scope, targets, ruleType, graceSeconds, threshold, enabled,
            AlertDelivery.legacy(notifyQq), actor, now);
    }

    /** 创建常规规则。创建者身份随规则保存，后续编辑不会改变创建者。 */
    public static AlertRule createAlertRule(Connection connection, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int graceSeconds, Long threshold, boolean enabled,
        AlertDelivery delivery, UUID actor, long now) throws SQLException {
        return createAlertRule(connection, name, scope, targets, ruleType, graceSeconds, threshold, enabled,
            delivery, false, false, actor, now);
    }

    /** 创建或复用尚未生效的同款单机快捷提醒。 */
    public static AlertRule createQuickAlertRule(Connection connection, String name, AlertRuleTarget target,
        String ruleType, Long threshold, boolean notifyQq, boolean armedAtCreation, UUID actor, long now)
        throws SQLException {
        String type = cleanRuleType(ruleType);
        String targetKey = cleanMachineKey(target.targetKey);
        int grace = "MACHINE_REMOVED".equals(type) ? 0 : 15;
        validateRuleParams(type, grace, threshold);
        if (!"LOW_ENERGY_DRAW".equals(type) && threshold != null) {
            throw new IllegalArgumentException("仅耗能过低条件使用耗能下限阈值");
        }
        return MonitorDatabase.transact(connection, () -> {
            try (PreparedStatement query = connection.prepareStatement(
                "SELECT id FROM alert_rules WHERE quick=1 AND enabled=1 AND created_by=? AND scope='MACHINE'"
                    + " AND target_key=? AND rule_type=? AND threshold IS ? AND grace_seconds=?"
                    + " AND notify_qq=? AND notify_game=1 AND category='NOTICE' AND one_shot=1"
                    + " AND recipient_scope='SELF' AND qq_mode='PREFER_PRIVATE'"
                    + " AND (SELECT count(*) FROM alert_rule_targets t WHERE t.rule_id=alert_rules.id)=1"
                    + " ORDER BY id DESC LIMIT 1")) {
                query.setString(1, actor.toString());
                query.setString(2, targetKey);
                query.setString(3, type);
                SnapshotHistory.setLong(query, 4, threshold);
                query.setInt(5, grace);
                query.setBoolean(6, notifyQq);
                Long id;
                try (ResultSet row = query.executeQuery()) {
                    id = row.next() ? row.getLong(1) : null;
                }
                if (id != null) return alertRule(connection, id);
            }
            AlertDelivery delivery = new AlertDelivery(notifyQq, true, "SELF", "PREFER_PRIVATE", "NOTICE", true);
            return createAlertRule(connection, name, "MACHINE", Collections.singletonList(target), type, grace,
                threshold, true, delivery, true, "STOPPED_RUNNING".equals(type) && armedAtCreation, actor, now);
        });
    }

    private static AlertRule createAlertRule(Connection connection, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int graceSeconds, Long threshold, boolean enabled,
        AlertDelivery delivery, boolean quick, boolean armedAtCreation, UUID actor, long now) throws SQLException {
        String cleanName = cleanText(name, 80, true);
        String cleanScope = cleanScope(scope);
        List<AlertRuleTarget> cleanTargets = cleanAlertTargets(cleanScope, targets);
        String cleanType = cleanRuleType(ruleType);
        int effectiveGrace = "MACHINE_REMOVED".equals(cleanType) ? 0 : graceSeconds;
        validateRuleParams(cleanType, effectiveGrace, threshold);
        return MonitorDatabase.transact(connection, () -> {
            if ("MACHINE".equals(cleanScope)) {
                for (AlertRuleTarget target : cleanTargets) requireMachineExists(connection, target.targetKey);
            }
            if (countRows(connection, "SELECT COUNT(*) FROM alert_rules", null) >= 500) {
                throw new IllegalArgumentException("通知规则最多创建 500 条");
            }
            long id;
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO alert_rules(name,scope,target_key,target_label,rule_type,grace_seconds,threshold,"
                    + "enabled,notify_qq,notify_game,recipient_scope,qq_mode,category,one_shot,"
                    + "created_by,updated_by,updated_at,quick,armed_at_creation,trigger_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id")) {
                writeAlertRule(sql, cleanName, cleanScope, cleanTargets, cleanType, effectiveGrace, threshold, enabled,
                    delivery);
                sql.setString(15, actor.toString());
                sql.setString(16, actor.toString());
                sql.setLong(17, now);
                sql.setBoolean(18, quick);
                sql.setBoolean(19, armedAtCreation);
                sql.setLong(20, now);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) throw new SQLException("无法创建通知规则");
                    id = row.getLong(1);
                }
            }
            replaceAlertRuleTargets(connection, id, cleanTargets);
            auditAlertRule(connection, delivery.recipientScope, actor, now, "create_alert_rule", cleanName);
            return alertRule(connection, id);
        });
    }

    /** 通过旧版参数更新持续故障规则。 */
    public static AlertRule updateAlertRule(Connection connection, long id, String name, String scope, String targetKey,
        String targetLabel, String ruleType, int graceSeconds, Long threshold, boolean enabled, boolean notifyQq,
        UUID actor, long now) throws SQLException {
        return updateAlertRule(connection, id, name, scope,
            Collections.singletonList(new AlertRuleTarget(targetKey, targetLabel)),
            ruleType, graceSeconds, threshold, enabled, notifyQq, actor, now);
    }

    /** 通过旧版参数更新持续故障规则。 */
    public static AlertRule updateAlertRule(Connection connection, long id, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int graceSeconds, Long threshold, boolean enabled,
        boolean notifyQq, UUID actor, long now) throws SQLException {
        return updateAlertRule(connection, id, name, scope, targets, ruleType, graceSeconds, threshold, enabled,
            AlertDelivery.legacy(notifyQq), actor, now);
    }

    /** 更新规则内容，保留创建者和仍匹配原快捷目标时的停止运行基线。 */
    public static AlertRule updateAlertRule(Connection connection, long id, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int graceSeconds, Long threshold, boolean enabled,
        AlertDelivery delivery, UUID actor, long now) throws SQLException {
        String cleanName = cleanText(name, 80, true);
        String cleanScope = cleanScope(scope);
        List<AlertRuleTarget> cleanTargets = cleanAlertTargets(cleanScope, targets);
        String cleanType = cleanRuleType(ruleType);
        int effectiveGrace = "MACHINE_REMOVED".equals(cleanType) ? 0 : graceSeconds;
        validateRuleParams(cleanType, effectiveGrace, threshold);
        return MonitorDatabase.transact(connection, () -> {
            AlertRule existing = alertRule(connection, id);
            if (existing == null) return null;
            if ("MACHINE".equals(cleanScope)) {
                Set<String> alreadyBound = "MACHINE".equals(existing.scope) ? existing.targetKeys : Collections.emptySet();
                for (AlertRuleTarget target : cleanTargets) {
                    if (!alreadyBound.contains(target.targetKey)) requireMachineExists(connection, target.targetKey);
                }
            }
            boolean sameTargets = cleanScope.equals(existing.scope) && cleanTargets.size() == existing.targetKeys.size()
                && cleanTargets.stream().allMatch(target -> existing.hasTargetKey(target.targetKey));
            boolean sameCondition = sameTargets && cleanType.equals(existing.ruleType);
            boolean keepQuick = existing.quick && sameCondition;
            boolean triggerChanged = !sameCondition || enabled != existing.enabled || effectiveGrace != existing.graceSeconds
                || ("LOW_ENERGY_DRAW".equals(cleanType) && !Objects.equals(threshold, existing.threshold));
            try (PreparedStatement sql = connection.prepareStatement(
                "UPDATE alert_rules SET name=?,scope=?,target_key=?,target_label=?,rule_type=?,grace_seconds=?,"
                    + "threshold=?,enabled=?,notify_qq=?,notify_game=?,recipient_scope=?,qq_mode=?,category=?,"
                    + "one_shot=?,updated_by=?,updated_at=?,quick=?,armed_at_creation=?,trigger_at=? WHERE id=?")) {
                writeAlertRule(sql, cleanName, cleanScope, cleanTargets, cleanType, effectiveGrace, threshold, enabled,
                    delivery);
                sql.setString(15, actor.toString());
                sql.setLong(16, now);
                sql.setBoolean(17, keepQuick);
                sql.setBoolean(18, keepQuick && enabled == existing.enabled && existing.armedAtCreation);
                sql.setLong(19, triggerChanged ? now : existing.triggerAt);
                sql.setLong(20, id);
                if (sql.executeUpdate() != 1) return null;
            }
            replaceAlertRuleTargets(connection, id, cleanTargets);
            auditAlertRule(connection, delivery.recipientScope, actor, now, "update_alert_rule", cleanName);
            return alertRule(connection, id);
        });
    }

    private static void writeAlertRule(PreparedStatement sql, String name, String scope,
        List<AlertRuleTarget> targets, String ruleType, int grace, Long threshold, boolean enabled,
        AlertDelivery delivery) throws SQLException {
        sql.setString(1, name);
        sql.setString(2, scope);
        sql.setString(3, targets.get(0).targetKey);
        sql.setString(4, summarizeTargets(targets));
        sql.setString(5, ruleType);
        sql.setInt(6, grace);
        SnapshotHistory.setLong(sql, 7, "LOW_ENERGY_DRAW".equals(ruleType) ? threshold : null);
        sql.setBoolean(8, enabled);
        sql.setBoolean(9, delivery.notifyQq);
        sql.setBoolean(10, delivery.notifyGame);
        sql.setString(11, delivery.recipientScope);
        sql.setString(12, delivery.qqMode);
        sql.setString(13, delivery.category);
        sql.setBoolean(14, delivery.oneShot);
    }

    /** 删除规则与目标，并按接收范围写入可见的操作日志。 */
    public static boolean deleteAlertRule(Connection connection, long id, UUID actor, long now) throws SQLException {
        return removeAlertRule(connection, id, actor, now, false);
    }

    /** 在发送任务的同一事务中消耗一次性规则，调用者负责处理未删除的情况。 */
    public static boolean consumeAlertRule(Connection connection, AlertRule rule, long now) throws SQLException {
        return removeAlertRule(connection, rule.id, rule.creatorAccountId, now, true);
    }

    /** 记录快捷停止运行提醒已观察到运行，重启后仍可捕捉随后的停机。 */
    public static boolean armQuickAlertRule(Connection connection, long id) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "UPDATE alert_rules SET armed_at_creation=1 WHERE id=? AND quick=1 AND armed_at_creation=0")) {
            sql.setLong(1, id);
            return sql.executeUpdate() == 1;
        }
    }

    private static boolean removeAlertRule(Connection connection, long id, UUID actor, long now, boolean consumed)
        throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            String name;
            String recipientScope;
            try (PreparedStatement sql = connection.prepareStatement(
                "DELETE FROM alert_rules WHERE id=?" + (consumed ? " AND enabled=1 AND one_shot=1" : "")
                    + " RETURNING name,recipient_scope")) {
                sql.setLong(1, id);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    name = row.getString(1);
                    recipientScope = row.getString(2);
                }
            }
            auditAlertRule(connection, recipientScope, actor, now,
                consumed ? "consume_alert_rule" : "delete_alert_rule", name);
            return true;
        });
    }

    private static void auditAlertRule(Connection connection, String recipientScope, UUID actor, long now,
        String action, String name) throws SQLException {
        ActivityLog.record(connection, actor, null, now, "SELF".equals(recipientScope) ? "personal" : "shared",
            action, name, "done");
    }

    private static List<AlertRuleTarget> cleanAlertTargets(String scope, List<AlertRuleTarget> rawTargets) {
        if (rawTargets == null || rawTargets.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个监控目标");
        }
        Map<String, AlertRuleTarget> deduped = new LinkedHashMap<>();
        for (AlertRuleTarget item : rawTargets) {
            if (item == null) continue;
            String key = "MACHINE".equals(scope) ? cleanMachineKey(item.targetKey) : cleanModelKey(item.targetKey);
            String label = cleanText(item.targetLabel, 128, false);
            if (!deduped.containsKey(key)) {
                if (deduped.size() >= MAX_RULE_TARGETS) {
                    throw new IllegalArgumentException("单条规则最多选择 " + MAX_RULE_TARGETS + " 个目标");
                }
                deduped.put(key, new AlertRuleTarget(key, label));
            }
        }
        if (deduped.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个监控目标");
        }
        return Collections.unmodifiableList(new ArrayList<>(deduped.values()));
    }

    static String summarizeTargets(List<AlertRuleTarget> targets) {
        if (targets.isEmpty()) return null;
        AlertRuleTarget first = targets.get(0);
        String base = first.targetLabel != null && !first.targetLabel.isEmpty() ? first.targetLabel : first.targetKey;
        if (targets.size() == 1) return first.targetLabel;
        String summary = base + " 等 " + targets.size() + " 项";
        return summary.length() <= 128 ? summary : summary.substring(0, 128);
    }

    private static Map<Long, List<AlertRuleTarget>> loadAlertRuleTargets(Connection connection) throws SQLException {
        Map<Long, List<AlertRuleTarget>> result = new LinkedHashMap<>();
        try (Statement sql = connection.createStatement();
            ResultSet rows = sql.executeQuery(
                "SELECT rule_id,target_key,target_label FROM alert_rule_targets ORDER BY rule_id,rowid")) {
            while (rows.next()) {
                long ruleId = rows.getLong(1);
                result.computeIfAbsent(ruleId, ignored -> new ArrayList<>())
                    .add(new AlertRuleTarget(rows.getString(2), rows.getString(3)));
            }
        }
        return result;
    }

    private static List<AlertRuleTarget> loadAlertRuleTargets(Connection connection, long ruleId) throws SQLException {
        List<AlertRuleTarget> result = new ArrayList<>();
        try (PreparedStatement sql = connection.prepareStatement(
            "SELECT target_key,target_label FROM alert_rule_targets WHERE rule_id=? ORDER BY rowid")) {
            sql.setLong(1, ruleId);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(new AlertRuleTarget(rows.getString(1), rows.getString(2)));
            }
        }
        return result;
    }

    private static void replaceAlertRuleTargets(Connection connection, long ruleId, List<AlertRuleTarget> targets)
        throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM alert_rule_targets WHERE rule_id=?")) {
            delete.setLong(1, ruleId);
            delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO alert_rule_targets(rule_id,target_key,target_label) VALUES(?,?,?)")) {
            for (AlertRuleTarget target : targets) {
                insert.setLong(1, ruleId);
                insert.setString(2, target.targetKey);
                insert.setString(3, target.targetLabel);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static String cleanScope(String scope) {
        String value = scope == null ? "" : scope.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"MACHINE".equals(value) && !"MODEL".equals(value)) {
            throw new IllegalArgumentException("作用范围必须是 MACHINE 或 MODEL");
        }
        return value;
    }

    private static String cleanMachineKey(String key) {
        String value = key == null ? "" : key.trim();
        if (value.length() != 36) throw new IllegalArgumentException("机器标识无效");
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("机器标识无效");
        }
    }

    private static void requireMachineExists(Connection connection, String machineId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT 1 FROM machines WHERE machine_id=?" + CURRENT)) {
            query.setString(1, machineId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("目标机器不存在或已被清理");
            }
        }
    }

    private static boolean userHiddenExists(Connection connection, UUID accountId, String scope, String key)
        throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT 1 FROM user_hidden_machines WHERE account_id=? AND scope=? AND target_key=? LIMIT 1")) {
            query.setString(1, accountId.toString());
            query.setString(2, scope);
            query.setString(3, key);
            try (ResultSet row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    private static int countRows(Connection connection, String sql, String param) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            if (param != null) query.setString(1, param);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? row.getInt(1) : 0;
            }
        }
    }

    private static String cleanModelKey(String key) {
        String value = key == null ? "" : key.trim();
        if (!value.matches("meta:(?:0|[1-9][0-9]{0,6})|class:[A-Za-z0-9_.$]{1,180}")) {
            throw new IllegalArgumentException("机器型号标识无效");
        }
        return value;
    }

    private static String cleanRuleType(String type) {
        String value = type == null ? "" : type.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"STOPPED_RUNNING".equals(value) && !"CHUNK_UNLOADED".equals(value) && !"PROLONGED_IDLE".equals(value)
            && !"LOW_ENERGY_DRAW".equals(value) && !"MACHINE_REMOVED".equals(value)) {
            throw new IllegalArgumentException("不支持的通知规则触发条件");
        }
        return value;
    }

    private static void validateRuleParams(String ruleType, int graceSeconds, Long threshold) {
        if (graceSeconds < 0 || graceSeconds > 86400) {
            throw new IllegalArgumentException("持续时间必须在 0 到 86400 秒之间");
        }
        if ("LOW_ENERGY_DRAW".equals(ruleType) && (threshold == null || threshold < 1 || threshold > 1_000_000_000L)) {
            throw new IllegalArgumentException("耗能过低条件需要有效的正整数耗能阈值");
        }
    }

    public static void audit(Connection connection, UUID actor, long now, String action, String target)
        throws SQLException {
        ActivityLog.record(connection, actor, null, now, "shared", cleanText(action, 64, true),
            cleanText(target, 256, true), "done");
    }

    private static boolean deleteAndAudit(Connection connection, String text, long id, UUID actor, long now,
        String action) throws SQLException {
        return MonitorDatabase.transact(connection, () -> {
            String target;
            try (PreparedStatement sql = connection.prepareStatement(text)) {
                sql.setLong(1, id);
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    target = row.getString(1);
                }
            }
            audit(connection, actor, now, action, target);
            return true;
        });
    }

    private static void validateRange(long from, long to) {
        if (from < 0 || to <= from || to > 253_402_300_800_000L) {
            throw new IllegalArgumentException("无效的 UTC 时间区间");
        }
    }

    private static void validatePage(int limit, Long beforeAt, Long beforeId) {
        if (limit < 1 || limit > MAX_ROWS) throw new IllegalArgumentException("每页必须为 1 到 200 条");
        if ((beforeAt == null) != (beforeId == null) || (beforeAt != null && (beforeAt < 0 || beforeId < 1))) {
            throw new IllegalArgumentException("无效的分页游标");
        }
    }

    private static String cursorClause(String time, String id, Long at) {
        return at == null ? "" : " AND (" + time + "<? OR (" + time + "=? AND " + id + "<?))";
    }

    private static int setCursor(PreparedStatement sql, int offset, Long at, Long id) throws SQLException {
        if (at != null) {
            sql.setLong(offset++, at);
            sql.setLong(offset++, at);
            sql.setLong(offset++, id);
        }
        return offset;
    }

    private static String cursor(long at, long id) {
        return at + ":" + id;
    }

    private static String cleanText(String input, int limit, boolean required) {
        return cleanText(input, limit, required, false);
    }

    private static String cleanText(String input, int limit, boolean required, boolean multiline) {
        String text = input == null ? "" : input.trim();
        if (text.isEmpty() && !required) return null;
        if (text.isEmpty() || text.codePointCount(0, text.length()) > limit
            || text.codePoints().anyMatch(c -> Character.isISOControl(c) && !(multiline && c == '\n'))) {
            throw new IllegalArgumentException("文本必须为 1 到 " + limit + " 个可显示字符");
        }
        return text;
    }

    public static final class Page<T> {

        public final List<T> items;
        public final String nextCursor;

        Page(List<T> items, String nextCursor) {
            this.items = items;
            this.nextCursor = nextCursor;
        }
    }

    private static Integer getInteger(ResultSet row, String column) throws SQLException {
        int result = row.getInt(column);
        return row.wasNull() ? null : result;
    }

    public static final class Fault {

        public final long id;
        public final UUID machineId;
        public final UUID originalMachineId;
        public final String kind;
        public final String gtReason;
        public final long startedAt;
        public final boolean baseline;
        public final Long endedAt;
        public final String endChange;
        public final String acknowledgedBy;
        public final Long acknowledgedAt;
        public final Integer dimension;
        public final Integer x;
        public final Integer y;
        public final Integer z;
        public final String name;
        public final transient Integer metaId;
        public final Long groupId;
        public final String groupName;

        private Fault(ResultSet row) throws SQLException {
            id = row.getLong("id");
            String current = row.getString("current_id");
            String stored = row.getString("machine_id");
            String origin = row.getString("original_id");
            machineId = UUID.fromString(current == null ? stored : current);
            UUID original = UUID.fromString(origin == null ? stored : origin);
            originalMachineId = machineId.equals(original) ? null : original;
            kind = row.getString("kind");
            gtReason = row.getString("gt_reason");
            startedAt = row.getLong("started_at");
            baseline = row.getBoolean("baseline");
            endedAt = SnapshotHistory.getLong(row, "ended_at");
            endChange = row.getString("end_change");
            acknowledgedBy = row.getString("acknowledged_by");
            acknowledgedAt = SnapshotHistory.getLong(row, "acknowledged_at");
            dimension = getInteger(row, "dimension");
            x = getInteger(row, "x");
            y = getInteger(row, "y");
            z = getInteger(row, "z");
            name = row.getString("name");
            metaId = getInteger(row, "meta_id");
            groupId = SnapshotHistory.getLong(row, "group_id");
            groupName = row.getString("group_name");
        }
    }

    public static final class History {

        public final List<StateEvent> events;
        public final List<Bucket> buckets;
        public final List<Gap> gaps;
        public final Coverage coverage;
        public final String nextCursor;

        private History(List<StateEvent> events, List<Bucket> buckets, List<Gap> gaps, Coverage coverage,
            String nextCursor) {
            this.events = events;
            this.buckets = buckets;
            this.gaps = gaps;
            this.coverage = coverage;
            this.nextCursor = nextCursor;
        }
    }

    public static final class StateEvent {

        public final long id;
        public final UUID originalMachineId;
        public final long observedAt;
        public final long runId;
        public final long sequence;
        public final long gameTick;
        public final String availability;
        public final String activity;
        public final Boolean enabled;
        public final Boolean formed;
        public final String energyKind;
        public final String recipeId;
        public final RecipeSnapshot recipe;
        public final Long groupId;
        public final String groupName;

        private StateEvent(ResultSet row, Map<String, RecipeSnapshot> templates) throws SQLException {
            id = row.getLong("id");
            originalMachineId = UUID.fromString(row.getString("machine_id"));
            observedAt = row.getLong("observed_at");
            runId = row.getLong("run_id");
            sequence = row.getLong("sequence");
            gameTick = row.getLong("game_tick");
            availability = row.getString("availability");
            activity = row.getString("activity");
            enabled = SnapshotHistory.getBoolean(row, "enabled");
            formed = SnapshotHistory.getBoolean(row, "formed");
            energyKind = row.getString("energy_kind");
            recipeId = row.getString("recipe_id");
            if (templates != null && !templates.containsKey(recipeId)) {
                templates.put(recipeId, SnapshotHistory.GSON.fromJson(row.getString("recipe_json"), RecipeSnapshot.class));
            }
            recipe = templates == null ? null : templates.get(recipeId);
            groupId = SnapshotHistory.getLong(row, "group_id");
            groupName = row.getString("group_name");
        }
    }

    public static final class Bucket {

        public final long startedAt;
        public final long bucketMs;
        public final long observedMs;
        public final long runningMs;
        public final long unknownMs;
        public final long unloadedMs;
        public final String energyPerTick;

        private Bucket(ResultSet row) throws SQLException {
            startedAt = row.getLong("started_at");
            bucketMs = row.getLong("bucket_ms");
            observedMs = row.getLong("observed_ms");
            runningMs = row.getLong("running_ms");
            unknownMs = row.getLong("unknown_ms");
            unloadedMs = row.getLong("unloaded_ms");
            long samples = row.getLong("energy_observed_ms");
            energyPerTick = samples == 0 ? null : BigDecimal.valueOf(row.getDouble("energy_weighted") / samples)
                .setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
        }
    }

    public static final class Gap {

        public final long from;
        public final long to;
        public final String reason;

        private Gap(long from, long to, String reason) {
            this.from = from;
            this.to = to;
            this.reason = reason;
        }
    }

    public static final class Coverage {

        public final long from;
        public final long to;
        public final Long actualFrom;
        public final Long actualTo;
        public final boolean gapsTruncated;
        public final boolean bucketsTruncated;
        public final boolean recipesTruncated;

        private Coverage(long from, long to, Long actualFrom, Long actualTo, boolean gapsTruncated,
            boolean bucketsTruncated, boolean recipesTruncated) {
            this.from = from;
            this.to = to;
            this.actualFrom = actualFrom;
            this.actualTo = actualTo;
            this.gapsTruncated = gapsTruncated;
            this.bucketsTruncated = bucketsTruncated;
            this.recipesTruncated = recipesTruncated;
        }
    }

    public static final class Statistics {

        public final long from;
        public final long to;
        public final List<Day> days;
        public final List<Rank> machineRanks;

        private Statistics(long from, long to, List<Day> days, List<Rank> machineRanks) {
            this.from = from;
            this.to = to;
            this.days = days;
            this.machineRanks = machineRanks;
        }
    }

    public static final class Day {

        public final long startedAt;
        public final long observedMs;
        public final long runningMs;
        public final long unknownMs;
        public final long unloadedMs;
        public final long faultCount;

        private Day(ResultSet row) throws SQLException {
            startedAt = row.getLong("started_at");
            observedMs = row.getLong("observed_ms");
            runningMs = row.getLong("running_ms");
            unknownMs = row.getLong("unknown_ms");
            unloadedMs = row.getLong("unloaded_ms");
            faultCount = row.getLong("fault_count");
        }
    }

    public static final class Rank {

        public final UUID machineId;
        public final String name;
        public final transient String alias;
        public final transient String originalName;
        public final transient Integer displayMetaId;
        public final long observedMs;
        public final long runningMs;
        public final long faultCount;

        private Rank(ResultSet row) throws SQLException {
            machineId = UUID.fromString(row.getString("machine_id"));
            name = row.getString("name");
            alias = row.getString("alias");
            originalName = row.getString("original_name");
            displayMetaId = getInteger(row, "display_meta_id");
            observedMs = row.getLong("observed_ms");
            runningMs = row.getLong("running_ms");
            faultCount = row.getLong("fault_count");
        }
    }

    public static final class Labels {

        public final String alias;
        public final Long groupId;
        public final String notes;

        private Labels(String alias, Long groupId, String notes) {
            this.alias = alias;
            this.groupId = groupId;
            this.notes = notes;
        }
    }

    public static final class Group {

        public final long id;
        public final String name;

        private Group(long id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static final class Silence {

        public final long id;
        public final UUID machineId;
        public final String kind;
        public final long untilAt;
        public final String actor;
        public final long createdAt;

        private Silence(ResultSet row) throws SQLException {
            id = row.getLong("id");
            String machine = row.getString("machine_id");
            machineId = machine == null ? null : UUID.fromString(machine);
            kind = row.getString("kind");
            untilAt = row.getLong("until_at");
            actor = row.getString("actor");
            createdAt = row.getLong("created_at");
        }
    }

    public static final class GlobalHiddenModel {

        public final String modelKey;
        public final String displayName;
        public final long createdAt;

        private GlobalHiddenModel(String modelKey, String displayName, long createdAt) {
            this.modelKey = modelKey;
            this.displayName = displayName;
            this.createdAt = createdAt;
        }
    }

    public static final class UserHiddenMachine {

        public final long id;
        public final String scope;
        public final String targetKey;
        public final String label;
        public final long createdAt;

        private UserHiddenMachine(ResultSet row) throws SQLException {
            id = row.getLong("id");
            scope = row.getString("scope");
            targetKey = row.getString("target_key");
            label = row.getString("label");
            createdAt = row.getLong("created_at");
        }
    }

    public static final class AlertRuleTarget {

        public final String targetKey;
        public final String targetLabel;

        public AlertRuleTarget(String targetKey, String targetLabel) {
            this.targetKey = targetKey;
            this.targetLabel = targetLabel;
        }
    }

    /** 自定义规则的消息分发设定。 */
    public static final class AlertDelivery {
        public final boolean notifyQq;
        public final boolean notifyGame;
        public final String recipientScope;
        public final String qqMode;
        public final String category;
        public final boolean oneShot;

        /** 创建经约束校验的分发设定。 */
        public AlertDelivery(boolean notifyQq, boolean notifyGame, String recipientScope, String qqMode,
            String category, boolean oneShot) {
            if (!"SELF".equals(recipientScope) && !"ALL".equals(recipientScope)) {
                throw new IllegalArgumentException("接收范围必须为仅本人或所有人");
            }
            if (!"PREFER_PRIVATE".equals(qqMode) && !"PRIVATE_ONLY".equals(qqMode)
                && !("ALL".equals(recipientScope) && ("GROUP_ONLY".equals(qqMode) || "INHERIT".equals(qqMode)))) {
                throw new IllegalArgumentException("所选接收范围不支持此 QQ 发送方式");
            }
            if (!"NOTICE".equals(category) && !"FAULT".equals(category)) {
                throw new IllegalArgumentException("规则类别必须为通知或故障");
            }
            if ((oneShot || "NOTICE".equals(category)) && !notifyQq && !notifyGame) {
                throw new IllegalArgumentException("至少开启 QQ 通知或游戏内通知");
            }
            this.notifyQq = notifyQq;
            this.notifyGame = notifyGame;
            this.recipientScope = recipientScope;
            this.qqMode = qqMode;
            this.category = category;
            this.oneShot = oneShot;
        }

        /** 将旧版联动开关映射为原有全员故障推送行为。 */
        public static AlertDelivery legacy(boolean notifyQq) {
            return new AlertDelivery(notifyQq, notifyQq, "ALL", "INHERIT", "FAULT", false);
        }
    }

    private static final class AlertRuleRow {
        final long id;
        final String name;
        final String scope;
        final String targetKey;
        final String targetLabel;
        final String ruleType;
        final int graceSeconds;
        final Long threshold;
        final boolean enabled;
        final AlertDelivery delivery;
        final long updatedAt;
        final long triggerAt;
        final UUID creatorAccountId;
        final UUID creatorPlayerId;
        final String creatorName;
        final boolean quick;
        final boolean armedAtCreation;

        AlertRuleRow(ResultSet row) throws SQLException {
            id = row.getLong("id");
            name = row.getString("name");
            scope = row.getString("scope");
            targetKey = row.getString("target_key");
            targetLabel = row.getString("target_label");
            ruleType = row.getString("rule_type");
            graceSeconds = row.getInt("grace_seconds");
            threshold = SnapshotHistory.getLong(row, "threshold");
            enabled = row.getBoolean("enabled");
            delivery = new AlertDelivery(row.getBoolean("notify_qq"), row.getBoolean("notify_game"),
                row.getString("recipient_scope"), row.getString("qq_mode"), row.getString("category"),
                row.getBoolean("one_shot"));
            updatedAt = row.getLong("updated_at");
            triggerAt = row.getLong("trigger_at");
            creatorAccountId = UUID.fromString(row.getString("created_by"));
            String playerId = row.getString("creator_player");
            creatorPlayerId = playerId == null ? null : UUID.fromString(playerId);
            String username = row.getString("creator_name");
            creatorName = username == null ? "已删除账号" : username;
            quick = row.getBoolean("quick");
            armedAtCreation = row.getBoolean("armed_at_creation");
        }
    }

    /** 已保存规则及其用于评估与消息路由的创建者身份。 */
    public static final class AlertRule {
        public final long id;
        public final String name;
        public final String scope;
        public final String targetKey;
        public final String targetLabel;
        public final List<AlertRuleTarget> targets;
        public final String ruleType;
        public final int graceSeconds;
        public final Long threshold;
        public final boolean enabled;
        public final boolean notifyQq;
        public final boolean notifyGame;
        public final String recipientScope;
        public final String qqMode;
        public final String category;
        public final boolean oneShot;
        public final long updatedAt;
        /** 仅在启停或实际触发条件改变时推进的生效时间，单位为 UTC 毫秒。 */
        public final transient long triggerAt;
        public final String creatorName;
        public final transient UUID creatorAccountId;
        public final transient UUID creatorPlayerId;
        public final transient boolean quick;
        public final transient boolean armedAtCreation;
        private final transient Set<String> targetKeys;

        private AlertRule(AlertRuleRow row, List<AlertRuleTarget> targets) {
            this.id = row.id;
            this.name = row.name;
            this.scope = row.scope;
            this.targets = targets == null || targets.isEmpty()
                ? Collections.singletonList(new AlertRuleTarget(row.targetKey, row.targetLabel))
                : Collections.unmodifiableList(new ArrayList<>(targets));
            this.targetKey = this.targets.get(0).targetKey;
            this.targetLabel = row.targetLabel;
            this.ruleType = row.ruleType;
            this.graceSeconds = row.graceSeconds;
            this.threshold = row.threshold;
            this.enabled = row.enabled;
            this.notifyQq = row.delivery.notifyQq;
            this.notifyGame = row.delivery.notifyGame;
            this.recipientScope = row.delivery.recipientScope;
            this.qqMode = row.delivery.qqMode;
            this.category = row.delivery.category;
            this.oneShot = row.delivery.oneShot;
            this.updatedAt = row.updatedAt;
            this.triggerAt = row.triggerAt;
            this.creatorName = row.creatorName;
            this.creatorAccountId = row.creatorAccountId;
            this.creatorPlayerId = row.creatorPlayerId;
            this.quick = row.quick;
            this.armedAtCreation = row.armedAtCreation;
            Set<String> keys = new HashSet<>(this.targets.size() * 2);
            for (AlertRuleTarget item : this.targets) keys.add(item.targetKey);
            this.targetKeys = Collections.unmodifiableSet(keys);
        }

        /** 检查规则是否包含指定机器或型号标识。 */
        public boolean hasTargetKey(String key) {
            return key != null && targetKeys.contains(key);
        }
    }
}
