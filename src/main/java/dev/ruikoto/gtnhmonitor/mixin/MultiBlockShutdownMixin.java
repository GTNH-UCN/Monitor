package dev.ruikoto.gtnhmonitor.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import dev.ruikoto.gtnhmonitor.gt.MultiBlockRecipeAccess;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;
import gregtech.api.logic.ProcessingLogic;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.shutdown.ShutDownReason;

@Mixin(value = MTEMultiBlockBase.class, remap = false)
public abstract class MultiBlockShutdownMixin implements MultiBlockRecipeAccess {

    @Shadow @Final
    protected ProcessingLogic processingLogic;

    @Override
    public boolean gtnhmonitor$usesProcessingLogic() {
        return processingLogic != null;
    }

    @WrapMethod(method = "checkRecipe()Z", require = 1, allow = 1)
    private boolean gtnhmonitor$trackRecipeCommit(Operation<Boolean> original) {
        return GregTechObservations.observeMultiCommit(
            (MTEMultiBlockBase) (Object) this, processingLogic, original::call);
    }

    @Inject(
        method = "runMachine",
        at = @At(
            value = "INVOKE",
            target = "Lgregtech/api/metatileentity/implementations/MTEMultiBlockBase;incrementProgressTime()V",
            shift = At.Shift.AFTER),
        require = 1,
        allow = 1)
    private void gtnhmonitor$observeProgress(IGregTechTileEntity tile, long tick, CallbackInfo callback) {
        GregTechObservations.onMultiProgress(tile);
    }

    @Inject(
        method = "stopMachine(Lgregtech/api/util/shutdown/ShutDownReason;)V",
        at = @At("RETURN"),
        require = 1,
        allow = 1)
    private void gtnhmonitor$observeShutdown(ShutDownReason reason, CallbackInfo callback) {
        GregTechObservations.onShutdown((MTEMultiBlockBase) (Object) this, reason);
    }
}
