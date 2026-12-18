package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

import dev.ruikoto.gtnhplatform.mod.GameMonitorMod;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.util.GTRecipe;

@Mixin(value = MTEBasicMachine.class, remap = false)
public abstract class BasicMachineRecipeMixin {

    @Unique private static final int gtnhplatform$USED_RECIPE = 2;
    @Unique private boolean gtnhplatform$checkingRecipe;
    @Unique private boolean gtnhplatform$ambiguousRecipe;
    @Unique private GTRecipe gtnhplatform$committedRecipe;

    @WrapOperation(
        method = "onPostTick",
        at = @At(value = "INVOKE",
            target = "Lgregtech/api/metatileentity/implementations/MTEBasicMachine;checkRecipe()I"),
        require = 1,
        allow = 1)
    private int gtnhplatform$observeRecipeCommit(MTEBasicMachine machine, Operation<Integer> original) {
        if (!GameMonitorMod.observingMachines()) return original.call(machine);
        if (gtnhplatform$checkingRecipe) {
            gtnhplatform$ambiguousRecipe = true;
            return original.call(machine);
        }
        gtnhplatform$checkingRecipe = true;
        int result;
        GTRecipe recipe;
        try {
            result = original.call(machine);
            recipe = gtnhplatform$ambiguousRecipe ? null : gtnhplatform$committedRecipe;
        } finally {
            gtnhplatform$checkingRecipe = false;
            gtnhplatform$ambiguousRecipe = false;
            gtnhplatform$committedRecipe = null;
        }
        if (result == gtnhplatform$USED_RECIPE) GameMonitorMod.observeBasicRecipe(machine, recipe);
        return result;
    }

    @Inject(method = "checkRecipe(Z)I", at = @At("TAIL"), require = 1, allow = 1)
    private void gtnhplatform$observeSelectedRecipe(boolean skipOverclock, CallbackInfoReturnable<Integer> callback,
        @Local(ordinal = 0) GTRecipe recipe) {
        if (GameMonitorMod.observingMachines() && gtnhplatform$checkingRecipe
            && callback.getReturnValueI() == gtnhplatform$USED_RECIPE) {
            if (skipOverclock || gtnhplatform$committedRecipe != null) {
                gtnhplatform$ambiguousRecipe = true;
            } else {
                gtnhplatform$committedRecipe = recipe;
            }
        }
    }
}
