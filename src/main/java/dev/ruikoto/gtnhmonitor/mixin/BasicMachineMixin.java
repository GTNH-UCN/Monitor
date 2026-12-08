package dev.ruikoto.gtnhmonitor.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.util.GTRecipe;

@Mixin(value = MTEBasicMachine.class, remap = false)
public abstract class BasicMachineMixin {

    @Inject(method = "checkRecipe(Z)I", at = @At("TAIL"), require = 1, allow = 1)
    private void gtnhmonitor$observeCommittedRecipe(boolean customOverclock, CallbackInfoReturnable<Integer> callback,
        @Local(ordinal = 0) GTRecipe recipe) {
        GregTechObservations.onRecipeCommitted((MTEBasicMachine) (Object) this, recipe);
    }

    @WrapOperation(
        method = "onPostTick",
        at = @At(
            value = "INVOKE",
            target = "Lgregtech/api/metatileentity/implementations/MTEBasicMachine;drainEnergyForProcess(J)Z"),
        require = 1,
        allow = 1)
    private boolean gtnhmonitor$observeEnergy(MTEBasicMachine machine, long amount, Operation<Boolean> original) {
        boolean success = original.call(machine, amount);
        GregTechObservations.onBasicEnergy(machine, success);
        return success;
    }
}
