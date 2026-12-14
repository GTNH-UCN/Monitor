package dev.ruikoto.gtnhmonitor.mixin;

import java.util.Set;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import dev.ruikoto.gtnhmonitor.gt.LapotronicLaserInputs;
import gregtech.api.metatileentity.implementations.MTEHatch;
import kekztech.common.tileentities.MTELapotronicSuperCapacitor;

@Mixin(value = MTELapotronicSuperCapacitor.class, remap = false)
public abstract class LapotronicLaserInputsMixin implements LapotronicLaserInputs {

    @Shadow @Final
    private Set<? extends MTEHatch> mEnergyTunnelsTT;

    @Override
    public Iterable<? extends MTEHatch> gtnhmonitor$laserInputs() {
        return mEnergyTunnelsTT;
    }
}
