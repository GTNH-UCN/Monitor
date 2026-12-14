package dev.ruikoto.gtnhmonitor.qq;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLParameters;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/** 通过官方 API 获取 token、发现网关和发送文本消息。由 QQ 后台线程使用。 */
final class QqApiClient implements QqTransport {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor QQ");
    private static final URI API = URI.create("https://api.bot.qq.com");
    private static final int MAX_RESPONSE_BYTES = 65536;
    private static final int TIMEOUT_MS = 5000;
    private final QqConfig config;
    private final URI api;
    private final Connections connections;
    private String token;
    private long tokenExpiry;
    private long tokenRefreshAt;

    QqApiClient(QqConfig config) {
        this(config, API, url -> (HttpURLConnection) url.toURL().openConnection());
    }

    QqApiClient(QqConfig config, URI api, Connections connections) {
        this.config = config;
        this.api = api;
        this.connections = connections;
    }

    @Override
    public String token(long now) throws IOException {
        if (token != null && now < tokenRefreshAt) return token;
        JsonObject request = new JsonObject();
        request.addProperty("appId", config.appId);
        request.addProperty("clientSecret", config.clientSecret);
        try {
            Response response = request("POST", "/app/getAppAccessToken", null, request);
            if (!response.success() || response.failedBusinessResult()) {
                throw new IOException("QQ 凭据接口拒绝请求（" + response.platformCode() + "）");
            }
            String freshToken = string(response.body, "access_token");
            long ttl = integer(response.body, "expires_in", 0);
            if (freshToken == null || !freshToken.matches("[A-Za-z0-9_.=+/-]{1,4096}") || ttl < 1 || ttl > 86400) {
                throw new IOException("QQ 凭据响应缺少有效的 token 或有效期");
            }
            tokenExpiry = now + ttl * 1000L;
            tokenRefreshAt = tokenExpiry - Math.min(60000, ttl * 100L);
            token = freshToken;
            return token;
        } catch (IOException ex) {
            if (token != null && now < tokenExpiry) {
                tokenRefreshAt = Math.min(tokenExpiry, now + 5000L);
                return token;
            }
            throw ex;
        }
    }

    @Override
    public GatewayAddress gateway(long now) throws IOException {
        Response response = request("GET", "/gateway/bot", token(now), null);
        if (response.status == 401) {
            invalidateToken();
            response = request("GET", "/gateway/bot", token(now), null);
        }
        if (!response.success() || response.failedBusinessResult()) {
            throw new IOException("QQ 网关发现失败（" + response.platformCode() + "）");
        }
        String url = string(response.body, "url");
        try {
            URI address = URI.create(url == null ? "" : url);
            checkGatewayAddress(address);
            long shards = integer(response.body, "shards", -1);
            JsonObject quota = object(response.body, "session_start_limit");
            long remaining = integer(quota, "remaining", -1);
            long resetAfter = integer(quota, "reset_after", -1);
            if (shards < 1 || shards > 4096 || remaining < 0 || remaining > Integer.MAX_VALUE || resetAfter < 0
                || resetAfter > 7L * 24 * 3600000) {
                throw new IllegalArgumentException("invalid gateway quota");
            }
            return new GatewayAddress(address, (int) shards, (int) remaining, resetAfter);
        } catch (IllegalArgumentException ex) {
            throw new IOException("QQ 网关响应地址或连接配额无效");
        }
    }

    @Override
    public SendResult send(Target target, String content, String replyTo, long now, boolean markdown) {
        String path = target.kind == Target.Kind.GROUP ? "/v2/groups/" : "/v2/users/";
        JsonObject body = new JsonObject();
        body.addProperty("msg_type", markdown ? 2 : 0);
        if (markdown) {
            JsonObject formatted = new JsonObject();
            formatted.addProperty("content", content);
            body.add("markdown", formatted);
        } else {
            body.addProperty("content", content);
        }
        if (replyTo != null) {
            body.addProperty("msg_id", replyTo);
            body.addProperty("msg_seq", 1);
        }
        String endpoint = path + target.openId + "/messages";
        try {
            Response response = request("POST", endpoint, sendToken(now), body);
            if (response.status == 401) {
                invalidateToken();
                response = request("POST", endpoint, sendToken(now), body);
            }
            return classify(response, target.kind);
        } catch (RequestFailure ex) {
            return result(
                ex.bodyMayBeSent ? SendResult.State.DELIVERY_UNKNOWN : SendResult.State.RETRY,
                null,
                ex.bodyMayBeSent ? "transport_unknown" : "connect_failed",
                null,
                5000);
        } catch (IOException ex) {
            return result(SendResult.State.RETRY, null, "token_unavailable", null, 5000);
        }
    }

    private String sendToken(long now) throws IOException {
        try {
            return token(now);
        } catch (IOException ex) {
            // 凭据请求失败时，尚未发出消息请求。
            throw new IOException("无法取得 QQ 访问凭据");
        }
    }

    private static SendResult classify(Response response, Target.Kind kind) {
        String code = response.platformCode();
        if (response.status == 429 || "22009".equals(code) || "40034100".equals(code) || "40054006".equals(code)) {
            return result(
                SendResult.State.RETRY,
                null,
                code,
                response.traceId,
                response.retryAfterMillis);
        }
        if (response.status >= 500 || response.status == 408) {
            return result(SendResult.State.DELIVERY_UNKNOWN, null, code, response.traceId, 0);
        }
        if (!response.success() || response.failedBusinessResult()) {
            // 仅采用群聊、单聊发送接口各自明确表示目标失效的官方错误码。
            boolean unavailable = kind == Target.Kind.GROUP ? "40034101".equals(code) || "40054003".equals(code)
                : "40054004".equals(code) || "40054013".equals(code);
            return result(unavailable ? SendResult.State.TARGET_UNAVAILABLE : SendResult.State.REJECTED, null, code,
                response.traceId, 0);
        }
        String messageId = string(response.body, "id");
        return messageId == null || messageId.length() > 512
            ? result(SendResult.State.DELIVERY_UNKNOWN, null, "missing_message_id", response.traceId, 0)
            : result(SendResult.State.SENT, messageId, null, response.traceId, 0);
    }

    private void invalidateToken() {
        token = null;
        tokenRefreshAt = 0;
        tokenExpiry = 0;
    }

    private static void checkGatewayAddress(URI address) {
        String host = address.getHost();
        if (!"wss".equalsIgnoreCase(address.getScheme()) || host == null || address.getUserInfo() != null
            || address.getFragment() != null || (address.getPort() != -1 && address.getPort() != 443)) {
            throw new IllegalArgumentException("invalid websocket address");
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".bot.qq.com") && !lower.endsWith(".sgroup.qq.com")) {
            throw new IllegalArgumentException("unexpected websocket host");
        }
    }

    @Override
    public Socket connect(URI address, Listener listener) {
        checkGatewayAddress(address);
        WebSocketClient client = new WebSocketClient(
            address, new Draft_6455(Collections.emptyList(), MAX_RESPONSE_BYTES), Collections.emptyMap(), TIMEOUT_MS) {
            @Override
            protected void onSetSSLParameters(SSLParameters parameters) {
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
            }

            @Override
            public void onOpen(ServerHandshake handshake) {}

            @Override
            public void onMessage(String message) {
                listener.message(message);
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                listener.closed(code);
            }

            @Override
            public void onError(Exception exception) {
                LOG.warn("QQ 网关连接异常：{}", exception == null ? "unknown" : exception.getClass().getSimpleName());
            }
        };
        Proxy proxy = selectProxy(address);
        if (proxy != null && proxy != Proxy.NO_PROXY) {
            client.setProxy(proxy);
        }
        client.setConnectionLostTimeout(0);
        client.connect();
        return new Socket() {
            @Override
            public void send(String message) {
                client.send(message);
            }

            @Override
            public void close() {
                client.close();
            }
        };
    }

    private Response request(String method, String path, String accessToken, JsonObject body) throws IOException {
        HttpURLConnection connection = connections.open(api.resolve(path));
        boolean bodyMayBeSent = false;
        try {
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (accessToken != null) connection.setRequestProperty("Authorization", "QQBot " + accessToken);
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(payload.length);
                connection.connect();
                bodyMayBeSent = true;
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            int status = connection.getResponseCode();
            if (status == -1) throw new IOException("QQ 接口未返回有效的 HTTP 状态");
            JsonObject response = new JsonObject();
            try (InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                if (stream != null) response = readResponse(stream);
            } catch (IOException ex) {
                // 已收到 HTTP 状态和响应头，正文不完整仍能区分限流、鉴权失败和送达未知。
                LOG.warn("QQ 接口返回 HTTP {}，但无法读取响应正文（{}）", status, ex.getClass().getSimpleName());
            }
            return new Response(
                status,
                response,
                safeDiagnostic(connection.getHeaderField("X-Tps-Trace-Id")),
                retryAfter(connection.getHeaderField("Retry-After")));
        } catch (IOException ex) {
            LOG.warn("QQ 接口请求失败：{} {}（{}）", method, path, ex.getClass().getSimpleName());
            throw new RequestFailure(bodyMayBeSent);
        } finally {
            connection.disconnect();
        }
    }

    /** 与 HttpURLConnection 保持一致，遵循 JVM 默认 ProxySelector（支持 https/socks 代理）。 */
    private static Proxy selectProxy(URI wsAddress) {
        ProxySelector selector = ProxySelector.getDefault();
        if (selector == null) return Proxy.NO_PROXY;
        try {
            int port = wsAddress.getPort() == -1 ? 443 : wsAddress.getPort();
            URI probe = URI.create("https://" + wsAddress.getHost() + ":" + port);
            List<Proxy> proxies = selector.select(probe);
            if (proxies == null || proxies.isEmpty()) proxies = selector.select(wsAddress);
            if (proxies != null) {
                for (Proxy candidate : proxies) {
                    if (candidate != null && candidate.type() != Proxy.Type.DIRECT) return candidate;
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("解析 QQ 网关 JVM 代理失败：{}", ex.getClass().getSimpleName());
        }
        return Proxy.NO_PROXY;
    }

    private static JsonObject readResponse(InputStream stream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int count;
        while ((count = stream.read(chunk)) >= 0) {
            if (buffer.size() + count > MAX_RESPONSE_BYTES) throw new IOException("QQ 接口响应超过上限");
            buffer.write(chunk, 0, count);
        }
        if (buffer.size() == 0) return new JsonObject();
        try {
            JsonElement value = JsonParser.parseString(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
            return value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
        } catch (JsonParseException ex) {
            return new JsonObject();
        }
    }

    static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            && !value.getAsString().isEmpty() ? value.getAsString() : null;
    }

    static JsonObject object(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    static long integer(JsonObject object, String key, long fallback) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive()) return fallback;
        String text = value.getAsString();
        if (!text.matches("-?[0-9]{1,19}")) return fallback;
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String safeDiagnostic(String text) {
        return text != null && text.matches("[A-Za-z0-9_-]{1,128}") ? text : null;
    }

    private static long retryAfter(String value) {
        if (value == null || value.length() > 80) return 5000;
        String header = value.trim();
        if (header.matches("[0-9]{1,16}")) {
            long seconds = Math.min(86400L, Long.parseLong(header));
            return Math.max(1000L, seconds * 1000L);
        }
        try {
            long deadline = java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli();
            return Math.max(1000, deadline - System.currentTimeMillis());
        } catch (java.time.DateTimeException | ArithmeticException ex) {
            return 5000;
        }
    }

    private static SendResult result(SendResult.State state, String id, String code, String traceId, long retryMillis) {
        return new SendResult(state, id, code, traceId, retryMillis);
    }

    interface Connections {

        HttpURLConnection open(URI address) throws IOException;
    }

    private static final class RequestFailure extends IOException {

        final boolean bodyMayBeSent;

        RequestFailure(boolean bodyMayBeSent) {
            super(bodyMayBeSent ? "QQ 请求结果未知" : "无法连接 QQ 接口");
            this.bodyMayBeSent = bodyMayBeSent;
        }
    }

    private static final class Response {

        final int status;
        final JsonObject body;
        final String traceId;
        final long retryAfterMillis;

        Response(int status, JsonObject body, String traceId, long retryAfterMillis) {
            this.status = status;
            this.body = body;
            this.traceId = traceId != null ? traceId : safeDiagnostic(string(body, "trace_id"));
            this.retryAfterMillis = retryAfterMillis;
        }

        boolean success() {
            return status >= 200 && status < 300;
        }

        boolean failedBusinessResult() {
            return integer(body, "code", 0) != 0 || integer(body, "err_code", 0) != 0;
        }

        String platformCode() {
            long code = integer(body, "code", integer(body, "err_code", 0));
            return code == 0 ? "http_" + status : Long.toString(code);
        }
    }
}
