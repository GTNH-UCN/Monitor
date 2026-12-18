package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Entry;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Grant;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Network;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

final class AeInventoryReadTest {

    private static final long TIME = GameProtocolTest.TIME;
    private static final UUID NETWORK = new UUID(0, 1);
    private static final UUID GRID = new UUID(0, 2);
    private static final UUID PLAYER = new UUID(0, 3);
    private static final UUID OTHER = new UUID(0, 4);
    private static final Source SOURCE = GameProtocolTest.SOURCE;
    private static final Network CURRENT = new Network(SOURCE, NETWORK, "fixture-anchor", GRID, 7);
    private static final Grant ALLOWED = new Grant(CURRENT, PLAYER, TIME - 100, TIME + 100);
    private static final Snapshot FRESH = new Snapshot(CURRENT, TIME - 1, true, Collections.emptyList());
    private static final Supplier<UUID> UNEXPECTED_GRID_READ = () -> {
        throw new AssertionError("拒绝的读取不得访问网格观察");
    };
    private final AeInventoryRead enabled = new AeInventoryRead(true);

    @Test
    void disabledOrMissingOnlinePermissionDoesNotReadTheGrid() {
        assertFalse(new AeInventoryRead().read(CURRENT, PLAYER, ALLOWED, FRESH, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, null, FRESH, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, null, ALLOWED, FRESH, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, OTHER, ALLOWED, FRESH, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, FRESH, ALLOWED.expiresAt, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, FRESH, ALLOWED.issuedAt - 1, UNEXPECTED_GRID_READ).isPresent());
    }

    @Test
    void anOldGenerationCannotReuseMatchingGrantAndSnapshotAfterTheGridChanges() {
        List<Network> mismatched = Arrays.asList(
            new Network(SOURCE, OTHER, CURRENT.accessPoint, GRID, 7),
            new Network(SOURCE, NETWORK, "other-anchor", GRID, 7),
            new Network(SOURCE, NETWORK, CURRENT.accessPoint, OTHER, 7),
            new Network(SOURCE, NETWORK, CURRENT.accessPoint, GRID, 8),
            new Network(new Source("other-server", SOURCE.worldId, SOURCE.bootId, SOURCE.gameBuildId),
                NETWORK, CURRENT.accessPoint, GRID, 7),
            new Network(new Source(SOURCE.serverId, OTHER, SOURCE.bootId, SOURCE.gameBuildId),
                NETWORK, CURRENT.accessPoint, GRID, 7),
            new Network(new Source(SOURCE.serverId, SOURCE.worldId, OTHER, SOURCE.gameBuildId),
                NETWORK, CURRENT.accessPoint, GRID, 7),
            new Network(new Source(SOURCE.serverId, SOURCE.worldId, SOURCE.bootId, "other-build"),
                NETWORK, CURRENT.accessPoint, GRID, 7));
        for (Network network : mismatched) {
            assertFalse(enabled.read(network, PLAYER, ALLOWED, FRESH, TIME, UNEXPECTED_GRID_READ).isPresent());
            Snapshot staleScope = new Snapshot(network, TIME - 1, true, Collections.emptyList());
            assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, staleScope, TIME, UNEXPECTED_GRID_READ).isPresent());
        }
    }

    @Test
    void requiresCompleteFreshAndActuallyObservedEvidence() {
        Snapshot incomplete = new Snapshot(CURRENT, TIME, false, Collections.emptyList());
        Snapshot old = new Snapshot(CURRENT, TIME - 60_001, true, Collections.emptyList());
        Snapshot future = new Snapshot(CURRENT, TIME + 1, true, Collections.emptyList());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, null, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, incomplete, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, old, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, future, TIME, UNEXPECTED_GRID_READ).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, FRESH, TIME, null).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, FRESH, TIME, () -> null).isPresent());
        assertFalse(enabled.read(CURRENT, PLAYER, ALLOWED, FRESH, TIME, () -> OTHER).isPresent());

        AtomicInteger reads = new AtomicInteger();
        Snapshot freshLimit = new Snapshot(CURRENT, TIME - 60_000, true, Collections.emptyList());
        assertSame(freshLimit, enabled.read(CURRENT, PLAYER, ALLOWED, freshLimit, TIME, () -> {
            reads.incrementAndGet();
            return GRID;
        }).get());
        assertEquals(1, reads.get());
    }

    @Test
    void evidenceKeepsExactRegistryMetaDigestUnitsAndQuantities() {
        String digest = String.join("", Collections.nCopies(64, "a"));
        Entry item = new Entry("SomeMod:ExactItem", Unit.ITEM, 0, digest, Long.MAX_VALUE);
        Entry fluid = new Entry("molten.solderingalloy", Unit.MILLIBUCKET, null, null, 0);
        List<Entry> supplied = new ArrayList<>(Arrays.asList(item, fluid));
        Snapshot observed = new Snapshot(CURRENT, TIME, true, supplied);
        supplied.clear();
        assertEquals(Arrays.asList(item, fluid), observed.entries);
        assertThrows(UnsupportedOperationException.class, () -> observed.entries.add(fluid));
        assertEquals("SomeMod:ExactItem", observed.entries.get(0).registryId);
        assertEquals(Integer.valueOf(0), observed.entries.get(0).metadata);
        assertEquals(digest, observed.entries.get(0).nbtSha256);
        assertEquals(Long.MAX_VALUE, observed.entries.get(0).quantity);
        assertEquals(Unit.MILLIBUCKET, observed.entries.get(1).unit);
        assertNull(observed.entries.get(1).metadata);
        assertThrows(IllegalArgumentException.class, () -> new Entry("raw", Unit.ITEM, null, null, 1));
        assertThrows(IllegalArgumentException.class, () -> new Entry("fluid", Unit.MILLIBUCKET, 0, null, 1));
        assertThrows(IllegalArgumentException.class, () -> new Entry("raw", Unit.ITEM, 0, "bad", 1));
        assertThrows(IllegalArgumentException.class, () -> new Entry("fluid", Unit.MILLIBUCKET, null, null, -1));
    }
}
