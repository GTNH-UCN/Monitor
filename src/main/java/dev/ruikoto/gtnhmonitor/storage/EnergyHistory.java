package dev.ruikoto.gtnhmonitor.storage;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import dev.ruikoto.gtnhmonitor.model.EnergySource;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.Previous;

/** 一批快照的增量。只在存储线程使用，随快照事务一起提交或丢弃。 */
final class EnergyHistory {

    static final long STEP = 10_000L;
    // SQLite 整数分两段保存，容纳 32768 台机器满幅读数的 15 分钟累计，避免溢出后转浮点。
    static final long BASE = 1_000_000_000_000L;
    static final String MERGE = " ON CONFLICT(bucket_ms,started_at,world_id,voltage_tier,type_key) DO UPDATE SET"
        + " eu_hi=eu_hi+excluded.eu_hi+(eu_lo+excluded.eu_lo)/" + BASE
        + ",eu_lo=(eu_lo+excluded.eu_lo)%" + BASE + ",meta_id=min(meta_id,excluded.meta_id)";
    static final String MERGE_COVERAGE = " ON CONFLICT(bucket_ms,started_at,world_id) DO UPDATE SET"
        + " ticks=ticks+excluded.ticks,partial=max(partial,excluded.partial)";
    // 十秒桶尚在更新时，缺少起点、终点或中间段可能被其他批次补齐。确定的缺测不会被覆盖。
    private static final int MISSING = 1, NO_START = 2, NO_END = 4, HOLE = 8;
    private static final String ADD_COVERAGE = " ON CONFLICT(bucket_ms,started_at,world_id) DO UPDATE SET"
        + " ticks=ticks+excluded.ticks,partial=((partial | excluded.partial) & " + MISSING + ")"
        + " | (partial & excluded.partial & " + (NO_START | NO_END) + ") | (excluded.partial & " + HOLE + ")";

    private final EnergySource source;
    private final long runId;
    private final Map<String, Map<Long, Bucket>> worlds = new HashMap<>();

    EnergyHistory(EnergySource source, long runId) {
        this.source = source;
        this.runId = runId;
    }

    void observe(Previous old, MachineSnapshot next, boolean continuous) {
        if (old.energyTick == null || !"EU".equals(old.energyKind) || "REMOVED".equals(old.availability)) return;
        if (!old.worldId.equals(next.worldId.toString())) return;
        long to = next.observedAt;
        if (to <= old.at && next.gameTick == old.energyTick) return;
        Map<Long, Bucket> buckets = worlds.computeIfAbsent(old.worldId, k -> new HashMap<>());
        String power = continuous && next.gameTick > old.energyTick ? power(old) : null;
        if (power == null) {
            // 长时间离线时无读数的区间自然留空，不为停服或长期卸载逐秒补写记录。
            long from = to - old.at > SnapshotHistory.MINUTE ? to - 1 : old.at;
            long stop = Math.max(old.at, to - 1);
            for (long at = from - from % STEP; at <= stop; at += STEP) {
                buckets.computeIfAbsent(at, k -> new Bucket()).partial |= MISSING;
            }
            return;
        }
        BigInteger draw = new BigInteger(power);
        String type = source.typeKey(old.metaId);
        int tier = old.tier >= 0 && old.tier <= 15 ? old.tier : -1;
        long first = old.energyTick;
        // 机器交错采样，使用同一时钟切分 (上次 tick, 本次 tick]，边界恰好落在采样时也按该规则。
        for (long at = old.at - old.at % STEP; first < next.gameTick; at += STEP) {
            long end = at + STEP;
            long last = next.gameTick;
            if (end <= to) {
                last = source.boundaryTick(end);
                if (last == first && at <= old.at) buckets.computeIfAbsent(at, k -> new Bucket()).endTick = last;
                if (last < 0) {
                    last = old.energyTick + Math.round((double) (end - old.at) / (to - old.at)
                        * (next.gameTick - old.energyTick));
                }
                last = Math.max(first, Math.min(last, next.gameTick));
            }
            if (last > first) {
                Bucket bucket = buckets.computeIfAbsent(at, k -> new Bucket());
                bucket.addRange(first, last);
                if (old.at <= at || first == source.boundaryTick(at)) bucket.partial &= ~NO_START;
                if (to >= end) bucket.partial &= ~NO_END;
                Amount amount = bucket.groups.computeIfAbsent(tier, k -> new HashMap<>())
                    .computeIfAbsent(type, k -> new Amount(old.metaId));
                amount.metaId = Math.min(amount.metaId, old.metaId);
                amount.eu = amount.eu.add(draw.multiply(BigInteger.valueOf(last - first)));
                first = last;
            }
        }
    }

    private String power(Previous old) {
        if (!"LOADED".equals(old.availability)) return null;
        switch (old.activity) {
            case "RUNNING":
                return old.energyPerTick == null ? null : source.consumption(old.metaId, old.energyPerTick);
            case "IDLE":
            case "BLOCKED":
            case "FAULTED":
                return "0";
            default:
                return null;
        }
    }

    private static final class Amount {
        int metaId;
        BigInteger eu = BigInteger.ZERO;

        Amount(int metaId) { this.metaId = metaId; }
    }

    private static final class Bucket {
        final Map<Integer, Map<String, Amount>> groups = new HashMap<>();
        final TreeMap<Long, Long> ranges = new TreeMap<>();
        int partial = NO_START | NO_END;
        long endTick = -1;

        // 多台机器共享同一 tick，分母只计一次。保留不连续的段，避免把缺口算入分母。
        void addRange(long first, long last) {
            Map.Entry<Long, Long> before = ranges.floorEntry(first);
            if (before != null && before.getValue() >= first) {
                if (before.getValue() >= last) return;
                first = before.getKey();
                ranges.remove(first);
            }
            Map.Entry<Long, Long> after;
            while ((after = ranges.ceilingEntry(first)) != null && after.getKey() <= last) {
                last = Math.max(last, after.getValue());
                ranges.remove(after.getKey());
            }
            ranges.put(first, last);
        }
    }

    void flush(Connection connection) throws SQLException {
        if (worlds.isEmpty()) return;
        try (PreparedStatement save = connection.prepareStatement(
                "INSERT INTO energy_buckets VALUES(" + STEP + ",?,?,?,?,?,?,?)" + MERGE);
            PreparedStatement coverage = connection.prepareStatement(
                "INSERT INTO energy_coverage VALUES(" + STEP + ",?,?,?,?)" + ADD_COVERAGE);
            PreparedStatement take = connection.prepareStatement("DELETE FROM energy_ticks"
                + " WHERE started_at=? AND world_id=? AND run_id=? RETURNING first_tick,last_tick");
            PreparedStatement put = connection.prepareStatement("INSERT INTO energy_ticks VALUES(?,?,?,?,?)")) {
            for (var world : worlds.entrySet()) {
                String id = world.getKey();
                for (var item : world.getValue().entrySet()) {
                    long at = item.getKey();
                    Bucket bucket = item.getValue();
                    long ticks = mergeTicks(take, put, id, at, bucket);
                    if (bucket.ranges.isEmpty() && (bucket.partial & MISSING) == 0) continue;
                    // 跨界前已采到最后一 tick 时只补终点。首次采样恰在末尾不能填平其他机器的空白。
                    if (bucket.endTick >= 0 && !bucket.ranges.isEmpty() && bucket.ranges.lastEntry().getValue() == bucket.endTick) {
                        bucket.partial &= ~NO_END;
                    }
                    coverage.setLong(1, at);
                    coverage.setString(2, id);
                    coverage.setLong(3, ticks);
                    coverage.setInt(4, bucket.ranges.size() > 1 ? bucket.partial | HOLE : bucket.partial);
                    coverage.executeUpdate();
                    save.setLong(1, at);
                    save.setString(2, id);
                    for (var tier : bucket.groups.entrySet()) {
                        save.setInt(3, tier.getKey());
                        for (var type : tier.getValue().entrySet()) {
                            Amount amount = type.getValue();
                            BigInteger[] parts = amount.eu.divideAndRemainder(BigInteger.valueOf(BASE));
                            save.setString(4, type.getKey());
                            save.setInt(5, amount.metaId);
                            save.setLong(6, parts[0].longValueExact());
                            save.setLong(7, parts[1].longValueExact());
                            save.executeUpdate();
                        }
                    }
                }
            }
        }
    }

    private long mergeTicks(PreparedStatement take, PreparedStatement put, String id, long at, Bucket bucket)
        throws SQLException {
        // 单独补终点时仍须读取已落库的区间，避免把原来的中间缺口误判为连续。
        if (bucket.ranges.isEmpty() && bucket.endTick < 0) return 0;
        long delta = 0;
        take.setLong(1, at);
        take.setString(2, id);
        take.setLong(3, runId);
        try (ResultSet rows = take.executeQuery()) {
            while (rows.next()) {
                long first = rows.getLong(1), last = rows.getLong(2);
                delta -= last - first;
                bucket.addRange(first, last);
            }
        }
        put.setLong(1, at);
        put.setString(2, id);
        put.setLong(3, runId);
        for (var interval : bucket.ranges.entrySet()) {
            put.setLong(4, interval.getKey());
            put.setLong(5, interval.getValue());
            put.executeUpdate();
            delta += interval.getValue() - interval.getKey();
        }
        return delta;
    }
}
