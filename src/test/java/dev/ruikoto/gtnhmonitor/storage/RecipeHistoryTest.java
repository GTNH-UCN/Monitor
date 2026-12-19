package dev.ruikoto.gtnhmonitor.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

class RecipeHistoryTest {

    @TempDir Path dir;
    private static final long BUDGET = 512L * 1024 * 1024;
    private final UUID machine = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final RecipeSnapshot recipe = new RecipeSnapshot("test",
        Collections.singletonList(new RecipeSnapshot.Resource("fluid", "oxygen", 0, null, "氧气", "1000", "mB", null)),
        Collections.singletonList(new RecipeSnapshot.Resource("item", "gt:dust", 1, null, "钛粉", "2", "item", 7500)),
        20, 16);

    private RecipeCommit commit(long sequence, long at) {
        return new RecipeCommit(machine, world, sequence, sequence, at, recipe, 4);
    }

    private MachineSnapshot snapshot(long sequence, long at) {
        return new MachineSnapshot(machine, world, 0, 1, 2, 3, 4, "机器", "type", MachineSnapshot.Availability.LOADED,
            MachineSnapshot.Activity.RUNNING, true, true, MachineSnapshot.EnergyKind.EU,
            at, sequence + 10, sequence, 2, 20, 64L, 4, sequence, recipe, Collections.emptyList());
    }

    private JsonObject query(MonitorDatabase db, long now, String search) throws Exception {
        return db.read(sql -> RecipeQuery.query(sql, world, null, now, 0, now + 1, 40, "", search, null,
            db.runId(), Collections.emptyMap(), "runs", "", "", 30));
    }

    @Test
    void migratesVersionSevenObservationsAndRestoresNewCommitsFromBackup() throws Exception {
        Path file = dir.resolve("legacy.db");
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            db.recordSnapshot(snapshot(1, 10));
            // 在临时测试库重建旧版本结构，保留真实的机器与配方状态行。
            db.execute(connection -> {
                try (Statement sql = connection.createStatement()) {
                    dropVersionNine(sql);
                    sql.execute("DROP TABLE recipe_runs");
                    sql.execute("DROP TABLE recipe_gaps");
                    sql.execute("ALTER TABLE machine_state_events DROP COLUMN recipe_sequence");
                    sql.execute("PRAGMA user_version=7");
                }
                return null;
            });
        }
        Path copy = dir.resolve("restored.db");
        try (MonitorDatabase db = MonitorDatabase.open(file, 20)) {
            RecipeHistory.record(db, Collections.singletonList(commit(1, 30)), 31, BUDGET);
            Files.copy(db.backup(dir.resolve("backups"), 32, 1), copy);
        }
        try (MonitorDatabase restored = MonitorDatabase.open(copy, 40)) {
            JsonArray runs = query(restored, 41, "氧气").getAsJsonArray("items");
            assertEquals(2, runs.size());
            assertEquals("commit", runs.get(0).getAsJsonObject().get("source").getAsString());
            assertEquals("observation", runs.get(1).getAsJsonObject().get("source").getAsString());
            assertFalse(runs.get(1).getAsJsonObject().getAsJsonObject("recipe").has("parallel"));
        }
    }

    @Test
    void exactRunsRepeatButSnapshotDoesNotDuplicateAndCursorIsStable() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("cycles.db"), 0)) {
            MachineSnapshot live = snapshot(2, 15);
            db.recordSnapshot(live);
            RecipeHistory.record(db, Arrays.asList(commit(1, 10), commit(2, 10), commit(2, 10),
                new RecipeCommit(machine, UUID.randomUUID(), 3, 3, 10, recipe, 1)), 20, BUDGET);
            JsonObject first = db.read(sql -> RecipeQuery.query(sql, world, machine, 20, 0, 20, 1, "",
                "氧气", null, db.runId(), Collections.singletonMap(machine, live), "runs", "", "", 30));
            JsonObject item = first.getAsJsonArray("items").get(0).getAsJsonObject();
            assertTrue(item.get("running").getAsBoolean());
            assertEquals(4, item.getAsJsonObject("recipe").get("parallel").getAsInt());
            assertEquals(7500, item.getAsJsonObject("recipe").getAsJsonArray("outputs").get(0)
                .getAsJsonObject().get("chance").getAsInt());
            String cursor = first.get("nextCursor").getAsString();
            JsonObject second = db.read(sql -> RecipeQuery.query(sql, world, machine, 20, 0, 20, 1,
                cursor, "氧气", null, db.runId(),
                Collections.singletonMap(machine, live), "runs", "", "", 30));
            assertFalse(second.has("nextCursor"));
            assertFalse(second.getAsJsonArray("items").get(0).getAsJsonObject().get("running").getAsBoolean());
            assertEquals(2, query(db, 20, "钛粉").getAsJsonArray("items").size());
            assertEquals(0, query(db, 20, "错别字").getAsJsonArray("items").size());
            db.maintenance(20, 30, 180, BUDGET);
            long future = 30 * SnapshotHistory.DAY + 100;
            db.maintenance(future, 60, 180, BUDGET);
            JsonArray old = query(db, future, "").getAsJsonArray("items");
            assertEquals(1, old.size());
            assertEquals("observation", old.get(0).getAsJsonObject().get("source").getAsString());
            assertFalse(old.get(0).getAsJsonObject().getAsJsonObject("recipe").has("parallel"));
        }
    }

    private static void dropVersionNine(Statement sql) throws SQLException {
        sql.execute("DROP TRIGGER recipe_legacy_remove");
        sql.execute("DROP TABLE recipe_blocks");
        sql.execute("DROP TABLE recipe_templates");
        sql.execute("DROP TABLE recipe_machines");
        sql.execute("DROP TABLE recipe_stats");
    }

    @Test
    void incrementalMigrationCanRestartWithoutDuplicatingOrChangingLegacyRuns() throws Exception {
        Path file = dir.resolve("legacy8.db");
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            db.recordSnapshot(snapshot(1, 10));
            db.execute(connection -> {
                try (Statement sql = connection.createStatement()) {
                    dropVersionNine(sql);
                    sql.execute("WITH RECURSIVE numbers(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM numbers WHERE i<600)"
                        + " INSERT INTO recipe_runs(machine_id,world_id,run_id,sequence,game_tick,started_at,recipe_id,parallel)"
                        + " SELECT machine_id,world_id,run_id,i,i*2,i*3,recipe_id,nullif(i%5,0) FROM machines,numbers");
                    sql.execute("PRAGMA user_version=8");
                }
                return null;
            });
        }
        for (int pass = 1; pass <= 3; pass++) {
            try (MonitorDatabase db = MonitorDatabase.open(file, 2000 + pass)) {
                if (pass == 1) {
                    // 低空间期间仍可修改策略并运行维护，不应顺带迁移旧记录。
                    RecipeHistory.configure(db, BUDGET, 60);
                    db.maintenance(2000, 30, 180, BUDGET);
                    assertEquals(BUDGET, db.recipeStats().budgetBytes);
                    assertEquals(60, db.recipeStats().retentionDays);
                    assertEquals(600, db.recipeStats().pendingMigration);
                    assertEquals(0, db.recipeStats().blocks);
                }
                RecipeHistory.record(db, pass == 1 ? Collections.singletonList(commit(1, 2001))
                    : Collections.emptyList(), 2000 + pass, BUDGET);
                assertEquals(601, db.recipeStats().runs);
                assertEquals(Math.max(0, 600 - pass * 256), db.recipeStats().pendingMigration);
                assertEquals(40, query(db, 2100, "").getAsJsonArray("items").size());
                db.read(sql -> {
                    try (Statement check = sql.createStatement();
                        ResultSet rows = check.executeQuery("SELECT segment_id,payload,parallel FROM recipe_blocks"
                            + " WHERE segment_id<0 ORDER BY segment_id DESC")) {
                        int count = 0;
                        while (rows.next()) {
                            long id = ++count;
                            assertEquals(-id, rows.getLong(1));
                            RecipeCodec.Point point = RecipeCodec.decode(rows.getBytes(2), 1)[0];
                            assertEquals(id, point.sequence);
                            assertEquals(id * 2, point.tick);
                            assertEquals(id * 3, point.at);
                            assertEquals(id % 5, rows.getInt(3));
                        }
                        assertEquals(600 - db.recipeStats().pendingMigration, count);
                    }
                    return null;
                });
            }
        }
    }

    @Test
    void failedMigrationPreservesLegacyRowsWhileLiveCommitsContinueAndRetryIsThrottled() throws Exception {
        Path file = dir.resolve("migration-retry.db");
        try (MonitorDatabase db = MonitorDatabase.open(file, 0)) {
            db.recordSnapshot(snapshot(1, 10));
            db.execute(connection -> {
                try (Statement sql = connection.createStatement()) {
                    dropVersionNine(sql);
                    sql.execute("INSERT INTO recipe_runs(machine_id,world_id,run_id,sequence,game_tick,started_at,recipe_id)"
                        + " SELECT machine_id,world_id,run_id,1,1,10,recipe_id FROM machines");
                    sql.execute("PRAGMA user_version=8");
                }
                return null;
            });
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 100)) {
            db.execute(c -> {
                try (Statement q = c.createStatement()) {
                    q.execute("CREATE TRIGGER fail_legacy BEFORE INSERT ON recipe_blocks WHEN NEW.segment_id<0"
                        + " BEGIN SELECT RAISE(ABORT,'simulate migration failure'); END");
                }
                return null;
            });
            RecipeHistory.record(db, Collections.singletonList(commit(1, 120)), 120, BUDGET);
            assertTrue(db.recipeStats().migrationFailed);
            assertEquals(1, db.recipeStats().pendingMigration);
            assertEquals(1, db.recipeStats().blocks);
            db.execute(c -> {
                try (Statement q = c.createStatement()) {
                    q.execute("DROP TRIGGER fail_legacy");
                }
                return null;
            });
            RecipeHistory.record(db, Collections.singletonList(commit(2, 150)), 150, BUDGET);
            assertTrue(db.recipeStats().migrationFailed);
            assertEquals(1, db.recipeStats().pendingMigration);
            assertEquals(3, db.recipeStats().runs);
            RecipeHistory.record(db, Collections.emptyList(), 60120, BUDGET);
            assertFalse(db.recipeStats().migrationFailed);
            assertEquals(0, db.recipeStats().pendingMigration);
            assertEquals(3, db.recipeStats().runs);
            assertEquals(3, query(db, 60120, "").getAsJsonArray("items").size());
        }
    }

    @Test
    void rollingBudgetKeepsNewestHistoryWithoutAffectingNormalHistoryOrOtherTemplateReferences() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("budget.db"), 0)) {
            db.recordSnapshot(snapshot(1, 11));
            int total = 0;
            for (int cycle = 0; cycle < 8; cycle++) {
                List<RecipeCommit> batch = new ArrayList<>();
                for (int i = 0; i < 512; i++) {
                    int sequence = ++total;
                    batch.add(new RecipeCommit(machine, world, sequence, sequence, sequence, recipe, sequence % 2 + 1));
                }
                RecipeHistory.record(db, batch, total, 256 * 1024);
                assertEquals(total, db.recipeStats().lastAt);
                assertEquals(total, db.recipeStats().evicted + db.recipeStats().runs);
                assertTrue(db.recipeStats().dataBytes <= 256 * 1024);
            }
            assertTrue(db.recipeStats().evicted > total / 2);
            StorageMaintenance.Result usage = db.maintenance(total, 30, 180, BUDGET);
            assertFalse(usage.historyPaused);
            assertEquals(usage.totalDataBytes, usage.dataBytes + db.recipeStats().dataBytes);
            JsonObject page = query(db, total + 1, "");
            assertTrue(page.get("hasEvictions").getAsBoolean());
            assertFalse(page.get("hasGaps").getAsBoolean());
            assertEquals(total, page.getAsJsonArray("items").get(0).getAsJsonObject().get("startedAt").getAsLong());
            RecipeHistory.record(db, Collections.emptyList(), SnapshotHistory.DAY + total + 1, BUDGET, 1);
            assertEquals(0, db.recipeStats().runs);
            assertEquals(0, db.recipeStats().templates);
            assertEquals(total, db.recipeStats().expired + db.recipeStats().evicted);
            assertEquals(1, query(db, total + 1, "").getAsJsonArray("items").size());
        }
    }

    @Test
    void uniqueRecipeChurnReleasesDictionariesAndGapRetentionFollowsLongerHistory() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("churn.db"), 0)) {
            for (int pass = 0; pass < 6; pass++) {
                List<RecipeCommit> batch = new ArrayList<>();
                for (int i = 0; i < 512; i++) {
                    int seq = pass * 512 + i + 1;
                    RecipeSnapshot unique = new RecipeSnapshot("unique" + seq, recipe.inputs, recipe.outputs, 20, 32);
                    batch.add(new RecipeCommit(UUID.randomUUID(), world, seq, seq, seq, unique, 2));
                }
                RecipeHistory.record(db, batch, 4000 + pass, 512 * 1024, 90);
            }
            assertTrue(db.recipeStats().evicted > 2048);
            assertTrue(db.recipeStats().runs > 100);
            assertEquals(3072, db.recipeStats().lastAt);
            db.execute(c -> {
                RecipeHistory.gap(c, 100, 200, "recipe_queue");
                try (Statement q = c.createStatement();
                    ResultSet r = q.executeQuery("SELECT (SELECT count(*) FROM recipe_snapshots),"
                        + " (SELECT count(*) FROM recipe_templates),(SELECT count(*) FROM recipe_machines)")) {
                    assertTrue(r.next());
                    for (int i = 1; i <= 3; i++) assertEquals(db.recipeStats().runs, r.getLong(i));
                }
                return null;
            });
            db.maintenance(60 * SnapshotHistory.DAY, 30, 180, BUDGET);
            assertTrue(query(db, 5000, "").get("hasGaps").getAsBoolean());
            db.maintenance(100 * SnapshotHistory.DAY, 30, 180, BUDGET);
            assertFalse(query(db, 5000, "").get("hasGaps").getAsBoolean());
        }
    }

    @Test
    void rollsBackPartiallyWrittenBatchAndRetriedAppendIsIdempotent() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("retry.db"), 0)) {
            RecipeHistory.record(db, Collections.singletonList(commit(1, 10)), 10, BUDGET);
            db.execute(c -> {
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TRIGGER fail_append BEFORE INSERT ON recipe_blocks"
                        + " BEGIN SELECT RAISE(ABORT,'simulate write failure'); END");
                }
                return null;
            });
            List<RecipeCommit> batch = Arrays.asList(commit(2, 15), new RecipeCommit(machine, world, 3, 3, 18, recipe, 2));
            assertThrows(SQLException.class, () -> RecipeHistory.record(db, batch, 20, BUDGET));
            assertEquals(1, db.recipeStats().runs);
            assertEquals(1, query(db, 20, "").getAsJsonArray("items").size());
            db.execute(c -> {
                try (Statement s = c.createStatement()) {
                    s.execute("DROP TRIGGER fail_append");
                }
                return null;
            });
            RecipeHistory.record(db, batch, 20, BUDGET);
            RecipeHistory.record(db, batch, 20, BUDGET);
            assertEquals(3, db.recipeStats().runs);
            assertEquals(2, db.recipeStats().blocks);
            assertEquals(3, query(db, 20, "").getAsJsonArray("items").size());
        }
    }

    @Test
    void startsNewSegmentAfterStopOrClockRollbackAndCleansUpRemovedMachines() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("segment.db"), 0)) {
            db.recordSnapshot(snapshot(1, 10));
            RecipeHistory.record(db, Arrays.asList(commit(1, 10), commit(2, 11), commit(3, 9),
                new RecipeCommit(machine, world, 4, 4, 12, recipe, 4, 1),
                new RecipeCommit(machine, world, 5, 5, RecipeWriter.WINDOW + 12, recipe, 4, 1)),
                RecipeWriter.WINDOW + 12, BUDGET);
            assertEquals(4, db.recipeStats().blocks);
            int segments = db.read(c -> {
                try (Statement query = c.createStatement();
                    ResultSet rows = query.executeQuery("SELECT count(DISTINCT segment_id) FROM recipe_blocks")) {
                    assertTrue(rows.next());
                    return rows.getInt(1);
                }
            });
            assertEquals(3, segments);
            long removedAt = RecipeWriter.WINDOW + 13;
            db.recordSnapshot(snapshot(5, removedAt)
                .withAvailability(MachineSnapshot.Availability.REMOVED, removedAt, 16, 10));
            db.maintenance(removedAt + SnapshotHistory.DAY, 30, 180, BUDGET);
            assertEquals(0, db.recipeStats().runs);
            assertEquals(0, db.recipeStats().templates);
        }
    }

    @Test
    void removalSplitsLargeRecipeHistoryAndDefersMachineNotificationUntilComplete() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("bounded-purge.db"), 0)) {
            db.recordSnapshot(snapshot(1, 10));
            UUID active = UUID.randomUUID();
            List<RecipeCommit> batch = new ArrayList<>();
            int blocks = RecipeHistory.TRIM_LIMIT + 20;
            for (int i = 1; i <= blocks; i++) {
                batch.add(new RecipeCommit(machine, world, i, i, 10 + i, recipe, 1 + i % 2));
            }
            batch.add(new RecipeCommit(active, world, blocks + 1, blocks + 1, blocks + 11, recipe, 2));
            RecipeHistory.record(db, batch, blocks + 11, BUDGET);
            assertEquals(blocks + 1, db.recipeStats().blocks);
            long removedAt = blocks + 12;
            db.recordSnapshot(snapshot(1, 10).withAvailability(MachineSnapshot.Availability.REMOVED, removedAt, 12, blocks + 2));
            long now = removedAt + SnapshotHistory.DAY;
            List<UUID> purged = new ArrayList<>();
            db.maintenance(now, 30, 180, BUDGET, (sql, id) -> {}, purged::addAll);
            assertTrue(db.maintenancePending());
            assertTrue(purged.isEmpty());
            assertTrue(db.recipeStats().blocks >= blocks + 1 - RecipeHistory.TRIM_LIMIT);
            assertTrue(db.recipeStats().blocks < blocks + 1);
            db.read(sql -> {
                try (Statement query = sql.createStatement();
                    ResultSet row = query.executeQuery("SELECT availability FROM machines")) {
                    assertTrue(row.next());
                    assertEquals("REMOVED", row.getString(1));
                }
                return null;
            });
            for (int i = 0; db.maintenancePending() && i < 5; i++) {
                db.continueMaintenance(++now, (sql, id) -> {}, purged::addAll);
            }
            assertFalse(db.maintenancePending());
            assertEquals(Collections.singletonList(machine), purged);
            assertEquals(1, db.recipeStats().runs);
            assertEquals(1, db.recipeStats().templates);
            assertEquals(0, db.recipeStats().expired);
            assertEquals(0, db.recipeStats().evicted);
            assertEquals(active.toString(), query(db, now, "").getAsJsonArray("items")
                .get(0).getAsJsonObject().get("machineId").getAsString());
        }
    }

    @Test
    void corruptActiveBlockDoesNotPreventFutureCommits() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("corrupt.db"), 0)) {
            RecipeHistory.record(db, Collections.singletonList(commit(1, 10)), 20, BUDGET);
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.executeUpdate("UPDATE recipe_blocks SET payload=zeroblob(length(payload))");
                }
                return null;
            });
            RecipeHistory.record(db, Collections.singletonList(commit(2, 30)), 40, BUDGET);
            JsonObject result = query(db, 50, "");
            assertTrue(result.get("hasGaps").getAsBoolean());
            assertTrue(result.get("hasCorruption").getAsBoolean());
            assertEquals(1, result.getAsJsonArray("items").size());
            assertEquals(1, db.recipeStats().corrupt);
        }
    }

    @Test
    void boundedLoadPreservesFastRepeatedCommits() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("throughput.db"), 0)) {
            List<RecipeCommit> batch = new ArrayList<>();
            UUID[] machines = new UUID[256];
            for (int i = 0; i < machines.length; i++) machines[i] = UUID.randomUUID();
            long start = System.nanoTime();
            int count = 32 * 512;
            for (int i = 1; i <= count; i++) {
                batch.add(new RecipeCommit(machines[i % machines.length], world, i, i / 256, 100 + i, recipe, 16));
                if (i % 512 == 0) {
                    RecipeHistory.record(db, batch, 100 + i, BUDGET);
                    batch.clear();
                }
            }
            long elapsed = System.nanoTime() - start;
            long size = db.read(c -> {
                try (Statement sql = c.createStatement(); ResultSet result = sql.executeQuery(
                    "SELECT sum(entries),(SELECT count(*) FROM recipe_snapshots),"
                    + "(SELECT (page_count-freelist_count)*page_size FROM pragma_page_count(),"
                    + "pragma_freelist_count(),pragma_page_size()) FROM recipe_blocks")) {
                    assertTrue(result.next());
                    assertEquals(count, result.getInt(1));
                    assertEquals(1, result.getInt(2));
                    return result.getLong(3);
                }
            });
            assertTrue(size < BUDGET / 4);
            long read = System.nanoTime();
            assertEquals(40, query(db, count + 101, "氧气").getAsJsonArray("items").size());
            assertEquals(0, query(db, count + 101, "不存在").getAsJsonArray("items").size());
            System.out.printf("recipe_blocks count=%d elapsed_ms=%d data_bytes=%d search_ms=%d%n",
                count, elapsed / 1000000, size, (System.nanoTime() - read) / 1000000);
        }
    }
}
