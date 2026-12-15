package dev.ruikoto.gtnhmonitor.gt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;

class StartupEventsTest {

    private final List<Long> droppedRecipes = new ArrayList<>();
    private final List<Long> droppedFaults = new ArrayList<>();
    private final StartupEvents<Object> buffer = new StartupEvents<>(
        (time, recipe) -> (recipe ? droppedRecipes : droppedFaults).add(time));
    private final RecipeSnapshot recipe = new RecipeSnapshot("id", Collections.emptyList(), Collections.emptyList(), 1, 32);
    private final Object tile = new Object();

    @Test
    void retainsOriginalTimesAndShortFaultsDuringIncrementalReplay() {
        buffer.recipe(tile, 21, 1, 101, recipe, 8);
        buffer.fault(tile, 21, 2, 102, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power", false);
        buffer.fault(tile, 21, 3, 103, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power", false);
        buffer.fault(tile, 21, 4, 104, Change.RECOVERED, Kind.ELECTRIC_POWER_LOSS, null, false);
        assertEquals(3, buffer.size());
        StartupEvents.Event<Object> commit = buffer.poll();
        assertSame(tile, commit.tile());
        assertSame(recipe, commit.recipe);
        assertEquals(8, commit.parallel);
        assertEquals(101, commit.now);
        assertEquals(1, commit.tick);
        assertTrue(buffer.pending(tile));
        buffer.recipe(tile, 21, 5, 105, recipe, 1);
        StartupEvents.Event<Object> fault = buffer.poll();
        assertEquals(Change.STARTED, fault.change);
        assertEquals(102, fault.now);
        assertEquals("power", fault.reason);
        assertEquals(Change.RECOVERED, buffer.poll().change);
        assertEquals(105, buffer.poll().now);
        assertFalse(buffer.pending(tile));
        assertTrue(droppedRecipes.isEmpty());
        assertTrue(droppedFaults.isEmpty());
    }

    @Test
    void invalidatedTilesCannotTransferEventsAndShutdownReportsBacklog() {
        buffer.recipe(tile, 21, 1, 201, recipe, 1);
        buffer.invalidate(tile);
        buffer.fault(tile, 22, 2, 202, Change.STARTED, Kind.STEAM_SUPPLY_LOSS, "steam", false);
        StartupEvents.Event<Object> invalid = buffer.poll();
        assertNull(invalid.tile());
        buffer.dropped(invalid);
        assertTrue(buffer.pending(tile));
        buffer.close();
        assertEquals(Collections.singletonList(201L), droppedRecipes);
        assertEquals(Collections.singletonList(202L), droppedFaults);
        assertFalse(buffer.pending(tile));
    }

    @Test
    void replacingMetaInPlaceDoesNotSuppressTheNewMachinesFirstFault() {
        buffer.fault(tile, 21, 1, 201, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power", false);
        buffer.fault(tile, 22, 2, 202, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power", false);
        assertNull(buffer.poll().tile());
        assertTrue(buffer.pending(tile));
        buffer.recipe(tile, 21, 3, 203, recipe, 1);
        assertNull(buffer.poll().tile());
        assertSame(tile, buffer.poll().tile());
        assertFalse(buffer.pending(tile));
    }

    @Test
    void interruptsOnlyTheAffectedTileAndKeepsOrderingDuringReplay() {
        Object other = new Object();
        buffer.interruptRecipe(tile);
        assertFalse(buffer.pending(tile));
        buffer.recipe(tile, 21, 1, 401, recipe, 8);
        buffer.recipe(other, 21, 1, 401, recipe, 8);
        buffer.recipe(tile, 21, 2, 402, null, 8);
        buffer.recipe(tile, 21, 3, 403, recipe, 8);
        buffer.fault(tile, 21, 4, 404, Change.RECOVERED, null, null, false);
        assertTrue(buffer.poll().interruptedAfter);
        assertFalse(buffer.poll().interruptedAfter);
        assertFalse(buffer.poll().interruptedAfter);
        buffer.interruptRecipe(tile);
        buffer.recipe(tile, 21, 5, 405, recipe, 8);
        assertTrue(buffer.poll().interruptedAfter);
        assertTrue(buffer.pending(tile));
        assertFalse(buffer.poll().interruptedAfter);
        assertFalse(buffer.pending(tile));
        assertEquals(Collections.singletonList(402L), droppedRecipes);
        assertTrue(droppedFaults.isEmpty());
    }

    @Test
    void countAndPayloadOverflowAndMissingRecipesLeaveExplicitGaps() {
        RecipeSnapshot.Resource input = new RecipeSnapshot.Resource("item", "id", 0, null, new String(new char[2048]),
            "1", "item", null);
        RecipeSnapshot huge = new RecipeSnapshot("huge", Collections.nCopies(2048, input), Collections.emptyList(), 1, 1);
        buffer.recipe(tile, 1, 1, 301, null, 1);
        buffer.recipe(tile, 1, 1, 301, recipe, 1);
        buffer.recipe(tile, 1, 2, 302, huge, 1);
        assertTrue(buffer.poll().interruptedAfter);
        for (int i = 0; i < StartupEvents.MAX_EVENTS; i++) buffer.recipe(tile, 1, 3, 303, recipe, 1);
        buffer.recipe(tile, 1, 3, 304, recipe, 1);
        buffer.fault(tile, 1, 4, 305, Change.RECOVERED, null, null, true);
        assertEquals(Arrays.asList(301L, 302L, 304L), droppedRecipes);
        assertEquals(Collections.singletonList(305L), droppedFaults);
        assertEquals(StartupEvents.MAX_EVENTS, buffer.size());
        while (buffer.size() > 1) assertFalse(buffer.poll().interruptedAfter);
        assertTrue(buffer.poll().interruptedAfter);
        buffer.fault(tile, 1, 4, 306, Change.RECOVERED, null, null, true);
        assertTrue(buffer.poll().preserve);
    }
}
