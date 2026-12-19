package dev.ruikoto.gtnhmonitor.storage;

import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity.IDLE;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity.RUNNING;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.LOADED;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.REMOVED;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.UNLOADED;
import static dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.DAY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.model.EnergySource;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

class EnergyHistoryTest {

    @TempDir Path directory;
    private final UUID world = UUID.randomUUID();
    private final EnergySource source = new EnergySource() {
        @Override public String typeKey(int metaId) { return metaId == 2 ? "multi" : "basic"; }
        @Override public String consumption(int metaId, long raw) {
            return (metaId == 2 ? BigInteger.valueOf(raw).negate() : BigInteger.valueOf(raw)).max(BigInteger.ZERO).toString();
        }
        @Override public long boundaryTick(long at) { return at == 10_000 ? 122 : at == 20_000 ? 322 : -1; }
    };

    private MonitorDatabase open() throws Exception {
        MonitorDatabase db = MonitorDatabase.open(directory.resolve("energy.db"), 0);
        db.setEnergySource(source);
        return db;
    }

    private MachineSnapshot reading(int id, int meta, Integer tier, long time, long sequence, long tick,
        Activity activity, Long draw, EnergyKind kind) {
        return new MachineSnapshot(new UUID(0, id), world, 0, id, 2, 3, meta, "机器", "GT", LOADED, activity,
            true, true, kind, tier, time, sequence, tick, 0, 10, draw, 0, 0, null, Collections.emptyList(), null);
    }

    private MachineSnapshot sample(int id, int tier, long time, long tick, long draw) {
        return reading(id, 1, tier, time, time, tick, RUNNING, draw, EnergyKind.EU);
    }

    private long scalar(MonitorDatabase db, String query) throws Exception {
        return db.read(connection -> {
            try (Statement sql = connection.createStatement(); ResultSet rows = sql.executeQuery(query)) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        });
    }

    private BigInteger total(MonitorDatabase db) throws Exception {
        return db.read(connection -> {
            try (Statement sql = connection.createStatement();
                ResultSet rows = sql.executeQuery("SELECT sum(eu_hi),sum(eu_lo) FROM energy_buckets")) {
                assertTrue(rows.next());
                return BigInteger.valueOf(rows.getLong(1)).multiply(BigInteger.valueOf(EnergyHistory.BASE))
                    .add(BigInteger.valueOf(rows.getLong(2)));
            }
        });
    }

    private void maintain(MonitorDatabase db, long now) throws Exception {
        db.maintenance(now, 30, 180, 512L << 20);
        int count = 0;
        while (db.maintenancePending()) {
            assertTrue(++count < 50);
            db.continueMaintenance(now, (c, id) -> {}, ids -> {});
        }
    }

    @Test
    void sharedTickClockSplitsStaggeredSamplesAndKeepsPreviousTier() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(sample(1, 3, 9000, 100, 30), sample(2, 3, 9100, 103, 20)), 5000);
            db.recordSnapshot(sample(1, 4, 10_000, 123, 10));
            db.recordSnapshot(sample(2, 3, 11_000, 130, 0));
            MachineSnapshot last = sample(1, 4, 11_000, 130, 20);
            db.recordSnapshots(Arrays.asList(last, last), 5000);
            assertEquals(22, scalar(db, "SELECT ticks FROM energy_coverage WHERE started_at=0"));
            assertEquals(8, scalar(db, "SELECT ticks FROM energy_coverage WHERE started_at=10000"));
            assertEquals(22 * 30 + 19 * 20, scalar(db, "SELECT eu_lo FROM energy_buckets WHERE started_at=0"));
            assertEquals(30 + 8 * 20, scalar(db, "SELECT eu_lo FROM energy_buckets WHERE started_at=10000 AND voltage_tier=3"));
            assertEquals(7 * 10, scalar(db, "SELECT eu_lo FROM energy_buckets WHERE voltage_tier=4"));
            assertEquals(2, scalar(db, "SELECT count(*) FROM energy_coverage WHERE partial<>0"));
        }
    }

    @Test
    void confirmsLastTickSampledJustBeforeBoundaryWithoutAddingAnExtraTick() throws Exception {
        try (MonitorDatabase db = open()) {
            for (int i = 0; i <= 11; i++) {
                db.recordSnapshot(sample(1, 2, 9950 + i * 1000, 122 + i * 20, 10));
            }
            assertEquals(200, scalar(db, "SELECT ticks FROM energy_coverage WHERE started_at=10000"));
            assertEquals(0, scalar(db, "SELECT partial FROM energy_coverage WHERE started_at=10000"));
            assertEquals(2000, scalar(db, "SELECT eu_lo FROM energy_buckets WHERE started_at=10000"));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_coverage WHERE started_at=0"));
        }
    }

    @Test
    void firstObservationAtTheLastTickDoesNotCompleteAnUnrelatedRange() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(sample(1, 2, 10_000, 122, 10), sample(1, 2, 15_000, 222, 10),
                sample(2, 2, 19_950, 322, 10)), 5000);
            db.recordSnapshot(sample(2, 2, 20_950, 342, 10));
            assertEquals(100, scalar(db, "SELECT ticks FROM energy_coverage WHERE started_at=10000"));
            assertTrue(scalar(db, "SELECT partial FROM energy_coverage WHERE started_at=10000") != 0);
        }
    }

    @Test
    void filteredAverageUsesStationTicksBeforeAndAfterRollup() throws Exception {
        try (MonitorDatabase db = open()) {
            MachineSnapshot hv = sample(2, 3, 60_000, 1000, 100);
            db.recordSnapshots(Arrays.asList(hv, hv.withAvailability(REMOVED, 70_000, 70_000, 1200),
                sample(1, 1, 60_000, 1000, 10), sample(1, 1, 120_000, 2200, 10)), 60_000);
            Map<String, String> hvOnly = Collections.singletonMap("voltageTier", "3");
            EnergyQuery.Result fine = db.read(new EnergyQuery(world, 150_000, 60_000, 130_000, hvOnly)::read);
            assertEquals(1200, fine.observedTicks);
            assertEquals("20000", fine.totalEu);
            assertEquals(20000.0 / 1200, fine.averageEut);
            assertTrue(fine.buckets[1].noMatch);
            assertEquals(0, fine.buckets[1].ticks);
            assertFalse(fine.buckets[6].noMatch);
            assertEquals(0, fine.buckets[6].ticks);
            maintain(db, 4_000_000);
            EnergyQuery.Result minute = db.read(new EnergyQuery(world, 4_000_000, 60_000, 130_000, hvOnly)::read);
            assertEquals(60_000, minute.bucketMs);
            assertEquals(fine.observedTicks, minute.observedTicks);
            assertEquals(fine.averageEut, minute.averageEut);
            assertEquals(fine.totalEu, minute.totalEu);
        }
    }

    @Test
    void overlappingBatchesFillHolesWithoutMultiplyingTheDenominator() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(sample(1, 2, 20_000, 200, 12), sample(1, 2, 22_000, 210, 5),
                sample(2, 4, 28_000, 250, 30), sample(2, 4, 30_000, 260, 4)), 5000);
            assertEquals(20, scalar(db, "SELECT ticks FROM energy_coverage"));
            assertTrue(scalar(db, "SELECT partial FROM energy_coverage") != 0);
            db.recordSnapshots(Arrays.asList(sample(3, 3, 21_000, 205, 9), sample(3, 3, 29_000, 255, 9)), 10_000);
            assertEquals(60, scalar(db, "SELECT ticks FROM energy_coverage"));
            assertEquals(0, scalar(db, "SELECT partial FROM energy_coverage"));
            assertEquals(1, scalar(db, "SELECT count(*) FROM energy_ticks"));
            assertEquals(BigInteger.valueOf(10 * 12 + 10 * 30 + 50 * 9), total(db));
        }
    }

    @Test
    void steamUnobservedAndZeroAreDistinctAndOldTicksDoNotCrossAGap() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(
                reading(1, 1, 2, 1000, 1, 10, RUNNING, 20L, EnergyKind.STEAM),
                reading(1, 1, 2, 2000, 2, 30, RUNNING, 2L, EnergyKind.STEAM),
                reading(2, 1, 2, 1000, 1, 10, RUNNING, null, EnergyKind.EU),
                reading(2, 1, 2, 2000, 2, 30, IDLE, null, EnergyKind.EU)), 5000);
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_buckets"));
            assertEquals(0, scalar(db, "SELECT ticks FROM energy_coverage"));
            db.recordSnapshot(sample(2, 2, 3000, 50, 8));
            assertEquals(20, scalar(db, "SELECT ticks FROM energy_coverage"));
            assertEquals(0, scalar(db, "SELECT eu_lo FROM energy_buckets"));
            db.recordGap(null, 3500, 3700, "observation_queue");
            db.recordSnapshot(sample(2, 2, 4000, 70, 5));
            db.recordSnapshot(reading(2, 1, 2, 3900, 4001, 80, RUNNING, 10L, EnergyKind.EU));
            db.recordSnapshot(sample(2, 2, 5000, 100, 5));
            db.recordSnapshot(sample(2, 2, 8000, 90, 5));
            db.recordSnapshot(sample(2, 2, 15000, 200, 5).withAvailability(UNLOADED, 15000, 15000, 200));
            db.recordSnapshot(sample(2, 2, DAY, 5000, 1));
            assertEquals(20, scalar(db, "SELECT sum(ticks) FROM energy_coverage"));
            assertEquals(BigInteger.ZERO, total(db));
            assertTrue(scalar(db, "SELECT count(*) FROM energy_coverage") <= 3);
        }
    }

    @Test
    void rollbackAndRetryKeepCoverageAndConsumptionAtomic() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshot(sample(1, 3, 1000, 1, 32));
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.execute("CREATE TRIGGER fail BEFORE INSERT ON energy_buckets BEGIN SELECT raise(ABORT,'test'); END");
                }
                return null;
            });
            MachineSnapshot next = sample(1, 3, 2000, 21, 32);
            assertThrows(SQLException.class, () -> db.recordSnapshot(next));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_coverage"));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_ticks"));
            assertEquals(1000, scalar(db, "SELECT observed_at FROM machines"));
            db.execute(c -> {
                try (Statement sql = c.createStatement()) { sql.execute("DROP TRIGGER fail"); }
                return null;
            });
            db.recordSnapshot(next);
            assertEquals(BigInteger.valueOf(640), total(db));
            assertEquals(20, scalar(db, "SELECT ticks FROM energy_coverage"));
        }
    }

    @Test
    void fullWidthValuesAndCoverageSurviveRestartRemovalAndBothRollups() throws Exception {
        BigInteger expected = BigInteger.ONE.shiftLeft(63).multiply(BigInteger.valueOf(203));
        try (MonitorDatabase db = open()) {
            MachineSnapshot start = reading(1, 2, null, 60_000, 1, 1, RUNNING, Long.MIN_VALUE, EnergyKind.EU);
            db.recordSnapshots(Arrays.asList(start, start.withAvailability(REMOVED, 80_000, 2, 204)), 60_000);
            assertEquals(expected, total(db));
            assertEquals(2, scalar(db, "SELECT count(*) FROM energy_buckets WHERE voltage_tier=-1 AND type_key='multi'"));
        }
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(sample(2, 3, 80_500, 1, 32), sample(2, 3, 81_000, 11, 5)), 5000);
            expected = expected.add(BigInteger.valueOf(320));
            maintain(db, 4_000_000);
            assertEquals(expected, total(db));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_ticks"));
            assertEquals(213, scalar(db, "SELECT ticks FROM energy_coverage WHERE bucket_ms=60000 AND partial=1"));
            maintain(db, 2 * DAY);
            assertEquals(0, scalar(db, "SELECT count(*) FROM machines WHERE meta_id=2"));
            assertEquals(expected, total(db));
            assertEquals(213, scalar(db, "SELECT ticks FROM energy_coverage WHERE bucket_ms=900000 AND partial=1"));
            maintain(db, 31 * DAY);
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_coverage"));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_buckets"));
        }
    }

    @Test
    void versionElevenUpgradePreservesRecipesAndEnergyAndAllowsNewWritesAndCleanup() throws Exception {
        RecipeSnapshot recipe = new RecipeSnapshot("iron", Collections.emptyList(), Collections.emptyList(), 20, 32);
        MachineSnapshot original = sample(1, 3, 1000, 1, 32);
        try (MonitorDatabase db = open()) {
            // 还原 v11 表结构后再写入原始数据，重新打开时走正常升级入口。
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.execute("ALTER TABLE recipe_stats DROP COLUMN purge_version");
                    sql.execute("ALTER TABLE recipe_stats DROP COLUMN purged_through");
                    sql.execute("PRAGMA user_version=11");
                }
                return null;
            });
            db.recordSnapshots(Arrays.asList(original, sample(1, 3, 2000, 21, 32)), 5000);
            RecipeHistory.record(db, Collections.singletonList(
                new RecipeCommit(original.machineId, world, 1, 1, 1000, recipe, 2)), 2000, 512L << 20);
        }
        try (MonitorDatabase db = open()) {
            assertEquals(StorageSchema.VERSION, scalar(db, "PRAGMA user_version"));
            assertEquals(0, scalar(db, "SELECT purge_version FROM recipe_stats"));
            assertEquals(-1, scalar(db, "SELECT purged_through FROM recipe_stats"));
            assertEquals(1, db.recipeStats().blocks);
            assertEquals(640, scalar(db, "SELECT eu_lo FROM energy_buckets WHERE voltage_tier=3"));
            assertEquals(20, scalar(db, "SELECT ticks FROM energy_coverage"));
            assertEquals(1, scalar(db, "SELECT count(*) FROM energy_ticks"));

            MachineSnapshot added = sample(2, 4, 3000, 1, 64);
            db.recordSnapshots(Arrays.asList(added, added.withAvailability(REMOVED, 4000, 4000, 21)), 5000);
            RecipeHistory.record(db, Collections.singletonList(
                new RecipeCommit(added.machineId, world, 1, 1, 3000, recipe, 1)), 4000, 512L << 20);
            assertEquals(2, db.recipeStats().runs);
            assertEquals(40, scalar(db, "SELECT ticks FROM energy_coverage"));
            assertEquals(BigInteger.valueOf(1920), total(db));

            maintain(db, DAY + 4001);
            assertTrue(scalar(db, "SELECT purge_version FROM recipe_stats") > 0);
            assertEquals(3000, scalar(db, "SELECT purged_through FROM recipe_stats"));
            assertEquals(BigInteger.valueOf(1920), total(db));
            var items = db.read(sql -> RecipeQuery.query(sql, world, null, DAY + 4001, 0, 5000, 10,
                "", "", null, db.runId(), Collections.emptyMap(), "runs", "", "", 30)).getAsJsonArray("items");
            assertEquals(1, items.size());
            assertEquals(original.machineId.toString(), items.get(0).getAsJsonObject().get("machineId").getAsString());
            assertEquals(1000, items.get(0).getAsJsonObject().get("startedAt").getAsLong());
        }
    }

    @Test
    void versionTenUpgradeNeverRebuildsPastEnergyFromCurrentMetadata() throws Exception {
        try (MonitorDatabase db = open()) {
            db.recordSnapshots(Arrays.asList(sample(1, 2, 1000, 1, 10), sample(1, 3, 2000, 21, 32)), 5000);
            db.execute(c -> {
                try (Statement sql = c.createStatement()) {
                    sql.execute("DROP TABLE energy_buckets");
                    sql.execute("DROP TABLE energy_coverage");
                    sql.execute("DROP TABLE energy_ticks");
                    sql.execute("ALTER TABLE machines DROP COLUMN energy_tick");
                    sql.execute("ALTER TABLE machines DROP COLUMN voltage_tier");
                    sql.execute("PRAGMA user_version=10");
                }
                return null;
            });
        }
        try (MonitorDatabase db = open()) {
            assertEquals(StorageSchema.VERSION, scalar(db, "PRAGMA user_version"));
            assertEquals(1, scalar(db, "SELECT count(*) FROM metric_buckets"));
            db.recordSnapshot(sample(1, 4, 3000, 1, 128));
            assertEquals(0, scalar(db, "SELECT count(*) FROM energy_coverage"));
            db.recordSnapshot(sample(1, 4, 4000, 21, 128));
            assertEquals(BigInteger.valueOf(2560), total(db));
        }
    }
}
