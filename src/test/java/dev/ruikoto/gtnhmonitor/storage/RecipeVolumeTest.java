package dev.ruikoto.gtnhmonitor.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

/** 测量含索引的 SQLite 有效页，逐条校验还原值。切换负载单列，避免用稳定产线外推。 */
class RecipeVolumeTest {

    @TempDir Path base;

    @Test
    void repeated() throws Exception {
        measure(1_000_000, false);
    }

    @Test
    void alternating() throws Exception {
        measure(20_000, true);
    }

    private void measure(int total, boolean alternating) throws Exception {
        long start = 1_797_245_376_000L;
        UUID world = UUID.randomUUID();
        UUID[] machines = new UUID[8];
        for (int i = 0; i < machines.length; i++) machines[i] = UUID.randomUUID();
        RecipeSnapshot[] recipes = new RecipeSnapshot[2];
        for (int i = 0; i < recipes.length; i++) {
            recipes[i] = new RecipeSnapshot(String.format("%064x", i + 1), Collections.emptyList(),
                Collections.singletonList(new RecipeSnapshot.Resource("item", "gt:item", i, null, "产物" + i,
                    "1", "item", 10000)), 20, 32);
        }
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("volume.db"), start)) {
            long begin = System.nanoTime();
            List<RecipeCommit> batch = new ArrayList<>(512);
            for (int i = 0; i < total; i++) {
                int frame = i / machines.length;
                long at = start + frame * 1000L + (frame % 3);
                batch.add(new RecipeCommit(machines[i % machines.length], world, i + 1, frame * 20, at,
                    recipes[alternating ? frame % 2 : 0], 4));
                if (batch.size() == 512 || i + 1 == total) {
                    RecipeHistory.record(db, batch, at, 1L << 30, 30);
                    batch.clear();
                }
            }
            long elapsed = (System.nanoTime() - begin) / 1000000;
            db.read(sql -> {
                try (Statement query = sql.createStatement();
                    ResultSet rows = query.executeQuery("SELECT (page_count-freelist_count)*page_size"
                        + " FROM pragma_page_count(),pragma_freelist_count(),pragma_page_size()")) {
                    assertTrue(rows.next());
                    long bytes = rows.getLong(1);
                    System.out.printf("volume commits=%d bytes=%d write_ms=%d%n", total, bytes, elapsed);
                    if (!alternating) assertTrue(bytes <= total * 8L);
                }
                return null;
            });
            long end = start + total * 1000L / machines.length;
            for (String mode : new String[] {"segments", "runs"}) {
                long read = System.nanoTime();
                var first = db.read(sql -> RecipeQuery.query(sql, world, null, end, start, end, 40, "", "产物",
                    null, db.runId(), Collections.emptyMap(), mode, "", "", 30));
                if (mode.equals("segments") && !alternating) {
                    assertEquals(machines.length, first.getAsJsonArray("items").size());
                    for (var item : first.getAsJsonArray("items")) {
                        assertEquals(total / machines.length, item.getAsJsonObject().get("count").getAsInt());
                    }
                } else {
                    assertEquals(40, first.getAsJsonArray("items").size());
                    String cursor = first.get("nextCursor").getAsString();
                    var more = db.read(sql -> RecipeQuery.query(sql, world, null, end, start, end, 40, cursor, "产物",
                        null, db.runId(), Collections.emptyMap(), mode, "", "", 30));
                    assertEquals(40, more.getAsJsonArray("items").size());
                }
                System.out.printf("volume commits=%d mode=%s search_and_page_ms=%d%n", total, mode,
                    (System.nanoTime() - read) / 1000000);
            }
            db.execute(sql -> {
                int[] counts = new int[machines.length];
                try (Statement query = sql.createStatement();
                    ResultSet rows = query.executeQuery("SELECT b.entries,b.payload,m.machine_id,t.recipe_id,b.parallel"
                        + " FROM recipe_blocks b JOIN recipe_machines m ON b.machine_key=m.id"
                        + " JOIN recipe_templates t ON b.template_key=t.id ORDER BY b.first_sequence")) {
                    while (rows.next()) {
                        UUID machine = UUID.fromString(rows.getString(3));
                        String recipe = rows.getString(4);
                        assertEquals(4, rows.getInt(5));
                        for (RecipeCodec.Point point : RecipeCodec.decode(rows.getBytes(2), rows.getInt(1))) {
                            int index = (int) ((point.sequence - 1) % machines.length);
                            int frame = counts[index]++;
                            assertEquals(machines[index], machine);
                            assertEquals(frame * machines.length + index + 1, point.sequence);
                            assertEquals(frame * 20, point.tick);
                            assertEquals(start + frame * 1000L + frame % 3, point.at);
                            assertEquals(recipes[alternating ? frame % 2 : 0].recipeId, recipe);
                        }
                    }
                }
                for (int count : counts) assertEquals(total / machines.length, count);
                return null;
            });
        }
    }
}
