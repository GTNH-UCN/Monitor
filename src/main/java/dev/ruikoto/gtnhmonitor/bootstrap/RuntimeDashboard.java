package dev.ruikoto.gtnhmonitor.bootstrap;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.qq.QqService;
import dev.ruikoto.gtnhmonitor.qq.QqStore;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import dev.ruikoto.gtnhmonitor.storage.EnergyQuery;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;
import dev.ruikoto.gtnhmonitor.storage.RecipeQuery;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend;

/** 将身份认证后的 HTTP 请求转成后台查询，不触碰 Minecraft 对象。 */
final class RuntimeDashboard implements DashboardBackend {

    private static final Gson JSON = new Gson();
    private static final Logger LOG = LogManager.getLogger("GTNH Monitor Assets");
    private final MonitorRuntime runtime;
    private final String faultEpoch = UUID.randomUUID().toString();
    private final RecipeQuery.SearchIndex recipeSearch = new RecipeQuery.SearchIndex();
    private final Map<List<?>, TrendRequest> trends = new LinkedHashMap<>();
    private Collection<JsonObject> published = Collections.emptyList();
    private long publishedAt;
    private long publishedGeneration = -1;

    RuntimeDashboard(MonitorRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public synchronized Collection<?> machines() {
        long now = System.nanoTime();
        long generation = runtime.generation();
        if (publishedGeneration == generation || publishedAt != 0 && now - publishedAt < TimeUnit.MILLISECONDS.toNanos(750)) {
            return published;
        }
        List<JsonObject> rows = new ArrayList<>(runtime.live().size());
        for (MachineSnapshot machine : runtime.live().values()) {
            rows.add(project(machine, false));
        }
        published = Collections.unmodifiableList(rows);
        publishedAt = now;
        publishedGeneration = generation;
        return published;
    }

    @Override
    public JsonObject machineDetail(UUID id) {
        MachineSnapshot machine = runtime.live().get(runtime.currentId(id));
        return machine == null ? null : project(machine, true);
    }

    private JsonObject project(MachineSnapshot machine, boolean detail) {
        JsonObject json = new JsonObject();
        json.addProperty("machineId", machine.machineId.toString());
        if (detail) {
            List<UUID> prior = runtime.priorIds(machine.machineId);
            if (!prior.isEmpty()) json.add("previousMachineIds", JSON.toJsonTree(prior));
        }
        json.addProperty("worldId", machine.worldId.toString());
        json.addProperty("dimension", machine.dimension);
        json.addProperty("x", machine.x);
        json.addProperty("y", machine.y);
        json.addProperty("z", machine.z);
        json.addProperty("metaId", machine.metaId);
        json.addProperty("modelKey", "meta:" + machine.metaId);
        json.addProperty("name", machine.name);
        MachineType type = runtime.machineType(machine.metaId);
        json.addProperty("localNameKey", type == null ? null : type.localNameKey);
        json.addProperty("machineTypeKey", type == null ? "meta:" + machine.metaId : type.key);
        json.addProperty("machineTypeName", type == null || type.name == null ? machine.name : type.name);
        if (type != null) json.addProperty("consumptionPerTick", type.consumption(machine));
        json.addProperty("machineClass", machine.machineClass);
        json.addProperty("availability", machine.availability.name());
        json.addProperty("activity", machine.activity.name());
        json.addProperty("enabled", machine.enabled);
        json.addProperty("formed", machine.formed);
        json.addProperty("energyKind", machine.energyKind.name());
        if (machine.voltageTier != null) json.addProperty("voltageTier", machine.voltageTier);
        json.addProperty("progress", machine.progress);
        json.addProperty("maxProgress", machine.maxProgress);
        json.addProperty("observedAt", machine.observedAt);
        if (machine.removedAt != null) json.addProperty("removedAt", machine.removedAt);
        json.addProperty("parallel", machine.parallel);
        json.addProperty("runSequence", machine.runSequence);
        if (machine.energyPerTick != null) json.addProperty("energyPerTick", machine.energyPerTick.toString());
        if (detail && machine.pendingOutputs != null && !machine.pendingOutputs.isEmpty()) {
            json.add("pendingOutputs", JSON.toJsonTree(machine.pendingOutputs));
        }
        MonitorHistory.Labels label = runtime.labels().get(machine.machineId);
        if (label != null) {
            json.addProperty("alias", label.alias);
            json.addProperty("groupId", label.groupId == null ? null : label.groupId.toString());
            json.addProperty("notes", label.notes);
        }
        json.addProperty("dataQuality", machine.recipe != null ? "complete"
            : machine.availability == MachineSnapshot.Availability.LOADED ? "partial" : "stale");
        if (machine.recipe != null) {
            json.addProperty("hasRecipe", true);
            if (!machine.recipe.outputs.isEmpty()) json.addProperty("recipeSummary", machine.recipe.outputs.get(0).name);
            if (detail) {
                JsonObject recipe = JSON.toJsonTree(machine.recipe).getAsJsonObject();
                recipe.addProperty("parallel", machine.parallel);
                for (String field : new String[] {"inputs", "outputs"}) {
                    for (JsonElement resource : recipe.getAsJsonArray(field)) {
                        JsonObject row = resource.getAsJsonObject();
                        row.addProperty("displayName", row.get("name").getAsString());
                        row.addProperty("type", row.get("kind").getAsString());
                    }
                }
                json.add("recipe", recipe);
            }
        }
        Set<Kind> kinds = runtime.openKinds(machine.machineId);
        if (!kinds.isEmpty()) json.addProperty("faultKind", kinds.iterator().next().name());
        return json;
    }

    @Override
    public DisplayAssets assets() {
        return runtime.assets();
    }

    @Override
    public URI publicOrigin() {
        MonitorConfig config = runtime.config();
        return config == null ? null : config.publicOrigin;
    }

    @Override
    public boolean isQqBound(UUID playerId) throws IOException {
        if (playerId == null) return false;
        String app = currentQqAppId();
        if (app == null) return false;
        try {
            return runtime.read(sql -> QqStore.isBound(sql, app, playerId));
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("检查 QQ 绑定状态失败", ex);
        }
    }

    @Override
    public boolean isQqEnabled() {
        MonitorConfig config = runtime.config();
        return config != null && config.qq.enabled && config.qq.appId != null && !config.qq.appId.isEmpty();
    }

    private String currentQqAppId() {
        String applied = runtime.qq().appliedAccount();
        if (applied != null && !applied.isEmpty()) return applied;
        MonitorConfig config = runtime.config();
        return config != null && config.qq.appId != null && !config.qq.appId.isEmpty() ? config.qq.appId : null;
    }

    @Override
    public Response handle(Request request) throws IOException {
        try {
            if (request.path.equals("/audit")) return audit(request, false);
            if (request.path.startsWith("/admin")) return admin(request);
            if (request.path.equals("/hidden") || request.path.startsWith("/me/hidden")) return hidden(request);
            if (request.path.startsWith("/alert-rules")) return alertRules(request);
            if (request.path.startsWith("/me/qq")) return qq(request);
            if (request.path.equals("/me/location")) return location(request);
            if (request.path.startsWith("/me/favorites")) return favorites(request);
            if (request.path.startsWith("/faults")) return faults(request);
            if (request.path.startsWith("/groups") || request.path.startsWith("/silences")) return organization(request);
            if (request.path.equals("/machines/batch")) return batch(request);
            if (request.path.matches("/machines/[^/]+/history")) {
                if (!request.method.equals("GET")) return method("GET");
                long now = System.currentTimeMillis();
                long[] range = range(request, now, TimeUnit.HOURS.toMillis(1));
                Long[] cursor = cursor(request.query.get("cursor"));
                return Response.ok(runtime.read(sql -> MonitorHistory.history(sql, uuidPart(request, 2), range[0],
                    range[1], limit(request), cursor[0], cursor[1])));
            }
            if (request.path.matches("/machines/[^/]+/labels")) {
                if (!request.method.equals("PATCH")) return method("PATCH");
                UUID requested = uuidPart(request, 2);
                return sharedWrite(request, sql -> {
                    requireBoundAccount(sql, request);
                    // 排队期间可能换号或被其他人编辑。身份解析、原值校验与写入使用同一事务。
                    UUID id = MonitorHistory.canonicalId(sql, requested);
                    if (request.body.has("expectedLabels") && !labelsMatch(sql, id, request.body.get("expectedLabels"))) {
                        return error(409, "labels_conflict", "机器资料已变更，请核对最新内容后再保存");
                    }
                    return Response.ok(MonitorHistory.setLabels(sql, id,
                        string(request.body, "alias", null), optionalLong(request.body, "groupId"),
                        string(request.body, "notes", null), request.player.accountId, System.currentTimeMillis()));
                });
            }
            if (request.path.matches("/machines/[^/]+/teleport")) {
                if (!request.method.equals("POST")) return method("POST");
                requireBoundAccountRead(request);
                if (!request.body.entrySet().isEmpty()) {
                    return error(400, "invalid_input", "传送请求不需要提交坐标或玩家");
                }
                MachineTeleport teleports = runtime.teleports();
                if (teleports == null) throw MachineTeleport.unavailable();
                return Response.ok(MonitorRuntime.await(teleports.enqueue(request.player, runtime.currentId(uuidPart(request, 2)))));
            }
            if (request.path.equals("/recipes")) {
                if (!request.method.equals("GET")) return method("GET");
                long now = System.currentTimeMillis();
                long[] range = range(request, now, TimeUnit.HOURS.toMillis(1));
                String machine = request.query.getOrDefault("machineId", "");
                UUID id = machine.isEmpty() ? null : parseUuid(machine);
                return Response.ok(runtime.read(sql -> RecipeQuery.query(sql, runtime.worldId(), id, now,
                    range[0], range[1], limit(request), request.query.getOrDefault("cursor", ""),
                    request.query.getOrDefault("q", ""), runtime.assets(), runtime.databaseRunId(), runtime.live(),
                    request.query.getOrDefault("view", "runs"), request.query.getOrDefault("segmentId", ""),
                    request.query.getOrDefault("recipeId", ""), runtime.config().recipeRetentionDays, recipeSearch)));
            }
            if (request.path.equals("/statistics/energy")) {
                if (!request.method.equals("GET")) return method("GET");
                long now = System.currentTimeMillis();
                long end = queryLong(request, "to", now - now % 10_000);
                long start = queryLong(request, "from", Math.max(0, end - TimeUnit.HOURS.toMillis(1)));
                if (runtime.worldId() == null) return error(503, "world_unavailable", "监控世界尚未就绪");
                return trend(new EnergyQuery(runtime.worldId(), now, start, end, request.query));
            }
            if (request.path.equals("/statistics")) {
                if (!request.method.equals("GET")) return method("GET");
                long[] range = range(request, System.currentTimeMillis(), TimeUnit.DAYS.toMillis(7));
                MonitorHistory.Statistics statistics = runtime.read(sql ->
                    MonitorHistory.statistics(sql, range[0], range[1], limit(request)));
                JsonObject result = JSON.toJsonTree(statistics).getAsJsonObject();
                JsonArray ranks = result.getAsJsonArray("machineRanks");
                for (int i = 0; i < statistics.machineRanks.size(); i++) {
                    MonitorHistory.Rank rank = statistics.machineRanks.get(i);
                    JsonObject row = ranks.get(i).getAsJsonObject();
                    row.addProperty("machinePresent", runtime.live().containsKey(rank.machineId));
                    String original = rank.displayMetaId != null
                        ? displayName(rank.displayMetaId, rank.originalName)
                        : rank.originalName;
                    String formatted = MonitorRuntime.formatMachineName(rank.alias, original);
                    if (!formatted.isEmpty()) row.addProperty("name", formatted);
                }
                return Response.ok(result);
            }
            return null;
        } catch (DashboardAuth.Failure ex) {
            throw ex;
        } catch (MachineTeleport.Rejected ex) {
            return error(ex.status, ex.code, ex.getMessage());
        } catch (SessionExpired | QqService.StaleSession ex) {
            return error(401, "login_required", "会话已失效，请重新登录");
        } catch (BindingRequired ex) {
            return error(403, "account_binding_required", ex.getMessage());
        } catch (RuleOwnerRequired ex) {
            return error(403, "rule_owner_required", "仅规则创建者或管理员可以将全员规则改为个人规则");
        } catch (AdminRequired | SecurityException ex) {
            return error(403, "admin_required", "需要独立监控管理员权限");
        } catch (IllegalArgumentException ex) {
            return error(400, "invalid_input", ex.getMessage());
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("处理监控 API 失败", ex);
        }
    }

    private static final class TrendRequest {
        final CompletableFuture<Response> response = new CompletableFuture<>();
        final long created = System.nanoTime();
    }

    // 最多保留 16 份公共查询，短时间内相同请求只借用一次历史连接。等待和编码都在锁外。
    private Response trend(EnergyQuery query) throws Exception {
        List<?> key = query.key();
        TrendRequest entry;
        boolean owner;
        synchronized (trends) {
            long now = System.nanoTime();
            trends.values().removeIf(item -> now - item.created >= TimeUnit.SECONDS.toNanos(10));
            entry = trends.get(key);
            owner = entry == null;
            if (owner) {
                if (trends.size() >= 16) trends.remove(trends.keySet().iterator().next());
                entry = new TrendRequest();
                trends.put(key, entry);
            }
        }
        if (!owner) return MonitorRuntime.await(entry.response);
        try {
            EnergyQuery.Result energy = runtime.read(query::read);
            for (int i = 0; i < energy.ranking.size(); i++) {
                EnergyQuery.Category category = energy.ranking.get(i);
                if (category.metaId == null) continue;
                MachineType type = runtime.machineType(category.metaId);
                String fallback = type != null && type.modelName != null ? type.modelName : category.key;
                category.name = type != null && type.name != null && category.key.equals(type.key)
                    ? type.name : displayName(category.metaId, fallback);
                if (i < energy.series.size() && energy.series.get(i).key.equals(category.key)) {
                    energy.series.get(i).name = category.name;
                }
            }
            JsonObject body = JSON.toJsonTree(energy).getAsJsonObject();
            DisplayAssets assets = runtime.assets();
            if (assets != null) {
                for (JsonElement category : body.getAsJsonArray("ranking")) {
                    assets.decorate(category.getAsJsonObject());
                }
            }
            Response response = Response.shared(body);
            entry.response.complete(response);
            return response;
        } catch (Exception | Error ex) {
            entry.response.completeExceptionally(ex);
            synchronized (trends) { trends.remove(key, entry); }
            throw ex;
        }
    }

    private static boolean labelsMatch(java.sql.Connection sql, UUID id, JsonElement expected) throws java.sql.SQLException {
        if (!expected.isJsonObject()) throw new IllegalArgumentException("原机器资料无效");
        JsonObject before = expected.getAsJsonObject();
        if (!before.has("alias") || !before.has("groupId") || !before.has("notes")) {
            throw new IllegalArgumentException("请同时核对原别名、分组和备注");
        }
        try (var query = sql.prepareStatement("SELECT 1 FROM machines LEFT JOIN machine_labels USING(machine_id)"
            + " WHERE machine_id=? AND alias IS ? AND machine_labels.group_id IS ? AND notes IS ?")) {
            query.setString(1, id.toString());
            query.setString(2, string(before, "alias", null));
            query.setObject(3, groupId(before.get("groupId")));
            query.setString(4, string(before, "notes", null));
            try (var result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    private Response batch(Request request) throws Exception {
        if (!request.method.equals("POST")) return method("POST");
        JsonObject body = request.body;
        for (Map.Entry<String, JsonElement> entry : body.entrySet()) {
            switch (entry.getKey()) {
                case "ids": case "groupId": case "newGroup": case "notes": case "favorite":
                case "expectedGroupIds": case "expectedFavorites": case "expectedNotes":
                    break;
                default: throw new IllegalArgumentException("不支持的批量编辑字段");
            }
        }
        if (!body.has("ids") || !body.get("ids").isJsonArray()) throw new IllegalArgumentException("请选择机器");
        JsonArray ids = body.getAsJsonArray("ids");
        if (ids.size() < 1 || ids.size() > 1000) throw new IllegalArgumentException("每批需选择 1 至 1000 台机器");
        Set<UUID> machines = new LinkedHashSet<>();
        for (JsonElement value : ids) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("机器标识格式无效");
            }
            UUID id = parseUuid(value.getAsString());
            if (!id.toString().equalsIgnoreCase(value.getAsString())) throw new IllegalArgumentException("机器标识格式无效");
            if (!machines.add(id)) throw new IllegalArgumentException("不能重复选择机器 " + id);
        }
        boolean regroup = body.has("newGroup") || body.has("groupId");
        String newGroup = string(body, "newGroup", "").trim();
        if (body.has("newGroup") && (body.has("groupId") || newGroup.isEmpty())) {
            throw new IllegalArgumentException("请指定新分组名称或已有分组");
        }
        Long target = groupId(body.get("groupId"));
        Boolean favorite = body.has("favorite") ? bool(body, "favorite") : null;
        String notes = string(body, "notes", "").trim();
        if (body.has("notes") && notes.isEmpty()) throw new IllegalArgumentException("追加备注不能为空");
        if (!regroup && favorite == null && notes.isEmpty()) throw new IllegalArgumentException("请选择修改内容");
        String expectedNotes = string(body, "expectedNotes", "");
        if (notes.isEmpty() ? body.has("expectedNotes") : !expectedNotes.matches("[0-9a-f]{1,16}")) {
            throw new IllegalArgumentException("请重新核对所选机器的备注");
        }
        JsonArray groups = expectedValues(body, "expectedGroupIds", ids.size(), regroup);
        JsonArray favorites = expectedValues(body, "expectedFavorites", ids.size(), favorite != null);
        try {
            int count = sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                UUID actor = request.player.accountId;
                long now = System.currentTimeMillis();
                if (!notes.isEmpty() && !expectedNotes.equals(notesVersion(machines, runtime.labels()))) {
                    throw new BatchConflict("原备注已变更，请核对最新内容后重试");
                }
                if (target != null && MonitorHistory.groups(sql).stream().noneMatch(g -> g.id == target)) {
                    throw new BatchConflict("目标分组 " + target + " 已不存在，请重新选择");
                }
                Long group = newGroup.isEmpty() ? target : Long.valueOf(MonitorHistory.createGroup(sql, newGroup, actor, now).id);
                Set<UUID> saved = favorites == null ? Collections.emptySet() : MonitorHistory.favorites(sql, actor);
                int index = 0;
                int changed = 0;
                for (UUID id : machines) {
                    MachineSnapshot machine = runtime.live().get(id);
                    if (machine == null || !machine.worldId.equals(runtime.worldId())
                        || machine.availability == MachineSnapshot.Availability.REMOVED) {
                        throw new BatchConflict("第 " + (index + 1) + " 台机器 " + id + " 已不可用，请重新选择");
                    }
                    String name = "第 " + (index + 1) + " 台「" + machine.name + "」";
                    MonitorHistory.Labels old = runtime.labels().get(id);
                    Long priorGroup = old == null ? null : old.groupId;
                    if (groups != null && !Objects.equals(priorGroup, groupId(groups.get(index)))) {
                        throw new BatchConflict(name + "分组已变更，请核对后重试");
                    }
                    if (favorites != null) {
                        JsonElement before = favorites.get(index);
                        if (!before.isJsonPrimitive() || !before.getAsJsonPrimitive().isBoolean()) {
                            throw new IllegalArgumentException("收藏预览状态无效");
                        }
                        if (saved.contains(id) != before.getAsBoolean()) throw new BatchConflict(name + "收藏已变更，请核对后重试");
                    }
                    index++;
                    // 首次采样可能仍在等待异步入库，先在本事务内确保外键存在。
                    runtime.ensureRuleMachine(machine);
                    boolean edited = !notes.isEmpty() || regroup && !Objects.equals(group, priorGroup);
                    if (edited) {
                        String previous = old == null ? null : old.notes;
                        String next = notes.isEmpty() ? previous : previous == null ? notes : previous + "\n" + notes;
                        try {
                            MonitorHistory.setLabels(sql, id, old == null ? null : old.alias, regroup ? group : priorGroup,
                                next, actor, now);
                        } catch (IllegalArgumentException ex) {
                            throw new IllegalArgumentException(name + ex.getMessage(), ex);
                        }
                    }
                    if (favorite != null && MonitorHistory.setFavorite(sql, actor, id, favorite)) {
                        ActivityLog.record(sql, actor, request.player.username, now, "personal",
                            favorite ? "add_favorite" : "remove_favorite", id.toString(), "done");
                        edited = true;
                    }
                    if (edited) changed++;
                }
                return changed;
            });
            return Response.ok(Collections.singletonMap("changed", count));
        } catch (BatchConflict ex) {
            return error(409, "batch_conflict", ex.getMessage());
        }
    }

    // 与 BatchBar 约定相同的顺序和分隔符。写线程在修改任何机器之前核对整批。
    private static String notesVersion(Set<UUID> machines, Map<UUID, MonitorHistory.Labels> labels) {
        long hash = 0xcbf29ce484222325L;
        for (UUID id : machines) {
            MonitorHistory.Labels row = labels.get(id);
            String value = row == null || row.notes == null ? "" : row.notes;
            for (int i = 0; i < value.length(); i++) hash = (hash ^ value.charAt(i)) * 0x100000001b3L;
            hash *= 0x100000001b3L;
        }
        return Long.toHexString(hash);
    }

    private static Long groupId(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsString().matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("分组编号无效");
        }
        return Long.valueOf(value.getAsString());
    }

    private static JsonArray expectedValues(JsonObject body, String key, int size, boolean editing) {
        if (!body.has(key)) return null;
        if (!editing || !body.get(key).isJsonArray() || body.getAsJsonArray(key).size() != size) {
            throw new IllegalArgumentException("变更预览与所选机器不一致");
        }
        return body.getAsJsonArray(key);
    }

    private static final class BatchConflict extends Exception {
        BatchConflict(String message) { super(message); }
    }

    private Response location(Request request) throws Exception {
        if (!request.method.equals("GET")) return method("GET");
        requireBoundAccountRead(request);
        MonitorRuntime.PlayerLocation current = runtime.playerLocation(request.player.playerId);
        if (current == null) {
            return error(409, "player_offline", "当前绑定游戏角色不在线，无法获取位置");
        }
        return Response.ok(current);
    }

    private Response favorites(Request request) throws Exception {
        String path = request.path;
        UUID player = request.player.accountId;
        if (path.equals("/me/favorites") && request.method.equals("GET")) {
            return Response.ok(runtime.read(sql -> {
                requireBoundAccount(sql, request);
                return MonitorHistory.favorites(sql, player);
            }));
        }
        if (path.matches("/me/favorites/[^/]+") && (request.method.equals("PUT") || request.method.equals("DELETE"))) {
            UUID requested = uuidPart(request, 3);
            boolean add = request.method.equals("PUT");
            sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                // 请求排队期间可能已经换号，收藏与审计必须使用同一事务内的当前身份。
                UUID machine = MonitorHistory.canonicalId(sql, requested);
                if (MonitorHistory.setFavorite(sql, player, machine, add)) {
                    ActivityLog.record(sql, player, request.player.username, System.currentTimeMillis(), "personal",
                        add ? "add_favorite" : "remove_favorite", machine.toString(), "done");
                }
                return null;
            });
            return noContent();
        }
        return method("GET, PUT, DELETE");
    }

    private Response faults(Request request) throws Exception {
        long now = System.currentTimeMillis();
        if (request.path.equals("/faults") && request.method.equals("GET")) {
            String state = request.query.getOrDefault("state", "current");
            Boolean open;
            if (state.equals("current")) open = true;
            else if (state.equals("history")) open = false;
            else if (state.equals("all")) open = null;
            else throw new IllegalArgumentException("未知故障状态筛选");
            long[] range = range(request, now, Boolean.TRUE.equals(open) ? now : TimeUnit.DAYS.toMillis(7));
            Long[] cursor = cursor(request.query.get("cursor"));
            String id = request.query.get("machineId");
            String group = request.query.get("groupId");
            return Response.ok(runtime.read(sql -> {
                // 数据版本先于读取。静音自然到期没有写事件，最近到期时间也必须参与校验。
                long revision = runtime.faultRevision();
                long expires;
                try (var find = sql.prepareStatement("SELECT min(until_at) FROM silences WHERE until_at>?")) {
                    find.setLong(1, now);
                    try (var row = find.executeQuery()) {
                        if (!row.next()) throw new java.sql.SQLException("静音有效期查询未返回结果");
                        expires = row.getLong(1);
                    }
                }
                MonitorHistory.Page<MonitorHistory.Fault> page = MonitorHistory.faults(sql,
                    id == null ? null : UUID.fromString(id), open, range[0], range[1], limit(request), cursor[0],
                    cursor[1], group == null ? null : Long.valueOf(group), runtime.worldId());
                Set<Long> muted = MonitorHistory.silencedFaults(sql, page.items, now);
                JsonArray entries = new JsonArray();
                for (MonitorHistory.Fault fault : page.items) entries.add(faultView(fault, muted.contains(fault.id)));
                JsonObject result = new JsonObject();
                result.add("items", entries);
                if (revision == runtime.faultRevision()) {
                    result.addProperty("revision", faultEpoch + "-" + revision + "-" + expires);
                }
                result.addProperty("nextCursor", page.nextCursor);
                return result;
            }));
        }
        if (request.path.matches("/faults/[^/]+/ack") && request.method.equals("POST")) {
            boolean changed = sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                return MonitorHistory.acknowledge(sql, numberPart(request, 2), request.player.accountId, now);
            });
            return Response.ok(Collections.singletonMap("changed", changed));
        }
        if (request.path.matches("/faults/[^/]+") && request.method.equals("GET")) {
            long id = numberPart(request, 2);
            JsonObject view = runtime.read(sql -> {
                MonitorHistory.Fault fault = MonitorHistory.fault(sql, id);
                if (fault == null) return null;
                JsonObject result = faultView(fault, !MonitorHistory.silencedFaults(sql, Collections.singletonList(fault), now).isEmpty());
                if (request.player != null && adminAuthorized(request)) {
                    List<QqStore.Delivery> deliveries = QqStore.deliveries(sql, id);
                    result.add("deliveries", JSON.toJsonTree(deliveries));
                    if (deliveries.isEmpty()) {
                        result.addProperty("notification", explainNoDelivery(fault));
                    }
                }
                return result;
            });
            if (view == null) return error(404, "not_found", "故障记录不存在");
            return Response.ok(view);
        }
        return method("GET, POST");
    }

    private JsonObject faultView(MonitorHistory.Fault fault, boolean silenced) {
        JsonObject row = JSON.toJsonTree(fault).getAsJsonObject();
        row.remove("acknowledgedBy");
        MachineSnapshot current = runtime.live().get(fault.machineId);
        MonitorHistory.Labels label = runtime.labels().get(fault.machineId);
        String original = displayName(fault.metaId, fault.name);
        String formatted = MonitorRuntime.formatMachineName(label != null ? label.alias : null, original);
        row.addProperty("machineName", formatted.isEmpty() ? original : formatted);
        row.addProperty("availability", current == null ? "UNKNOWN" : current.availability.name());
        row.addProperty("machinePresent", current != null);
        row.addProperty("silenced", silenced);
        return row;
    }

    private String displayName(Integer metaId, String fallback) {
        DisplayAssets catalog = runtime.assets();
        if (catalog == null || metaId == null) return fallback;
        try {
            String name = catalog.machine(metaId, runtime.machineLocalNameKey(metaId)).name;
            return name == null ? fallback : name;
        } catch (IOException ex) {
            LOG.warn("无法查询 GT 型号 {} 的显示名称，继续使用服务端保存的名称", metaId, ex);
            return fallback;
        }
    }

    private Response organization(Request request) throws Exception {
        boolean groups = request.path.startsWith("/groups");
        long now = System.currentTimeMillis();
        if (request.path.equals("/groups") && request.method.equals("GET")) {
            return Response.ok(runtime.read(MonitorHistory::groups));
        }
        if (request.path.equals("/silences") && request.method.equals("GET")) {
            return Response.ok(runtime.read(sql -> {
                List<JsonObject> rules = new ArrayList<>();
                for (MonitorHistory.Silence silence : MonitorHistory.silences(sql, now)) {
                    JsonObject rule = JSON.toJsonTree(silence).getAsJsonObject();
                    rule.remove("actor");
                    rules.add(rule);
                }
                return rules;
            }));
        }
        if (request.player == null) return method("GET");
        UUID user = request.player.accountId;
        if (groups && request.path.equals("/groups")) {
            if (request.method.equals("POST")) {
                return new Response(201, sharedWrite(request, sql -> {
                    requireBoundAccount(sql, request);
                    return MonitorHistory.createGroup(sql, string(request.body, "name", ""), user, now);
                }));
            }
            return method("GET, POST");
        }
        if (groups) {
            long id = numberPart(request, 2);
            if (request.method.equals("PATCH")) {
                return found(sharedWrite(request, sql -> {
                    requireBoundAccount(sql, request);
                    return MonitorHistory.renameGroup(sql, id, string(request.body, "name", ""), user, now);
                }));
            }
            if (request.method.equals("DELETE")) {
                return found(sharedWrite(request, sql -> {
                    requireBoundAccount(sql, request);
                    return MonitorHistory.deleteGroup(sql, id, user, now);
                }));
            }
            return method("PATCH, DELETE");
        }
        if (request.path.equals("/silences")) {
            if (request.method.equals("POST")) {
                String id = string(request.body, "machineId", null);
                String kind = string(request.body, "kind", null);
                Long until = optionalLong(request.body, "until");
                if (until == null || until <= now || until > now + TimeUnit.DAYS.toMillis(30) + 60_000L) {
                    return error(400, "invalid_time", "静音截止时间必须在未来 30 天内");
                }
                MonitorHistory.Silence created = sharedWrite(request, sql -> {
                    requireBoundAccount(sql, request);
                    return MonitorHistory.setSilence(sql,
                        id == null ? null : parseUuid(id), kind == null ? null : Kind.valueOf(kind.toUpperCase(Locale.ROOT)),
                        until, user, now);
                });
                JsonObject view = JSON.toJsonTree(created).getAsJsonObject();
                view.remove("actor");
                return new Response(201, view);
            }
            return method("GET, POST");
        }
        if (request.method.equals("DELETE")) {
            return found(sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                return MonitorHistory.deleteSilence(sql, numberPart(request, 2), user, now);
            }));
        }
        return method("DELETE");
    }

    private Response admin(Request request) throws Exception {
        requireAdmin(request);
        switch (request.path) {
            case "/admin/hidden/models":
                return adminHiddenModels(request);
            case "/admin/audit":
                return audit(request, true);
            case "/admin/health":
                if (!request.method.equals("GET")) return method("GET");
                JsonObject health = new JsonObject();
                health.addProperty("status", runtime.status());
                health.addProperty("storageReady", runtime.storageReady());
                health.addProperty("storageError", runtime.storageError());
                health.addProperty("lowRecipeSpace", runtime.lowRecipeSpace());
                health.addProperty("droppedRecipes", runtime.droppedRecipes());
                health.addProperty("droppedFaults", runtime.droppedFaults());
                health.addProperty("droppedMachines", runtime.droppedMachines());
                health.add("storage", JSON.toJsonTree(runtime.storageUsage()));
                health.add("recipes", JSON.toJsonTree(runtime.recipeStats()));
                health.addProperty("backupBytes", runtime.backupBytes());
                health.addProperty("backupRunning", !runtime.lastBackup().isDone());
                health.addProperty("pendingMachines", runtime.pendingMachines());
                health.addProperty("pendingRecipes", runtime.pendingRecipes());
                health.add("identities", JSON.toJsonTree(runtime.identityStats()));
                health.add("sampling", JSON.toJsonTree(runtime.samplingStats()));
                DisplayAssets catalog = runtime.assets();
                if (catalog != null) health.add("displayAssets", catalog.manifest());
                health.add("qq", JSON.toJsonTree(runtime.qq().health()));
                health.addProperty("qqConfigState", runtime.qqConfigState());
                return Response.ok(health);
            case "/admin/coverage":
                if (!request.method.equals("GET")) return method("GET");
                return Response.ok(runtime.coverage());
            case "/admin/config":
                if (request.method.equals("PATCH")) {
                    try {
                        MonitorRuntime.await(runtime.patch(request.body, request.player.accountId, () -> adminAuthorized(request)));
                    } catch (IOException ex) {
                        return error(400, "config_rejected", ex.getMessage());
                    }
                } else if (!request.method.equals("GET")) return method("GET, PATCH");
                return configView();
            case "/admin/config/reload":
                if (!request.method.equals("POST")) return method("POST");
                try {
                    MonitorRuntime.await(runtime.reload(request.player.accountId, () -> adminAuthorized(request)));
                } catch (IOException ex) {
                    return error(400, "config_rejected", ex.getMessage());
                }
                return configView();
            default:
                return request.path.startsWith("/admin/qq/") ? qq(request) : null;
        }
    }

    private String explainNoDelivery(MonitorHistory.Fault fault) {
        if (fault.baseline) return "首次观测前已存在的存量故障，默认不补推 QQ";
        MonitorConfig cfg = runtime.config();
        if (cfg == null || !cfg.qq.enabled) return "当前配置中 QQ 机器人未启用（或历史投递记录已清理）";
        if (cfg.qq.route == dev.ruikoto.gtnhmonitor.qq.QqConfig.Route.DISABLED) return "当前 QQ 推送路由已设为停用";
        Kind kind;
        try {
            kind = Kind.valueOf(fault.kind);
        } catch (IllegalArgumentException ex) {
            return "暂无投递记录";
        }
        if (!kind.isCustomAlert() && !cfg.qq.allowedFaultKinds.contains(kind)) {
            return "当前「全服 QQ 告警」未勾选该内置故障类型（历史记录可能因配置变更或超期未留存）";
        }
        if (kind.isCustomAlert()) {
            return "暂无投递记录（可能规则未开启 QQ 推送、发生时 QQ 未就绪或记录已过期清理）";
        }
        return "暂无投递记录（可能发生时 QQ 未就绪、队列已满或记录超过 30 天已清理）";
    }

    private Response hidden(Request request) throws Exception {
        long now = System.currentTimeMillis();
        if (request.path.equals("/hidden")) {
            if (!request.method.equals("GET")) return method("GET");
            String app = currentQqAppId();
            JsonObject result = runtime.read(sql -> {
                JsonObject payload = new JsonObject();
                payload.add("globalModels", JSON.toJsonTree(MonitorHistory.globalHiddenModels(sql)));
                boolean canUsePersonal = request.player != null && request.player.playerId != null
                    && QqStore.isBound(sql, app, request.player.playerId);
                List<MonitorHistory.UserHiddenMachine> personal = canUsePersonal
                    ? MonitorHistory.userHiddenMachines(sql, request.player.accountId) : Collections.emptyList();
                payload.add("personal", JSON.toJsonTree(personal));
                return payload;
            });
            return Response.ok(result);
        }
        if (request.path.equals("/me/hidden")) {
            if (!request.method.equals("POST")) return method("POST");
            UUID account = request.player.accountId;
            String username = request.player.username;
            return new Response(201, sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                return MonitorHistory.addUserHiddenMachine(
                    sql, account, username, string(request.body, "scope", ""), string(request.body, "targetKey", ""),
                    string(request.body, "label", null), now);
            }));
        }
        if (request.path.matches("/me/hidden/[^/]+")) {
            if (!request.method.equals("DELETE")) return method("DELETE");
            UUID account = request.player.accountId;
            String username = request.player.username;
            long id = numberPart(request, 3);
            return found(sharedWrite(request, sql -> {
                requireBoundAccount(sql, request);
                return MonitorHistory.removeUserHiddenMachine(sql, account, username, id, now);
            }));
        }
        return error(404, "not_found", "接口不存在");
    }

    private Response adminHiddenModels(Request request) throws Exception {
        long now = System.currentTimeMillis();
        UUID actor = request.player.accountId;
        String username = request.player.username;
        if (request.method.equals("POST")) {
            MonitorHistory.GlobalHiddenModel created = sharedWrite(request, sql -> {
                requireAdmin(request);
                return MonitorHistory.addGlobalHiddenModel(sql, string(request.body, "modelKey", ""),
                    string(request.body, "displayName", null), actor, username, now);
            });
            return new Response(201, created);
        }
        if (request.method.equals("DELETE")) {
            String key = request.query.get("modelKey");
            if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("缺少 modelKey 参数");
            boolean removed = sharedWrite(request, sql -> {
                requireAdmin(request);
                return MonitorHistory.removeGlobalHiddenModel(sql, key, actor, username, now);
            });
            return found(removed);
        }
        return method("POST, DELETE");
    }

    private Response alertRules(Request request) throws Exception {
        long now = System.currentTimeMillis();
        UUID actor = request.player.accountId;
        if (request.path.equals("/alert-rules")) {
            if (request.method.equals("GET")) {
                return Response.ok(runtime.read(sql -> {
                    requireBoundAccount(sql, request);
                    boolean admin = adminAuthorized(request);
                    List<JsonObject> rules = new ArrayList<>();
                    for (MonitorHistory.AlertRule rule : MonitorHistory.alertRules(sql)) {
                        if (canViewRule(rule, actor, admin)) rules.add(alertRuleView(rule, actor, admin));
                    }
                    return rules;
                }));
            }
            if (request.method.equals("POST")) {
                MonitorHistory.AlertRule created = alertRuleWrite(request, sql -> {
                    MonitorHistory.AlertDelivery delivery = parseAlertDelivery(request.body, null);
                    return MonitorHistory.createAlertRule(sql,
                        string(request.body, "name", ""),
                        string(request.body, "scope", ""),
                        parseAlertTargets(request.body, null),
                        string(request.body, "ruleType", ""),
                        optionalInt(request.body, "graceSeconds", 15),
                        optionalLong(request.body, "threshold"),
                        optionalBool(request.body, "enabled", true),
                        delivery, actor, now);
                });
                return new Response(201, alertRuleView(created, actor, false));
            }
            return method("GET, POST");
        }
        if (request.path.equals("/alert-rules/quick")) {
            if (!request.method.equals("POST")) return method("POST");
            MonitorHistory.AlertRule rule = alertRuleWrite(request, sql -> createQuickAlertRule(sql, request, now));
            return new Response(201, alertRuleView(rule, actor, false));
        }
        if (request.path.matches("/alert-rules/[^/]+")) {
            long id = numberPart(request, 2);
            if (request.method.equals("PATCH")) {
                JsonObject updated = alertRuleWrite(request, sql -> {
                    boolean admin = adminAuthorized(request);
                    MonitorHistory.AlertRule existing = MonitorHistory.alertRule(sql, id);
                    if (existing == null || !canViewRule(existing, actor, admin)) return null;
                    return alertRuleView(updateAlertRule(sql, request, existing, admin, now), actor, admin);
                });
                if (updated == null) return error(404, "not_found", "通知规则不存在");
                return Response.ok(updated);
            }
            if (request.method.equals("DELETE")) {
                boolean removed = alertRuleWrite(request, sql -> {
                    MonitorHistory.AlertRule existing = MonitorHistory.alertRule(sql, id);
                    return existing != null && canViewRule(existing, actor, adminAuthorized(request))
                        && MonitorHistory.deleteAlertRule(sql, id, actor, now);
                });
                return found(removed);
            }
            return method("PATCH, DELETE");
        }
        return error(404, "not_found", "接口不存在");
    }

    private MonitorHistory.AlertRule updateAlertRule(java.sql.Connection sql, Request request,
        MonitorHistory.AlertRule existing, boolean admin, long now) throws Exception {
        JsonObject body = request.body;
        UUID actor = request.player.accountId;
        MonitorHistory.AlertDelivery delivery = parseAlertDelivery(body, existing);
        boolean makePersonal = delivery.recipientScope.equals("SELF") && !existing.recipientScope.equals("SELF");
        if (makePersonal && !canMakeRulePersonal(existing, actor, admin)) throw new RuleOwnerRequired();
        if (makePersonal && existing.creatorPlayerId == null) {
            throw new IllegalArgumentException("规则创建者没有绑定的 Minecraft 游戏账号");
        }
        List<MonitorHistory.AlertRuleTarget> targets = body.has("targets") || body.has("targetKey")
            ? parseAlertTargets(body, existing) : existing.targets;
        return MonitorHistory.updateAlertRule(sql, existing.id,
            string(body, "name", existing.name),
            string(body, "scope", existing.scope),
            targets,
            string(body, "ruleType", existing.ruleType),
            optionalInt(body, "graceSeconds", existing.graceSeconds),
            body.has("threshold") ? optionalLong(body, "threshold") : existing.threshold,
            optionalBool(body, "enabled", existing.enabled), delivery, actor, now);
    }

    private MonitorHistory.AlertRule createQuickAlertRule(java.sql.Connection sql, Request request, long now)
        throws Exception {
        String machineId = string(request.body, "machineId", "").trim();
        UUID id;
        try {
            if (machineId.length() != 36) throw new IllegalArgumentException();
            id = UUID.fromString(machineId);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("机器标识无效");
        }
        MachineSnapshot machine = runtime.live().get(id);
        if (machine == null || machine.availability == MachineSnapshot.Availability.REMOVED) {
            throw new IllegalArgumentException("目标机器不存在或已被移除");
        }
        String type = string(request.body, "ruleType", "").trim().toUpperCase(Locale.ROOT);
        String condition;
        switch (type) {
            case "STOPPED_RUNNING": condition = "停止运行"; break;
            case "CHUNK_UNLOADED": condition = "区块卸载"; break;
            case "PROLONGED_IDLE": condition = "长时间待机"; break;
            case "LOW_ENERGY_DRAW": condition = "耗能过低"; break;
            case "MACHINE_REMOVED": condition = "机器移除"; break;
            default: throw new IllegalArgumentException("不支持的通知规则触发条件");
        }
        String label = runtime.resolveMachineName(machine).replaceAll("[\\p{Cc}]", " ").trim();
        if (label.isEmpty()) label = id.toString();
        String suffix = " " + condition + "提醒";
        String name = trimRuleLabel(label, 80 - suffix.length()) + suffix;
        boolean alreadyRunning = machine.availability == MachineSnapshot.Availability.LOADED
            && machine.activity == MachineSnapshot.Activity.RUNNING;
        runtime.ensureRuleMachine(machine);
        return MonitorHistory.createQuickAlertRule(sql, name,
            new MonitorHistory.AlertRuleTarget(id.toString(), trimRuleLabel(label, 128)), type,
            optionalLong(request.body, "threshold"), true, alreadyRunning,
            request.player.accountId, now);
    }

    private static String trimRuleLabel(String value, int maxCodePoints) {
        int length = value.codePointCount(0, value.length());
        return value.substring(0, value.offsetByCodePoints(0, Math.min(maxCodePoints, length))).trim();
    }

    private static MonitorHistory.AlertDelivery parseAlertDelivery(JsonObject body, MonitorHistory.AlertRule existing) {
        if (existing == null && !body.has("notifyGame") && !body.has("recipientScope")
            && !body.has("qqMode") && !body.has("category") && !body.has("oneShot")) {
            return MonitorHistory.AlertDelivery.legacy(optionalBool(body, "notifyQq", true));
        }
        String scope = string(body, "recipientScope", existing == null ? "SELF" : existing.recipientScope);
        String qqMode = string(body, "qqMode", existing == null ? "PRIVATE_ONLY" : existing.qqMode);
        if ("INHERIT".equals(qqMode) && (existing == null || !"INHERIT".equals(existing.qqMode))) {
            throw new IllegalArgumentException("沿用服务器设置仅适用于旧规则");
        }
        return new MonitorHistory.AlertDelivery(
            optionalBool(body, "notifyQq", existing != null && existing.notifyQq),
            optionalBool(body, "notifyGame", existing == null || existing.notifyGame),
            scope,
            qqMode,
            string(body, "category", existing == null ? "NOTICE" : existing.category),
            optionalBool(body, "oneShot", existing != null && existing.oneShot));
    }

    private static boolean canViewRule(MonitorHistory.AlertRule rule, UUID actor, boolean admin) {
        return "ALL".equals(rule.recipientScope) || canMakeRulePersonal(rule, actor, admin);
    }

    private static boolean canMakeRulePersonal(MonitorHistory.AlertRule rule, UUID actor, boolean admin) {
        return admin || actor.equals(rule.creatorAccountId);
    }

    private static JsonObject alertRuleView(MonitorHistory.AlertRule rule, UUID actor, boolean admin) {
        JsonObject result = JSON.toJsonTree(rule).getAsJsonObject();
        result.addProperty("canMakePersonal", canMakeRulePersonal(rule, actor, admin));
        return result;
    }

    private static List<MonitorHistory.AlertRuleTarget> parseAlertTargets(JsonObject body, MonitorHistory.AlertRule existing) {
        if (body.has("targets")) {
            JsonElement raw = body.get("targets");
            if (raw == null || !raw.isJsonArray()) {
                throw new IllegalArgumentException("targets 必须是数组");
            }
            JsonArray arr = raw.getAsJsonArray();
            List<MonitorHistory.AlertRuleTarget> list = new ArrayList<>(arr.size());
            for (JsonElement element : arr) {
                if (element == null || element.isJsonNull()) continue;
                if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
                    list.add(new MonitorHistory.AlertRuleTarget(element.getAsString(), null));
                } else if (element.isJsonObject()) {
                    JsonObject obj = element.getAsJsonObject();
                    list.add(new MonitorHistory.AlertRuleTarget(
                        string(obj, "targetKey", ""),
                        string(obj, "targetLabel", null)));
                } else {
                    throw new IllegalArgumentException("监控目标格式无效");
                }
            }
            return list;
        }
        String singleKey = string(body, "targetKey", "");
        String inheritedLabel = existing != null && existing.targets.size() == 1 && existing.targetKey.equals(singleKey)
            ? existing.targetLabel : null;
        String singleLabel = body.has("targetLabel") ? string(body, "targetLabel", null) : inheritedLabel;
        return Collections.singletonList(new MonitorHistory.AlertRuleTarget(singleKey, singleLabel));
    }

    private static int optionalInt(JsonObject object, String key, int fallback) {
        Long value = optionalLong(object, key);
        if (value == null) return fallback;
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) throw new IllegalArgumentException(key + " 超出整数范围");
        return value.intValue();
    }

    private static boolean optionalBool(JsonObject object, String key, boolean fallback) {
        JsonElement entry = object.get(key);
        if (entry == null || entry.isJsonNull()) return fallback;
        return bool(object, key);
    }

    private Response audit(Request request, boolean administration) throws Exception {
        if (!request.method.equals("GET")) return method("GET");
        String scope = request.query.getOrDefault("scope", administration ? "admin" : "shared");
        if (!administration && !scope.equals("shared") && !scope.equals("personal")) {
            return error(403, "admin_required", "需要监控管理员权限");
        }
        long now = System.currentTimeMillis();
        long[] time = range(request, now, TimeUnit.DAYS.toMillis(7));
        Long[] before = cursor(request.query.get("cursor"));
        return Response.ok(runtime.read(sql -> {
            requireSession(request);
            if (administration) requireAdmin(request);
            else requireBoundAccount(sql, request);
            return ActivityLog.list(sql, scope, administration ? null : request.player.accountId,
                request.player.playerId, time[0], time[1], request.query.get("action"), before[0], before[1], limit(request));
        }));
    }

    private Response configView() {
        MonitorConfig config = runtime.config();
        if (config == null) return error(503, "config_pending", "监控配置尚未生效");
        JsonObject response = config.settingsView();
        response.addProperty("revision", runtime.configRevision());
        response.addProperty("status", runtime.status());
        response.addProperty("qqConfigState", runtime.qqConfigState());
        return Response.ok(response);
    }

    private Response qq(Request request) throws Exception {
        QqService qq = runtime.qq();
        UUID player = request.player.playerId;
        if (player == null) return error(409, "minecraft_required", "请先绑定游戏身份");
        UUID actor = request.player.accountId;
        String actorName = request.player.username;
        java.util.function.BooleanSupplier authorized = () -> adminAuthorized(request);
        java.util.function.BooleanSupplier session = () -> sessionActive(request);
        switch (request.path) {
            case "/me/qq":
                if (request.method.equals("GET")) {
                    JsonObject binding = JSON.toJsonTree(MonitorRuntime.await(qq.binding(player))).getAsJsonObject();
                    binding.addProperty("botEnabled", qq.health().enabled);
                    return Response.ok(binding);
                }
                if (request.method.equals("DELETE")) return found(MonitorRuntime.await(qq.unbind(player, session)));
                return method("GET, DELETE");
            case "/me/qq/challenges":
                if (!request.method.equals("POST")) return method("POST");
                return code(MonitorRuntime.await(qq.bindingCode(player, session)));
            case "/me/qq/preferences":
                if (!request.method.equals("PATCH")) return method("PATCH");
                return Response.ok(MonitorRuntime.await(qq.preferences(player, bool(request.body, "enabled"), session)));
            case "/admin/qq/group-challenges":
                if (!request.method.equals("POST")) return method("POST");
                return code(MonitorRuntime.await(qq.groupCode(player, string(request.body, "alias", null), authorized, actor, actorName)));
            case "/admin/qq/groups":
                if (request.method.equals("GET")) return Response.ok(MonitorRuntime.await(qq.groups()));
                if (request.method.equals("PATCH")) return found(MonitorRuntime.await(qq.groupEnabled(
                    string(request.body, "id", ""), bool(request.body, "enabled"), authorized, actor, actorName)));
                return method("GET, PATCH");
            case "/admin/qq/test":
                if (!request.method.equals("POST")) return method("POST");
                return Response.ok(MonitorRuntime.await(qq.test(string(request.body, "groupId", ""), authorized, actor, actorName)));
            case "/admin/qq/bindings":
                if (!request.method.equals("GET")) return method("GET");
                return Response.ok(MonitorRuntime.await(qq.bindings()));
            default:
                if (request.path.matches("/admin/qq/groups/[^/]+") && request.method.equals("DELETE")) {
                    return found(MonitorRuntime.await(qq.removeGroup(part(request, 4), authorized, actor, actorName)));
                }
                if (request.path.matches("/admin/qq/bindings/[^/]+") && request.method.equals("DELETE")) {
                    UUID target = uuidPart(request, 4);
                    boolean changed = MonitorRuntime.await(qq.adminUnbind(target, authorized, sql -> {
                        ActivityLog.record(sql, actor, actorName, System.currentTimeMillis(), "admin",
                            "qq_unbind", target.toString(), "done");
                        return null;
                    }));
                    return found(changed);
                }
                return error(404, "not_found", "接口不存在");
        }
    }

    private <T> T sharedWrite(Request request, MonitorDatabase.SqlQuery<T> job) throws Exception {
        return MonitorRuntime.await(runtime.write(sql -> {
            requireSession(request);
            T result = MonitorDatabase.transact(sql, () -> job.run(sql));
            if (request.path.endsWith("/labels") || request.path.equals("/machines/batch")
                || request.method.equals("DELETE") && request.path.startsWith("/groups/")) {
                runtime.refreshLabels();
                // 提交后前端立即重读列表，不让 750ms 发布间隔遮蔽本次修改。
                synchronized (this) { publishedAt = 0; }
            }
            runtime.invalidateFaultPages();
            return result;
        }));
    }

    private <T> T alertRuleWrite(Request request, MonitorDatabase.SqlQuery<T> job) throws Exception {
        return MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
            requireSession(request);
            requireBoundAccount(sql, request);
            return job.run(sql);
        })));
    }

    private void requireBoundAccount(java.sql.Connection sql, Request request) throws Exception {
        if (request.player == null || request.player.playerId == null) {
            throw new BindingRequired("请先在设置中绑定 Minecraft 游戏账号和 QQ 账号");
        }
        String app = currentQqAppId();
        if (app == null || !QqStore.isBound(sql, app, request.player.playerId)) {
            throw new BindingRequired("请先在设置中绑定 QQ 账号后再使用登录功能");
        }
    }

    private void requireBoundAccountRead(Request request) throws Exception {
        runtime.read(sql -> {
            requireBoundAccount(sql, request);
            return null;
        });
    }

    private void requireAdmin(Request request) throws AdminRequired {
        if (!adminAuthorized(request)) throw new AdminRequired();
    }

    private boolean adminAuthorized(Request request) {
        return runtime.auth().isAdmin(request.player.playerId) && sessionActive(request);
    }

    private boolean sessionActive(Request request) {
        return runtime.auth().isSessionActive(request.player);
    }

    private void requireSession(Request request) throws SessionExpired {
        if (!sessionActive(request)) {
            throw new SessionExpired();
        }
    }

    private static Response code(String value) {
        JsonObject response = new JsonObject();
        response.addProperty("code", value);
        response.addProperty("expiresAt", System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10));
        return new Response(201, response);
    }

    private static long[] range(Request request, long now, long duration) {
        long from = queryLong(request, "from", Math.max(0, now - duration));
        long to = queryLong(request, "to", now + 1);
        if (from < 0 || to <= from || to > now + TimeUnit.DAYS.toMillis(1)) {
            throw new IllegalArgumentException("时间范围无效");
        }
        return new long[] {from, to};
    }

    private static long queryLong(Request request, String key, long fallback) {
        String value = request.query.get(key);
        return value == null ? fallback : Long.parseLong(value);
    }

    private static int limit(Request request) {
        long limit = queryLong(request, "limit", 100);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("每页必须为 1 到 200 项");
        return (int) limit;
    }

    private static Long[] cursor(String value) {
        if (value == null || value.isEmpty()) return new Long[] {null, null};
        String[] parts = value.split(":", -1);
        if (parts.length != 2) throw new IllegalArgumentException("游标无效");
        return new Long[] {Long.valueOf(parts[0]), Long.valueOf(parts[1])};
    }

    private static String part(Request request, int index) { return request.path.split("/")[index]; }

    private static UUID uuidPart(Request request, int index) {
        return parseUuid(part(request, index));
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.length() != 36) throw new IllegalArgumentException("标识格式无效");
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("标识格式无效");
        }
    }

    private static long numberPart(Request request, int index) {
        try {
            return Long.parseLong(part(request, index));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("数字编号无效");
        }
    }

    private static String string(JsonObject object, String key, String fallback) {
        JsonElement entry = object.get(key);
        if (entry == null || entry.isJsonNull()) return fallback;
        if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " 必须是字符串");
        }
        return entry.getAsString();
    }

    private static boolean bool(JsonObject object, String key) {
        JsonElement entry = object.get(key);
        if (entry == null || !entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " 必须是布尔值");
        }
        return entry.getAsBoolean();
    }

    private static Long optionalLong(JsonObject object, String key) {
        JsonElement entry = object.get(key);
        if (entry == null || entry.isJsonNull() || (entry.isJsonPrimitive() && "".equals(entry.getAsString()))) return null;
        if (!entry.isJsonPrimitive()) throw new IllegalArgumentException(key + " 必须是整数");
        try {
            return entry.getAsBigDecimal().longValueExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new IllegalArgumentException(key + " 必须是整数");
        }
    }

    private static Response noContent() { return new Response(204, null); }
    private static Response found(boolean found) { return found ? noContent() : error(404, "not_found", "记录不存在"); }
    private static Response method(String allowed) { return error(405, "method_not_allowed", "允许的方法 " + allowed); }

    private static Response error(int status, String code, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("code", code);
        body.addProperty("message", message);
        return new Response(status, body);
    }

    private static final class AdminRequired extends Exception {}

    private static final class RuleOwnerRequired extends Exception {}

    private static final class BindingRequired extends Exception {
        BindingRequired(String message) {
            super(message);
        }
    }

    private static final class SessionExpired extends Exception {}
}
