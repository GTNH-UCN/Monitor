package dev.ruikoto.gtnhmonitor.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import gregtech.api.logic.ProcessingLogic;
import gregtech.api.recipe.check.CheckRecipeResult;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.OverclockCalculator;
import gregtech.api.util.ParallelHelper;

@Mixin(value = ProcessingLogic.class, remap = false)
public abstract class ProcessingLogicMixin {

    @Inject(method = "applyRecipe", at = @At("TAIL"), require = 1, allow = 1)
    private void gtnhmonitor$recordCandidate(GTRecipe recipe, ParallelHelper parallel, OverclockCalculator overclock,
        CheckRecipeResult result, CallbackInfoReturnable<CheckRecipeResult> callback) {
        if (callback.getReturnValue().wasSuccessful()) {
            GregTechObservations.onMultiCandidate((ProcessingLogic) (Object) this, recipe);
        }
    }
}
