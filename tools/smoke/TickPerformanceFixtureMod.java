package dev.ruikoto.gtnhmonitor.smoke;

import java.lang.reflect.Field;
import java.util.Arrays;

import net.minecraft.init.Blocks;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;

/** 只在隔离实例内读取每 tick 的原始时间，既能测量旧版 JAR，也能测量拆分计时后的版本。 */
@Mod(
    modid = "gtmonsmoketick",
    name = "GTNH Monitor Tick Performance Fixture",
    version = "1",
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*",
    dependencies = "required-after:gtnhmonitor")
public final class TickPerformanceFixtureMod {

    private static final int WARMUP = 200;
    private static final int TICKS = 2400;
    private final BaseMetaTileEntity[] machines = new BaseMetaTileEntity[1000];
    private final int[] lastProgress = new int[machines.length];
    private int minActive = machines.length;
    private final long[] serverNanos = new long[TICKS];
    private final long[] monitorNanos = new long[TICKS];
    private final long[] hookNanos = new long[TICKS];
    private final long[] discoveryNanos = new long[TICKS];
    private final long[] sampleNanos = new long[TICKS];
    private Object tracker;
    private Field tick;
    private long[] observations;
    private long[] hooks;
    private long[] discovery;
    private long[] samples;
    private long start;
    private long previousTick;
    private long activeChecks;
    private int frame = -WARMUP;
    private boolean armed;

    @Mod.EventHandler
    public void onStarted(FMLServerStartedEvent event) throws ReflectiveOperationException {
        if (!Boolean.getBoolean("gtnhmonitor.smoke.tick_perf")) return;
        Class<?> observer = Class.forName("dev.ruikoto.gtnhmonitor.gt.GregTechObservations");
        tracker = field(observer, "observer").get(null);
        Class<?> type = tracker.getClass();
        tick = field(type, "tick");
        observations = (long[]) field(type, "observedNanos").get(tracker);
        try {
            hooks = (long[]) field(type, "observedHookNanos").get(tracker);
            discovery = (long[]) field(type, "observedDiscoveryNanos").get(tracker);
            samples = (long[]) field(type, "observedSampleNanos").get(tracker);
        } catch (NoSuchFieldException legacy) {
            if (hooks != null) throw legacy;
            FMLLog.info("GTMon Tick Fixture: only combined sampling time is available on this build");
        }
        FMLCommonHandler.instance().bus().register(this);
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field value = type.getDeclaredField(name);
        value.setAccessible(true);
        return value;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void begin(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) start = System.nanoTime();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void measure(TickEvent.ServerTickEvent event) throws IllegalAccessException {
        if (event.phase != TickEvent.Phase.END || frame == TICKS) return;
        long elapsed = System.nanoTime() - start;
        if (!armed) {
            WorldServer world = DimensionManager.getWorld(0);
            if (world == null || world.func_147439_a(0, 161, 0) != Blocks.field_150325_L) return;
            for (int i = 0; i < machines.length; i++) {
                machines[i] = (BaseMetaTileEntity) world.func_147438_o(i % 40 - 20, 160, i / 40 - 12);
                if (machines[i] == null || machines[i].getMetaTileID() != 301) {
                    throw new IllegalStateException("性能夹具缺失 LV 研磨机 " + i);
                }
            }
            armed = true;
            previousTick = tick.getLong(tracker);
            return;
        }
        long now = tick.getLong(tracker);
        if (now != previousTick + 1) throw new IllegalStateException("性能夹具的采样 tick 不连续");
        previousTick = now;
        if (frame % 20 == 0) {
            // 1.7.10 无玩家、无强加载的世界在约 1,200 tick 后暂停方块实体，但 isActive 仍会保持。
            // 仅在隔离测试世界重置空闲计数。用 400 tick 配方的实际进度变化验证样本。
            DimensionManager.getWorld(0).func_82742_i();
            int advancing = 0;
            for (int i = 0; i < machines.length; i++) {
                BaseMetaTileEntity machine = machines[i];
                int progress = ((MTEBasicMachine) machine.getMetaTileEntity()).mProgresstime;
                if (machine.isActive() && lastProgress[i] != progress) advancing++;
                lastProgress[i] = progress;
                machine.setStoredEU(machine.getEUCapacity());
            }
            if (frame >= 0) {
                minActive = Math.min(minActive, advancing);
                activeChecks += advancing;
            }
        }
        if (frame >= 0) {
            int index = (int) ((now - 1) % observations.length);
            serverNanos[frame] = elapsed;
            monitorNanos[frame] = observations[index];
            if (monitorNanos[frame] > 2_000_000) {
                FMLLog.info("GTMon Tick Fixture: slow frame=%s endMs=%s nanos=%s", frame, System.currentTimeMillis(),
                    monitorNanos[frame]);
            }
            if (hooks != null) {
                hookNanos[frame] = hooks[index];
                discoveryNanos[frame] = discovery[index];
                sampleNanos[frame] = samples[index];
            }
        }
        if (++frame == TICKS) {
            String report = "{\"machines\":" + machines.length + ",\"warmup_ticks\":" + WARMUP + ",\"ticks\":" + TICKS
                + ",\"min_active\":" + minActive
                + ",\"average_active\":" + activeChecks * 20.0 / TICKS + ",\"monitor\":" + summarize(monitorNanos)
                + ",\"server\":" + summarize(serverNanos);
            if (hooks != null) report += ",\"hooks\":" + summarize(hookNanos) + ",\"discovery\":" + summarize(discoveryNanos)
                + ",\"sampling\":" + summarize(sampleNanos);
            FMLLog.info("GTMon Tick Fixture: results %s", report + "}");
        }
    }

    private static String summarize(long[] times) {
        long total = 0;
        int overBudget = 0;
        for (long time : times) {
            total += time;
            if (time > 2_000_000) overBudget++;
        }
        Arrays.sort(times);
        return "{\"mean_ms\":" + total / (1e6 * TICKS) + ",\"p95_ms\":" + times[TICKS * 95 / 100 - 1] / 1e6
            + ",\"p99_ms\":" + times[TICKS * 99 / 100 - 1] / 1e6 + ",\"max_ms\":" + times[TICKS - 1] / 1e6
            + ",\"over_2ms\":" + overBudget + "}";
    }
}
