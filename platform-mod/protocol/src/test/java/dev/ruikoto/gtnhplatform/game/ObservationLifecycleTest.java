package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Availability;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Snapshot;
import dev.ruikoto.gtnhplatform.game.ObservationLifecycle.Unload;

final class ObservationLifecycleTest {

    @Test
    void onlyNewChunkOrWorldUnloadBreaksTheObservedLoad() {
        Unload previous = new Unload(19, GameProtocolTest.TIME);
        Unload chunk = new Unload(28, GameProtocolTest.TIME + 450);
        Unload world = new Unload(31, GameProtocolTest.TIME + 600);
        assertNull(ObservationLifecycle.pendingUnload(null, previous, null, previous));
        assertSame(chunk, ObservationLifecycle.pendingUnload(null, previous, chunk, previous));
        assertSame(world, ObservationLifecycle.pendingUnload(null, previous, chunk, world));
        assertNull(ObservationLifecycle.pendingUnload(chunk, world, chunk, world));
    }

    @Test
    void initialDelayedAndDroppedDirectoryEntriesCanBeSentAgain() {
        assertTrue(ObservationLifecycle.directoryDue(-1, 10));
        assertFalse(ObservationLifecycle.directoryDue(10, 1209));
        assertTrue(ObservationLifecycle.directoryDue(10, 1210));
        assertTrue(ObservationLifecycle.directoryDue(-1, 1209));
    }

    @Test
    void removalRequiresTheSameLoadAndIdentityAndAnEmptyPositionAfterInvalidation() {
        assertFalse(ObservationLifecycle.confirmedRemoval(false, true, true, true));
        assertFalse(ObservationLifecycle.confirmedRemoval(true, false, true, true));
        assertFalse(ObservationLifecycle.confirmedRemoval(true, true, false, true));
        assertFalse(ObservationLifecycle.confirmedRemoval(true, true, true, false));
        assertTrue(ObservationLifecycle.confirmedRemoval(true, true, true, true));
    }

    @Test
    void unavailableSnapshotsCarryTheExplicitTimeWithNoEnergyEstimate() {
        assertUnavailableSnapshot(Availability.UNLOADED, "unloaded");
        assertUnavailableSnapshot(Availability.REMOVED, "removed");
    }

    private static void assertUnavailableSnapshot(Availability availability, String expected) {
        long time = GameProtocolTest.TIME + 450;
        Snapshot snapshot = ObservationLifecycle.unavailableSnapshot(GameProtocolTest.A, 9, 28, time, availability);
        Frame delayed = new Frame(28, 60, GameProtocolTest.TIME + 2000, Collections.emptyList(),
            Collections.singletonList(snapshot), Collections.emptyList(), Collections.emptyList());
        JsonObject wire = GameProtocol.parse(GameProtocol.batch(GameProtocolTest.SOURCE, 4, delayed))
            .getAsJsonArray("events").get(0).getAsJsonObject();
        assertEquals(expected, wire.get("availability").getAsString());
        assertEquals("28", wire.get("gameTick").getAsString());
        assertEquals(time, wire.get("observedAt").getAsLong());
        assertTrue(wire.get("energyPerTick").isJsonNull());
        assertTrue(wire.get("enabled").isJsonNull());
    }
}
