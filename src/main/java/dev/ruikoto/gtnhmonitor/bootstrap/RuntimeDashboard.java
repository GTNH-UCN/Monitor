package dev.ruikoto.gtnhmonitor.bootstrap;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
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
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend;

/** 将身份认证后的 HTTP 请求转成后台查询，不触碰 Minecraft 对象。 */
final class RuntimeDashboard implements DashboardBackend {

    private static final Gson JSON = new Gson();
    private static final Logger LOG = LogManager.getLogger("GTNH Monitor Assets");
    private final MonitorRuntime runtime;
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
        if (publishedGeneration == generation || now - publishedAt < TimeUnit.MILLISECONDS.toNanos(750)) return published;
        List<JsonObject> rows = new ArrayList<>();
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
        MachineSnapshot machine = runtime.live().get(id);
        return machine == null ? null : project(machine, true);
    }

    private JsonObject project(MachineSnapshot machine, boolean detail) {
        JsonObject json = new JsonObject();
        json.addProperty("machineId", machine.machineId.toString());
        json.addProperty("worldId", machine.worldId.toString());
        json.addProperty("dimension", machine.dimension);
        json.addProperty("x", machine.x);
        json.addProperty("y", machine.y);
        json.addProperty("z", machine.z);
        json.addProperty("metaId", machine.metaId);
        json.addProperty("modelKey", "meta:" + machine.metaId);
        json.addProperty("name", machine.name);
        json.addProperty("localNameKey", runtime.machineLocalNameKey(machine.metaId));
        json.addProperty("machineClass", machine.machineClass);
        json.addProperty("availability", machine.availability.name());
        json.addProperty("activity", machine.activity.name());
        json.addProperty("enabled", machine.enabled);
        json.addProperty("formed", machine.formed);
        json.addProperty("energyKind", machine.energyKind.name());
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
        runtime.openKinds(machine.machineId).stream().findFirst().ifPresent(kind ->
            json.addProperty("faultKind", kind.name()));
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
    public Response handle(Request request) throws IOException {
        try {
            if (request.path.equals("/audit")) return audit(request, false);
            if (request.path.startsWith("/admin")) return admin(request);
            if (request.path.equals("/hidden") || request.path.startsWith("/me/hidden")) return hidden(request);
            if (request.path.startsWith("/alert-rules")) return alertRules(request);
            if (request.path.startsWith("/me/qq")) return qq(request);
            if (request.path.startsWith("/me/favorites")) return favorites(request);
            if (request.path.startsWith("/faults")) return faults(request);
            if (request.path.startsWith("/groups") || request.path.startsWith("/silences")) return organization(request);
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
                UUID id = uuidPart(request, 2);
                return Response.ok(sharedWrite(request, sql -> MonitorHistory.setLabels(sql, id,
                    string(request.body, "alias", null), optionalLong(request.body, "groupId"),
                    string(request.body, "notes", null), request.player.accountId, System.currentTimeMillis())));
            }
            if (request.path.matches("/machines/[^/]+/teleport")) {
                if (!request.method.equals("POST")) return method("POST");
                if (request.player.playerId == null) {
                    return error(403, "minecraft_not_linked", "请先在网站绑定 Minecraft 账号");
                }
                if (!request.body.entrySet().isEmpty()) {
                    return error(400, "invalid_input", "传送请求不需要提交坐标或玩家");
                }
                MachineTeleport teleports = runtime.teleports();
                if (teleports == null) throw MachineTeleport.unavailable();
                return Response.ok(MonitorRuntime.await(teleports.enqueue(request.player, uuidPart(request, 2))));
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
                    if (rank.displayMetaId != null) {
                        ranks.get(i).getAsJsonObject().addProperty("name", displayName(rank.displayMetaId, rank.name));
                    }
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

    private Response favorites(Request request) throws Exception {
        String path = request.path;
        UUID player = request.player.accountId;
        if (path.equals("/me/favorites") && request.method.equals("GET")) {
            return Response.ok(runtime.read(sql -> MonitorHistory.favorites(sql, player)));
        }
        if (path.matches("/me/favorites/[^/]+") && (request.method.equals("PUT") || request.method.equals("DELETE"))) {
            UUID machine = uuidPart(request, 3);
            boolean add = request.method.equals("PUT");
            sharedWrite(request, sql -> {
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
            else throw new IllegalArgumentException("未知故障状态筛选");
            long[] range = range(request, now, open ? now : TimeUnit.DAYS.toMillis(7));
            Long[] cursor = cursor(request.query.get("cursor"));
            String id = request.query.get("machineId");
            String group = request.query.get("groupId");
            return Response.ok(runtime.read(sql -> {
                MonitorHistory.Page<MonitorHistory.Fault> page = MonitorHistory.faults(sql,
                    id == null ? null : UUID.fromString(id), open, range[0], range[1], limit(request), cursor[0],
                    cursor[1], group == null ? null : Long.valueOf(group));
                List<JsonObject> entries = new ArrayList<>();
                for (MonitorHistory.Fault fault : page.items) entries.add(faultView(sql, fault, now));
                JsonObject result = new JsonObject();
                result.add("items", JSON.toJsonTree(entries));
                result.addProperty("nextCursor", page.nextCursor);
                return result;
            }));
        }
        if (request.path.matches("/faults/[^/]+/ack") && request.method.equals("POST")) {
            boolean changed = sharedWrite(request, sql -> MonitorHistory.acknowledge(sql, numberPart(request, 2),
                request.player.accountId, now));
            return Response.ok(Collections.singletonMap("changed", changed));
        }
        if (request.path.matches("/faults/[^/]+") && request.method.equals("GET")) {
            long id = numberPart(request, 2);
            JsonObject view = runtime.read(sql -> {
                MonitorHistory.Fault fault = MonitorHistory.fault(sql, id);
                if (fault == null) return null;
                JsonObject result = faultView(sql, fault, now);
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

    private JsonObject faultView(java.sql.Connection sql, MonitorHistory.Fault fault, long now)
        throws java.sql.SQLException {
        JsonObject row = JSON.toJsonTree(fault).getAsJsonObject();
        row.remove("acknowledgedBy");
        MachineSnapshot current = runtime.live().get(fault.machineId);
        MonitorHistory.Labels label = runtime.labels().get(fault.machineId);
        row.addProperty("machineName", label != null && label.alias != null ? label.alias
            : displayName(fault.metaId, fault.name));
        row.addProperty("availability", current == null ? "UNKNOWN" : current.availability.name());
        row.addProperty("silenced", MonitorHistory.isSilenced(sql, fault.machineId, Kind.valueOf(fault.kind), now));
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
                return new Response(201, sharedWrite(request, sql -> MonitorHistory.createGroup(sql,
                    string(request.body, "name", ""), user, now)));
            }
            return method("GET, POST");
        }
        if (groups) {
            long id = numberPart(request, 2);
            if (request.method.equals("PATCH")) {
                return found(sharedWrite(request, sql -> MonitorHistory.renameGroup(sql, id,
                    string(request.body, "name", ""), user, now)));
            }
            if (request.method.equals("DELETE")) {
                return found(sharedWrite(request, sql -> MonitorHistory.deleteGroup(sql, id, user, now)));
            }
            return method("PATCH, DELETE");
        }
        if (request.path.equals("/silences")) {
            if (request.method.equals("POST")) {
                String id = string(request.body, "machineId", null);
                String kind = string(request.body, "kind", null);
                Long until = optionalLong(request.body, "until");
                if (until == null || until <= now || until > now + TimeUnit.DAYS.toMillis(30)) {
                    return error(400, "invalid_time", "静音截止时间必须在未来 30 天内");
                }
                return new Response(201, sharedWrite(request, sql -> MonitorHistory.setSilence(sql,
                    id == null ? null : UUID.fromString(id), kind == null ? null : Kind.valueOf(kind.toUpperCase(Locale.ROOT)),
                    until, user, now)));
            }
            return method("GET, POST");
        }
        if (request.method.equals("DELETE")) {
            return found(sharedWrite(request, sql -> MonitorHistory.deleteSilence(sql,
                numberPart(request, 2), user, now)));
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
                health.addProperty("droppedFaults", runtime.droppedFaults());
                health.addProperty("droppedMachines", runtime.droppedMachines());
                health.add("storage", JSON.toJsonTree(runtime.storageUsage()));
                health.addProperty("backupBytes", runtime.backupBytes());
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
        if (cfg == null || !cfg.qq.enabled) return "QQ 机器人尚未启用";
        if (cfg.qq.route == dev.ruikoto.gtnhmonitor.qq.QqConfig.Route.DISABLED) return "QQ 推送路由已设为停用";
        Kind kind;
        try {
            kind = Kind.valueOf(fault.kind);
        } catch (IllegalArgumentException ex) {
            return "暂无投递记录";
        }
        boolean customKind = kind == Kind.STOPPED_RUNNING || kind == Kind.CHUNK_UNLOADED
            || kind == Kind.PROLONGED_IDLE || kind == Kind.LOW_ENERGY_DRAW || kind == Kind.MACHINE_REMOVED;
        if (!customKind && !cfg.qq.allowedFaultKinds.contains(kind)) {
            return "该故障类型未在「全服 QQ 告警」推送清单中，故未推送";
        }
        return customKind ? "对应报警规则未启用 QQ 推送或尚未入队" : "暂无投递记录";
    }

    private Response hidden(Request request) throws Exception {
        long now = System.currentTimeMillis();
        if (request.path.equals("/hidden")) {
            if (!request.method.equals("GET")) return method("GET");
            JsonObject result = new JsonObject();
            result.add("globalModels", JSON.toJsonTree(runtime.read(MonitorHistory::globalHiddenModels)));
            List<MonitorHistory.UserHiddenMachine> personal = request.player == null ? Collections.emptyList()
                : runtime.read(sql -> MonitorHistory.userHiddenMachines(sql, request.player.accountId));
            result.add("personal", JSON.toJsonTree(personal));
            return Response.ok(result);
        }
        if (request.path.equals("/me/hidden")) {
            if (!request.method.equals("POST")) return method("POST");
            UUID account = request.player.accountId;
            String username = request.player.username;
            return new Response(201, sharedWrite(request, sql -> MonitorHistory.addUserHiddenMachine(
                sql, account, username, string(request.body, "scope", ""), string(request.body, "targetKey", ""),
                string(request.body, "label", null), now)));
        }
        if (request.path.matches("/me/hidden/[^/]+")) {
            if (!request.method.equals("DELETE")) return method("DELETE");
            UUID account = request.player.accountId;
            String username = request.player.username;
            long id = numberPart(request, 3);
            return found(sharedWrite(request, sql -> MonitorHistory.removeUserHiddenMachine(sql, account, username, id, now)));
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
            runtime.refreshGlobalHidden();
            return new Response(201, created);
        }
        if (request.method.equals("DELETE")) {
            String key = request.query.get("modelKey");
            if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("缺少 modelKey 参数");
            boolean removed = sharedWrite(request, sql -> {
                requireAdmin(request);
                return MonitorHistory.removeGlobalHiddenModel(sql, key, actor, username, now);
            });
            if (removed) runtime.refreshGlobalHidden();
            return found(removed);
        }
        return method("POST, DELETE");
    }

    private Response alertRules(Request request) throws Exception {
        long now = System.currentTimeMillis();
        UUID actor = request.player.accountId;
        if (request.path.equals("/alert-rules")) {
            if (request.method.equals("GET")) {
                return Response.ok(runtime.read(MonitorHistory::alertRules));
            }
            if (request.method.equals("POST")) {
                MonitorHistory.AlertRule created = sharedWrite(request, sql -> MonitorHistory.createAlertRule(
                    sql,
                    string(request.body, "name", ""),
                    string(request.body, "scope", ""),
                    string(request.body, "targetKey", ""),
                    string(request.body, "targetLabel", null),
                    string(request.body, "ruleType", ""),
                    optionalInt(request.body, "graceSeconds", 15),
                    optionalLong(request.body, "threshold"),
                    optionalBool(request.body, "enabled", true),
                    optionalBool(request.body, "notifyQq", true),
                    actor, now));
                runtime.refreshAlertRules();
                return new Response(201, created);
            }
            return method("GET, POST");
        }
        if (request.path.matches("/alert-rules/[^/]+")) {
            long id = numberPart(request, 2);
            if (request.method.equals("PATCH")) {
                MonitorHistory.AlertRule updated = sharedWrite(request, sql -> MonitorHistory.updateAlertRule(
                    sql, id,
                    string(request.body, "name", ""),
                    string(request.body, "scope", ""),
                    string(request.body, "targetKey", ""),
                    string(request.body, "targetLabel", null),
                    string(request.body, "ruleType", ""),
                    optionalInt(request.body, "graceSeconds", 15),
                    optionalLong(request.body, "threshold"),
                    optionalBool(request.body, "enabled", true),
                    optionalBool(request.body, "notifyQq", true),
                    actor, now));
                if (updated == null) return error(404, "not_found", "报警规则不存在");
                runtime.refreshAlertRules();
                return Response.ok(updated);
            }
            if (request.method.equals("DELETE")) {
                boolean removed = sharedWrite(request, sql -> MonitorHistory.deleteAlertRule(sql, id, actor, now));
                if (removed) runtime.refreshAlertRules();
                return found(removed);
            }
            return method("PATCH, DELETE");
        }
        return error(404, "not_found", "接口不存在");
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
            if (request.path.endsWith("/labels") || request.method.equals("DELETE") && request.path.startsWith("/groups/")) {
                runtime.refreshLabels();
            }
            return result;
        }));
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
    private static UUID uuidPart(Request request, int index) { return UUID.fromString(part(request, index)); }
    private static long numberPart(Request request, int index) { return Long.parseLong(part(request, index)); }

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

    private static final class SessionExpired extends Exception {}
}
