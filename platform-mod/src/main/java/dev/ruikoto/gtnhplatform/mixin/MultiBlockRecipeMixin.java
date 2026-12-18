package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import dev.ruikoto.gtnhplatform.mod.GameMonitorMod;
import dev.ruikoto.gtnhplatform.mod.MultiBlockRecipeObservation;
import gregtech.api.logic.ProcessingLogic;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;

@Mixin(value = MTEMultiBlockBase.class, remap = false)
public abstract class MultiBlockRecipeMixin {

    @Shadow @Final
    protected ProcessingLogic processingLogic;

    @WrapMethod(method = "checkRecipe()Z", require = 1, allow = 1)
    private boolean gtnhplatform$observeMultiCommit(Operation<Boolean> original) {
        if (!GameMonitorMod.observingMachines()) return original.call();
        return MultiBlockRecipeObservation.observe((MTEMultiBlockBase) (Object) this, processingLogic, original::call);
    }
}
