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
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class MonitorRuntimeTest {

    @TempDir
    Path base;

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
            assertNotNull(runtime.storageError());

            Files.delete(backups);
            runStorageTick(runtime, due + 1);
            assertFalse(Files.exists(backups));
            runStorageTick(runtime, due + TimeUnit.MINUTES.toMillis(10));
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
