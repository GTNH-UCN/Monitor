package dev.ruikoto.gtnhmonitor.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.shutdown.ShutDownReason;

@Mixin(value = MTEMultiBlockBase.class, remap = false)
public abstract class MultiBlockShutdownMixin {

    @Inject(
        method = "stopMachine(Lgregtech/api/util/shutdown/ShutDownReason;)V",
        at = @At("RETURN"),
        require = 1,
        allow = 1)
    private void gtnhmonitor$observeShutdown(ShutDownReason reason, CallbackInfo callback) {
        GregTechObservations.onShutdown((MTEMultiBlockBase) (Object) this, reason);
    }
}
