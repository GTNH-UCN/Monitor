package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.qq.QqConfig;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import dev.ruikoto.gtnhmonitor.storage.MachineIdentities;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend;

class MachineBatchApiTest {
    private static final Gson JSON = new Gson();

    @Test
    void validatesPreviewAndCommitsSharedEditsAndPersonalFavoritesTogether(@TempDir Path server) throws Exception {
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            UUID world = UUID.randomUUID();
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            RuntimeDashboard dashboard = new RuntimeDashboard(runtime);
            configureQq(runtime);
            DashboardAuth auth = runtime.auth();
            String token = auth.register("Alice", "test-password");
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            UUID other = UUID.randomUUID();
            long now = System.currentTimeMillis();
            for (UUID id : Arrays.asList(first, second)) {
                runtime.publish(new MachineSnapshot(id, world, 0, id.equals(first) ? 0 : 1, 60, 0, 43, "研磨机", "GtMachine",
                    MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, null,
                    MachineSnapshot.EnergyKind.EU, now, 1, 1, 1, 10, 40L, null));
            }
            JsonObject body = new JsonObject();
            body.add("ids", JSON.toJsonTree(Arrays.asList(first, second)));
            body.addProperty("newGroup", "烧结线");
            body.addProperty("expectedNotes", "8328807b4eb6fed");
            body.addProperty("notes", "周一检修");
            body.addProperty("favorite", true);
            body.add("expectedGroupIds", JSON.toJsonTree(new String[] {null, null}));
            body.add("expectedFavorites", JSON.toJsonTree(new boolean[] {false, false}));
            DashboardAuth.Principal account = auth.authenticate(token);
            assertEquals(403, post(dashboard, account, body).status);
            assertTrue(auth.confirm(auth.createChallenge(account).code, UUID.randomUUID(), "Alice"));
            assertEquals("bound", auth.claim(account));
            DashboardAuth.Principal alice = auth.authenticate(token);
            assertEquals(403, post(dashboard, alice, body).status);
            bindQq(runtime, alice);
            MonitorRuntime.await(runtime.write(sql -> {
                runtime.ensureRuleMachine(runtime.live().get(first));
                MonitorHistory.setLabels(sql, first, "A01", null, "原备注", alice.accountId, now);
                MonitorHistory.setFavorite(sql, other, first, true);
                runtime.refreshLabels();
                return null;
            }));
            assertEquals(409, post(dashboard, alice, body).status);
            body.addProperty("expectedNotes", "b66199a06b6cace1");
            // 第二台冲突时，第一台的标签、收藏以及刚创建的分组和日志都必须回滚。
            body.add("expectedFavorites", JSON.toJsonTree(new boolean[] {false, true}));
            assertEquals(409, post(dashboard, alice, body).status);
            body.add("expectedFavorites", JSON.toJsonTree(new boolean[] {false, false}));
            body.add("ids", JSON.toJsonTree(Arrays.asList(first, UUID.randomUUID())));
            assertEquals(409, post(dashboard, alice, body).status);
            body.add("ids", JSON.toJsonTree(Arrays.asList(first, first)));
            assertEquals(400, post(dashboard, alice, body).status);
            body.add("ids", JSON.toJsonTree(Collections.nCopies(1001, first)));
            assertEquals(400, post(dashboard, alice, body).status);
            body.add("ids", JSON.toJsonTree(Arrays.asList(first, second)));
            body.addProperty("notes", String.join("", Collections.nCopies(280, "字")));
            assertEquals(400, post(dashboard, alice, body).status);
            body.addProperty("notes", "周一检修");
            assertTrue(runtime.read(MonitorHistory::groups).isEmpty());
            assertTrue(runtime.read(sql -> MonitorHistory.favorites(sql, alice.accountId)).isEmpty());
            assertEquals("原备注", runtime.read(MonitorHistory::labels).get(first).notes);
            assertEquals(0, logCount(runtime, alice, "personal", "add_favorite"));
            assertEquals(0, logCount(runtime, alice, "shared", "create_group"));

            dashboard.machines();
            DashboardBackend.Response saved = post(dashboard, alice, body);
            assertEquals(200, saved.status, () -> String.valueOf(saved.body));
            assertEquals(2, JSON.toJsonTree(saved.body).getAsJsonObject().get("changed").getAsInt());
            assertTrue(dashboard.machines().stream().allMatch(row -> ((JsonObject) row).has("groupId")));
            assertEquals("原备注\n周一检修", runtime.labels().get(first).notes);
            assertEquals("A01", runtime.labels().get(first).alias);
            assertEquals("周一检修", runtime.labels().get(second).notes);
            assertEquals(2, runtime.read(sql -> MonitorHistory.favorites(sql, alice.accountId)).size());
            assertEquals(2, logCount(runtime, alice, "personal", "add_favorite"));
            assertEquals(1, logCount(runtime, alice, "shared", "create_group"));
            assertEquals(3, logCount(runtime, alice, "shared", "set_labels"));
            // 详情页仍持有批量编辑前的备注，不能用它覆盖刚追加的内容。
            String labelsPath = "/machines/" + first + "/labels";
            JsonObject edit = new JsonObject();
            edit.addProperty("alias", "A02");
            edit.addProperty("notes", "原备注");
            JsonObject before = new JsonObject();
            before.addProperty("alias", "A01");
            before.addProperty("notes", "原备注");
            edit.add("expectedLabels", before);
            assertEquals(400, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            before.add("groupId", JsonNull.INSTANCE);
            assertEquals(409, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            before.addProperty("groupId", runtime.labels().get(first).groupId.toString());
            assertEquals(409, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            assertEquals("原备注\n周一检修", runtime.labels().get(first).notes);
            assertEquals(3, logCount(runtime, alice, "shared", "set_labels"));
            before.addProperty("notes", "原备注\n周一检修");
            edit.add("groupId", before.get("groupId"));
            edit.add("notes", before.get("notes"));
            assertEquals(200, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            assertEquals("A02", runtime.labels().get(first).alias);
            assertEquals(before.get("groupId").getAsString(), runtime.labels().get(first).groupId.toString());
            // 重放旧预览会先遇到备注版本冲突，不能重复追加。
            assertEquals(409, post(dashboard, alice, body).status);
            assertEquals("周一检修", runtime.labels().get(second).notes);
            body.remove("notes");
            body.remove("expectedNotes");
            assertEquals(400, post(dashboard, alice, body).status);
            body.remove("newGroup");
            body.add("groupId", JsonNull.INSTANCE);
            body.addProperty("favorite", false);
            body.add("expectedFavorites", JSON.toJsonTree(new boolean[] {true, true}));
            assertEquals(409, post(dashboard, alice, body).status);
            Long group = runtime.labels().get(first).groupId;
            body.add("expectedGroupIds", JSON.toJsonTree(new Long[] {group, group}));
            assertEquals(200, post(dashboard, alice, body).status);
            assertNull(runtime.labels().get(first).groupId);
            assertEquals("原备注\n周一检修", runtime.labels().get(first).notes);
            assertTrue(runtime.read(sql -> MonitorHistory.favorites(sql, alice.accountId)).isEmpty());
            assertEquals(Collections.singleton(first), runtime.read(sql -> MonitorHistory.favorites(sql, other)));
        }
    }

    @Test
    void staleFavoriteRequestsUseCurrentMachineForChangesAndAudit(@TempDir Path server) throws Exception {
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            UUID world = UUID.randomUUID();
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            RuntimeDashboard dashboard = new RuntimeDashboard(runtime);
            configureQq(runtime);
            DashboardAuth auth = runtime.auth();
            String token = auth.register("Alice", "test-password");
            DashboardAuth.Principal account = auth.authenticate(token);
            assertTrue(auth.confirm(auth.createChallenge(account).code, UUID.randomUUID(), "Alice"));
            assertEquals("bound", auth.claim(account));
            DashboardAuth.Principal alice = auth.authenticate(token);
            bindQq(runtime, alice);
            UUID old = UUID.randomUUID();
            UUID current = UUID.randomUUID();
            long now = System.currentTimeMillis();
            for (UUID id : Arrays.asList(old, current)) {
                int seq = id.equals(old) ? 1 : 2;
                MachineSnapshot snapshot = new MachineSnapshot(id, world, 0, 0, 60, 0, 43, "研磨机", "GtMachine",
                    MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, null,
                    MachineSnapshot.EnergyKind.EU, now + seq, seq, seq, 1, 10, 40L, null);
                // 仅写入数据库，模拟请求开始时仍使用旧映射的情况。
                MonitorRuntime.await(runtime.write(sql -> {
                    runtime.ensureRuleMachine(snapshot);
                    if (id.equals(current)) assertEquals(1, MachineIdentities.reconcilePosition(sql, snapshot, now + seq, 5_000));
                    return null;
                }));
                if (id.equals(old)) {
                    assertEquals(204, request(dashboard, alice, "PUT", "/me/favorites/" + old, new JsonObject()).status);
                }
            }
            assertEquals(Collections.singleton(current), runtime.read(sql -> MonitorHistory.favorites(sql, alice.accountId)));
            JsonObject edit = new JsonObject();
            edit.addProperty("alias", "换号后的机器");
            JsonObject before = new JsonObject();
            for (String field : Arrays.asList("alias", "groupId", "notes")) before.add(field, JsonNull.INSTANCE);
            edit.add("expectedLabels", before);
            String labelsPath = "/machines/" + old + "/labels";
            assertEquals(200, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            assertEquals("换号后的机器", runtime.labels().get(current).alias);
            assertEquals(409, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            before.addProperty("alias", "换号后的机器");
            edit.addProperty("notes", "新备注");
            assertEquals(200, request(dashboard, alice, "PATCH", labelsPath, edit).status);
            assertEquals("新备注", runtime.labels().get(current).notes);
            for (String method : Arrays.asList("DELETE", "PUT")) {
                // 同一请求重放时不重复记账。
                for (int i = 0; i < 2; i++) {
                    assertEquals(204, request(dashboard, alice, method, "/me/favorites/" + old, new JsonObject()).status);
                }
                boolean add = "PUT".equals(method);
                assertEquals(add ? Collections.singleton(current) : Collections.emptySet(),
                    runtime.read(sql -> MonitorHistory.favorites(sql, alice.accountId)));
                String action = add ? "add_favorite" : "remove_favorite";
                assertEquals(1L, runtime.read(sql -> ActivityLog.list(sql, "personal", alice.accountId, alice.playerId,
                    0, Long.MAX_VALUE, action, null, null, 100).items.stream()
                    .filter(entry -> current.toString().equals(entry.target)).count()).longValue());
            }
        }
    }

    private void configureQq(MonitorRuntime runtime) throws Exception {
        QqConfig qq = new QqConfig(false, "12345", null, "测试", QqConfig.Route.DISABLED,
            600, 10, true, 20, 10, Collections.emptySet(), 30);
        runtime.qq().fenceConfiguration(qq);
        assertTrue(MonitorRuntime.await(runtime.qq().configure(qq)));
    }

    private void bindQq(MonitorRuntime runtime, DashboardAuth.Principal alice) throws Exception {
        MonitorRuntime.await(runtime.write(sql -> {
            try (PreparedStatement insert = sql.prepareStatement(
                "INSERT INTO qq_bindings(app,player,openid) VALUES('12345',?,'fixture')")) {
                insert.setString(1, alice.playerId.toString());
                insert.executeUpdate();
            }
            return null;
        }));
    }

    private int logCount(MonitorRuntime runtime, DashboardAuth.Principal actor, String scope, String action)
        throws Exception {
        return runtime.read(sql -> ActivityLog.list(sql, scope, actor.accountId, actor.playerId,
            0, Long.MAX_VALUE, action, null, null, 100).items.size());
    }

    private DashboardBackend.Response post(RuntimeDashboard dashboard, DashboardAuth.Principal actor, JsonObject body)
        throws Exception {
        return request(dashboard, actor, "POST", "/machines/batch", body);
    }

    private DashboardBackend.Response request(RuntimeDashboard dashboard, DashboardAuth.Principal actor, String method,
        String path, JsonObject body) throws Exception {
        Constructor<DashboardBackend.Request> constructor = DashboardBackend.Request.class.getDeclaredConstructor(
            String.class, String.class, Map.class, JsonObject.class, DashboardAuth.Principal.class);
        constructor.setAccessible(true);
        return dashboard.handle(constructor.newInstance(method, path, Collections.emptyMap(), body, actor));
    }
}
