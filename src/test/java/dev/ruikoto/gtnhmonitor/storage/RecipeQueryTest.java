package dev.ruikoto.gtnhmonitor.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

class RecipeQueryTest {

    @TempDir Path directory;
    private final UUID machine = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final RecipeSnapshot template = new RecipeSnapshot("iron", Collections.emptyList(),
        Collections.singletonList(new RecipeSnapshot.Resource("item", "gregtech:dust", 1, null, "铁粉", "1",
            "item", 10000)), 10, 16);
    private Map<UUID, MachineSnapshot> live = Collections.emptyMap();

    private RecipeCommit commit(UUID id, long seq, long at, int parallel) {
        return new RecipeCommit(id, world, seq, seq, at, template, parallel);
    }

    private JsonObject read(MonitorDatabase db, long now, long from, long to, String view, String cursor, int limit,
        String segment) throws Exception {
        return db.read(sql -> RecipeQuery.query(sql, world, segment.isEmpty() ? null : machine, now, from, to, limit,
            cursor, "铁粉", null, db.runId(), live, view, segment, "iron", 30));
    }

    private static JsonObject first(JsonObject page) {
        return page.getAsJsonArray("items").get(0).getAsJsonObject();
    }

    @Test
    void linkedIdentitiesShareRecipePagesWithoutDuplicateObservationsOrCrossWorldResults() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("identity-recipes.db"), 0)) {
            RecipeHistory.record(db, Arrays.asList(commit(other, 1, 10, 1), commit(machine, 2, 11, 2),
                new RecipeCommit(other, UUID.randomUUID(), 3, 3, 12, template, 1)), 20, 1L << 30);
            db.recordSnapshot(new MachineSnapshot(other, world, 0, 1, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 10, 1, 1, 2, 20, 64L, 1, 1, template, Collections.emptyList()));
            MachineSnapshot current = new MachineSnapshot(machine, world, 0, 1, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 11, 2, 2, 2, 20, 64L, 2, 2, template, Collections.emptyList());
            db.recordSnapshot(current);
            db.recordGap(other, 1, 5, "sampling_gap");
            db.execute(c -> MachineIdentities.reconcile(c, 20));
            for (String view : new String[] {"segments", "runs"}) {
                for (UUID id : new UUID[] {machine, other, null}) {
                    JsonObject latest = db.read(sql -> RecipeQuery.query(sql, world, id, 20, 0, 20, 1,
                        "", "", null, db.runId(), live, view, "", "", 30));
                    assertTrue(latest.get("hasCaptureGaps").getAsBoolean());
                    assertEquals(2, first(latest).get("sequence").getAsInt());
                    assertFalse(first(latest).has("originalMachineId"));
                    JsonObject previous = db.read(sql -> RecipeQuery.query(sql, world, id, 20, 0, 20, 1,
                        latest.get("nextCursor").getAsString(), "", null, db.runId(), live, view, "", "", 30));
                    assertFalse(previous.has("nextCursor"));
                    assertEquals(1, first(previous).get("sequence").getAsInt());
                    assertEquals(machine.toString(), first(previous).get("machineId").getAsString());
                    assertEquals(other.toString(), first(previous).get("originalMachineId").getAsString());
                }
            }
            // 与普通拆机混合清理时，关联身份只归档，保留前后两个 UUID 的配方和同一份模板。
            UUID removed = UUID.randomUUID();
            RecipeHistory.record(db, Collections.singletonList(commit(removed, 4, 21, 1)), 22, 1L << 30);
            db.recordSnapshot(new MachineSnapshot(removed, world, 0, 2, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.REMOVED, MachineSnapshot.Activity.NOT_APPLICABLE, true, true,
                MachineSnapshot.EnergyKind.EU, 22, 5, 5, 0, 0, null, null));
            db.recordSnapshot(current.withAvailability(MachineSnapshot.Availability.REMOVED, 23, 6, 6));
            long now = SnapshotHistory.DAY + 23;
            db.maintenance(now, 30, 180, 1L << 30);
            assertEquals(3, db.recipeStats().runs);
            assertEquals(1, db.recipeStats().templates);
            JsonArray archived = db.read(sql -> RecipeQuery.query(sql, world, other, now, 0, 24, 10,
                "", "", null, db.runId(), live, "runs", "", "", 30)).getAsJsonArray("items");
            assertEquals(2, archived.size());
            assertEquals(machine.toString(), archived.get(0).getAsJsonObject().get("machineId").getAsString());
            assertEquals(other.toString(), archived.get(1).getAsJsonObject().get("originalMachineId").getAsString());
        }
    }

    @Test
    void concurrentMachinesKeepSequenceOrderAndSeparateParallelValuesAcrossLongBlocks() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("synchronized.db"), 0)) {
            long seq = 0;
            List<RecipeCommit> batch = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                UUID id = new UUID(0, i + 1);
                for (int j = 0; j < 900; j++) batch.add(commit(id, ++seq, j / 2, i % 4 + 1));
                if (i % 10 == 9) {
                    RecipeHistory.record(db, batch, 500, 1L << 30);
                    batch.clear();
                }
            }
            assertEquals(1000, db.recipeStats().blocks);
            assertEquals(900000, db.recipeStats().runs);
            RecipeQuery.SearchIndex index = new RecipeQuery.SearchIndex();
            for (String view : new String[] {"segments", "runs"}) {
                String cursor = "";
                int seen = 0;
                do {
                    String previous = cursor;
                    JsonObject page = db.read(sql -> RecipeQuery.query(sql, world, null, 500, 449, 450, 137, previous,
                        "DUST", null, db.runId(), live, view, "", "", 30, index));
                    for (JsonElement item : page.getAsJsonArray("items")) {
                        JsonObject row = item.getAsJsonObject();
                        boolean grouped = view.equals("segments");
                        int machineIndex = 999 - (grouped ? seen : seen / 2);
                        assertEquals(new UUID(0, machineIndex + 1).toString(), row.get("machineId").getAsString());
                        assertEquals((machineIndex + 1) * 900 - (grouped ? 0 : seen % 2), row.get("sequence").getAsLong());
                        assertEquals(machineIndex % 4 + 1, row.getAsJsonObject("recipe").get("parallel").getAsInt());
                        if (grouped) assertEquals(2, row.get("count").getAsInt());
                        seen++;
                    }
                    cursor = page.has("nextCursor") ? page.get("nextCursor").getAsString() : "";
                } while (!cursor.isEmpty());
                assertEquals(view.equals("segments") ? 1000 : 2000, seen);
            }
        }
    }

    @Test
    void cachedSearchFollowsResourcePackAndDictionaryChanges() throws Exception {
        Files.createDirectory(directory.resolve("icons"));
        Files.write(directory.resolve("manifest.json"), ("{\"version\":1,\"minecraft\":\"1.7.10\",\"gtnh\":\"2.9.2\","
            + "\"resources\":1,\"icons\":0}").getBytes(StandardCharsets.UTF_8));
        try (Connection connection = new JDBC().connect("jdbc:sqlite:" + directory.resolve("resources.sqlite"),
            new java.util.Properties()); Statement setup = connection.createStatement()) {
            setup.executeUpdate("PRAGMA user_version=1");
            setup.executeUpdate("CREATE TABLE resources(kind TEXT,registry TEXT,metadata INTEGER,nbt TEXT,name TEXT,icon TEXT)");
            setup.executeUpdate("CREATE TABLE icons(id TEXT)");
            setup.executeUpdate("INSERT INTO resources VALUES ('item','gregtech:dust',1,'','中文粉末',null)");
        }
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("search.db"), 0);
            DisplayAssets pack = DisplayAssets.load(directory)) {
            RecipeHistory.record(db, Arrays.asList(commit(machine, 1, 1, 2), commit(machine, 2, 2, 0)), 3, 1L << 30);
            RecipeQuery.SearchIndex index = new RecipeQuery.SearchIndex();
            for (DisplayAssets assets : new DisplayAssets[] {null, pack, pack, null, pack}) {
                JsonArray items = db.read(sql -> RecipeQuery.query(sql, world, null, 3, 0, 3, 20, "", "中文粉末",
                    assets, db.runId(), live, "runs", "", "", 30, index)).getAsJsonArray("items");
                assertEquals(assets == null ? 0 : 2, items.size());
                if (assets != null) {
                    assertFalse(items.get(0).getAsJsonObject().getAsJsonObject("recipe").has("parallel"));
                    assertEquals(2, items.get(1).getAsJsonObject().getAsJsonObject("recipe").get("parallel").getAsInt());
                }
            }
            RecipeHistory.record(db, Collections.emptyList(), 4, 1);
            assertEquals(0, db.read(sql -> RecipeQuery.query(sql, world, null, 4, 0, 4, 20, "", "中文粉末", pack,
                db.runId(), live, "runs", "", "", 30, index)).getAsJsonArray("items").size());
        }
    }

    @Test
    void clipsLogicalSegmentsAcrossBlocksAndPaginatesExactSubmissions() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("segments.db"), 0)) {
            List<RecipeCommit> batch = new ArrayList<>();
            for (int i = 1; i <= 1030; i++) batch.add(commit(machine, i, i, 3));
            batch.add(commit(other, 1031, 1025, 2));
            batch.add(commit(machine, 1032, 1031, 1));
            RecipeHistory.record(db, batch, 1100, 1L << 30);
            JsonObject first = read(db, 1100, 1021, 1029, "segments", "", 1, "");
            JsonObject row = first(first);
            assertEquals(1021, row.get("startedAt").getAsLong());
            assertEquals(1028, row.get("lastAt").getAsLong());
            assertEquals(8, row.get("count").getAsLong());
            String segment = row.get("segmentId").getAsString();
            JsonObject second = read(db, 1100, 1021, 1029, "segments", first.get("nextCursor").getAsString(), 1, "");
            assertEquals(other.toString(), first(second).get("machineId").getAsString());
            assertFalse(second.has("nextCursor"));
            JsonArray all = read(db, 1100, 0, 1100, "segments", "", 4, "").getAsJsonArray("items");
            assertEquals(3, all.size());
            assertEquals(1030, all.get(1).getAsJsonObject().get("count").getAsInt());

            String cursor = "";
            int expected = 1028;
            do {
                JsonObject page = read(db, 1100, 1021, 1029, "runs", cursor, 3, segment);
                for (JsonElement item : page.getAsJsonArray("items")) {
                    assertEquals(expected--, item.getAsJsonObject().get("startedAt").getAsInt());
                }
                cursor = page.has("nextCursor") ? page.get("nextCursor").getAsString() : "";
            } while (!cursor.isEmpty());
            assertEquals(1020, expected);
        }
    }

    @Test
    void pinnedCursorSurvivesTimeBoundaryAndLateCommitsButRejectsEviction() throws Exception {
        long past = SnapshotHistory.DAY * 30;
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("pages.db"), 0)) {
            RecipeHistory.record(db, Arrays.asList(commit(machine, 1, 101, 2), commit(other, 2, 103, 1)), 104, 1L << 30);
            MachineSnapshot latest = new MachineSnapshot(machine, world, 0, 1, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 105, 3, 1, 1, 10, 16L, 2, 1, template);
            db.recordSnapshot(latest);
            live = Collections.singletonMap(machine, latest);
            JsonObject page = read(db, past + 100, 0, 500, "runs", "", 1, "");
            String cursor = page.get("nextCursor").getAsString();
            RecipeHistory.record(db, Arrays.asList(commit(machine, 4, 102, 2), commit(other, 5, 103, 1)), 110, 1L << 30);
            JsonObject next = read(db, past + 102, 0, 500, "runs", cursor, 1, "");
            assertEquals(101, first(next).get("startedAt").getAsInt());
            assertTrue(first(next).get("stale").getAsBoolean());
            assertFalse(first(next).get("running").getAsBoolean());
            assertFalse(next.has("nextCursor"));
            JsonObject fresh = read(db, past + 102, 0, 500, "runs", "", 10, "");
            assertEquals(4, fresh.getAsJsonArray("items").size());
            assertEquals("observation", first(fresh).get("source").getAsString());
            assertThrows(IllegalArgumentException.class, () -> read(db, past + 102, 0, 500, "segments", cursor, 1, ""));
            RecipeHistory.record(db, Collections.emptyList(), 111, 1);
            assertThrows(IllegalArgumentException.class, () -> read(db, past + 103, 0, 500, "runs", cursor, 1, ""));
            assertTrue(read(db, past + 103, 0, 500, "runs", "", 1, "").get("hasEvictions").getAsBoolean());
        }
    }

    @Test
    void physicalRemovalInvalidatesAnOverlappingCursorEvenWhenTheLatestMachineSurvives() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("removal.db"), 0)) {
            RecipeHistory.record(db, Arrays.asList(commit(other, 1, 10, 1), commit(machine, 2, 30, 1),
                commit(machine, 3, 40, 1)), 50, 1L << 30);
            db.recordSnapshot(new MachineSnapshot(other, world, 0, 2, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.REMOVED, MachineSnapshot.Activity.NOT_APPLICABLE, true, true,
                MachineSnapshot.EnergyKind.EU, 20, 1, 1, 0, 0, null, null));
            db.recordSnapshot(new MachineSnapshot(machine, world, 0, 1, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 40, 3, 3, 1, 10, 16L, 1, 3, template));
            long now = SnapshotHistory.DAY + 20;
            String all = read(db, now, 0, 50, "runs", "", 2, "").get("nextCursor").getAsString();
            String recent = read(db, now, 25, 50, "runs", "", 1, "").get("nextCursor").getAsString();
            db.maintenance(now, 30, 180, 1L << 30);
            assertThrows(IllegalArgumentException.class, () -> read(db, now, 0, 50, "runs", all, 2, ""));
            assertEquals(30, first(read(db, now, 25, 50, "runs", recent, 1, "")).get("startedAt").getAsLong());
        }
    }

    @Test
    void expiredObservationInvalidatesCursorEvenBeforeTheRecipeRetentionCutoff() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("observation.db"), 0)) {
            db.recordSnapshot(new MachineSnapshot(other, world, 0, 2, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 10, 1, 1, 1, 10, 16L, template));
            db.recordSnapshot(new MachineSnapshot(machine, world, 0, 1, 2, 3, 4, "机器", "type",
                MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.RUNNING, true, true,
                MachineSnapshot.EnergyKind.EU, 30, 2, 2, 1, 10, 16L, template));
            long now = 30 * SnapshotHistory.DAY + 20;
            String cursor = read(db, now, 0, 50, "runs", "", 1, "").get("nextCursor").getAsString();
            db.maintenance(now, 30, 180, 1L << 30);
            assertThrows(IllegalArgumentException.class, () -> read(db, now, 0, 50, "runs", cursor, 1, ""));
            assertEquals(1, read(db, now, 0, 50, "runs", "", 10, "").getAsJsonArray("items").size());
        }
    }

    @Test
    void segmentCursorIgnoresAppendsToExistingAndNewBlocks() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("growing.db"), 0)) {
            RecipeHistory.record(db, Arrays.asList(commit(machine, 1, 100, 1), commit(other, 2, 110, 1)), 120, 1L << 30);
            long end = RecipeWriter.WINDOW + 200;
            JsonObject first = read(db, end, 0, end, "segments", "", 1, "");
            String cursor = first.get("nextCursor").getAsString();
            RecipeHistory.record(db, Arrays.asList(commit(machine, 3, 140, 1), commit(machine, 4, end - 1, 1)), end,
                1L << 30);
            JsonObject page = read(db, end, 0, end, "segments", cursor, 1, "");
            assertFalse(page.has("nextCursor"));
            assertEquals(1, first(page).get("count").getAsInt());
            assertEquals(100, first(page).get("lastAt").getAsLong());
            assertEquals(3, first(read(db, end, 0, end, "segments", "", 1, "")).get("count").getAsInt());
        }
    }

    @Test
    void corruptBlockDoesNotHideOtherSubmissions() throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("corrupt.db"), 0)) {
            RecipeHistory.record(db, Arrays.asList(commit(machine, 1, 100, 1), commit(other, 2, 110, 1)), 120, 1L << 30);
            db.execute(sql -> {
                try (Statement statement = sql.createStatement()) {
                    statement.executeUpdate("UPDATE recipe_blocks SET payload=x'010203' WHERE first_at=110");
                }
                return null;
            });
            for (String view : new String[] {"runs", "segments"}) {
                JsonObject result = read(db, 120, 0, 120, view, "", 10, "");
                assertTrue(result.get("hasGaps").getAsBoolean());
                assertFalse(result.get("hasCaptureGaps").getAsBoolean());
                assertEquals(1, result.get("corruptBlocks").getAsInt());
                assertEquals(1, result.getAsJsonArray("items").size());
                assertEquals(100, first(result).get("startedAt").getAsInt());
            }
        }
    }
}
