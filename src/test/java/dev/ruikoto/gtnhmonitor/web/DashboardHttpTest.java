package dev.ruikoto.gtnhmonitor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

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

    @Test
    void fleetSharesPublicPagesAndPinsCatalogAndStateAcrossPolls() throws Exception {
        List<JsonObject> rows = new ArrayList<>();
        for (int i = 1000; i >= 0; i--) {
            JsonObject machine = new JsonObject();
            machine.addProperty("machineId", new UUID(0, i).toString());
            machine.addProperty("name", "研磨机 " + i);
            machine.addProperty("availability", "LOADED");
            machine.addProperty("activity", "RUNNING");
            machine.addProperty("observedAt", 1);
            machine.addProperty("consumptionPerTick", "9223372036854775808");
            rows.add(machine);
        }
        AtomicReference<List<JsonObject>> current = new AtomicReference<>(rows);
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, current::get)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            RawResult response = rawCall(root, "GET", "/api/v1/fleet", Collections.singletonMap("Accept-Encoding", "gzip"));
            assertEquals("gzip", response.headers.get("content-encoding"));
            JsonObject first = JsonParser.parseString(gunzip(response.body)).getAsJsonObject();
            assertEquals(1000, first.getAsJsonArray("states").size());
            assertEquals(1001, first.getAsJsonObject("overview").get("running").getAsInt());
            assertEquals("研磨机 0", first.getAsJsonArray("catalog").get(0).getAsJsonObject().get("name").getAsString());
            assertEquals(304, rawCall(root, "GET", "/api/v1/fleet",
                Collections.singletonMap("If-None-Match", response.headers.get("etag"))).status);
            String compact = "/fleet?catalog=" + first.get("catalogVersion").getAsString();
            String cursor = first.get("nextCursor").getAsString();
            List<JsonObject> refreshed = new ArrayList<>(rows);
            refreshed.set(0, rows.get(0).deepCopy());
            refreshed.get(0).addProperty("observedAt", 2);
            current.set(refreshed);
            JsonObject next = call(root, "GET", compact, null, null, null).json;
            assertNull(next.get("catalog"));
            JsonObject last = call(root, "GET", compact + "&cursor=" + cursor, null, null, null).json;
            JsonObject pinned = last.getAsJsonArray("states").get(0).getAsJsonObject();
            assertEquals(1, pinned.get("observedAt").getAsLong());
            assertEquals("9223372036854775808", pinned.get("consumptionPerTick").getAsString());
            assertNull(pinned.get("machineId"));
            assertEquals(first.get("snapshotVersion"), last.get("snapshotVersion"));
            String tail = compact + "&cursor=" + next.get("nextCursor").getAsString();
            assertEquals(2, call(root, "GET", tail, null, null, null).json.getAsJsonArray("states")
                .get(0).getAsJsonObject().get("observedAt").getAsLong());
            List<JsonObject> renamed = new ArrayList<>(refreshed);
            renamed.set(0, refreshed.get(0).deepCopy());
            renamed.get(0).addProperty("alias", "新名称");
            current.set(renamed);
            assertEquals(409, call(root, "GET", tail, null, null, null).status);
            assertNotNull(call(root, "GET", compact, null, null, null).json.get("catalog"));
            assertEquals(400, call(root, "GET", "/fleet?cursor=bad", null, null, null).status);
        }
    }

    @Test
    void fullFleetCanFinishOldSnapshotWhenTheRawPageCacheIsTooSmall() throws Exception {
        FleetPages pages = new FleetPages();
        JsonObject row = new JsonObject();
        row.addProperty("availability", "LOADED");
        row.addProperty("activity", "RUNNING");
        row.addProperty("recipeSummary", String.join("", Collections.nCopies(50, "研磨机")));
        row.addProperty("observedAt", 1);
        List<JsonObject> old = Collections.nCopies(32_768, row);
        pages.advance(Collections.emptyList(), old);
        JsonObject overview = new JsonObject();
        overview.addProperty("running", old.size());
        SharedJson first = (SharedJson) pages.page(Collections.emptyMap(), old, overview).body;
        JsonObject page = JsonParser.parseString(new String(first.raw, StandardCharsets.UTF_8)).getAsJsonObject();
        String version = page.get("snapshotVersion").getAsString();
        JsonObject updated = row.deepCopy();
        updated.addProperty("observedAt", 2);
        List<JsonObject> latest = Collections.nCopies(old.size(), updated);
        pages.advance(old, latest);
        pages.page(Collections.emptyMap(), latest, overview);
        int received = page.getAsJsonArray("states").size();
        while (page.has("nextCursor")) {
            String cursor = page.get("nextCursor").getAsString();
            DashboardBackend.Response response = pages.page(Collections.singletonMap("cursor", cursor), latest, overview);
            assertEquals(200, response.status);
            SharedJson body = (SharedJson) response.body;
            page = JsonParser.parseString(new String(body.raw, StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(received, page.get("offset").getAsInt());
            assertEquals(version, page.get("snapshotVersion").getAsString());
            assertEquals(1, page.getAsJsonArray("states").get(0).getAsJsonObject().get("observedAt").getAsLong());
            received += page.getAsJsonArray("states").size();
        }
        assertEquals(old.size(), received);
    }

    @Test
    void compressesLargeApiResponsesSupportsWeakEtag304AndExpandedPageLimit() throws Exception {
        List<JsonObject> snapshots = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            JsonObject snapshot = new JsonObject();
            snapshot.addProperty("machineId", new UUID(0L, i + 1L).toString());
            snapshot.addProperty("name", "高压蒸汽大型研磨机 #" + i);
            snapshot.addProperty("activity", "RUNNING");
            snapshot.addProperty("availability", "LOADED");
            snapshot.addProperty("dimension", 0);
            snapshot.addProperty("x", i * 2);
            snapshot.addProperty("y", 64);
            snapshot.addProperty("z", 0);
            snapshots.add(snapshot);
        }
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, () -> snapshots)) {
            String root = "http://127.0.0.1:" + web.address().getPort();

            // 1. 支持 limit=500，拒绝 limit=1001；兼容 x-gzip 与 Vary: Accept-Encoding, Cookie
            RawResult gzipped = rawCall(root, "GET", "/api/v1/machines?limit=500&sort=id",
                Collections.singletonMap("Accept-Encoding", "x-gzip, deflate"));
            assertEquals(200, gzipped.status);
            assertEquals("gzip", gzipped.headers.get("content-encoding"));
            assertEquals("Accept-Encoding, Cookie", gzipped.headers.get("vary"));
            assertEquals("private, no-cache", gzipped.headers.get("cache-control"));
            String etag = gzipped.headers.get("etag");
            assertNotNull(etag);
            assertTrue(etag.startsWith("W/\""), etag);
            JsonObject body = JsonParser.parseString(gunzip(gzipped.body)).getAsJsonObject();
            assertEquals(40, body.getAsJsonArray("items").size());

            // 2. Accept-Encoding: gzip;q=0 时不压缩
            RawResult plain = rawCall(root, "GET", "/api/v1/machines?limit=500&sort=id",
                Collections.singletonMap("Accept-Encoding", "gzip;q=0, identity"));
            assertEquals(200, plain.status);
            assertNull(plain.headers.get("content-encoding"));
            assertEquals(etag, plain.headers.get("etag"));

            // 3. If-None-Match 命中时返回 304 且空响应体
            RawResult notModified = rawCall(root, "GET", "/api/v1/machines?limit=500&sort=id",
                Collections.singletonMap("If-None-Match", etag));
            assertEquals(304, notModified.status);
            assertEquals(0, notModified.body.length);

            // 4. limit 超过 1000 返回 400
            RawResult overLimit = rawCall(root, "GET", "/api/v1/machines?limit=1001", Collections.emptyMap());
            assertEquals(400, overLimit.status);

            // 5. 未登录访问 /api/v1/me/location 返回 401 且不缓存；已登录 /auth/me 也保持 no-store 无 ETag
            RawResult locUnauth = rawCall(root, "GET", "/api/v1/me/location", Collections.emptyMap());
            assertEquals(401, locUnauth.status);
            assertEquals("no-store", locUnauth.headers.get("cache-control"));
            Result reg = call(root, "POST", "/auth/register", root, null, null,
                "{\"username\":\"SecCheck\",\"password\":\"website-password\"}");
            assertEquals(204, reg.status);
            String session = reg.cookie.split(";", 2)[0];
            RawResult authMe = rawCall(root, "GET", "/api/v1/auth/me",
                Collections.singletonMap("Cookie", session));
            assertEquals(200, authMe.status);
            assertEquals("no-store", authMe.headers.get("cache-control"));
            assertNull(authMe.headers.get("etag"));
        }
    }

    @Test
    void machinePaginationResumesWhenTheCursorNoLongerMatchesTheFilter() throws Exception {
        UUID first = new UUID(0L, 1L);
        UUID second = new UUID(0L, 2L);
        JsonObject alpha = machine(first, "Alpha", "RUNNING");
        JsonObject beta = machine(second, "Beta", "RUNNING");
        AtomicReference<List<JsonObject>> snapshots = new AtomicReference<>(java.util.Arrays.asList(alpha, beta));
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, snapshots::get)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            String path = "/machines?limit=1&sort=name&activity=running";
            Result page = call(root, "GET", path, null, null, null);
            assertEquals(first.toString(), page.json.get("nextCursor").getAsString());
            snapshots.set(java.util.Arrays.asList(machine(first, "Alpha", "IDLE"), beta));
            Result next = call(root, "GET", path + "&after=" + first, null, null, null);
            assertEquals(second.toString(), next.json.getAsJsonArray("items").get(0).getAsJsonObject()
                .get("machineId").getAsString());
            snapshots.set(Collections.singletonList(beta));
            assertEquals(400, call(root, "GET", path + "&after=" + first, null, null, null).status);
            Result idSort = call(root, "GET", "/machines?sort=id&after=" + first, null, null, null);
            assertEquals(1, idSort.json.getAsJsonArray("items").size());
        }
    }

    @Test
    void overviewCountsUnloadedSeparatelyFromUnknownAndRemovedMachines() throws Exception {
        List<JsonObject> snapshots = new ArrayList<>();
        for (String availability : new String[] {"LOADED", "UNLOADED", "UNKNOWN", "REMOVED"}) {
            JsonObject snapshot = machine(UUID.randomUUID(), availability, "RUNNING");
            snapshot.addProperty("availability", availability);
            snapshots.add(snapshot);
        }
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, () -> snapshots)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            Result overview = call(root, "GET", "/overview", null, null, null);
            assertEquals(200, overview.status);
            assertEquals(3, overview.json.get("discovered").getAsInt());
            assertEquals(1, overview.json.get("loaded").getAsInt());
            assertEquals(1, overview.json.get("unloaded").getAsInt());
            assertEquals(1, overview.json.get("running").getAsInt());
        }
    }

    private static JsonObject machine(UUID id, String name, String activity) {
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("machineId", id.toString());
        snapshot.addProperty("name", name);
        snapshot.addProperty("activity", activity);
        return snapshot;
    }

    @Test
    void servesStaticAssetsWithPrecompressedGzipAndEtag304() throws Exception {
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, Clock.systemUTC());
            MonitorHttpServer web = MonitorHttpServer.start("127.0.0.1", 0, fixture.auth, Collections::emptyList)) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            RawResult index = rawCall(root, "GET", "/", Collections.singletonMap("Accept-Encoding", "gzip"));
            assertEquals(200, index.status);
            assertEquals("Accept-Encoding", index.headers.get("vary"));
            String etag = index.headers.get("etag");
            assertNotNull(etag);
            RawResult cached = rawCall(root, "GET", "/", Collections.singletonMap("If-None-Match", etag));
            assertEquals(304, cached.status);
            assertEquals(0, cached.body.length);
            assertEquals(404, rawCall(root, "GET", "/assets/..", Collections.emptyMap()).status);
            assertEquals(404, rawCall(root, "GET", "/icons/..", Collections.emptyMap()).status);

            RawResult manifest = rawCall(root, "GET", "/manifest.webmanifest", Collections.singletonMap("Accept-Encoding", "gzip"));
            assertEquals(200, manifest.status);
            assertEquals("application/manifest+json; charset=utf-8", manifest.headers.get("content-type"));
            assertEquals("no-cache", manifest.headers.get("cache-control"));

            RawResult sw = rawCall(root, "GET", "/sw.js", Collections.singletonMap("Accept-Encoding", "gzip"));
            assertEquals(200, sw.status);
            assertEquals("application/javascript; charset=utf-8", sw.headers.get("content-type"));
            assertEquals("no-cache", sw.headers.get("cache-control"));

            RawResult favicon = rawCall(root, "GET", "/favicon.svg", Collections.emptyMap());
            assertEquals(200, favicon.status);
            assertEquals("image/svg+xml", favicon.headers.get("content-type"));
            assertEquals("public, max-age=86400", favicon.headers.get("cache-control"));

            for (String iconPath : new String[] {
                "/apple-touch-icon.png", "/icons/icon-192.png", "/icons/icon-512.png", "/icons/icon-maskable-512.png"
            }) {
                RawResult icon = rawCall(root, "GET", iconPath, Collections.emptyMap());
                assertEquals(200, icon.status, iconPath);
                assertEquals("image/png", icon.headers.get("content-type"), iconPath);
                assertEquals("public, max-age=86400", icon.headers.get("cache-control"), iconPath);
                assertTrue(icon.body.length > 0, iconPath);
            }
        }
    }

    private static RawResult rawCall(String origin, String method, String rawPath, Map<String, String> extraHeaders)
        throws IOException {
        URI endpoint = URI.create(origin);
        try (Socket socket = new Socket(endpoint.getHost(), endpoint.getPort())) {
            socket.setSoTimeout(3000);
            StringBuilder request = new StringBuilder(method).append(' ').append(rawPath)
                .append(" HTTP/1.0\r\nHost: ").append(endpoint.getAuthority()).append("\r\n");
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                request.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
            request.append("Connection: close\r\n\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String statusLine = readLine(in);
            int status = Integer.parseInt(statusLine.split(" ")[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return new RawResult(status, headers, out.toByteArray());
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        return b == -1 && buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = gzip.read(buffer)) != -1) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static final class RawResult {
        final int status;
        final Map<String, String> headers;
        final byte[] body;

        RawResult(int status, Map<String, String> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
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
