package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.ruikoto.gtnhplatform.mod.GameMonitorMod;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;

@Mixin(value = MTEBasicMachine.class, remap = false)
public abstract class BasicMachineDrainMixin {

    @WrapOperation(
        method = "onPostTick",
        at = @At(value = "INVOKE",
            target = "Lgregtech/api/metatileentity/implementations/MTEBasicMachine;drainEnergyForProcess(J)Z"),
        require = 1,
        allow = 1)
    private boolean gtnhplatform$observeBasicDrain(MTEBasicMachine machine, long amount, Operation<Boolean> original) {
        boolean result = original.call(machine, amount);
        GameMonitorMod.observeBasicDrain(machine, result);
        return result;
    }
}
