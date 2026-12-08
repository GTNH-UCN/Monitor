package dev.ruikoto.gtnhmonitor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;

class DashboardHttpTest {

    @TempDir
    Path directory;

    @Test
    void enforcesSameOriginSessionsAndIndependentAdminAuthorization() throws Exception {
        DashboardAuth auth = DashboardAuth.open(directory.resolve("auth.json"));
        UUID machineId = UUID.randomUUID();
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("machineId", machineId.toString());
        snapshot.addProperty("name", "蒸汽研磨机");
        snapshot.addProperty("activity", "RUNNING");
        snapshot.addProperty("availability", "LOADED");
        List<JsonObject> snapshots = Collections.singletonList(snapshot);
        try (MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, auth, () -> snapshots)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            assertEquals(401, call(root, "GET", "/machines", null, null, null).status);
            assertEquals(403, call(root, "POST", "/auth/challenges", "https://invalid.example", null, null).status);
            Result started = call(root, "POST", "/auth/challenges", root, null, null);
            assertEquals(201, started.status);
            assertTrue(started.cookie.contains("HttpOnly"));
            assertTrue(started.cookie.contains("SameSite=Strict"));
            String browser = started.cookie.split(";", 2)[0];
            String code = started.json.get("code").getAsString();
            UUID player = UUID.randomUUID();
            assertTrue(auth.confirm(code, player, "Alisa"));
            assertEquals(410, call(root, "POST", "/auth/challenges/complete", root, null, null).status);
            Result completed = call(root, "POST", "/auth/challenges/complete", root, browser, null);
            String session = completed.cookie.split(";", 2)[0];
            assertEquals(200, completed.status);
            assertEquals(410, call(root, "POST", "/auth/challenges/complete", root, browser, null).status);
            String csrf = call(root, "GET", "/auth/me", null, session, null).json.get("csrfToken").getAsString();
            Result machines = call(root, "GET", "/machines?limit=1", null, session, null);
            assertEquals("蒸汽研磨机", machines.json.getAsJsonArray("items").get(0).getAsJsonObject().get("name").getAsString());
            assertEquals(403, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertTrue(auth.setAdmin(player, true));
            assertEquals(200, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertTrue(auth.setAdmin(player, false));
            assertEquals(403, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertEquals(403, call(root, "POST", "/auth/logout", root, session, null).status);
            assertEquals(204, call(root, "POST", "/auth/logout", root, session, csrf).status);
            assertEquals(401, call(root, "GET", "/machines", null, session, null).status);
        }
    }

    private static Result call(String origin, String method, String path, String from, String cookie, String csrf)
        throws IOException {
        URI endpoint = URI.create(origin);
        try (Socket socket = new Socket(endpoint.getHost(), endpoint.getPort())) {
            socket.setSoTimeout(3000);
            StringBuilder request = new StringBuilder(method).append(" /api/v1").append(path)
                .append(" HTTP/1.0\r\nHost: ").append(endpoint.getAuthority()).append("\r\n");
            if (from != null) request.append("Origin: ").append(from).append("\r\n");
            if (cookie != null) request.append("Cookie: ").append(cookie).append("\r\n");
            if (csrf != null) request.append("X-CSRF-Token: ").append(csrf).append("\r\n");
            request.append("Content-Length: 0\r\nConnection: close\r\n\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            BufferedReader lines = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            int status = Integer.parseInt(lines.readLine().split(" ")[1]);
            String resultCookie = null;
            String line;
            while ((line = lines.readLine()) != null && !line.isEmpty()) {
                if (!line.regionMatches(true, 0, "Set-Cookie: ", 0, 12)) continue;
                String header = line.substring(12);
                if (header.startsWith("gtmon_session=") || header.startsWith("gtmon_challenge=")
                    && !header.startsWith("gtmon_challenge=;")) resultCookie = header;
            }
            JsonObject body = new JsonObject();
            StringBuilder json = new StringBuilder();
            while ((line = lines.readLine()) != null) json.append(line);
            if (json.length() > 0) {
                com.google.gson.JsonElement parsed = JsonParser.parseString(json.toString());
                if (parsed.isJsonObject()) body = parsed.getAsJsonObject();
            }
            return new Result(status, body, resultCookie);
        }
    }

    private static final class Result {
        final int status;
        final JsonObject json;
        final String cookie;

        Result(int status, JsonObject json, String cookie) {
            this.status = status;
            this.json = json;
            this.cookie = cookie;
        }
    }
}
