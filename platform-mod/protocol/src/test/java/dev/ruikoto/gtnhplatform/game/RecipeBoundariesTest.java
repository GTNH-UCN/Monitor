package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Activity;
import dev.ruikoto.gtnhplatform.game.ObservationLifecycle.Unload;

final class RecipeBoundariesTest {

    private static final long TIME = GameProtocolTest.TIME;

    @Test
    void repeatedKnownTemplateAndParallelContinueWithLoadedCoverage() {
        RecipeBoundaries boundaries = new RecipeBoundaries();
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 2, 10, TIME, 8, null, null));
        boundaries.sample(GameProtocolTest.A, 10, 8, Activity.IDLE, true);
        boundaries.sample(GameProtocolTest.A, 16, 10, Activity.RUNNING, false);
        assertFalse(boundaries.commit(GameProtocolTest.A, "wire", 2, 18, TIME + 400, 16, null, null));
        assertTrue(boundaries.commit(GameProtocolTest.B, "wire", 2, 18, TIME + 400, 16, null, null));
        boundaries.sample(GameProtocolTest.A, 20, 16, Activity.RUNNING, false);
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 3, 21, TIME + 550, 20, null, null));
        assertTrue(boundaries.commit(GameProtocolTest.A, "plate", 3, 22, TIME + 600, 20, null, null));
    }

    @Test
    void uncoveredGapIdleOrUnknownCommitEndsContinuity() {
        RecipeBoundaries boundaries = new RecipeBoundaries();
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 10, TIME, 9, null, null));
        boundaries.sample(GameProtocolTest.A, 44, -1, Activity.RUNNING, false);
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 45, TIME + 1750, 44, null, null));
        boundaries.sample(GameProtocolTest.A, 46, 44, Activity.IDLE, false);
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 47, TIME + 1850, 46, null, null));
        boundaries.interrupt(GameProtocolTest.A);
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 48, TIME + 1900, 46, null, null));
        boundaries.interruptAll();
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 49, TIME + 1950, 46, null, null));
    }

    @Test
    void evenSameTickUnloadChangesEpochAndOlderUnloadKeepsTheNewHead() {
        RecipeBoundaries boundaries = new RecipeBoundaries();
        Unload reloadedChunk = new Unload(14, TIME + 200);
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 14, TIME + 200, 12, null, null));
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 14, TIME + 201, 14, reloadedChunk, null));
        boundaries.unload(GameProtocolTest.A, reloadedChunk.tick);
        boundaries.sample(GameProtocolTest.A, 15, 14, Activity.RUNNING, false);
        assertFalse(boundaries.commit(GameProtocolTest.A, "wire", 1, 16, TIME + 300, 15, reloadedChunk, null));
        assertTrue(boundaries.commit(GameProtocolTest.A, "wire", 1, 17, TIME + 100, 15, reloadedChunk, null));
    }
}
