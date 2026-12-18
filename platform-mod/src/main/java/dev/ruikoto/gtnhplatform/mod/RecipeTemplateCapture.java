package dev.ruikoto.gtnhplatform.mod;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;

import dev.ruikoto.gtnhplatform.game.RecipeTemplate;
import dev.ruikoto.gtnhplatform.game.RecipeTemplate.Slot;
import gregtech.api.util.GTRecipe;

/** 从已经提交的 GT 配方复制协议能完整表达的模板。 */
final class RecipeTemplateCapture {

    private RecipeTemplateCapture() {}

    static RecipeTemplate capture(GTRecipe recipe, int itemOutputSlots, int fluidSlots) {
        if (recipe == null || recipe.getClass() != GTRecipe.class || recipe.mSpecialItems != null
            || recipe.mSpecialValue != 0 || recipe.isNBTSensitive || hasAlternatives(recipe.mAltFluidInputs)) {
            return null;
        }
        List<Slot> inputs = new ArrayList<>();
        List<Slot> outputs = new ArrayList<>();
        try {
            items(recipe, recipe.mInputs, inputs, true, RecipeTemplate.MAX_SLOTS);
            fluids(recipe, recipe.mFluidInputs, inputs, true, fluidSlots);
            items(recipe, recipe.mOutputs, outputs, false, itemOutputSlots);
            fluids(recipe, recipe.mFluidOutputs, outputs, false, fluidSlots);
            return new RecipeTemplate(inputs, outputs);
        } catch (IllegalArgumentException unsupportedSlot) {
            // 调用方按本 tick 记录模板缺口，保持未知槽位整条不入账。
            return null;
        }
    }

    private static boolean hasAlternatives(FluidStack[][] choices) {
        if (choices == null) return false;
        for (FluidStack[] slot : choices) {
            if (slot != null && slot.length != 0) return true;
        }
        return false;
    }

    private static void items(GTRecipe recipe, ItemStack[] stacks, List<Slot> destination, boolean input, int maxSlots) {
        if (stacks == null) return;
        if (stacks.length > RecipeTemplate.MAX_SLOTS) throw new IllegalArgumentException("物品槽位过多");
        for (int index = 0; index < stacks.length; index++) {
            ItemStack stack = stacks[index];
            if (stack == null) continue;
            if (index >= maxSlots || stack.getTagCompound() != null || stack.getItem() == null) {
                throw new IllegalArgumentException("无法确认物品槽位");
            }
            String registryId = Item.itemRegistry.getNameForObject(stack.getItem());
            boolean consumed = input && stack.stackSize != 0;
            // GT 的零数量物品输入须在槽内存在，但每次加工不扣除。
            int required = input && stack.stackSize == 0 ? 1 : stack.stackSize;
            int chance = input ? recipe.getInputChance(index) : recipe.getOutputChance(index);
            destination.add(Slot.item(registryId, stack.getItemDamage(), required, consumed, chance));
        }
    }

    private static void fluids(GTRecipe recipe, FluidStack[] stacks, List<Slot> destination, boolean input, int maxSlots) {
        if (stacks == null) return;
        if (stacks.length > RecipeTemplate.MAX_SLOTS) throw new IllegalArgumentException("流体槽位过多");
        for (int index = 0; index < stacks.length; index++) {
            FluidStack stack = stacks[index];
            if (stack == null) continue;
            if (index >= maxSlots || stack.tag != null || stack.getFluid() == null) {
                throw new IllegalArgumentException("无法确认流体槽位");
            }
            int chance = input ? recipe.getFluidInputChance(index) : recipe.getFluidOutputChance(index);
            destination.add(Slot.fluid(stack.getFluid().getName(), stack.amount, chance));
        }
    }
}
