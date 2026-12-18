package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.ruikoto.gtnhplatform.mod.MultiBlockRecipeObservation;
import gregtech.api.logic.ProcessingLogic;
import gregtech.api.recipe.check.CheckRecipeResult;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.OverclockCalculator;
import gregtech.api.util.ParallelHelper;

@Mixin(value = ProcessingLogic.class, remap = false)
public abstract class ProcessingRecipeMixin {

    @Inject(method = "applyRecipe", at = @At("TAIL"), require = 1, allow = 1)
    private void gtnhplatform$observeAppliedRecipe(GTRecipe recipe, ParallelHelper parallel, OverclockCalculator overclock,
        CheckRecipeResult result, CallbackInfoReturnable<CheckRecipeResult> callback) {
        if (callback.getReturnValue().wasSuccessful()) {
            MultiBlockRecipeObservation.applied((ProcessingLogic) (Object) this, recipe, parallel);
        }
    }
}
