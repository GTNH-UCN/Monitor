package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.qq.QqStore;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class LegacyRuleRecoveryTest {

    @TempDir
    Path server;

    @Test
    void migratedQqDeliveryRecoversWithTheAggregateAfterBothThresholdsClear() throws Exception {
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        Path database = MonitorConfig.load(config, server).databasePath;
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        long now = System.currentTimeMillis();
        long started = now - 5_000;
        Files.createDirectories(database.getParent());
        try (MonitorDatabase db = MonitorDatabase.open(database, started)) {
            db.recordSnapshot(snapshot(world, machine, 1, started, 25));
            db.execute(sql -> {
                QqStore.initialize(sql);
                MonitorHistory.createAlertRule(sql, "先前发送的规则", "MACHINE", machine.toString(), "研磨机",
                    "LOW_ENERGY_DRAW", 0, 100L, true, true, owner, started);
                MonitorHistory.createAlertRule(sql, "静默的重叠规则", "MACHINE", machine.toString(), "研磨机",
                    "LOW_ENERGY_DRAW", 0, 50L, true, false, owner, started);
                return null;
            });
            // 旧版只保存机器级故障及投递编号，没有逐规则活动事件。
            db.recordCustomAlert(new FaultObservation(machine, 1, 1, started, Change.STARTED,
                Kind.LOW_ENERGY_DRAW, "升级前故障"),
                (sql, id, event) -> seedQqDelivery(sql, id, machine, started, "DONE"));
        }

        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(snapshot(world, machine, 1, now + 1_000, 75));
            tick(runtime, now + 1_000);
            assertTrue(runtime.openKinds(machine).contains(Kind.LOW_ENERGY_DRAW));
            assertNull(runtime.read(LegacyRuleRecoveryTest::qqRecoveredAt));

            runtime.publish(snapshot(world, machine, 2, now + 2_000, 125));
            tick(runtime, now + 2_000);
            assertFalse(runtime.openKinds(machine).contains(Kind.LOW_ENERGY_DRAW));
            assertEquals(Long.valueOf(now + 2_000), runtime.read(LegacyRuleRecoveryTest::qqRecoveredAt));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void narrowingLegacyRuleCancelsPublicDeliveriesUnlessAnOverlappingPublicRuleStillMatches(boolean hasPublicSibling)
        throws Exception {
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        Path database = MonitorConfig.load(config, server).databasePath;
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        long now = System.currentTimeMillis();
        Files.createDirectories(database.getParent());
        long ruleId;
        try (MonitorDatabase db = MonitorDatabase.open(database, now)) {
            db.recordSnapshot(snapshot(world, machine, 1, now, 25));
            ruleId = db.execute(sql -> {
                QqStore.initialize(sql);
                InGameAlerts.initialize(sql);
                try (PreparedStatement account = sql.prepareStatement(
                    "INSERT INTO web_accounts(id,username,password,player_id) VALUES(?,'owner','fixture',?)")) {
                    account.setString(1, owner.toString());
                    account.setString(2, UUID.randomUUID().toString());
                    account.executeUpdate();
                }
                MonitorHistory.AlertRule edited = MonitorHistory.createAlertRule(sql, "将改为个人规则", "MACHINE",
                    machine.toString(), "研磨机", "LOW_ENERGY_DRAW", 0, 100L, true, true, owner, now);
                if (hasPublicSibling) {
                    MonitorHistory.createAlertRule(sql, "仍公开的同类规则", "MACHINE", machine.toString(), "研磨机",
                        "LOW_ENERGY_DRAW", 0, 50L, true, true, owner, now);
                }
                return edited.id;
            });
            db.recordCustomAlert(new FaultObservation(machine, 1, 1, now, Change.STARTED, Kind.LOW_ENERGY_DRAW,
                "升级前故障"), (sql, incident, event) -> {
                    seedQqDelivery(sql, incident, machine, now, "COLLECTING");
                    assertTrue(InGameAlerts.tryClaimStart(sql, incident));
                });
        }

        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            MonitorRuntime.await(runtime.write(sql -> {
                MonitorHistory.AlertRule rule = MonitorHistory.alertRule(sql, ruleId);
                MonitorHistory.AlertDelivery privateDelivery = new MonitorHistory.AlertDelivery(
                    true, true, "SELF", "PRIVATE_ONLY", "FAULT", false);
                MonitorHistory.updateAlertRule(sql, rule.id, rule.name, rule.scope, rule.targets, rule.ruleType,
                    rule.graceSeconds, rule.threshold, true, privateDelivery, owner, now + 1_000);
                runtime.refreshAlertRules();
                return null;
            }));
            runtime.read(sql -> {
                try (PreparedStatement query = sql.prepareStatement("SELECT f.removed, EXISTS(SELECT 1"
                    + " FROM chat_alert_incidents c WHERE c.incident_id=f.incident_id) FROM qq_faults f");
                    ResultSet row = query.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(!hasPublicSibling, row.getBoolean(1));
                    assertEquals(hasPublicSibling, row.getBoolean(2));
                    assertFalse(row.next());
                }
                return null;
            });
        }
    }

    private static MachineSnapshot snapshot(UUID world, UUID machine, long sequence, long now, long energy) {
        return new MachineSnapshot(machine, world, 0, 0, 60, 0, 43, "研磨机", "GtMachine",
            Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU, now, sequence, sequence, 1, 10,
            energy, null);
    }

    private static void seedQqDelivery(Connection connection, long incident, UUID machine, long started, String phase)
        throws SQLException {
        try (PreparedStatement batch = connection.prepareStatement(
            "INSERT INTO qq_batches(id,app,phase,route,send_at,expires) VALUES(1,'legacy',?,'GROUP_ONLY',?,?)");
            PreparedStatement delivery = connection.prepareStatement("INSERT INTO qq_faults"
                + "(incident_id,app,batch,machine,name,dimension,x,y,z,kind,started)"
                + " VALUES(?,'legacy',1,?,'研磨机',0,0,60,0,'LOW_ENERGY_DRAW',?)")) {
            batch.setString(1, phase);
            batch.setLong(2, started);
            batch.setLong(3, started + 60_000);
            batch.executeUpdate();
            delivery.setLong(1, incident);
            delivery.setString(2, machine.toString());
            delivery.setLong(3, started);
            delivery.executeUpdate();
        }
    }

    private static Long qqRecoveredAt(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT removed,recovered FROM qq_faults");
            ResultSet row = query.executeQuery()) {
            assertTrue(row.next());
            assertFalse(row.getBoolean(1));
            long recovered = row.getLong(2);
            return row.wasNull() ? null : recovered;
        }
    }

    private static void tick(MonitorRuntime runtime, long now) throws Exception {
        MonitorRuntime.await(runtime.submit(() -> {
            runtime.tickStorage(now);
            return null;
        }));
    }
}
