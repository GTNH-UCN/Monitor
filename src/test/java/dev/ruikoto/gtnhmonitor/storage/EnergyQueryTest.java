package dev.ruikoto.gtnhmonitor.storage;

import static dev.ruikoto.gtnhmonitor.storage.SnapshotHistory.DAY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EnergyQueryTest {
    @TempDir Path directory;
    private final UUID world = UUID.randomUUID();
    private final long now = 30 * DAY;

    private EnergyQuery query(long start, long end, Map<String, String> filters) {
        return new EnergyQuery(world, now, start, end, filters);
    }

    @Test
    void combinesMultipleResolutionsWithoutLosingLargeValuesOrMixingWorlds() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("trend.db"), now)) {
            db.execute(c -> {
                try (PreparedStatement coverage = c.prepareStatement("INSERT INTO energy_coverage VALUES(?,?,?,100,0)");
                    PreparedStatement data = c.prepareStatement("INSERT INTO energy_buckets VALUES(?,?,?,?,?,?,?,?)")) {
                    for (UUID id : new UUID[]{world, UUID.randomUUID()}) {
                        long at = now - 3_600_000;
                        for (long size : new long[]{900_000, 60_000, 10_000}) {
                            coverage.setLong(1, size);
                            coverage.setLong(2, at);
                            coverage.setString(3, id.toString());
                            coverage.executeUpdate();
                            for (int i = 0; i < 10; i++) {
                                data.setLong(1, size);
                                data.setLong(2, at);
                                data.setString(3, id.toString());
                                data.setInt(4, i % 2);
                                data.setString(5, "meta:" + i);
                                data.setInt(6, i);
                                data.setLong(7, 100_000_000L);
                                data.setLong(8, i);
                                data.executeUpdate();
                            }
                            at += size;
                        }
                    }
                }
                return null;
            });
            Map<String, String> filters = new HashMap<>();
            filters.put("groupBy", "type");
            EnergyQuery.Result result = db.read(query(0, now, filters)::read);
            assertEquals(720, result.buckets.length);
            assertEquals(3_600_000, result.bucketMs);
            assertEquals("3000000000000000000135", result.totalEu);
            assertEquals(1e19, result.averageEut);
            assertEquals(result.averageEut, result.peakEut);
            assertEquals(now - 3_600_000, result.peakAt);
            assertEquals(10, result.ranking.size());
            assertEquals("meta:9", result.ranking.get(0).key);
            assertEquals(9, result.series.size());
            assertEquals("__other__", result.series.get(8).key);
            assertEquals("600000000000000000003", result.series.get(8).eu[719]);
            assertTrue(result.buckets[719].partial);
            assertNull(result.buckets[718].eu);
            BigInteger stack = BigInteger.ZERO;
            for (EnergyQuery.Series row : result.series) stack = stack.add(new BigInteger(row.eu[719]));
            assertEquals(result.totalEu, stack.toString());

            filters.put("groupBy", "voltage");
            EnergyQuery.Result tiers = db.read(query(0, now, filters)::read);
            assertEquals(result.totalEu, tiers.totalEu);
            assertEquals("LV", tiers.ranking.get(0).name);
            filters.put("voltageTier", "1");
            filters.put("groupBy", "type");
            EnergyQuery.Result lv = db.read(query(0, now, filters)::read);
            assertEquals(tiers.ranking.get(0).totalEu, lv.totalEu);
            filters.put("machineTypeKey", "meta:1");
            EnergyQuery.Result one = db.read(query(0, now, filters)::read);
            assertEquals("300000000000000000003", one.totalEu);
            filters.put("voltageTier", "0");
            EnergyQuery.Result missing = db.read(query(0, now, filters)::read);
            assertNull(missing.averageEut);
            assertNull(missing.buckets[719].eu);
        }
    }

    @Test
    void boundsPointsAndValidatesUserInput() throws Exception {
        Map<String, String> defaults = Collections.emptyMap();
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("empty.db"), now)) {
            assertEquals(10_000, db.read(query(now - 3_600_000, now, defaults)::read).bucketMs);
            assertEquals(60_000, db.read(query(now - DAY, now, defaults)::read).bucketMs);
            assertEquals(900_000, db.read(query(0, 60_000, defaults)::read).bucketMs);
            assertEquals(672, db.read(query(now - 7 * DAY, now, defaults)::read).buckets.length);
            assertNull(db.read(query(0, now, defaults)::read).availableFrom);
        }
        assertThrows(IllegalArgumentException.class, () -> query(0, now + 1, defaults));
        assertThrows(IllegalArgumentException.class, () -> query(now, now + 10_000, defaults));
        assertThrows(IllegalArgumentException.class, () -> query(0, now, Collections.singletonMap("voltageTier", "16")));
        assertThrows(IllegalArgumentException.class, () -> query(0, now, Collections.singletonMap("machineTypeKey", "x,y")));
    }
}
