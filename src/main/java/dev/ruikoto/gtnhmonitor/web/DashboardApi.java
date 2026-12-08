package dev.ruikoto.gtnhmonitor.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.web.DashboardBackend.Response;

/** 所有业务路由在这里先验证访问来源、会话和角色。 */
final class DashboardApi {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor HTTP");
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final String API = "/api/v1";
    private static final String CHALLENGE_COOKIE = "gtmon_challenge";
    private static final String SESSION_COOKIE = "gtmon_session";
    private static final int BODY_LIMIT = 16 * 1024;
    private final DashboardAuth auth;
    private final DashboardBackend backend;
    private final MachineQueries machines;
    private final Map<String, RateWindow> authLimits = new LinkedHashMap<>();

    DashboardApi(DashboardAuth auth, DashboardBackend backend) {
        this.auth = auth;
        this.backend = backend;
        this.machines = new MachineQueries(backend);
    }

    void handle(HttpExchange exchange) throws IOException {
        Response response;
        try {
            response = route(exchange);
        } catch (BadRequest ex) {
            response = error(400, "invalid_request", ex.getMessage());
        } catch (IOException ex) {
            LOG.warn("网页请求处理失败：{}", exchange.getRequestURI().getRawPath(), ex);
            response = error(503, "service_unavailable", "存储或请求暂时不可用");
        } catch (RuntimeException ex) {
            LOG.error("网页请求处理失败：{}", exchange.getRequestURI().getRawPath(), ex);
            response = error(500, "internal_error", "处理请求时发生错误");
        }
        try {
            Headers headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            if (response.body == null || response.status == 204) {
                exchange.sendResponseHeaders(response.status, -1);
            } else {
                byte[] payload = response.body instanceof byte[] && response.contentType.equals("image/png")
                    ? (byte[]) response.body : GSON.toJson(response.body).getBytes(StandardCharsets.UTF_8);
                headers.set("Content-Type", response.contentType);
                exchange.sendResponseHeaders(response.status, payload.length);
                exchange.getResponseBody().write(payload);
            }
        } finally {
            exchange.close();
        }
    }

    private Response route(HttpExchange exchange) throws IOException, BadRequest {
        String raw = exchange.getRequestURI().getRawPath();
        if (!raw.startsWith(API + "/") || raw.length() > 512 || !raw.matches("[A-Za-z0-9_./-]+")
            || raw.contains("..") || raw.contains("//")) {
            return error(404, "not_found", "接口不存在");
        }
        String path = raw.substring(API.length());
        String method = exchange.getRequestMethod();
        if (!method.matches("GET|POST|PATCH|PUT|DELETE")) return method(exchange, "GET, POST, PATCH, PUT, DELETE");

        URI publicOrigin = backend.publicOrigin();
        String host = single(exchange, "Host");
        String expectedOrigin = originForHost(host, publicOrigin);
        if (expectedOrigin == null) return error(403, "untrusted_host", "访问入口未配置");
        boolean writes = !method.equals("GET");
        if (writes && !validOrigin(single(exchange, "Origin"), expectedOrigin, host, publicOrigin)) {
            return error(403, "untrusted_origin", "请求来源校验失败");
        }
        boolean secure = expectedOrigin.startsWith("https://")
            || matchesPublicOrigin(single(exchange, "Origin"), publicOrigin);
        String authCookie = cookie(exchange, SESSION_COOKIE);
        if (path.equals("/auth/challenges") || path.equals("/auth/challenges/complete")) {
            if (!method.equals("POST")) return method(exchange, "POST");
            boolean newChallenge = path.equals("/auth/challenges");
            if (!allowAuth(exchange, newChallenge)) return error(429, "rate_limited", "请求过于频繁");
            return newChallenge ? createChallenge(exchange, secure) : claimChallenge(exchange, secure);
        }

        DashboardAuth.Principal player = auth.authenticate(authCookie);
        if (player == null) return error(401, "login_required", "请先使用游戏身份登录");
        if (writes && !auth.acceptsCsrf(player, single(exchange, "X-CSRF-Token"))) {
            return error(403, "csrf_failed", "请求凭据已失效，请刷新页面");
        }
        if (requiresAdmin(method, path) && !auth.isAdmin(player.playerId)) {
            return error(403, "admin_required", "需要独立监控管理员权限");
        }
        if (path.equals("/auth/me")) {
            if (!method.equals("GET")) return method(exchange, "GET");
            JsonObject model = new JsonObject();
            model.addProperty("uuid", player.playerId.toString());
            model.addProperty("name", player.playerName);
            model.addProperty("role", player.admin ? "admin" : "viewer");
            model.addProperty("csrfToken", player.csrfToken);
            return Response.ok(model);
        }
        if (path.equals("/auth/logout")) {
            if (!method.equals("POST")) return method(exchange, "POST");
            auth.revokeSession(player.sessionId);
            setCookie(exchange, SESSION_COOKIE, "", 0, secure);
            return new Response(204, null);
        }
        if (path.equals("/admin/sessions")) {
            if (!method.equals("GET")) return method(exchange, "GET");
            return Response.ok(auth.sessions());
        }
        if (path.startsWith("/admin/sessions/")) {
            if (!method.equals("DELETE")) return method(exchange, "DELETE");
            UUID session = uuid(path.substring("/admin/sessions/".length()));
            switch (auth.revokeSessionAs(player, session)) {
                case REVOKED: return new Response(204, null);
                case NO_SESSION: return error(401, "login_required", "会话已失效，请重新登录");
                case NOT_ADMIN: return error(403, "admin_required", "需要独立监控管理员权限");
                default: return error(404, "not_found", "会话不存在");
            }
        }
        if (!supportedPath(path)) return error(404, "not_found", "接口不存在");
        if (path.matches("/resources/[0-9a-f]{64}")) {
            if (!method.equals("GET")) return method(exchange, "GET");
            DisplayAssets assets = backend.assets();
            byte[] bytes = assets == null ? null : assets.icon(path.substring("/resources/".length()));
            return bytes == null ? error(404, "asset_not_found", "资源图标暂不可用") : Response.png(bytes);
        }

        Map<String, String> query = query(exchange);
        JsonObject body = writes ? body(exchange) : new JsonObject();
        Response custom = backend.handle(new DashboardBackend.Request(method, path, query, body, player));
        if (custom != null) return custom;
        if (method.equals("GET")) {
            if (path.equals("/overview")) return Response.ok(machines.overview());
            if (path.equals("/machines")) return Response.ok(machines.search(query));
            if (path.matches("/machines/[^/]+")) {
                JsonObject detail = machines.find(uuid(path.substring("/machines/".length())));
                return detail == null ? error(404, "not_found", "机器未发现") : Response.ok(detail);
            }
        }
        return error(503, "module_unavailable", "对应的监控模块尚未就绪");
    }

    private Response createChallenge(HttpExchange exchange, boolean secure) {
        DashboardAuth.ChallengeView view = auth.createChallenge(cookie(exchange, CHALLENGE_COOKIE));
        if (view == null) return error(429, "challenge_limit", "等待登录的人数已达上限");
        setCookie(exchange, CHALLENGE_COOKIE, view.browserToken, 300, secure);
        JsonObject result = new JsonObject();
        result.addProperty("code", view.code);
        result.addProperty("expiresAt", view.expiresAt);
        return new Response(201, result);
    }

    private Response claimChallenge(HttpExchange exchange, boolean secure) throws IOException {
        DashboardAuth.Claim claim = auth.claim(cookie(exchange, CHALLENGE_COOKIE));
        if (claim.status == DashboardAuth.ClaimStatus.EXPIRED) {
            setCookie(exchange, CHALLENGE_COOKIE, "", 0, secure);
            return error(410, "challenge_expired", "登录码已失效，请生成新登录码");
        }
        if (claim.status == DashboardAuth.ClaimStatus.FULL) return error(429, "session_limit", "会话数已达上限");
        if (claim.status == DashboardAuth.ClaimStatus.PENDING) return Response.ok(Collections.singletonMap("status", "pending"));
        setCookie(exchange, CHALLENGE_COOKIE, "", 0, secure);
        setCookie(exchange, SESSION_COOKIE, claim.sessionToken, DashboardAuth.SESSION_LIFETIME, secure);
        return Response.ok(Collections.singletonMap("status", "signed_in"));
    }

    private synchronized boolean allowAuth(HttpExchange exchange, boolean create) {
        long now = System.currentTimeMillis();
        authLimits.values().removeIf(window -> window.expiresAt <= now);
        String key = exchange.getRemoteAddress().getAddress().getHostAddress();
        if (!authLimits.containsKey(key) && authLimits.size() >= 256) return false;
        RateWindow limit = authLimits.computeIfAbsent(key, unused -> new RateWindow(now + 60_000));
        return create ? ++limit.creates <= 20 : ++limit.polls <= 180;
    }

    private String originForHost(String host, URI publicOrigin) {
        if (host == null) return null;
        if (matchesPublicHost(host, publicOrigin)) return originString(publicOrigin);
        // SSH 可将远端端口转发到不同的本地端口，仍需校验 Host 与浏览器 Origin 完全对应。
        if (host.matches("(?i)(127\\.0\\.0\\.1|\\[::1\\]|localhost)(:[0-9]{1,5})?")) return "http://" + host;
        return null;
    }

    private static boolean validOrigin(String origin, String expected, String host, URI publicOrigin) {
        if (origin == null) return false;
        if (expected.equalsIgnoreCase(origin)) return true;
        return matchesPublicOrigin(origin, publicOrigin)
            && (expected.equalsIgnoreCase("http://" + host) || expected.equalsIgnoreCase(originString(publicOrigin)));
    }

    private static boolean matchesPublicOrigin(String origin, URI publicOrigin) {
        return origin != null && origin.regionMatches(true, 0, "https://", 0, 8)
            && matchesPublicHost(origin.substring(8), publicOrigin);
    }

    private static boolean matchesPublicHost(String host, URI configured) {
        if (configured == null || host == null) return false;
        return configured.getRawAuthority().equalsIgnoreCase(host)
            || configured.getPort() == -1 && (configured.getRawAuthority() + ":443").equalsIgnoreCase(host);
    }

    private static String originString(URI uri) {
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static String single(HttpExchange exchange, String key) {
        java.util.List<String> values = exchange.getRequestHeaders().get(key);
        return values == null || values.size() != 1 ? null : values.get(0);
    }

    private static String cookie(HttpExchange exchange, String key) {
        java.util.List<String> lines = exchange.getRequestHeaders().get("Cookie");
        if (lines == null) return null;
        String found = null;
        for (String line : lines) {
            if (line.length() > 4096) return null;
            for (String part : line.split(";")) {
                String entry = part.trim();
                if (!entry.startsWith(key + "=")) continue;
                if (found != null) return null;
                found = entry.substring(key.length() + 1);
            }
        }
        return found;
    }

    private static void setCookie(HttpExchange exchange, String name, String value, long maxAge, boolean secure) {
        exchange.getResponseHeaders().add("Set-Cookie", name + "=" + value
            + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + maxAge + (secure ? "; Secure" : ""));
    }

    private static boolean requiresAdmin(String method, String path) {
        if (path.equals("/silences") || path.startsWith("/silences/") || path.startsWith("/admin/")) return true;
        return !method.equals("GET") && (path.matches("/machines/[^/]+/labels") || path.matches("/faults/[^/]+/ack")
            || path.equals("/groups") || path.startsWith("/groups/"));
    }

    private static boolean supportedPath(String path) {
        return path.matches("/overview|/statistics|/faults(?:/[^/]+(?:/ack)?)?|"
            + "/machines(?:/[^/]+(?:/history|/labels)?)?|/resources/[^/]+|"
            + "/groups(?:/[^/]+)?|/silences(?:/[^/]+)?|/me/favorites(?:/[^/]+)?|"
            + "/me/qq(?:/preferences|/challenges)?|/admin/config(?:/reload)?|/admin/health|/admin/coverage|"
            + "/admin/qq/(?:test|group-challenges|groups(?:/[^/]+)?|bindings(?:/[^/]+)?)");
    }

    private static Map<String, String> query(HttpExchange exchange) throws BadRequest {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        if (raw.length() > 4096) throw new BadRequest("查询字符串过长");
        Map<String, String> query = new HashMap<>();
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            try {
                String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name());
                String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name());
                if (!key.matches("[A-Za-z0-9_-]{1,32}") || value.length() > 512
                    || query.putIfAbsent(key, value) != null || query.size() > 24) {
                    throw new BadRequest("查询参数无效");
                }
            } catch (IllegalArgumentException | java.io.UnsupportedEncodingException ex) {
                throw new BadRequest("查询参数编码无效");
            }
        }
        return Collections.unmodifiableMap(query);
    }

    private static JsonObject body(HttpExchange exchange) throws IOException, BadRequest {
        try (InputStream input = exchange.getRequestBody(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > BODY_LIMIT) throw new BadRequest("请求体超过允许大小");
                bytes.write(buffer, 0, count);
            }
            if (bytes.size() == 0) return new JsonObject();
            String type = single(exchange, "Content-Type");
            if (type == null || !type.toLowerCase(Locale.ROOT).split(";", 2)[0].trim().equals("application/json")) {
                throw new BadRequest("请求体需为 application/json");
            }
            JsonObject json = GSON.fromJson(new String(bytes.toByteArray(), StandardCharsets.UTF_8), JsonObject.class);
            if (json == null) throw new BadRequest("请求体需为 JSON 对象");
            return json;
        } catch (JsonParseException ex) {
            throw new BadRequest("请求 JSON 无效");
        }
    }

    private static UUID uuid(String value) throws BadRequest {
        if (value.length() != 36) throw new BadRequest("ID 格式无效");
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            throw new BadRequest("ID 格式无效");
        }
    }

    private static Response method(HttpExchange exchange, String allow) {
        exchange.getResponseHeaders().set("Allow", allow);
        return error(405, "method_not_allowed", "请求方法不适用于这个接口");
    }

    private static Response error(int status, String code, String message) {
        JsonObject json = new JsonObject();
        json.addProperty("code", code);
        json.addProperty("message", message);
        return new Response(status, json);
    }

    static final class BadRequest extends Exception {
        BadRequest(String message) {
            super(message);
        }
    }

    private static final class RateWindow {
        final long expiresAt;
        int creates;
        int polls;

        RateWindow(long expiresAt) {
            this.expiresAt = expiresAt;
        }
    }
}
