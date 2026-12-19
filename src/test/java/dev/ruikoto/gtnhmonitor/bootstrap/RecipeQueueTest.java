package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.storage.RecipeQuery;

class RecipeQueueTest {

    @TempDir Path base;

    @Test
    void failedRecipeConversionsPreserveTheEarliestGapWithoutBreakingStateHistory() throws Exception {
        Path server = Files.createDirectory(base.resolve("recipe-conversion"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(UUID.randomUUID());
            MonitorRuntime.await(runtime.reload());
            runtime.recipeGap(now - 500);
            runtime.recipeGap(now - 1000);
            MonitorRuntime.await(runtime.submit(() -> {
                runtime.tickStorage(now);
                return null;
            }));
            assertEquals(2, runtime.droppedRecipes());
            assertEquals(0, runtime.droppedFaults());
            runtime.read(sql -> {
                try (var query = sql.createStatement(); var rows = query.executeQuery(
                    "SELECT min(from_at),max(to_at),(SELECT count(*) FROM data_gaps) FROM recipe_gaps")) {
                    assertTrue(rows.next());
                    assertEquals(now - 1000, rows.getLong(1));
                    assertEquals(now, rows.getLong(2));
                    assertEquals(0, rows.getLong(3));
                }
                return null;
            });
        }
    }

    @Test
    void overflowMarksGapAndShutdownDrainsSubmittedRunsBeforeRestart() throws Exception {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        long now = System.currentTimeMillis();
        RecipeSnapshot recipe = new RecipeSnapshot("test", Collections.emptyList(), Collections.emptyList(), 20, 16);
        try (MonitorRuntime runtime = new MonitorRuntime(config, server)) {
            runtime.setWorldId(world);
            MonitorRuntime.await(runtime.reload());
            for (int i = 1; i <= 8200; i++) {
                runtime.recipeCommitted(new RecipeCommit(machine, world, i, i, now, recipe, 3));
            }
            assertEquals(8, runtime.droppedRecipes());
        }
        try (MonitorRuntime next = new MonitorRuntime(config, server)) {
            next.setWorldId(world);
            MonitorRuntime.await(next.reload());
            int count = next.read(sql -> {
                try (var query = sql.createStatement(); var rows = query.executeQuery(
                    "SELECT coalesce(sum(entries),0)+(SELECT count(*) FROM recipe_runs) FROM recipe_blocks")) {
                    assertTrue(rows.next());
                    return rows.getInt(1);
                }
            });
            assertEquals(8192, count);
            JsonObject result = next.read(sql -> RecipeQuery.query(sql, world, machine, now, now - 1, now + 1, 1,
                "", "", null, next.databaseRunId(), next.live(), "runs", "", "", 30));
            assertTrue(result.get("hasGaps").getAsBoolean());
            assertFalse(result.getAsJsonArray("items").get(0).getAsJsonObject().get("running").getAsBoolean());
        }
    }
}
