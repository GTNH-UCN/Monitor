package dev.ruikoto.gtnhmonitor.qq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class QqGatewayTest {

    @Test
    void resumesAtLastPersistedSequenceAndStopsOnIntentDenial() {
        Link link = new Link();
        SessionStore state = new SessionStore();
        QqGateway gateway = new QqGateway(link, state);
        gateway.step(10000);
        link.hello();
        gateway.step(10001);
        assertEquals(1 << 25, link.sentPayload(2).get("intents").getAsInt());

        link.message("{\"op\":0,\"t\":\"READY\",\"s\":3,\"d\":{\"session_id\":\"mock_session\"}}");
        gateway.step(10002);
        assertTrue(gateway.ready());
        link.message("{\"op\":0,\"t\":\"C2C_MESSAGE_CREATE\",\"s\":4,\"d\":{}}");
        link.message("{\"op\":0,\"t\":\"C2C_MESSAGE_CREATE\",\"s\":4,\"d\":{}}");
        gateway.step(10003);
        assertEquals(1, state.events);
        assertEquals(4, state.session.sequence);
        link.listener.closed(1006);
        gateway.step(10004);
        gateway.step(15000);
        link.hello();
        gateway.step(15001);
        assertEquals("mock_session", link.sentPayload(6).get("session_id").getAsString());
        assertEquals(4, link.sentPayload(6).get("seq").getAsLong());

        link.listener.closed(4014);
        gateway.step(15002);
        gateway.step(20000);
        assertFalse(gateway.ready());
        assertTrue(gateway.failedPermanently());
        assertEquals(2, link.connections);
    }

    @Test
    void failedEventCommitIsNotAcknowledgedAcrossReconnect() {
        Link link = new Link();
        SessionStore state = new SessionStore();
        QqGateway gateway = new QqGateway(link, state);
        gateway.step(10000);
        link.hello();
        gateway.step(10001);
        link.message("{\"op\":0,\"t\":\"READY\",\"s\":7,\"d\":{\"session_id\":\"mock_session\"}}");
        gateway.step(10002);
        state.reject = true;
        link.message("{\"op\":0,\"t\":\"GROUP_AT_MESSAGE_CREATE\",\"s\":8,\"d\":{}}");
        gateway.step(10003);
        assertEquals(7, state.session.sequence);
        gateway.step(15000);
        link.hello();
        gateway.step(15001);
        assertEquals(7, link.sentPayload(6).get("seq").getAsLong());
    }

    private static final class SessionStore implements QqGateway.Persistence {

        QqGateway.Session session;
        int events;
        boolean reject;

        @Override
        public QqGateway.Session load() {
            return session;
        }

        @Override
        public void save(QqGateway.Session session) {
            this.session = session;
        }

        @Override
        public void dispatch(QqGateway.Session session, String type, JsonObject data) throws IOException {
            if (reject) throw new IOException("test persistence failure");
            events++;
            save(session);
        }
    }

    private static final class Link implements QqTransport {

        int connections;
        Listener listener;
        final List<JsonObject> frames = new ArrayList<>();

        @Override
        public GatewayAddress gateway(long now) {
            return new GatewayAddress(URI.create("wss://test.bot.qq.com"), 1, 10, 60000);
        }

        @Override
        public String token(long now) {
            return "fake_token";
        }

        @Override
        public SendResult send(Target target, String content, String replyTo, long now, boolean markdown) {
            throw new AssertionError("gateway should not send a message through the REST API");
        }

        @Override
        public Socket connect(URI address, Listener listener) {
            this.listener = listener;
            connections++;
            return new Socket() {
                @Override
                public void send(String message) {
                    frames.add(JsonParser.parseString(message).getAsJsonObject());
                }

                @Override
                public void close() {}
            };
        }

        void hello() {
            message("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
        }

        void message(String frame) {
            listener.message(frame);
        }

        JsonObject sentPayload(int op) {
            return frames.stream().filter(frame -> frame.get("op").getAsInt() == op).findFirst().get()
                .getAsJsonObject("d");
        }
    }
}
