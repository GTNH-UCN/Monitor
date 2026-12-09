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
import java.time.Clock;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.auth.AuthDatabaseFixture;

class DashboardHttpTest {

    @TempDir
    Path directory;

    @Test
    void enforcesSameOriginSessionsAndIndependentAdminAuthorization() throws Exception {
        UUID machineId = UUID.randomUUID();
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("machineId", machineId.toString());
        snapshot.addProperty("name", "蒸汽研磨机");
        snapshot.addProperty("activity", "RUNNING");
        snapshot.addProperty("availability", "LOADED");
        List<JsonObject> snapshots = Collections.singletonList(snapshot);
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, () -> snapshots)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            String credentials = "{\"username\":\"Alisa\",\"password\":\"website-password\"}";
            assertEquals(200, call(root, "GET", "/machines", null, null, null).status);
            assertEquals(401, call(root, "GET", "/auth/me", null, null, null).status);
            assertEquals(401, call(root, "GET", "/audit", null, null, null).status);
            assertEquals(401, call(root, "POST", "/faults/1/ack", root, null, null).status);
            String teleport = "/machines/" + machineId + "/teleport";
            assertEquals(401, call(root, "POST", teleport, root, null, null).status);
            assertEquals(403, call(root, "POST", "/auth/register", "https://invalid.example", null, null, credentials).status);
            Result started = call(root, "POST", "/auth/register", root, null, null, credentials);
            assertEquals(204, started.status);
            assertTrue(started.cookie.contains("HttpOnly"));
            assertTrue(started.cookie.contains("SameSite=Strict"));
            String session = started.cookie.split(";", 2)[0];
            Result me = call(root, "GET", "/auth/me", null, session, null);
            assertEquals("Alisa", me.json.get("username").getAsString());
            String csrf = me.json.get("csrfToken").getAsString();
            assertEquals("untrusted_origin", call(root, "POST", teleport, "https://invalid.example", session, csrf)
                .json.get("code").getAsString());
            assertEquals("csrf_failed", call(root, "POST", teleport, root, session, null)
                .json.get("code").getAsString());
            assertEquals(403, call(root, "GET", "/admin/sessions", null, session, null).status);
            Result challenge = call(root, "POST", "/me/minecraft/challenges", root, session, csrf);
            assertEquals(201, challenge.status);
            UUID player = UUID.randomUUID();
            assertTrue(fixture.auth.confirm(challenge.json.get("code").getAsString(), player, "Player"));
            assertEquals("bound", call(root, "POST", "/me/minecraft/challenges/complete", root, session, csrf)
                .json.get("status").getAsString());
            assertEquals("module_unavailable", call(root, "POST", teleport, root, session, csrf)
                .json.get("code").getAsString());
            Result machines = call(root, "GET", "/machines?limit=1", null, session, null);
            assertEquals("蒸汽研磨机", machines.json.getAsJsonArray("items").get(0).getAsJsonObject().get("name").getAsString());
            assertEquals(403, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertTrue(fixture.<Boolean>write(db -> fixture.auth.setAdmin(db, player, true)));
            assertEquals(200, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertTrue(fixture.<Boolean>write(db -> fixture.auth.setAdmin(db, player, false)));
            assertEquals(403, call(root, "GET", "/admin/sessions", null, session, null).status);
            assertEquals(403, call(root, "POST", "/auth/logout", root, session, null).status);
            assertEquals(204, call(root, "POST", "/auth/logout", root, session, csrf).status);
            assertEquals(200, call(root, "GET", "/machines", null, session, null).status);
            assertEquals(401, call(root, "GET", "/auth/me", null, session, null).status);
        }
    }

    private static Result call(String origin, String method, String path, String from, String cookie, String csrf)
        throws IOException {
        return call(origin, method, path, from, cookie, csrf, "");
    }

    private static Result call(String origin, String method, String path, String from, String cookie, String csrf,
        String payload) throws IOException {
        URI endpoint = URI.create(origin);
        try (Socket socket = new Socket(endpoint.getHost(), endpoint.getPort())) {
            socket.setSoTimeout(3000);
            StringBuilder request = new StringBuilder(method).append(" /api/v1").append(path)
                .append(" HTTP/1.0\r\nHost: ").append(endpoint.getAuthority()).append("\r\n");
            if (from != null) request.append("Origin: ").append(from).append("\r\n");
            if (cookie != null) request.append("Cookie: ").append(cookie).append("\r\n");
            if (csrf != null) request.append("X-CSRF-Token: ").append(csrf).append("\r\n");
            if (!payload.isEmpty()) request.append("Content-Type: application/json\r\n");
            request.append("Content-Length: ").append(payload.getBytes(StandardCharsets.UTF_8).length)
                .append("\r\nConnection: close\r\n\r\n").append(payload);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
            BufferedReader lines = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            int status = Integer.parseInt(lines.readLine().split(" ")[1]);
            String resultCookie = null;
            String line;
            while ((line = lines.readLine()) != null && !line.isEmpty()) {
                if (!line.regionMatches(true, 0, "Set-Cookie: ", 0, 12)) continue;
                String header = line.substring(12);
                if (header.startsWith("gtmon_session=")) resultCookie = header;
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
