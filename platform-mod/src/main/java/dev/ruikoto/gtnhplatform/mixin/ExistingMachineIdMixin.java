package dev.ruikoto.gtnhplatform.mixin;

import java.util.UUID;

import net.minecraft.nbt.NBTTagCompound;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.ruikoto.gtnhplatform.mod.ExistingMachineId;
import gregtech.api.metatileentity.BaseMetaTileEntity;

@Mixin(BaseMetaTileEntity.class)
public abstract class ExistingMachineIdMixin implements ExistingMachineId {

    @Unique
    private UUID gtnhplatform$existingId;

    @Inject(method = "readFromNBT", at = @At("TAIL"))
    private void gtnhplatform$readExistingId(NBTTagCompound nbt, CallbackInfo callback) {
        if (nbt.hasKey("gtnhmonitor:machineUuidMost", 4) && nbt.hasKey("gtnhmonitor:machineUuidLeast", 4)) {
            gtnhplatform$existingId = new UUID(nbt.getLong("gtnhmonitor:machineUuidMost"),
                nbt.getLong("gtnhmonitor:machineUuidLeast"));
        } else {
            gtnhplatform$existingId = null;
        }
    }

    @Override
    public UUID gtnhplatform$existingMachineId() {
        return gtnhplatform$existingId;
    }
}
