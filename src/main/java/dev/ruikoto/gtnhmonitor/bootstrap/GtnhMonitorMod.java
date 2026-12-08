package dev.ruikoto.gtnhmonitor.bootstrap;

import java.nio.file.Path;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.relauncher.Side;
import dev.ruikoto.gtnhmonitor.Tags;
import dev.ruikoto.gtnhmonitor.command.MonitorConsoleCommand;

@Mod(
    modid = GtnhMonitorMod.ID,
    name = "GTNH Monitor",
    version = Tags.VERSION,
    acceptableRemoteVersions = "*",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:gregtech@[5.09.54.277]")
public final class GtnhMonitorMod {

    public static final String ID = "gtnhmonitor";
    private Path configFile;
    private MonitorRuntime runtime;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        configFile = event.getModConfigurationDirectory().toPath().resolve("gtnhmonitor.json").toAbsolutePath();
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        if (FMLCommonHandler.instance().getSide() != Side.SERVER) return;
        runtime = new MonitorRuntime(configFile, configFile.getParent().getParent());
        event.registerServerCommand(new MonitorConsoleCommand(event.getServer(), runtime::status, runtime::requestReload));
    }

    @Mod.EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        if (runtime != null) runtime.requestReload();
    }

    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        if (runtime != null) {
            runtime.close();
            runtime = null;
        }
    }
}
