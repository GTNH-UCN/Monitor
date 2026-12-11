package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.qq.QqConfig;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend;

class AlertRulesApiTest {

    private static final String TEST_QQ_APP = "12345";

    @TempDir
    Path base;

    @Test
    void rulesRequireBothBindingsAndPersonalRulesAreVisibleOnlyToTheirCreatorAndAdministrators() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            setLocalQqApp(runtime);
            RuntimeDashboard dashboard = new RuntimeDashboard(runtime);
            String alice = bindMinecraft(runtime.auth(), "Alice");
            String bob = bindMinecraft(runtime.auth(), "Bob");
            String admin = bindMinecraft(runtime.auth(), "Admin");
            UUID adminPlayer = runtime.auth().authenticate(admin).playerId;
            bindQq(runtime, bob);
            bindQq(runtime, admin);
            MonitorRuntime.await(runtime.write(sql -> runtime.auth().setAdmin(sql, adminPlayer, true)));
            String unbound = runtime.auth().register("Unbound", "test-password");
            assertEquals(403, request(runtime, dashboard, unbound, "GET", "", null).status);

            JsonObject configBody = new JsonObject();
            configBody.addProperty("name", "个人提醒");
            configBody.addProperty("scope", "MODEL");
            configBody.addProperty("targetKey", "meta:43");
            configBody.addProperty("ruleType", "STOPPED_RUNNING");
            configBody.addProperty("recipientScope", "SELF");
            configBody.addProperty("category", "NOTICE");
            configBody.addProperty("qqMode", "PRIVATE_ONLY");
            configBody.addProperty("notifyGame", true);
            configBody.addProperty("notifyQq", false);
            assertEquals(403, request(runtime, dashboard, alice, "GET", "", null).status);
            assertEquals(403, request(runtime, dashboard, alice, "POST", "", configBody).status);
            assertEquals(403, request(runtime, dashboard, alice, "PATCH", "/1", configBody).status);
            assertEquals(403, request(runtime, dashboard, alice, "DELETE", "/1", null).status);
            bindQq(runtime, alice);
            configBody.addProperty("creatorName", "伪造的创建者");
            Reply created = request(runtime, dashboard, alice, "POST", "", configBody);
            assertEquals(201, created.status, () -> String.valueOf(created.body));
            JsonObject rule = created.body.getAsJsonObject();
            String privatePath = "/" + rule.get("id").getAsLong();
            assertEquals("Alice", rule.get("creatorName").getAsString());
            assertFalse(rule.has("creatorPlayerId"));
            assertFalse(rule.get("notifyQq").getAsBoolean());
            assertTrue(rule.get("notifyGame").getAsBoolean());
            Reply ownRules = request(runtime, dashboard, alice, "GET", "", null);
            assertEquals(1, ownRules.body.getAsJsonArray().size());
            assertEquals(0, request(runtime, dashboard, bob, "GET", "", null).body.getAsJsonArray().size());
            assertEquals(1, request(runtime, dashboard, admin, "GET", "", null).body.getAsJsonArray().size());

            JsonObject rename = new JsonObject();
            rename.addProperty("name", "改名后的私有规则");
            assertEquals(404, request(runtime, dashboard, bob, "PATCH", privatePath, rename).status);
            assertEquals(404, request(runtime, dashboard, bob, "DELETE", privatePath, null).status);
            Reply renamed = request(runtime, dashboard, admin, "PATCH", privatePath, rename);
            assertEquals(200, renamed.status);
            assertEquals("Alice", renamed.body.getAsJsonObject().get("creatorName").getAsString());

            configBody.addProperty("name", "共享规则");
            configBody.addProperty("recipientScope", "ALL");
            Reply publicRule = request(runtime, dashboard, alice, "POST", "", configBody);
            assertEquals(201, publicRule.status);
            String publicPath = "/" + publicRule.body.getAsJsonObject().get("id").getAsLong();
            JsonObject makePrivate = new JsonObject();
            makePrivate.addProperty("recipientScope", "SELF");
            assertEquals(403, request(runtime, dashboard, bob, "PATCH", publicPath, makePrivate).status);
            assertEquals(1, request(runtime, dashboard, bob, "GET", "", null).body.getAsJsonArray().size());
            assertEquals(200, request(runtime, dashboard, alice, "PATCH", publicPath, makePrivate).status);
            assertEquals(0, request(runtime, dashboard, bob, "GET", "", null).body.getAsJsonArray().size());
        }
    }

    @Test
    void quickEndpointAcceptsANewMachineAndUsesTheCanonicalPreset() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            UUID world = UUID.randomUUID();
            UUID machine = UUID.randomUUID();
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            setLocalQqApp(runtime);
            RuntimeDashboard dashboard = new RuntimeDashboard(runtime);
            String alice = bindMinecraft(runtime.auth(), "Alice");
            long now = System.currentTimeMillis();
            runtime.publish(new MachineSnapshot(machine, world, 0, 0, 60, 0, 43, "研磨机", "GtMachine",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, null,
                MachineSnapshot.EnergyKind.EU, now, 1, 1, 1, 10, 40L, null));

            JsonObject draft = new JsonObject();
            draft.addProperty("machineId", machine.toString());
            draft.addProperty("ruleType", "STOPPED_RUNNING");
            assertEquals(403, request(runtime, dashboard, alice, "POST", "/quick", draft).status);
            bindQq(runtime, alice);
            draft.addProperty("ruleType", "LOW_ENERGY_DRAW");
            assertEquals(400, request(runtime, dashboard, alice, "POST", "/quick", draft).status);
            draft.addProperty("ruleType", "STOPPED_RUNNING");
            draft.addProperty("notifyQq", false);
            draft.addProperty("recipientScope", "ALL");
            Reply first = request(runtime, dashboard, alice, "POST", "/quick", draft);
            assertEquals(201, first.status, () -> String.valueOf(first.body));
            JsonObject rule = first.body.getAsJsonObject();
            assertEquals("SELF", rule.get("recipientScope").getAsString());
            assertEquals("PREFER_PRIVATE", rule.get("qqMode").getAsString());
            assertEquals("NOTICE", rule.get("category").getAsString());
            assertEquals("Alice", rule.get("creatorName").getAsString());
            assertEquals(15, rule.get("graceSeconds").getAsInt());
            assertTrue(rule.get("notifyQq").getAsBoolean());
            assertTrue(rule.get("notifyGame").getAsBoolean());
            assertTrue(rule.get("oneShot").getAsBoolean());
            Reply repeated = request(runtime, dashboard, alice, "POST", "/quick", draft);
            assertEquals(rule.get("id"), repeated.body.getAsJsonObject().get("id"));
            assertEquals(1, request(runtime, dashboard, alice, "GET", "", null).body.getAsJsonArray().size());
        }
    }

    @Test
    void failedRevocationRollsBackTheRuleEditAndLeavesTheQueueUnchanged() throws Exception {
        Path server = Files.createDirectory(base.resolve("rule-edit-rollback"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(UUID.randomUUID());
            MonitorRuntime.await(runtime.reload());
            setLocalQqApp(runtime);
            RuntimeDashboard dashboard = new RuntimeDashboard(runtime);
            String alice = bindMinecraft(runtime.auth(), "Alice");
            bindQq(runtime, alice);
            JsonObject draft = new JsonObject();
            draft.addProperty("name", "公开提醒");
            draft.addProperty("scope", "MODEL");
            draft.addProperty("targetKey", "meta:43");
            draft.addProperty("ruleType", "PROLONGED_IDLE");
            draft.addProperty("recipientScope", "ALL");
            draft.addProperty("category", "NOTICE");
            draft.addProperty("qqMode", "PRIVATE_ONLY");
            draft.addProperty("notifyGame", true);
            Reply created = request(runtime, dashboard, alice, "POST", "", draft);
            assertEquals(201, created.status);
            long ruleId = created.body.getAsJsonObject().get("id").getAsLong();
            long now = System.currentTimeMillis();
            MonitorRuntime.await(runtime.write(sql -> {
                // 条件已经结束，仅留一条未发的公开通知。
                assertTrue(InGameAlerts.queueRule(sql, new InGameAlerts.Alert(1, UUID.randomUUID(), "研磨机",
                    0, 0, 60, 0, Kind.PROLONGED_IDLE, Change.STARTED, "公开提醒", now, null, true, ruleId),
                    false, Collections.emptySet(), now));
                try (Statement setup = sql.createStatement()) {
                    setup.execute("CREATE TRIGGER fail_revocation BEFORE DELETE ON chat_rule_outbox"
                        + " BEGIN SELECT RAISE(ABORT, 'fixture revocation failure'); END");
                }
                return null;
            }));

            JsonObject edit = new JsonObject();
            edit.addProperty("recipientScope", "SELF");
            IOException failed = assertThrows(IOException.class,
                () -> request(runtime, dashboard, alice, "PATCH", "/" + ruleId, edit));
            assertTrue(failed.getCause().getMessage().contains("fixture revocation failure"));
            Reply unchanged = request(runtime, dashboard, alice, "GET", "", null);
            assertEquals("ALL", unchanged.body.getAsJsonArray().get(0).getAsJsonObject().get("recipientScope").getAsString());
            assertEquals("ALL", runtime.alertRules().get(0).recipientScope);
            assertEquals(1, pendingGameDeliveries(runtime));

            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement setup = sql.createStatement()) {
                    setup.execute("DROP TRIGGER fail_revocation");
                }
                return null;
            }));
            Reply patched = request(runtime, dashboard, alice, "PATCH", "/" + ruleId, edit);
            assertEquals(200, patched.status);
            assertEquals("SELF", patched.body.getAsJsonObject().get("recipientScope").getAsString());
            assertEquals(0, pendingGameDeliveries(runtime));
        }
    }

    private static int pendingGameDeliveries(MonitorRuntime runtime) throws Exception {
        return runtime.read(sql -> {
            try (Statement query = sql.createStatement();
                ResultSet rows = query.executeQuery("SELECT count(*) FROM chat_rule_outbox")) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        });
    }

    private static String bindMinecraft(DashboardAuth auth, String username) throws Exception {
        String token = auth.register(username, "test-password");
        DashboardAuth.Principal account = auth.authenticate(token);
        String code = auth.createChallenge(account).code;
        assertTrue(auth.confirm(code, UUID.randomUUID(), username));
        assertEquals("bound", auth.claim(account));
        return token;
    }

    private static void setLocalQqApp(MonitorRuntime runtime) throws Exception {
        // 绑定校验使用实际的账号分区，测试中的机器人始终停用。
        QqConfig qq = new QqConfig(false, TEST_QQ_APP, null, "测试", QqConfig.Route.DISABLED,
            600, 10, true, 20, 10, Collections.emptySet(), 30);
        runtime.qq().fenceConfiguration(qq);
        assertTrue(MonitorRuntime.await(runtime.qq().configure(qq)));
    }

    private static void bindQq(MonitorRuntime runtime, String token) throws Exception {
        UUID player = runtime.auth().authenticate(token).playerId;
        MonitorRuntime.await(runtime.write(connection -> {
            try (PreparedStatement sql = connection.prepareStatement(
                "INSERT INTO qq_bindings(app,player,openid) VALUES(?,?,?)")) {
                sql.setString(1, TEST_QQ_APP);
                sql.setString(2, player.toString());
                sql.setString(3, "fixture-" + player);
                sql.executeUpdate();
            }
            return null;
        }));
    }

    private static Reply request(MonitorRuntime runtime, RuntimeDashboard dashboard, String token, String method,
        String suffix, JsonObject body) throws Exception {
        // 在不启用监听端口的情况下走实际后端路由和已认证会话。
        Constructor<DashboardBackend.Request> constructor = DashboardBackend.Request.class.getDeclaredConstructor(
            String.class, String.class, Map.class, JsonObject.class, DashboardAuth.Principal.class);
        constructor.setAccessible(true);
        DashboardBackend.Request request = constructor.newInstance(method, "/alert-rules" + suffix,
            Collections.emptyMap(), body == null ? new JsonObject() : body, runtime.auth().authenticate(token));
        DashboardBackend.Response response = dashboard.handle(request);
        return new Reply(response.status, new Gson().toJsonTree(response.body));
    }

    private static final class Reply {
        final int status;
        final JsonElement body;

        Reply(int status, JsonElement body) {
            this.status = status;
            this.body = body;
        }
    }
}
