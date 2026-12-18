package dev.ruikoto.gtnhplatform.game;

import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.BOOT;
import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.SOURCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.BindingReporter.Outcome;
import dev.ruikoto.gtnhplatform.game.BindingReporter.Ticket;

final class BindingReporterTest {

    @Test
    @Timeout(4)
    void acceptedReportsOnlySuppliedGameUuidOnBackgroundAndNoRetryAfterLostReceipt() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        Thread game = Thread.currentThread();
        UUID player = new UUID(4, 5);
        try (BindingReporter reporter = new BindingReporter(SOURCE, (route, payload, gzip) -> {
            assertEquals(WireClient.Route.BINDING_REPORT, route);
            assertNotEquals(game, Thread.currentThread());
            assertFalse(gzip);
            JsonObject report = GameProtocol.parse(payload);
            assertEquals(BOOT.toString(), report.get("bootId").getAsString());
            assertEquals(player.toString(), report.get("playerUuid").getAsString());
            assertEquals("QABED5", report.get("challengeCode").getAsString());
            UUID.fromString(report.get("requestId").getAsString());
            if (requests.incrementAndGet() == 1) {
                return new WireClient.Response(204, new byte[0]);
            }
            throw new IOException("synthetic lost receipt");
        }, () -> true)) {
            assertEquals(Outcome.REPORTED, await(reporter.offer(player, "QABED5")));
            assertEquals(Outcome.UNKNOWN, await(reporter.offer(player, "QABED5")));
            assertEquals(2, requests.get());
        }
    }

    @Test
    @Timeout(4)
    void cancelledQueuedTicketIsNotSentAndDisconnectedDoesNotQueue() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch free = new CountDownLatch(1);
        UUID player = new UUID(4, 5);
        try (BindingReporter reporter = new BindingReporter(SOURCE, (route, payload, gzip) -> {
            requests.incrementAndGet();
            entered.countDown();
            try {
                free.await();
            } catch (InterruptedException shutdown) {
                Thread.currentThread().interrupt();
                throw new IOException("test worker stopped", shutdown);
            }
            return new WireClient.Response(204, new byte[0]);
        }, () -> true)) {
            Ticket first = reporter.offer(player, "QABED5");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Ticket cancelled = reporter.offer(player, "ANOTHER9");
            cancelled.cancel();
            free.countDown();
            assertEquals(Outcome.REPORTED, await(first));
            assertEquals(Outcome.CANCELLED, cancelled.outcome());
            Ticket fence = reporter.offer(player, "LATEST9");
            assertEquals(Outcome.REPORTED, await(fence));
            assertEquals(2, requests.get());
        }
        try (BindingReporter unavailable = new BindingReporter(SOURCE, (route, payload, gzip) -> {
            throw new AssertionError("unavailable receiver should not see the request");
        }, () -> false)) {
            assertNull(unavailable.offer(player, "VALID99"));
            assertThrows(IllegalArgumentException.class, () -> unavailable.offer(player, "invalid-code"));
        }
    }

    private static Outcome await(Ticket ticket) throws InterruptedException {
        for (int i = 0; i < 100 && ticket.outcome() == null; i++) {
            Thread.sleep(10);
        }
        return ticket.outcome();
    }
}
