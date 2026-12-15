package dev.ruikoto.gtnhmonitor.gt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;

import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot.Resource;

class RecipeCaptureTest {

    @Test
    void reusesOnlyFrozenOutputsAndPreservesTheOriginalJsonRepresentation() {
        Resource dust = new Resource("item", "gt:dust", 1, null, "粉", "2", "item", null);
        List<Resource> source = new ArrayList<>(Collections.singletonList(dust));
        List<Resource> frozen = RecipeSnapshot.immutableResources(Collections.unmodifiableList(source));
        assertEquals(new Gson().toJson(source), new Gson().toJson(frozen));
        source.clear();
        assertSame(dust, frozen.get(0));
        assertThrows(UnsupportedOperationException.class, () -> frozen.remove(0));
        RecipeCapture.Resources outputs = new RecipeCapture.Resources(frozen);
        outputs.add("item", "gt:dust", 1, null, "粉", "2", "item", null);
        assertSame(frozen, outputs.freeze());
        assertSame(frozen, new RecipeSnapshot("id", frozen, frozen, 1, 2).outputs);
    }

    @Test
    void changesInNbtQuantityNameOrOutputLengthInvalidatePriorMaterial() {
        Resource dust = new Resource("item", "gt:dust", 1, "a", "粉", "2", "item", null);
        Resource steam = new Resource("fluid", "steam", 0, null, "蒸汽", "100", "mB", null);
        List<Resource> previous = RecipeSnapshot.immutableResources(Arrays.asList(dust, steam));
        for (String[] item : new String[][] {{"b", "粉", "2"}, {"a", "合金粉", "2"}, {"a", "粉", "4"}}) {
            RecipeCapture.Resources outputs = new RecipeCapture.Resources(previous);
            outputs.add("item", "gt:dust", 1, item[0], item[1], item[2], "item", null);
            outputs.add("fluid", "steam", 0, null, "蒸汽", "100", "mB", null);
            List<Resource> updated = outputs.freeze();
            assertNotSame(dust, updated.get(0));
            assertSame(steam, updated.get(1));
            assertEquals(item[0], updated.get(0).nbt);
            assertEquals(item[1], updated.get(0).name);
            assertEquals(item[2], updated.get(0).amount);
        }
        RecipeCapture.Resources fewer = new RecipeCapture.Resources(previous);
        fewer.add("item", "gt:dust", 1, "a", "粉", "2", "item", null);
        assertEquals(Collections.singletonList(dust), fewer.freeze());
        assertEquals(Collections.emptyList(), new RecipeCapture.Resources(previous).freeze());
    }

    @Test
    void nbtFingerprintPreservesNestedListOrderAndDoesNotModifyTheOriginal() {
        NBTTagCompound item = new NBTTagCompound();
        item.setInteger("size", 2);
        NBTTagList names = new NBTTagList();
        names.appendTag(new NBTTagString("粉"));
        names.appendTag(new NBTTagString("锭"));
        item.setTag("names", names);
        NBTTagList ingredients = new NBTTagList();
        ingredients.appendTag(item);
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("ingredients", ingredients);
        String before = RecipeCapture.nbtId(tag);
        assertEquals(before, RecipeCapture.nbtId((NBTTagCompound) tag.copy()));
        assertEquals(1, ingredients.tagCount());
        assertEquals(2, names.tagCount());
        names.appendTag(names.removeTag(0));
        assertNotEquals(before, RecipeCapture.nbtId(tag));
        assertEquals(2, names.tagCount());
    }
}
