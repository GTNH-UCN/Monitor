package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.Collections;
import java.util.Arrays;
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
        return FMLLaunchHandler.side().isServer() && loadedMods.contains("gregtech")
            ? Arrays.asList("MachineIdentityMixin", "MultiBlockShutdownMixin", "BasicMachineMixin",
                "ProcessingLogicMixin", "SteamMultiBlockMixin")
            : Collections.emptyList();
    }
}
