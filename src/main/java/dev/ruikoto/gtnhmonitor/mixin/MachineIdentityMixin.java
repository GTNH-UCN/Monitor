package dev.ruikoto.gtnhmonitor.mixin;

import java.util.UUID;

import net.minecraft.nbt.NBTTagCompound;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.ruikoto.gtnhmonitor.gt.GregTechObservations;
import dev.ruikoto.gtnhmonitor.gt.TrackedMachineIdentity;
import gregtech.api.metatileentity.BaseMetaTileEntity;

@Mixin(BaseMetaTileEntity.class)
public abstract class MachineIdentityMixin implements TrackedMachineIdentity {

    @Unique
    private UUID gtnhmonitor$machineId;

    @Override
    public UUID gtnhmonitor$getId() {
        return gtnhmonitor$machineId;
    }

    @Override
    public void gtnhmonitor$setId(UUID id) {
        gtnhmonitor$machineId = id;
    }

    @Inject(method = "writeToNBT", at = @At("TAIL"), require = 1)
    private void gtnhmonitor$saveIdentity(NBTTagCompound nbt, CallbackInfo callback) {
        if (gtnhmonitor$machineId != null) {
            nbt.setLong("gtnhmonitor:machineUuidMost", gtnhmonitor$machineId.getMostSignificantBits());
            nbt.setLong("gtnhmonitor:machineUuidLeast", gtnhmonitor$machineId.getLeastSignificantBits());
        }
    }

    @Inject(method = "readFromNBT", at = @At("TAIL"), require = 1)
    private void gtnhmonitor$readIdentity(NBTTagCompound nbt, CallbackInfo callback) {
        gtnhmonitor$machineId = nbt.hasKey("gtnhmonitor:machineUuidMost", 4)
            && nbt.hasKey("gtnhmonitor:machineUuidLeast", 4)
            ? new UUID(nbt.getLong("gtnhmonitor:machineUuidMost"), nbt.getLong("gtnhmonitor:machineUuidLeast"))
            : null;
    }

    @Inject(method = "validate", at = @At("TAIL"), require = 1)
    private void gtnhmonitor$observeValidation(CallbackInfo callback) {
        GregTechObservations.onValidate((BaseMetaTileEntity) (Object) this);
    }

    @Inject(method = "invalidate", at = @At("HEAD"), require = 1)
    private void gtnhmonitor$observeInvalidation(CallbackInfo callback) {
        GregTechObservations.onInvalidate((BaseMetaTileEntity) (Object) this);
    }
}
