package dev.ruikoto.gtnhplatform.game;

import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.BOOT;
import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.SOURCE;
import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.TIME;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;

final class CaptureSenderTest {

    @Test
    @Timeout(10)
    void lostReceiptReplaysSameBatchWhileGameContinuesAndReportsOverflow() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        CountDownLatch firstBatch = new CountDownLatch(1);
        CountDownLatch unplugged = new CountDownLatch(1);
        CountDownLatch gapReceived = new CountDownLatch(1);
        Thread gameThread = Thread.currentThread();
        List<byte[]> requests = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger handshakes = new AtomicInteger();
        CaptureSender.Transport transport = (route, body, gzip) -> {
            assertNotEquals(gameThread, Thread.currentThread());
            if (route == WireClient.Route.HELLO) {
                assertFalse(gzip);
                int count = handshakes.incrementAndGet();
                assertEquals(count == 1 ? "start" : "observe", GameProtocol.parse(body).get("purpose").getAsString());
                return new WireClient.Response(200, hello);
            }
            if (route == WireClient.Route.IDENTITIES) {
                return new WireClient.Response(200, identities);
            }
            assertTrue(gzip);
            requests.add(body.clone());
            if (requests.size() == 1) {
                firstBatch.countDown();
                await(unplugged);
                throw new IOException("synthetic lost acknowledgement");
            }
            JsonObject batch = GameProtocol.parse(body);
            if (!batch.getAsJsonArray("gaps").isEmpty()) {
                JsonObject gap = batch.getAsJsonArray("gaps").get(0).getAsJsonObject();
                assertEquals("3", gap.get("tickFrom").getAsString());
                assertEquals("4", gap.get("tickTo").getAsString());
                gapReceived.countDown();
            }
            return acknowledgement(batch);
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 2, 1, false, ignored -> {})) {
            assertTrue(sender.offer(frame(0)));
            assertTrue(firstBatch.await(3, TimeUnit.SECONDS));
            // 通信线程仍卡在未返回的响应，游戏线程可以立即写满有界队列。
            long start = System.nanoTime();
            assertTrue(sender.offer(frame(1)));
            assertTrue(sender.offer(frame(2)));
            assertFalse(sender.offer(frame(3)));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofMillis(500)) < 0);
            unplugged.countDown();
            assertTrue(gapReceived.await(5, TimeUnit.SECONDS));
            assertEquals(5, requests.size());
            assertArrayEquals(requests.get(0), requests.get(3));
            assertEquals(2, handshakes.get());
            assertEquals(1, sender.droppedFrames());
            assertEquals(1, sender.failedAttempts());
        }
    }

    @Test
    @Timeout(8)
    void reportsSeparatedLostFramesWithoutErasingAcceptedTicksBetweenThem() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        BlockingQueue<JsonObject> entered = new LinkedBlockingQueue<>();
        BlockingQueue<Boolean> release = new LinkedBlockingQueue<>();
        CaptureSender.Transport transport = (route, body, gzip) -> {
            if (route == WireClient.Route.HELLO) return new WireClient.Response(200, hello);
            if (route == WireClient.Route.IDENTITIES) return new WireClient.Response(200, identities);
            JsonObject batch = GameProtocol.parse(body);
            entered.add(batch);
            try {
                if (release.poll(3, TimeUnit.SECONDS) == null) throw new IOException("测试未释放批次");
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                throw new IOException("测试通信线程被中断", interruption);
            }
            return acknowledgement(batch);
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 1, 1, false, ignored -> {})) {
            assertTrue(sender.offer(frame(0)));
            assertEquals("0", entered.poll(3, TimeUnit.SECONDS).get("tickFrom").getAsString());
            assertTrue(sender.offer(frame(1)));
            assertFalse(sender.offer(frame(2)));
            release.add(true);
            assertEquals("1", entered.poll(3, TimeUnit.SECONDS).get("tickFrom").getAsString());
            assertTrue(sender.offer(frame(3)));
            assertFalse(sender.offer(frame(4)));
            release.add(true);
            assertEquals("3", entered.poll(3, TimeUnit.SECONDS).get("tickFrom").getAsString());
            release.add(true);
            JsonArray gaps = entered.poll(3, TimeUnit.SECONDS).getAsJsonArray("gaps");
            assertEquals(2, gaps.size());
            assertGap(gaps, 0, "2", "3", "overflow");
            assertGap(gaps, 1, "4", "5", "overflow");
            release.add(true);
            assertEquals(2, sender.droppedFrames());
        }
    }

    @Test
    @Timeout(8)
    void capsExactGapReportsAndLabelsTheRemainingWindowUncertain() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockingQueue<JsonArray> reported = new LinkedBlockingQueue<>();
        CaptureSender.Transport transport = (route, body, gzip) -> {
            if (route == WireClient.Route.HELLO) return new WireClient.Response(200, hello);
            if (route == WireClient.Route.IDENTITIES) return new WireClient.Response(200, identities);
            JsonObject batch = GameProtocol.parse(body);
            if (batch.get("tickFrom").getAsString().equals("0")) {
                entered.countDown();
                await(release);
            }
            JsonArray gaps = batch.getAsJsonArray("gaps");
            if (gaps.size() > 0) reported.add(gaps);
            return acknowledgement(batch);
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 1, 1, false, ignored -> {})) {
            assertTrue(sender.offer(frame(0)));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(sender.offer(frame(1)));
            for (int tick = 2; tick <= 132; tick += 2) assertFalse(sender.offer(frame(tick)));
            release.countDown();
            JsonArray gaps = reported.poll(3, TimeUnit.SECONDS);
            assertEquals(65, gaps.size());
            for (int i = 0; i < 64; i++) {
                long start = 2 + 2L * i;
                assertGap(gaps, i, Long.toString(start), Long.toString(start + 1), "overflow");
            }
            assertGap(gaps, 64, "130", "133", "overflow_uncertain");
            assertEquals(66, sender.droppedFrames());
        }
    }

    @Test
    @Timeout(8)
    void requeuesOriginalGapWhenItsRetryIsEvicted() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstGap = new CountDownLatch(1);
        CountDownLatch releaseGap = new CountDownLatch(1);
        AtomicInteger retry = new AtomicInteger();
        AtomicInteger gapsSent = new AtomicInteger();
        BlockingQueue<JsonArray> reported = new LinkedBlockingQueue<>();
        CaptureSender.Transport transport = (route, body, gzip) -> {
            if (route == WireClient.Route.HELLO) return new WireClient.Response(200, hello);
            if (route == WireClient.Route.IDENTITIES) return new WireClient.Response(200, identities);
            JsonObject batch = GameProtocol.parse(body);
            JsonArray gaps = batch.getAsJsonArray("gaps");
            if (batch.get("tickFrom").getAsString().equals("0")) {
                entered.countDown();
                await(release);
            } else if (gaps.size() > 0) {
                if (gapsSent.incrementAndGet() == 1) {
                    firstGap.countDown();
                    await(releaseGap);
                    throw new IOException("模拟缺口上报响应丢失");
                }
                reported.add(gaps);
            } else if (batch.get("tickFrom").getAsString().equals("3") && retry.incrementAndGet() <= 2) {
                throw new IOException("模拟后续批次响应丢失");
            }
            return acknowledgement(batch);
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 1, 1, false, ignored -> {})) {
            assertTrue(sender.offer(frame(0)));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(sender.offer(frame(1)));
            assertFalse(sender.offer(frame(2)));
            release.countDown();
            assertTrue(firstGap.await(3, TimeUnit.SECONDS));
            assertTrue(sender.offer(frame(3)));
            releaseGap.countDown();
            JsonArray gaps = reported.poll(4, TimeUnit.SECONDS);
            assertEquals(1, gaps.size());
            assertGap(gaps, 0, "2", "3", "overflow");
            assertEquals(1, sender.droppedFrames());
            assertEquals(3, sender.failedAttempts());
        }
    }

    @Test
    @Timeout(5)
    void unexpectedBatchAckStopsWithoutTreatingItAsPersisted() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        CountDownLatch stopped = new CountDownLatch(1);
        CaptureSender.Transport transport = (route, body, gzip) -> {
            if (route == WireClient.Route.HELLO) {
                return new WireClient.Response(200, hello);
            }
            if (route == WireClient.Route.IDENTITIES) {
                return new WireClient.Response(200, identities);
            }
            JsonObject batch = GameProtocol.parse(body);
            batch.addProperty("batchSeq", "99");
            return acknowledgement(batch);
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 2, 2, false, ignored -> stopped.countDown())) {
            assertTrue(sender.offer(frame(1)));
            assertTrue(stopped.await(3, TimeUnit.SECONDS));
            assertEquals(0, sender.acknowledgedBatches());
            assertEquals(1, sender.failedAttempts());
        }
    }

    @Test
    @Timeout(5)
    void keepsBufferedFramesAndBlocksControlUntilCompleteIdentityRecovery() throws Exception {
        byte[] hello = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("hello-ready-a.json"));
        byte[] identities = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        AtomicInteger pages = new AtomicInteger();
        CountDownLatch waitingForIdentity = new CountDownLatch(1);
        CountDownLatch releaseIdentity = new CountDownLatch(1);
        CountDownLatch batch = new CountDownLatch(1);
        CaptureSender.Transport transport = (route, body, gzip) -> {
            if (route == WireClient.Route.HELLO) {
                return new WireClient.Response(200, hello);
            }
            if (route == WireClient.Route.IDENTITIES) {
                if (pages.incrementAndGet() == 1) {
                    return new WireClient.Response(503, new byte[0]);
                }
                waitingForIdentity.countDown();
                await(releaseIdentity);
                return new WireClient.Response(200, identities);
            }
            batch.countDown();
            return acknowledgement(GameProtocol.parse(body));
        };
        try (CaptureSender sender = new CaptureSender(SOURCE, null, null, transport, 2, 1, true, ignored -> {})) {
            assertTrue(waitingForIdentity.await(3, TimeUnit.SECONDS));
            assertFalse(sender.connected());
            assertTrue(sender.offer(frame(0)));
            assertEquals(1, batch.getCount());
            releaseIdentity.countDown();
            assertTrue(batch.await(2, TimeUnit.SECONDS));
            assertTrue(sender.connected());
            assertEquals(2, pages.get());
        }
    }

    private static Frame frame(long from) {
        return new Frame(from, from + 1, TIME + from * 50, Collections.emptyList(), Collections.emptyList(),
            Collections.emptyList(), Collections.emptyList());
    }

    private static void assertGap(JsonArray gaps, int index, String from, String to, String reason) {
        JsonObject gap = gaps.get(index).getAsJsonObject();
        assertEquals(from, gap.get("tickFrom").getAsString());
        assertEquals(to, gap.get("tickTo").getAsString());
        assertEquals(reason, gap.get("reason").getAsString());
    }

    static WireClient.Response acknowledgement(JsonObject batch) {
        JsonObject reply = new JsonObject();
        reply.addProperty("protocolVersion", 1);
        reply.addProperty("bootId", BOOT.toString());
        reply.addProperty("batchSeq", batch.get("batchSeq").getAsString());
        reply.addProperty("disposition", "accepted");
        reply.add("missing", new JsonArray());
        return new WireClient.Response(200, GameProtocol.encode(reply));
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                throw new IOException("测试未释放阻塞的响应");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("测试通信线程被中断", ex);
        }
    }
}
