package dev.ruikoto.gtnhmonitor.qq;

import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.STARTED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.ELECTRIC_POWER_LOSS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Collections;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.qq.QqTransport.SendResult;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.Target;

class QqServiceTest {

    @TempDir
    Path directory;

    @Test
    void mockPlatformCanBindFromPrivateChatAndRouteATestFault() throws Exception {
        AtomicLong now = new AtomicLong(1770000100000L);
        LocalTransport transport = new LocalTransport();
        QqConfig config = QqStoreTest.config(QqConfig.Route.ONLINE_PRIVATE_FALLBACK_GROUP);
        UUID player = UUID.randomUUID();
        try (Connection c = new JDBC().connect("jdbc:sqlite:" + directory.resolve("module.db"), new Properties())) {
            QqService.Storage writer = new QqService.Storage() {
                @Override
                public synchronized <T> T execute(QqStore.Transaction<T> task) throws Exception {
                    return task.run(c);
                }
            };
            try (QqService service = new QqService(
                writer, () -> Collections.singleton(player), (db, machine, kind, at) -> false, now::get,
                ignored -> transport)) {
                service.configure(config).get(8, TimeUnit.SECONDS);
                QqTransport.Listener socket = transport.listeners.poll(8, TimeUnit.SECONDS);
                assertNotNull(socket, "service should start its outbound gateway");
                socket.message("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
                socket.message("{\"op\":0,\"t\":\"READY\",\"s\":1,\"d\":{\"session_id\":\"mock_session\"}}");

                String personal = service.bindingCode(player).get(8, TimeUnit.SECONDS);
                String group = service.groupCode(player).get(8, TimeUnit.SECONDS);
                socket.message(frame(2, "GROUP_AT_MESSAGE_CREATE", "group1", "/绑定群 " + group, "mock_group", "member"));
                assertTrue(transport.waitForMessage().content.contains("群管理员"));
                assertTrue(service.groups().get(8, TimeUnit.SECONDS).isEmpty());
                socket.message(frame(3, "GROUP_AT_MESSAGE_CREATE", "group2", "/绑定群 " + group, "mock_group", "admin"));
                assertTrue(transport.waitForMessage().content.contains("已登记"));
                assertEquals(1, service.groups().get(8, TimeUnit.SECONDS).size());
                socket.message(frame(4, "GROUP_AT_MESSAGE_CREATE", "group3", "/绑定 " + personal, "mock_group", "admin"));
                assertTrue(transport.waitForMessage().content.contains("私聊"));
                assertFalse(service.binding(player).get(8, TimeUnit.SECONDS).bound);
                String dm = frame(5, "C2C_MESSAGE_CREATE", "private1", "/绑定 " + personal, "mock_user", null);
                socket.message(dm);
                socket.message(dm);
                assertTrue(transport.waitForMessage().content.contains("已绑定"));
                assertTrue(service.binding(player).get(8, TimeUnit.SECONDS).bound);

                writer.execute(db -> {
                    service.recordFault(db, new QqFault(100, UUID.randomUUID(), "蒸汽压缩机", -7, 41, 23, -812,
                        ELECTRIC_POWER_LOSS, STARTED, now.get()));
                    return null;
                });
                now.addAndGet(10001);
                Sent fault = transport.waitForMessage();
                assertEquals(Target.Kind.PRIVATE, fault.target.kind);
                assertEquals("mock_user", fault.target.openId);
                assertTrue(fault.content.contains("蒸汽压缩机"));
                assertNull(fault.replyTo);
                assertTrue(service.deliveries(100).get(8, TimeUnit.SECONDS).stream()
                    .anyMatch(delivery -> "SENT".equals(delivery.status) && delivery.target.startsWith("QQ 私聊")));
            }
        }
    }

    private static String frame(int sequence, String type, String id, String message, String openId, String role) {
        JsonObject event = new JsonObject();
        event.addProperty("op", 0);
        event.addProperty("s", sequence);
        event.addProperty("t", type);
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("content", message);
        JsonObject author = new JsonObject();
        if (role != null) {
            author.addProperty("member_role", role);
            data.addProperty("group_openid", openId);
        } else {
            author.addProperty("user_openid", openId);
        }
        data.add("author", author);
        event.add("d", data);
        return event.toString();
    }

    private static final class LocalTransport implements QqTransport {

        final BlockingQueue<Listener> listeners = new LinkedBlockingQueue<>();
        final BlockingQueue<Sent> sent = new LinkedBlockingQueue<>();

        @Override
        public GatewayAddress gateway(long now) {
            return new GatewayAddress(URI.create("wss://test.bot.qq.com"), 1, 10, 90000);
        }

        @Override
        public String token(long now) {
            return "fake_token";
        }

        @Override
        public SendResult send(Target target, String content, String replyTo, long now) {
            sent.add(new Sent(target, content, replyTo));
            return new SendResult(SendResult.State.SENT, "test_message", null, null, 0);
        }

        @Override
        public Socket connect(URI address, Listener listener) {
            listeners.add(listener);
            return new Socket() {
                @Override
                public void send(String message) {}

                @Override
                public void close() {}
            };
        }

        Sent waitForMessage() throws InterruptedException {
            Sent message = sent.poll(8, TimeUnit.SECONDS);
            assertNotNull(message, "timed out waiting for mock send");
            return message;
        }
    }

    private static final class Sent {

        final Target target;
        final String content;
        final String replyTo;

        Sent(Target target, String content, String replyTo) {
            this.target = target;
            this.content = content;
            this.replyTo = replyTo;
        }
    }
}
