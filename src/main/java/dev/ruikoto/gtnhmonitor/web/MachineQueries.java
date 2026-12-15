package dev.ruikoto.gtnhmonitor.web;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.web.DashboardApi.BadRequest;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend.Response;

/** 对不可变机器快照提供分页和基本筛选，不访问游戏世界。 */
final class MachineQueries {

    private static final Gson GSON = new Gson();
    private static final Logger LOG = LogManager.getLogger("GTNH Monitor Assets");
    private final DashboardBackend backend;
    private Collection<?> indexedSource;
    private DisplayAssets indexedAssets;
    private volatile boolean assetErrorReported;
    private Map<String, JsonObject> indexed = new LinkedHashMap<>();

    private List<JsonObject> sorted = new ArrayList<>();
    private JsonObject counts;
    private final FleetPages pages = new FleetPages();

    MachineQueries(DashboardBackend backend) {
        this.backend = backend;
    }

    synchronized Response fleet(Map<String, String> query) throws BadRequest, IOException {
        index();
        return pages.page(query, sorted, counts);
    }

    synchronized JsonObject overview() {
        index();
        return counts;
    }

    private static JsonObject overview(Collection<JsonObject> rows) {
        int discovered = 0;
        int loaded = 0;
        int unloaded = 0;
        int running = 0;
        int faulted = 0;
        long observedAt = 0;
        for (JsonObject row : rows) {
            observedAt = Math.max(observedAt, number(row, "observedAt"));
            if (matches(row, "availability", "removed")) continue;
            discovered++;
            if (matches(row, "availability", "loaded")) loaded++;
            if (matches(row, "availability", "unloaded")) unloaded++;
            if (matches(row, "activity", "running") && matches(row, "availability", "loaded")) running++;
            if (matches(row, "activity", "faulted") || !string(row, "faultKind").isEmpty()) faulted++;
        }
        JsonObject result = new JsonObject();
        result.addProperty("discovered", discovered);
        result.addProperty("loaded", loaded);
        result.addProperty("unloaded", unloaded);
        result.addProperty("running", running);
        result.addProperty("faulted", faulted);
        result.addProperty("updatedAt", observedAt);
        return result;
    }

    JsonObject find(UUID id) {
        JsonObject detailed = backend.machineDetail(id);
        if (detailed != null) {
            JsonObject owned = detailed.deepCopy();
            DisplayAssets assets = backend.assets();
            if (assets != null) decorate(assets, owned);
            return owned;
        }
        return index().get(id.toString());
    }

    synchronized Object search(Map<String, String> query) throws BadRequest, IOException {
        if (query.size() <= 3 && "id".equals(query.getOrDefault("sort", "id"))
            && query.keySet().stream().allMatch(k -> k.equals("limit") || k.equals("sort") || k.equals("after"))) {
            index();
            int size = pageSize(query.getOrDefault("limit", "100"));
            String after = query.getOrDefault("after", "");
            int low = 0, high = sorted.size();
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (string(sorted.get(mid), "machineId").compareTo(after) <= 0) low = mid + 1;
                else high = mid;
            }
            int start = low;
            if ((size == 100 || size == 200 || size == 500 || size == 1000) && start % size == 0) {
                return pages.legacy(size + ":" + start, () -> page(sorted, start, size));
            }
            return page(sorted, start, size);
        }
        return filtered(query);
    }

    private JsonObject filtered(Map<String, String> query) throws BadRequest {
        String text = normalized(query.getOrDefault("q", ""));
        String dimension = normalized(query.getOrDefault("dimension", ""));
        String activity = normalized(query.getOrDefault("activity", ""));
        String availability = normalized(query.getOrDefault("availability", ""));
        String kind = normalized(query.getOrDefault("energyKind", ""));
        String group = normalized(query.getOrDefault("groupId", ""));
        String type = normalized(query.getOrDefault("machineClass", ""));
        String capability = normalized(query.getOrDefault("capability", ""));
        Map<String, JsonObject> allMachines = index();
        List<JsonObject> rows = new ArrayList<>();
        for (JsonObject row : allMachines.values()) {
            if (!matches(row, "dimension", dimension) || !matches(row, "activity", activity)
                || !matches(row, "availability", availability) || !matches(row, "energyKind", kind)
                || !matches(row, "groupId", group) || !matches(row, "machineClass", type)
                || !matches(row, "dataQuality", capability)) continue;
            if (!text.isEmpty() && !searchText(row).contains(text)) continue;
            rows.add(row);
        }
        String sort = query.getOrDefault("sort", "id");
        Comparator<JsonObject> byId = Comparator.comparing(row -> string(row, "machineId"));
        Comparator<JsonObject> order;
        switch (sort) {
            case "id": order = byId; break;
            case "name":
                order = Comparator.comparing(MachineQueries::displayName, String.CASE_INSENSITIVE_ORDER).thenComparing(byId);
                break;
            case "recent":
                order = Comparator.comparingLong((JsonObject row) -> number(row, "observedAt")).reversed().thenComparing(byId);
                break;
            case "status":
                order = Comparator.comparing((JsonObject row) -> string(row, "activity")).thenComparing(byId);
                break;
            default: throw new BadRequest("未知的机器排序");
        }
        rows.sort(order);
        int pageSize = pageSize(query.getOrDefault("limit", "100"));
        String after = query.getOrDefault("after", "");
        int start = 0;
        if (!after.isEmpty()) {
            if (sort.equals("id")) {
                // 按 UUID 排序时，即使上一页的末项被移除也能接着读。
                while (start < rows.size() && string(rows.get(start), "machineId").compareTo(after) <= 0) start++;
            } else {
                // 筛选条件可能在两页之间不再匹配末项，仍从全部快照取得它的排序位置。
                JsonObject cursor = allMachines.get(after);
                if (cursor == null) throw new BadRequest("分页游标已失效，请从第一页重新查询");
                while (start < rows.size() && order.compare(rows.get(start), cursor) <= 0) start++;
            }
        }
        return page(rows, start, pageSize);
    }

    private static JsonObject page(List<JsonObject> rows, int start, int pageSize) {
        int end = Math.min(rows.size(), start + pageSize);
        JsonArray items = new JsonArray();
        for (int i = start; i < end; i++) items.add(summary(rows.get(i)));
        JsonObject page = new JsonObject();
        page.add("items", items);
        page.addProperty("total", rows.size());
        if (end < rows.size()) page.addProperty("nextCursor", string(rows.get(end - 1), "machineId"));
        return page;
    }

    private static JsonObject summary(JsonObject full) {
        if (!full.has("recipe") && !full.has("pendingOutputs") && !full.has("currentRun")) return full;
        JsonObject row = new JsonObject();
        for (Map.Entry<String, JsonElement> field : full.entrySet()) {
            String key = field.getKey();
            if (!key.equals("recipe") && !key.equals("currentRun") && !key.equals("pendingOutputs")) {
                row.add(key, field.getValue());
            }
        }
        JsonElement recipe = full.get("recipe");
        if (recipe != null && recipe.isJsonObject()) {
            JsonObject value = recipe.getAsJsonObject();
            String name = string(value, "name");
            JsonElement outputs = value.get("outputs");
            if (name.isEmpty() && outputs != null && outputs.isJsonArray() && outputs.getAsJsonArray().size() > 0) {
                JsonElement first = outputs.getAsJsonArray().get(0);
                if (first.isJsonObject()) {
                    JsonObject item = first.getAsJsonObject();
                    name = string(item, "displayName");
                    if (name.isEmpty()) name = string(item, "registryId");
                }
            }
            if (!name.isEmpty()) row.addProperty("recipeSummary", name);
            row.addProperty("hasRecipe", true);
        }
        return row;
    }

    private synchronized Map<String, JsonObject> index() {
        Collection<?> rows = backend.machines();
        DisplayAssets assets = backend.assets();
        if (rows == indexedSource && assets == indexedAssets) return indexed;
        if (assets != indexedAssets) assetErrorReported = false;
        Map<String, JsonObject> rebuilt = new LinkedHashMap<>();
        boolean loadAssets = assets != null;
        for (Object row : rows) {
            JsonElement tree = row instanceof JsonObject
                ? (loadAssets ? ((JsonObject) row).deepCopy() : (JsonObject) row) : GSON.toJsonTree(row);
            if (tree.isJsonObject()) {
                JsonObject object = tree.getAsJsonObject();
                String id = string(object, "machineId");
                if (id.length() != 36) continue;
                if (loadAssets) loadAssets = decorate(assets, object);
                rebuilt.put(id, object);
            }
        }
        List<JsonObject> ordered = new ArrayList<>(rebuilt.size());
        for (JsonObject entry : rebuilt.values()) ordered.add(summary(entry));
        ordered.sort(Comparator.comparing(row -> string(row, "machineId")));
        pages.advance(sorted, ordered);
        sorted = ordered;
        counts = overview(ordered);
        indexed = rebuilt;
        indexedSource = rows;
        indexedAssets = assets;
        return indexed;
    }

    private boolean decorate(DisplayAssets assets, JsonObject machine) {
        try {
            assets.decorate(machine);
            return true;
        } catch (IOException ex) {
            if (!assetErrorReported) {
                assetErrorReported = true;
                LOG.warn("显示包无法查询，继续展示服务端的原始名称", ex);
            }
            return false;
        }
    }

    private static int pageSize(String value) throws BadRequest {
        try {
            int number = Integer.parseInt(value);
            if (number < 1 || number > 1000) throw new BadRequest("每页最多 1000 行");
            return number;
        } catch (NumberFormatException ex) {
            throw new BadRequest("分页参数无效");
        }
    }

    private static boolean matches(JsonObject row, String name, String expected) {
        return expected.isEmpty() || normalized(string(row, name)).equals(expected);
    }

    private static String searchText(JsonObject row) {
        return normalized(displayName(row) + " " + string(row, "name") + " " + string(row, "alias") + " " + string(row, "machineClass")
            + " " + string(row, "x") + " " + string(row, "y") + " " + string(row, "z")
            + " " + string(row, "x") + "," + string(row, "y") + "," + string(row, "z"));
    }

    private static String displayName(JsonObject row) {
        JsonElement display = row.get("display");
        String name = display != null && display.isJsonObject() ? string(display.getAsJsonObject(), "name") : "";
        return name.isEmpty() ? string(row, "name") : name;
    }

    private static String normalized(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String string(JsonObject row, String key) {
        JsonElement value = row.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static long number(JsonObject row, String key) {
        JsonElement value = row.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() ? value.getAsLong() : 0;
    }
}
