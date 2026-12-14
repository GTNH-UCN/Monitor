package dev.ruikoto.gtnhmonitor.qq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.ruikoto.gtnhmonitor.qq.QqTransport.SendResult;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.Target;

class QqApiClientTest {

    private static final long START = 1770000200000L;

    @Test
    void proactiveMessagesUseOfficialShapeAndRefreshRejectedCredentialsOnce() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"first_account_token\",\"expires_in\":\"7200\"}");
        fixture.add(401, "{\"code\":1}");
        fixture.add(200, "{\"access_token\":\"fresh_account_token\",\"expires_in\":\"7200\"}");
        fixture.add(200, "{\"id\":\"official_message_id\"}");
        SendResult result = fixture.client.send(new Target(Target.Kind.PRIVATE, "receiver"), "机器故障", null, START);
        assertEquals(SendResult.State.SENT, result.state);
        assertEquals("official_message_id", result.messageId);
        assertEquals("/app/getAppAccessToken", fixture.requests.get(0).getURL().getPath());
        assertEquals("/v2/users/receiver/messages", fixture.requests.get(1).getURL().getPath());
        assertEquals("QQBot first_account_token", fixture.requests.get(1).getRequestProperty("Authorization"));
        assertEquals("QQBot fresh_account_token", fixture.requests.get(3).getRequestProperty("Authorization"));
        JsonObject proactive = fixture.requests.get(3).body();
        assertEquals("机器故障", proactive.get("content").getAsString());
        assertEquals(0, proactive.get("msg_type").getAsInt());
        assertFalse(proactive.has("msg_id"));
        assertFalse(proactive.has("msg_seq"));
    }

    @Test
    void markdownRejectionReturnsToQueueWithoutSendingAnotherRequest() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        fixture.add(400, "{\"code\":40034011}");
        fixture.add(200, "{\"id\":\"text_id\"}");
        Target group = new Target(Target.Kind.GROUP, "group");
        SendResult result = fixture.client.send(group, "## 通知", null, START, true);
        assertTrue(result.markdownRejected());
        assertEquals(2, fixture.requests.size());
        JsonObject body = fixture.requests.get(1).body();
        assertEquals(2, body.get("msg_type").getAsInt());
        assertEquals("## 通知", body.getAsJsonObject("markdown").get("content").getAsString());
        assertFalse(body.has("content"));
        assertFalse(body.has("msg_id"));
        assertEquals("text_id", fixture.client.send(group, "通知", null, START + 60000).messageId);
        JsonObject fallback = fixture.requests.get(2).body();
        assertEquals(0, fallback.get("msg_type").getAsInt());
        assertEquals("通知", fallback.get("content").getAsString());
        assertFalse(fallback.has("markdown"));

        fixture.add(503, "{\"code\":40034011}");
        fixture.add(200, "{}");
        fixture.add(403, "{\"code\":40034105}");
        fixture.add(429, "{\"code\":40034100}");
        fixture.add(200, "{\"id\":\"markdown_id\"}");
        for (SendResult.State state : new SendResult.State[] { SendResult.State.DELIVERY_UNKNOWN,
            SendResult.State.DELIVERY_UNKNOWN, SendResult.State.REJECTED, SendResult.State.RETRY,
            SendResult.State.SENT }) {
            SendResult other = fixture.client.send(group, "## 通知", null, START + 60000, true);
            assertEquals(state, other.state);
            assertFalse(other.markdownRejected());
        }
        assertEquals(8, fixture.requests.size());
    }

    @Test
    void expiredGatewayAuthenticationAndPostFailureAreDistinguished() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        fixture.add(429, "{\"code\":22009}").retryAfter = "7";
        fixture.add(503, "{}");
        fixture.add(401, "{}");
        fixture.add(200, "{\"code\":70001}");
        SendResult throttled = fixture.client.send(new Target(Target.Kind.GROUP, "group"), "测试", "real_id", START);
        assertEquals(SendResult.State.RETRY, throttled.state);
        assertEquals(7000, throttled.retryAfterMillis);
        assertEquals("real_id", fixture.requests.get(1).body().get("msg_id").getAsString());
        assertEquals(SendResult.State.DELIVERY_UNKNOWN,
            fixture.client.send(new Target(Target.Kind.GROUP, "group"), "测试", null, START).state);
        assertEquals(SendResult.State.RETRY,
            fixture.client.send(new Target(Target.Kind.GROUP, "group"), "测试", null, START).state);
    }

    @Test
    void responseStatusStillControlsRetryWhenReadingItsBodyFails() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        MockHttp throttled = fixture.add(429, "{}");
        throttled.retryAfter = "12";
        throttled.bodyUnavailable = true;
        fixture.add(401, "{}").bodyUnavailable = true;
        fixture.add(200, "{\"access_token\":\"fresh_token\",\"expires_in\":7200}");
        fixture.add(200, "{\"id\":\"official_message_id\"}");
        fixture.add(200, "{\"id\":\"unreadable_message_id\"}").bodyUnavailable = true;
        fixture.add(200, "{}").statusUnavailable = true;
        Target group = new Target(Target.Kind.GROUP, "group");

        SendResult limited = fixture.client.send(group, "测试", null, START);
        assertEquals(SendResult.State.RETRY, limited.state);
        assertEquals(12_000, limited.retryAfterMillis);
        assertEquals(SendResult.State.SENT, fixture.client.send(group, "测试", null, START).state);
        assertEquals("QQBot fresh_token", fixture.requests.get(4).getRequestProperty("Authorization"));
        SendResult missingId = fixture.client.send(group, "测试", null, START);
        assertEquals(SendResult.State.DELIVERY_UNKNOWN, missingId.state);
        assertEquals("missing_message_id", missingId.platformCode);
        SendResult noStatus = fixture.client.send(group, "测试", null, START);
        assertEquals(SendResult.State.DELIVERY_UNKNOWN, noStatus.state);
        assertEquals("transport_unknown", noStatus.platformCode);
        fixture.add(-1, "");
        assertEquals("transport_unknown", fixture.client.send(group, "测试", null, START).platformCode);
    }

    @Test
    void invalidWebSocketEndpointNeverBecomesAConnectionTarget() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        fixture.add(200, "{\"url\":\"wss://elsewhere.example/socket\",\"shards\":1,"
            + "\"session_start_limit\":{\"remaining\":8,\"reset_after\":1000}}");
        assertThrows(IOException.class, () -> fixture.client.gateway(START));
    }

    @Test
    void onlyEndpointSpecificRejectionsMarkTheRecipientUnavailable() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        Target group = new Target(Target.Kind.GROUP, "group");
        Target personal = new Target(Target.Kind.PRIVATE, "user");
        for (int code : new int[] {40034101, 40054003}) {
            fixture.add(400, "{\"code\":" + code + "}");
            assertEquals(SendResult.State.TARGET_UNAVAILABLE, fixture.client.send(group, "测试", null, START).state);
        }
        for (int code : new int[] {40054004, 40054013}) {
            fixture.add(400, "{\"code\":" + code + "}");
            assertEquals(SendResult.State.TARGET_UNAVAILABLE, fixture.client.send(personal, "测试", null, START).state);
        }
        fixture.add(403, "{\"code\":40034105}");
        fixture.add(400, "{\"code\":40054013}");
        fixture.add(400, "{\"code\":40054006}");
        assertEquals(SendResult.State.REJECTED, fixture.client.send(personal, "测试", null, START).state);
        assertEquals(SendResult.State.REJECTED, fixture.client.send(group, "测试", null, START).state);
        assertEquals(SendResult.State.RETRY, fixture.client.send(personal, "测试", null, START).state);
    }

    @Test
    void respectsRetryAfterBeyondAMinuteAndInHttpDateForm() {
        Fixture fixture = new Fixture();
        fixture.add(200, "{\"access_token\":\"test_token\",\"expires_in\":7200}");
        fixture.add(429, "{}").retryAfter = "180";
        fixture.add(429, "{}").retryAfter = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(3)
            .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
        Target target = new Target(Target.Kind.GROUP, "group");
        assertEquals(180_000, fixture.client.send(target, "测试", null, START).retryAfterMillis);
        assertTrue(fixture.client.send(target, "测试", null, START).retryAfterMillis > 120_000);
    }

    private static final class Fixture {

        final ArrayDeque<MockHttp> responses = new ArrayDeque<>();
        final List<MockHttp> requests = new ArrayList<>();
        final QqApiClient client = new QqApiClient(
            QqStoreTest.config(QqConfig.Route.GROUP_ONLY),
            URI.create("https://official.example"),
            uri -> {
                MockHttp http = responses.removeFirst();
                http.at(uri.toURL());
                requests.add(http);
                return http;
            });

        MockHttp add(int status, String response) {
            MockHttp http = new MockHttp(status, response);
            responses.add(http);
            return http;
        }
    }

    private static final class MockHttp extends HttpURLConnection {

        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final byte[] response;
        final int status;
        String retryAfter;
        boolean bodyUnavailable;
        boolean statusUnavailable;

        MockHttp(int status, String response) {
            super(null);
            this.status = status;
            this.response = response.getBytes(StandardCharsets.UTF_8);
        }

        void at(URL address) {
            url = address;
        }

        JsonObject body() {
            return JsonParser.parseString(new String(output.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
        }

        @Override
        public OutputStream getOutputStream() {
            return output;
        }

        @Override
        public InputStream getInputStream() {
            if (bodyUnavailable) return new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new SocketTimeoutException("测试响应正文读取超时");
                }
            };
            return new ByteArrayInputStream(response);
        }

        @Override
        public InputStream getErrorStream() {
            return getInputStream();
        }

        @Override
        public int getResponseCode() throws IOException {
            if (statusUnavailable) throw new SocketTimeoutException("测试 HTTP 状态读取超时");
            return status;
        }

        @Override
        public String getHeaderField(String name) {
            return "Retry-After".equals(name) ? retryAfter : null;
        }

        @Override
        public void disconnect() {}

        @Override
        public boolean usingProxy() {
            return false;
        }

        @Override
        public void connect() {}
    }
}
