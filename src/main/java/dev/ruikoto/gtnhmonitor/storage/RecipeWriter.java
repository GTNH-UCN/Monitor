package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.storage.RecipeCodec.Point;
import dev.ruikoto.gtnhmonitor.storage.RecipeCodec.Tail;

/** 每个写事务独立维护本批触及的块，提交失败后不复用已修改的内存状态。 */
final class RecipeWriter {

    static final long WINDOW = 15 * SnapshotHistory.MINUTE;
    private static final String INSERT = "INSERT INTO recipe_blocks(id,machine_key,template_key,run_id,segment_id,"
        + "parallel,boundary,first_at,last_at,first_sequence,last_sequence,entries,payload)"
        + " VALUES(?,?,?,?,?,NULLIF(?,0),?,?,?,?,?,?,?)";
    private final Connection sql;
    private final Map<Long, Block> heads = new LinkedHashMap<>();
    private long nextId;
    private long lastSequence;
    private int corrupt;

    RecipeWriter(Connection sql) {
        this.sql = sql;
    }

    private void begin(long runId) throws SQLException {
        try (Statement read = sql.createStatement();
            ResultSet row = read.executeQuery("SELECT last_run,last_sequence,"
                + "coalesce((SELECT seq FROM sqlite_sequence WHERE name='recipe_blocks'),0) FROM recipe_stats")) {
            if (!row.next()) throw new SQLException("加工明细元数据缺失");
            lastSequence = row.getLong(1) == runId ? row.getLong(2) : -1;
            nextId = row.getLong(3) + 1;
        }
    }

    /** 单写线程在事务提交后发布。已有块仍与库中字节逐一比对，覆盖损坏、删除和字典编号复用。 */
    static final class Tails {
        private final Map<Long, Tail> cached = new LinkedHashMap<>();
        private int size;

        private void put(Long machine, Tail tail) {
            Tail replaced = cached.remove(machine);
            if (replaced != null) size -= replaced.bytes.length;
            if (tail.count == RecipeCodec.MAX_ENTRIES) return;
            cached.put(machine, tail);
            size += tail.bytes.length;
            while (size > 4 * 1024 * 1024 || cached.size() > 4096) {
                size -= cached.remove(cached.keySet().iterator().next()).bytes.length;
            }
        }

        void clear() {
            cached.clear();
            size = 0;
        }
    }

    void committed(Tails tails) {
        for (Map.Entry<Long, Block> entry : heads.entrySet()) tails.put(entry.getKey(), entry.getValue().tail);
    }

    int save(long runId, List<RecipeCommit> batch, long cutoff, Tails tails) throws SQLException {
        begin(runId);
        Map<String, Long> templates = new HashMap<>();
        Map<UUID, Long> machines = new HashMap<>();
        UUID world = null;
        int accepted = 0;
        try (PreparedStatement findMachine = sql.prepareStatement(
            "SELECT b.id,b.segment_id,b.template_key,b.parallel,b.boundary,b.entries,b.payload,b.first_at,b.last_at,m.id"
                + " FROM recipe_machines m LEFT JOIN recipe_blocks b ON b.machine_key=m.id AND b.run_id=?"
                + " WHERE m.machine_id=? AND m.world_id=? ORDER BY b.last_sequence DESC LIMIT 1");
            PreparedStatement addMachine = sql.prepareStatement(
                "INSERT INTO recipe_machines(machine_id,world_id) VALUES(?,?) RETURNING id");
            PreparedStatement findTemplate = sql.prepareStatement("SELECT id FROM recipe_templates WHERE recipe_id=?");
            PreparedStatement snapshot = sql.prepareStatement(
                "INSERT INTO recipe_snapshots(id,recipe_json) VALUES(?,?) ON CONFLICT(id) DO NOTHING");
            PreparedStatement addTemplate = sql.prepareStatement(
                "INSERT INTO recipe_templates(recipe_id,json_bytes)"
                    + " SELECT id,octet_length(recipe_json) FROM recipe_snapshots WHERE id=? RETURNING id");
            PreparedStatement update = sql.prepareStatement("UPDATE recipe_blocks SET last_at=?,last_sequence=?,"
                + "entries=?,payload=? WHERE id=?");
            PreparedStatement insert = sql.prepareStatement(INSERT)) {
            for (RecipeCommit event : batch) {
                // 同一个游戏线程按全局序号提交。此水位和加工块同事务落库，重试无需逐条唯一索引。
                if (event.sequence <= lastSequence) continue;
                lastSequence = event.sequence;
                if (event.startedAt < cutoff) continue;
                if (!event.worldId.equals(world)) {
                    world = event.worldId;
                    machines.clear();
                }
                Long machine = machines.get(event.machineId);
                if (machine == null) {
                    machine = machineKey(findMachine, addMachine, event, runId, tails);
                    machines.put(event.machineId, machine);
                }
                Long template = templates.get(event.recipe.recipeId);
                if (template == null) {
                    template = templateKey(findTemplate, snapshot, addTemplate, event);
                    templates.put(event.recipe.recipeId, template);
                }
                Block block = heads.get(machine);
                boolean continuous = block != null && block.template == template && block.boundary == event.boundary
                    && block.parallel == event.parallel && event.startedAt >= block.last().at;
                if (!continuous || block.entries() == RecipeCodec.MAX_ENTRIES || event.startedAt - block.firstAt >= WINDOW) {
                    if (block != null) block.flush(insert, update);
                    long id = nextId++;
                    block = new Block(id, machine, template, runId, continuous ? block.segment : id,
                        event.parallel, event.boundary);
                }
                block.add(new Point(event.startedAt, event.gameTick, event.sequence));
                heads.put(machine, block);
                accepted++;
            }
            for (Block block : heads.values()) block.flush(insert, update);
        }
        try (PreparedStatement mark = sql.prepareStatement(
            "UPDATE recipe_stats SET last_run=?,last_sequence=?,corrupt=corrupt+?")) {
            mark.setLong(1, runId);
            mark.setLong(2, lastSequence);
            mark.setInt(3, corrupt);
            mark.executeUpdate();
        }
        return accepted;
    }

    private long machineKey(PreparedStatement find, PreparedStatement add, RecipeCommit event, long runId, Tails tails)
        throws SQLException {
        String machine = event.machineId.toString();
        String world = event.worldId.toString();
        find.setLong(1, runId);
        find.setString(2, machine);
        find.setString(3, world);
        try (ResultSet rows = find.executeQuery()) {
            if (rows.next()) {
                long key = rows.getLong(10);
                long id = rows.getLong(1);
                if (!rows.wasNull() && !heads.containsKey(key)) loadHead(rows, key, runId, id, tails.cached.get(key));
                return key;
            }
        }
        add.setString(1, machine);
        add.setString(2, world);
        return dictId(add);
    }

    private static long templateKey(PreparedStatement find, PreparedStatement snapshot, PreparedStatement add,
        RecipeCommit event) throws SQLException {
        String id = event.recipe.recipeId;
        find.setString(1, id);
        try (ResultSet rows = find.executeQuery()) {
            if (rows.next()) return rows.getLong(1);
        }
        snapshot.setString(1, id);
        snapshot.setString(2, SnapshotHistory.GSON.toJson(event.recipe));
        snapshot.executeUpdate();
        add.setString(1, id);
        return dictId(add);
    }

    private static long dictId(PreparedStatement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) throw new SQLException("加工字典插入失败");
            return rows.getLong(1);
        }
    }

    private void loadHead(ResultSet row, long machine, long runId, long id, Tail cached) throws SQLException {
        Block block = new Block(id, machine, row.getLong(3), runId, row.getLong(2), row.getInt(4), row.getLong(5));
        try {
            int count = row.getInt(6);
            byte[] bytes = row.getBytes(7);
            block.firstAt = row.getLong(8);
            block.tail = cached != null && cached.count == count && Arrays.equals(bytes, cached.bytes)
                ? cached : RecipeCodec.tail(bytes, count);
            heads.put(machine, block);
        } catch (IOException ex) {
            // 保留原块以供追查。新提交另起一段，不能因为旧数据损坏反复阻塞写入。
            RecipeHistory.gap(sql, row.getLong(8), row.getLong(9) + 1, "recipe_corrupt");
            corrupt++;
        }
    }

    /** 旧版没有停机边界，每次提交保守地单列一段。负段号沿用旧主键，翻页期间也能识别。 */
    void migrate(long runId) throws SQLException {
        begin(runId);
        try (Statement sqlBatch = sql.createStatement()) {
            sqlBatch.executeUpdate("INSERT INTO recipe_machines(machine_id,world_id) SELECT machine_id,world_id"
                + " FROM recipe_runs ORDER BY started_at,id LIMIT 256 ON CONFLICT DO NOTHING");
            sqlBatch.executeUpdate("INSERT INTO recipe_templates(recipe_id,json_bytes)"
                + " SELECT r.recipe_id,octet_length(s.recipe_json) FROM"
                + " (SELECT recipe_id FROM recipe_runs ORDER BY started_at,id LIMIT 256) r"
                + " JOIN recipe_snapshots s ON s.id=r.recipe_id WHERE 1 ON CONFLICT DO NOTHING");
        }
        int count = 0;
        long first = nextId;
        try (Statement read = sql.createStatement();
            ResultSet rows = read.executeQuery(
                "SELECT r.id,r.run_id,r.parallel,r.started_at,r.game_tick,r.sequence,m.id,t.id"
                    + " FROM (SELECT * FROM recipe_runs ORDER BY started_at,id LIMIT 256) r"
                    + " LEFT JOIN recipe_machines m ON m.machine_id=r.machine_id AND m.world_id=r.world_id"
                    + " LEFT JOIN recipe_templates t ON t.recipe_id=r.recipe_id");
            PreparedStatement insert = sql.prepareStatement(INSERT)) {
            while (rows.next()) {
                Block block = new Block(nextId++, rows.getLong(7), rows.getLong(8), rows.getLong(2), -rows.getLong(1),
                    rows.getInt(3), 0);
                block.add(new Point(rows.getLong(4), rows.getLong(5), rows.getLong(6)));
                block.flush(insert, null);
                count++;
            }
        }
        // 核查实际写入的内容，只有本批逐项匹配才允许移除旧行。任何异常均回滚整批。
        int verified = 0;
        try (PreparedStatement check = sql.prepareStatement("SELECT b.payload,r.started_at,r.game_tick,r.sequence"
            + " FROM recipe_blocks b JOIN recipe_runs r ON r.id=-b.segment_id"
            + " JOIN recipe_machines m ON m.id=b.machine_key AND m.machine_id=r.machine_id AND m.world_id=r.world_id"
            + " JOIN recipe_templates t ON t.id=b.template_key AND t.recipe_id=r.recipe_id"
            + " WHERE b.id>=? AND b.entries=1 AND b.run_id=r.run_id AND b.parallel IS r.parallel"
            + " AND b.first_at=r.started_at AND b.last_at=r.started_at"
            + " AND b.first_sequence=r.sequence AND b.last_sequence=r.sequence");
            PreparedStatement remove = sql.prepareStatement(
                "DELETE FROM recipe_runs WHERE id IN (SELECT -segment_id FROM recipe_blocks WHERE id>=?)")) {
            check.setLong(1, first);
            try (ResultSet rows = check.executeQuery()) {
                while (rows.next()) {
                    Point p = RecipeCodec.decode(rows.getBytes(1), 1)[0];
                    if (p.at == rows.getLong(2) && p.tick == rows.getLong(3) && p.sequence == rows.getLong(4)) verified++;
                }
            } catch (IOException ex) {
                throw new SQLException("迁移加工块解码失败", ex);
            }
            remove.setLong(1, first);
            if (count != verified || remove.executeUpdate() != count) throw new SQLException("加工明细迁移校验失败");
        }
    }

    private static final class Block {

        final long id;
        final long machine;
        final long template;
        final long runId;
        final long segment;
        final int parallel;
        final long boundary;
        Point[] points = new Point[1];
        int count;
        Tail tail;
        long firstAt;

        Block(long id, long machine, long template, long runId, long segment, int parallel, long boundary) {
            this.id = id;
            this.machine = machine;
            this.template = template;
            this.runId = runId;
            this.segment = segment;
            this.parallel = parallel;
            this.boundary = boundary;
        }

        Point last() {
            return count == 0 ? tail.last : points[count - 1];
        }

        int entries() {
            return count + (tail == null ? 0 : tail.count);
        }

        void add(Point point) {
            if (entries() == 0) firstAt = point.at;
            if (count == points.length) points = Arrays.copyOf(points, count * 2);
            points[count++] = point;
        }

        void flush(PreparedStatement insert, PreparedStatement update) throws SQLException {
            if (count == 0) return;
            boolean existing = tail != null;
            tail = RecipeCodec.append(tail, points, count);
            if (existing) {
                update.setLong(1, last().at);
                update.setLong(2, last().sequence);
                update.setInt(3, tail.count);
                update.setBytes(4, tail.bytes);
                update.setLong(5, id);
                if (update.executeUpdate() != 1) throw new SQLException("当前加工块丢失");
            } else {
                insert.setLong(1, id);
                insert.setLong(2, machine);
                insert.setLong(3, template);
                insert.setLong(4, runId);
                insert.setLong(5, segment);
                insert.setInt(6, parallel);
                insert.setLong(7, boundary);
                insert.setLong(8, points[0].at);
                insert.setLong(9, last().at);
                insert.setLong(10, points[0].sequence);
                insert.setLong(11, last().sequence);
                insert.setInt(12, count);
                insert.setBytes(13, tail.bytes);
                insert.executeUpdate();
            }
        }
    }
}
