package dev.ruikoto.gtnhmonitor.storage;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.ruikoto.gtnhmonitor.storage.EnergyHistory.BASE;
import static dev.ruikoto.gtnhmonitor.storage.EnergyHistory.STEP;
import static dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.DAY;
import static dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.MINUTE;
import static dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.QUARTER;

/** 全站耗电趋势。一次只读事务中读取覆盖情况和所有粒度，避免滚动汇总时重复或遗漏。 */
public final class EnergyQuery {
    private static final long HOUR = 60 * MINUTE;
    private static final int TOP = 8;
    private static final String[] TIERS = {"ULV", "LV", "MV", "HV", "EV", "IV", "LuV", "ZPM", "UV",
        "UHV", "UEV", "UIV", "UMV", "UXV", "MAX", "MAX+"};

    private final String world;
    private final boolean byType;
    private final Integer tier;
    private final String type;
    private final long from, to, step, completeThrough;

    public EnergyQuery(UUID worldId, long now, long start, long end, Map<String, String> query) {
        world = worldId.toString();
        String group = query.getOrDefault("groupBy", "voltage");
        byType = group.equals("type");
        if (!byType && !group.equals("voltage")) throw new IllegalArgumentException("请选择电压等级或机器类型");
        tier = query.containsKey("voltageTier") ? Integer.valueOf(query.get("voltageTier")) : null;
        if (tier != null && (tier < -1 || tier >= TIERS.length)) throw new IllegalArgumentException("电压等级无效");
        type = query.get("machineTypeKey");
        if (type != null && !type.matches("[a-zA-Z0-9_.:-]{1,128}")) throw new IllegalArgumentException("机器类型无效");
        if (start < 0 || end <= start || end > now + DAY || end - start > 30 * DAY) {
            throw new IllegalArgumentException("用电统计一次最多查询 30 天");
        }
        // 既限制点数，也遵守旧数据的实际分辨率。临近现在时，等待正在采样的十秒桶结束。
        long length = end - start;
        step = length > 7 * DAY ? HOUR : length > DAY || start < now - DAY - QUARTER ? QUARTER
            : length > HOUR || start < now - HOUR - MINUTE ? MINUTE : STEP;
        long resolution = end <= now - DAY - QUARTER ? QUARTER : end <= now - HOUR - MINUTE ? MINUTE : STEP;
        from = start - start % step;
        completeThrough = now - now % STEP;
        to = Math.min((end + resolution - 1) / resolution * resolution, completeThrough);
        if (to <= start) throw new IllegalArgumentException("请选择已经结束的时间段");
    }

    /** 滚动窗口内不同客户端的毫秒偏移共用同一份结果。 */
    public List<?> key() {
        return Arrays.asList(world, byType, tier, type, from, to, step);
    }

    public Result read(Connection db) throws SQLException {
        return MonitorDatabase.transact(db, () -> {
            Result result = new Result(from, to, step);
            try (PreparedStatement sql = db.prepareStatement(
                "SELECT min(started_at),max(started_at+bucket_ms) FROM energy_coverage"
                    + " WHERE world_id=? AND ticks>0 AND started_at+bucket_ms<=?")) {
                sql.setString(1, world);
                sql.setLong(2, completeThrough);
                try (ResultSet rows = sql.executeQuery()) {
                    if (rows.next() && rows.getObject(1) != null) {
                        result.availableFrom = rows.getLong(1);
                        result.availableTo = rows.getLong(2);
                    }
                }
            }
            Map<String, Group> groups = new HashMap<>();
            if (result.availableFrom != null && result.availableFrom < to && result.availableTo > from) {
                for (long size : new long[] {STEP, MINUTE, QUARTER}) {
                    if (size > step) break;
                    if (coverage(db, size, result)) readGroups(db, size, result, groups);
                }
            }
            result.finish(groups);
            return result;
        });
    }

    private static final String RANGE = " WHERE bucket_ms=? AND started_at>=? AND started_at<? AND world_id=?";

    private void bind(PreparedStatement sql, long size) throws SQLException {
        sql.setLong(1, size);
        sql.setLong(2, from);
        sql.setLong(3, to);
        sql.setString(4, world);
    }

    private boolean coverage(Connection db, long size, Result result) throws SQLException {
        boolean observed = false;
        try (PreparedStatement sql = db.prepareStatement("SELECT started_at,ticks,partial FROM energy_coverage" + RANGE)) {
            bind(sql, size);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    int index = (int) ((rows.getLong(1) - from) / step);
                    Bucket bucket = result.buckets[index];
                    long ticks = rows.getLong(2);
                    bucket.ticks += ticks;
                    bucket.partial |= rows.getBoolean(3) || ticks == 0;
                    bucket.covered += size;
                    observed |= ticks > 0;
                }
            }
        }
        return observed;
    }

    private void readGroups(Connection db, long size, Result result, Map<String, Group> groups) throws SQLException {
        // 主键中的时间已经有序。把同一桶的非空列分别聚合，减少长区间逐条跨 JNI 读取的开销。
        // 分类键只来自注册表的固定分类或 meta:编号，不包含分隔符。每个位置对应同一行。
        String query = "SELECT started_at,group_concat(" + (byType ? "type_key" : "voltage_tier")
            + ")," + (byType ? "group_concat(meta_id)" : "NULL")
            + ",group_concat(eu_hi),group_concat(eu_lo) FROM energy_buckets" + RANGE
            + (tier == null ? "" : " AND voltage_tier=?") + (type == null ? "" : " AND type_key=?")
            + " GROUP BY started_at";
        try (PreparedStatement sql = db.prepareStatement(query)) {
            bind(sql, size);
            int i = 5;
            if (tier != null) sql.setInt(i++, tier);
            if (type != null) sql.setString(i, type);
            try (ResultSet rows = sql.executeQuery()) {
                String previous = null;
                Group[] order = null;
                while (rows.next()) {
                    int index = (int) ((rows.getLong(1) - from) / step);
                    String keys = rows.getString(2);
                    if (!keys.equals(previous)) {
                        String[] names = keys.split(",");
                        String[] ids = byType ? rows.getString(3).split(",") : null;
                        order = new Group[names.length];
                        for (int k = 0; k < names.length; k++) {
                            String key = names[k];
                            Group group = groups.get(key);
                            if (group == null) {
                                group = new Group(key, byType ? Integer.valueOf(ids[k]) : null, result.buckets.length);
                                groups.put(key, group);
                            }
                            order[k] = group;
                        }
                        previous = keys;
                    }
                    Numbers high = new Numbers(rows.getString(4));
                    Numbers low = new Numbers(rows.getString(5));
                    for (Group group : order) {
                        long hi = high.next(), lo = low.next();
                        group.add(index, hi, lo);
                        result.all.add(index, hi, lo);
                    }
                    result.buckets[index].matched = true;
                }
            }
        }
    }

    /** 两列均来自非负 SQLite INTEGER。逐位读取，避免 30 天的查询为每个数值分配子串。 */
    private static final class Numbers {
        final String values;
        int pos;

        Numbers(String values) { this.values = values; }

        long next() throws SQLException {
            long value = 0;
            if (pos >= values.length()) throw new SQLException("用电统计列长度不一致");
            while (pos < values.length()) {
                char c = values.charAt(pos++);
                if (c == ',') break;
                if (c < '0' || c > '9') throw new SQLException("用电统计整数无效");
                value = value * 10 + c - '0';
            }
            return value;
        }
    }

    // 只在每个绘图点合计完成后构造大整数。单点最多一小时，拆分后的高低位均在 long 范围内。
    private static final class Group {
        final String key;
        final Integer metaId;
        final long[] hi, lo;
        BigInteger total = BigInteger.ZERO;

        Group(String key, Integer metaId, int count) {
            this.key = key;
            this.metaId = metaId;
            hi = new long[count];
            lo = new long[count];
        }

        void add(int i, long high, long low) {
            hi[i] += high;
            lo[i] += low;
        }

        BigInteger value(int i) {
            return hi[i] == 0 ? BigInteger.valueOf(lo[i])
                : BigInteger.valueOf(hi[i]).multiply(BigInteger.valueOf(BASE)).add(BigInteger.valueOf(lo[i]));
        }

        void sum() {
            for (int i = 0; i < lo.length; i++) {
                if (hi[i] != 0 || lo[i] != 0) total = total.add(value(i));
            }
        }
    }

    public static final class Bucket {
        public final long startedAt;
        public long ticks;
        public boolean noMatch;
        public boolean partial;
        public String eu;
        private transient long covered;
        private transient boolean matched;

        Bucket(long startedAt) {
            this.startedAt = startedAt;
        }
    }

    public static final class Category {
        public final String key, totalEu;
        public final Integer metaId;
        public String name;

        Category(Group group) {
            key = group.key;
            metaId = group.metaId;
            totalEu = group.total.toString();
            if (metaId == null) {
                int tier = Integer.parseInt(key);
                name = tier >= 0 && tier < TIERS.length ? TIERS[tier] : "未知电压";
            } else name = key;
        }
    }

    public static final class Series {
        public final String key;
        public String name;
        public final String[] eu;

        Series(String key, String name, int count) {
            this.key = key;
            this.name = name;
            eu = new String[count];
        }
    }

    public static final class Result {
        public final long from, to, bucketMs;
        public Long availableFrom, availableTo, peakAt;
        public long observedTicks;
        public Double averageEut, peakEut;
        public String totalEu;
        public final Bucket[] buckets;
        public final List<Category> ranking = new ArrayList<>();
        public final List<Series> series = new ArrayList<>();
        private final transient Group all;

        Result(long from, long to, long step) {
            this.from = from;
            this.to = to;
            this.bucketMs = step;
            buckets = new Bucket[(int) ((to - from + step - 1) / step)];
            for (int i = 0; i < buckets.length; i++) buckets[i] = new Bucket(from + i * step);
            all = new Group("", null, buckets.length);
        }

        private void finish(Map<String, Group> groups) {
            List<Group> ordered = new ArrayList<>(groups.values());
            ordered.forEach(Group::sum);
            ordered.sort((a, b) -> {
                int order = b.total.compareTo(a.total);
                return order == 0 ? a.key.compareTo(b.key) : order;
            });
            int top = Math.min(TOP, ordered.size());
            for (Group group : ordered) {
                Category category = new Category(group);
                ranking.add(category);
                if (series.size() < top) series.add(new Series(group.key, category.name, buckets.length));
            }
            if (ordered.size() > top) series.add(new Series("__other__", "其他", buckets.length));
            BigInteger total = BigInteger.ZERO;
            for (int i = 0; i < buckets.length; i++) {
                Bucket bucket = buckets[i];
                // 分类贡献共用全站分母。先累计再处理空分类，避免放大后平均功率随绘图粒度改变。
                observedTicks += bucket.ticks;
                bucket.noMatch = !bucket.matched && bucket.ticks > 0;
                if (!bucket.matched) bucket.ticks = 0;
                bucket.partial |= bucket.covered < bucketMs;
                if (bucket.ticks == 0) continue;
                BigInteger value = all.value(i);
                total = total.add(value);
                bucket.eu = value.toString();
                double power = value.doubleValue() / bucket.ticks;
                if (peakEut == null || power > peakEut) {
                    peakAt = bucket.startedAt;
                    peakEut = power;
                }
                for (int j = 0; j < top; j++) {
                    BigInteger part = ordered.get(j).value(i);
                    series.get(j).eu[i] = part.toString();
                    value = value.subtract(part);
                }
                if (series.size() > top) series.get(top).eu[i] = value.toString();
            }
            totalEu = total.toString();
            if (peakEut != null) averageEut = total.doubleValue() / observedTicks;
        }
    }
}
