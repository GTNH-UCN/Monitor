package dev.ruikoto.gtnhplatform.mod;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.relauncher.Side;
import dev.ruikoto.gtnhplatform.game.AeReadSender;
import dev.ruikoto.gtnhplatform.game.BindingReporter;
import dev.ruikoto.gtnhplatform.game.CaptureSender;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;
import dev.ruikoto.gtnhplatform.game.WireClient;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.GTRecipe;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.World;
import net.minecraftforge.common.MinecraftForge;

@Mod(modid = GameMonitorMod.ID, name = "GTNH Platform Monitor", version = "0.1.0", acceptableRemoteVersions = "*",
    acceptedMinecraftVersions = "[1.7.10]", dependencies = "required-after:gregtech@[5.09.54.277]")
public final class GameMonitorMod {

    public static final String ID = "gtnhplatformmonitor";
    private static final Logger LOG = LogManager.getLogger("GTNH Platform Monitor");
    private static volatile ForgeObserver activeObserver;
    private ForgeObserver observer;
    private CaptureSender sender;
    private AeReadSender aeSender;
    private ForgeAeSnapshot aeObserver;
    private BindingReporter bindingReporter;
    private PlatformBindingCommand bindingCommand;

    @Mod.EventHandler
    public void commands(FMLServerStartingEvent event) {
        if (observationEnabled() && "true".equals(System.getenv("GTNH_PLATFORM_VERIFIED_GAME_IDENTITY"))
            && event.getServer().isServerInOnlineMode()) {
            bindingCommand = new PlatformBindingCommand(event.getServer(), () -> bindingReporter);
            event.registerServerCommand(bindingCommand);
        }
    }

    @Mod.EventHandler
    public void start(FMLServerStartedEvent event) {
        if (!observationEnabled()) {
            return;
        }
        try {
            String previous = System.getenv("GTNH_PLATFORM_PREVIOUS_BOOT");
            UUID predecessor = previous == null ? null : UUID.fromString(previous);
            Source source = new Source(required("GTNH_PLATFORM_SERVER_ID"), UUID.fromString(required("GTNH_PLATFORM_WORLD_ID")),
                UUID.randomUUID(), required("GTNH_PLATFORM_GAME_BUILD"));
            WireClient wire = WireClient.forMod(URI.create(required("GTNH_PLATFORM_GAME_ORIGIN")),
                Paths.get(required("GTNH_PLATFORM_TRUSTSTORE")), required("GTNH_PLATFORM_TRUST_PASSWORD").toCharArray(),
                Paths.get(required("GTNH_PLATFORM_KEYSTORE")), required("GTNH_PLATFORM_KEY_PASSWORD").toCharArray());
            CaptureSender capture = new CaptureSender(source, predecessor, required("GTNH_PLATFORM_START_PROOF"),
                wire, 120, 20, bindingCommand != null, LOG::warn);
            sender = capture;
            observer = new ForgeObserver(capture);
            if (bindingCommand != null) {
                bindingReporter = new BindingReporter(source, wire, capture::connected);
                FMLCommonHandler.instance().bus().register(bindingCommand);
            }
            FMLCommonHandler.instance().bus().register(observer);
            MinecraftForge.EVENT_BUS.register(observer);
            activeObserver = observer;
            startAeRead(source, wire, capture);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException ex) {
            LOG.error("无法启动游戏采集，请检查启动证明、采集地址和证书配置（{}）", ex.getClass().getSimpleName());
        }
    }

    @Mod.EventHandler
    public void stop(FMLServerStoppingEvent event) {
        activeObserver = null;
        if (aeObserver != null) {
            FMLCommonHandler.instance().bus().unregister(aeObserver);
            aeObserver = null;
        }
        if (aeSender != null) {
            aeSender.close();
            aeSender = null;
        }
        if (bindingCommand != null) {
            FMLCommonHandler.instance().bus().unregister(bindingCommand);
            bindingCommand.stop();
            bindingCommand = null;
        }
        if (bindingReporter != null) {
            bindingReporter.close();
            bindingReporter = null;
        }
        if (observer != null) {
            FMLCommonHandler.instance().bus().unregister(observer);
            MinecraftForge.EVENT_BUS.unregister(observer);
            observer = null;
        }
        if (sender != null) {
            sender.close();
            sender = null;
        }
    }

    /** 接收 GT 原有加工扣能调用的结果。采集关闭时该回调不读取机器。 */
    public static void observeBasicDrain(MTEBasicMachine machine, boolean success) {
        ForgeObserver current = activeObserver;
        if (current != null) {
            current.observeBasicDrain(machine, success);
        }
    }

    /** 配方局部变量只在启用采集的游戏线程上暂存。 */
    public static boolean observingMachines() {
        ForgeObserver current = activeObserver;
        return current != null && current.onGameThread();
    }

    /** 暂存采掘前的只读证据。返回的回调只在同一次原版采掘成功后调用。 */
    public static Runnable capturePlayerHarvest(World world, int x, int y, int z) {
        ForgeObserver current = activeObserver;
        return current == null ? null : current.capturePlayerHarvest(world, x, y, z);
    }

    /** 接收 GT 单方块的成功提交与同一次调用捕获的配方，空配方记作缺口。 */
    public static void observeBasicRecipe(MTEBasicMachine machine, GTRecipe recipe) {
        ForgeObserver current = activeObserver;
        if (current != null) {
            current.observeBasicRecipe(machine, recipe);
        }
    }

    /** 接收已提交的多方块配方和同次应用计算的并行数。 */
    public static void observeMultiRecipe(MTEMultiBlockBase machine, GTRecipe recipe, int parallels) {
        ForgeObserver current = activeObserver;
        if (current != null) {
            current.observeMultiRecipe(machine, recipe, parallels);
        }
    }

    private void startAeRead(Source source, WireClient wire, CaptureSender capture) {
        String config = System.getenv("GTNH_PLATFORM_AE_READ_CONFIG");
        if (config == null || config.isEmpty()) return;
        MinecraftServer server = MinecraftServer.getServer();
        if (!MonitorLateMixins.supportedAe() || server == null || !server.isServerInOnlineMode()) {
            LOG.warn("AE 库存读取需要已核验的 AE2 版本及在线模式，已停用");
            return;
        }
        try {
            aeSender = new AeReadSender(source, Paths.get(config), wire, capture::connected, LOG::warn);
            aeObserver = new ForgeAeSnapshot(server, aeSender, LOG);
            FMLCommonHandler.instance().bus().register(aeObserver);
            LOG.info("AE 读适配器等候当前启动的本机许可，bootId={}", source.bootId);
        } catch (RuntimeException | LinkageError failure) {
            if (aeSender != null) aeSender.close();
            aeSender = null;
            aeObserver = null;
            LOG.warn("当前 AE2 ABI 或读配置不适用，库存读取已停用 ({})", failure.getClass().getSimpleName());
        }
    }

    private static boolean observationEnabled() {
        return FMLCommonHandler.instance().getSide() == Side.SERVER
            && "true".equals(System.getenv("GTNH_PLATFORM_OBSERVATION"));
    }

    private static String required(String environmentName) {
        String value = System.getenv(environmentName);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(environmentName);
        }
        return value;
    }
}
