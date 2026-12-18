package dev.ruikoto.gtnhplatform.simulator.ae;

import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Interruption.CONSUMED_BEFORE_SUBMIT;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Interruption.NONE;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Interruption.SUBMITTED_WITHOUT_RECEIPT;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.State.ACCEPTED;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.State.COMPLETED;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.State.STORED;
import static dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.State.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Item;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Network;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Order;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Pattern;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Permit;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Player;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Result;

final class SimulatedAeTest {

    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1797552000000L), ZoneOffset.UTC);
    private static final UUID ACCOUNT = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID PLAYER = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID ORDER = UUID.fromString("30000000-0000-4000-8000-000000000001");
    private static final UUID INTENT = UUID.fromString("40000000-0000-4000-8000-000000000001");
    private static final UUID REGISTERED_ID = UUID.fromString("50000000-0000-4000-8000-000000000001");
    private static final UUID BOOT = UUID.fromString("60000000-0000-4000-8000-000000000001");
    private static final Network NETWORK = new Network(REGISTERED_ID, BOOT, 1, "fixture-292");
    private static final Item ITEM = new Item("fixture:iron", 0, null);
    private static final Pattern PATTERN = new Pattern(10, 128, 40);
    private static final long EXPIRES = CLOCK.millis() + 60_000;
    private static final Order REQUEST = order(ORDER, ITEM, 1, EXPIRES);
    private static final Permit PERMIT = new Permit(INTENT, REQUEST);
    @TempDir
    Path journal;
    private SimulatedAe system;

    @BeforeEach
    void setup() throws Exception {
        system = initialize(journal);
    }

    @Test
    void readAndCraftRequireSeparatePermissionsAndExplicitWriteSwitch() throws Exception {
        system.refreshPlayer(ACCOUNT, player(0, true, true, false));
        assertTrue(system.inventory(ACCOUNT, NETWORK).isPresent());
        assertEquals("permission_changed", system.preview(REQUEST).reason());
        system.refreshPlayer(ACCOUNT, player(0, true, false, true));
        assertFalse(system.inventory(ACCOUNT, NETWORK).isPresent());
        assertEquals("preview_only", system.preview(REQUEST).reason());
        assertEquals("write_disabled", system.execute(PERMIT, NONE).reason());
        system.enableWrites(true);
        system.register(NETWORK, Map.of(ITEM, PATTERN), false);
        assertEquals("write_disabled", system.execute(PERMIT, NONE).reason());
        assertEquals(0, system.submissions());
    }

    @Test
    void changingNetworkAndRevokingPermissionsCauseNoSubmission() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        system.register(new Network(REGISTERED_ID, UUID.randomUUID(), 2, "fixture-292"), Map.of(ITEM, PATTERN), true);
        assertEquals("network_changed", system.execute(PERMIT, NONE).reason());
        assertThrows(IllegalArgumentException.class, () -> system.register(NETWORK, Map.of(ITEM, PATTERN), true));
        system.refreshPlayer(ACCOUNT, player(1, true, true, true));
        assertEquals("permission_changed", system.execute(PERMIT, NONE).reason());
        assertEquals(0, system.submissions());
    }

    @Test
    void noSubmissionWithExpiredOfflineChangedPatternOrDifferentNbt() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        Order expired = order(ORDER, ITEM, 1, CLOCK.millis());
        assertEquals("expired", system.execute(new Permit(INTENT, expired), NONE).reason());
        system.refreshPlayer(ACCOUNT, player(0, false, true, true));
        assertEquals("permission_changed", system.execute(PERMIT, NONE).reason());
        system.refreshPlayer(ACCOUNT, player(0, true, true, true));
        system.register(NETWORK, Map.of(ITEM, new Pattern(11, 128, 40)), true);
        assertEquals("pattern_changed", system.execute(PERMIT, NONE).reason());
        system.register(NETWORK, Map.of(ITEM, new Pattern(10, 0, 40)), true);
        assertEquals("insufficient_input", system.execute(PERMIT, NONE).reason());
        system.register(NETWORK, Map.of(ITEM, PATTERN), true);
        Item other = new Item(ITEM.registryId(), ITEM.metadata(), "9".repeat(64));
        assertEquals("pattern_changed", system.execute(new Permit(INTENT, order(ORDER, other, 1, EXPIRES)), NONE).reason());
        assertEquals(0, system.submissions());
    }

    @Test
    void queueIsBoundedAndDuplicatePreviewsDoNotAllocateAnotherSlot() {
        for (int i = 1; i <= 128; i++) {
            assertEquals("preview_only", system.preview(order(new UUID(0, i), ITEM, 1, EXPIRES)).reason());
        }
        assertEquals("preview_only", system.preview(order(new UUID(0, 128), ITEM, 1, EXPIRES)).reason());
        assertEquals("queue_full", system.preview(order(new UUID(0, 129), ITEM, 1, EXPIRES)).reason());
        assertEquals(0, system.submissions());
    }

    @Test
    void sameOrderAcrossTwoExecutorsAndDifferentIntentCannotSubmitTwice() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        SimulatedAe other = initialize(journal);
        other.enableWrites(true);
        other.preview(REQUEST);
        CountDownLatch submit = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<Result> one = threads.submit(() -> {
                submit.await();
                return system.execute(PERMIT, NONE);
            });
            Future<Result> two = threads.submit(() -> {
                submit.await();
                return other.execute(PERMIT, NONE);
            });
            submit.countDown();
            List<Result> results = List.of(one.get(3, TimeUnit.SECONDS), two.get(3, TimeUnit.SECONDS));
            assertTrue(results.stream().anyMatch(result -> result.state() == ACCEPTED));
            assertEquals(1, system.submissions() + other.submissions());
            assertEquals("lease_conflict", system.execute(new Permit(UUID.randomUUID(), REQUEST), NONE).reason());
            assertEquals(ACCEPTED, system.execute(PERMIT, NONE).state());
            assertEquals("lease_conflict", system.execute(new Permit(INTENT, order(ORDER, ITEM, 2, EXPIRES)), NONE).reason());
            assertEquals(1, system.submissions() + other.submissions());
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    void restartAfterConsumptionDoesNotSubmitWithoutEvidence() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        assertEquals(UNKNOWN, system.execute(PERMIT, CONSUMED_BEFORE_SUBMIT).state());
        SimulatedAe restarted = initialize(journal);
        restarted.enableWrites(true);
        restarted.preview(REQUEST);
        assertEquals(UNKNOWN, restarted.execute(PERMIT, NONE).state());
        assertEquals(0, system.submissions() + restarted.submissions());
    }

    @Test
    void lostSubmissionReceiptNeverDispatchesAgainAfterRestart() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        assertEquals(UNKNOWN, system.execute(PERMIT, SUBMITTED_WITHOUT_RECEIPT).state());
        SimulatedAe restarted = initialize(journal);
        restarted.enableWrites(true);
        restarted.preview(REQUEST);
        assertEquals(UNKNOWN, restarted.execute(PERMIT, NONE).state());
        assertEquals(1, system.submissions() + restarted.submissions());
    }

    @Test
    void persistentAcceptanceCompletionAndStockConfirmationDistinguishOutcomes() throws Exception {
        system.enableWrites(true);
        system.preview(REQUEST);
        Result accepted = system.execute(PERMIT, NONE);
        assertEquals(ACCEPTED, accepted.state());
        assertEquals(ACCEPTED, system.observe(PERMIT, false, true).state());
        assertEquals(COMPLETED, system.observe(PERMIT, true, false).state());
        SimulatedAe restarted = initialize(journal);
        assertEquals(COMPLETED, restarted.execute(PERMIT, NONE).state());
        assertEquals(STORED, restarted.observe(PERMIT, false, true).state());
        SimulatedAe reconciled = initialize(journal);
        assertEquals(accepted.craftingId(), reconciled.execute(PERMIT, NONE).craftingId());
        assertEquals(STORED, reconciled.execute(PERMIT, NONE).state());
        assertEquals(1, system.submissions());
    }

    private static SimulatedAe initialize(Path directory) throws Exception {
        SimulatedAe instance = new SimulatedAe(directory, CLOCK);
        instance.refreshPlayer(ACCOUNT, player(0, true, true, true));
        instance.register(NETWORK, Map.of(ITEM, PATTERN), true);
        return instance;
    }

    private static Player player(long authorizationVersion, boolean online, boolean mayRead, boolean mayCraft) {
        return new Player(PLAYER, authorizationVersion, true, online, mayRead, mayCraft, Set.of(REGISTERED_ID));
    }

    private static Order order(UUID id, Item item, long quantity, long expires) {
        return new Order(ACCOUNT, PLAYER, id, 0, 1, NETWORK, item, quantity, 10, expires);
    }
}
