package dev.ruikoto.gtnhmonitor.gt;

import gregtech.api.metatileentity.implementations.MTEHatch;

/** 供监控在游戏线程读取超级电容单独登记的激光输入仓。 */
public interface LapotronicLaserInputs {

    Iterable<? extends MTEHatch> gtnhmonitor$laserInputs();
}
