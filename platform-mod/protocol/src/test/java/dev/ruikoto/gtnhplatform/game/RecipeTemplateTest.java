package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Recipe;
import dev.ruikoto.gtnhplatform.game.RecipeTemplate.Slot;

final class RecipeTemplateTest {

    @Test
    void templateIdentityIncludesOrderAndExactSlotValues() {
        Slot circuit = Slot.item("gregtech:integrated_circuit", 24, 1, false, 10000);
        Slot ingot = Slot.item("gregtech:ingot", 101, 2, true, 10000);
        Slot wire = Slot.item("gregtech:wire", 9, 3, false, 9500);
        RecipeTemplate template = new RecipeTemplate(Arrays.asList(circuit, ingot), Collections.singletonList(wire));
        assertEquals(template.templateId,
            new RecipeTemplate(Arrays.asList(circuit, ingot), Collections.singletonList(wire)).templateId);
        assertNotEquals(template.templateId,
            new RecipeTemplate(Arrays.asList(ingot, circuit), Collections.singletonList(wire)).templateId);
        Slot changedOutput = Slot.item("gregtech:wire", 9, 3, false, 9000);
        assertNotEquals(template.templateId,
            new RecipeTemplate(Arrays.asList(circuit, ingot), Collections.singletonList(changedOutput)).templateId);
    }

    @Test
    void batchCarriesImmutableTemplateAlongsideItsCommit() {
        List<Slot> inputs = new ArrayList<>(Arrays.asList(Slot.item("gregtech:integrated_circuit", 24, 1, false, 10000),
            Slot.fluid("molten.solderingalloy", 144, 10000)));
        RecipeTemplate template = new RecipeTemplate(inputs,
            Collections.singletonList(Slot.item("gregtech:wire", 9, 3, false, 9500)));
        inputs.clear();
        Recipe commit = new Recipe(GameProtocolTest.A, 7, 21, GameProtocolTest.TIME, template.templateId, 1, true);
        Frame frame = new Frame(21, 41, GameProtocolTest.TIME, Collections.emptyList(), Collections.singletonList(commit),
            Collections.emptyList(), Collections.emptyList(), Collections.singletonList(template));
        JsonObject payload = GameProtocol.parse(GameProtocol.batch(GameProtocolTest.SOURCE, 14, frame));
        JsonObject recipe = payload.getAsJsonArray("events").get(0).getAsJsonObject();
        JsonObject declared = payload.getAsJsonArray("templates").get(0).getAsJsonObject();
        assertEquals(declared.get("templateId"), recipe.get("templateId"));
        assertTrue(recipe.get("boundary").getAsBoolean());
        assertEquals(1, recipe.get("parallel").getAsInt());
        JsonObject catalyst = declared.getAsJsonArray("inputs").get(0).getAsJsonObject();
        assertEquals(24, catalyst.get("meta").getAsInt());
        assertFalse(catalyst.get("consumed").getAsBoolean());
        JsonObject fluid = declared.getAsJsonArray("inputs").get(1).getAsJsonObject();
        assertEquals("fluid", fluid.get("kind").getAsString());
        assertEquals("mB", fluid.get("unit").getAsString());
        assertEquals("144", fluid.get("amount").getAsString());
        assertTrue(fluid.getAsJsonPrimitive("amount").isString());
        assertTrue(fluid.get("meta").isJsonNull());
        assertFalse(fluid.has("nbtHash"));
        assertEquals(9500, declared.getAsJsonArray("outputs").get(0).getAsJsonObject().get("chancePer10000").getAsInt());
    }

    @Test
    void multiblockCommitCarriesParallelSeparatelyFromDeclaredFluidSlots() {
        RecipeTemplate template = new RecipeTemplate(Collections.singletonList(Slot.fluid("oil", 1000, 10000)),
            Arrays.asList(Slot.fluid("light_fuel", 350, 10000), Slot.fluid("heavy_fuel", 650, 10000)));
        Recipe commit = new Recipe(GameProtocolTest.B, 8, 21, GameProtocolTest.TIME, template.templateId, 6, true);
        Frame frame = new Frame(21, 41, GameProtocolTest.TIME, Collections.emptyList(), Collections.singletonList(commit),
            Collections.emptyList(), Collections.emptyList(), Collections.singletonList(template));
        JsonObject payload = GameProtocol.parse(GameProtocol.batch(GameProtocolTest.SOURCE, 15, frame));
        JsonObject recipe = payload.getAsJsonArray("events").get(0).getAsJsonObject();
        JsonObject declared = payload.getAsJsonArray("templates").get(0).getAsJsonObject();
        assertEquals(declared.get("templateId"), recipe.get("templateId"));
        assertEquals(6, recipe.get("parallel").getAsInt());
        assertEquals("1000", declared.getAsJsonArray("inputs").get(0).getAsJsonObject().get("amount").getAsString());
        assertEquals("350", declared.getAsJsonArray("outputs").get(0).getAsJsonObject().get("amount").getAsString());
        assertEquals("650", declared.getAsJsonArray("outputs").get(1).getAsJsonObject().get("amount").getAsString());
    }

    @Test
    void unknownIdentityOrUnrepresentableRecipeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> Slot.item("gregtech:ingot", 32767, 1, true, 10000));
        assertThrows(IllegalArgumentException.class, () -> Slot.item("", 1, 1, true, 10000));
        assertThrows(IllegalArgumentException.class, () -> Slot.fluid("water", 0, 10000));
        assertThrows(IllegalArgumentException.class, () -> Slot.fluid("water", 1, 10001));
        Slot water = Slot.fluid("water", 1000, 10000);
        assertThrows(IllegalArgumentException.class, () -> new RecipeTemplate(
            Collections.nCopies(RecipeTemplate.MAX_SLOTS, water), Collections.singletonList(water)));
    }
}
