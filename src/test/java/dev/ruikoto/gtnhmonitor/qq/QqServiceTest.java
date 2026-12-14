package dev.ruikoto.gtnhmonitor.qq;

import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.STARTED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.ELECTRIC_POWER_LOSS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        AtomicBoolean issuerIsAdmin = new AtomicBoolean(true);
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("module.db"))) {
            QqService.Storage writer = new QqService.Storage() {
                @Override
                public synchronized <T> T execute(QqStore.Transaction<T> task) throws Exception {
                    return task.run(c);
                }
            };
            try (QqService service = new QqService(
                writer, () -> Collections.singleton(player), (db, machine, kind, at) -> false,
                issuer -> player.equals(issuer) && issuerIsAdmin.get(), now::get,
                ignored -> transport)) {
                service.fenceConfiguration(config);
                assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
                QqTransport.Listener socket = transport.listeners.poll(8, TimeUnit.SECONDS);
                assertNotNull(socket, "service should start its outbound gateway");
                socket.message("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
                socket.message("{\"op\":0,\"t\":\"READY\",\"s\":1,\"d\":{\"session_id\":\"mock_session\"}}");

                String personal = service.bindingCode(player).get(8, TimeUnit.SECONDS);
                String group = service.groupCode(player).get(8, TimeUnit.SECONDS);
                socket.message(frame(2, "GROUP_AT_MESSAGE_CREATE", "group1", "/绑定群 " + group, "mock_group", "member"));
                assertTrue(transport.waitForMessage().content.contains("群管理员"));
                assertTrue(service.groups().get(8, TimeUnit.SECONDS).isEmpty());
                socket.message(frame(3, "GROUP_MESSAGE_CREATE", "unmentioned", "/绑定群 " + group, "mock_group", "owner"));
                socket.message(frame(4, "GROUP_MESSAGE_CREATE", "group2", " <@mock_bot> /绑定群 " + group,
                    "mock_group", "owner"));
                socket.message(frame(5, "GROUP_AT_MESSAGE_CREATE", "group2", "/绑定群 " + group, "mock_group", "owner"));
                Sent groupReply = transport.waitForMessage();
                assertEquals("group2", groupReply.replyTo);
                assertTrue(groupReply.content.contains("已登记"));
                assertEquals(1, service.groups().get(8, TimeUnit.SECONDS).size());
                socket.message(frame(6, "GROUP_AT_MESSAGE_CREATE", "group3", "/绑定 " + personal, "mock_group", "admin"));
                assertTrue(transport.waitForMessage().content.contains("私聊"));
                assertFalse(service.binding(player).get(8, TimeUnit.SECONDS).bound);
                String privateId = "ROBOT1.0_mock:private![opaque]";
                String dm = frame(7, "C2C_MESSAGE_CREATE", privateId, "/绑定 " + personal, "mock_user", null);
                socket.message(dm);
                socket.message(dm);
                Sent privateReply = transport.waitForMessage();
                assertEquals(privateId, privateReply.replyTo);
                assertTrue(privateReply.content.contains("已绑定"));
                assertTrue(service.binding(player).get(8, TimeUnit.SECONDS).bound);
                String revokedCode = service.groupCode(player).get(8, TimeUnit.SECONDS);
                issuerIsAdmin.set(false);
                socket.message(frame(8, "GROUP_AT_MESSAGE_CREATE", "group4", "/绑定群 " + revokedCode, "another_group",
                    "admin"));
                assertTrue(transport.waitForMessage().content.contains("签发者已无监控管理权限"));
                assertEquals(1, service.groups().get(8, TimeUnit.SECONDS).size());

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
                service.binding(player).get(8, TimeUnit.SECONDS);
                assertTrue(writer.execute(db -> QqStore.deliveries(db, 100)).stream()
                    .anyMatch(delivery -> "SENT".equals(delivery.status) && delivery.target.startsWith("QQ 私聊")));

                QqStore.Group registered = service.groups().get(8, TimeUnit.SECONDS).get(0);
                UUID adminAccount = UUID.randomUUID();
                assertEquals("SENT", service.test(registered.id, () -> true, adminAccount, "admin")
                    .get(8, TimeUnit.SECONDS).state);
                assertEquals(Target.Kind.GROUP, transport.waitForMessage().target.kind);
                assertTrue(service.groupEnabled(registered.id, false, () -> true, adminAccount, "admin")
                    .get(8, TimeUnit.SECONDS));
                assertTrue(service.groupEnabled(registered.id, false, () -> true, adminAccount, "admin")
                    .get(8, TimeUnit.SECONDS));
                assertTrue(service.removeGroup(registered.id, () -> true, adminAccount, "admin").get(8, TimeUnit.SECONDS));
                assertFalse(service.preferences(player, false).get(8, TimeUnit.SECONDS).enabled);
                assertTrue(service.unbind(player).get(8, TimeUnit.SECONDS));
                writer.execute(db -> {
                    assertEquals(1L, count(db, "SELECT COUNT(*) FROM audit_events WHERE action='qq_bound' "
                        + "AND scope='personal' AND target='QQ 私聊' AND actor='" + player + "'"));
                    assertEquals(1L, count(db, "SELECT COUNT(*) FROM audit_events WHERE action='qq_group_registered' "
                        + "AND scope='admin' AND actor='" + player + "'"));
                    assertEquals(1L, count(db, "SELECT COUNT(*) FROM audit_events WHERE action='qq_test' "
                        + "AND scope='admin' AND result='SENT' AND actor='" + adminAccount + "'"));
                    assertEquals(2L, count(db, "SELECT COUNT(*) FROM audit_events WHERE scope='admin' "
                        + "AND action IN ('qq_group_disabled','qq_group_removed')"));
                    assertEquals(2L, count(db, "SELECT COUNT(*) FROM audit_events WHERE scope='personal' "
                        + "AND action IN ('qq_notifications_disabled','qq_unbound')"));
                    return null;
                });
            }
        }
    }

    @Test
    void retriesExplicitlyThrottledBindingReplyWithoutBlockingAnotherCommand() throws Exception {
        AtomicLong now = new AtomicLong(1770000100000L);
        AtomicBoolean throttleFirst = new AtomicBoolean(true);
        LocalTransport transport = new LocalTransport() {
            @Override
            public SendResult send(Target target, String content, String replyTo, long at, boolean markdown) {
                SendResult sent = super.send(target, content, replyTo, at, markdown);
                return "limited".equals(replyTo) && throttleFirst.compareAndSet(true, false)
                    ? new SendResult(SendResult.State.RETRY, null, "429", null, 5_000) : sent;
            }
        };
        QqConfig config = QqStoreTest.config(QqConfig.Route.PRIVATE_ONLY);
        UUID player = UUID.randomUUID();
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("reply-retry.db"));
            QqService service = new QqService(serialized(c), Collections::emptySet, (db, machine, kind, at) -> false,
                admin -> true, now::get, ignored -> transport)) {
            service.fenceConfiguration(config);
            assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
            QqTransport.Listener socket = transport.listeners.poll(8, TimeUnit.SECONDS);
            assertNotNull(socket);
            socket.message("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
            socket.message("{\"op\":0,\"t\":\"READY\",\"s\":1,\"d\":{\"session_id\":\"mock_session\"}}");
            String code = service.bindingCode(player).get(8, TimeUnit.SECONDS);
            socket.message(frame(2, "C2C_MESSAGE_CREATE", "limited", "/绑定 " + code, "mock_user", null));
            Sent first = transport.waitForMessage();
            assertEquals("limited", first.replyTo);
            assertTrue(first.content.contains("已绑定"));

            socket.message(frame(3, "C2C_MESSAGE_CREATE", "ready", "/绑定 ABCDEFGHIJKLMNOPQRSTUVWX", "other_user", null));
            assertEquals("ready", transport.waitForMessage().replyTo);
            assertTrue(service.binding(player).get(8, TimeUnit.SECONDS).bound);
            now.addAndGet(4_999);
            assertNull(transport.sent.poll(600, TimeUnit.MILLISECONDS));
            now.incrementAndGet();

            Sent retried = transport.waitForMessage();
            assertEquals(first.replyTo, retried.replyTo);
            assertEquals(first.target.openId, retried.target.openId);
            assertEquals(first.content, retried.content);
            service.stop().get(8, TimeUnit.SECONDS);
            assertEquals(1L, count(c, "SELECT COUNT(*) FROM audit_events WHERE action='qq_bound'"));
        }
    }

    @Test
    void expiredBindingReplyReleasesItsReservedQuotaBeforeSendingAnother() throws Exception {
        long start = 1770000100000L;
        AtomicLong now = new AtomicLong(start);
        AtomicLong reservedAt = new AtomicLong();
        CountDownLatch lateReservation = new CountDownLatch(1);
        LocalTransport transport = new LocalTransport();
        QqConfig config = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.PRIVATE_ONLY,
            600, 10, true, 1, 1, EnumSet.of(ELECTRIC_POWER_LOSS), 30);
        UUID player = UUID.randomUUID();
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("expired-reply.db"))) {
            QqService.Storage simulatedDelay = new QqService.Storage() {
                private int phase;

                @Override
                public synchronized <T> T execute(QqStore.Transaction<T> task) throws Exception {
                    T result = task.run(c);
                    if (phase == 0 && count(c, "SELECT COUNT(*) FROM qq_receipts WHERE message_id='stale'") == 1) {
                        // 让回复接近有效期，随后在配额占位提交时跨过到期点。
                        now.set(start + 119_999);
                        phase = 1;
                    } else if (phase == 1 && count(c, "SELECT COUNT(*) FROM qq_dispatch") == 1) {
                        reservedAt.set(count(c, "SELECT attempted_at FROM qq_dispatch"));
                        now.set(start + 120_000);
                        phase = 2;
                        lateReservation.countDown();
                    }
                    return result;
                }
            };
            try (QqService service = new QqService(simulatedDelay, Collections::emptySet, (db, machine, kind, at) -> false,
                admin -> true, now::get, ignored -> transport)) {
                service.fenceConfiguration(config);
                assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
                QqTransport.Listener socket = transport.listeners.poll(8, TimeUnit.SECONDS);
                assertNotNull(socket);
                socket.message("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
                socket.message("{\"op\":0,\"t\":\"READY\",\"s\":1,\"d\":{\"session_id\":\"mock_session\"}}");
                String code = service.bindingCode(player).get(8, TimeUnit.SECONDS);
                socket.message(frame(2, "C2C_MESSAGE_CREATE", "stale", "/绑定 ABCDEFGHIJKLMNOPQRSTUVWX", "mock_user", null));
                assertTrue(lateReservation.await(8, TimeUnit.SECONDS));
                assertEquals(start + 119_999, reservedAt.get());

                socket.message("{\"op\":11,\"d\":null}");
                socket.message(frame(3, "C2C_MESSAGE_CREATE", "fresh", "/绑定 " + code, "mock_user", null));
                Sent sent = transport.waitForMessage();
                assertEquals("fresh", sent.replyTo);
                assertTrue(sent.content.contains("已绑定"));
                service.stop().get(8, TimeUnit.SECONDS);
                assertEquals(1L, count(c, "SELECT COUNT(*) FROM qq_dispatch"));
            }
        }
    }

    @Test
    void revokedTestAuthorizationReleasesQuotaButUnknownDeliveryKeepsIt() throws Exception {
        long now = 1770000100000L;
        AtomicInteger checks = new AtomicInteger();
        LocalTransport transport = new LocalTransport() {
            @Override
            public SendResult send(Target target, String content, String replyTo, long at, boolean markdown) {
                super.send(target, content, replyTo, at, markdown);
                return new SendResult(SendResult.State.DELIVERY_UNKNOWN, null, "transport_unknown", null, 0);
            }
        };
        QqConfig config = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.PRIVATE_ONLY,
            600, 10, true, 1, 1, EnumSet.of(ELECTRIC_POWER_LOSS), 30);
        UUID player = UUID.randomUUID();
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("test-quota.db"))) {
            QqService.Storage writer = serialized(c);
            try (QqService service = new QqService(writer, Collections::emptySet, (db, machine, kind, at) -> false,
                admin -> true, () -> now, ignored -> transport)) {
                service.fenceConfiguration(config);
                assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
                writer.execute(db -> {
                    String code = QqStore.newCode(db, config.appId, player, false, now);
                    assertTrue(QqStore.consume(db, config.appId, false, code, "mock_user", now, admin -> false)
                        .contains("已绑定"));
                    return null;
                });

                ExecutionException denied = assertThrows(ExecutionException.class,
                    () -> service.test(player.toString(), () -> checks.incrementAndGet() < 3).get(8, TimeUnit.SECONDS));
                assertTrue(denied.getCause() instanceof SecurityException);
                assertTrue(transport.sent.isEmpty());
                assertEquals(0L, writer.execute(db -> count(db, "SELECT COUNT(*) FROM qq_dispatch")).longValue());
                assertEquals(1L, writer.execute(db -> count(db,
                    "SELECT COUNT(*) FROM audit_events WHERE action='qq_test' AND result='failed'")).longValue());

                QqService.TestResult attempt = service.test(player.toString()).get(8, TimeUnit.SECONDS);
                assertEquals("DELIVERY_UNKNOWN", attempt.state);
                assertEquals("mock_user", transport.waitForMessage().target.openId);
                assertEquals(1L, writer.execute(db -> count(db, "SELECT COUNT(*) FROM qq_dispatch")).longValue());
            }
        }
    }

    @Test
    void cancelledAccountCannotPublishItsGatewayAfterStorageFinishes() throws Exception {
        long now = 1770000100000L;
        LocalTransport original = new LocalTransport();
        BlockingQueue<String> builtAccounts = new LinkedBlockingQueue<>();
        QqConfig accountA = QqStoreTest.config(QqConfig.Route.PRIVATE_ONLY);
        QqConfig accountB = new QqConfig(true, "5678", "other_test_secret", "测试服", QqConfig.Route.PRIVATE_ONLY,
            600, 0, true, 20, 10, EnumSet.of(ELECTRIC_POWER_LOSS), 30);
        AtomicBoolean watchCancellation = new AtomicBoolean();
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("config.db"))) {
            QqService.Storage writer = new QqService.Storage() {
                @Override
                public <T> T execute(QqStore.Transaction<T> task) throws Exception {
                    T result;
                    boolean pause;
                    synchronized (c) {
                        result = task.run(c);
                        pause = watchCancellation.get()
                            && count(c, "SELECT COUNT(*) FROM qq_batches WHERE phase='CANCELLED'") == 1
                            && watchCancellation.compareAndSet(true, false);
                    }
                    if (pause) {
                        committed.countDown();
                        if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("回退配置未及时到达");
                    }
                    return result;
                }
            };
            try (QqService service = new QqService(writer, Collections::emptySet, (db, machine, kind, at) -> false,
                admin -> true, () -> now,
                config -> {
                    builtAccounts.add(config.appId);
                    return original;
                })) {
                service.fenceConfiguration(accountA);
                assertTrue(service.configure(accountA).get(8, TimeUnit.SECONDS));
                assertNotNull(original.listeners.poll(8, TimeUnit.SECONDS));
                synchronized (c) {
                    service.recordFault(c, new QqFault(1, UUID.randomUUID(), "原账号故障", 0, 0, 64, 0,
                        ELECTRIC_POWER_LOSS, STARTED, now));
                }
                service.fenceConfiguration(accountB);
                // 在数据库事务已提交、QQ 工作线程尚未发布账号 B 时接受回退。
                watchCancellation.set(true);
                var obsolete = service.configure(accountB);
                try {
                    assertTrue(committed.await(8, TimeUnit.SECONDS));
                    service.fenceConfiguration(accountA);
                } finally {
                    release.countDown();
                }
                assertFalse(obsolete.get(8, TimeUnit.SECONDS));
                synchronized (c) {
                    service.recordFault(c, new QqFault(2, UUID.randomUUID(), "等待回退", 0, 0, 64, 0,
                        ELECTRIC_POWER_LOSS, STARTED, now));
                    assertEquals(0, count(c, "SELECT COUNT(*) FROM qq_faults WHERE incident_id=2"));
                }
                assertTrue(service.configure(accountA).get(8, TimeUnit.SECONDS));
                assertEquals(Collections.singletonList(accountA.appId), new ArrayList<>(builtAccounts));
                synchronized (c) {
                    service.recordFault(c, new QqFault(3, UUID.randomUUID(), "回退已应用", 0, 0, 64, 0,
                        ELECTRIC_POWER_LOSS, STARTED, now));
                    assertEquals(1, count(c, "SELECT COUNT(*) FROM qq_faults WHERE incident_id=3 AND app='1234'"));
                }
            }
        }
    }

    @Test
    void startupRetiresOtherAccountsAndSupersededDisableStillCancelsQueuedFaults() throws Exception {
        long now = 1770000100000L;
        QqConfig accountA = QqStoreTest.config(QqConfig.Route.PRIVATE_ONLY);
        QqConfig accountB = new QqConfig(true, "5678", "other_test_secret", "测试服", QqConfig.Route.PRIVATE_ONLY,
            600, 10, true, 20, 10, EnumSet.of(ELECTRIC_POWER_LOSS), 30);
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("restart.db"))) {
            QqService.Storage writer = serialized(c);
            writer.execute(db -> {
                QqStore.initialize(db);
                QqStore.recordFault(db, accountA, fault(1, now), now);
                QqStore.recordFault(db, accountB, fault(2, now), now);
                return null;
            });
            try (QqService service = new QqService(writer, Collections::emptySet, (db, machine, kind, at) -> false,
                admin -> true, () -> now, ignored -> new LocalTransport())) {
                service.fenceConfiguration(accountB);
                assertTrue(service.configure(accountB).get(8, TimeUnit.SECONDS));
                assertEquals(1L, writer.execute(db -> count(db,
                    "SELECT COUNT(*) FROM qq_batches WHERE app='1234' AND phase='CANCELLED'")).longValue());
                assertEquals(1L, writer.execute(db -> count(db,
                    "SELECT COUNT(*) FROM qq_batches WHERE app='5678' AND phase='COLLECTING'")).longValue());
                service.fenceConfiguration(QqConfig.disabled());
                service.fenceConfiguration(accountB);
                assertTrue(service.configure(accountB).get(8, TimeUnit.SECONDS));
                assertEquals(1L, writer.execute(db -> count(db,
                    "SELECT COUNT(*) FROM qq_batches WHERE app='5678' AND phase='CANCELLED'")).longValue());
            }
        }
    }

    @Test
    void waitsForKnownInFlightResultWhileAcceptingFinalFaultWrites() throws Exception {
        AtomicLong now = new AtomicLong(1770000100000L);
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch response = new CountDownLatch(1);
        QqConfig config = QqStoreTest.config(QqConfig.Route.PRIVATE_ONLY);
        UUID player = UUID.randomUUID();
        LocalTransport transport = new LocalTransport() {
            @Override
            public SendResult send(Target target, String content, String replyTo, long at, boolean markdown) {
                sending.countDown();
                try {
                    if (!response.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("未收到测试响应");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return super.send(target, content, replyTo, at, markdown);
            }
        };
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("stopping.db"))) {
            QqService.Storage writer = serialized(c);
            try (QqService service = new QqService(writer, () -> Collections.singleton(player),
                (db, machine, kind, at) -> false, admin -> true, now::get, ignored -> transport)) {
                service.fenceConfiguration(config);
                assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
                writer.execute(db -> {
                    String code = QqStore.newCode(db, config.appId, player, false, now.get());
                    assertTrue(QqStore.consume(db, config.appId, false, code, "mock_user", now.get(), admin -> false)
                        .contains("已绑定"));
                    service.recordFault(db, fault(1, now.get()));
                    return null;
                });
                now.addAndGet(10001);
                try {
                    assertTrue(sending.await(8, TimeUnit.SECONDS));
                    var stopped = service.stop();
                    assertFalse(stopped.isDone());
                    writer.execute(db -> {
                        service.recordFault(db, fault(2, now.get()));
                        return null;
                    });
                    response.countDown();
                    stopped.get(8, TimeUnit.SECONDS);
                    assertEquals("SENT", QqStore.deliveries(c, 1).get(0).status);
                    assertEquals("COLLECTING", QqStore.deliveries(c, 2).get(0).status);
                    assertEquals(1, count(c, "SELECT COUNT(*) FROM qq_dispatch"));
                } finally {
                    response.countDown();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stoppingReleasesACommittedClaimThatNeverReachedTheTransport(boolean claimResultLost) throws Exception {
        AtomicLong now = new AtomicLong(1770000100000L);
        AtomicBoolean failClaim = new AtomicBoolean(true);
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch reportTimeout = new CountDownLatch(1);
        QqConfig config = QqStoreTest.config(QqConfig.Route.PRIVATE_ONLY);
        UUID player = UUID.randomUUID();
        LocalTransport transport = new LocalTransport();
        try (Connection c = QqStoreTest.openDatabase(directory.resolve("claim.db"))) {
            QqService.Storage serialized = serialized(c);
            QqService.Storage writer = new QqService.Storage() {
                @Override
                public <T> T execute(QqStore.Transaction<T> task) throws Exception {
                    T result = serialized.execute(task);
                    if (result instanceof QqStore.Work && failClaim.compareAndSet(true, false)) {
                        committed.countDown();
                        if (!reportTimeout.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("未收到停服信号");
                        if (claimResultLost) throw new SQLTimeoutException("领取结果未及时返回");
                    }
                    return result;
                }
            };
            try (QqService service = new QqService(writer, () -> Collections.singleton(player),
                (db, machine, kind, at) -> false, admin -> true, now::get, ignored -> transport)) {
                service.fenceConfiguration(config);
                assertTrue(service.configure(config).get(8, TimeUnit.SECONDS));
                writer.execute(db -> {
                    String code = QqStore.newCode(db, config.appId, player, false, now.get());
                    QqStore.consume(db, config.appId, false, code, "mock_user", now.get(), admin -> false);
                    service.recordFault(db, fault(1, now.get()));
                    return null;
                });
                now.addAndGet(10001);
                try {
                    assertTrue(committed.await(8, TimeUnit.SECONDS));
                    var stopped = service.stop();
                    reportTimeout.countDown();
                    stopped.get(8, TimeUnit.SECONDS);
                    assertTrue(transport.sent.isEmpty());
                    assertEquals("PENDING", QqStore.deliveries(c, 1).get(0).status);
                    assertEquals(0, count(c, "SELECT COUNT(*) FROM qq_dispatch"));
                } finally {
                    reportTimeout.countDown();
                }
            }
        }
    }

    private static QqService.Storage serialized(Connection connection) {
        return new QqService.Storage() {
            @Override
            public synchronized <T> T execute(QqStore.Transaction<T> task) throws Exception {
                return task.run(connection);
            }
        };
    }

    private static QqFault fault(long id, long now) {
        return new QqFault(id, UUID.randomUUID(), "测试研磨机", 0, 0, 64, 0, ELECTRIC_POWER_LOSS, STARTED, now);
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (var query = c.createStatement(); var rows = query.executeQuery(sql)) {
            return rows.getLong(1);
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

    private static class LocalTransport implements QqTransport {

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
        public SendResult send(Target target, String content, String replyTo, long now, boolean markdown) {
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
