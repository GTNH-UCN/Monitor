package dev.ruikoto.gtnhmonitor.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import gtPlusPlus.xmod.gregtech.api.metatileentity.implementations.base.MTESteamMultiBlockBase;

@Mixin(value = MTESteamMultiBlockBase.class, remap = false)
public abstract class SteamMultiBlockMixin {

    @WrapOperation(
        method = "onRunningTick",
        at = @At(
            value = "INVOKE",
            target = "LgtPlusPlus/xmod/gregtech/api/metatileentity/implementations/base/MTESteamMultiBlockBase;tryConsumeSteam(I)Z"),
        require = 1,
        allow = 1)
    private boolean gtnhmonitor$observeSteam(MTESteamMultiBlockBase<?> machine, int amount, Operation<Boolean> original) {
        boolean success = original.call(machine, amount);
        if (success && amount > 0) GregTechObservations.onSteamUsage(machine, amount);
        return success;
    }
}
