package dev.ruikoto.gtnhmonitor.web;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.web.DashboardApi.BadRequest;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend.Response;

/** 由 MachineQueries 的索引锁保护。目录按 UUID 排序，实时页按目录位置对齐，不保存玩家信息。 */
final class FleetPages {

    private static final int PAGE = 1000;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Set<String> STATE = new HashSet<>(Arrays.asList(
        "availability", "activity", "enabled", "formed", "progress", "maxProgress", "observedAt",
        "removedAt", "parallel", "runSequence", "energyPerTick", "consumptionPerTick", "faultKind",
        "dataQuality", "hasRecipe", "recipeSummary"));
    private final String session = UUID.randomUUID().toString();
    private final LinkedHashMap<String, SharedJson> cache = new LinkedHashMap<>(16, .75f, true);
    // 续页按发布顺序回收，单独计入同一预算。不能让首屏目录和旧版查询驱逐同代的下一页。
    private final LinkedHashMap<String, SharedJson.Packed> continuations = new LinkedHashMap<>();
    private int packedBytes;
    private int bytes;
    private long generation;
    private String catalog;
    private String snapshot;
    private boolean published;

    void advance(List<JsonObject> previous, List<JsonObject> rows) {
        snapshot = session + "-" + (++generation);
        boolean changed = catalog == null || !sameCatalog(previous, rows);
        if (changed) catalog = snapshot;
        if (changed || rows.size() <= PAGE) {
            cache.clear();
            continuations.clear();
            packedBytes = 0;
            bytes = 0;
        }
        published = false;
    }

    private static boolean sameCatalog(List<JsonObject> old, List<JsonObject> rows) {
        if (old.size() != rows.size()) return false;
        for (int i = 0; i < rows.size(); i++) {
            JsonObject left = old.get(i), right = rows.get(i);
            for (Map.Entry<String, JsonElement> field : left.entrySet()) {
                String key = field.getKey();
                if (!STATE.contains(key) && !Objects.equals(field.getValue(), right.get(key))) return false;
            }
            for (String key : right.keySet()) {
                if (!STATE.contains(key) && !left.has(key)) return false;
            }
        }
        return true;
    }

    Response page(Map<String, String> query, List<JsonObject> rows, JsonObject overview)
        throws BadRequest, IOException {
        String cursor = query.getOrDefault("cursor", "");
        boolean full = !catalog.equals(query.get("catalog"));
        int offset = 0;
        String version = snapshot;
        if (!cursor.isEmpty()) {
            int split = cursor.indexOf('.');
            if (split <= 0) throw new BadRequest("机器分页游标无效");
            version = cursor.substring(0, split);
            try {
                offset = Integer.parseInt(cursor.substring(split + 1));
            } catch (NumberFormatException ex) {
                throw new BadRequest("机器分页游标无效");
            }
            if (offset <= 0 || offset % PAGE != 0) throw new BadRequest("机器分页游标无效");
        }
        // 只在实际订阅时生成。预留后续状态页，翻页期间发生新采样仍可读到同一代数据。
        if (!published && cursor.isEmpty()) {
            for (int start = PAGE; start < rows.size(); start += PAGE) {
                SharedJson.Packed packed = new SharedJson.Packed(statePage(rows, overview, start));
                SharedJson.Packed old = continuations.put(snapshot + "." + start, packed);
                packedBytes += packed.bytes.length - (old == null ? 0 : old.bytes.length);
                while (packedBytes > MAX_BYTES / 2 || continuations.size() > 256) {
                    packedBytes -= continuations.remove(continuations.keySet().iterator().next()).bytes.length;
                }
                trim();
            }
            published = true;
        }
        String key = version + "." + offset;
        SharedJson cached = cache.get(full ? "full:" + key : key);
        if (cached != null) return Response.ok(cached);
        if (offset > 0 && offset >= rows.size()) return expired();
        SharedJson state = cache.get(key);
        if (state == null) {
            SharedJson.Packed packed = continuations.get(key);
            if (packed != null) state = put(key, new SharedJson(packed));
            else if (version.equals(snapshot)) state = statePage(rows, overview, offset);
            else return expired();
        }
        if (!full) return Response.ok(state);
        JsonArray entries = new JsonArray();
        for (int i = offset; i < Math.min(offset + PAGE, rows.size()); i++) {
            JsonObject entry = new JsonObject();
            for (Map.Entry<String, JsonElement> field : rows.get(i).entrySet()) {
                if (!STATE.contains(field.getKey())) entry.add(field.getKey(), field.getValue());
            }
            entries.add(entry);
        }
        return Response.ok(put("full:" + key, new SharedJson(state, entries)));
    }

    private SharedJson statePage(List<JsonObject> rows, JsonObject overview, int offset) throws IOException {
        int end = Math.min(offset + PAGE, rows.size());
        JsonObject body = new JsonObject();
        body.addProperty("catalogVersion", catalog);
        body.addProperty("snapshotVersion", snapshot);
        body.addProperty("offset", offset);
        body.addProperty("total", rows.size());
        body.add("overview", overview);
        JsonArray states = new JsonArray();
        for (int i = offset; i < end; i++) {
            JsonObject record = new JsonObject();
            JsonObject row = rows.get(i);
            for (String key : STATE) {
                JsonElement value = row.get(key);
                if (value != null) record.add(key, value);
            }
            states.add(record);
        }
        body.add("states", states);
        if (end < rows.size()) body.addProperty("nextCursor", snapshot + "." + end);
        return put(snapshot + "." + offset, new SharedJson(body));
    }

    private static Response expired() {
        JsonObject error = new JsonObject();
        error.addProperty("code", "snapshot_expired");
        error.addProperty("message", "机器快照已更新，请从首页重新获取");
        return new Response(409, error);
    }

    SharedJson legacy(String key, java.util.function.Supplier<JsonObject> body) throws IOException {
        String id = "legacy:" + snapshot + ":" + key;
        SharedJson result = cache.get(id);
        return result != null ? result : put(id, new SharedJson(body.get()));
    }

    private SharedJson put(String key, SharedJson value) {
        // 预留同等大小给按需生成的压缩副本。
        int cost = value.raw.length * 2;
        if (cost > MAX_BYTES) return value;
        SharedJson old = cache.put(key, value);
        if (old != null) bytes -= old.raw.length * 2;
        bytes += cost;
        trim();
        return value;
    }

    private void trim() {
        while (bytes + packedBytes > MAX_BYTES || cache.size() > 256) {
            String eldest = cache.keySet().iterator().next();
            bytes -= cache.remove(eldest).raw.length * 2;
        }
    }
}
