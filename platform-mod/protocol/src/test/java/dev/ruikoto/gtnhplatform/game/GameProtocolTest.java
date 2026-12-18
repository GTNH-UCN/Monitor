package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Activity;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Availability;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Coverage;
import dev.ruikoto.gtnhplatform.game.GameProtocol.EnergyKind;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Snapshot;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

final class GameProtocolTest {

    static final Path FIXTURES = Paths.get(System.getProperty("gtnh.game.contracts"), "fixtures");
    static final UUID BOOT = UUID.fromString("20000000-0000-4000-8000-000000000001");
    static final UUID WORLD = UUID.fromString("10000000-0000-4000-8000-000000000001");
    static final UUID A = UUID.fromString("30000000-0000-4000-8000-000000000001");
    static final UUID B = UUID.fromString("30000000-0000-4000-8000-000000000002");
    static final Source SOURCE = new Source("monitor-fixture", WORLD, BOOT, "fixture-292");
    static final long TIME = 1797552000000L;

    @Test
    void javaHelloMatchesSharedFixture() throws Exception {
        byte[] encoded = GameProtocol.hello(SOURCE, 0, TIME, true, null, null, false);
        assertEquals(GameProtocolTest.fixture("hello-a.json"), GameProtocol.parse(encoded));
        GameProtocol.requireHello(Files.readAllBytes(FIXTURES.resolve("hello-ready-a.json")), BOOT);
    }

    @Test
    void javaBatchMatchesSharedFixture() throws Exception {
        Frame frame = new Frame(0, 30, TIME + 1500, Arrays.asList(new Coverage(A, 0, 20), new Coverage(B, 10, 30)),
            Arrays.asList(snapshot(A, 2, 20, 10L), snapshot(B, 2, 30, 20L)),
            Collections.emptyList(), Collections.emptyList());
        assertEquals(fixture("batch-a2.json"), GameProtocol.parse(GameProtocol.batch(SOURCE, 2, frame)));
    }

    @Test
    void ackMustIdentifyExactPersistedBatch() throws Exception {
        byte[] receipt = Files.readAllBytes(FIXTURES.resolve("ack-a2.json"));
        GameProtocol.requireAck(receipt, BOOT, 2);
        assertThrows(IllegalArgumentException.class, () -> GameProtocol.requireAck(receipt, BOOT, 1));
        JsonObject wrongType = GameProtocol.parse(receipt);
        wrongType.addProperty("batchSeq", 2);
        assertThrows(IllegalArgumentException.class, () -> GameProtocol.requireAck(GameProtocol.encode(wrongType), BOOT, 2));
        JsonObject missingRange = GameProtocol.parse(receipt);
        missingRange.remove("missing");
        byte[] noRanges = GameProtocol.encode(missingRange);
        assertThrows(IllegalArgumentException.class, () -> GameProtocol.requireAck(noRanges, BOOT, 2));
    }

    @Test
    void largeIntegersAreStringsAndUnknownValueStaysNull() {
        Frame frame = new Frame(0, 1, TIME, Collections.emptyList(),
            Arrays.asList(snapshot(A, Long.MAX_VALUE, 0, Long.MAX_VALUE), snapshot(B, 1, 1, null)),
            Collections.emptyList(), Collections.emptyList());
        JsonObject document = GameProtocol.parse(GameProtocol.batch(SOURCE, Long.MAX_VALUE, frame));
        assertEquals(Long.toString(Long.MAX_VALUE), document.getAsJsonPrimitive("batchSeq").getAsString());
        assertTrue(document.getAsJsonPrimitive("batchSeq").isString());
        assertTrue(document.getAsJsonArray("events").get(1).getAsJsonObject().get("energyPerTick").isJsonNull());
        assertThrows(IllegalArgumentException.class, () -> new Coverage(A, 9, 9));
    }

    static JsonObject fixture(String name) throws Exception {
        return GameProtocol.parse(Files.readAllBytes(FIXTURES.resolve(name)));
    }

    static Snapshot snapshot(UUID machine, long sequence, long tick, Long energy) {
        return new Snapshot(machine, sequence, tick, TIME + tick * 50, Availability.LOADED, Activity.RUNNING,
            EnergyKind.CONSUMER, energy, 1, 0, 100, true, true);
    }
}
