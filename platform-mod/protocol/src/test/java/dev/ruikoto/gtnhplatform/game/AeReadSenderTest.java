package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Entry;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

final class AeReadSenderTest {

    private static final Source SOURCE = GameProtocolTest.SOURCE;
    private static final UUID NETWORK = new UUID(0, 31);
    private static final UUID GRID = new UUID(0, 32);
    private static final UUID PLAYER = new UUID(0, 33);

    @TempDir Path temp;

    @Test
    void enrollmentRejectsOldBootAndUnscopedLocations() {
        JsonObject config = configuration(System.currentTimeMillis() + 60_000);
        AeReadEnrollment enrollment = parse(config);
        assertEquals(2, enrollment.network.generation);
        assertEquals(9, enrollment.topologyRevision);
        assertEquals(Collections.singleton(PLAYER), enrollment.readers);
        assertEquals(-1, enrollment.dimension);
        config.addProperty("bootId", new UUID(0, 42).toString());
        assertThrows(IllegalArgumentException.class, () -> parse(config));
        config.addProperty("bootId", SOURCE.bootId.toString());
        config.getAsJsonArray("enrollments").get(0).getAsJsonObject().addProperty("accessPoint", "-1:8:301:32");
        assertThrows(IllegalArgumentException.class, () -> parse(config));
    }

    @Test
    void detachedWirePreservesExactItemsAndClearsUnavailability() {
        long now = System.currentTimeMillis();
        AeReadEnrollment enrollment = parse(configuration(now + 60_000));
        Snapshot snapshot = new Snapshot(enrollment.network, now, true, Arrays.asList(
            new Entry("Example:Exact", Unit.ITEM, 0, null, Long.MAX_VALUE, true),
            new Entry("molten.solderingalloy", Unit.MILLIBUCKET, null, null, 123456, false)));
        JsonObject ready = GameProtocol.parse(AeReadSender.encode(enrollment, 7, now, Collections.singletonList(PLAYER), snapshot));
        assertEquals("ready", ready.get("status").getAsString());
        assertEquals("7", ready.get("sequence").getAsString());
        assertEquals("2", ready.get("generation").getAsString());
        assertEquals(PLAYER.toString(), ready.getAsJsonArray("readers").get(0).getAsString());
        JsonArray items = ready.getAsJsonArray("items");
        assertEquals(Long.toString(Long.MAX_VALUE), items.get(0).getAsJsonObject().get("quantity").getAsString());
        assertTrue(items.get(0).getAsJsonObject().get("craftable").getAsBoolean());
        assertTrue(items.get(1).getAsJsonObject().get("metadata").isJsonNull());
        assertEquals("mB", items.get(1).getAsJsonObject().get("unit").getAsString());
        JsonObject unavailable = GameProtocol.parse(AeReadSender.encode(enrollment, 8, now, Collections.singletonList(PLAYER), null));
        assertEquals("unavailable", unavailable.get("status").getAsString());
        assertEquals(0, unavailable.getAsJsonArray("readers").size());
        assertEquals(0, unavailable.getAsJsonArray("items").size());
    }

    @Test
    void publisherAcceptsOnlyCurrentPolicyAndUsesTheDedicatedWorker() throws Exception {
        Path config = temp.resolve("ae.json");
        Files.write(config, GameProtocol.encode(configuration(System.currentTimeMillis() + 60_000)));
        AtomicBoolean connected = new AtomicBoolean();
        BlockingQueue<JsonObject> sent = new LinkedBlockingQueue<>();
        Thread caller = Thread.currentThread();
        try (AeReadSender sender = new AeReadSender(SOURCE, config, (route, body, compressed) -> {
            assertEquals(WireClient.Route.AE_READ_SNAPSHOT, route);
            assertFalse(compressed);
            assertFalse(caller == Thread.currentThread());
            sent.add(GameProtocol.parse(body));
            return new WireClient.Response(204, new byte[0]);
        }, connected::get, ignored -> {})) {
            AeReadEnrollment approved = parse(configuration(System.currentTimeMillis() + 60_000));
            assertTrue(sender.enrollments().isEmpty());
            assertFalse(sender.offer(approved, Collections.emptyList(), null, System.currentTimeMillis()));
            connected.set(true);
            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            List<AeReadEnrollment> current;
            while ((current = sender.enrollments()).isEmpty() && System.nanoTime() < stop) Thread.sleep(10);
            AeReadEnrollment enrollment = current.get(0);
            long now = System.currentTimeMillis();
            Snapshot sample = new Snapshot(enrollment.network, now, true, Collections.emptyList());
            assertFalse(sender.offer(enrollment, Collections.singletonList(new UUID(0, 51)), sample, now));
            assertTrue(sender.offer(enrollment, Collections.singletonList(PLAYER), sample, now));
            assertEquals("ready", sent.poll(5, TimeUnit.SECONDS).get("status").getAsString());
            assertTrue(sender.offer(enrollment, Collections.emptyList(), null, System.currentTimeMillis()));
            assertEquals("unavailable", sent.poll(5, TimeUnit.SECONDS).get("status").getAsString());
        }
    }

    @Test
    void discoveryDoesNotProduceAReportEvenWithValidEnrollmentAndInventory() {
        long now = System.currentTimeMillis();
        JsonObject discovery = configuration(now + 60_000);
        JsonObject row = discovery.getAsJsonArray("enrollments").get(0).getAsJsonObject();
        row.addProperty("discoverIdentity", true);
        AeReadEnrollment candidate = parse(discovery);
        assertTrue(candidate.discoverIdentity);
        try (AeReadSender sender = new AeReadSender(SOURCE, temp.resolve("ae.json"), (route, body, compressed) -> {
            throw new AssertionError("身份发现不得访问游戏 API");
        }, () -> true, ignored -> {})) {
            Snapshot sample = new Snapshot(candidate.network, now, true, Collections.emptyList());
            assertFalse(sender.offer(candidate, Collections.singletonList(PLAYER), sample, now));
            assertFalse(sender.offer(candidate, Collections.emptyList(), null, now));
        }
        row.addProperty("discoverIdentity", "true");
        assertThrows(IllegalArgumentException.class, () -> parse(discovery));
    }

    private static AeReadEnrollment parse(JsonObject config) {
        return AeReadEnrollment.parse(GameProtocol.encode(config), SOURCE).get(0);
    }

    private static JsonObject configuration(long expiresAt) {
        JsonObject source = new JsonObject();
        source.addProperty("protocolVersion", 1);
        source.addProperty("serverId", SOURCE.serverId);
        source.addProperty("worldId", SOURCE.worldId.toString());
        source.addProperty("bootId", SOURCE.bootId.toString());
        source.addProperty("gameBuildId", SOURCE.gameBuildId);
        JsonObject row = new JsonObject();
        row.addProperty("networkId", NETWORK.toString());
        row.addProperty("gridId", GRID.toString());
        row.addProperty("generation", "2");
        row.addProperty("accessPoint", "-1:8:64:32");
        row.addProperty("policyRevision", "policy-1");
        row.addProperty("topologyRevision", "9");
        row.addProperty("expiresAt", expiresAt);
        JsonArray readers = new JsonArray();
        readers.add(PLAYER.toString());
        row.add("readers", readers);
        JsonArray enrollments = new JsonArray();
        enrollments.add(row);
        source.add("enrollments", enrollments);
        return source;
    }
}
