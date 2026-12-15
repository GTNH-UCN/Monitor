package dev.ruikoto.gtnhmonitor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MonitorConfigTest {

    @TempDir
    Path base;

    @Test
    void defaultsAndUtf8RelativePathAreOutsideTheServer() throws IOException {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        assertEquals(base.resolve("server-monitor-data/monitor.db"), MonitorConfig.load(config, server).databasePath);
        Files.write(config, ("{\"web\":{\"enabled\":false,\"port\":18181},"
            + "\"storage\":{\"dataDirectory\":\"../监控数据\"}}").getBytes(StandardCharsets.UTF_8));
        MonitorConfig loaded = MonitorConfig.load(config, server);
        assertFalse(loaded.webEnabled);
        assertEquals(512, loaded.databaseMiB);
        assertEquals(1024, loaded.recipeBudgetMiB);
        assertEquals(30, loaded.recipeRetentionDays);
        MonitorConfig updated = loaded.withSetting(config, server, "history.recipeBudgetMiB",
            new com.google.gson.JsonPrimitive(2048));
        assertEquals(2048, updated.settingsView().getAsJsonObject("history").get("recipeBudgetMiB").getAsInt());
        assertEquals(18181, loaded.webPort);
        assertEquals(base.resolve("监控数据/monitor.db"), loaded.databasePath);
    }

    @Test
    void rejectsUnsafePathsAndInvalidInput() throws IOException {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.createSymbolicLink(base.resolve("alias"), server);
        String[] invalid = {
            "{\"history\":{\"recipeRetentionDays\":0}}",
            "{\"history\":{\"recipeBudgetMiB\":8193}}",
            "{\"storage\":{\"dataDirectory\":\"../alias/world\"}}",
            "{\"web\":{\"bindAddress\":\"0.0.0.0\"}}",
            "{\"web\":{\"port\":18080.5}}",
            "{\"qq\":{\"aggregateWindowSeconds\":90,\"queueMaxAgeMinutes\":1}}",
            "{\"web\":{\"publicBaseUrl\":\"https://monitor.example:0\"}}",
            "{\"web\":{\"enabled\":\"true\"}}",
            "{\"web\":{\"porrt\":18080}}",
            "{\"web\":{\"port\":18080,}}" };
        for (String json : invalid) {
            Files.write(config, json.getBytes(StandardCharsets.UTF_8));
            assertThrows(IOException.class, () -> MonitorConfig.load(config, server), json);
        }
    }

    @Test
    void normalizesTheBrowserHttpsOriginWithoutTheDefaultPort() throws IOException {
        Path server = Files.createDirectory(base.resolve("server"));
        Path config = server.resolve("gtnhmonitor.json");
        Files.write(config, "{\"web\":{\"publicBaseUrl\":\"https://MONITOR.example:443/\"}}"
            .getBytes(StandardCharsets.UTF_8));
        assertEquals("https://monitor.example", MonitorConfig.load(config, server).publicOrigin.toString());
    }
}
