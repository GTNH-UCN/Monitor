package dev.ruikoto.gtnhmonitor.storage;

import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.RECOVERED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.STARTED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.ELECTRIC_POWER_LOSS;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity.IDLE;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity.RUNNING;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.LOADED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

class MonitorHistoryTest {

    @TempDir
    Path base;
    private final UUID machine = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();

    @Test
    void migrationPreservesVersionOneFaultsAndAllocatesLargerIds() throws Exception {
        Path file = base.resolve("v1.db");
        try (Connection connection = new JDBC().connect("jdbc:sqlite:" + file, new java.util.Properties());
            Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE server_runs(id INTEGER PRIMARY KEY,started_at INTEGER,stopped_at INTEGER)");
            sql.execute("CREATE TABLE fault_observation_order(machine_id TEXT PRIMARY KEY,run_id INTEGER,sequence INTEGER)");
            sql.execute("CREATE TABLE fault_incidents(id INTEGER PRIMARY KEY,machine_id TEXT NOT NULL,"
                + "kind TEXT NOT NULL,gt_reason TEXT NOT NULL,started_at INTEGER NOT NULL,started_run_id INTEGER,"
                + "started_tick INTEGER,ended_at INTEGER,end_change TEXT)");
            sql.execute("CREATE UNIQUE INDEX one_active_fault ON fault_incidents(machine_id,kind) WHERE ended_at IS NULL");
            sql.execute("INSERT INTO server_runs(id,started_at) VALUES(1,10)");
            sql.execute("INSERT INTO fault_incidents VALUES(99,'" + machine
                + "','ELECTRIC_POWER_LOSS','power_loss',10,1,0,NULL,NULL)");
            sql.execute("PRAGMA user_version=1");
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 10)) {
            assertEquals(99L, db.read(c -> MonitorHistory.fault(c, 99)).id);
            db.record(new FaultObservation(machine, 1, 1, 20, RECOVERED, ELECTRIC_POWER_LOSS, null));
            long now = 35L * SnapshotHistory.DAY;
            db.maintenance(now, 30, 180, 512 * 1024 * 1024L);
            assertNull(db.read(c -> MonitorHistory.fault(c, 99)));
            db.record(new FaultObservation(machine, 2, 2, now, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            assertTrue(db.recentFaults(machine, 1).get(0).id > 99);
        }
    }

    @Test
    void versionFiveRulesKeepBothChannelsAndTheOriginalCreator() throws Exception {
        Path file = base.resolve("v5-rules.db");
        UUID account = UUID.randomUUID();
        try (Connection connection = new JDBC().connect("jdbc:sqlite:" + file, new java.util.Properties());
            Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE web_accounts(id TEXT PRIMARY KEY,username TEXT,player_id TEXT)");
            sql.execute("INSERT INTO web_accounts VALUES('" + account + "','Alice','" + player + "')");
            sql.execute("CREATE TABLE alert_rules(id INTEGER PRIMARY KEY,name TEXT,scope TEXT,target_key TEXT,"
                + "target_label TEXT,rule_type TEXT,grace_seconds INTEGER,threshold INTEGER,enabled INTEGER,"
                + "notify_qq INTEGER,created_by TEXT,updated_by TEXT,updated_at INTEGER)");
            sql.execute("CREATE TABLE alert_rule_targets(rule_id INTEGER,target_key TEXT,target_label TEXT)");
            sql.execute("INSERT INTO alert_rules VALUES(1,'已启用通知','MACHINE','" + machine
                + "','研磨机','STOPPED_RUNNING',15,NULL,1,1,'" + account + "','" + player + "',10)");
            sql.execute("INSERT INTO alert_rules VALUES(2,'只记录','MODEL','meta:43',NULL,'STOPPED_RUNNING',15,"
                + "NULL,1,0,'" + account + "','" + player + "',20)");
            sql.execute("INSERT INTO alert_rule_targets VALUES(1,'" + machine + "','研磨机')");
            sql.execute("CREATE TABLE machine_state_events(id INTEGER PRIMARY KEY)");
            sql.execute("CREATE TABLE machines(machine_id TEXT PRIMARY KEY,world_id TEXT,dimension INTEGER,"
                + "x INTEGER,y INTEGER,z INTEGER,meta_id INTEGER,availability TEXT,removed_at INTEGER,"
                + "observed_at INTEGER,run_id INTEGER,sequence INTEGER,first_seen INTEGER)");
            sql.execute("PRAGMA user_version=5");

            StorageSchema.migrate(connection);

            MonitorHistory.AlertRule sending = MonitorHistory.alertRule(connection, 1);
            MonitorHistory.AlertRule quiet = MonitorHistory.alertRule(connection, 2);
            assertTrue(sending.notifyQq);
            assertTrue(sending.notifyGame);
            assertEquals("ALL", sending.recipientScope);
            assertEquals("INHERIT", sending.qqMode);
            assertEquals("FAULT", sending.category);
            assertFalse(sending.oneShot);
            assertEquals(sending.updatedAt, sending.triggerAt);
            assertEquals("Alice", sending.creatorName);
            assertEquals(player, sending.creatorPlayerId);
            assertEquals(account, sending.creatorAccountId);
            assertEquals(machine.toString(), sending.targets.get(0).targetKey);
            assertFalse(quiet.notifyQq);
            assertFalse(quiet.notifyGame);
        }
    }

    @Test
    void ruleListKeepsPublicScopeAndTargetsFromTheSameVersion() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("rules-snapshot.db"), 0)) {
            MonitorHistory.AlertRule rule = db.execute(sql -> MonitorHistory.createAlertRule(sql, "全员规则", "MODEL",
                "meta:43", "研磨机", "STOPPED_RUNNING", 15, null, true, true, player, 100));
            AtomicInteger statements = new AtomicInteger();
            MonitorHistory.AlertRule before = db.read(reader -> {
                Connection interleaved = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                        // 在读取规则头后、读取目标前提交另一连接的正常规则编辑。
                        if ("createStatement".equals(method.getName()) && statements.incrementAndGet() == 2) {
                            db.execute(sql -> MonitorHistory.updateAlertRule(sql, rule.id, "个人规则", "MODEL",
                                Collections.singletonList(new MonitorHistory.AlertRuleTarget("meta:55", "离心机")),
                                "STOPPED_RUNNING", 15, null, true,
                                new MonitorHistory.AlertDelivery(false, true, "SELF", "PRIVATE_ONLY", "NOTICE", false),
                                player, 200));
                        }
                        try {
                            return method.invoke(reader, args);
                        } catch (InvocationTargetException ex) {
                            throw ex.getCause();
                        }
                    });
                return MonitorHistory.alertRules(interleaved).get(0);
            });
            assertEquals("ALL", before.recipientScope);
            assertEquals("meta:43", before.targets.get(0).targetKey);
            MonitorHistory.AlertRule after = db.read(sql -> MonitorHistory.alertRules(sql).get(0));
            assertEquals("SELF", after.recipientScope);
            assertEquals("meta:55", after.targets.get(0).targetKey);
        }
    }

    @Test
    void quickRuleReuseArmingAndConsumptionAreTransactional() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("quick-rules.db"), 0)) {
            db.recordSnapshot(snapshot(1, 1_000, IDLE, null));
            db.execute(connection -> {
                MonitorHistory.AlertRuleTarget target = new MonitorHistory.AlertRuleTarget(machine.toString(), "研磨机");
                MonitorHistory.AlertRule rule = MonitorHistory.createQuickAlertRule(connection, "研磨机停止提醒", target,
                    "STOPPED_RUNNING", null, false, false, player, 1_100);
                assertFalse(rule.notifyQq);
                assertTrue(rule.notifyGame);
                assertTrue(rule.oneShot);
                assertFalse(rule.armedAtCreation);
                assertEquals(rule.id, MonitorHistory.createQuickAlertRule(connection, "重复点击", target,
                    "STOPPED_RUNNING", null, false, false, player, 1_200).id);
                assertTrue(MonitorHistory.armQuickAlertRule(connection, rule.id));
                MonitorHistory.AlertRule armed = MonitorHistory.alertRule(connection, rule.id);
                assertTrue(armed.armedAtCreation);
                assertEquals(rule.updatedAt, armed.updatedAt);
                assertThrows(SQLException.class, () -> MonitorDatabase.transact(connection, () -> {
                    assertTrue(MonitorHistory.consumeAlertRule(connection, armed, 1_300));
                    throw new SQLException("模拟发送任务事务失败");
                }));
                assertNotNull(MonitorHistory.alertRule(connection, rule.id));
                assertTrue(MonitorHistory.consumeAlertRule(connection, armed, 1_400));
                assertFalse(MonitorHistory.consumeAlertRule(connection, armed, 1_500));
                assertNull(MonitorHistory.alertRule(connection, rule.id));
                assertEquals(1, ActivityLog.list(connection, "personal", player, null, 0, 2_000,
                    "consume_alert_rule", null, null, 10).items.size());
                assertTrue(ActivityLog.list(connection, "shared", null, null, 0, 2_000,
                    "consume_alert_rule", null, null, 10).items.isEmpty());
                return null;
            });
        }
    }

    @Test
    void protectsNewStorageAndRejectsAnotherApplicationsDatabase() throws Exception {
        Path privateDirectory = base.resolve("new-data");
        Path privateDatabase = privateDirectory.resolve("monitor.db");
        try (MonitorDatabase ignored = MonitorDatabase.open(privateDatabase, 0)) {
            if (privateDatabase.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(privateDirectory)));
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(privateDatabase)));
            }
        }
        Path other = base.resolve("other.db");
        try (Connection connection = new JDBC().connect("jdbc:sqlite:" + other, new java.util.Properties());
            Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE other_application (value TEXT NOT NULL)");
            sql.execute("INSERT INTO other_application VALUES('keep')");
        }
        assertThrows(SQLException.class, () -> MonitorDatabase.open(other, 0));
        try (Connection connection = MonitorDatabase.openReader(other);
            Statement sql = connection.createStatement();
            java.sql.ResultSet row = sql.executeQuery("SELECT value FROM other_application")) {
            assertTrue(row.next());
            assertEquals("keep", row.getString(1));
        }
    }

    @Test
    void interruptedBackupDoesNotPublishOrRotateExistingCopy() throws Exception {
        Path directory = base.resolve("backups");
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("interrupted.db"), 0)) {
            Path published = db.backup(directory, 1, 1);
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, () -> db.backup(directory, 2, 1));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertTrue(Files.isRegularFile(published));
            try (Stream<Path> files = Files.list(directory)) {
                assertEquals(1, files.count());
            }
        }
    }

    @Test
    void multiStepBackupKeepsConsistentSnapshotWhileWriterAdvances() throws Exception {
        ExecutorService copies = Executors.newSingleThreadExecutor();
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("online.db"), 0)) {
            db.recordSnapshot(snapshot(1, 1, RUNNING, null));
            db.execute(c -> {
                // 让备份跨过单次复制的 1024 页。
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("CREATE TABLE backup_padding(payload BLOB)");
                    sql.executeUpdate("INSERT INTO backup_padding VALUES(zeroblob(8388608))");
                }
                return null;
            });
            Future<Path> copy = copies.submit(() -> db.backup(base.resolve("backups"), 100, 1));
            int last = 1;
            do {
                last++;
                db.recordSnapshot(snapshot(last, last, last % 2 == 0 ? IDLE : RUNNING, null));
            } while (last < 200 && !copy.isDone());
            try (Connection saved = MonitorDatabase.openReader(copy.get(10, TimeUnit.SECONDS));
                Statement sql = saved.createStatement();
                ResultSet row = sql.executeQuery("SELECT sequence,(SELECT count(*) FROM machine_state_events),"
                    + " (SELECT length(payload) FROM backup_padding) FROM machines")) {
                assertTrue(row.next());
                assertTrue(row.getInt(1) >= 1 && row.getInt(1) <= last);
                assertEquals(row.getInt(1), row.getInt(2));
                assertEquals(8388608, row.getInt(3));
            }
        } finally {
            copies.shutdownNow();
        }
    }

    @Test
    void onlyCleanReadersReturnToPoolAndClosingReleasesIdleAndBorrowedConnections() throws Exception {
        MonitorDatabase db = MonitorDatabase.open(base.resolve("reuse.db"), 0);
        try (MonitorDatabase ignored = db) {
            Connection clean = db.read(c -> c);
            assertSame(clean, db.read(c -> c));
            Connection transaction = db.read(c -> {
                c.setAutoCommit(false);
                return c;
            });
            assertTrue(transaction.isClosed());
            Connection failed = db.read(c -> c);
            assertThrows(SQLException.class, () -> db.read(c -> {
                assertSame(failed, c);
                throw new SQLException("模拟查询失败");
            }));
            assertTrue(failed.isClosed());
            Connection borrowed = db.read(c -> {
                Connection idle = db.read(second -> second);
                db.close();
                assertTrue(idle.isClosed());
                assertFalse(c.isClosed());
                return c;
            });
            assertTrue(borrowed.isClosed());
            assertThrows(SQLException.class, () -> db.read(c -> 1));
        }
    }

    @Test
    void maintenanceResumesWithoutSplittingMachineBucketsAndCanCancelOldRetention() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("slices.db"), 0)) {
            List<MachineSnapshot> samples = new java.util.ArrayList<>();
            for (int i = 0; i < 275; i++) {
                samples.add(new MachineSnapshot(new UUID(0, i + 1), world, 0, i, 4, 0, 1, "机器", "type",
                    LOADED, RUNNING, true, false, MachineSnapshot.EnergyKind.EU, 0, 1, 1, 0, 10, 1L, null));
            }
            db.recordSnapshots(samples, 5000);
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("WITH RECURSIVE t(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM t WHERE n<14)"
                        + " INSERT INTO metric_buckets SELECT machine_id,n*60000,60000,60000,60000,0,0,60000,60000"
                        + " FROM machines,t");
                    sql.executeUpdate("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM t WHERE n<3000)"
                        + " INSERT INTO data_gaps(from_at,to_at,reason) SELECT n,n+1,'test' FROM t");
                    sql.executeUpdate("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM t WHERE n<5000)"
                        + " INSERT INTO recipe_snapshots(id,recipe_json) SELECT n,'{}' FROM t");
                }
                return null;
            });
            long now = 2 * SnapshotHistory.DAY + SnapshotHistory.QUARTER;
            db.maintenance(now, 2, 180, 1L << 30);
            assertTrue(db.maintenancePending());
            db.cancelMaintenance();
            assertFalse(db.maintenancePending());
            db.maintenance(now, 30, 180, 1L << 30);
            int passes = 1;
            while (db.maintenancePending()) {
                assertTrue(++passes < 10);
                db.continueMaintenance(now + passes * 200L, (c, id) -> {}, ids -> {});
            }
            assertTrue(passes > 1);
            db.read(c -> {
                try (Statement sql = c.createStatement();
                    ResultSet row = sql.executeQuery("SELECT count(*),sum(observed_ms),min(bucket_ms),"
                        + " (SELECT count(*) FROM data_gaps),(SELECT count(*) FROM recipe_snapshots) FROM metric_buckets")) {
                    assertTrue(row.next());
                    assertEquals(275, row.getInt(1));
                    assertEquals(275 * 900000, row.getLong(2));
                    assertEquals(900000, row.getInt(3));
                    assertEquals(3000 - 2048, row.getInt(4));
                    assertEquals(0, row.getInt(5));
                }
                return null;
            });
        }
    }

    @Test
    void budgetCheckRunsEvenWithBacklogAndResumeUsesActualCompletionTime() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("resume-budget.db"), 0)) {
            long budget = 1L << 20;
            assertFalse(db.maintenance(1000, 30, 180, budget).historyPaused);
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM t WHERE n<4095)"
                        + " INSERT INTO recipe_snapshots(id,recipe_json) SELECT n,printf('%1024s','{}') FROM t");
                }
                return null;
            });
            assertTrue(db.maintenance(2000, 30, 180, budget).historyPaused);
            assertTrue(db.maintenancePending());
            assertFalse(db.continueMaintenance(2200, (c, id) -> {}, ids -> {}).historyPaused);
            assertFalse(db.maintenancePending());
            db.read(c -> {
                try (Statement sql = c.createStatement();
                    ResultSet row = sql.executeQuery("SELECT from_at,to_at FROM data_gaps WHERE reason='history_budget'")) {
                    assertTrue(row.next());
                    assertEquals(2000, row.getLong(1));
                    assertEquals(2200, row.getLong(2));
                    assertFalse(row.next());
                }
                return null;
            });
        }
    }

    @Test
    void silencedFaultPageMatchesSingleChecksForGlobalPerMachineAndExpiredRules() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("fault-page.db"), 0)) {
            UUID second = UUID.randomUUID();
            db.recordSnapshot(snapshot(1, 1, RUNNING, null));
            db.recordSnapshot(new MachineSnapshot(second, world, 0, 1, 2, 3, 4, "压缩机", "type",
                LOADED, RUNNING, true, false, MachineSnapshot.EnergyKind.EU, 1, 1, 1, 1, 10, 2L, null));
            for (UUID id : new UUID[] {machine, second}) {
                db.record(new FaultObservation(id, 1, 1, 2, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
                db.record(new FaultObservation(id, 2, 2, 3, STARTED, FaultObservation.Kind.OVERHEAT, "heat"));
            }
            db.execute(c -> {
                MonitorHistory.setSilence(c, machine, null, 10, player, 5);
                MonitorHistory.setSilence(c, null, ELECTRIC_POWER_LOSS, 20, player, 5);
                MonitorHistory.setSilence(c, second, FaultObservation.Kind.OVERHEAT, 15, player, 5);
                MonitorHistory.setSilence(c, null, null, 7, player, 5);
                List<MonitorHistory.Fault> faults = MonitorHistory.faults(c, null, true, 0, 6, 10, null, null).items;
                assertEquals(4, faults.size());
                for (long now : new long[] {6, 7, 10, 15, 20}) {
                    Set<Long> muted = MonitorHistory.silencedFaults(c, faults, now);
                    for (MonitorHistory.Fault fault : faults) {
                        assertEquals(MonitorHistory.isSilenced(c, fault.machineId, FaultObservation.Kind.valueOf(fault.kind),
                            now), muted.contains(fault.id));
                    }
                }
                return null;
            });
        }
    }

    @Test
    void brieflyQueuesConcurrentReadsWithoutRaisingTheConnectionLimit() throws Exception {
        ExecutorService callers = Executors.newFixedThreadPool(3);
        CountDownLatch acquired = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("readers.db"), 0)) {
            MonitorDatabase.SqlQuery<Void> holdReader = connection -> {
                acquired.countDown();
                assertTrue(release.await(3, TimeUnit.SECONDS));
                return null;
            };
            Future<Void> first = callers.submit(() -> db.read(holdReader));
            Future<Void> second = callers.submit(() -> db.read(holdReader));
            assertTrue(acquired.await(1, TimeUnit.SECONDS));
            try {
                Future<Integer> busy = callers.submit(() -> db.read(connection -> 42));
                ExecutionException refusal = assertThrows(ExecutionException.class,
                    () -> busy.get(1, TimeUnit.SECONDS));
                assertTrue(refusal.getCause() instanceof SQLException);

                CountDownLatch queued = new CountDownLatch(1);
                Future<Integer> next = callers.submit(() -> {
                    queued.countDown();
                    return db.read(connection -> 42);
                });
                assertTrue(queued.await(1, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> next.get(40, TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals(42, next.get(1, TimeUnit.SECONDS).intValue());
                first.get(1, TimeUnit.SECONDS);
                second.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void linkedHistoryCombinesBucketsAndRanksWithoutLosingOriginalIdsOrReopeningStaleSettings() throws Exception {
        UUID current = UUID.randomUUID();
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("identity-history.db"), 0)) {
            db.recordSnapshot(snapshot(1, 1_000, RUNNING, null));
            db.recordSnapshot(snapshot(2, 2_000, IDLE, null));
            db.record(new FaultObservation(machine, 3, 3, 2_100, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.record(new FaultObservation(machine, 4, 4, 2_200, RECOVERED, ELECTRIC_POWER_LOSS, null));
            db.recordGap(machine, 2_300, 2_400, "queue_overflow");
            db.execute(c -> MonitorHistory.setLabels(c, machine, "主机", null, null, player, 2_500));
            db.recordSnapshot(new MachineSnapshot(current, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
                LOADED, RUNNING, true, null, MachineSnapshot.EnergyKind.EU, 3_000, 5, 5, 0, 0, 60L, null));
            db.recordSnapshot(new MachineSnapshot(current, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
                LOADED, IDLE, true, null, MachineSnapshot.EnergyKind.EU, 5_000, 6, 6, 0, 0, 60L, null));
            db.execute(c -> MachineIdentities.reconcile(c, 6_000));
            db.read(c -> {
                assertEquals(current, MonitorHistory.canonicalId(c, machine));
                assertEquals(1, MonitorHistory.lastMachines(c, world, 0).size());
                assertEquals(Collections.singleton(current), MonitorHistory.labels(c).keySet());
                MonitorHistory.History history = MonitorHistory.history(c, current, 0, 6_000, 2, null, null);
                assertEquals(current, history.events.get(0).originalMachineId);
                assertEquals(1, history.buckets.size());
                assertEquals(3_000, history.buckets.get(0).runningMs);
                assertEquals("50", history.buckets.get(0).energyPerTick);
                assertEquals(1, history.gaps.size());
                assertEquals(0L, history.coverage.actualFrom);
                assertEquals(5_000L, history.coverage.actualTo);
                MonitorHistory.StateEvent tail = history.events.get(1);
                MonitorHistory.History next = MonitorHistory.history(c, machine, 0, 6_000, 2, tail.observedAt, tail.id);
                assertEquals(2, next.events.size());
                assertEquals(machine, next.events.get(0).originalMachineId);
                assertNull(next.nextCursor);
                MonitorHistory.Fault fault = MonitorHistory.faults(c, current, false, 0, 6_000, 2, null, null).items.get(0);
                assertEquals(current, fault.machineId);
                assertEquals(machine, fault.originalMachineId);
                List<MonitorHistory.Rank> ranks = MonitorHistory.statistics(c, 0, 6_000, 10).machineRanks;
                assertEquals(1, ranks.size());
                assertEquals(current, ranks.get(0).machineId);
                assertEquals(3_000, ranks.get(0).runningMs);
                assertEquals("主机", ranks.get(0).name);
                return null;
            });
            assertThrows(IllegalArgumentException.class, () ->
                db.execute(c -> MonitorHistory.setFavorite(c, player, machine, true)));
            assertThrows(IllegalArgumentException.class, () ->
                db.execute(c -> MonitorHistory.setLabels(c, machine, "过期", null, null, player, 6_100)));
        }
    }

    @Test
    void recordsStateTransitionsWithExactRecipeAndHonorsGapsAndRestart() throws Exception {
        Path file = base.resolve("monitor.db");
        RecipeSnapshot recipe = new RecipeSnapshot("recipe-A", Collections.emptyList(), Collections.emptyList(), 10, 30);
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            db.recordSnapshot(snapshot(1, 1_000, RUNNING, recipe));
            db.recordSnapshot(snapshot(2, 2_000, RUNNING, recipe));
            db.recordSnapshot(snapshot(3, 3_000, IDLE, null));
            db.recordGap(machine, 3_000, 4_000, "queue_overflow");
            db.recordSnapshot(snapshot(4, 4_000, RUNNING, recipe));
            db.recordSnapshot(snapshot(5, 10_000, IDLE, null));
            db.recordSnapshot(snapshot(4, 11_000, RUNNING, recipe));
            MonitorHistory.History first = db.read(c -> MonitorHistory.history(c, machine, 0, 12_000, 2, null, null));
            assertEquals(2, first.events.size());
            assertEquals("recipe-A", first.events.get(1).recipe.recipeId);
            assertEquals("4000:3", first.nextCursor);
            assertEquals(2, first.gaps.size());
            assertEquals("sampling_gap", first.gaps.get(1).reason);
            assertEquals(2_000, first.buckets.get(0).runningMs);
            assertEquals(2_000, first.buckets.get(0).observedMs);
            assertEquals("30", first.buckets.get(0).energyPerTick);
            MonitorHistory.History next = db.read(c -> MonitorHistory.history(c, machine, 0, 12_000, 2, 4_000L, 3L));
            assertEquals(2, next.events.size());
            assertEquals("RUNNING", next.events.get(1).activity);
            assertNull(next.nextCursor);
            assertThrows(SQLException.class, () -> db.read(c -> c.createStatement().execute("DELETE FROM machines")));
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 30_000)) {
            MachineSnapshot previous = db.read(MonitorHistory::lastMachines).get(0);
            assertEquals(MachineSnapshot.Availability.UNKNOWN, previous.availability);
            assertEquals(1, db.read(c -> MonitorHistory.lastMachines(c, world)).size());
            assertTrue(db.read(c -> MonitorHistory.lastMachines(c, UUID.randomUUID())).isEmpty());
            db.recordSnapshot(snapshot(1, 30_000, IDLE, null));
            MonitorHistory.History past = db.read(c -> MonitorHistory.history(c, machine, 0, 40_000, 10, null, null));
            assertEquals("server_restart", past.gaps.get(2).reason);
            assertEquals(2_000, past.buckets.get(0).observedMs);
            MonitorHistory.Statistics statistics = db.read(c -> MonitorHistory.statistics(c, 0, 40_000, 10));
            assertEquals(2_000, statistics.days.get(0).runningMs);
        }
    }

    @Test
    void removedMachineClearsCurrentRunAndRestoresLegacyTombstoneWithoutChangingHistory() throws Exception {
        RecipeSnapshot.Resource output = new RecipeSnapshot.Resource("item", "gt:material", 0, null,
            "测试产物", "2", "item", null);
        RecipeSnapshot recipe = new RecipeSnapshot("recent-recipe", Collections.emptyList(),
            Collections.singletonList(output), 10, 30);
        MachineSnapshot running = new MachineSnapshot(machine, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine",
            LOADED, RUNNING, true, true, MachineSnapshot.EnergyKind.EU, 3, 1_000, 1, 1, 2, 10, 30L, 2, 7,
            recipe, recipe.outputs, null);
        MachineSnapshot unloaded = running.withAvailability(MachineSnapshot.Availability.UNLOADED, 1_500, 2, 2);
        assertEquals(3, unloaded.voltageTier);
        assertEquals(2, unloaded.progress);
        assertEquals(30L, unloaded.energyPerTick);
        assertEquals(recipe, unloaded.recipe);
        assertEquals(recipe.outputs, unloaded.pendingOutputs);

        MachineSnapshot removed = running.withAvailability(MachineSnapshot.Availability.REMOVED, 2_000, 3, 3);
        assertEquals(MachineSnapshot.Activity.NOT_APPLICABLE, removed.activity);
        assertEquals(0, removed.progress);
        assertEquals(0, removed.maxProgress);
        assertEquals(0, removed.parallel);
        assertEquals(0, removed.runSequence);
        assertNull(removed.energyPerTick);
        assertNull(removed.recipe);
        assertTrue(removed.pendingOutputs.isEmpty());

        Path file = base.resolve("removed-run.db");
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            db.recordSnapshot(running);
            assertEquals(3, db.read(c -> MonitorHistory.lastMachines(c, world)).get(0).voltageTier);
            db.recordSnapshot(removed);
            // 旧版已拆除快照仍保存了最后一轮进度、耗能与并行数。
            JsonObject legacy = SnapshotHistory.GSON.toJsonTree(running).getAsJsonObject();
            legacy.addProperty("availability", "REMOVED");
            legacy.addProperty("activity", "NOT_APPLICABLE");
            legacy.addProperty("observedAt", removed.observedAt);
            legacy.remove("recipe");
            legacy.remove("pendingOutputs");
            legacy.remove("voltageTier");
            db.execute(c -> {
                try (PreparedStatement update = c.prepareStatement("UPDATE machines SET snapshot_json=? WHERE machine_id=?")) {
                    update.setString(1, SnapshotHistory.GSON.toJson(legacy));
                    update.setString(2, machine.toString());
                    update.executeUpdate();
                }
                return null;
            });
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 3_000)) {
            MachineSnapshot restored = db.read(c -> MonitorHistory.lastMachines(c, world, 0)).get(0);
            assertEquals(MachineSnapshot.Availability.REMOVED, restored.availability);
            assertEquals(2_000L, restored.removedAt);
            assertNull(restored.voltageTier);
            assertEquals(0, restored.maxProgress);
            assertEquals(0, restored.runSequence);
            assertNull(restored.energyPerTick);
            MonitorHistory.History history = db.read(c -> MonitorHistory.history(c, machine, 0, 3_000, 10, null, null));
            assertEquals("REMOVED", history.events.get(0).availability);
            assertNull(history.events.get(0).recipe);
            assertEquals(recipe.recipeId, history.events.get(1).recipe.recipeId);
        }
    }

    @Test
    void historyCapsOversizedRecipePayloadWithoutHidingRecipeChange() throws Exception {
        char[] value = new char[70_000];
        java.util.Arrays.fill(value, 'x');
        RecipeSnapshot recipe = new RecipeSnapshot("large",
            Collections.singletonList(new RecipeSnapshot.Resource("item", "gt:resource", 0, null,
                new String(value), "1", "item", null)),
            Collections.emptyList(), 5, 1);
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            db.recordSnapshot(snapshot(1, 100, RUNNING, recipe));
            MonitorHistory.History history = db.read(c -> MonitorHistory.history(c, machine, 0, 1_000, 1, null, null));
            assertTrue(history.coverage.recipesTruncated);
            assertEquals("large", history.events.get(0).recipeId);
            assertNull(history.events.get(0).recipe);
        }
    }

    @Test
    void rollsUpRetainsActiveFaultAndPausesThenResumesHistory() throws Exception {
        long day = SnapshotHistory.DAY;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            db.recordSnapshot(snapshot(1, 100, RUNNING, null));
            db.recordSnapshot(snapshot(2, 1_100, IDLE, null));
            db.record(new FaultObservation(machine, 3, 3, day, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.maintenance(2 * day, 30, 180, 512 * 1024 * 1024L);
            MonitorHistory.History history = db.read(c -> MonitorHistory.history(c, machine, 0, 2 * day, 10, null, null));
            assertEquals(900_000, history.buckets.get(0).bucketMs);
            assertEquals(1_000, history.buckets.get(0).observedMs);
            assertTrue(db.maintenance(40 * day, 30, 180, 1).historyPaused);
            db.recordSnapshot(snapshot(4, 40 * day + 100, RUNNING, null));
            assertTrue(db.read(MonitorHistory::activeKinds).get(machine).contains(ELECTRIC_POWER_LOSS));
            assertFalse(db.maintenance(40 * day + 1_000, 30, 180, 512 * 1024 * 1024L).historyPaused);
            db.recordSnapshot(snapshot(5, 40 * day + 1_500, RUNNING, null));
            db.recordSnapshot(snapshot(6, 40 * day + 2_500, IDLE, null));
            MonitorHistory.History resumed = db.read(
                c -> MonitorHistory.history(c, machine, 40 * day, 41 * day, 10, null, null));
            assertEquals("history_budget", resumed.gaps.get(0).reason);
            assertEquals(1_000, resumed.buckets.get(0).observedMs);
            assertEquals(2, resumed.events.size());
        }
    }

    @Test
    void atomicFaultHandlerAndHistoricalGroupSurviveMetadataChanges() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            db.recordSnapshot(snapshot(1, 100, RUNNING, null));
            MonitorHistory.Group group = db.execute(c -> MonitorHistory.createGroup(c, "北区", player, 101));
            db.execute(c -> MonitorHistory.setLabels(c, machine, "主机", group.id, "测试", player, 102));
            final FaultObservation event = new FaultObservation(machine, 2, 2, 103, STARTED, ELECTRIC_POWER_LOSS,
                "power_loss");
            assertThrows(SQLException.class, () -> db.record(event, (c, id, signal) -> {
                MonitorHistory.audit(c, player, 103, "fault_handler", "test");
                throw new SQLException("测试通知写入失败");
            }));
            assertTrue(db.recentFaults(machine, 20).isEmpty());
            assertEquals(0, db.read(c -> {
                try (Statement sql = c.createStatement();
                    java.sql.ResultSet rows = sql.executeQuery("SELECT count(*) FROM audit_events WHERE action='fault_handler'")) {
                    rows.next();
                    return rows.getInt(1);
                }
            }).intValue());
            db.record(event);
            long id = db.recentFaults(machine, 10).get(0).id;
            db.execute(c -> MonitorHistory.deleteGroup(c, group.id, player, 104));
            assertNull(db.read(MonitorHistory::labels).get(machine).groupId);
            assertEquals("北区", db.read(c -> MonitorHistory.fault(c, id)).groupName);
            assertTrue(db.execute(c -> MonitorHistory.acknowledge(c, id, player, 105)).booleanValue());
            assertFalse(db.execute(c -> MonitorHistory.acknowledge(c, id, player, 106)).booleanValue());
            assertEquals(105L, db.read(c -> MonitorHistory.fault(c, id)).acknowledgedAt.longValue());
            assertNull(db.read(c -> MonitorHistory.fault(c, id)).endedAt);
        }
    }

    @Test
    void duplicateGroupNamesReportInvalidInputWithoutChangingGroups() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            MonitorHistory.Group original = db.execute(c -> MonitorHistory.createGroup(c, "EU 北区", player, 100));
            MonitorHistory.Group other = db.execute(c -> MonitorHistory.createGroup(c, "南区", player, 101));
            assertThrows(IllegalArgumentException.class,
                () -> db.execute(c -> MonitorHistory.createGroup(c, "eu 北区", player, 102)));
            assertThrows(IllegalArgumentException.class,
                () -> db.execute(c -> MonitorHistory.renameGroup(c, other.id, "eu 北区", player, 103)));
            assertTrue(db.<Boolean>execute(c -> MonitorHistory.renameGroup(c, original.id, "eu 北区", player, 104)));
            List<MonitorHistory.Group> groups = db.read(MonitorHistory::groups);
            assertEquals(2, groups.size());
            assertEquals("eu 北区", groups.get(0).name);
            assertEquals("南区", groups.get(1).name);
        }
    }

    @Test
    void listsAndCancelsActiveSilencesBeyondTheHistoryPageLimit() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            db.execute(c -> {
                try (PreparedStatement sql = c.prepareStatement(
                    "WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<200)"
                        + " INSERT INTO silences(kind,until_at,actor,created_at)"
                        + " SELECT 'STEAM_SUPPLY_LOSS',200,?,100 FROM rows")) {
                    sql.setString(1, player.toString());
                    sql.executeUpdate();
                }
                MonitorHistory.Silence created = MonitorHistory.setSilence(c, null, ELECTRIC_POWER_LOSS, 300,
                    player, 101);
                assertTrue(MonitorHistory.isSilenced(c, machine, ELECTRIC_POWER_LOSS, 101));
                List<MonitorHistory.Silence> visible = MonitorHistory.silences(c, 101);
                assertEquals(201, visible.size());
                assertEquals(created.id, visible.get(200).id);
                assertTrue(MonitorHistory.deleteSilence(c, visible.get(200).id, player, 102));
                assertFalse(MonitorHistory.isSilenced(c, machine, ELECTRIC_POWER_LOSS, 102));
                return null;
            });
        }
    }

    @Test
    void dailyChartIncludesRetainedDaysBeyondTheIncidentPageLimit() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("monitor.db"), 0)) {
            db.execute(c -> {
                try (PreparedStatement sql = c.prepareStatement(
                    "WITH RECURSIVE days(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM days WHERE n<249)"
                        + " INSERT INTO daily_rollups(machine_id,started_at,fault_count)"
                        + " SELECT ?,n*86400000,1 FROM days")) {
                    sql.setString(1, machine.toString());
                    sql.executeUpdate();
                }
                MonitorHistory.Statistics statistics = MonitorHistory.statistics(c, 0, 250 * 86400000L, 5);
                assertEquals(250, statistics.days.size());
                assertEquals(250, statistics.machineRanks.get(0).faultCount);
                return null;
            });
        }
    }

    @Test
    void keepsOnlyOwnBackupsAndReopensAnIndependentCopy() throws Exception {
        Path file = base.resolve("monitor.db");
        Path backups = Files.createDirectories(base.resolve("backups"));
        Path unrelated = Files.write(backups.resolve("user.db"), new byte[] { 5 });
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            assertNull(db.lastBackupAt(backups));
            db.recordSnapshot(snapshot(1, 100, RUNNING, null));
            Path first = db.backup(backups, 1_000, 2);
            db.record(new FaultObservation(machine, 2, 2, 101, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            Path second = db.backup(backups, 2_000, 2);
            Path third = db.backup(backups, 3_000, 2);
            assertFalse(Files.exists(first));
            assertTrue(Files.exists(second));
            assertTrue(Files.exists(third));
            assertEquals(3_000L, db.lastBackupAt(backups).longValue());
            assertEquals(Files.size(second) + Files.size(third), db.backupBytes(backups));
            assertTrue(Files.exists(unrelated));
            try (Stream<Path> files = Files.list(backups)) {
                assertEquals(3, files.count());
            }
            Path restored = Files.copy(third, base.resolve("restored.db"));
            try (MonitorDatabase copy = MonitorDatabase.open(restored, 4_000)) {
                assertEquals(db.serverId(), copy.serverId());
                assertNotEquals(db.runId(), copy.runId());
                assertEquals(1, copy.recentFaults(machine, 10).size());
            }
        }
    }

    @Test
    void removedMachineIsRetainedFor24HoursThenPurgedWithForeignKeysAndAlertRulesWork() throws Exception {
        long day = SnapshotHistory.DAY;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("v4.db"), 0)) {
            db.recordSnapshot(snapshot(1, 1_000, RUNNING, null));
            db.execute(c -> {
                try (PreparedStatement account = c.prepareStatement(
                    "INSERT INTO web_accounts(id,username,password) VALUES(?,?,?)")) {
                    account.setString(1, player.toString());
                    account.setString(2, "Alisa");
                    account.setString(3, "hash");
                    account.executeUpdate();
                }
                MonitorHistory.setLabels(c, machine, "测试机", null, "备注", player, 1_100);
                MonitorHistory.setFavorite(c, player, machine, true);
                MonitorHistory.addGlobalHiddenModel(c, "meta:43", "研磨机", player, "Alisa", 1_200);
                MonitorHistory.addUserHiddenMachine(c, player, "Alisa", "MACHINE", machine.toString(), "测试机", 1_300);
                MonitorHistory.AlertRule rule = MonitorHistory.createAlertRule(c, "停机报警", "MACHINE",
                    machine.toString(), "测试机", "STOPPED_RUNNING", 15, null, true, true, player, 1_400);
                assertEquals(1, MonitorHistory.globalHiddenModels(c).size());
                assertEquals(1, MonitorHistory.userHiddenMachines(c, player).size());
                assertEquals(1, MonitorHistory.alertRules(c).size());
                assertEquals("STOPPED_RUNNING", rule.ruleType);
                return null;
            });
            db.record(new FaultObservation(machine, 2, 2, 1_500, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            // 标记为已移除
            db.recordSnapshot(snapshot(3, 2_000, IDLE, null).withAvailability(MachineSnapshot.Availability.REMOVED, 2_000, 3, 3));
            // 23 小时内仍可在 lastMachines(..., removedAfter) 中查到，且未被永久清理
            db.maintenance(2_000 + day - 3_600_000L, 30, 180, 512 * 1024 * 1024L);
            assertEquals(1, db.read(c -> MonitorHistory.lastMachines(c, world, 2_000 - 1)).size());
            // 满 24 小时后彻底清理机器与外键关联表，自动关闭未结故障并保留历史故障记录
            db.maintenance(2_000 + day + 1_000L, 30, 180, 512 * 1024 * 1024L);
            assertTrue(db.read(c -> MonitorHistory.lastMachines(c, world, 0)).isEmpty());
            assertTrue(db.read(MonitorHistory::alertRules).isEmpty());
            assertTrue(db.read(c -> MonitorHistory.userHiddenMachines(c, player)).isEmpty());
            assertTrue(db.read(MonitorHistory::activeKinds).isEmpty());
            java.util.List<MonitorDatabase.Incident> history = db.recentFaults(machine, 10);
            assertEquals(1, history.size());
            assertNotNull(history.get(0).endedAt);
            MonitorHistory.Fault fault = db.read(c -> MonitorHistory.fault(c, history.get(0).id));
            assertEquals(43, fault.metaId);
            assertEquals(snapshot(1, 1_000, RUNNING, null).name, fault.name);
        }
    }

    @Test
    void multiTargetRulePrunesOnlyPurgedMachineAndFaultsAllStateReturnsOpenAndClosed() throws Exception {
        long day = SnapshotHistory.DAY;
        UUID secondMachine = UUID.randomUUID();
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("v5-multi.db"), 0)) {
            db.recordSnapshot(snapshot(1, 1_000, RUNNING, null));
            db.recordSnapshot(new MachineSnapshot(secondMachine, world, 0, 5, 60, 0, 44, "离心机", "GtMachine",
                LOADED, RUNNING, true, null, MachineSnapshot.EnergyKind.EU, 1_000, 1, 1, 0, 0, 30L, null));
            MonitorHistory.AlertRule created = db.execute(c -> MonitorHistory.createAlertRule(c, "关键设备监控", "MACHINE",
                java.util.Arrays.asList(
                    new MonitorHistory.AlertRuleTarget(machine.toString(), "研磨机"),
                    new MonitorHistory.AlertRuleTarget(secondMachine.toString(), "离心机"),
                    new MonitorHistory.AlertRuleTarget(machine.toString(), "重复去重")),
                "STOPPED_RUNNING", 30, null, true, true, player, 1_100));
            assertEquals(2, created.targets.size());
            assertTrue(created.hasTargetKey(machine.toString()));
            assertTrue(created.hasTargetKey(secondMachine.toString()));

            // 更新为不存在的机器 UUID 必须抛出 IllegalArgumentException（对应 HTTP 400）
            UUID nonexistent = UUID.randomUUID();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                db.execute(c -> MonitorHistory.updateAlertRule(c, created.id, "无效更新", "MACHINE",
                    Collections.singletonList(new MonitorHistory.AlertRuleTarget(nonexistent.toString(), "未知")),
                    "STOPPED_RUNNING", 15, null, true, true, player, 1_200)));
            // 静音不存在的机器也应抛出 IllegalArgumentException（对应 HTTP 400 而非 503）
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                db.execute(c -> MonitorHistory.setSilence(c, nonexistent, ELECTRIC_POWER_LOSS, 9_999_999L, player, 1_200)));

            // 同时记录一条已恢复故障和一条进行中故障，验证 open=null 可同时查询
            db.record(new FaultObservation(secondMachine, 2, 2, 1_500, STARTED, ELECTRIC_POWER_LOSS, "drainEnergyForProcess"));
            db.record(new FaultObservation(secondMachine, 3, 3, 1_600, RECOVERED, ELECTRIC_POWER_LOSS, null));
            db.record(new FaultObservation(secondMachine, 4, 4, 1_700, STARTED, FaultObservation.Kind.MAINTENANCE_FAILURE, "maintenance"));
            MonitorHistory.Page<MonitorHistory.Fault> allFaults = db.read(c ->
                MonitorHistory.faults(c, secondMachine, null, 0, 5_000, 50, null, null, null));
            assertEquals(2, allFaults.items.size());
            assertNull(allFaults.items.get(0).endedAt);
            assertNotNull(allFaults.items.get(1).endedAt);

            // 移除并清理第一台机器后，多机规则应仅剔除第一台机器而保留第二台
            db.recordSnapshot(snapshot(2, 2_000, IDLE, null).withAvailability(MachineSnapshot.Availability.REMOVED, 2_000, 2, 2));
            db.maintenance(2_000 + day + 1_000L, 30, 180, 512 * 1024 * 1024L);
            java.util.List<MonitorHistory.AlertRule> remainingRules = db.read(MonitorHistory::alertRules);
            assertEquals(1, remainingRules.size());
            assertEquals(1, remainingRules.get(0).targets.size());
            assertEquals(secondMachine.toString(), remainingRules.get(0).targetKey);
            assertEquals(secondMachine.toString(), remainingRules.get(0).targets.get(0).targetKey);
        }
    }

    private MachineSnapshot snapshot(long seq, long at, MachineSnapshot.Activity activity, RecipeSnapshot recipe) {
        return new MachineSnapshot(machine, world, 0, 3, 60, 0, 43, "研磨机", "GtMachine", LOADED, activity, true, null,
            MachineSnapshot.EnergyKind.EU, at, seq, seq, 0, recipe == null ? 0 : 10, 30L, recipe);
    }
}
