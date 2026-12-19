package dev.ruikoto.gtnhmonitor.bootstrap;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.relauncher.Side;
import dev.ruikoto.gtnhmonitor.Tags;
import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.gt.MachineTracker;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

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
    private MonitorCommands commands;
    private MachineTeleport teleports;
    private MinecraftServer server;
    private MachineTracker machines;
    private MonitorConfig appliedConfig;
    private int tick;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        configFile = event.getModConfigurationDirectory().toPath().resolve("gtnhmonitor.json").toAbsolutePath();
        if (FMLCommonHandler.instance().getSide() != Side.SERVER) return;
        try {
            MonitorDatabase.initializeDriver();
        } catch (SQLException | LinkageError ex) {
            LogManager.getLogger("GTNH Monitor").error("预初始化 SQLite 驱动失败，监控存储将在后台尝试打开", ex);
        }
        try {
            MonitorHistory.prepareSnapshotCodec();
        } catch (RuntimeException | LinkageError ex) {
            LogManager.getLogger("GTNH Monitor").error("预初始化机器快照编解码失败，监控存储将在后台尝试打开", ex);
        }
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        if (FMLCommonHandler.instance().getSide() != Side.SERVER) return;
        server = event.getServer();
        runtime = new MonitorRuntime(configFile, configFile.getParent().getParent());
        teleports = new MachineTeleport(server);
        runtime.setTeleports(teleports);
        commands = new MonitorCommands(server, runtime, teleports);
        event.registerServerCommand(commands);
    }

    @Mod.EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        if (runtime == null) return;
        WorldServer overworld = DimensionManager.getWorld(0);
        if (overworld != null) {
            machines = new MachineTracker(overworld, runtime::publish, runtime::fault, runtime::openNativeKinds,
                runtime::faultsRestored, runtime::recipeCommitted, runtime::identityIndex, runtime::archiveMissing,
                runtime::startupGap, runtime::recipeGap, runtime::observeTick);
            runtime.setWorldId(machines.worldId());
            runtime.setCoverage(MachineTracker.coverage());
        }
        FMLCommonHandler.instance().bus().register(this);
        runtime.start();
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || runtime == null) return;
        commands.sendReplies();
        teleports.tick(runtime);
        runtime.inGameAlerts().broadcastPending(server);
        MonitorConfig next = runtime.config();
        if (machines != null && next != null && next != appliedConfig) {
            machines.setBudget(next.samplingIntervalMs, next.maxMachinesPerTick, next.samplingBudgetMs);
            appliedConfig = next;
        }
        if (++tick % 10 == 0) {
            Set<UUID> current = new HashSet<>();
            Set<UUID> gameChat = new HashSet<>();
            Map<UUID, MonitorRuntime.PlayerLocation> locations = new HashMap<>();
            boolean verified = server.isServerInOnlineMode();
            long observedAt = System.currentTimeMillis();
            for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
                UUID id = player.getUniqueID();
                gameChat.add(id);
                if (verified) {
                    current.add(id);
                    locations.put(id, new MonitorRuntime.PlayerLocation(
                        player.dimension, player.posX, player.posY, player.posZ, observedAt));
                }
            }
            runtime.setOnline(current, gameChat);
            runtime.setOnlineLocations(locations);
            if (machines != null) runtime.setSamplingStats(machines.stats());
        }
    }

    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        if (runtime == null) return;
        FMLCommonHandler.instance().bus().unregister(this);
        teleports.close();
        if (machines != null) machines.close();
        runtime.close();
        machines = null;
        runtime = null;
        commands = null;
        teleports = null;
        server = null;
        appliedConfig = null;
    }
}
