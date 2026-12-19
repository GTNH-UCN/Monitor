package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlite.JDBC;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.storage.EnergyQuery;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class MonitorRuntimeTest {

    @TempDir
    Path base;

    @Test
    void startupGapsSurviveDelayedStorageOpenAndKeepEarliestTime() throws Exception {
        Path server = Files.createDirectory(base.resolve("delayed-start"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(UUID.randomUUID());
            runtime.startupGap(now - 500, true);
            runtime.startupGap(now - 1000, true);
            runtime.startupGap(now - 2000, false);
            MonitorRuntime.await(runtime.reload());
            runStorageTick(runtime, now);
            assertEquals(2L, runtime.droppedRecipes());
            assertEquals(1L, runtime.droppedFaults());
            runtime.read(sql -> {
                try (Statement q = sql.createStatement();
                    ResultSet row = q.executeQuery("SELECT (SELECT min(from_at) FROM data_gaps WHERE reason='observation_queue'),"
                        + " (SELECT min(from_at) FROM recipe_gaps WHERE reason='recipe_queue')")) {
                    assertTrue(row.next());
                    assertEquals(now - 2000, row.getLong(1));
                    assertEquals(now - 1000, row.getLong(2));
                }
                return null;
            });
        }
    }

    @Test
    void reconcilesBothStartupOrdersAndNeverRestoresArchivedSnapshots() throws Exception {
        Path server = Files.createDirectory(base.resolve("identity-server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 1, now);
        MachineSnapshot missing = machine(world, 2, now);
        MachineSnapshot current = machine(world, 1, now + 1);
        MachineSnapshot newest = machine(world, 1, now + 2);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(old);
            runtime.publish(missing);
        }
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            runtime.publish(current);
            MonitorRuntime.await(runtime.reload());
            assertEquals(2, runtime.live().size());
            assertFalse(runtime.live().containsKey(old.machineId));
            runtime.archiveMissing(runtime.live().get(missing.machineId));
            assertEquals(1, runtime.live().size());
        }
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            assertEquals(1, runtime.live().size());
            assertEquals(current.machineId, runtime.currentId(old.machineId));
            runtime.publish(newest);
            assertEquals(Collections.singleton(newest.machineId), runtime.live().keySet());
            runtime.fault(current, new FaultObservation(current.machineId, 9, 1, now + 3,
                FaultObservation.Change.STARTED, FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
        }
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            assertEquals(Collections.singleton(newest.machineId), runtime.live().keySet());
            assertEquals(newest.machineId, runtime.currentId(old.machineId));
            assertEquals(2, runtime.priorIds(newest.machineId).size());
            assertEquals(1L, runtime.identityStats().get("archived").longValue());
            assertEquals(newest.machineId, MachineTeleport.resolve(runtime, old.machineId).machineId);
            assertEquals(404, assertThrows(MachineTeleport.Rejected.class,
                () -> MachineTeleport.resolve(runtime, missing.machineId)).status);
            assertEquals(newest.machineId.toString(), new RuntimeDashboard(runtime).machineDetail(old.machineId)
                .get("machineId").getAsString());
            assertTrue(runtime.read(sql -> MonitorHistory.activeKinds(sql, world)).isEmpty());
        }
    }

    @Test
    void queuedFaultSurvivesRollbackAndRecoveryAcrossTwoRekeys() throws Exception {
        Path server = Files.createDirectory(base.resolve("queued-rekey"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 1, now);
        MachineSnapshot next = withActivity(machine(world, 1, now), Activity.RUNNING, now + 2, 10, 2);
        MachineSnapshot last = withActivity(machine(world, 1, now), Activity.IDLE, now + 4, 20, 4);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(old);
            runtime.fault(old, new FaultObservation(old.machineId, 4, 1, now + 1, FaultObservation.Change.STARTED,
                FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            runtime.publish(next);
            assertTrue(runtime.openNativeKinds(next.machineId).contains(FaultObservation.Kind.ELECTRIC_POWER_LOSS));
            runtime.fault(next, new FaultObservation(next.machineId, 11, 3, now + 3, FaultObservation.Change.RECOVERED,
                FaultObservation.Kind.ELECTRIC_POWER_LOSS, null));
            runtime.publish(last);
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement q = sql.createStatement()) {
                    q.execute("CREATE TRIGGER fail_rekey BEFORE INSERT ON machine_identity"
                        + " BEGIN SELECT RAISE(ABORT, 'retry'); END");
                }
                return null;
            }));
            runStorageTick(runtime, now + 5);
            assertNotNull(runtime.storageError());
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement q = sql.createStatement();
                    ResultSet rows = q.executeQuery("SELECT count(*) FROM fault_incidents")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                try (Statement q = sql.createStatement()) {
                    q.execute("DROP TRIGGER fail_rekey");
                }
                return null;
            }));
            runStorageTick(runtime, now + 6);
            assertNull(runtime.storageError());
            assertEquals(last.machineId, runtime.currentId(old.machineId));
            assertTrue(runtime.openKinds(last.machineId).isEmpty());
            runtime.read(sql -> {
                try (Statement q = sql.createStatement();
                    ResultSet rows = q.executeQuery("SELECT started_at,ended_at,end_change,id FROM fault_incidents")) {
                    assertTrue(rows.next());
                    assertEquals(now + 1, rows.getLong(1));
                    assertEquals(now + 3, rows.getLong(2));
                    assertEquals("RECOVERED", rows.getString(3));
                    MonitorHistory.Fault fault = MonitorHistory.fault(sql, rows.getLong(4));
                    assertEquals(old.machineId, fault.originalMachineId);
                    assertEquals(last.machineId, fault.machineId);
                    assertFalse(rows.next());
                }
                return null;
            });
        }
    }

    @Test
    void evictedUnloadedMachineKeepsPositionAndRecoveryWaitsForNextSnapshotBatch() throws Exception {
        Path server = Files.createDirectory(base.resolve("evicted-rekey"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 0, now);
        MachineSnapshot next = withActivity(machine(world, 0, now), Activity.IDLE, now + 3, 10, 3);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(old);
            runtime.fault(old, new FaultObservation(old.machineId, 2, 1, now, FaultObservation.Change.STARTED,
                FaultObservation.Kind.STEAM_SUPPLY_LOSS, "steam"));
            runtime.publish(old.withAvailability(Availability.UNLOADED, now + 1, 3, 2));
            runStorageTick(runtime, now + 1);
            for (int i = 1; i < 32_768; i++) {
                MachineSnapshot loaded = machine(world, i, now);
                runtime.live().put(loaded.machineId, loaded);
            }
            runtime.publish(machine(world, 32_768, now + 2));
            assertFalse(runtime.live().containsKey(old.machineId));
            runtime.live().clear();
            for (int i = 1; i < 512; i++) runtime.publish(machine(world, i, now + 2));
            runtime.publish(next);
            runtime.fault(next, new FaultObservation(next.machineId, 11, 3, now + 3, FaultObservation.Change.RECOVERED,
                FaultObservation.Kind.STEAM_SUPPLY_LOSS, null));
            runStorageTick(runtime, now + 4);
            assertEquals(old.machineId, runtime.currentId(old.machineId));
            runStorageTick(runtime, now + 5);
            assertNull(runtime.storageError());
            assertEquals(next.machineId, runtime.currentId(old.machineId));
            assertTrue(runtime.openNativeKinds(next.machineId).isEmpty());
            assertTrue(runtime.read(sql -> MonitorHistory.activeKinds(sql, world)).isEmpty());
        }
    }

    @Test
    void identityChangesPreserveUnrelatedGraceAndOnlyMigrateCommittedAlerts() throws Exception {
        Path server = Files.createDirectory(base.resolve("identity-alerts"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot waiting = machine(world, 1, now);
        MachineSnapshot old = machine(world, 2, now);
        MachineSnapshot gone = machine(world, 3, now);
        MachineSnapshot current = withActivity(machine(world, 2, now), Activity.IDLE, now + 541_000, 20, 20);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runtime.publish(waiting);
            runtime.publish(old);
            runtime.publish(gone);
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                MonitorHistory.createAlertRule(sql, "等待十分钟", "MACHINE", waiting.machineId.toString(), null,
                    "PROLONGED_IDLE", 600, null, true, true, UUID.randomUUID(), now);
                for (MachineSnapshot machine : new MachineSnapshot[] {old, gone}) {
                    MonitorHistory.createAlertRule(sql, "立即停机", "MACHINE", machine.machineId.toString(), null,
                        "STOPPED_RUNNING", 0, null, true, true, UUID.randomUUID(), now);
                }
                return null;
            })));
            for (MachineSnapshot machine : new MachineSnapshot[] {waiting, old, gone}) {
                runtime.publish(withActivity(machine, Activity.IDLE, now + 1_000, 10, 10));
            }
            runStorageTick(runtime, now + 1_000);
            assertTrue(runtime.openKinds(old.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
            assertTrue(runtime.openKinds(gone.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
            MachineSnapshot unloaded = gone.withAvailability(Availability.UNLOADED, now + 2_000, 11, 11);
            runtime.publish(unloaded);
            runStorageTick(runtime, now + 2_000);
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement statement = sql.createStatement()) {
                    statement.execute("CREATE TRIGGER abort_identity BEFORE INSERT ON machine_identity"
                        + " BEGIN SELECT RAISE(ABORT, 'identity rollback'); END");
                }
                return null;
            }));
            runtime.publish(current);
            runtime.archiveMissing(unloaded);
            // 在身份事务提交前编辑另一台机器的规则，不能将暂时隐藏的旧 UUID 判作失效。
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql ->
                MonitorHistory.createAlertRule(sql, "其他机器拆除", "MACHINE", waiting.machineId.toString(), null,
                    "MACHINE_REMOVED", 0, null, true, true, UUID.randomUUID(), now + 540_000))));
            runStorageTick(runtime, now + 541_000);
            assertNotNull(runtime.storageError());
            assertEquals(old.machineId, runtime.currentId(old.machineId));
            assertTrue(runtime.openKinds(old.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement statement = sql.createStatement()) {
                    statement.execute("DROP TRIGGER abort_identity");
                }
                return null;
            }));
            runStorageTick(runtime, now + 542_000);
            assertNull(runtime.storageError());
            assertEquals(current.machineId, runtime.currentId(old.machineId));
            assertTrue(runtime.openKinds(old.machineId).isEmpty());
            assertTrue(runtime.openKinds(gone.machineId).isEmpty());
            assertTrue(runtime.openKinds(current.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
            java.util.List<InGameAlerts.Alert> moved = runtime.inGameAlerts().drainPending();
            assertEquals(1, moved.size());
            assertEquals(current.machineId, moved.get(0).machineId);
            assertTrue(runtime.openKinds(waiting.machineId).isEmpty());
            runStorageTick(runtime, now + 601_000);
            assertTrue(runtime.openKinds(waiting.machineId).contains(FaultObservation.Kind.PROLONGED_IDLE));
            assertEquals(1, runtime.inGameAlerts().drainPending().size());
            runtime.publish(withActivity(current, Activity.RUNNING, now + 602_000, 21, 21));
            runStorageTick(runtime, now + 602_000);
            assertTrue(runtime.openKinds(current.machineId).isEmpty());
            assertEquals(FaultObservation.Change.RECOVERED, runtime.inGameAlerts().drainPending().get(0).change);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 511, 512})
    void confirmedVacancySeparatesRebuiltMachineEvenWhenItRekeysBeforeFlush(int padding) throws Exception {
        Path server = Files.createDirectory(base.resolve("vacancy"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 1, now).withAvailability(Availability.UNLOADED, now, 4, 1);
        MachineSnapshot rebuilt = withActivity(machine(world, 1, now), Activity.RUNNING, now + 1, 10, 2);
        MachineSnapshot last = withActivity(machine(world, 1, now), Activity.IDLE, now + 2, 20, 3);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            if (padding > 0) {
                runtime.publish(old);
                runStorageTick(runtime, now);
            }
            for (int i = 0; i < padding; i++) runtime.publish(machine(world, i + 2, now));
            if (padding == 0) runtime.publish(old);
            runtime.archiveMissing(old);
            runtime.publish(rebuilt);
            runtime.publish(last);
            runStorageTick(runtime, now + 3);
            runStorageTick(runtime, now + 4);
            assertNull(runtime.storageError());
            assertEquals(old.machineId, runtime.currentId(old.machineId));
            assertEquals(last.machineId, runtime.currentId(rebuilt.machineId));
            assertEquals(1L, runtime.identityStats().get("archived").longValue());
            assertEquals(Collections.singletonList(rebuilt.machineId), runtime.priorIds(last.machineId));
            assertThrows(MachineTeleport.Rejected.class, () -> MachineTeleport.resolve(runtime, old.machineId));
        }
    }

    @Test
    void linkedMachineArchiveRetiresDetachedAlertAndPreservesFaultHistory() throws Exception {
        Path server = Files.createDirectory(base.resolve("linked-removal"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 1, now);
        MachineSnapshot current = withActivity(machine(world, 1, now), Activity.RUNNING, now + 1, 10, 2);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runtime.publish(old);
            runtime.publish(current);
            runStorageTick(runtime, now + 1);
            assertEquals(current.machineId, runtime.currentId(old.machineId));
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql ->
                MonitorHistory.createAlertRule(sql, "拆机故障", "MACHINE",
                    Collections.singletonList(new MonitorHistory.AlertRuleTarget(current.machineId.toString(), null)),
                    "MACHINE_REMOVED", 0, null, true,
                    new MonitorHistory.AlertDelivery(false, true, "ALL", "PRIVATE_ONLY", "FAULT", true),
                    UUID.randomUUID(), now + 2))));
            runtime.publish(current.withAvailability(Availability.REMOVED, now + 3, 11, 3));
            runStorageTick(runtime, now + 1000);
            assertEquals(1, runtime.read(sql -> RuleAlertEvents.inWorld(sql, world, true)).size());
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement q = sql.createStatement()) {
                    q.execute("CREATE TEMP TABLE before_archive AS SELECT * FROM active_rule_alerts");
                }
                return null;
            }));
            assertEquals(1, runtime.inGameAlerts().drainPending().size());
            assertThrows(MachineTeleport.Rejected.class, () -> MachineTeleport.resolve(runtime, old.machineId));
            runStorageTick(runtime, now + TimeUnit.DAYS.toMillis(1) + 2000);
            assertNull(runtime.storageError());
            assertFalse(runtime.live().containsKey(current.machineId));
            assertTrue(runtime.read(sql -> RuleAlertEvents.inWorld(sql, world, false)).isEmpty());
            // 模拟旧版在归档期间漏掉的事件，再次初始化时也应收敛。
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement q = sql.createStatement()) {
                    q.execute("INSERT INTO active_rule_alerts SELECT * FROM before_archive");
                }
                RuleAlertEvents.initialize(sql);
                return null;
            }));
            assertTrue(runtime.read(sql -> RuleAlertEvents.inWorld(sql, world, true)).isEmpty());
            runtime.read(sql -> {
                try (Statement q = sql.createStatement(); ResultSet row = q.executeQuery(
                    "SELECT end_change FROM fault_incidents WHERE kind='MACHINE_REMOVED'")) {
                    assertTrue(row.next());
                    assertEquals("REMOVED", row.getString(1));
                }
                return null;
            });
        }
    }

    @Test
    void archiveAfterRekeyInOneBatchCancelsQueuedNativeAlertsButKeepsHistory() throws Exception {
        Path server = Files.createDirectory(base.resolve("archive-notify"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot old = machine(world, 1, now);
        MachineSnapshot next = machine(world, 1, now).withAvailability(Availability.UNLOADED, now + 1, 10, 2);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(old);
            runtime.fault(old, new FaultObservation(old.machineId, 4, 1, now, FaultObservation.Change.STARTED,
                FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            runtime.publish(next);
            runtime.archiveMissing(next);
            runStorageTick(runtime, now + 2);
            assertNull(runtime.storageError());
            assertEquals(next.machineId, runtime.currentId(old.machineId));
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
            assertTrue(runtime.openKinds(next.machineId).isEmpty());
            assertTrue(runtime.read(sql -> MonitorHistory.activeKinds(sql, world)).isEmpty());
        }
    }

    @Test
    void rejectedArchiveRestoresTheMoreRecentPersistedSnapshot() throws Exception {
        Path server = Files.createDirectory(base.resolve("identity-stale"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            MachineSnapshot old = machine(world, 1, now).withAvailability(Availability.UNLOADED, now, 3, 3);
            runtime.publish(old);
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement statement = sql.createStatement()) {
                    statement.executeUpdate("UPDATE machines SET sequence=4,snapshot_json=json_set(snapshot_json,'$.sequence',4)");
                }
                return null;
            }));
            runtime.archiveMissing(old);
            runStorageTick(runtime, now + 1_000);
            assertNull(runtime.storageError());
            assertEquals(4, runtime.live().get(old.machineId).sequence);
            assertEquals(0, runtime.identityStats().get("archived").longValue());
        }
    }

    @Test
    void drainsMultipleFaultBatchesAtShutdownAndRestoresOnlyTheActiveWorld() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID oldWorld = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            for (int i = 0; i < 650; i++) {
                MachineSnapshot snapshot = machine(i == 0 ? oldWorld : world, i, now);
                runtime.publish(snapshot);
                runtime.fault(snapshot, new FaultObservation(snapshot.machineId, snapshot.sequence + 1, 2, now,
                    FaultObservation.Change.STARTED, FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            }
        }
        Path database = base.resolve("server-monitor-data/monitor.db");
        try (Connection reader = new JDBC().connect("jdbc:sqlite:" + database, new Properties());
            Statement sql = reader.createStatement();
            ResultSet result = sql.executeQuery("SELECT count(*) FROM fault_incidents")) {
            assertTrue(result.next());
            assertEquals(650, result.getInt(1));
        }
        try (MonitorRuntime next = new MonitorRuntime(config, server)) {
            next.setWorldId(world);
            MonitorRuntime.await(next.reload());
            assertEquals(649, next.live().size());
            assertTrue(next.live().values().stream().allMatch(row -> row.availability == Availability.UNKNOWN));
        }
    }

    @Test
    void guestEnergyHistoryUsesActualTicksAndSharedResponse() throws Exception {
        Path server = Files.createDirectory(base.resolve("energy-api"));
        Path config = server.resolve("gtnhmonitor.json");
        int port = availableLoopbackPort();
        Files.write(config, ("{\"web\":{\"port\":" + port + "}}").getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long start = System.currentTimeMillis() / 10_000 * 10_000 - 30_000;
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            Map<String, Object> type = new HashMap<>();
            type.put("metaId", 301);
            type.put("localNameKey", "gt.blockmachines.basicmachine.macerator.tier.01.name");
            type.put("adapter", "basic");
            runtime.setCoverage(Collections.singletonList(type));
            MonitorRuntime.await(runtime.reload());
            MachineSnapshot a = machine(world, 1, start);
            MachineSnapshot b = machine(world, 2, start);
            runtime.publish(a);
            runtime.publish(b);
            runStorageTick(runtime, start);
            // 1 秒只推进 12 tick。两台各为 24 EU/t，区间应为 576 EU，分母仍是 12。
            runtime.publish(withActivity(a, Activity.IDLE, start + 1000, 7, 13));
            runtime.publish(withActivity(b, Activity.IDLE, start + 1000, 8, 13));
            runStorageTick(runtime, start + 1000);
            String path = "/api/v1/statistics/energy?from=" + start + "&to=" + (start + 20_000);
            assertEquals(10_000, getJson(port, "/api/v1/statistics/energy").get("bucketMs").getAsInt());
            JsonObject report = getJson(port, path + "&groupBy=type&voltageTier=-1");
            assertEquals("576", report.get("totalEu").getAsString());
            assertEquals(48, report.get("averageEut").getAsDouble());
            assertEquals("研磨机", report.getAsJsonArray("series").get(0).getAsJsonObject().get("name").getAsString());
            assertTrue(report.getAsJsonArray("series").get(0).getAsJsonObject().getAsJsonArray("eu").get(1).isJsonNull());
            String drill = path + "&machineTypeKey=basicmachine.macerator";
            HttpURLConnection first = request(port, drill);
            HttpURLConnection repeat = request(port, drill);
            HttpURLConnection invalid = request(port, path + "&groupBy=machineId");
            try {
                assertEquals(200, first.getResponseCode());
                String tag = first.getHeaderField("ETag");
                assertNotNull(tag);
                repeat.setRequestProperty("If-None-Match", tag);
                assertEquals(304, repeat.getResponseCode());
                assertEquals(400, invalid.getResponseCode());
            } finally {
                invalid.disconnect();
                repeat.disconnect();
                first.disconnect();
            }
        }
    }

    @Test
    void tickClockPreservesStallsAndDropsBoundariesOnWallClockReversal() {
        MachineType type = new MachineType(1, null, "multiblock");
        EnergyMeter meter = new EnergyMeter(id -> type);
        meter.observe(9, 9_987);
        meter.observe(10, 10_000);
        meter.observe(11, 31_000);
        assertEquals(9, meter.boundaryTick(10_000));
        assertEquals(10, meter.boundaryTick(20_000));
        assertEquals(10, meter.boundaryTick(30_000));
        assertEquals("9223372036854775808", meter.consumption(1, Long.MIN_VALUE));
        meter.observe(12, 5_000);
        assertEquals(-1, meter.boundaryTick(10_000));
        assertEquals(-1, meter.boundaryTick(30_000));
    }

    @Test
    void guestRecipeQueryReadsCommittedRunsAndReportsInvalidCursors() throws Exception {
        Path server = Files.createDirectory(base.resolve("recipe-api"));
        Path config = server.resolve("gtnhmonitor.json");
        int port = availableLoopbackPort();
        Files.write(config, ("{\"web\":{\"port\":" + port + "}}").getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        long now = System.currentTimeMillis() - 1000;
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            RecipeSnapshot template = new RecipeSnapshot("api", Collections.emptyList(),
                Collections.singletonList(new RecipeSnapshot.Resource("item", "gt:test", 0, null,
                    "产物", "3", "item", 10000)), 40, 32);
            runtime.recipeCommitted(new RecipeCommit(machine, world, 1, 2, now, template, 2));
            runStorageTick(runtime, now + 100);
            String path = "/api/v1/recipes?machineId=" + machine + "&q=gt%3Atest&limit=40";
            JsonArray rows = getJson(port, path).getAsJsonArray("items");
            assertEquals(1, rows.size());
            assertEquals("commit", rows.get(0).getAsJsonObject().get("source").getAsString());
            assertEquals(2, rows.get(0).getAsJsonObject().getAsJsonObject("recipe").get("parallel").getAsInt());
            HttpURLConnection bad = request(port, path + "&cursor=invalid");
            try {
                assertEquals(400, bad.getResponseCode());
            } finally {
                bad.disconnect();
            }
        }
    }

    @Test
    void dashboardAndLiveFaultsUseTheActiveWorldWithoutDiscardingHistory() throws Exception {
        Path server = Files.createDirectory(base.resolve("fault-world"));
        Path config = server.resolve("gtnhmonitor.json");
        int port = availableLoopbackPort();
        Files.write(config, ("{\"web\":{\"port\":" + port + "}}").getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long observed = System.currentTimeMillis() - 1_000;
        MachineSnapshot current = machine(world, 1, observed);
        MachineSnapshot foreign = machine(UUID.randomUUID(), 2, observed);
        UUID legacy = UUID.randomUUID();
        FaultObservation.Kind power = FaultObservation.Kind.ELECTRIC_POWER_LOSS;
        FaultObservation.Kind structure = FaultObservation.Kind.STRUCTURE_INCOMPLETE;
        long foreignOpenId;
        try (MonitorDatabase db = MonitorDatabase.open(MonitorConfig.load(config, server).databasePath, observed)) {
            db.recordSnapshot(current);
            db.recordSnapshot(foreign);
            db.record(new FaultObservation(current.machineId, 1, 1, observed, FaultObservation.Change.STARTED,
                power, "power_loss"));
            db.record(new FaultObservation(foreign.machineId, 1, 1, observed, FaultObservation.Change.STARTED,
                power, "power_loss"));
            foreignOpenId = db.recentFaults(foreign.machineId, 1).get(0).id;
            db.record(new FaultObservation(foreign.machineId, 2, 2, observed, FaultObservation.Change.STARTED,
                structure, "structure_incomplete"));
            db.record(new FaultObservation(foreign.machineId, 3, 3, observed + 1, FaultObservation.Change.RECOVERED,
                structure, null));
            db.recordCustomAlert(new FaultObservation(foreign.machineId, 1, 1, observed,
                FaultObservation.Change.STARTED, FaultObservation.Kind.STOPPED_RUNNING, "规则：停机"), (tx, id, event) -> {});
            db.record(new FaultObservation(legacy, 1, 1, observed, FaultObservation.Change.STARTED,
                power, "power_loss"));
        }
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            assertEquals(EnumSet.of(power), runtime.openKinds(current.machineId));
            assertEquals(EnumSet.of(power), runtime.openKinds(legacy));
            assertTrue(runtime.openKinds(foreign.machineId).isEmpty());

            JsonArray active = getJson(port, "/api/v1/faults?state=current").getAsJsonArray("items");
            Set<UUID> activeMachines = new HashSet<>();
            active.forEach(row -> activeMachines.add(UUID.fromString(row.getAsJsonObject().get("machineId").getAsString())));
            assertTrue(activeMachines.contains(current.machineId));
            assertTrue(activeMachines.contains(legacy));
            assertEquals(2, active.size());
            JsonArray history = getJson(port, "/api/v1/faults?state=history").getAsJsonArray("items");
            assertEquals(1, history.size());
            assertEquals(foreign.machineId.toString(), history.get(0).getAsJsonObject().get("machineId").getAsString());
            assertEquals(5, getJson(port, "/api/v1/faults?state=all").getAsJsonArray("items").size());
            JsonObject foreignDetail = getJson(port, "/api/v1/faults/" + foreignOpenId);
            assertFalse(foreignDetail.has("endedAt"));
        }
    }

    @Test
    void rejectedSettingsDoNotSaveOrReplaceTheRunningConfiguration() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        String initial = "{\"web\":{\"enabled\":false}}";
        Files.write(config, initial.getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            assertThrows(SecurityException.class,
                () -> MonitorRuntime.await(runtime.setting("web.enabled", new JsonPrimitive(true), null, () -> false)));
            assertThrows(java.io.IOException.class,
                () -> MonitorRuntime.await(runtime.setting("web.port", new JsonPrimitive(0), null, () -> true)));
            assertFalse(runtime.config().webEnabled);
            assertEquals(initial, new String(Files.readAllBytes(config), StandardCharsets.UTF_8));
            MonitorRuntime.await(runtime.setting("sampling.intervalMs", new JsonPrimitive(2000), null, () -> true));
            assertEquals(2000, runtime.config().samplingIntervalMs);
            assertTrue(new String(Files.readAllBytes(config), StandardCharsets.UTF_8).contains("2000"));
        }
    }

    @Test
    void webRestartRebindsWithoutReloadingAssetsOrConfiguration() throws Exception {
        Path server = Files.createDirectory(base.resolve("web-restart"));
        Path config = server.resolve("gtnhmonitor.json");
        int port = availableLoopbackPort();
        Files.write(config, ("{\"web\":{\"port\":" + port + "},\"assets\":{\"path\":\"assets\"}}")
            .getBytes(StandardCharsets.UTF_8));
        Path assets = Files.createDirectory(server.resolve("assets"));
        Files.createDirectory(assets.resolve("icons"));
        Path manifest = assets.resolve("manifest.json");
        Files.write(manifest, ("{\"version\":1,\"minecraft\":\"1.7.10\",\"gtnh\":\"2.9.2\","
            + "\"resources\":0,\"icons\":0}").getBytes(StandardCharsets.UTF_8));
        try (Connection connection = new JDBC().connect("jdbc:sqlite:" + assets.resolve("resources.sqlite"),
            new Properties()); Statement sql = connection.createStatement()) {
            sql.executeUpdate("PRAGMA user_version=1");
            sql.executeUpdate("CREATE TABLE resources(kind TEXT,registry TEXT,metadata INTEGER,nbt TEXT,name TEXT,icon TEXT)");
            sql.executeUpdate("CREATE TABLE icons(id TEXT)");
        }
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            DisplayAssets loaded = runtime.assets();
            long revision = runtime.configRevision();
            assertNotNull(loaded);
            assertEquals(200, healthStatus(port));
            Files.write(manifest, "{\"version\":99}".getBytes(StandardCharsets.UTF_8));
            assertThrows(java.io.IOException.class, () -> MonitorRuntime.await(runtime.reload()));

            MonitorRuntime.await(runtime.restartWeb(null, () -> true));

            assertEquals(200, healthStatus(port));
            assertSame(loaded, runtime.assets());
            assertEquals(revision, runtime.configRevision());
        }
    }

    @Test
    void storageRetryRefreshesReadinessWithoutLosingListenerFailure() throws Exception {
        Path server = Files.createDirectory(base.resolve("storage-retry-status"));
        Path config = server.resolve("gtnhmonitor.json");
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            Files.write(config, ("{\"web\":{\"port\":" + occupied.getLocalPort() + "}}")
                .getBytes(StandardCharsets.UTF_8));
            Path database = MonitorConfig.load(config, server).databasePath;
            Files.createDirectories(database);
            assertEquals("正在加载监控配置", runtime.status());
            MonitorRuntime.await(runtime.reload());
            assertFalse(runtime.storageReady());
            String unavailable = runtime.status();
            assertTrue(unavailable.contains("HTTP 启动失败"));
            assertTrue(unavailable.endsWith("数据库未就绪"));

            Files.move(database, database.resolveSibling("原占位目录"));
            runStorageTick(runtime, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(31));

            assertTrue(runtime.storageReady());
            assertEquals(unavailable.replace("数据库未就绪", "数据库就绪"), runtime.status());
        }
    }

    @Test
    void manualBackupFinishesAuditWhenWriterQueueIsFull() throws Exception {
        Path server = Files.createDirectory(base.resolve("backup-busy"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            CountDownLatch writerBusy = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Path backups = runtime.config().databasePath.resolveSibling("backups");
            var result = runtime.backup(null, () -> {
                runtime.submit(() -> {
                    writerBusy.countDown();
                    return release.await(5, TimeUnit.SECONDS);
                });
                return true;
            });
            try {
                assertTrue(writerBusy.await(3, TimeUnit.SECONDS));
                for (int i = 0; i < 64; i++) assertFalse(runtime.submit(() -> true).isCompletedExceptionally());
                assertTrue(runtime.submit(() -> true).isCompletedExceptionally());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                boolean published = false;
                while (!published && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                    if (Files.isDirectory(backups)) {
                        try (DirectoryStream<Path> copies = Files.newDirectoryStream(backups, "*.db")) {
                            published = copies.iterator().hasNext();
                        }
                    }
                }
                assertTrue(published);
            } finally {
                release.countDown();
            }
            assertTrue(Files.isRegularFile(MonitorRuntime.await(result)));
            assertEquals("done", runtime.read(db -> {
                try (Statement query = db.createStatement();
                    ResultSet logs = query.executeQuery("SELECT result FROM audit_events WHERE action='backup_storage'")) {
                    assertTrue(logs.next());
                    return logs.getString(1);
                }
            }));
        }
    }

    @Test
    void failedManualBackupKeepsAutomaticDueTimeAndAutomaticFailureRetries() throws Exception {
        Path server = Files.createDirectory(base.resolve("backup-retry"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            Path backups = runtime.config().databasePath.resolveSibling("backups");
            Files.createFile(backups);
            assertThrows(java.io.IOException.class, () -> MonitorRuntime.await(runtime.backup(null, () -> true)));
            long due = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2);
            runStorageTick(runtime, due);
            assertThrows(java.io.IOException.class, () -> MonitorRuntime.await(runtime.lastBackup()));
            assertNotNull(runtime.storageError());

            Files.delete(backups);
            runStorageTick(runtime, due + 1);
            assertFalse(Files.exists(backups));
            runStorageTick(runtime, due + TimeUnit.MINUTES.toMillis(10));
            assertTrue(Files.exists(MonitorRuntime.await(runtime.lastBackup())));
            assertNull(runtime.storageError());
            try (DirectoryStream<Path> backupFiles = Files.newDirectoryStream(backups, "*.db")) {
                Iterator<Path> files = backupFiles.iterator();
                assertTrue(files.hasNext());
                assertTrue(Files.size(files.next()) > 0);
                assertFalse(files.hasNext());
            }
        }
    }

    @Test
    void restoresFaultKindsAndReplaysObservationsDuringStorageStartup() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot one = machine(world, 1, now);
        MachineSnapshot two = machine(world, 2, now);
        try (MonitorRuntime first = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(first.reload());
            for (MachineSnapshot machine : new MachineSnapshot[] {one, two}) {
                first.publish(machine);
                first.fault(machine, new FaultObservation(machine.machineId, 2, 2, now, FaultObservation.Change.STARTED,
                    FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            }
        }
        try (MonitorRuntime next = new MonitorRuntime(config, server)) {
            next.fault(one, new FaultObservation(one.machineId, 1, 1, now + 1, FaultObservation.Change.STARTED,
                FaultObservation.Kind.STRUCTURE_INCOMPLETE, "structure_incomplete"));
            next.fault(two, new FaultObservation(two.machineId, 1, 1, now + 1, FaultObservation.Change.RECOVERED,
                null, null));
            MonitorRuntime.await(next.reload());
            assertEquals(EnumSet.of(FaultObservation.Kind.ELECTRIC_POWER_LOSS, FaultObservation.Kind.STRUCTURE_INCOMPLETE),
                next.openKinds(one.machineId));
            assertEquals(EnumSet.of(FaultObservation.Kind.ELECTRIC_POWER_LOSS, FaultObservation.Kind.STRUCTURE_INCOMPLETE),
                next.openNativeKinds(one.machineId));
            assertTrue(next.openKinds(two.machineId).isEmpty());
            // 自定义报警与 GT 原生故障隔离：openNativeKinds 不含自定义报警类别
            next.fault(one, new FaultObservation(one.machineId, 2, 2, now + 2, FaultObservation.Change.STARTED,
                FaultObservation.Kind.STOPPED_RUNNING, "规则：油泵停机"));
            assertTrue(next.openKinds(one.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
            assertFalse(next.openNativeKinds(one.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
        }
    }

    @Test
    void startupProgressRecoversSavedShutdownWithoutClearingLiveMaintenance() throws Exception {
        Path server = Files.createDirectory(base.resolve("startup-recovery"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(UUID.randomUUID(), 0, now);
        FaultObservation.Kind power = FaultObservation.Kind.ELECTRIC_POWER_LOSS;
        FaultObservation.Kind maintenance = FaultObservation.Kind.MAINTENANCE_FAILURE;
        try (MonitorRuntime first = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(first.reload());
            first.publish(machine);
            first.fault(machine, new FaultObservation(machine.machineId, 2, 1, now, FaultObservation.Change.STARTED,
                power, "power_loss"));
            first.fault(machine, new FaultObservation(machine.machineId, 3, 1, now, FaultObservation.Change.STARTED,
                maintenance, "缺 1 项：扳手"));
        }
        try (MonitorRuntime second = new MonitorRuntime(config, server)) {
            second.fault(machine, new FaultObservation(machine.machineId, 2, 1, now + 1,
                FaultObservation.Change.RECOVERED, null, null, false, true));
            MonitorRuntime.await(second.reload());
            assertEquals(EnumSet.of(maintenance), second.openNativeKinds(machine.machineId));
        }
        try (MonitorRuntime third = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(third.reload());
            assertEquals(EnumSet.of(maintenance), third.openNativeKinds(machine.machineId));
        }
    }

    @Test
    void coalescingStructureChangesInBlockedMachineRecordsObservationGap() throws Exception {
        Path server = Files.createDirectory(base.resolve("coalesced-state"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID machine = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            // 不启动周期调度器，在停服写入前积压同一台已禁用机器的两个结构状态。
            runtime.publish(new MachineSnapshot(machine, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
                Availability.LOADED, Activity.BLOCKED, false, false, EnergyKind.EU, now, 1, 1, 0, 0, null, null));
            runtime.publish(new MachineSnapshot(machine, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
                Availability.LOADED, Activity.BLOCKED, false, true, EnergyKind.EU, now + 1, 2, 2, 0, 0, null, null));
        }
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("coalesced-state-monitor-data/monitor.db"), now + 2)) {
            MonitorHistory.History history = db.read(c -> MonitorHistory.history(c, machine, now, now + 60_000, 10,
                null, null));
            assertEquals(1, history.events.size());
            assertEquals(Boolean.TRUE, history.events.get(0).formed);
            assertEquals(1, history.gaps.size());
            assertEquals("observation_queue", history.gaps.get(0).reason);
            assertEquals(now, history.gaps.get(0).from);
        }
    }

    @Test
    void coalescedPowerChangeOnlyInterruptsItsOwnMachineEvenAfterRollback() throws Exception {
        Path server = Files.createDirectory(base.resolve("coalesced-power"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis() / 10_000 * 10_000 - 20_000;
        MachineSnapshot a = machine(world, 1, now);
        MachineSnapshot b = machine(world, 2, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            Map<String, Object> type = new HashMap<>();
            type.put("metaId", a.metaId);
            type.put("adapter", "basic");
            runtime.setCoverage(Collections.singletonList(type));
            MonitorRuntime.await(runtime.reload());
            runtime.publish(a);
            runtime.publish(b);
            runStorageTick(runtime, now);
            runtime.publish(withActivity(a, Activity.RUNNING, now + 1000, 21, 21));
            runtime.publish(new MachineSnapshot(a.machineId, world, 0, a.x, a.y, a.z, a.metaId, a.name,
                a.machineClass, Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU,
                now + 2000, 41, 41, 3, 30, 48L, null));
            runtime.publish(withActivity(b, Activity.RUNNING, now + 2000, 42, 41));
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement s = sql.createStatement()) {
                    s.execute("CREATE TRIGGER abort_power BEFORE INSERT ON energy_buckets"
                        + " BEGIN SELECT RAISE(ABORT, 'test'); END");
                }
                return null;
            }));
            runStorageTick(runtime, now + 2000);
            assertNotNull(runtime.storageError());
            assertTrue(runtime.read(c -> MonitorHistory.history(c, a.machineId, now, now + 10_000, 10, null, null)).gaps.isEmpty());
            MonitorRuntime.await(runtime.write(sql -> {
                try (Statement s = sql.createStatement()) { s.execute("DROP TRIGGER abort_power"); }
                return null;
            }));
            runStorageTick(runtime, now + 2300);
            assertNull(runtime.storageError());
            MonitorHistory.History affected = runtime.read(c -> MonitorHistory.history(c, a.machineId, now, now + 10_000, 10, null, null));
            MonitorHistory.History intact = runtime.read(c -> MonitorHistory.history(c, b.machineId, now, now + 10_000, 10, null, null));
            assertEquals(1, affected.gaps.size());
            assertEquals(now + 1000, affected.gaps.get(0).from);
            assertEquals(now + 2000, affected.gaps.get(0).to);
            assertTrue(intact.gaps.isEmpty());
            assertEquals(2000, intact.buckets.get(0).observedMs);
            EnergyQuery.Result result = runtime.read(new EnergyQuery(world, now + 20_000, now, now + 10_000,
                Collections.emptyMap())::read);
            assertEquals("960", result.totalEu);
            assertEquals(40, result.observedTicks);
            assertTrue(result.buckets[0].partial);
        }
    }

    @Test
    void coalescingVoltageTierOnlyPersistsLatestTierWithoutAnObservationGap() throws Exception {
        Path server = Files.createDirectory(base.resolve("coalesced-tier"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID machine = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            MonitorRuntime.await(runtime.reload());
            for (int tier = 2; tier <= 3; tier++) {
                runtime.publish(new MachineSnapshot(machine, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
                    Availability.LOADED, Activity.IDLE, true, true, EnergyKind.EU, tier, now + tier, tier, tier,
                    0, 0, null, 0, 0, null, Collections.emptyList(), null));
            }
        }
        try (MonitorDatabase db = MonitorDatabase.open(MonitorConfig.load(config, server).databasePath, now + 4)) {
            MachineSnapshot latest = db.read(c -> MonitorHistory.lastMachines(c, world)).get(0);
            assertEquals(3, latest.voltageTier);
            MonitorHistory.History history = db.read(c -> MonitorHistory.history(c, machine, now, now + 60_000, 10,
                null, null));
            assertTrue(history.gaps.isEmpty());
        }
    }

    @Test
    void makesRoomForNewObservationsAfterTheLiveIndexFillsWithOldMachines() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(server.resolve("gtnhmonitor.json"), server)) {
            MachineSnapshot removed = machine(world, 0, now);
            runtime.publish(removed.withAvailability(Availability.REMOVED, now + 1, 2, 2));
            // 预置占用实时索引的其他已加载机器，避免测试把待持久化队列也填满。
            for (int i = 1; i < 32_768; i++) {
                MachineSnapshot loaded = machine(world, i, now);
                runtime.live().put(loaded.machineId, loaded);
            }
            MachineSnapshot newMachine = machine(world, 32_768, now + 2);
            runtime.publish(newMachine);
            assertEquals(32_768, runtime.live().size());
            assertTrue(runtime.live().containsKey(newMachine.machineId));
            assertFalse(runtime.live().containsKey(removed.machineId));
            assertEquals(0, runtime.droppedMachines());
        }
    }

    @Test
    void tracksOnlinePlayerLocationSnapshotsAndClearsWhenOffline() throws Exception {
        Path server = Files.createDirectory(base.resolve("loc-server"));
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(server.resolve("gtnhmonitor.json"), server)) {
            assertNull(runtime.playerLocation(player));
            runtime.setOnlineLocations(java.util.Collections.singletonMap(player,
                new MonitorRuntime.PlayerLocation(-1, 12.5, 64.0, -30.25, now)));
            MonitorRuntime.PlayerLocation loc = runtime.playerLocation(player);
            assertNotNull(loc);
            assertEquals(-1, loc.dimension);
            assertEquals(12.5, loc.x);
            assertEquals(64.0, loc.y);
            assertEquals(-30.25, loc.z);
            assertEquals(now, loc.observedAt);
            runtime.setOnlineLocations(java.util.Collections.emptyMap());
            assertNull(runtime.playerLocation(player));
        }
    }

    @Test
    void formatsMachineAliasWithOriginalNameWithoutDuplication() {
        assertEquals("石油蒸馏 (进阶蒸馏室)", MonitorRuntime.formatMachineName("石油蒸馏", "进阶蒸馏室"));
        assertEquals("进阶蒸馏室", MonitorRuntime.formatMachineName(null, "进阶蒸馏室"));
        assertEquals("进阶蒸馏室", MonitorRuntime.formatMachineName("  ", "进阶蒸馏室"));
        assertEquals("进阶蒸馏室", MonitorRuntime.formatMachineName("进阶蒸馏室", "进阶蒸馏室"));
        assertEquals("石油蒸馏 (进阶蒸馏室)", MonitorRuntime.formatMachineName("石油蒸馏 (进阶蒸馏室)", "进阶蒸馏室"));
        assertEquals("石油蒸馏（进阶蒸馏室）", MonitorRuntime.formatMachineName("石油蒸馏（进阶蒸馏室）", "进阶蒸馏室"));
        assertEquals("自定义台", MonitorRuntime.formatMachineName("自定义台", null));
    }

    @Test
    void broadcastsEachMachinesFaultAndRecoveryWithoutCoalescingEvenWithQqDisabled() throws Exception {
        Path server = Files.createDirectory(base.resolve("ingame-native"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, ("{\"web\":{\"enabled\":false},\"qq\":{\"enabled\":false,\"route\":\"disabled\","
            + "\"aggregateWindowSeconds\":120,\"cooldownSeconds\":3600}}").getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot m1 = machine(world, 1, now);
        MachineSnapshot m2 = machine(world, 2, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(m1);
            runtime.publish(m2);
            runtime.fault(m1, new FaultObservation(m1.machineId, 2, 2, now, FaultObservation.Change.STARTED,
                FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            runtime.fault(m2, new FaultObservation(m2.machineId, 2, 2, now, FaultObservation.Change.STARTED,
                FaultObservation.Kind.STEAM_SUPPLY_LOSS, "steam_loss"));
            runStorageTick(runtime, now + 100);

            java.util.List<InGameAlerts.Alert> started = runtime.inGameAlerts().drainPending();
            assertEquals(2, started.size());
            assertTrue(started.stream().allMatch(a -> a.change == FaultObservation.Change.STARTED));

            runtime.fault(m1, new FaultObservation(m1.machineId, 3, 3, now + 500, FaultObservation.Change.RECOVERED,
                null, null));
            runtime.fault(m2, new FaultObservation(m2.machineId, 3, 3, now + 500, FaultObservation.Change.RECOVERED,
                null, null));
            runStorageTick(runtime, now + 600);

            java.util.List<InGameAlerts.Alert> recovered = runtime.inGameAlerts().drainPending();
            assertEquals(2, recovered.size());
            assertTrue(recovered.stream().allMatch(a -> a.change == FaultObservation.Change.RECOVERED));

            // 不受冷却抑制：紧接着再次故障仍立即播报
            runtime.fault(m1, new FaultObservation(m1.machineId, 4, 4, now + 1000, FaultObservation.Change.STARTED,
                FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            runStorageTick(runtime, now + 1100);
            java.util.List<InGameAlerts.Alert> repeated = runtime.inGameAlerts().drainPending();
            assertEquals(1, repeated.size());
            assertEquals(m1.machineId, repeated.get(0).machineId);
            assertEquals(FaultObservation.Change.STARTED, repeated.get(0).change);
        }
    }

    @Test
    void customAlertTransitionsEnqueueInGameAlertsBasedOnRuleNotifySettingAndSkipRolledBackWrites() throws Exception {
        Path server = Files.createDirectory(base.resolve("ingame-custom"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot mNotify = new MachineSnapshot(UUID.randomUUID(), world, 0, 10, 64, 0, 301, "油泵甲",
            "fixture.BasicMachine", Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU, now,
            1L, 1L, 0, 0, 0L, null);
        MachineSnapshot mSilent = new MachineSnapshot(UUID.randomUUID(), world, 0, 20, 64, 0, 301, "油泵乙",
            "fixture.BasicMachine", Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU, now,
            1L, 1L, 0, 0, 0L, null);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runtime.publish(mNotify);
            runtime.publish(mSilent);
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                MonitorHistory.createAlertRule(sql, "停机推送", "MACHINE", mNotify.machineId.toString(), "油泵甲",
                    "STOPPED_RUNNING", 0, null, true, true, UUID.randomUUID(), now);
                MonitorHistory.createAlertRule(sql, "停机静默", "MACHINE", mSilent.machineId.toString(), "油泵乙",
                    "STOPPED_RUNNING", 0, null, true, false, UUID.randomUUID(), now);
                return null;
            })));

            runtime.publish(withActivity(mNotify, Activity.IDLE, now + 1000, 2L, 20L));
            runtime.publish(withActivity(mSilent, Activity.IDLE, now + 1000, 2L, 20L));
            runStorageTick(runtime, now + 1000);

            java.util.List<InGameAlerts.Alert> started = runtime.inGameAlerts().drainPending();
            assertEquals(1, started.size());
            assertEquals(mNotify.machineId, started.get(0).machineId);
            assertEquals(FaultObservation.Change.STARTED, started.get(0).change);
            assertEquals("停机推送", started.get(0).detail);

            runtime.publish(withActivity(mNotify, Activity.RUNNING, now + 2000, 3L, 40L));
            runtime.publish(withActivity(mSilent, Activity.RUNNING, now + 2000, 3L, 40L));
            runStorageTick(runtime, now + 2000);

            java.util.List<InGameAlerts.Alert> recovered = runtime.inGameAlerts().drainPending();
            assertEquals(1, recovered.size());
            assertEquals(mNotify.machineId, recovered.get(0).machineId);
            assertEquals(FaultObservation.Change.RECOVERED, recovered.get(0).change);

            // 验证事务异常回滚时不会入队幽灵通知（即使 fault_incidents 已尝试打开并在后续失败）
            MonitorRuntime.await(runtime.write(sql -> {
                MonitorDatabase.transact(sql, () -> {
                    sql.createStatement().execute("DROP TABLE chat_alert_incidents");
                    return null;
                });
                return null;
            }));
            runtime.fault(mNotify, new FaultObservation(mNotify.machineId, 4, 5, now + 3000,
                FaultObservation.Change.STARTED, FaultObservation.Kind.ELECTRIC_POWER_LOSS, "power_loss"));
            runStorageTick(runtime, now + 3000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
            // 恢复表结构并确认自定义报警的独立事务回滚也不入队
            MonitorRuntime.await(runtime.write(sql -> {
                MonitorDatabase.transact(sql, () -> {
                    InGameAlerts.initialize(sql);
                    sql.createStatement().execute("CREATE TRIGGER abort_chat_alert AFTER INSERT ON chat_rule_outbox"
                        + " BEGIN SELECT RAISE(ABORT, 'simulated_rollback'); END");
                    return null;
                });
                return null;
            }));
            runtime.publish(withActivity(mNotify, Activity.IDLE, now + 4000, 5L, 60L));
            runStorageTick(runtime, now + 4000);
            assertTrue(runtime.inGameAlerts().drainPending().stream()
                .noneMatch(alert -> alert.kind == FaultObservation.Kind.STOPPED_RUNNING));
            assertFalse(runtime.openKinds(mNotify.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
        }
    }

    @Test
    void quickNoticeWaitsForNewRunAndAnOnlineOwnerAfterSilence() throws Exception {
        Path server = Files.createDirectory(base.resolve("quick-notice"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID creator = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(world, 0, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(machine);
            runStorageTick(runtime, now);
            runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, 2L, 2L));
            runStorageTick(runtime, now + 1000);
            long id = MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                addRuleCreator(sql, creator, player);
                MonitorHistory.AlertRule rule = MonitorHistory.createQuickAlertRule(sql, "等机器完成",
                    new MonitorHistory.AlertRuleTarget(machine.machineId.toString(), null), "STOPPED_RUNNING",
                    null, false, false, creator, now + 2000);
                return rule.id;
            })));
            runtime.setOnline(Collections.singleton(player));
            runStorageTick(runtime, now + 3000);
            runStorageTick(runtime, now + 18000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
            assertNotNull(runtime.read(sql -> MonitorHistory.alertRule(sql, id)));

            runtime.publish(withActivity(machine, Activity.RUNNING, now + 19000, 3L, 3L));
            runtime.publish(withActivity(machine, Activity.IDLE, now + 20000, 4L, 4L));
            runStorageTick(runtime, now + 20000);
            assertTrue(runtime.read(sql -> MonitorHistory.alertRule(sql, id)).armedAtCreation);
            MonitorRuntime.await(runtime.write(sql -> MonitorHistory.setSilence(sql, machine.machineId, null,
                now + 36000, creator, now + 21000)));
            runStorageTick(runtime, now + 35000);
            assertNotNull(runtime.read(sql -> MonitorHistory.alertRule(sql, id)));
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());

            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runStorageTick(runtime, now + 37000);
            assertNotNull(runtime.read(sql -> MonitorHistory.alertRule(sql, id)));
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());

            runtime.setOnline(Collections.singleton(player));
            runStorageTick(runtime, now + 38000);
            java.util.List<InGameAlerts.Alert> reminders = runtime.inGameAlerts().drainPending();
            assertEquals(1, reminders.size());
            assertEquals(player, reminders.get(0).recipient);
            assertTrue(reminders.get(0).notice);
            assertNull(runtime.read(sql -> MonitorHistory.alertRule(sql, id)));
            assertTrue(runtime.openKinds(machine.machineId).isEmpty());
            assertTrue(runtime.read(sql -> MonitorHistory.activeKinds(sql, world)).isEmpty());
            runStorageTick(runtime, now + 39000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
        }
    }

    @Test
    void overlappingFaultRulesNotifyTheirOwnPlayersAndRetainOneFaultAcrossRestart() throws Exception {
        Path server = Files.createDirectory(base.resolve("overlapping-rules"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID firstOwner = UUID.randomUUID();
        UUID secondOwner = UUID.randomUUID();
        UUID firstPlayer = UUID.randomUUID();
        UUID secondPlayer = UUID.randomUUID();
        Set<UUID> online = new HashSet<>(java.util.Arrays.asList(firstPlayer, secondPlayer));
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(world, 0, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(online);
            runtime.publish(machine);
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                addRuleCreator(sql, firstOwner, firstPlayer);
                addRuleCreator(sql, secondOwner, secondPlayer);
                for (UUID owner : new UUID[] { firstOwner, secondOwner }) {
                    MonitorHistory.createAlertRule(sql, "个人故障", "MACHINE", Collections.singletonList(
                        new MonitorHistory.AlertRuleTarget(machine.machineId.toString(), null)), "STOPPED_RUNNING",
                        0, null, true, new MonitorHistory.AlertDelivery(false, true, "SELF", "PRIVATE_ONLY",
                            "FAULT", owner.equals(firstOwner)), owner, now);
                }
                return null;
            })));
            runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, 2L, 2L));
            runStorageTick(runtime, now + 1000);
            java.util.List<InGameAlerts.Alert> started = runtime.inGameAlerts().drainPending();
            assertEquals(2, started.size());
            assertEquals(online, started.stream().map(alert -> alert.recipient)
                .collect(java.util.stream.Collectors.toSet()));
            assertEquals(1, runtime.alertRules().size());
            assertEquals(Collections.singleton(FaultObservation.Kind.STOPPED_RUNNING), runtime.openKinds(machine.machineId));
        }
        try (MonitorRuntime restarted = new MonitorRuntime(config, server)) {
            restarted.setWorldId(world);
            MonitorRuntime.await(restarted.reload());
            restarted.setOnline(online);
            runStorageTick(restarted, now + 3000);
            assertTrue(restarted.inGameAlerts().drainPending().isEmpty());
            assertEquals(Collections.singleton(FaultObservation.Kind.STOPPED_RUNNING), restarted.openKinds(machine.machineId));
            restarted.publish(withActivity(machine, Activity.RUNNING, now + 4000, 3L, 3L));
            runStorageTick(restarted, now + 4000);
            assertTrue(restarted.openKinds(machine.machineId).isEmpty());
            java.util.List<InGameAlerts.Alert> recovered = restarted.inGameAlerts().drainPending();
            assertEquals(1, recovered.size());
            assertEquals(secondPlayer, recovered.get(0).recipient);
            assertEquals(FaultObservation.Change.RECOVERED, recovered.get(0).change);
        }
    }

    @Test
    void modelRuleCanTriggerOnMachinesBeyondTheFirstSnapshotBatch() throws Exception {
        Path server = Files.createDirectory(base.resolve("new-rule-machine-batch"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                MonitorHistory.createAlertRule(sql, "待机故障", "MODEL", "meta:301", null, "PROLONGED_IDLE",
                    0, null, true, false, UUID.randomUUID(), now);
                return null;
            })));
            int machineCount = 513;
            for (int i = 0; i < machineCount; i++) {
                MachineSnapshot machine = machine(world, i, now + 1000);
                runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, machine.sequence, machine.gameTick));
            }
            runStorageTick(runtime, now + 1000);
            assertEquals(machineCount, runtime.read(sql -> MonitorHistory.activeKinds(sql, world)).size());
        }
    }

    @Test
    void privateGameRecoveryRequiresTheStartToHaveBeenSentToThePlayer() throws Exception {
        Path server = Files.createDirectory(base.resolve("rule-game-recovery"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(world, 0, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runtime.publish(machine);
            runStorageTick(runtime, now);
            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                addRuleCreator(sql, owner, player);
                MonitorHistory.createAlertRule(sql, "个人停机故障", "MACHINE", Collections.singletonList(
                    new MonitorHistory.AlertRuleTarget(machine.machineId.toString(), null)), "STOPPED_RUNNING",
                    0, null, true, new MonitorHistory.AlertDelivery(false, true, "SELF", "PRIVATE_ONLY", "FAULT", false),
                    owner, now);
                return null;
            })));
            runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, 2L, 2L));
            runStorageTick(runtime, now + 1000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());

            runtime.setOnline(Collections.singleton(player));
            runtime.publish(withActivity(machine, Activity.RUNNING, now + 2000, 3L, 3L));
            runStorageTick(runtime, now + 2000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());

            runtime.publish(withActivity(machine, Activity.IDLE, now + 3000, 4L, 4L));
            runStorageTick(runtime, now + 3000);
            java.util.List<InGameAlerts.Alert> attempts = new java.util.ArrayList<>();
            runtime.inGameAlerts().deliverPending(alert -> {
                attempts.add(alert);
                return false;
            });
            assertEquals(1, attempts.size());
            assertEquals(player, attempts.get(0).recipient);
            runtime.publish(withActivity(machine, Activity.RUNNING, now + 4000, 5L, 5L));
            runStorageTick(runtime, now + 4000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());

            runtime.publish(withActivity(machine, Activity.IDLE, now + 5000, 6L, 6L));
            runStorageTick(runtime, now + 5000);
            java.util.List<InGameAlerts.Alert> started = runtime.inGameAlerts().drainPending();
            assertEquals(1, started.size());
            assertEquals(FaultObservation.Change.STARTED, started.get(0).change);
            runtime.publish(withActivity(machine, Activity.RUNNING, now + 6000, 7L, 7L));
            runStorageTick(runtime, now + 6000);
            java.util.List<InGameAlerts.Alert> recovered = runtime.inGameAlerts().drainPending();
            assertEquals(1, recovered.size());
            assertEquals(FaultObservation.Change.RECOVERED, recovered.get(0).change);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changingGameRuleTargetOrRecipientCancelsItsPendingPublicMessage(boolean changeTarget) throws Exception {
        Path server = Files.createDirectory(base.resolve("rule-game-scope-change"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(world, 0, now);
        MachineSnapshot other = machine(world, 1, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.setOnline(new HashSet<>(java.util.Arrays.asList(player, UUID.randomUUID())));
            runtime.publish(machine);
            runtime.publish(other);
            runStorageTick(runtime, now);
            MonitorHistory.AlertRule rule = MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                addRuleCreator(sql, owner, player);
                MonitorHistory.AlertRule created = MonitorHistory.createAlertRule(sql, "停机故障", "MACHINE",
                    Collections.singletonList(new MonitorHistory.AlertRuleTarget(machine.machineId.toString(), null)),
                    "STOPPED_RUNNING", 0, null, true,
                    new MonitorHistory.AlertDelivery(false, true, "ALL", "PRIVATE_ONLY", "FAULT", false), owner, now);
                return created;
            })));
            runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, 2L, 2L));
            runStorageTick(runtime, now + 1000);

            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                java.util.List<MonitorHistory.AlertRuleTarget> targets = changeTarget
                    ? Collections.singletonList(new MonitorHistory.AlertRuleTarget(other.machineId.toString(), null))
                    : rule.targets;
                MonitorHistory.updateAlertRule(sql, rule.id, rule.name, rule.scope, targets, rule.ruleType,
                    rule.graceSeconds, rule.threshold, true,
                    new MonitorHistory.AlertDelivery(false, true, changeTarget ? "ALL" : "SELF", "PRIVATE_ONLY",
                        "FAULT", false), owner, now + 1100);
                return null;
            })));
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
            assertTrue(runtime.openKinds(machine.machineId).contains(FaultObservation.Kind.STOPPED_RUNNING));
        }
    }

    @Test
    void narrowingACompletedNoticeCancelsTheGameMessageStillWaitingForPlayers() throws Exception {
        Path server = Files.createDirectory(base.resolve("completed-game-notice"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        MachineSnapshot machine = machine(world, 0, now);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            runtime.publish(machine);
            runStorageTick(runtime, now);
            MonitorHistory.AlertRule rule = MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                addRuleCreator(sql, owner, player);
                MonitorHistory.AlertRule created = MonitorHistory.createAlertRule(sql, "待机提醒", "MACHINE",
                    Collections.singletonList(new MonitorHistory.AlertRuleTarget(machine.machineId.toString(), null)),
                    "PROLONGED_IDLE", 0, null, true,
                    new MonitorHistory.AlertDelivery(false, true, "ALL", "PRIVATE_ONLY", "NOTICE", false), owner, now);
                return created;
            })));
            runtime.publish(withActivity(machine, Activity.IDLE, now + 1000, 2L, 2L));
            runStorageTick(runtime, now + 1000);
            runtime.publish(withActivity(machine, Activity.RUNNING, now + 2000, 3L, 3L));
            runStorageTick(runtime, now + 2000);
            runtime.read(connection -> {
                try (Statement sql = connection.createStatement(); ResultSet row = sql.executeQuery(
                    "SELECT (SELECT COUNT(*) FROM active_rule_alerts), (SELECT COUNT(*) FROM chat_rule_outbox)")) {
                    assertTrue(row.next());
                    assertEquals(0, row.getInt(1));
                    assertEquals(1, row.getInt(2));
                }
                return null;
            });

            MonitorRuntime.await(runtime.submit(() -> runtime.writeAlertRules(sql -> {
                MonitorHistory.updateAlertRule(sql, rule.id, rule.name, rule.scope, rule.targets, rule.ruleType,
                    rule.graceSeconds, rule.threshold, true,
                    new MonitorHistory.AlertDelivery(false, true, "SELF", "PRIVATE_ONLY", "NOTICE", false), owner, now + 2100);
                return null;
            })));
            runtime.setOnline(Collections.singleton(UUID.randomUUID()));
            runStorageTick(runtime, now + 3000);
            assertTrue(runtime.inGameAlerts().drainPending().isEmpty());
        }
    }

    private static void addRuleCreator(Connection connection, UUID account, UUID player) throws Exception {
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO web_accounts(id,username,password,player_id) VALUES(?,?,'test',?)")) {
            insert.setString(1, account.toString());
            insert.setString(2, account.toString());
            insert.setString(3, player.toString());
            insert.executeUpdate();
        }
    }

    private static MachineSnapshot withActivity(MachineSnapshot baseSnapshot, Activity next, long time,
        long nextSequence, long tick) {
        return new MachineSnapshot(baseSnapshot.machineId, baseSnapshot.worldId, baseSnapshot.dimension, baseSnapshot.x,
            baseSnapshot.y, baseSnapshot.z, baseSnapshot.metaId, baseSnapshot.name, baseSnapshot.machineClass,
            baseSnapshot.availability, next, baseSnapshot.enabled, baseSnapshot.formed, baseSnapshot.energyKind,
            time, nextSequence, tick, baseSnapshot.progress, baseSnapshot.maxProgress, baseSnapshot.energyPerTick,
            baseSnapshot.recipe);
    }

    private static MachineSnapshot machine(UUID world, int position, long now) {
        return new MachineSnapshot(UUID.randomUUID(), world, 0, position, 64, 0, 301, "Macerator",
            "fixture.BasicMachine", Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU, now,
            position * 2L + 1, 1, 3, 30, 24L, null);
    }

    private static int healthStatus(int port) throws Exception {
        HttpURLConnection request = request(port, "/healthz");
        try {
            return request.getResponseCode();
        } finally {
            request.disconnect();
        }
    }

    private static JsonObject getJson(int port, String path) throws Exception {
        HttpURLConnection request = request(port, path);
        try {
            assertEquals(200, request.getResponseCode());
            try (InputStreamReader reader = new InputStreamReader(request.getInputStream(), StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } finally {
            request.disconnect();
        }
    }

    private static HttpURLConnection request(int port, String path) throws Exception {
        HttpURLConnection request = (HttpURLConnection) new URI("http://127.0.0.1:" + port + path)
            .toURL().openConnection();
        request.setConnectTimeout(2_000);
        request.setReadTimeout(2_000);
        return request;
    }

    private static int availableLoopbackPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static void runStorageTick(MonitorRuntime runtime, long now) throws Exception {
        MonitorRuntime.await(runtime.submit(() -> {
            runtime.tickStorage(now);
            return null;
        }));
    }
}
