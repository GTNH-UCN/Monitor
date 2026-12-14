package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.gtnewhorizon.gtnhmixins.ILateMixinLoader;
import com.gtnewhorizon.gtnhmixins.LateMixin;

import cpw.mods.fml.relauncher.FMLLaunchHandler;

@LateMixin
public final class MonitorLateMixins implements ILateMixinLoader {

    @Override
    public String getMixinConfig() {
        return "mixins.gtnhmonitor.gt.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedMods) {
        if (!FMLLaunchHandler.side().isServer() || !loadedMods.contains("gregtech")) return Collections.emptyList();
        List<String> mixins = new ArrayList<>(Arrays.asList("MachineIdentityMixin", "MultiBlockShutdownMixin",
            "BasicMachineMixin", "ProcessingLogicMixin", "SteamMultiBlockMixin"));
        if (loadedMods.contains("kekztech")) mixins.add("LapotronicLaserInputsMixin");
        return mixins;
    }
}
