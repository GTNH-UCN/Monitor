package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;

/** 对压缩块、迁移中的旧提交和历史观测执行同一份只读快照查询。 */
public final class RecipeQuery {

    private static final Comparator<Entry> ORDER = (a, b) -> a.compare(b.at, b.run, b.sequence);
    private final PriorityQueue<Entry> newest = new PriorityQueue<>(ORDER);
    private final RecipeCodec.Buffer buffer = new RecipeCodec.Buffer();
    private final Map<String, Template> templates = new HashMap<>();
    private final JsonObject page = new JsonObject();
    private final Connection sql;
    private final String world;
    private final UUID requestedMachine;
    private final long now;
    private final int limit;
    private final String term;
    private final String recipeId;
    private final long segment;
    private final boolean grouped;
    private final DisplayAssets assets;
    private final long currentRun;
    private final Map<UUID, MachineSnapshot> live;
    private int filter;
    private long from;
    private long to;
    private long cutoff;
    private long maxSequence;
    private long maxObservation;
    private boolean migrating;
    private long evicted;
    private long expired;
    private long purgeVersion;
    private int corruptBlocks;
    private Entry before;

    private RecipeQuery(Connection sql, UUID world, UUID machine, long now, long from, long to, int limit,
        String search, DisplayAssets assets, long currentRun, Map<UUID, MachineSnapshot> live, String view,
        String segmentId, String recipeId, int days) throws IOException {
        if (world == null) throw new IOException("世界尚未就绪");
        if (from < 0 || to <= from || limit < 1 || limit > 200 || search.length() > 128 || recipeId.length() > 128
            || !("segments".equals(view) || "runs".equals(view)) || segmentId.length() > 20) {
            throw new IllegalArgumentException("配方查询范围、视图或关键字无效");
        }
        this.sql = sql;
        this.world = world.toString();
        this.requestedMachine = machine;
        this.now = now;
        this.from = from;
        this.to = to;
        this.limit = limit;
        this.term = search.trim().toLowerCase(Locale.ROOT);
        this.assets = assets;
        this.currentRun = currentRun;
        this.live = live;
        this.grouped = "segments".equals(view);
        this.segment = segmentId.isEmpty() ? 0 : number(segmentId);
        if (!segmentId.isEmpty() && (segment == 0 || segment == Long.MIN_VALUE || grouped)) {
            throw new IllegalArgumentException("加工段编号或视图无效");
        }
        this.recipeId = recipeId;
        this.cutoff = Math.max(0, now - days * SnapshotHistory.DAY);
        this.filter = Objects.hash(world, machine, term, recipeId, segment, view, currentRun, days);
    }

    private static long number(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("配方游标或加工段编号无效，请刷新后重试", ex);
        }
    }

    /** 游标为不透明字符串。单页的多条 SQL 必须共享快照，以免迁移事务在读取新旧表之间提交。 */
    public static JsonObject query(Connection sql, UUID world, UUID machine, long now, long from, long to, int limit,
        String cursor, String search, DisplayAssets assets, long currentRun, Map<UUID, MachineSnapshot> live,
        String view, String segmentId, String recipeId, int retentionDays) throws SQLException, IOException {
        return query(sql, world, machine, now, from, to, limit, cursor, search, assets, currentRun, live, view,
            segmentId, recipeId, retentionDays, new SearchIndex());
    }

    /** 同一面板的查询可复用检索文本。每页重新读取可见模板编号，避免返回已经淘汰的配方。 */
    public static JsonObject query(Connection sql, UUID world, UUID machine, long now, long from, long to, int limit,
        String cursor, String search, DisplayAssets assets, long currentRun, Map<UUID, MachineSnapshot> live,
        String view, String segmentId, String recipeId, int retentionDays, SearchIndex index)
        throws SQLException, IOException {
        RecipeQuery reader = new RecipeQuery(sql, world, machine, now, from, to, limit, search, assets, currentRun,
            live, view, segmentId, recipeId, retentionDays);
        boolean own = sql.getAutoCommit();
        if (own) sql.setAutoCommit(false);
        try {
            return reader.read(cursor, index);
        } finally {
            if (own) sql.setAutoCommit(true);
        }
    }

    private JsonObject read(String cursor, SearchIndex index) throws SQLException, IOException {
        MonitorHistory.HistoryIds identities = requestedMachine == null ? null : new MonitorHistory.HistoryIds(sql, requestedMachine);
        if (identities != null) filter = 31 * filter + identities.members.hashCode();
        snapshot(cursor);
        coverage(identities);
        try (PreparedStatement lookup = sql.prepareStatement("SELECT r.id,CASE WHEN octet_length(r.recipe_json)<=?"
            + " THEN r.recipe_json END FROM json_each(?) k CROSS JOIN recipe_snapshots r ON r.id=k.value")) {
            lookup.setInt(1, MonitorHistory.MAX_ONE_RECIPE_BYTES);
            String ids = matchingTemplates(lookup, index);
            if (ids == null || !ids.equals("[]")) {
                // 分别沿各 UUID 的时间索引读取，合用分页堆，避免多身份 IN 查询对大块载荷全量排序。
                List<String> machines = identities == null ? Collections.singletonList(null) : identities.members;
                for (String machine : machines) {
                    if (lower() < to) {
                        blocks(ids, machine);
                        if (migrating && segment <= 0) legacy(ids, machine);
                    }
                    if (segment == 0) observations(ids, machine);
                }
            }
            render(lookup);
        }
        return page;
    }

    private long lower() { return Math.max(from, cutoff); }

    private void snapshot(String cursor) throws SQLException {
        try (Statement query = sql.createStatement();
            ResultSet row = query.executeQuery("SELECT last_run,last_sequence,evicted,expired,evicted_through,"
                + "expired_through,(SELECT coalesce(max(id),0) FROM machine_state_events),pending,purge_version,purged_through"
                + " FROM recipe_stats WHERE singleton=1")) {
            if (!row.next()) throw new SQLException("缺少配方存储状态");
            maxSequence = row.getLong(1) == currentRun ? row.getLong(2) : 0;
            evicted = row.getLong(3);
            expired = row.getLong(4);
            long evictedThrough = row.getLong(5);
            long expiredThrough = row.getLong(6);
            maxObservation = row.getLong(7);
            migrating = row.getLong(8) > 0;
            purgeVersion = row.getLong(9);
            long purgedThrough = row.getLong(10);
            if (!cursor.isEmpty()) {
                String[] fields = cursor.split(":", -1);
                if (fields.length != 12) throw new IllegalArgumentException("配方游标无效，请刷新后重试");
                long[] values = new long[fields.length];
                for (int i = 0; i < values.length; i++) values[i] = number(fields[i]);
                before = new Entry(values[0], values[2], values[1]);
                from = values[3];
                to = values[4];
                cutoff = values[5];
                if (from < 0 || from >= to || before.at < from || before.at >= to || before.sequence == 0
                    || before.run < 0 || cutoff < 0 || cutoff > now || values[6] < 0 || values[7] < 0
                    || values[10] != filter || values[6] > maxSequence || values[7] > maxObservation
                    || (values[8] != evicted && evictedThrough >= lower())
                    || (values[9] != expired && expiredThrough >= lower())
                    // 状态观测可能早于逐次提交的保留线。
                    || (values[11] != purgeVersion && purgedThrough >= from)) {
                    throw new IllegalArgumentException("配方分页范围已变化，请刷新后重试");
                }
                maxSequence = values[6];
                maxObservation = values[7];
            }
            page.addProperty("hasEvictions", evicted > 0 && evictedThrough >= from);
            page.addProperty("hasExpired", from < cutoff || expired > 0 && expiredThrough >= from);
        }
    }

    private String cursor(Entry tail) {
        return tail.at + ":" + tail.sequence + ":" + tail.run + ":" + from + ":" + to + ":" + cutoff
            + ":" + maxSequence + ":" + maxObservation + ":" + evicted + ":" + expired + ":" + filter
            + ":" + purgeVersion;
    }

    private void coverage(MonitorHistory.HistoryIds identities) throws SQLException {
        String text = "SELECT EXISTS(SELECT 1 FROM recipe_gaps WHERE reason<>'recipe_corrupt' AND to_at>? AND from_at<?)"
            + " OR EXISTS(SELECT 1 FROM data_gaps WHERE to_at>? AND from_at<?"
            + (identities == null ? "" : " AND (machine_id IS NULL OR machine_id" + identities.predicate + ")")
            + "), (SELECT b.first_at FROM recipe_blocks b JOIN recipe_machines m ON m.id=b.machine_key"
            + " WHERE m.world_id=? ORDER BY b.first_at LIMIT 1),"
            + " (SELECT started_at FROM recipe_runs WHERE world_id=? ORDER BY started_at LIMIT 1),"
            + " EXISTS(SELECT 1 FROM recipe_gaps WHERE reason='recipe_corrupt' AND to_at>? AND from_at<?)";
        try (PreparedStatement query = sql.prepareStatement(text)) {
            int i = 1;
            query.setLong(i++, from);
            query.setLong(i++, to);
            query.setLong(i++, from);
            query.setLong(i++, to);
            if (identities != null) query.setString(i++, identities.argument);
            query.setString(i++, world);
            query.setString(i++, world);
            query.setLong(i++, from);
            query.setLong(i, to);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("读取配方历史范围失败");
                page.addProperty("hasCaptureGaps", row.getBoolean(1));
                page.addProperty("hasCorruption", row.getBoolean(4));
                page.addProperty("hasGaps", row.getBoolean(1) || row.getBoolean(4));
                long first = now;
                for (int column = 2; column <= 3; column++) {
                    long at = row.getLong(column);
                    if (!row.wasNull()) first = Math.min(first, at);
                }
                page.addProperty("detailFrom", Math.max(first, cutoff));
            }
        }
    }

    // 先按字典筛选，再利用模板外键过滤三类来源。每份模板只做一次本地化与资源名称匹配。
    private String matchingTemplates(PreparedStatement lookup, SearchIndex index) throws SQLException, IOException {
        if (term.isEmpty() && recipeId.isEmpty()) return null;
        JsonArray ids = new JsonArray();
        if (term.isEmpty()) {
            ids.add(recipeId);
        } else {
            SearchCache cache = index.forCatalog(assets, currentRun);
            JsonArray missing = new JsonArray();
            int scanned = 0;
            try (PreparedStatement keys = sql.prepareStatement("SELECT id FROM recipe_snapshots"
                + (recipeId.isEmpty() ? "" : " WHERE id=?"))) {
                if (!recipeId.isEmpty()) keys.setString(1, recipeId);
                try (ResultSet rows = keys.executeQuery()) {
                    while (rows.next()) {
                        scanned++;
                        String id = rows.getString(1);
                        SearchText text = cache.get(id);
                        if (text != null) {
                            if (text.matches(term)) ids.add(id);
                        } else {
                            missing.add(id);
                            if (missing.size() == 64) {
                                findMatches(lookup, cache, missing, ids);
                                missing = new JsonArray();
                            }
                        }
                    }
                }
            }
            if (missing.size() > 0) findMatches(lookup, cache, missing, ids);
            // 常见注册域会匹配全部模板，此时按时间索引读一页，避免强制对所有历史观测按模板筛选再排序。
            if (recipeId.isEmpty() && scanned > 0 && ids.size() == scanned) return null;
        }
        return ids.toString();
    }

    private void findMatches(PreparedStatement lookup, SearchCache cache, JsonArray missing, JsonArray ids)
        throws SQLException, IOException {
        lookup.setString(2, missing.toString());
        try (ResultSet rows = lookup.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(1);
                Template template = load(rows);
                if (template.recipe == null) {
                    page.addProperty("searchTruncated", true);
                    continue;
                }
                SearchText text = new SearchText(template.recipe);
                cache.put(id, text);
                if (text.matches(term)) {
                    ids.add(id);
                    if (templates.size() < limit && template.bytes <= MonitorHistory.MAX_HISTORY_RECIPE_BYTES / limit) {
                        templates.put(id, template);
                    }
                }
            }
        }
    }

    private Template load(ResultSet row) throws SQLException, IOException {
        byte[] content = row.getBytes(2);
        if (content == null) return new Template(null, 0);
        JsonObject item = new JsonObject();
        item.add("recipe", JsonParser.parseString(new String(content, StandardCharsets.UTF_8)));
        if (assets != null) assets.decorate(item);
        return new Template(item.getAsJsonObject("recipe"), content.length);
    }

    private static final class Template {
        final JsonObject recipe;
        final int bytes;

        Template(JsonObject recipe, int bytes) {
            this.recipe = recipe;
            this.bytes = bytes;
        }
    }

    /** 跨页只缓存不可变的配方检索文本。资源包替换时隔离仍在执行的旧查询。 */
    public static final class SearchIndex {
        private WeakReference<DisplayAssets> catalog;
        private long run;
        private SearchCache cache;

        private synchronized SearchCache forCatalog(DisplayAssets assets, long currentRun) {
            if (cache == null || run != currentRun || (catalog == null ? assets != null
                : assets == null || catalog.get() != assets)) {
                catalog = assets == null ? null : new WeakReference<>(assets);
                run = currentRun;
                cache = new SearchCache();
            }
            return cache;
        }
    }

    private static final class SearchCache {
        private final Map<String, SearchText> texts = new LinkedHashMap<>(128, .75f, true);
        private int weight;

        synchronized SearchText get(String id) { return texts.get(id); }

        synchronized void put(String id, SearchText text) {
            SearchText previous = texts.put(id, text);
            if (previous != null) weight -= previous.weight;
            weight += text.weight;
            while (weight > 2 * 1024 * 1024 || texts.size() > 4096) {
                weight -= texts.remove(texts.keySet().iterator().next()).weight;
            }
        }
    }

    private static final class SearchText {
        private static final String[] FIELDS = {"inputs", "outputs"};
        private static final String[] KEYS = {"name", "displayName", "registryId"};
        private final List<String> values = new ArrayList<>();
        private int weight = 256;

        SearchText(JsonObject recipe) {
            for (String field : FIELDS) {
                for (JsonElement resource : recipe.getAsJsonArray(field)) {
                    JsonObject row = resource.getAsJsonObject();
                    for (String key : KEYS) {
                        if (!row.has(key)) continue;
                        String value = row.get(key).getAsString().toLowerCase(Locale.ROOT);
                        weight += 48 + value.length() * 2;
                        values.add(value);
                    }
                }
            }
        }

        boolean matches(String term) {
            for (String value : values) if (value.contains(term)) return true;
            return false;
        }
    }

    // 各机器的时间段可相互交叠，仅维护最新一页和额外一条记录。块的末尾早于堆顶后即可停止扫描。
    private boolean fullBefore(long at) {
        return newest.size() > limit && newest.element().at > at;
    }

    private boolean tooOld(long at, long run, long sequence) {
        return newest.size() > limit && newest.element().compare(at, run, sequence) >= 0;
    }

    private void offer(Entry row) {
        if (before != null && ORDER.compare(row, before) >= 0) return;
        if (newest.size() > limit && ORDER.compare(row, newest.element()) <= 0) return;
        newest.add(row);
        if (newest.size() > limit + 1) newest.remove();
    }

    private void blocks(String ids, String machine) throws SQLException {
        // 限定块末尾时间可按时间索引直接定位到当前页。单个块可能跨过游标，故不能直接用游标截断块末尾。
        String index = segment != 0 ? "recipe_block_segment" : machine != null ? "recipe_block_machine"
            : !recipeId.isEmpty() ? "recipe_block_template" : "recipe_block_time";
        String text = "SELECT b.last_at,b.run_id,b.last_sequence,b.segment_id,b.parallel,m.machine_id,t.recipe_id,"
            + " b.entries,b.payload,b.first_at,b.first_sequence,b.id"
            + " FROM recipe_blocks b INDEXED BY " + index + " JOIN recipe_machines m ON m.id=b.machine_key"
            + " JOIN recipe_templates t ON t.id=b.template_key WHERE b.last_at>=? AND b.last_at<=?"
            + " AND b.first_at<? AND m.world_id=?"
            + " AND (b.run_id<? OR b.first_sequence<=?)"
            + (machine == null ? "" : " AND m.machine_id=?")
            + (segment == 0 ? "" : " AND b.segment_id=?")
            + (ids == null ? "" : recipeId.isEmpty() ? " AND b.template_key IN (SELECT id FROM recipe_templates"
                + " WHERE recipe_id IN (SELECT value FROM json_each(?)))" : " AND t.recipe_id=?")
            // 每个逻辑段只处理查询上界内的最后一块。翻页要避免上一页的段以更早的块再次出现。
            + (grouped ? " AND b.id=(SELECT x.id FROM recipe_blocks x WHERE x.segment_id=b.segment_id"
                + " AND x.first_at<? AND x.last_at<=? AND (x.run_id<? OR x.first_sequence<=?)"
                + " ORDER BY x.last_at DESC,x.id DESC LIMIT 1)" : "")
            + " ORDER BY b.last_at DESC";
        try (PreparedStatement query = sql.prepareStatement(text);
            PreparedStatement segmentRows = sql.prepareStatement("SELECT first_at,last_at,entries,payload,first_sequence,"
                + "last_sequence FROM recipe_blocks WHERE segment_id=? AND last_at>=? AND first_at<? ORDER BY last_at DESC,id DESC")) {
            int i = 1;
            query.setLong(i++, lower());
            query.setLong(i++, Math.min(upper(), Long.MAX_VALUE - RecipeWriter.WINDOW) + RecipeWriter.WINDOW);
            query.setLong(i++, upper());
            query.setString(i++, world);
            query.setLong(i++, currentRun);
            query.setLong(i++, maxSequence);
            if (machine != null) query.setString(i++, machine);
            if (segment != 0) query.setLong(i++, segment);
            if (ids != null) query.setString(i++, recipeId.isEmpty() ? ids : recipeId);
            if (grouped) {
                query.setLong(i++, to);
                query.setLong(i++, Math.min(to, Long.MAX_VALUE - RecipeWriter.WINDOW) + RecipeWriter.WINDOW);
                query.setLong(i++, currentRun);
                query.setLong(i, maxSequence);
            }
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    long last = rows.getLong(1);
                    if (fullBefore(last)) break;
                    long run = rows.getLong(2);
                    long end = run == currentRun ? maxSequence : Long.MAX_VALUE;
                    long sequence = rows.getLong(3);
                    boolean inRange = last < to && sequence <= end;
                    if (before != null) {
                        if (grouped && inRange && before.compare(last, run, sequence) <= 0) continue;
                        if (!grouped && before.compare(rows.getLong(10), run, rows.getLong(11)) <= 0) continue;
                    }
                    // 同一毫秒内继续按轮次与序号排序，块末已落在堆底之后时只校验完整性。
                    if (tooOld(last, run, sequence)) {
                        try {
                            RecipeCodec.verify(rows.getBytes(9), rows.getInt(8));
                        } catch (IOException ex) {
                            corrupt();
                        }
                        continue;
                    }
                    if (grouped) {
                        Entry row = new Entry(last, run, sequence);
                        row.identify(rows);
                        // 同个 tick 会有大量机器同时提交。先按段末选出当前页，避免扫描所有机器的整段历史。
                        if (inRange) {
                            try {
                                int count = rows.getInt(8);
                                RecipeCodec.verify(rows.getBytes(9), count);
                                // 当前末块也是首块且完全在范围内时，无需再次查询整段。
                                if ((row.segment < 0 || row.segment == rows.getLong(12)) && rows.getLong(10) >= lower()) {
                                    row.first = rows.getLong(10);
                                    row.count = count;
                                } else row.count = 0;
                                offer(row);
                                continue;
                            } catch (IOException ex) {
                                // 末块损坏时由下方逐块回溯，登记缺口并采用最后一条可读提交排序。
                                if (summarize(segmentRows, row, end)) offer(row);
                                continue;
                            }
                        }
                        if (summarize(segmentRows, row, end)) offer(row);
                    } else {
                        int count = rows.getInt(8);
                        try {
                            buffer.decode(rows.getBytes(9), count);
                        } catch (IOException ex) {
                            corrupt();
                            continue;
                        }
                        Entry first = null;
                        for (int n = count - 1; n >= 0; n--) {
                            long at = buffer.times[n];
                            sequence = buffer.sequences[n];
                            if (at < lower() || tooOld(at, run, sequence)) break;
                            if (at >= to || sequence > end || before != null && before.compare(at, run, sequence) <= 0) {
                                continue;
                            }
                            Entry row = new Entry(at, run, sequence);
                            if (first == null) {
                                row.identify(rows);
                                first = row;
                            } else {
                                row.segment = first.segment;
                                row.parallel = first.parallel;
                                row.machineId = first.machineId;
                                row.recipeId = first.recipeId;
                            }
                            offer(row);
                        }
                    }
                }
            }
            if (grouped) {
                for (Entry row : newest) {
                    if (row.count == 0) summarize(segmentRows, row, row.run == currentRun ? maxSequence : Long.MAX_VALUE);
                }
            }
        }
    }

    private void corrupt() {
        page.addProperty("corruptBlocks", ++corruptBlocks);
        page.addProperty("hasCorruption", true);
        page.addProperty("hasGaps", true);
    }

    private boolean summarize(PreparedStatement query, Entry row, long end) throws SQLException {
        query.setLong(1, row.segment);
        query.setLong(2, lower());
        query.setLong(3, to);
        row.count = 0;
        try (ResultSet blocks = query.executeQuery()) {
            while (blocks.next()) {
                long first = blocks.getLong(1);
                long last = blocks.getLong(2);
                int count = blocks.getInt(3);
                if (blocks.getLong(5) > end) continue;
                byte[] bytes = blocks.getBytes(4);
                long sequence = blocks.getLong(6);
                try {
                    if (first >= lower() && last < to && sequence <= end) {
                        // 完整落在查询范围内的块只需验证校验值并累加；边界块才逐条解码。
                        RecipeCodec.verify(bytes, count);
                    } else {
                        int size = count;
                        buffer.decode(bytes, count);
                        count = 0;
                        for (int n = 0; n < size; n++) {
                            long at = buffer.times[n];
                            if (at < lower() || at >= to || buffer.sequences[n] > end) continue;
                            if (count++ == 0) first = at;
                            last = at;
                            sequence = buffer.sequences[n];
                        }
                    }
                } catch (IOException ex) {
                    corrupt();
                    continue;
                }
                if (count == 0) continue;
                if (row.count == 0) {
                    row.at = last;
                    row.sequence = sequence;
                }
                row.first = first;
                row.count += count;
            }
        }
        return row.count > 0;
    }

    private void legacy(String ids, String machine) throws SQLException {
        String text = "SELECT started_at,run_id,sequence,-id,parallel,machine_id,recipe_id FROM recipe_runs"
            + " WHERE started_at>=? AND started_at<? AND world_id=?"
            + (machine == null ? "" : " AND machine_id=?")
            + (segment == 0 ? "" : " AND id=?")
            + (ids == null ? "" : " AND recipe_id IN (SELECT value FROM json_each(?))")
            + " ORDER BY started_at DESC";
        try (PreparedStatement query = sql.prepareStatement(text)) {
            int i = 1;
            query.setLong(i++, lower());
            query.setLong(i++, upper());
            query.setString(i++, world);
            if (machine != null) query.setString(i++, machine);
            if (segment < 0) query.setLong(i++, -segment);
            if (ids != null) query.setString(i, ids);
            collect(query, false);
        }
    }

    private long upper() { return before == null ? to : before.at + 1; }

    private void observations(String ids, String machine) throws SQLException {
        String text = "SELECT e.observed_at,0,-e.id,0,NULL,e.machine_id,e.recipe_id,e.recipe_sequence,b.entries,b.payload"
            + " FROM machine_state_events e JOIN machines m ON m.machine_id=e.machine_id"
            // 同一机器、同一轮次的加工段遇到缺口即断开。先用序号索引定位最近一块，避免扫描整台机器。
            + " LEFT JOIN recipe_blocks b ON b.id=(SELECT x.id FROM recipe_blocks x"
            + " WHERE x.machine_key=(SELECT id FROM recipe_machines WHERE machine_id=e.machine_id AND world_id=m.world_id)"
            + " AND x.run_id=e.run_id AND x.last_sequence>=e.recipe_sequence ORDER BY x.last_sequence LIMIT 1)"
            + " AND b.first_sequence<=e.recipe_sequence AND b.last_at>=? AND (b.run_id<? OR e.recipe_sequence<=?)"
            + " WHERE e.observed_at>=? AND e.observed_at<? AND e.id<=? AND m.world_id=?"
            + (machine == null ? "" : " AND e.machine_id=?")
            + (ids == null ? "" : " AND e.recipe_id IN (SELECT value FROM json_each(?))")
            + " AND e.recipe_id IS NOT NULL AND e.availability='LOADED' AND e.activity='RUNNING'"
            + (migrating ? " AND NOT EXISTS (SELECT 1 FROM recipe_runs r WHERE r.run_id=e.run_id"
                + " AND r.sequence=e.recipe_sequence AND r.started_at>=?)" : "")
            + " AND (b.id IS NULL OR b.first_at<?)"
            + " ORDER BY e.observed_at DESC";
        try (PreparedStatement query = sql.prepareStatement(text)) {
            int i = 1;
            query.setLong(i++, cutoff);
            query.setLong(i++, currentRun);
            query.setLong(i++, maxSequence);
            query.setLong(i++, newest.size() > limit ? Math.max(from, newest.element().at) : from);
            query.setLong(i++, upper());
            query.setLong(i++, maxObservation);
            query.setString(i++, world);
            if (machine != null) query.setString(i++, machine);
            if (ids != null) query.setString(i++, ids);
            if (migrating) query.setLong(i++, cutoff);
            query.setLong(i, cutoff);
            collect(query, true);
        }
    }

    private void collect(PreparedStatement query, boolean observations) throws SQLException {
        try (ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                if (fullBefore(rows.getLong(1))) break;
                if (observations && rows.getInt(9) > 0 && retained(rows)) continue;
                Entry row = new Entry(rows.getLong(1), rows.getLong(2), rows.getLong(3));
                row.identify(rows);
                offer(row);
            }
        }
    }

    // 保留线穿过物理块时，已过期的提交可以显示旧观测，其余提交仍需精确去重。
    private boolean retained(ResultSet rows) throws SQLException {
        long sequence = rows.getLong(8);
        try {
            int count = rows.getInt(9);
            buffer.decode(rows.getBytes(10), count);
            for (int i = 0; i < count; i++) {
                if (buffer.sequences[i] == sequence) return buffer.times[i] >= cutoff;
            }
        } catch (IOException ex) {
            page.addProperty("hasCorruption", true);
            page.addProperty("hasGaps", true);
        }
        return false;
    }

    // 只解析入选当前页的身份；块去重仍使用提交时的原始机器编号。
    private Map<String, String> aliases() throws SQLException {
        if (newest.isEmpty()) return Collections.emptyMap();
        JsonArray ids = new JsonArray();
        for (Entry row : newest) ids.add(row.machineId);
        Map<String, String> aliases = new HashMap<>();
        try (PreparedStatement query = sql.prepareStatement(
            "SELECT old_id,current_id FROM machine_identity WHERE old_id IN (SELECT value FROM json_each(?))"
                + " AND world_id=? AND current_id IS NOT NULL")) {
            query.setString(1, ids.toString());
            query.setString(2, world);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) aliases.put(rows.getString(1), rows.getString(2));
            }
        }
        return aliases;
    }

    private void render(PreparedStatement lookup) throws SQLException, IOException {
        JsonArray items = new JsonArray();
        page.add("items", items);
        Map<String, String> aliases = aliases();
        List<Entry> rows = new ArrayList<>(newest);
        rows.sort(ORDER.reversed());
        int remaining = MonitorHistory.MAX_HISTORY_RECIPE_BYTES;
        Entry tail = null;
        for (int i = 0; i < rows.size(); i++) {
            Entry row = rows.get(i);
            if (items.size() == limit) {
                page.addProperty("nextCursor", cursor(tail));
                break;
            }
            if (!templates.containsKey(row.recipeId)) loadPage(lookup, rows, i);
            Template template = templates.get(row.recipeId);
            if (template == null) throw new SQLException("配方快照缺失");
            if (template.bytes > remaining) {
                page.addProperty("nextCursor", cursor(tail));
                break;
            }
            remaining -= template.bytes;
            tail = row;
            JsonObject item = new JsonObject();
            boolean commit = row.run != 0;
            item.addProperty("id", commit ? row.run + ":" + row.sequence : Long.toString(row.sequence));
            String machineId = aliases.getOrDefault(row.machineId, row.machineId);
            item.addProperty("machineId", machineId);
            if (!machineId.equals(row.machineId)) item.addProperty("originalMachineId", row.machineId);
            item.addProperty("source", commit ? "commit" : "observation");
            item.addProperty("startedAt", row.first);
            item.addProperty("unit", "EU/t");
            item.addProperty("recipeId", row.recipeId);
            item.addProperty("truncated", template.recipe == null);
            if (template.recipe != null) {
                // 输入输出装饰后只读，只有根对象上的并行数属于本次提交。
                JsonObject recipe = new JsonObject();
                for (Map.Entry<String, JsonElement> field : template.recipe.entrySet()) {
                    recipe.add(field.getKey(), field.getValue());
                }
                if (row.parallel > 0) recipe.addProperty("parallel", row.parallel);
                item.add("recipe", recipe);
            }
            if (commit) {
                item.addProperty("segmentId", Long.toString(row.segment));
                item.addProperty("sequence", Long.toString(row.sequence));
                if (grouped) {
                    item.addProperty("id", "segment:" + row.segment);
                    item.addProperty("lastAt", row.at);
                    item.addProperty("count", row.count);
                }
            }
            MachineSnapshot current = live.get(UUID.fromString(machineId));
            boolean same = row.run == currentRun && current != null && current.runSequence == row.sequence;
            boolean stale = same && (current.observedAt < now - 60_000
                || current.availability != MachineSnapshot.Availability.LOADED);
            if (same) item.addProperty("observedAt", current.observedAt);
            item.addProperty("stale", stale);
            item.addProperty("running", same && !stale && current.activity == MachineSnapshot.Activity.RUNNING);
            items.add(item);
        }
    }

    private void loadPage(PreparedStatement lookup, List<Entry> rows, int start) throws SQLException, IOException {
        // 单批最多额外预读一页的字节预算，避免大量超长配方挤占读线程内存。
        int capacity = MonitorHistory.MAX_HISTORY_RECIPE_BYTES / MonitorHistory.MAX_ONE_RECIPE_BYTES;
        LinkedHashSet<String> missing = new LinkedHashSet<>();
        for (int i = start; i < Math.min(rows.size(), limit) && missing.size() < capacity; i++) {
            String id = rows.get(i).recipeId;
            if (!templates.containsKey(id)) missing.add(id);
        }
        JsonArray ids = new JsonArray();
        for (String id : missing) ids.add(id);
        lookup.setString(2, ids.toString());
        try (ResultSet result = lookup.executeQuery()) {
            while (result.next()) templates.put(result.getString(1), load(result));
        }
    }

    private static final class Entry {
        long at;
        long first;
        long count = 1;
        long sequence;
        final long run;
        long segment;
        int parallel;
        String machineId;
        String recipeId;

        Entry(long at, long run, long sequence) {
            this.at = at;
            this.first = at;
            this.run = run;
            this.sequence = sequence;
        }

        int compare(long time, long runId, long seq) {
            if (at != time) return Long.compare(at, time);
            return run != runId ? Long.compare(run, runId) : Long.compare(sequence, seq);
        }

        void identify(ResultSet rows) throws SQLException {
            segment = rows.getLong(4);
            parallel = rows.getInt(5);
            machineId = rows.getString(6);
            recipeId = rows.getString(7);
        }
    }
}
